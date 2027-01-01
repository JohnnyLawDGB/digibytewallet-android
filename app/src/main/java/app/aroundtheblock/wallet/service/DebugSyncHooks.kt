package app.aroundtheblock.wallet.service

import app.aroundtheblock.wallet.BuildConfig

/**
 * adb hooks for a device test of a filter-header rebuild (`docs/testing/cf-rebuild-device-run.md`). They act only
 * when the build is debuggable ([BuildConfig.DEBUG] is a compile-time `false` in every release, which drops the
 * property read) AND the property is set. `debug.*` properties need no root and are gone after a reboot.
 *
 * The other hook, `debug.digibyte.cf_rebuild`, is native: `WALLET_DEBUG_HOOKS` in `jni_peer.c`, defined by the debug
 * build type alone.
 */
internal object DebugSyncHooks {
    const val GATE_SHUT = "debug.digibyte.ckpt_shut"

    /** `1`: the transaction checkpoint is refused, as it is for a wallet above the checkpoint limit. */
    fun checkpointGateShut(): Boolean = BuildConfig.DEBUG && isOn(read(GATE_SHUT))

    internal fun isOn(value: String?): Boolean = value?.trim() == "1"

    private fun read(name: String): String? = runCatching {
        val p = ProcessBuilder("getprop", name).redirectErrorStream(true).start()
        p.inputStream.bufferedReader().use { it.readText() }.also { p.waitFor() }
    }.getOrNull()
}
