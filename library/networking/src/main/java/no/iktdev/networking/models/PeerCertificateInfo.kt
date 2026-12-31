package no.iktdev.networking.models

import java.time.Instant

data class PeerCertificateInfo(
    val sha256PublicKey: String,
    val subject: String,
    val issuer: String,
    val validFrom: Long,
    val validUntil: Long
)