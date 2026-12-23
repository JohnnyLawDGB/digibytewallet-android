package app.aroundtheblock.wallet.core.network

/**
 * Certificate pins for `id.digistamp.co`, DigiStamp's Digi-ID sign-in host (MARKET-SIGNIN-ID-HOST).
 *
 * The Market's view shows this host's sign-in pages, and the wallet posts the signed Digi-ID answer
 * to it, so it is pinned like [DigistampPins.HOST] and under the same rules: the pins for a host
 * live in exactly one place, and `network_security_config.xml` repeats this list for the WebView
 * (PlatformPinSetParityTest holds the two equal).
 *
 * ITS OWN LIST, though since 2026-12-06 both names serve one certificate (`*.digistamp.co`). Before that
 * each had its own certificate on its own key, issued by different Let's Encrypt intermediates, and they
 * may part again. So a retired list is per host, and the two lists are changed separately.
 *
 * WHAT IS PINNED, and the ROTATION RULE: the same as [DigistampPins]. Let's Encrypt's roots and nothing
 * below them, so a renewal needs no change here.
 *
 * NOTE this host is operated by a third party, so a chain change can arrive without warning. Another
 * authority's certificate exists for this name too: see [DigistampPins].
 */
object DigistampIdPins {
    const val HOST = "id.digistamp.co"

    /** Let's Encrypt's roots, the same four as [DigiScopePins.PINS]. */
    val PINS = listOf(
        "sha256/sCkq5UWXjg+7mKu9lMhhYF5bGLsy7VI/UNW3tccdR7w=", // root, ISRG Root YE
        "sha256/fk6IOKit1ild5647BH06ujSIq5XbCgqlbYl6ANhhi88=", // root, ISRG Root YR
        "sha256/diGVwiVYbubAI3RW4hB9xU8e/CH2GnkuvVFZE8zmgzI=", // root, ISRG Root X2
        "sha256/C5+lpZ7tcVwmwQIMcRtPbsQtWLABXhQzejna0wHFr8M=", // root, ISRG Root X1
    )

    /** Values pinned for THIS host in the past and not to be pinned for it again. Not a list of bad keys. */
    val RETIRED_PINS = listOf(
        "sha256/4dpnWZ66VWKWEIqNBMK+Q1c+aROvD560F9yvVxr6+H4=", // leaf until the 2026-12-06 renewal
        "sha256/rJrhY0aQ+lRNiTAkF/pUyGBO3SpOV49lia1dEwXmmYw=", // leaf since the 2026-12-06 renewal, no longer pinned
        "sha256/brzvtCELCIZUo4sD/qPX0ccRtPsd3DY6RfmxpOU9oB4=", // Let's Encrypt YE1, no longer pinned (sound)
        "sha256/s/tdAOmUzd8syaTuqfgGvFcn6DzA5Cmb+Vby1ST+U3Y=", // Let's Encrypt YE2, until that renewal moved to YE1
    )
}
