package app.aroundtheblock.wallet.core.tor

import app.aroundtheblock.wallet.core.LogSafe
import android.content.Context
import android.util.Log
import io.matthewnelson.kmp.tor.resource.noexec.tor.ResourceLoaderTorNoExec
import io.matthewnelson.kmp.tor.runtime.Action
import io.matthewnelson.kmp.tor.runtime.RuntimeEvent
import io.matthewnelson.kmp.tor.runtime.TorRuntime
import io.matthewnelson.kmp.tor.runtime.core.OnEvent
import io.matthewnelson.kmp.tor.runtime.core.OnFailure
import io.matthewnelson.kmp.tor.runtime.core.OnSuccess
import io.matthewnelson.kmp.tor.runtime.core.TorEvent
import io.matthewnelson.kmp.tor.runtime.core.config.TorOption
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import io.matthewnelson.kmp.tor.runtime.TorState as KmpTorState

sealed class TorState {
    data object Disabled : TorState()
    data object Starting : TorState()
    data object Connecting : TorState()
    data class Connected(val socksPort: Int) : TorState()
    data class Failed(val reason: String) : TorState()
}

/**
 * Manages Tor lifecycle via kmp-tor no-exec mode (Tor loaded in-process via
 * dlopen of libtorjni.so, not exec'd as a child process). No-exec is required
 * for our uncompressed native-lib packaging (16 KB page-size compatibility) and
 * avoids the SELinux exec-from-data-dir denials newer Android (15/16) enforces.
 *
 * Tor runs in-process but on its own threads — if it fails, the wallet continues
 * functioning normally. SyncService calls [start] before sync when
 * [isEnabled] is true, and on failure falls back to direct connections only
 * after raising the "Tor unavailable" banner ([announceClearnetFallback]).
 */
class TorManager(private val context: Context) {
    // Internal scope for fire-and-forget starts from the UI. Survives
    // ViewModel destruction — Tor bootstrap takes 10-30s and must not be
    // cancelled when the user navigates away from Settings.
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    private val _state = MutableStateFlow<TorState>(TorState.Disabled)
    val state: StateFlow<TorState> = _state.asStateFlow()

    private val _bootstrapProgress = MutableStateFlow(0)
    val bootstrapProgress: StateFlow<Int> = _bootstrapProgress.asStateFlow()

    // The SOCKS listener port, captured from the LISTENERS event. Tor opens this
    // listener EARLY in bootstrap (within seconds), long before it can actually
    // route traffic (circuits aren't built until bootstrap == 100%). We therefore
    // hold the port here and only declare TorState.Connected once BOTH the port is
    // known AND bootstrap has reached 100 — otherwise peer dials through the proxy
    // hang until Tor finishes bootstrapping and the connection watchdog degrades
    // to direct before Tor was ever usable.
    @Volatile private var _socksPort: Int? = null

    /** Emit Connected only when Tor is fully bootstrapped AND its SOCKS listener
     *  is up — i.e. actually able to route. Idempotent. */
    private fun maybeEmitConnected() {
        val port = _socksPort
        if (port != null && _bootstrapProgress.value >= 100 && _state.value !is TorState.Connected) {
            // Connected again: traffic goes through Tor, so an announced fallback is over.
            _clearnetFallbackAnnounced.value = false
            publishPeersRequireTor()
            _state.value = TorState.Connected(port)
            Log.i(TAG, "Tor connected — SOCKS5 on 127.0.0.1:$port (bootstrap 100%)")
        }
    }

    /**
     * True from the moment the wallet has told the user that traffic is going direct (the "Tor
     * unavailable" banner, raised by the sync service when Tor fails to start or its proxy dies)
     * until Tor is connected again. While the user's Tor setting is on, app traffic outside the
     * peer-to-peer core goes direct ONLY while this is true; before it, such traffic waits for
     * Tor and then fails ([TorRoute]). Process-lifetime, like the banner it follows; turning the
     * Tor setting off also ends it.
     */
    private val _clearnetFallbackAnnounced = MutableStateFlow(false)
    val clearnetFallbackAnnounced: StateFlow<Boolean> = _clearnetFallbackAnnounced.asStateFlow()

    /**
     * Record that the clearnet fallback has been announced to the user. Call it only AFTER the
     * banner flag is raised: from this call on, app traffic may go direct. Cleared when Tor
     * reaches Connected again.
     */
    fun announceClearnetFallback() {
        if (!_clearnetFallbackAnnounced.value) Log.w(TAG, "clearnet fallback announced — app traffic may go direct until Tor reconnects")
        _clearnetFallbackAnnounced.value = true
        publishPeersRequireTor()
    }

    /**
     * Whether peer connections must go through Tor: the same rule as [route], for the peer-to-peer
     * core. While true the core dials only through the SOCKS proxy and sends nothing on a
     * connection opened without it, so a peer waits for Tor rather than going direct — including
     * while Tor bootstraps and on a refresh before the proxy is wired.
     */
    val peersRequireTor: Boolean get() = isEnabled && !_clearnetFallbackAnnounced.value

    @Volatile private var peersRequireTorSink: ((Boolean) -> Unit)? = null

    /**
     * Hand [peersRequireTor] to [sink] now and synchronously on every change, so the core never
     * acts on a stale value (the fallback path dials direct right after announcing). The app
     * binds the native core here at process start; JVM tests leave it unbound.
     */
    fun bindPeersRequireTor(sink: (Boolean) -> Unit) {
        peersRequireTorSink = sink
        publishPeersRequireTor()
    }

    // Under the lock so two changes on different threads cannot reach the core out of order.
    @Synchronized private fun publishPeersRequireTor() {
        peersRequireTorSink?.invoke(peersRequireTor)
    }

    /** Where an app-made connection may go right now; see [TorRoute]. */
    fun route(): TorRoute = TorRoute.of(isEnabled, getSocksPort(), _clearnetFallbackAnnounced.value)

    /**
     * [route] as it changes: the current route first, then each new one. For a long-lived
     * connection, which must be closed when the route it was opened on is no longer the route
     * (HUB-WS-TOR); a request asks [route] when it is made and needs no more. Built lazily: the
     * three flows it reads are declared around it.
     */
    val routes: Flow<TorRoute> by lazy {
        combine(_state, _enabled, _clearnetFallbackAnnounced) { state, enabled, fallback ->
            TorRoute.of(enabled, (state as? TorState.Connected)?.socksPort, fallback)
        }.distinctUntilChanged()
    }

    // The install's Tor file. Only the setters of isEnabled and upgradePromptShown write it, and it
    // never leaves this class: a remove or a clear anywhere else would read as a new install at the
    // next launch, which writes Tor off (AppWideSettingsSourceGateTest).
    private val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    private val _enabled = MutableStateFlow(prefs.getBoolean(KEY_ENABLED, false))
    /** The user's Tor setting, as [isEnabled] last wrote it. */
    val enabled: StateFlow<Boolean> = _enabled.asStateFlow()

    private val _settingChanges = MutableStateFlow(0L)
    /**
     * How many times the Tor setting changed value in this process (MARKET-WEBVIEW-TOR). The app's
     * Market follows it: a change, either way, starts the Market over, and the Market does not open
     * while a change is not handled. Counted in [isEnabled]'s setter before [enabled] shows the new
     * value; the Market's reader and the setter's callers are on the main thread, so the file's write
     * and the count land together for them. A write of the value already in force is not a change. Every path that writes the setting goes through that setter,
     * so none has to tell the Market itself.
     */
    val settingChanges: StateFlow<Long> = _settingChanges.asStateFlow()

    var isEnabled: Boolean
        get() = prefs.getBoolean(KEY_ENABLED, false)
        set(value) {
            prefs.edit().putBoolean(KEY_ENABLED, value).apply()
            // Counted before the setting's flow shows the new value (MARKET-WEBVIEW-TOR); the file's
            // edit stays this setter's first statement (AppWideSettingsSourceGateTest).
            if (value != _enabled.value) _settingChanges.update { it + 1 }
            // The setting first, then the fallback: [routes] reads both, and "on, no fallback" in
            // between would report a Blocked route that was never in force (HUB-WS-TOR).
            _enabled.value = value
            // Off: nothing waits for Tor, so an announced fallback is over. Turning Tor back on
            // starts again from "wait for Tor" until it connects or a new banner is raised.
            if (!value) _clearnetFallbackAnnounced.value = false
            publishPeersRequireTor()
        }

    var upgradePromptShown: Boolean
        get() = prefs.getBoolean(KEY_UPGRADE_PROMPT_SHOWN, false)
        set(value) { prefs.edit().putBoolean(KEY_UPGRADE_PROMPT_SHOWN, value).apply() }

    /**
     * A new install's Tor defaults: the setting written off and the old upgrade prompt marked shown.
     * Written only while the setting has never been written, so they can never change a setting that
     * exists: after this, only the user's own switch writes it.
     *
     * Off because Tor is an opt-in (Settings → Network Info) that the app does not promote: privacy by
     * default is the compact-filter sync, which keeps the address set on the device, and IP anonymity
     * is the user's choice to turn on (or Orbot, or a system VPN). See ROADMAP for Tor's disposition.
     *
     * "New install" is read from this file alone, which belongs to the install: there is one Tor
     * setting for every wallet. It used to be read from the wallet database ("no `wallet_config`
     * row"). Since multi-wallet step 1 every wallet has its own database and one just added has no
     * row, so the first launch of an added wallet (adding restarts into it) turned a Tor user's
     * setting off, and every connection after it went direct. The testnet database, a database set
     * aside by recovery or by the crash-loop breaker, a wiped one, and the temporary database a
     * Keystore fault gives a session all read the same way.
     *
     * @return true when this call wrote the defaults: the first launch that found the setting never
     *   written (a new install, or an older one whose owner never touched Tor).
     */
    fun applyNewInstallDefaults(): Boolean {
        if (prefs.contains(KEY_ENABLED)) return false
        isEnabled = false
        upgradePromptShown = true
        return true
    }

    // I2: Nullable backing field instead of `by lazy` so stop() can skip
    // initialization when start() was never called. Uses double-checked locking
    // (same guarantee as the default `lazy` delegate — `@Volatile` is required
    // for DCLP correctness per JLS 17.4 on weak-memory platforms like ARM).
    @Volatile private var _runtime: TorRuntime? = null
    private val runtimeLock = Any()
    private val runtime: TorRuntime
        get() = _runtime ?: synchronized(runtimeLock) {
            _runtime ?: buildRuntime().also { _runtime = it }
        }

    private fun buildRuntime(): TorRuntime {
        val env = TorRuntime.Environment.Builder(
            workDirectory = context.filesDir.resolve("tor"),
            cacheDirectory = context.cacheDir.resolve("tor"),
            loader = ResourceLoaderTorNoExec::getOrCreate
        )

        return TorRuntime.Builder(env) {
            val executor = OnEvent.Executor.Immediate

            // Map kmp-tor STATE events to our TorState + bootstrap progress
            observerStatic(RuntimeEvent.STATE, executor) { kmpState ->
                when (val daemon = kmpState.daemon) {
                    is KmpTorState.Daemon.On -> {
                        // bootstrap is a Byte (0–100), treat as unsigned
                        val progress = daemon.bootstrap.toInt() and 0xFF
                        _bootstrapProgress.value = progress
                        if (progress >= 100) {
                            // Fully bootstrapped — declare Connected if the SOCKS
                            // listener is already up (else LISTENERS will do it).
                            maybeEmitConnected()
                        } else if (_state.value !is TorState.Connected) {
                            _state.value = TorState.Connecting
                        }
                    }
                    is KmpTorState.Daemon.Starting -> {
                        _state.value = TorState.Starting
                    }
                    is KmpTorState.Daemon.Off -> {
                        // Daemon went down — drop the stale SOCKS port so a restart
                        // can't falsely re-emit Connected on an old listener.
                        _socksPort = null
                        // Only reset to Disabled if we didn't already set Failed
                        if (_state.value !is TorState.Failed) {
                            _state.value = TorState.Disabled
                            _bootstrapProgress.value = 0
                        }
                    }
                    is KmpTorState.Daemon.Stopping -> { /* transient — ignore */ }
                }
            }

            // Capture the SOCKS port once Tor has listeners. Do NOT declare
            // Connected here — the listener opens early in bootstrap, before Tor
            // can route. maybeEmitConnected() gates on bootstrap == 100%. Also do
            // NOT force bootstrapProgress to 100 (that was the bug — it made the
            // proxy get wired before circuits existed, so peer dials hung).
            observerStatic(RuntimeEvent.LISTENERS, executor) { listeners ->
                // addr.port is a Port value type — .value extracts the Int
                val addr = listeners.socks.firstOrNull()
                if (addr != null) {
                    _socksPort = addr.port.value
                    maybeEmitConnected()
                }
            }

            observerStatic(RuntimeEvent.ERROR, executor) { t ->
                // Log only — fatal errors also fire Daemon.Off, which the STATE observer handles.
                Log.e(TAG, "Tor runtime error", t)
            }

            // Non-persistent config: SocksPort=auto, SafeSocks=0.
            // ConfigCallback.invoke is an extension on TorConfig.BuilderScope,
            // so 'this' inside the lambda is TorConfig.BuilderScope.
            // configure() is a MEMBER EXTENSION — call it as option.configure { ... }
            //
            // SafeSocks MUST be off here. SafeSocks=1 makes Tor reject any SOCKS5
            // request that carries a raw IP address (the "unsafe" variant that
            // implies the app did its own DNS). The SPV C core only ever dials
            // peers by raw IP (ATYP=IPv4/IPv6 in BRPeer.c's CONNECT), so with
            // SafeSocks=1 Tor instantly rejected every peer dial — the handshake
            // failed (~3ms, REP!=0), the core mapped it to ECONNREFUSED, and the
            // wallet degraded to direct every session (device-confirmed Note 8).
            // SafeSocks only REFUSES an IP-address request after the fact; it does not
            // stop a local name lookup from happening. With it off, keeping lookups off
            // the device's resolver while Tor is on is the app's job, and it is done in
            // each place a lookup could happen: the shared OkHttp client hands host
            // names to Tor unresolved and resolves nothing locally while Tor is on
            // (NetworkModule), the C core skips its seed-name lookup while a SOCKS
            // proxy is set (BRPeerManager.c _BRPeerManagerFindPeers), and an own-node
            // host name is refused rather than resolved while Tor is on (OwnNodeAddress).
            // P2P peers themselves are dialled by IP address.
            config {
                TorOption.__SocksPort.configure { auto() }
                TorOption.SafeSocks.configure(false)
            }

            required(TorEvent.ERR)
            required(TorEvent.WARN)
        }
    }

    /**
     * Start the Tor daemon and wait for a SOCKS port.
     * Returns [TorState.Connected] on success or [TorState.Failed] on error/timeout.
     * - If already connected, returns immediately.
     * - If already starting/connecting, awaits the in-progress bootstrap.
     */
    suspend fun start(): TorState = withContext(Dispatchers.IO) {
        val current = _state.value
        // Already connected — nothing to do.
        if (current is TorState.Connected) return@withContext current
        // Already in progress — wait for the existing bootstrap rather than
        // restarting (which would reset progress and race on startDaemonAsync).
        // Bounded by BOOTSTRAP_TIMEOUT_MS so a stale Starting state from a
        // previous run that never reached terminal can't block this call
        // forever — otherwise every subsequent start() inherits the wedge.
        if (current is TorState.Starting || current is TorState.Connecting) {
            val terminal = withTimeoutOrNull(BOOTSTRAP_TIMEOUT_MS) {
                _state.first {
                    it is TorState.Connected ||
                    it is TorState.Failed ||
                    it is TorState.Disabled
                }
            }
            return@withContext when {
                terminal == null -> {
                    _state.value = TorState.Failed(
                        "Bootstrap timed out (${BOOTSTRAP_TIMEOUT_MS / 1000}s) while awaiting in-progress start"
                    )
                    teardownAfterFailure()
                    _state.value
                }
                terminal is TorState.Disabled ->
                    TorState.Failed("Tor daemon stopped before reaching bootstrap 100%")
                else -> terminal
            }
        }

        _state.value = TorState.Starting
        _bootstrapProgress.value = 0

        try {
            // startDaemonAsync is a member extension on Action.Companion.
            // Bring the companion into scope so the extension resolves.
            with(Action.Companion) { runtime.startDaemonAsync() }

            // Wait up to 90s for a terminal state (Connected, Failed, or Disabled).
            // Disabled during startup means the daemon went down before reaching
            // bootstrap 100% — treat as failure and report faster than the 90s timeout.
            val result = withTimeoutOrNull(BOOTSTRAP_TIMEOUT_MS) {
                _state.first {
                    it is TorState.Connected ||
                    it is TorState.Failed ||
                    it is TorState.Disabled
                }
            }

            when {
                result == null -> {
                    _state.value = TorState.Failed("Bootstrap timed out (${BOOTSTRAP_TIMEOUT_MS / 1000}s)")
                    Log.w(TAG, "Tor bootstrap timed out")
                    teardownAfterFailure()
                }
                result is TorState.Disabled -> {
                    _state.value = TorState.Failed("Tor daemon stopped before reaching bootstrap 100%")
                    Log.w(TAG, "Tor daemon went down during startup")
                    teardownAfterFailure()
                }
            }

            _state.value
        } catch (e: Exception) {
            val reason = e.message ?: "Unknown error"
            _state.value = TorState.Failed(reason)
            Log.e(TAG, "Failed to start Tor: ${LogSafe.text(reason)}", e)
            teardownAfterFailure()
            _state.value
        }
    }

    /**
     * On any startup failure path (timeout, daemon went down before
     * bootstrap, exception during startDaemonAsync), make sure the
     * kmp-tor runtime is fully torn down. Without this, the runtime
     * instance retains its `NetworkObserver` registration with
     * ConnectivityManager — and Android pins our app's UID to a
     * routing table that no longer has a default route, producing
     * `ENETUNREACH` on every subsequent connect (observed 2026-04-25
     * on API 35 emulator after SELinux denials killed Tor's exec
     * helper). Stop the daemon and drop the runtime reference so a
     * later [start] rebuilds it with a fresh network binding.
     */
    private fun teardownAfterFailure() {
        val rt = _runtime ?: return
        try {
            rt.enqueue(
                Action.StopDaemon,
                OnFailure { Log.w(TAG, "post-failure stop failed", it) },
                OnSuccess.noOp(),
            )
        } catch (e: Exception) {
            Log.w(TAG, "teardownAfterFailure: enqueue threw", e)
        }
        synchronized(runtimeLock) { _runtime = null }
        _socksPort = null
        _bootstrapProgress.value = 0
    }

    /**
     * Fire-and-forget start for UI callers (Settings toggle).
     * Launches [start] in TorManager's own scope so it survives ViewModel
     * destruction. State updates are observed via [state] StateFlow.
     */
    fun startAsync() {
        scope.launch { start() }
    }

    /**
     * Stop the Tor daemon. Non-blocking — fires stop request and returns.
     * State resets to [TorState.Disabled] immediately.
     */
    fun stop() {
        _bootstrapProgress.value = 0
        _state.value = TorState.Disabled
        // I2: Guard — only enqueue stop if the runtime was ever initialized.
        // Avoids triggering Tor binary extraction for a daemon that never started.
        _runtime?.enqueue(
            Action.StopDaemon,
            OnFailure { Log.w(TAG, "Stop failed", it) },
            OnSuccess.noOp()
        )
    }

    fun isRunning(): Boolean = _state.value is TorState.Connected

    fun getSocksPort(): Int? = (_state.value as? TorState.Connected)?.socksPort

    companion object {
        private const val TAG = "TorManager"
        private const val BOOTSTRAP_TIMEOUT_MS = 90_000L

        /**
         * The install's Tor settings: one file for every wallet, in no wallet's scope and not
         * network-suffixed. No wallet store or database holds a copy (the Room `torEnabled` column is
         * no longer written), and neither the wipe nor removing a wallet clears it.
         *
         * Internal, so app code cannot name the file or its keys (it does not compile) and reaches
         * the setting only through [isEnabled]. AppWideSettingsSourceGateTest holds the rest of core
         * to the same, and this class to writing the file only in the setters of [isEnabled] and
         * [upgradePromptShown]. Never renamed: a setting under another name reads as never written,
         * and the next launch writes Tor off.
         */
        internal const val PREFS = "dgb_tor"
        internal const val KEY_ENABLED = "tor_enabled"
        internal const val KEY_UPGRADE_PROMPT_SHOWN = "upgrade_prompt_shown"
    }
}
