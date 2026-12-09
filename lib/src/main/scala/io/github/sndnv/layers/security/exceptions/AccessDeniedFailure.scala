package io.github.sndnv.layers.security.exceptions

final case class AccessDeniedFailure(override val message: String) extends SecurityFailure(message)
