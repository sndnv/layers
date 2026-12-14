package io.github.sndnv.layers.security.keys

import java.security.Key

import scala.concurrent.ExecutionContext
import scala.concurrent.Future
import scala.concurrent.duration.Deadline
import scala.concurrent.duration.FiniteDuration
import scala.jdk.CollectionConverters.*
import scala.util.Try
import scala.util.control.NonFatal

import io.github.sndnv.layers.persistence.memory.MemoryStore
import io.github.sndnv.layers.security.Metrics
import io.github.sndnv.layers.security.exceptions.AuthenticationFailure
import io.github.sndnv.layers.security.exceptions.ProviderFailure
import io.github.sndnv.layers.security.tls.EndpointContext
import io.github.sndnv.layers.streaming.Operators.ExtendedSource
import io.github.sndnv.layers.telemetry.TelemetryContext
import org.apache.pekko.Done
import org.apache.pekko.actor.typed.ActorRef
import org.apache.pekko.actor.typed.ActorSystem
import org.apache.pekko.actor.typed.Behavior
import org.apache.pekko.actor.typed.scaladsl.AskPattern.*
import org.apache.pekko.actor.typed.scaladsl.Behaviors
import org.apache.pekko.actor.typed.scaladsl.LoggerOps
import org.apache.pekko.http.scaladsl.Http
import org.apache.pekko.http.scaladsl.HttpsConnectionContext
import org.apache.pekko.http.scaladsl.model.HttpMethods
import org.apache.pekko.http.scaladsl.model.HttpRequest
import org.apache.pekko.http.scaladsl.model.HttpResponse
import org.apache.pekko.http.scaladsl.model.StatusCodes
import org.apache.pekko.http.scaladsl.unmarshalling.Unmarshal
import org.apache.pekko.pattern.after
import org.apache.pekko.util.Timeout
import org.jose4j.jwk.JsonWebKeySet
import org.jose4j.jws.AlgorithmIdentifiers
import org.slf4j.LoggerFactory

final class RemoteKeyProvider(
  jwksEndpoint: String,
  context: Option[EndpointContext],
  refreshInterval: FiniteDuration,
  refreshRetryInterval: FiniteDuration,
  override val issuer: String,
  override val allowedAlgorithms: Seq[String]
)(implicit system: ActorSystem[Nothing], telemetry: TelemetryContext, timeout: Timeout)
    extends KeyProvider {

  private implicit val ec: ExecutionContext = system.executionContext

  private val log = LoggerFactory.getLogger(this.getClass.getName)

  private val metrics = telemetry.metrics[Metrics.KeyProvider]

  private val cache = MemoryStore[String, Key](name = "jwk-provider-cache")

  private val refresherRef = system.systemActorOf(
    behavior = RemoteKeyProvider.refresher(
      jwksEndpoint = jwksEndpoint,
      refresh = () => refreshKeys(),
      refreshInterval = refreshInterval,
      refreshRetryInterval = refreshRetryInterval
    ),
    name = s"jwk-provider-refresher-${java.util.UUID.randomUUID().toString}"
  )

  override def key(id: Option[String]): Future[Key] =
    id match {
      case Some(keyId) => key(keyId)
      case None        => Future.failed(AuthenticationFailure("Key expected but none was provided"))
    }

  private def key(id: String): Future[Key] =
    find(id)
      .recoverWith { case NonFatal(_) =>
        Future.failed(ProviderFailure(s"Keys from JWKs endpoint [$jwksEndpoint] are not available"))
      }
      .flatMap {
        case Some(key) => Future.successful(key)
        case None      => Future.failed(AuthenticationFailure(s"Key [$id] was not found"))
      }

  private def find(id: String): Future[Option[Key]] =
    cache.get(id).flatMap {
      case None =>
        (refresherRef ? ((ref: ActorRef[Boolean]) => RemoteKeyProvider.Refresh(ref))).flatMap {
          case true  => cache.get(id)
          case false => Future.failed(ProviderFailure(s"Keys from JWKs endpoint [$jwksEndpoint] are not available"))
        }

      case found =>
        Future.successful(found)
    }

  private def refreshKeys(): Future[Boolean] =
    Future
      .firstCompletedOf(
        Seq(
          Future.delegate(RemoteKeyProvider.getRawJwks(jwksEndpoint, context)),
          after(timeout.duration)(
            Future.failed(
              ProviderFailure(s"JWKs endpoint [$jwksEndpoint] did not respond within [${timeout.duration.toString}]")
            )
          )
        )
      )
      .flatMap(loadKeys)
      .map { _ =>
        metrics.recordKeyRefresh(provider = jwksEndpoint, successful = true)
        true
      }
      .recover { case NonFatal(e) =>
        metrics.recordKeyRefresh(provider = jwksEndpoint, successful = false)

        log.error(
          "Failed to load keys from JWKs endpoint [{}]: [{} - {}]",
          jwksEndpoint,
          e.getClass.getSimpleName,
          e.getMessage
        )
        false
      }

  private def loadKeys(rawJwks: String): Future[Done] =
    Future
      .fromTry(RemoteKeyProvider.parseJwks(rawJwks))
      .flatMap { jwks =>
        val loaded = jwks.flatMap {
          case Right(jwk) =>
            log.debugN(
              "JWKs endpoint [{}] provided key [{}] with algorithm [{}]",
              jwksEndpoint,
              jwk.id,
              jwk.key.getAlgorithm
            )
            Some(jwk.id -> jwk.key)

          case Left(failure) =>
            log.warnN("JWKs endpoint [{}] provided key that could not be handled: [{}]", jwksEndpoint, failure)
            None
        }.toMap

        if (loaded.isEmpty) {
          Future.failed(ProviderFailure(s"JWKs endpoint [$jwksEndpoint] provided no usable keys"))
        } else {
          for {
            _ <- cache.load(loaded)
            existing <- cache.entries
            _ <- Future.sequence(existing.keys.filterNot(loaded.contains).toSeq.map(cache.delete))
          } yield {
            Done
          }
        }
      }
}

object RemoteKeyProvider {
  def apply(
    jwksEndpoint: String,
    context: Option[EndpointContext],
    refreshInterval: FiniteDuration,
    refreshRetryInterval: FiniteDuration,
    issuer: String
  )(implicit system: ActorSystem[Nothing], telemetry: TelemetryContext, timeout: Timeout): RemoteKeyProvider =
    new RemoteKeyProvider(
      jwksEndpoint = jwksEndpoint,
      context = context,
      refreshInterval = refreshInterval,
      refreshRetryInterval = refreshRetryInterval,
      issuer = issuer,
      allowedAlgorithms = Seq(
        AlgorithmIdentifiers.RSA_USING_SHA256,
        AlgorithmIdentifiers.RSA_USING_SHA384,
        AlgorithmIdentifiers.RSA_USING_SHA512,
        AlgorithmIdentifiers.ECDSA_USING_P256_CURVE_AND_SHA256,
        AlgorithmIdentifiers.ECDSA_USING_P384_CURVE_AND_SHA384,
        AlgorithmIdentifiers.ECDSA_USING_P521_CURVE_AND_SHA512
      )
    )

  final case class Jwk(id: String, key: Key)
  final case class UnusableJwk(failure: String)

  private sealed trait Message
  private final case class Refresh(replyTo: ActorRef[Boolean]) extends Message
  private case object RefreshScheduled extends Message
  private final case class RefreshCompleted(successful: Boolean) extends Message

  private case object RefreshTimerKey

  private def refresher(
    jwksEndpoint: String,
    refresh: () => Future[Boolean],
    refreshInterval: FiniteDuration,
    refreshRetryInterval: FiniteDuration
  ): Behavior[Message] =
    Behaviors.setup { ctx =>
      Behaviors.withTimers { timers =>
        def start(waiting: List[ActorRef[Boolean]]): Behavior[Message] = {
          timers.cancel(RefreshTimerKey)
          ctx.pipeToSelf(refresh())(result => RefreshCompleted(successful = result.getOrElse(false)))
          refreshing(waiting)
        }

        def refreshing(waiting: List[ActorRef[Boolean]]): Behavior[Message] =
          Behaviors.receiveMessagePartial {
            case Refresh(replyTo) =>
              refreshing(replyTo :: waiting)

            case RefreshCompleted(successful) =>
              waiting.foreach(_ ! successful)

              val delay = if (successful) refreshInterval else refreshRetryInterval
              ctx.log.debug(
                "Scheduling loading of keys from JWKs endpoint [{}] in [{}] second(s)",
                jwksEndpoint,
                delay.toSeconds
              )
              timers.startSingleTimer(RefreshTimerKey, RefreshScheduled, delay)

              idle(refreshAllowed = refreshRetryInterval.fromNow, successful = successful)
          }

        def idle(refreshAllowed: Deadline, successful: Boolean): Behavior[Message] =
          Behaviors.receiveMessagePartial {
            case Refresh(replyTo) if refreshAllowed.hasTimeLeft() =>
              replyTo ! successful
              Behaviors.same

            case Refresh(replyTo) =>
              start(waiting = List(replyTo))

            case RefreshScheduled =>
              start(waiting = List.empty)
          }

        start(waiting = List.empty)
      }
    }

  def parseJwks(rawJwks: String): Try[Seq[Either[UnusableJwk, Jwk]]] =
    Try(new JsonWebKeySet(rawJwks)).map { jwks =>
      jwks.getJsonWebKeys.asScala.map { jwk =>
        Option(jwk.getKeyId) match {
          case Some(keyId) => Right(Jwk(keyId, jwk.getKey))
          case None        => Left(UnusableJwk(s"Found key of type [${jwk.getKeyType}] without an ID"))
        }
      }.toSeq
    }

  def getRawJwks(
    jwksEndpoint: String,
    context: Option[EndpointContext]
  )(implicit system: ActorSystem[Nothing]): Future[String] = {
    import system.executionContext

    val http = Http()

    val clientContext: HttpsConnectionContext = context match {
      case Some(context) => context.connection
      case None          => http.defaultClientHttpsContext
    }

    http
      .singleRequest(
        request = HttpRequest(
          method = HttpMethods.GET,
          uri = jwksEndpoint
        ),
        connectionContext = clientContext
      )
      .flatMap { case HttpResponse(status, _, entity, _) =>
        status match {
          case StatusCodes.OK =>
            Unmarshal(entity).to[String]

          case _ =>
            entity.dataBytes.cancelled().flatMap { _ =>
              Future.failed(ProviderFailure(s"Endpoint responded with unexpected status: [${status.value}]"))
            }
        }
      }
  }
}
