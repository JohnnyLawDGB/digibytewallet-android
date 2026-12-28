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
 * WHAT IS PINNED (2026-12-20): Let's Encrypt's roots and nothing below them, as for DigiScope. DigiStamp
 * now answers from Cloudflare, which changes its edge certificates often and on its own schedule, so a
 * pinned leaf or intermediate would go stale every few weeks. Any certificate Let's Encrypt issues for
 * the host is accepted; one from any other authority is refused.
 *
 * ROTATION RULE: a renewal, on a new key or under another intermediate, needs no change here. Change the
 * list only when Let's Encrypt publishes another root ([DigiScopePins] says how one is added) or the host
 * changes issuer. `scripts/check-pins-live.sh` (scheduled in CI) checks the served chain.
 *
 * NOTE this host is operated by a third party, so a chain change can arrive without warning.
 * That is a standing coordination dependency, not a one-time setup step.
 *
 * DigiStamp's sign-in host, `id.digistamp.co`, has its own list, [DigistampIdPins], and retirement is
 * per host: until 2026-12-06 the two had separate certificates on separate keys. Since then both serve
 * one certificate for `*.digistamp.co`, and they may part again.
 *
 * Root YR is here for an RSA certificate on a device that trusts that root directly: the chain then
 * ends there and never reaches X1 ([DigiScopePins] has the derivation).
 *
 * WATCH: on 2026-12-06 a second certificate for the same names
 * was logged from another authority (Google Trust Services). No pin here covers that one. If it is ever
 * served, the marketplace stops loading in the app and the daily check fails. Whether to trust another
 * authority for this host is the owner's decision, not a rotation.
 */
object DigistampPins {
    const val HOST = "assets.digistamp.co"

    /** Let's Encrypt's roots, the same four as [DigiScopePins.PINS]. */
    val PINS = listOf(
        "sha256/sCkq5UWXjg+7mKu9lMhhYF5bGLsy7VI/UNW3tccdR7w=", // root, ISRG Root YE
        "sha256/fk6IOKit1ild5647BH06ujSIq5XbCgqlbYl6ANhhi88=", // root, ISRG Root YR
        "sha256/diGVwiVYbubAI3RW4hB9xU8e/CH2GnkuvVFZE8zmgzI=", // root, ISRG Root X2
        "sha256/C5+lpZ7tcVwmwQIMcRtPbsQtWLABXhQzejna0wHFr8M=", // root, ISRG Root X1
    )

    /** Values pinned here in the past and not to be pinned again. Not a list of bad keys: the host may serve them. */
    val RETIRED_PINS = listOf(
        "sha256/APmRUNe9kpbMkhWTnrdA/3y7EIwNGI9MmDKb/DId08I=", // leaf until the 2026-10-09 renewal
        "sha256/4QRqLjH49bkWbXdyanK3jENaFwUIqL2Lr+bXn1Y9Bcw=", // leaf until the 2026-11-15 renewal
        "sha256/xE7728UUKiYra6OrpskzYbD6XjX5dk++KBIBkSgbshY=", // leaf until the 2026-12-06 renewal
        "sha256/rJrhY0aQ+lRNiTAkF/pUyGBO3SpOV49lia1dEwXmmYw=", // leaf since the 2026-12-06 renewal, no longer pinned
        "sha256/brzvtCELCIZUo4sD/qPX0ccRtPsd3DY6RfmxpOU9oB4=", // Let's Encrypt YE1, no longer pinned (sound, and serving the host on 2026-12-20)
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
