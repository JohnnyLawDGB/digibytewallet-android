package app.aroundtheblock.wallet.core.network

import okhttp3.CertificatePinner

/**
 * Certificate pins for `assets.digistamp.co`.
 *
 * Separate from [DigiScopePins] because they are different hosts on different infrastructure,
 * but held to the same discipline for the same reason: the pin for a host lives in exactly one
 * place. A pin hand-copied into several clients and then updated in only one is what silently
 * killed DigiAsset metadata twice.
 *
 * ROTATION RULE: pin the leaf AND the Let's Encrypt intermediate, so a routine ~90-day leaf
 * renewal does not break pinning, plus the ISRG keys above them (Root YE, Root YR, ISRG Root X2 and X1) as
 * backups, so a renewal on a new key AND a change of intermediate still leaves a pin that matches.
 * The backups trust only certificates Let's Encrypt issues for this host; a failed pin still
 * refuses the connection. When the chain rotates, move the outgoing values into [RETIRED_PINS]
 * and put the new ones in [PINS]. `scripts/check-pins-live.sh` (scheduled in CI) fails when a
 * pinned leaf or intermediate is no longer served.
 *
 * NOTE this host is operated by a third party, so a chain change can arrive without warning.
 * That is a standing coordination dependency, not a one-time setup step.
 *
 * DigiStamp's sign-in host, `id.digistamp.co`, has its own list, [DigistampIdPins], and retirement is
 * per host: until 2026-12-06 the two had separate certificates on separate keys. Since then both serve
 * one certificate for `*.digistamp.co`, and they may part again.
 *
 * Extract current pins with:
 *   openssl s_client -connect assets.digistamp.co:443 -servername assets.digistamp.co \
 *     -showcerts </dev/null 2>/dev/null | \
 *     openssl x509 -pubkey -noout | openssl pkey -pubin -outform der | \
 *     openssl dgst -sha256 -binary | openssl enc -base64
 *
 * Captured 2026-12-20 from the live chain, and the certificate confirmed in the certificate transparency
 * logs (the same SHA-256 fingerprint, 8A66DA4E…9AEBD6). The leaf was replaced on 2026-12-06 by one for
 * `*.digistamp.co` on a new key, issued by YE1 and valid to 2027-03-06; the 2026-11-15 leaf is retired.
 * The ISRG backups kept the host reachable through that change.
 *
 * Root YR is a backup for an RSA certificate on a device that trusts that root directly: the chain then
 * ends there and never reaches X1 (DigiScopePins has the derivation). DigiStamp has used an RSA
 * certificate from this issuer before.
 *
 * WATCH: the host now answers from Cloudflare, and on 2026-12-06 a second certificate for the same names
 * was logged from another authority (Google Trust Services). No pin here covers that one. If it is ever
 * served, the marketplace stops loading in the app and the daily check fails. Whether to trust another
 * authority for this host is the owner's decision, not a rotation.
 */
object DigistampPins {
    const val HOST = "assets.digistamp.co"

    /** Current live chain (leaf + Let's Encrypt intermediate YE1) and the ISRG backups above it. */
    val PINS = listOf(
        "sha256/rJrhY0aQ+lRNiTAkF/pUyGBO3SpOV49lia1dEwXmmYw=", // leaf, CN=digistamp.co (*.digistamp.co)
        "sha256/brzvtCELCIZUo4sD/qPX0ccRtPsd3DY6RfmxpOU9oB4=", // intermediate, Let's Encrypt YE1
        "sha256/sCkq5UWXjg+7mKu9lMhhYF5bGLsy7VI/UNW3tccdR7w=", // backup, ISRG Root YE
        "sha256/fk6IOKit1ild5647BH06ujSIq5XbCgqlbYl6ANhhi88=", // backup, ISRG Root YR
        "sha256/diGVwiVYbubAI3RW4hB9xU8e/CH2GnkuvVFZE8zmgzI=", // backup, ISRG Root X2
        "sha256/C5+lpZ7tcVwmwQIMcRtPbsQtWLABXhQzejna0wHFr8M=", // backup, ISRG Root X1
    )

    /** Pins that were live in the past and must never be re-added. */
    val RETIRED_PINS = listOf(
        "sha256/APmRUNe9kpbMkhWTnrdA/3y7EIwNGI9MmDKb/DId08I=", // leaf until the 2026-10-09 renewal
        "sha256/4QRqLjH49bkWbXdyanK3jENaFwUIqL2Lr+bXn1Y9Bcw=", // leaf until the 2026-11-15 renewal
        "sha256/xE7728UUKiYra6OrpskzYbD6XjX5dk++KBIBkSgbshY=", // leaf until the 2026-12-06 renewal
        "sha256/s/tdAOmUzd8syaTuqfgGvFcn6DzA5Cmb+Vby1ST+U3Y=", // Let's Encrypt YE2, until the 2026-11-15 renewal moved to YE1
    )

    /**
     * The pinner for a client made to reach DigiStamp: these pins, the sign-in host's
     * ([DigistampIdPins], MARKET-SIGNIN-ID-HOST) AND the DigiScope pins ([DigiScopePins]). A pinner
     * set on a client derived from the shared one replaces the shared pinner, so one holding only
     * these pins would let that client reach the DigiScope host — by a redirect, say — with no pin
     * check. OkHttp checks a pinner only for the hosts it holds pins for, so each host's pins change
     * nothing for the others.
     */
    fun certificatePinner(): CertificatePinner =
        CertificatePinner.Builder()
            .apply { PINS.forEach { add(HOST, it) } }
            .apply { DigistampIdPins.PINS.forEach { add(DigistampIdPins.HOST, it) } }
            .apply { DigiScopePins.PINS.forEach { add(DigiScopePins.HOST, it) } }
            .build()
}
