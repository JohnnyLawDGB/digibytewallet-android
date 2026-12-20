package app.aroundtheblock.wallet.core.network

import okhttp3.CertificatePinner

/**
 * Single source of truth for `api.digiscope.me` certificate pins.
 *
 * WHY THIS EXISTS: the same pin was hand-copied into three separate clients
 * ([app.aroundtheblock.wallet.core.reconcile.DgbNodeClient],
 * [app.aroundtheblock.wallet.core.asset.network.DigiScopeAssetClient],
 * [app.aroundtheblock.wallet.core.digiscope.DigiScopeClient]). When the cert rotated, a fix
 * updated only one of them — the other two kept pinning the dead leaf, which
 * silently killed the DigiAsset metadata parent-walk ("metadata offline") and,
 * earlier, "Scan for missing funds". Routing every client through this one
 * object makes a rotation a one-line change that can't be half-applied.
 *
 * WHAT IS PINNED (2026-12-20): the issuer's roots and nothing below them. The server is being
 * replaced under the same names, with new Let's Encrypt certificates on new keys that did not exist
 * when this was written, so there is no leaf to pin; and an intermediate is the issuer's choice at
 * each renewal (YE1 and YE2 have both served this host), so pinning one would cut the wallet off at
 * random. Any certificate Let's Encrypt issues for the host is accepted; one from any other authority
 * is refused. The DNS records of the domain let only Let's Encrypt issue for it.
 *
 * Root pins would also accept the OLD server's certificates until they expire. Those keys are refused
 * by [CompromisedKeys], on every client and every host.
 *
 * ROTATION RULE: a renewal, on a new key or not, needs no change here. Change the list only when Let's
 * Encrypt publishes another root (https://letsencrypt.org/certificates/) or the server changes issuer.
 * A root is added only with the hash of the key in the certificate the issuer publishes:
 *   curl -s https://letsencrypt.org/certs/gen-y/root-yr.der | openssl x509 -inform der -pubkey -noout | \
 *     openssl pkey -pubin -outform der | openssl dgst -sha256 -binary | openssl enc -base64
 * and its certificate goes under `core/src/test/resources/tls/letsencrypt/`, from which
 * `DigiScopePinsTest` derives every value again and walks each chain the issuer publishes. Never put
 * a leaf or an intermediate back in [PINS]. `scripts/check-pins-live.sh` (scheduled in CI) checks the
 * served chain once the host answers.
 */
object DigiScopePins {
    const val HOST = "api.digiscope.me"

    /**
     * Let's Encrypt's roots. An ECDSA certificate chains to Root YE, an RSA one to Root YR; both are
     * cross-signed by the older roots, which is what devices trust today. Root YR is here for a device
     * that comes to trust it directly: the chain Android builds then ends there and never reaches X1.
     */
    val PINS = listOf(
        "sha256/sCkq5UWXjg+7mKu9lMhhYF5bGLsy7VI/UNW3tccdR7w=", // root, ISRG Root YE
        "sha256/fk6IOKit1ild5647BH06ujSIq5XbCgqlbYl6ANhhi88=", // root, ISRG Root YR
        "sha256/diGVwiVYbubAI3RW4hB9xU8e/CH2GnkuvVFZE8zmgzI=", // root, ISRG Root X2
        "sha256/C5+lpZ7tcVwmwQIMcRtPbsQtWLABXhQzejna0wHFr8M=", // root, ISRG Root X1
    )

    /**
     * Values that were pinned for THIS host and must never be pinned for it again. Retired is not the
     * same as compromised: the intermediates are sound and other hosts may pin them (DigistampPins
     * pins YE1 today). Of these only the last leaf is also in [CompromisedKeys].
     */
    val RETIRED_PINS = listOf(
        "sha256/VDo86Ks/QFE3kVoOXkmNVWTovKKNMFQsBd4KGvoP8OU=", // retired 2026-07-10 (old leaf, expired)
        "sha256/y7xVm0TVJNahMr2sZydE2jQH8SquXV9yLF9seROHHHU=", // retired 2026-07-10 (intermediate E7)
        "sha256/mxkNfnacx0nKcMPntNt/8/iv7iEoVNyg0WkCOt2FdU0=", // retired 2026-12-20 (the old server's leaf, compromised)
        "sha256/brzvtCELCIZUo4sD/qPX0ccRtPsd3DY6RfmxpOU9oB4=", // retired 2026-12-20 (intermediate YE1, sound)
    )

    /** A ready-to-use [CertificatePinner] pinning [HOST] to [PINS]. */
    fun certificatePinner(): CertificatePinner =
        CertificatePinner.Builder()
            .apply { PINS.forEach { add(HOST, it) } }
            .build()
}
