package no.iktdev.networking.security

import java.security.cert.CertificateException

class CertificatePinMismatchException(
    message: String = "Server certificate public key does not match the approved pin"
) : CertificateException(message)