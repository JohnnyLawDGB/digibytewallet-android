package app.aroundtheblock.wallet.core.network

import okhttp3.CertificatePinner
import okhttp3.internal.tls.OkHostnameVerifier
import java.security.cert.X509Certificate
import javax.net.ssl.HostnameVerifier
import javax.net.ssl.SSLPeerUnverifiedException

/**
 * Server keys that are retired as compromised, and the one check that refuses them.
 *
 * The DigiScope server is being replaced and every key it used counts as compromised. Its certificates
 * stay inside their dates until the last "valid to" below, and an Android app does not learn that a
 * certificate was revoked, so ordinary TLS validation and the root pins of [DigiScopePins] would both
 * accept one. This refuses the connection by key, whatever name it is for and whoever re-issues it.
 *
 * WHERE IT SITS: the hostname verifier, which OkHttp asks on every TLS connection after the handshake
 * and before the connection can carry anything, so no request, header or token is written to a server
 * that holds one of these keys. Not a network interceptor: OkHttp does not run network interceptors
 * for a WebSocket, so the Hub socket would have gone unchecked. It is set on the one shared client
 * (NetworkModule); every client derived from that one keeps it. NetworkSourceGateTest refuses a second
 * hostname verifier anywhere, and SharedClientPinsTest checks each component's client.
 *
 * THE LIST: every key with a certificate for digiscope.me or a name under it that was still inside its
 * dates on 2026-12-20, from the public certificate transparency logs; all five names resolved to the
 * one old server. CompromisedKeysTest derives each value again from the logged certificate.
 *
 * An entry may be removed once its last certificate has expired. Never add a key that is merely old:
 * an ordinary renewal belongs in a host's RETIRED_PINS.
 */
object CompromisedKeys {

    /** SHA-256 of the SubjectPublicKeyInfo, as OkHttp writes a pin. */
    val PINS: Set<String> = setOf(
        "sha256/mxkNfnacx0nKcMPntNt/8/iv7iEoVNyg0WkCOt2FdU0=", // api.digiscope.me, valid to 2027-02-20 (two certificates, one key)
        "sha256/P0ABv2LkZv3A+tOhaEcnm3TRR+zqVrzqKZDDekKxWSw=", // digiscope.me and www, valid to 2027-01-30
        "sha256/xYJmNCnhtQ+cU4REjhln/Jfa77TmB97VLuGJbGRqGHA=", // electrum.digiscope.me, valid to 2026-12-28
        "sha256/ab1C78nmBMJ6eR4YrhhUdkX5EHbTErWpxE+0Rjbznfs=", // electrum.digiscope.me, valid to 2027-02-26
        "sha256/FKwlf44vqjl2dUC9Jn9ETTkya9I+4YhV8K8UxaNz8EA=", // play.digiscope.me, valid to 2027-02-14
    )

    /** OkHttp's own hostname check, after refusing a server whose key is in [PINS]. */
    val hostnameVerifier: HostnameVerifier = refusing(PINS)

    internal fun refusing(
        keys: Set<String>,
        hostnames: HostnameVerifier = OkHostnameVerifier,
    ): HostnameVerifier = HostnameVerifier { host, session ->
        // The server proved it holds the key of the first certificate, so that is the one to look at.
        // No certificate at all throws here too. The throw ends the connection; OkHttp does not retry it.
        val key = CertificatePinner.pin(session.peerCertificates.first() as X509Certificate)
        if (key in keys) throw SSLPeerUnverifiedException("$host: the server's key is retired as compromised")
        hostnames.verify(host, session)
    }
}
