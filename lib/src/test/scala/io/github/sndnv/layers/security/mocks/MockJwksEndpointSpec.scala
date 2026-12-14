package io.github.sndnv.layers.security.mocks

import scala.collection.mutable
import scala.concurrent.Future
import scala.concurrent.duration.*
import scala.jdk.CollectionConverters.*

import io.github.sndnv.layers.testing.UnitSpec
import org.apache.pekko.actor.typed.ActorSystem
import org.apache.pekko.actor.typed.scaladsl.Behaviors
import org.apache.pekko.http.scaladsl.Http
import org.apache.pekko.http.scaladsl.model.HttpRequest
import org.apache.pekko.http.scaladsl.model.HttpResponse
import org.apache.pekko.http.scaladsl.model.StatusCodes
import org.jose4j.jwk.JsonWebKeySet
import org.scalatest.BeforeAndAfterAll

class MockJwksEndpointSpec extends UnitSpec with BeforeAndAfterAll {
  "A MockJwksEndpoint" should "provide valid JWKs" in {
    val endpoint = MockJwksEndpoint(port = ports.dequeue())

    for {
      _ <- endpoint.start()
      response <- Http().singleRequest(request = HttpRequest(uri = endpoint.resolve("/valid/jwks.json")))
      json <- response.entity.toStrict(3.seconds).map(_.data.utf8String)
      _ = endpoint.stop()
    } yield {
      response.status should be(StatusCodes.OK)

      new JsonWebKeySet(json).getJsonWebKeys.size should be(endpoint.jwks.getJsonWebKeys.size)
    }
  }

  it should "provide invalid JWKs" in {
    val endpoint = MockJwksEndpoint(port = ports.dequeue())

    for {
      _ <- endpoint.start()
      response <- Http().singleRequest(request = HttpRequest(uri = endpoint.resolve("/invalid/jwks.json")))
      _ = endpoint.stop()
    } yield {
      response.status should be(StatusCodes.InternalServerError)
    }
  }

  it should "provide rotating JWKs" in {
    val endpoint = MockJwksEndpoint(port = ports.dequeue())

    def keyTypes(response: HttpResponse): Future[Set[String]] =
      response.entity
        .toStrict(3.seconds)
        .map(entity => new JsonWebKeySet(entity.data.utf8String).getJsonWebKeys.asScala.map(_.getKeyType).toSet)

    for {
      _ <- endpoint.start()
      first <- Http().singleRequest(request = HttpRequest(uri = endpoint.resolve("/rotating/jwks.json")))
      firstKeyTypes <- keyTypes(first)
      second <- Http().singleRequest(request = HttpRequest(uri = endpoint.resolve("/rotating/jwks.json")))
      secondKeyTypes <- keyTypes(second)
      _ = endpoint.stop()
    } yield {
      first.status should be(StatusCodes.OK)
      firstKeyTypes should be(Set("RSA"))

      second.status should be(StatusCodes.OK)
      secondKeyTypes should be(Set("EC"))
    }
  }

  it should "provide empty JWKs" in {
    val endpoint = MockJwksEndpoint(port = ports.dequeue())

    for {
      _ <- endpoint.start()
      response <- Http().singleRequest(request = HttpRequest(uri = endpoint.resolve("/empty/jwks.json")))
      json <- response.entity.toStrict(3.seconds).map(_.data.utf8String)
      _ = endpoint.stop()
    } yield {
      response.status should be(StatusCodes.OK)

      new JsonWebKeySet(json).getJsonWebKeys.size should be(0)
    }
  }

  it should "provide delayed JWKs" in {
    val endpoint = MockJwksEndpoint(port = ports.dequeue())

    for {
      _ <- endpoint.start()
      start = System.nanoTime()
      response <- Http().singleRequest(request = HttpRequest(uri = endpoint.resolve("/delayed/jwks.json")))
      json <- response.entity.toStrict(3.seconds).map(_.data.utf8String)
      elapsed = (System.nanoTime() - start).nanos
      _ = endpoint.stop()
    } yield {
      response.status should be(StatusCodes.OK)
      elapsed should be >= 1.second

      new JsonWebKeySet(json).getJsonWebKeys.size should be(endpoint.jwks.getJsonWebKeys.size)
    }
  }

  private implicit val system: ActorSystem[Nothing] = ActorSystem(
    guardianBehavior = Behaviors.ignore,
    name = "MockJwksEndpointSpec"
  )

  private val ports: mutable.Queue[Int] = (15000 to 15100).to(mutable.Queue)

  override protected def afterAll(): Unit =
    system.terminate()
}
