package app.aroundtheblock.wallet.ui.recovery

import app.aroundtheblock.wallet.BuildConfig

/**
 * Trial of a split sweep that stops on the way (KOMODO-PHRASE): a debug build can be told to fail one of its
 * transactions, so that what the app says and what a second run does can be seen with real coins.
 *
 *     adb shell setprop debug.holdfast.fail_sweep 2    # transaction 2 of a split sweep fails
 *     adb shell setprop debug.holdfast.fail_sweep 0    # off; a reboot also clears it
 *
 * Active only in a debuggable build (`BuildConfig.DEBUG`, false in every release, where the property is not even
 * read). The transaction is signed and then not handed over: nothing of it is registered, saved or published, as
 * when no peer is there, and the ones after it are not tried. Its coins stay reserved for 60 seconds, as after any
 * signature that was not sent, so wait a minute before the second run. A sweep of one transaction never fails here.
 */
internal object SweepTrial {

    const val PROPERTY = "debug.holdfast.fail_sweep"

    /** The hook for `LegacySweepService`, or null, which is the answer in every release build. */
    fun failBroadcast(): ((part: Int, parts: Int) -> Boolean)? =
        failBroadcast(BuildConfig.DEBUG, if (BuildConfig.DEBUG) readProperty() else null)

    /** The decision, apart from BuildConfig and the property, so a test can show both arms. */
    internal fun failBroadcast(debugBuild: Boolean, property: String?): ((part: Int, parts: Int) -> Boolean)? {
        val fails = property?.trim()?.toIntOrNull()?.takeIf { debugBuild && it > 0 } ?: return null
        return { part, _ -> part == fails }
    }

    private fun readProperty(): String? = runCatching {
        ProcessBuilder("getprop", PROPERTY).redirectErrorStream(true).start().inputStream.bufferedReader().use { it.readText() }
    }.getOrNull()
}
