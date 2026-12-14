package io.github.sndnv.layers.security.jwt

import java.security.Key

import scala.concurrent.Future
import scala.concurrent.duration.*
import scala.util.control.NonFatal

import io.github.sndnv.layers.security.exceptions.AuthenticationFailure
import io.github.sndnv.layers.security.exceptions.ProviderFailure
import io.github.sndnv.layers.security.keys.KeyProvider
import io.github.sndnv.layers.security.mocks.MockJwksGenerator
import io.github.sndnv.layers.security.mocks.MockJwtGenerator
import io.github.sndnv.layers.telemetry.mocks.MockTelemetryContext
import io.github.sndnv.layers.testing.UnitSpec

class DefaultJwtAuthenticatorSpec extends UnitSpec with JwtAuthenticatorBehaviour {
  "A DefaultJwtAuthenticator" should behave like authenticator(
    withKeyType = "RSA",
    withJwk = MockJwksGenerator.generateRandomRsaKey(Some("rsa-0"))
  )

  it should behave like authenticator(
    withKeyType = "EC",
    withJwk = MockJwksGenerator.generateRandomEcKey(Some("ec-0"))
  )

  it should behave like authenticator(
    withKeyType = "Secret",
    withJwk = MockJwksGenerator.generateRandomSecretKey(Some("oct-0"))
  )

  it should "not wrap key provider failures" in {
    implicit val telemetry: MockTelemetryContext = MockTelemetryContext()

    val authenticator = DefaultJwtAuthenticator(
      provider = createFailingKeyProvider(failure = ProviderFailure("test")),
      audience = "self",
      identityClaim = "sub",
      expirationTolerance = 10.seconds
    )

    authenticator
      .authenticate(credentials = createToken())
      .map { response =>
        fail(s"Received unexpected response from authenticator: [$response]")
      }
      .recover { case NonFatal(e) =>
        e should be(ProviderFailure("test"))

        telemetry.layers.security.authenticator.authentication should be(1)
      }
  }

  it should "wrap other key failures" in {
    implicit val telemetry: MockTelemetryContext = MockTelemetryContext()

    val authenticator = DefaultJwtAuthenticator(
      provider = createFailingKeyProvider(failure = AuthenticationFailure("test")),
      audience = "self",
      identityClaim = "sub",
      expirationTolerance = 10.seconds
    )

    authenticator
      .authenticate(credentials = createToken())
      .map { response =>
        fail(s"Received unexpected response from authenticator: [$response]")
      }
      .recover { case NonFatal(e) =>
        e should be(AuthenticationFailure("Failed to authenticate token: [AuthenticationFailure: test]"))

        telemetry.layers.security.authenticator.authentication should be(1)
      }
  }

  private val jwk = MockJwksGenerator.generateRandomRsaKey(Some("rsa-0"))

  private def createToken(): String =
    MockJwtGenerator.generateJwt(
      issuer = "self",
      audience = "self",
      subject = "test",
      signatureKey = jwk
    )

  private def createFailingKeyProvider(failure: Exception): KeyProvider =
    new KeyProvider {
      override def key(id: Option[String]): Future[Key] = Future.failed(failure)

      override def issuer: String = "self"

      override def allowedAlgorithms: Seq[String] = Seq(jwk.getAlgorithm)
    }
}
