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
 * ROTATION RULE (the same as [DigistampPins]): pin the leaf AND the Let's Encrypt intermediate, so a
 * routine ~90-day leaf renewal does not break pinning, plus the ISRG keys above them (Root YE, Root YR,
 * ISRG Root X2 and X1) as backups, so a renewal on a new key AND a change of intermediate still leaves a
 * pin that matches. The backups trust only certificates Let's Encrypt issues for this host; a failed
 * pin still refuses the connection. When the chain rotates, move the outgoing values into
 * [RETIRED_PINS] and put the new ones in [PINS]. `scripts/check-pins-live.sh` (scheduled in CI) fails
 * when a pinned leaf or intermediate is no longer served.
 *
 * NOTE this host is operated by a third party, so a chain change can arrive without warning.
 *
 * Extract current pins with (one value per served certificate; the script above does the same):
 *   openssl s_client -connect id.digistamp.co:443 -servername id.digistamp.co \
 *     -showcerts </dev/null 2>/dev/null | \
 *     openssl x509 -pubkey -noout | openssl pkey -pubin -outform der | \
 *     openssl dgst -sha256 -binary | openssl enc -base64
 *
 * Captured 2026-12-20 from the live chain (leaf CN=digistamp.co for `*.digistamp.co`, issued by YE1 on
 * 2026-12-06, valid to 2027-03-06), and the certificate confirmed in the certificate transparency logs
 * (the same SHA-256 fingerprint, 8A66DA4E…9AEBD6). The 2026-11-06 leaf and YE2 are retired here. Root
 * YR is a backup, and another authority's certificate exists for this name too: see [DigistampPins].
 */
object DigistampIdPins {
    const val HOST = "id.digistamp.co"

    /** Current live chain (leaf + Let's Encrypt intermediate YE1) and the ISRG backups above it. */
    val PINS = listOf(
        "sha256/rJrhY0aQ+lRNiTAkF/pUyGBO3SpOV49lia1dEwXmmYw=", // leaf, CN=digistamp.co (*.digistamp.co)
        "sha256/brzvtCELCIZUo4sD/qPX0ccRtPsd3DY6RfmxpOU9oB4=", // intermediate, Let's Encrypt YE1
        "sha256/sCkq5UWXjg+7mKu9lMhhYF5bGLsy7VI/UNW3tccdR7w=", // backup, ISRG Root YE
        "sha256/fk6IOKit1ild5647BH06ujSIq5XbCgqlbYl6ANhhi88=", // backup, ISRG Root YR
        "sha256/diGVwiVYbubAI3RW4hB9xU8e/CH2GnkuvVFZE8zmgzI=", // backup, ISRG Root X2
        "sha256/C5+lpZ7tcVwmwQIMcRtPbsQtWLABXhQzejna0wHFr8M=", // backup, ISRG Root X1
    )

    /** Pins that were live for THIS host in the past and must never be re-added for it. */
    val RETIRED_PINS = listOf(
        "sha256/4dpnWZ66VWKWEIqNBMK+Q1c+aROvD560F9yvVxr6+H4=", // leaf until the 2026-12-06 renewal
        "sha256/s/tdAOmUzd8syaTuqfgGvFcn6DzA5Cmb+Vby1ST+U3Y=", // Let's Encrypt YE2, until that renewal moved to YE1
    )
}
