/*
 * ConnectBot: simple, powerful, open-source SSH client for Android
 * Copyright 2025-2026 Kenny Root
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

package org.connectbot.service

import android.app.Service
import android.content.Intent
import android.content.SharedPreferences
import android.content.SharedPreferences.OnSharedPreferenceChangeListener
import android.content.res.Configuration
import android.content.res.Resources
import android.media.AudioAttributes
import android.media.MediaPlayer
import android.net.Network
import android.net.Uri
import android.os.Binder
import android.os.Build
import android.os.IBinder
import android.os.VibrationEffect
import android.os.Vibrator
import android.os.VibratorManager
import android.security.keystore.KeyPermanentlyInvalidatedException
import android.security.keystore.UserNotAuthenticatedException
import com.trilead.ssh2.crypto.PublicKeyUtils
import dagger.hilt.android.AndroidEntryPoint
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.connectbot.R
import org.connectbot.data.ColorSchemeRepository
import org.connectbot.data.HostRepository
import org.connectbot.data.ProfileRepository
import org.connectbot.data.PubkeyRepository
import org.connectbot.data.entity.Host
import org.connectbot.data.entity.Pubkey
import org.connectbot.di.CoroutineDispatchers
import org.connectbot.transport.HeadlessSsh
import org.connectbot.transport.SSH
import org.connectbot.transport.TransportFactory
import org.connectbot.usage.SshSunLink
import org.connectbot.usage.SunSync
import org.connectbot.usage.UsageActions
import org.connectbot.usage.UsageTracker
import org.connectbot.util.PreferenceConstants
import org.connectbot.util.ProviderLoader
import org.connectbot.util.ProviderLoaderListener
import org.connectbot.util.PubkeyUtils
import solutions.ormus.logos.herd.CoreAnswerOnce
import solutions.ormus.logos.herd.CoreConnections
import solutions.ormus.logos.herd.CoreWatchReuse
import solutions.ormus.logos.herd.CoreWatchTarget
import solutions.ormus.logos.herd.HerdAnswer
import solutions.ormus.logos.herd.HerdAnswerOutcome
import solutions.ormus.logos.herd.HerdAttention
import solutions.ormus.logos.herd.HerdNoticeRoute
import solutions.ormus.logos.herd.HerdSession
import solutions.ormus.logos.herd.HerdView
import solutions.ormus.logos.herd.HerdrCommands
import solutions.ormus.logos.herd.HerdrConsole
import solutions.ormus.logos.herd.HerdrConsoleCache
import solutions.ormus.logos.herd.HerdrOpen
import solutions.ormus.logos.push.PushEndpoints
import solutions.ormus.logos.push.PushSyncGate
import solutions.ormus.logos.push.PushSyncRuns
import timber.log.Timber
import java.io.IOException
import java.lang.ref.WeakReference
import java.security.KeyPair
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicLong
import javax.inject.Inject

/**
 * Manager for SSH connections that runs as a service. This service holds a list
 * of currently connected SSH bridges that are ready for connection up to a GUI
 * if needed.
 */
@AndroidEntryPoint
class TerminalManager :
    Service(),
    BridgeDisconnectedListener,
    OnSharedPreferenceChangeListener,
    ProviderLoaderListener {

    private val _bridges = ArrayList<TerminalBridge>()
    private val _bridgesFlow = MutableStateFlow<List<TerminalBridge>>(emptyList())
    val bridgesFlow: StateFlow<List<TerminalBridge>> = _bridgesFlow.asStateFlow()

    private val hostBridgeMap: MutableMap<Host, WeakReference<TerminalBridge>> = HashMap()
    private val nicknameBridgeMap: MutableMap<String, WeakReference<TerminalBridge>> = HashMap()

    private val _disconnected = ArrayList<Host>()
    private val _disconnectedFlow = MutableStateFlow<List<Host>>(emptyList())
    val disconnectedFlow: StateFlow<List<Host>> = _disconnectedFlow.asStateFlow()

    private var disconnectListener: BridgeDisconnectedListener? = null

    /**
     * Report an error from the service layer to be propagated to the UI.
     * This method is thread-safe and can be called from any context.
     *
     * @param error The ServiceError to report
     */
    fun reportError(error: ServiceError) {
        scope.launch {
            _serviceErrors.emit(error)
        }
    }

    private val _hostStatusChanged = MutableSharedFlow<Unit>(replay = 0, extraBufferCapacity = 10)
    val hostStatusChangedFlow: SharedFlow<Unit> = _hostStatusChanged.asSharedFlow()

    private val _serviceErrors =
        MutableSharedFlow<ServiceError>(replay = 0, extraBufferCapacity = 10)
    val serviceErrors: SharedFlow<ServiceError> = _serviceErrors.asSharedFlow()

    private val _loadedKeysChanged =
        MutableSharedFlow<Set<String>>(replay = 1, extraBufferCapacity = 1)
    val loadedKeysChangedFlow: SharedFlow<Set<String>> = _loadedKeysChanged.asSharedFlow()

    // Encrypted keys marked "unlock at startup" that still need a passphrase from the user.
    private val _pendingStartupKeyPrompts = MutableStateFlow<List<Pubkey>>(emptyList())
    val pendingStartupKeyPrompts: StateFlow<List<Pubkey>> = _pendingStartupKeyPrompts.asStateFlow()

    internal val loadedKeypairs: MutableMap<String, KeyHolder> = ConcurrentHashMap()

    internal lateinit var res: Resources

    @Inject
    internal lateinit var hostRepository: HostRepository

    @Inject
    internal lateinit var colorRepository: ColorSchemeRepository

    @Inject
    internal lateinit var profileRepository: ProfileRepository

    @Inject
    internal lateinit var pubkeyRepository: PubkeyRepository

    @Inject
    internal lateinit var prefs: SharedPreferences

    @Inject
    internal lateinit var connectionNotifier: ConnectionNotifier

    @Inject
    internal lateinit var dispatchers: CoroutineDispatchers

    @Inject
    internal lateinit var securePasswordStorage: org.connectbot.util.SecurePasswordStorage

    @Inject
    internal lateinit var usageTracker: UsageTracker

    /** The app's signed-in herdr-core links, one per machine; a core console opens its terminal on one. */
    @Inject
    internal lateinit var coreConnections: CoreConnections

    /** [coreConnections], or null in a test that built the service with no injection. */
    internal val coreConnectionsOrNull: CoreConnections? get() = if (::coreConnections.isInitialized) coreConnections else null

    @Inject
    internal lateinit var sunSync: SunSync

    @Inject
    internal lateinit var pushEndpoints: PushEndpoints
    internal val pushSyncs = PushSyncRuns()

    @Inject
    internal lateinit var herdrConsoles: HerdrConsoleCache

    private val binder: IBinder = TerminalBinder()

    internal lateinit var connectivityMonitor: ConnectivityMonitor

    private var mediaPlayer: MediaPlayer? = null

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    /** Which core blocks a notice button answered, and a lock per terminal: one for every session of this process. */
    internal val coreAnswers = CoreAnswerOnce.shared

    private var idleJob: Job? = null

    // Loads the "unlock at startup" keys; an answer from a notification waits for it.
    private var startupKeys: Job? = null
    private val idleTimeout: Long = 300000 // 5 minutes

    private var vibrator: Vibrator? = null

    @Volatile
    private var wantKeyVibration = false

    private var wantBellVibration = false

    @Volatile
    private var isUiBound = false

    // Host id of the session currently on screen, set by the console UI. Used to
    // suppress agent-attention notifications for the session the user is already
    // looking at. Null when no console is visible.
    @Volatile
    private var visibleHostId: Long? = null

    /** Called by the console UI to mark which session (if any) is on screen. */
    fun setVisibleHost(hostId: Long?) {
        visibleHostId = hostId
    }

    private var resizeAllowed = true

    private var savingKeys = false

    private val pendingReconnect: MutableList<WeakReference<TerminalBridge>> = ArrayList()

    private val nextTemporaryHostId = AtomicLong(-1L)

    internal var hardKeyboardHidden = false

    override fun onCreate() {
        super.onCreate()
        Timber.i("Starting service")

        prefs.registerOnSharedPreferenceChangeListener(this)

        res = resources

        // load all marked pubkeys into memory
        updateSavingKeys()
        startupKeys = scope.launch(dispatchers.io) {
            try {
                val pubkeys = pubkeyRepository.getStartupKeys()
                val encryptedPending = mutableListOf<Pubkey>()
                for (pubkey in pubkeys) {
                    when (val outcome = classifyStartupKey(pubkey, PubkeyUtils::convertToKeyPair)) {
                        is StartupKeyLoadOutcome.Loaded -> addKey(outcome.pubkey, outcome.pair)

                        is StartupKeyLoadOutcome.NeedsPassphrase -> encryptedPending.add(outcome.pubkey)

                        is StartupKeyLoadOutcome.Failed -> {
                            Timber.w("Failed to convert key '%s' to KeyPair: %s", pubkey.nickname, outcome.reason)
                            _serviceErrors.emit(
                                ServiceError.KeyLoadFailed(
                                    keyName = pubkey.nickname,
                                    reason = outcome.reason,
                                ),
                            )
                        }
                    }
                }
                if (encryptedPending.isNotEmpty()) {
                    _pendingStartupKeyPrompts.value = encryptedPending.toList()
                }
            } catch (e: Exception) {
                Timber.e(e, "Failed to load startup keys")
                _serviceErrors.emit(
                    ServiceError.KeyLoadFailed(
                        keyName = "startup keys",
                        reason = e.message ?: "Failed to retrieve keys from database",
                    ),
                )
            }
        }

        vibrator = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            // API 31+ uses VibratorManager
            val manager = getSystemService(VIBRATOR_MANAGER_SERVICE) as? VibratorManager
            manager?.defaultVibrator
        } else {
            // Pre-API 31 uses direct Vibrator service
            @Suppress("Deprecation")
            getSystemService(VIBRATOR_SERVICE) as? Vibrator
        }

        wantKeyVibration = prefs.getBoolean(PreferenceConstants.BUMPY_ARROWS, true)

        wantBellVibration = prefs.getBoolean(PreferenceConstants.BELL_VIBRATE, true)
        enableMediaPlayer()

        hardKeyboardHidden = (
            res.configuration.hardKeyboardHidden ==
                Configuration.HARDKEYBOARDHIDDEN_YES
            )

        val lockingWifi = prefs.getBoolean(PreferenceConstants.WIFI_LOCK, true)

        connectivityMonitor = ConnectivityMonitor(this, lockingWifi)
        connectivityMonitor.init()

        ProviderLoader.load(this, this)

        // A new push endpoint goes to every Herdr host that is connected now.
        scope.launch {
            pushEndpoints.endpoint.drop(1).collect {
                synchronized(_bridges) { _bridges.toList() }.forEach(::syncPushEndpoint)
            }
        }
    }

    private fun updateSavingKeys() {
        savingKeys = prefs.getBoolean(PreferenceConstants.MEMKEYS, true)
    }

    override fun onDestroy() {
        Timber.i("Destroying service")

        scope.cancel()

        stopIdleTimer()

        disconnectAll(excludeLocal = false)

        connectionNotifier.hideRunningNotification(this)

        disableMediaPlayer()

        connectivityMonitor.cleanup()

        super.onDestroy()
    }

    /**
     * Generate a unique negative ID for a temporary host.
     * Temporary hosts use negative IDs to distinguish them from database hosts.
     */
    private fun generateTemporaryHostId(): Long = nextTemporaryHostId.getAndDecrement()

    /**
     * Disconnect all currently connected bridges.
     */
    fun disconnectAll(excludeLocal: Boolean) {
        var tmpBridges: Array<TerminalBridge>? = null

        synchronized(_bridges) {
            if (_bridges.isNotEmpty()) {
                tmpBridges = _bridges.toTypedArray().clone()
            }
        }

        if (tmpBridges != null) {
            // disconnect and dispose of any existing bridges
            for (tmpBridge in tmpBridges) {
                if (excludeLocal && !tmpBridge.isUsingNetwork()) {
                    continue
                }
                tmpBridge.dispatchDisconnect(DisconnectReason.USER_REQUESTED)
            }
        }
    }

    /**
     * Disconnect active bridges and queued reconnects for a database host.
     */
    fun disconnectHost(hostId: Long) {
        val bridges = synchronized(_bridges) {
            _bridges.filter { it.host.id == hostId }
        }

        synchronized(pendingReconnect) {
            pendingReconnect.removeAll { ref ->
                ref.get()?.host?.id == hostId
            }
        }

        for (bridge in bridges) {
            bridge.dispatchDisconnect(DisconnectReason.USER_REQUESTED)
        }
    }

    /**
     * Open a new SSH session using the given parameters.
     */
    private fun openConnection(host: Host): TerminalBridge {
        // throw exception if terminal already open
        if (getConnectedBridge(host) != null) {
            throw IllegalArgumentException("Connection already open for that nickname")
        }

        return startBridge(TerminalBridge(this, host, dispatchers), first = true)
    }

    /**
     * Open one more console on [host], whose post-login attaches [console]'s Herdr session
     * and lands on its workspace ([TerminalBridge.console]); the console already open on
     * that target when there is one. The host's first console stays the one
     * [getConnectedBridge] finds, so the host list and the per-host lookups see it as before.
     */
    fun openHerdrConsole(host: Host, console: HerdrConsole): TerminalBridge = synchronized(_bridges) {
        // One lock from the look-up to the listing (startBridge adds under the same lock, re-entered):
        // two opens of one host at once (a double tap) see each other, and only one is the host's first.
        _bridges.firstOrNull { it.host.id == host.id && it.console == console }?.let { return it }
        val shown = _bridges.firstOrNull { it.host.id == host.id }
        val bridge = TerminalBridge(this, host, dispatchers, console)
        // Out of sight until it is shown: start at the size of the host's first console.
        shown?.let(bridge::sizeLike)
        // With nothing of the host open (a Workspaces key), this console is the host's bridge:
        // the one a nickname or a URI finds, so a later tap on the host reuses the connection.
        startBridge(bridge, first = shown == null)
    }

    /**
     * One more console on [host] that watches the herdr-core terminal [watch] ([TerminalBridge.watch]);
     * the one already watching it when there is one and its session is up. Built as [openHerdrConsole] builds its console.
     */
    fun openCoreWatch(host: Host, watch: CoreWatchTarget): TerminalBridge = synchronized(_bridges) {
        CoreWatchReuse.live(_bridges, host.id, watch.address)?.let { return it }
        // A console whose attach ended (the overlay shows) is closed, not reopened: the tap gets a fresh one.
        CoreWatchReuse.dead(_bridges, host.id, watch.address).forEach { it.dispatchDisconnect(DisconnectReason.USER_REQUESTED) }
        val shown = _bridges.firstOrNull { it.host.id == host.id }
        val bridge = TerminalBridge(this, host, dispatchers, watch = watch)
        shown?.let(bridge::sizeLike)
        // A core terminal has no Herdr TUI: no Herdr key is typed into it, whatever asks.
        bridge.herd?.keysOff = true
        // Never the host's bridge: a tap on the host in the list opens its own shell, not this watch.
        startBridge(bridge, first = false)
    }

    /** Whether [bridge] is what the per-host maps find for its host: its first console, or a console opened with nothing else of the host up. */
    private fun isHostBridge(bridge: TerminalBridge): Boolean = synchronized(_bridges) { hostBridgeMap[bridge.host]?.get() === bridge }

    /**
     * The console of host [hostId] that shows Herdr [session] now ([HerdrOpen.shown]), connected
     * or connecting; null when none is.
     */
    fun consoleFor(hostId: Long, session: String): TerminalBridge? = synchronized(_bridges) {
        _bridges.firstOrNull { it.host.id == hostId && !it.isDisconnected && HerdrOpen.shown(it.console, it.host.postLogin, it.herd?.attached?.value) == session }
    }

    /** Whether any console of host [hostId] is up (connected or connecting). */
    fun hasBridge(hostId: Long): Boolean = synchronized(_bridges) { _bridges.any { it.host.id == hostId && !it.isDisconnected } }

    /** The ids of the saved hosts with a console up. */
    fun connectedHostIds(): Set<Long> = synchronized(_bridges) { _bridges.filter { !it.isDisconnected }.map { it.host.id }.toSet() }

    /** A console a tap asked the console screen to show ([showConsole]), and the view to open over it, if any. */
    data class ShowRequest(val consoleId: Long, val view: HerdView?)

    private val _showConsole = MutableStateFlow<ShowRequest?>(null)

    /**
     * The console a tap asked the console screen to show, by its [TerminalBridge.consoleId], with
     * the Herdr view to open over it, until the screen shows it ([consoleShown]). The route
     * carries the console too; this reaches a console screen that is already up, whose route was
     * read when it opened, and hands the view to the screen that shows the console: a view
     * requested on the session itself could be taken by a console screen on its way out.
     */
    val showConsole: StateFlow<ShowRequest?> = _showConsole.asStateFlow()

    /** Ask the console screen to show [bridge], and [view] over it ([showConsole]). */
    fun requestShow(bridge: TerminalBridge, view: HerdView? = null) {
        _showConsole.value = ShowRequest(bridge.consoleId, view)
    }

    /** The console screen shows the console [consoleId]: the request is taken. */
    fun consoleShown(consoleId: Long) {
        _showConsole.value?.takeIf { it.consoleId == consoleId }?.let { _showConsole.compareAndSet(it, null) }
    }

    /** Watch [watch] on the saved host [hostId] ([openCoreWatch]); null when no such host. */
    suspend fun openCoreWatchForHostId(hostId: Long, watch: CoreWatchTarget): TerminalBridge? {
        val host = hostRepository.findHostById(hostId) ?: return null
        return openCoreWatch(host, watch)
    }

    /** Open [console] on the saved host [hostId] ([openHerdrConsole]); null when no such host. */
    suspend fun openHerdrConsoleForHostId(hostId: Long, console: HerdrConsole): TerminalBridge? {
        val host = hostRepository.findHostById(hostId) ?: return null
        return openHerdrConsole(host, console)
    }

    /** Whether [bridge] is the first console open on its host: the lowest console id among the host's. */
    internal fun isFirstConsole(bridge: TerminalBridge): Boolean = synchronized(_bridges) {
        _bridges.filter { it.host.id == bridge.host.id }.minByOrNull { it.consoleId } === bridge
    }

    /**
     * Keep [consoles] as what [host] lists ([HerdrConsoles.LIST_PATH]), for the surfaces that
     * offer a host's workboards before it connects. A temporary host (a URI open) keeps nothing.
     */
    internal suspend fun rememberHerdrConsoles(host: Host, consoles: List<HerdrConsole>) {
        if (host.id > 0L) herdrConsoles.remember(host.id, consoles)
    }

    /**
     * Whether a console of [bridge]'s host other than [bridge] shows Herdr [session] now:
     * its session is open and its terminal attached that Herdr session.
     */
    fun showsHerdrSession(bridge: TerminalBridge, session: String): Boolean = synchronized(_bridges) {
        _bridges.any { it !== bridge && it.host.id == bridge.host.id && it.isSessionOpen && it.herd?.attached?.value == session }
    }

    // Connect [bridge] and list it; a host's [first] console is also what the per-host maps find.
    private fun startBridge(bridge: TerminalBridge, first: Boolean): TerminalBridge {
        bridge.setOnDisconnectedListener(this)
        bridge.startConnection()

        synchronized(_bridges) {
            _bridges.add(bridge)
            if (first) {
                val wr = WeakReference(bridge)
                hostBridgeMap[bridge.host] = wr
                nicknameBridgeMap[bridge.host.nickname] = wr
            }
            _bridgesFlow.value = _bridges.toList()
        }

        synchronized(_disconnected) {
            _disconnected.remove(bridge.host)
            _disconnectedFlow.value = _disconnected.toList()
        }

        if (bridge.isUsingNetwork()) {
            connectivityMonitor.incRef()
        }

        if (prefs.getBoolean(PreferenceConstants.CONNECTION_PERSIST, true)) {
            connectionNotifier.showRunningNotification(this)
        }

        // also update database with new connected time
        touchHost(bridge.host)

        notifyHostStatusChanged()

        return bridge
    }

    fun getScrollback(): Int {
        var scrollback = 140
        try {
            scrollback = Integer.parseInt(prefs.getString(PreferenceConstants.SCROLLBACK, "140")!!)
        } catch (_: Exception) {
        }
        return scrollback
    }

    /**
     * Open a new connection by reading parameters from the given URI. Follows
     * format specified by an individual transport.
     */
    suspend fun openConnection(uri: Uri): TerminalBridge {
        Timber.d("openConnection: uri=$uri, scheme=${uri.scheme}, fragment=${uri.fragment}")
        val scheme = uri.scheme
            ?: throw IllegalArgumentException("URI must contain a scheme (e.g., 'ssh://', 'telnet://'). URI: $uri")

        val host: Host = TransportFactory.findHost(hostRepository, uri)
            ?: TransportFactory.getTransport(scheme)?.createHost(uri)
            ?: throw IllegalArgumentException("No transport found for scheme '$scheme' in URI: $uri")

        // Assign unique negative ID to temporary hosts (id == 0)
        val finalHost = if (host.id == 0L) {
            host.copy(id = generateTemporaryHostId())
        } else {
            host
        }

        return openConnection(finalHost)
    }

    /**
     * Open a new connection for a host by its database ID.
     * Looks up the host from the repository and creates a connection.
     *
     * @param hostId the database ID of the host to connect to
     * @return TerminalBridge for the connection, or null if host not found
     */
    suspend fun openConnectionForHostId(hostId: Long): TerminalBridge? {
        val host = hostRepository.findHostById(hostId) ?: return null
        return openConnection(host)
    }

    /**
     * Update the last-connected value for the given nickname by passing through
     * to [HostRepository].
     */
    private fun touchHost(host: Host) {
        scope.launch(dispatchers.io) {
            hostRepository.touchHost(host)
        }
    }

    /**
     * Find a connected [TerminalBridge] with the given Host.
     *
     * @param host the Host to search for
     * @return TerminalBridge that uses the Host
     */
    fun getConnectedBridge(host: Host): TerminalBridge? {
        val wr = hostBridgeMap[host]
        return wr?.get()
    }

    /**
     * Find a connected [TerminalBridge] using its nickname.
     *
     * @param nickname
     * @return TerminalBridge that matches nickname
     */
    fun getConnectedBridge(nickname: String?): TerminalBridge? {
        val wr = nicknameBridgeMap[nickname ?: return null]
        return wr?.get()
    }

    /**
     * Called by child bridge when somehow it's been disconnected.
     */
    override fun onDisconnected(bridge: TerminalBridge) {
        var shouldHideRunningNotification = false
        Timber.d("Bridge Disconnected. Removing it.")

        synchronized(_bridges) {
            // remove this bridge from our list
            _bridges.remove(bridge)
            // The endpoint-change collector lists bridges and then starts runs: one for a bridge removed in between would wait
            // for ever, so a removed bridge is forgotten for good.
            pushSyncs.forget(bridge)

            // An extra console of the host is not in the maps: leave the host's first console there.
            if (hostBridgeMap[bridge.host]?.get() === bridge) hostBridgeMap.remove(bridge.host)
            if (nicknameBridgeMap[bridge.host.nickname]?.get() === bridge) nicknameBridgeMap.remove(bridge.host.nickname)

            if (bridge.isUsingNetwork()) {
                connectivityMonitor.decRef()
            }

            if (_bridges.isEmpty() && pendingReconnect.isEmpty()) {
                shouldHideRunningNotification = true
            }

            // pass notification back up to gui
            disconnectListener?.onDisconnected(bridge)
            _bridgesFlow.value = _bridges.toList()
        }

        synchronized(_disconnected) {
            _disconnected.add(bridge.host)
            _disconnectedFlow.value = _disconnected.toList()
        }

        notifyHostStatusChanged()

        if (shouldHideRunningNotification) {
            connectionNotifier.hideRunningNotification(this)
        }
    }

    fun isKeyLoaded(nickname: String): Boolean = loadedKeypairs.containsKey(nickname)

    private fun emitLoadedKeysChanged() {
        scope.launch {
            val keys = HashSet(loadedKeypairs.keys)
            _loadedKeysChanged.emit(keys)
        }
    }

    /**
     * Attempt to unlock an encrypted startup key with the supplied passphrase. On success the
     * key is added to the in-memory cache and removed from [pendingStartupKeyPrompts].
     *
     * @return true if the key was decrypted and loaded, false if the passphrase was wrong or
     *   the key otherwise failed to decode (the key stays in the pending queue).
     */
    fun unlockPendingStartupKey(pubkey: Pubkey, password: String): Boolean {
        val pair = try {
            PubkeyUtils.convertToKeyPair(pubkey, password)
        } catch (_: PubkeyUtils.BadPasswordException) {
            return false
        } catch (e: Exception) {
            Timber.w(e, "Failed to unlock startup key '%s'", pubkey.nickname)
            return false
        } ?: return false

        addKey(pubkey, pair, true)
        removeFromPendingStartupKeys(pubkey)
        return true
    }

    /**
     * Drop an encrypted startup key from [pendingStartupKeyPrompts] without loading it. The
     * key's persisted `startup=true` flag is unaffected; the prompt will re-appear next launch.
     */
    fun dismissPendingStartupKey(pubkey: Pubkey) {
        removeFromPendingStartupKeys(pubkey)
    }

    private fun removeFromPendingStartupKeys(pubkey: Pubkey) {
        _pendingStartupKeyPrompts.value = _pendingStartupKeyPrompts.value.filterNot { it.id == pubkey.id }
    }

    fun addKey(pubkey: Pubkey, pair: KeyPair) {
        addKey(pubkey, pair, false)
    }

    fun addKey(pubkey: Pubkey, pair: KeyPair, force: Boolean) {
        if (!savingKeys && !force) {
            return
        }

        removeKey(pubkey.nickname)

        val sshPubKey = PublicKeyUtils.extractPublicKeyBlob(pair.public)

        val keyHolder = KeyHolder()
        keyHolder.pubkey = pubkey
        keyHolder.pair = pair
        keyHolder.openSSHPubkey = sshPubKey

        loadedKeypairs[pubkey.nickname] = keyHolder

        // Note: Pubkey entity doesn't have lifetime field yet
        // This functionality may need to be re-added if needed

        Timber.d(String.format("Added key '%s' to in-memory cache", pubkey.nickname))
        emitLoadedKeysChanged()
    }

    /**
     * Result of adding a biometric key to the cache.
     */
    sealed class BiometricKeyResult {
        data object Success : BiometricKeyResult()
        data class KeyInvalidated(val message: String) : BiometricKeyResult()
        data class Error(val message: String) : BiometricKeyResult()
    }

    /**
     * Add a biometric key from Android Keystore to in-memory cache.
     * The PrivateKey from Keystore is a proxy that delegates signing to secure hardware.
     * Since biometric auth was just completed, the 30-second signing window is active.
     * The key will be automatically removed when the auth window expires.
     *
     * @return BiometricKeyResult indicating success or failure with reason
     */
    fun addBiometricKey(pubkey: Pubkey, keystoreAlias: String, publicKey: java.security.PublicKey): BiometricKeyResult {
        removeKey(pubkey.nickname)

        // Get the private key reference from Keystore
        // This is a proxy object - actual signing is done in secure hardware
        val keyStore = java.security.KeyStore.getInstance("AndroidKeyStore")
        keyStore.load(null)
        val privateKey = keyStore.getKey(keystoreAlias, null) as? java.security.PrivateKey

        if (privateKey == null) {
            val message = "Failed to get private key from Keystore for alias: $keystoreAlias"
            Timber.e(message)
            return BiometricKeyResult.Error(message)
        }

        // Validate the key by trying to initialize a Signature
        // This will throw if the key is invalidated (e.g., new fingerprint enrolled)
        try {
            val algorithm = when (publicKey) {
                is java.security.interfaces.RSAPublicKey -> "SHA256withRSA"
                is java.security.interfaces.ECPublicKey -> "SHA256withECDSA"
                else -> null
            }
            if (algorithm != null) {
                val signature = java.security.Signature.getInstance(algorithm)
                signature.initSign(privateKey)
            }
        } catch (e: Exception) {
            val cause = e.cause ?: e
            val isKeyInvalidated = cause is KeyPermanentlyInvalidatedException ||
                cause is UserNotAuthenticatedException ||
                e is KeyPermanentlyInvalidatedException ||
                e is UserNotAuthenticatedException
            if (isKeyInvalidated) {
                val message = res.getString(R.string.terminal_auth_biometric_invalidated, pubkey.nickname)
                    ?: "Biometric key '${pubkey.nickname}' has been invalidated. Please generate a new key."
                Timber.e(e, message)
                return BiometricKeyResult.KeyInvalidated(message)
            } else {
                val message = "Failed to validate biometric key '${pubkey.nickname}': ${e.message}"
                Timber.e(e, message)
                return BiometricKeyResult.Error(message)
            }
        }

        // Create a KeyPair that the SSH library can use
        val keyPair = KeyPair(publicKey, privateKey)

        // Extract OpenSSH format public key for SSH authentication
        val sshPubKey = PublicKeyUtils.extractPublicKeyBlob(keyPair.public)

        val keyHolder = KeyHolder()
        keyHolder.pubkey = pubkey
        keyHolder.pair = keyPair // KeyPair with Keystore-backed private key
        keyHolder.openSSHPubkey = sshPubKey
        keyHolder.keystoreAlias = keystoreAlias
        keyHolder.isBiometricKey = true

        // Schedule auto-expiry when biometric auth window closes (30 seconds)
        keyHolder.expiryJob = scope.launch {
            delay(BIOMETRIC_AUTH_VALIDITY_SECONDS * 1000L)
            Timber.d("Biometric auth window expired for key '${pubkey.nickname}', removing from cache")
            removeKey(pubkey.nickname)
        }

        loadedKeypairs[pubkey.nickname] = keyHolder

        Timber.d(
            "Added biometric key '%s' to in-memory cache (expires in %d seconds)",
            pubkey.nickname,
            BIOMETRIC_AUTH_VALIDITY_SECONDS,
        )
        emitLoadedKeysChanged()
        return BiometricKeyResult.Success
    }

    fun removeKey(nickname: String): Boolean {
        val keyHolder = loadedKeypairs.remove(nickname)
        if (keyHolder != null) {
            // Cancel any pending expiry job for biometric keys
            keyHolder.expiryJob?.cancel()
            Timber.d(String.format("Removed key '%s' from in-memory cache", nickname))
            emitLoadedKeysChanged()
            return true
        }
        return false
    }

    fun removeKey(publicKey: ByteArray): Boolean {
        var nickname: String? = null
        for ((key, value) in loadedKeypairs) {
            if (value.openSSHPubkey.contentEquals(publicKey)) {
                nickname = key
                break
            }
        }

        return if (nickname != null) {
            removeKey(nickname)
        } else {
            false
        }
    }

    fun getKey(nickname: String): KeyPair? = loadedKeypairs[nickname]?.pair

    fun getKeyNickname(publicKey: ByteArray): String? {
        for ((key, value) in loadedKeypairs) {
            if (value.openSSHPubkey.contentEquals(publicKey)) {
                return key
            }
        }
        return null
    }

    private fun stopWithDelay() {
        // TODO add in a way to check whether keys loaded are encrypted and only
        // set timer when we have an encrypted key loaded

        if (loadedKeypairs.isNotEmpty()) {
            synchronized(this) {
                idleJob?.cancel()
                idleJob = scope.launch {
                    delay(idleTimeout)
                    Timber.d("Stopping service after timeout of ~%d seconds", idleTimeout / 1000)
                    stopNow()
                }
            }
        } else {
            Timber.d("Stopping service immediately")
            stopSelf()
        }
    }

    fun stopNow() {
        val shouldStop =
            synchronized(_bridges) {
                _bridges.isEmpty()
            }

        if (shouldStop) {
            stopSelf()
        }
    }

    @Synchronized
    private fun stopIdleTimer() {
        idleJob?.cancel()
        idleJob = null
    }

    override fun onProviderLoaderSuccess() {
        Timber.d("Installed crypto provider successfully")
    }

    override fun onProviderLoaderError() {
        Timber.e("Failure while installing crypto provider")
    }

    inner class TerminalBinder : Binder() {
        fun getService(): TerminalManager = this@TerminalManager
    }

    override fun onBind(intent: Intent): IBinder {
        Timber.i("Someone bound to TerminalManager with %s bridges active", bridgesFlow.value.size)
        isUiBound = true
        keepServiceAlive()
        setResizeAllowed(true)
        reconnectDroppedBridges()
        return binder
    }

    /**
     * Make sure we stay running to maintain the bridges. Later [.stopNow] should be called to stop the service.
     */
    private fun keepServiceAlive() {
        stopIdleTimer()
        startService(Intent(this, TerminalManager::class.java))
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ConnectionNotifier.ACTION_HERD_ANSWER) answerHerd(intent)
        /*
         * We want this service to continue running until it is explicitly
         * stopped, so return sticky.
         */
        return START_STICKY
    }

    /**
     * Approve or Deny on a "Needs you" notification (the unlock already passed): send
     * the key over that host's live Herdr side, or, with none, over a short background
     * login ([answerOffline]); then clear or replace the notification.
     */
    private fun answerHerd(intent: Intent) {
        val request = HerdAnswerRequest.from(intent) ?: return
        usageTracker.log(
            when {
                request.option != null -> UsageActions.NOTIFY_OPTION
                request.answer == HerdAnswer.APPROVE -> UsageActions.NOTIFY_APPROVE
                else -> UsageActions.NOTIFY_DENY
            },
        )
        // At the tap, before anything is read: the notice loses its buttons, so a second tap has nothing to press.
        connectionNotifier.showHerdSending(this, request, request.label ?: getString(if (request.answer == HerdAnswer.DENY) R.string.notification_herd_deny else R.string.notification_herd_approve))
        val bridge = synchronized(_bridges) { _bridges.firstOrNull { it.host.id == request.hostId && it.herd != null && !it.isDisconnected } }
        scope.launch {
            try {
                val host = bridge?.host ?: hostRepository.findHostById(request.hostId)
                if (host == null) {
                    // The host row was deleted after the notice was raised: say so, where the tap looked for an answer.
                    connectionNotifier.showHerdHostGone(this@TerminalManager, request)
                } else {
                    val live = bridge?.herd
                    val outcome = when (val plan = HerdOfflineAnswer.plan(live != null, host) { offlineKeys(host) }) {
                        HerdOfflineAnswer.Plan.UseSession -> checkNotNull(live).let { answerOn(it, request) }
                        is HerdOfflineAnswer.Plan.Connect -> answerOffline(host, plan.keys, request)
                        HerdOfflineAnswer.Plan.NeedsApp -> HerdAnswerOutcome.Failed(getString(R.string.notification_herd_needs_app, host.nickname))
                    }
                    connectionNotifier.showHerdAnswer(this@TerminalManager, host, request.session, request.paneId, request.agentKind, outcome)
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                // Nothing may leave the notice on "Sending": say it did not finish.
                Timber.w(e, "Herd answer failed")
                connectionNotifier.showHerdAnswerError(this@TerminalManager, request)
            } finally {
                // Started only for this tap, with nothing to keep alive; also when a step above threw.
                if (bridge == null && !isUiBound) stopNow()
            }
        }
    }

    /**
     * Answer through [herd]: a core agent by its turn and prompt (an option button by its turn and menu), a plain
     * Herdr one by its `state_change_seq` or its prompt. Option buttons are a core notice's only.
     */
    private suspend fun answerOn(herd: HerdSession, request: HerdAnswerRequest): HerdAnswerOutcome {
        request.option?.let { option ->
            return if (request.isCore) herd.answerCoreOption(request.paneId, option, request.turn, request.menu, request.since) else HerdAnswerOutcome.Unproven
        }
        val answer = request.answer ?: return HerdAnswerOutcome.Unproven
        return if (request.isCore) {
            herd.answerCore(request.paneId, answer, request.turn, request.prompt, request.since)
        } else {
            herd.answerShown(request.paneId, answer.key, request.session, request.seq, request.prompt)
        }
    }

    /** The keys [host] logs in with without a prompt, once the startup keys are loaded. */
    private suspend fun offlineKeys(host: Host): List<KeyPair> {
        startupKeys?.join()
        val stored = if (host.pubkeyId >= 0) pubkeyRepository.getById(host.pubkeyId) else null
        return HerdOfflineAnswer.keys(host, loadedKeypairs, stored) { PubkeyUtils.convertToKeyPair(it, null) }
    }

    /**
     * Log in to [host] with [keys] and no terminal, answer through a throwaway Herdr side
     * (which checks the pane is still blocked), and log out. Nothing goes to any PTY.
     */
    private suspend fun answerOffline(host: Host, keys: List<KeyPair>, request: HerdAnswerRequest): HerdAnswerOutcome = withContext(dispatchers.io) {
        usageTracker.log(UsageActions.NOTIFY_ANSWER_CONNECT)
        HeadlessSsh(host, SSH(host, null, this@TerminalManager).HostKeyVerifier(host)).use { ssh ->
            when (val login = ssh.login(keys)) {
                HeadlessSsh.Login.Ok -> answerOn(HerdSession(host.nickname, ssh::exec, sendKeys = {}, scope, dispatchers.io, coreAnswers = coreAnswers), request)
                HeadlessSsh.Login.HostKeyRefused -> HerdAnswerOutcome.Failed(getString(R.string.notification_herd_host_key, host.nickname))
                HeadlessSsh.Login.KeysRefused -> HerdAnswerOutcome.Failed(getString(R.string.notification_herd_keys_refused, host.nickname))
                is HeadlessSsh.Login.Failed -> HerdAnswerOutcome.Failed(getString(R.string.notification_herd_unreachable, host.nickname, login.message))
            }
        }
    }

    override fun onRebind(intent: Intent) {
        super.onRebind(intent)
        Timber.i(
            "Someone rebound to TerminalManager with %d bridges active",
            bridgesFlow.value.size,
        )
        isUiBound = true
        keepServiceAlive()
        setResizeAllowed(true)
        reconnectDroppedBridges()
    }

    override fun onUnbind(intent: Intent): Boolean {
        Timber.i(
            "Someone unbound from TerminalManager with %d bridges active",
            bridgesFlow.value.size,
        )

        isUiBound = false
        setResizeAllowed(true)

        if (bridgesFlow.value.isEmpty()) {
            stopWithDelay()
        }

        return true
    }

    fun tryKeyVibrate() {
        if (wantKeyVibration) {
            vibrate()
        }
    }

    private fun vibrate() {
        vibrator?.let {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) { // O = API 26
                val vibrationEffect = VibrationEffect.createOneShot(
                    VIBRATE_DURATION,
                    VibrationEffect.DEFAULT_AMPLITUDE,
                )
                it.vibrate(vibrationEffect)
            } else {
                // Deprecated path for compatibility with older APIs (pre-API 26)
                @Suppress("DEPRECATION")
                it.vibrate(VIBRATE_DURATION)
            }
        }
    }

    private fun enableMediaPlayer() {
        mediaPlayer = MediaPlayer()

        val volume = prefs.getFloat(
            PreferenceConstants.BELL_VOLUME,
            PreferenceConstants.DEFAULT_BELL_VOLUME,
        )

        val audioAttributes = AudioAttributes.Builder()
            // Use USAGE_NOTIFICATION for sounds that signal an event
            .setUsage(AudioAttributes.USAGE_NOTIFICATION)
            // Use CONTENT_TYPE_SONIFICATION for non-music/non-speech sounds (like notifications or alarms)
            .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION)
            .build()
        mediaPlayer?.setAudioAttributes(audioAttributes)

        val file = res.openRawResourceFd(R.raw.bell)
        try {
            mediaPlayer!!.isLooping = false
            mediaPlayer!!.setDataSource(
                file.fileDescriptor,
                file
                    .startOffset,
                file.length,
            )
            file.close()
            mediaPlayer!!.setVolume(volume, volume)
            mediaPlayer!!.prepare()
        } catch (e: IOException) {
            Timber.e(e, "Error setting up bell media player")
        }
    }

    private fun disableMediaPlayer() {
        if (mediaPlayer != null) {
            mediaPlayer!!.release()
            mediaPlayer = null
        }
    }

    fun playBeep() {
        if (mediaPlayer != null) {
            mediaPlayer!!.seekTo(0)
            mediaPlayer!!.start()
        }

        if (wantBellVibration) {
            vibrate()
        }
    }

    /**
     * A session wants the user's attention — an agent finished a turn (IDLE) or
     * rang the bell (BELL). Notify only when the user is away from it: the app is
     * backgrounded, or a different session is on screen. Tapping the notification
     * jumps straight to that host's console.
     */
    fun onAgentAttention(bridge: TerminalBridge, reason: TerminalBridge.AttentionReason) {
        // A session where Herdr answered notifies from Herdr's own status instead (onHerdNotices).
        if (HerdAttention.bellMayNotify(runsHerdr = bridge.runsHerdr, away = !isOnScreen(bridge))) {
            connectionNotifier.showAgentNotification(this, bridge.host, reason)
        }
    }

    /** Whether [bridge]'s console is what the user is looking at right now. */
    fun isOnScreen(bridge: TerminalBridge): Boolean = isUiBound && bridge.host.id == visibleHostId

    /**
     * Herdr says an agent needs the user or finished (see HerdAttention, which
     * already left out the agent the user is looking at). Called off the main thread.
     */
    fun onHerdNotices(bridge: TerminalBridge, notices: List<HerdAttention.Notice>) {
        // Every console of a machine reads the same default session, and several can attach one named
        // session: one console per machine and session posts, the one on screen first (HerdNoticeRoute).
        val consoles = synchronized(_bridges) { _bridges.toList() }
        notices.forEach { notice ->
            val poster = HerdNoticeRoute.poster(consoles, bridge, notice.session, { it.host }, { it.herd?.attached?.value ?: HerdrCommands.DEFAULT_SESSION }, { it.isSessionOpen }, { isOnScreen(it) })
            if (poster === bridge) connectionNotifier.showHerdNotification(this, bridge.host, notice)
        }
    }

    /**
     * Reconnect sessions that dropped while the app was away (network change,
     * device sleep), so returning to the foreground finds them live again.
     * User-closed sessions are left alone.
     */
    private fun reconnectDroppedBridges() {
        synchronized(_bridges) {
            for (bridge in _bridges) {
                if (bridge.isDisconnected &&
                    bridge.isUsingNetwork() &&
                    bridge.disconnectReason != DisconnectReason.USER_REQUESTED
                ) {
                    requestReconnect(bridge)
                }
            }
        }
    }

    override fun onSharedPreferenceChanged(
        sharedPreferences: SharedPreferences,
        key: String?,
    ) {
        if (PreferenceConstants.BELL == key) {
            val wantAudible = sharedPreferences.getBoolean(PreferenceConstants.BELL, true)
            if (wantAudible && mediaPlayer == null) {
                enableMediaPlayer()
            } else if (!wantAudible && mediaPlayer != null) {
                disableMediaPlayer()
            }
        } else if (PreferenceConstants.BELL_VOLUME == key) {
            if (mediaPlayer != null) {
                val volume = sharedPreferences.getFloat(
                    PreferenceConstants.BELL_VOLUME,
                    PreferenceConstants.DEFAULT_BELL_VOLUME,
                )
                mediaPlayer!!.setVolume(volume, volume)
            }
        } else if (PreferenceConstants.BELL_VIBRATE == key) {
            wantBellVibration = sharedPreferences.getBoolean(PreferenceConstants.BELL_VIBRATE, true)
        } else if (PreferenceConstants.BUMPY_ARROWS == key) {
            wantKeyVibration = sharedPreferences.getBoolean(PreferenceConstants.BUMPY_ARROWS, true)
        } else if (PreferenceConstants.WIFI_LOCK == key) {
            val lockingWifi = prefs.getBoolean(PreferenceConstants.WIFI_LOCK, true)
            connectivityMonitor.setWantWifiLock(lockingWifi)
        } else if (PreferenceConstants.MEMKEYS == key) {
            updateSavingKeys()
        } else if (PreferenceConstants.PLANET == key) {
            // The default terminal scheme is drawn in the planet: repaint the open sessions.
            synchronized(_bridges) { _bridges.toList() }.forEach { it.refreshPlanetColors() }
        }
    }

    /**
     * Allow [TerminalBridge] to resize when the parent has changed.
     * @param resizeAllowed
     */
    fun setResizeAllowed(resizeAllowed: Boolean) {
        this.resizeAllowed = resizeAllowed
    }

    fun isResizeAllowed(): Boolean = resizeAllowed

    class KeyHolder {
        var pubkey: Pubkey? = null
        var pair: KeyPair? = null
        var openSSHPubkey: ByteArray? = null

        // For biometric keys stored in Android Keystore
        var keystoreAlias: String? = null
        var isBiometricKey: Boolean = false

        // Job to auto-expire biometric keys after auth window closes
        var expiryJob: Job? = null
    }

    /**
     * Called when connectivity to a network is lost.
     * Starts grace period for bridges using this network.
     */
    fun onConnectivityLost(network: Network, lostIpAddresses: Set<String>) {
        Timber.d("Network lost ($network) - checking bridges for impact")
        scope.launch(dispatchers.io) {
            synchronized(_bridges) {
                for (bridge in _bridges) {
                    if (bridge.isUsingNetwork()) {
                        bridge.onNetworkLost(network, lostIpAddresses)
                    }
                }
            }
        }
    }

    /**
     * Called when connectivity to the network is restored.
     * Checks IP addresses and either resumes or reconnects bridges.
     */
    fun onConnectivityRestored() {
        Timber.d("Network restored - checking IP addresses for grace period bridges")
        scope.launch(dispatchers.io) {
            val newNetworkInfo = connectivityMonitor.getCurrentNetworkInfo()

            if (newNetworkInfo == null) {
                Timber.w("Network restored but no network info available")
                return@launch
            }

            // Notify bridges in grace period
            synchronized(_bridges) {
                for (bridge in _bridges) {
                    if (bridge.isInGracePeriod()) {
                        bridge.onNetworkRestored(newNetworkInfo)
                    }
                }
            }

            // Also handle normal pending reconnects (for already-disconnected bridges)
            reconnectPending()
        }
    }

    /**
     * Insert request into reconnect queue to be executed either immediately
     * or later when connectivity is restored depending on whether we're
     * currently connected.
     *
     * @param bridge the TerminalBridge to reconnect when possible
     */
    fun requestReconnect(bridge: TerminalBridge) {
        synchronized(pendingReconnect) {
            pendingReconnect.add(WeakReference(bridge))
            if (!bridge.isUsingNetwork() ||
                connectivityMonitor.getCurrentNetworkInfo()?.isConnected == true
            ) {
                reconnectPending()
            }
        }
    }

    /** Whether the phone has a connected network now. */
    fun isNetworkUp(): Boolean = connectivityMonitor.getCurrentNetworkInfo()?.isConnected == true

    /**
     * Reconnect all bridges that were pending a reconnect when connectivity
     * was lost.
     */
    private fun reconnectPending() {
        synchronized(pendingReconnect) {
            for (ref in pendingReconnect) {
                val bridge = ref.get() ?: continue
                bridge.startConnection()
            }
            pendingReconnect.clear()
        }
    }

    /** Usage log and Sun upload hooks; no-ops when the service was built without injection (tests). */
    internal fun onSessionConnecting(bridge: TerminalBridge) {
        if (::usageTracker.isInitialized) usageTracker.sessionConnecting(bridge, bridge.runsHerdr)
    }

    internal fun onSessionOpened(bridge: TerminalBridge) {
        if (::usageTracker.isInitialized) usageTracker.sessionOpened(bridge, bridge.runsHerdr)
        // An extra console beside the host's bridge: that bridge already syncs usage and the push
        // endpoint. A console that is the host's bridge (a Workspaces key with nothing open) does it.
        if (bridge.console != null && !isHostBridge(bridge)) return
        if (::sunSync.isInitialized) sunSync.onSessionOpen(bridge, bridge.host, (bridge.transport as? SSH)?.let(::SshSunLink))
        if (::pushEndpoints.isInitialized) syncPushEndpoint(bridge)
    }

    /**
     * Write this phone's push endpoint into [bridge]'s host once Herdr answers there, by its TUI snapshot or a
     * herdr-core read (a host without Herdr never pushes), over an exec channel beside the PTY.
     */
    private fun syncPushEndpoint(bridge: TerminalBridge) {
        val herd = bridge.herd ?: return
        // No time limit: it waits as long as the connection lives (a herdr-core read may come late, or the setting be
        // turned on later), and ends with it ([onSessionClosed]) or with the next connection of that bridge.
        pushSyncs.start(bridge, scope) {
            withContext(dispatchers.io) {
                PushSyncGate.waitForHerdr(herd.snapshot, herd.coreRead)
                val ssh = (bridge.transport as? SSH)?.takeIf { it.isConnected() } ?: return@withContext
                if (pushEndpoints.endpoint.value == null && pushEndpoints.previous == null) return@withContext
                if (pushEndpoints.syncTo(bridge.host.nickname, ssh::execDetailed)) usageTracker.log(UsageActions.PUSH_HOST_SYNCED)
            }
        }
    }

    /** Log a control a session raised itself (the Herdr connect picker). */
    internal fun logUsage(actionId: String) {
        if (::usageTracker.isInitialized) usageTracker.log(actionId)
    }

    internal fun onSessionClosed(bridge: TerminalBridge, reason: DisconnectReason) {
        pushSyncs.stop(bridge)
        if (::usageTracker.isInitialized) usageTracker.sessionClosed(bridge, bridge.runsHerdr, reason.name)
        if (::sunSync.isInitialized) sunSync.onSessionClosed(bridge)
    }

    /**
     * Notify that a bridge's connection state has changed (connected or disconnected-but-staying).
     * Called by [TerminalBridge] so the UI can recompose with fresh state.
     */
    fun notifyBridgeStateChanged() {
        notifyHostStatusChanged()
    }

    private fun notifyHostStatusChanged() {
        scope.launch {
            _hostStatusChanged.emit(Unit)
        }
    }

    companion object {
        const val TAG = "CB.TerminalManager"

        const val VIBRATE_DURATION: Long = 30

        // Must match AUTH_VALIDITY_DURATION_SECONDS in BiometricKeyManager
        const val BIOMETRIC_AUTH_VALIDITY_SECONDS = 30
    }
}
