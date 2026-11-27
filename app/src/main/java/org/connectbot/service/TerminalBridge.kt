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

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.graphics.Paint
import android.graphics.Typeface
import android.net.Network
import android.os.SystemClock
import androidx.compose.ui.graphics.Color
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import org.connectbot.R
import org.connectbot.data.entity.Host
import org.connectbot.data.entity.PortForward
import org.connectbot.data.entity.Profile
import org.connectbot.di.CoroutineDispatchers
import org.connectbot.terminal.DelKeyMode
import org.connectbot.terminal.ProgressState
import org.connectbot.terminal.TerminalEmulator
import org.connectbot.terminal.TerminalEmulatorFactory
import org.connectbot.terminal.UrlScanScope
import org.connectbot.terminal.VTermKey
import org.connectbot.transport.AbsTransport
import org.connectbot.transport.CommandOutput
import org.connectbot.transport.SSH
import org.connectbot.transport.TransportFactory
import org.connectbot.usage.UsageActions
import org.connectbot.util.HostConstants
import org.connectbot.util.PreferenceConstants
import org.connectbot.util.TerminalText
import solutions.ormus.logos.herd.ConnectText
import solutions.ormus.logos.herd.CoreCompose
import solutions.ormus.logos.herd.CoreSeen
import solutions.ormus.logos.herd.CoreSend
import solutions.ormus.logos.herd.CoreWatch
import solutions.ormus.logos.herd.CoreWatchTarget
import solutions.ormus.logos.herd.Herd
import solutions.ormus.logos.herd.HerdSession
import solutions.ormus.logos.herd.HerdrAction
import solutions.ormus.logos.herd.HerdrCommands
import solutions.ormus.logos.herd.HerdrConsole
import solutions.ormus.logos.herd.HerdrConsoles
import solutions.ormus.logos.herd.HerdrDrop
import solutions.ormus.logos.herd.HerdrJump
import solutions.ormus.logos.herd.HerdrKey
import solutions.ormus.logos.herd.HerdrLanding
import solutions.ormus.logos.herd.HerdrOnScreen
import solutions.ormus.logos.herd.HerdrReattach
import solutions.ormus.logos.herd.HerdrSessions
import solutions.ormus.logos.herd.HerdrTermKey
import solutions.ormus.logos.herd.HerdrWorkspacePicker
import solutions.ormus.logos.herd.JumpTarget
import solutions.ormus.logos.herd.PasteOutcome
import solutions.ormus.logos.herd.PasteUpload
import solutions.ormus.logos.herd.SendResult
import solutions.ormus.logos.herd.WorkspaceChoice
import solutions.ormus.logos.herd.WorkspacePick
import solutions.ormus.logos.home.HomeStart
import solutions.ormus.logos.terminal.BracketedPaste
import solutions.ormus.logos.terminal.TerminalArrow
import solutions.ormus.logos.terminal.TerminalMouse
import timber.log.Timber
import java.io.IOException
import java.nio.charset.Charset
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicLong

data class AuthBanner(
    val id: Long,
    val sourceName: String,
    val message: String,
    val urls: List<String>,
    val languageTag: String?,
)

internal class AuthBannerQueue {
    private val authBannerIds = AtomicLong()
    private val _authBanners = MutableStateFlow<List<AuthBanner>>(emptyList())
    val authBanners: StateFlow<List<AuthBanner>> = _authBanners.asStateFlow()

    fun enqueue(
        sourceName: String,
        message: String,
        urls: List<String>,
        languageTag: String?,
    ) {
        if (urls.isEmpty()) return

        val banner = AuthBanner(
            id = authBannerIds.incrementAndGet(),
            sourceName = sourceName,
            message = message,
            urls = urls,
            languageTag = languageTag,
        )
        _authBanners.update { list ->
            if (list.any { it.sourceName == sourceName && it.message == message }) {
                list
            } else {
                (list + banner).takeLast(MAX_AUTH_BANNERS)
            }
        }
    }

    fun dismiss(id: Long) {
        _authBanners.update { list -> list.filterNot { it.id == id } }
    }

    fun dismissFrom(sourceName: String) {
        _authBanners.update { list -> list.filterNot { it.sourceName == sourceName } }
    }

    private companion object {
        private const val MAX_AUTH_BANNERS = 10
    }
}

/**
 * Provides a bridge between a MUD terminal buffer and a possible TerminalView.
 * This separation allows us to keep the TerminalBridge running in a background
 * service. A TerminalView shares down a bitmap that we can use for rendering
 * when available.
 *
 * This class also provides SSH hostkey verification prompting, and password
 * prompting.
 */
@Suppress("DEPRECATION") // for ClipboardManager
class TerminalBridge {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    private sealed class TransportOperation {
        data class WriteData(val data: ByteArray) : TransportOperation()
        data class SetDimensions(val columns: Int, val rows: Int, val width: Int, val height: Int) : TransportOperation()
        data object Flush : TransportOperation()
    }

    private val transportOperations = Channel<TransportOperation>(Channel.UNLIMITED)

    var color: IntArray = IntArray(0)

    var defaultFg = HostConstants.DEFAULT_FG_COLOR
    var defaultBg = HostConstants.DEFAULT_BG_COLOR

    // Store color scheme info for reapplication
    private var currentColorSchemeId: Long = -1L
    private var fullColorPalette: IntArray = IntArray(0)

    // Profile observation
    private var currentProfileId: Long? = null
    private var profileObservationJob: Job? = null

    val manager: TerminalManager

    var host: Host

    private val dispatchers: CoroutineDispatchers

    /* package */
    var transport: AbsTransport? = null

    val defaultPaint: Paint

    private var relay: Relay? = null

    private val emulation: String?
    private val scrollback: Int
    private val encoding: String

    /** Font family from profile for terminal display */
    val fontFamily: String?

    /** Force size rows from profile (null = auto-size) */
    var profileForceSizeRows: Int? = null
        private set

    /** Force size columns from profile (null = auto-size) */
    var profileForceSizeColumns: Int? = null
        private set

    /** DEL key mode from profile */
    private val _delKeyModeFlow = MutableStateFlow<DelKeyMode>(DelKeyMode.Delete)
    val delKeyModeFlow: StateFlow<DelKeyMode> = _delKeyModeFlow.asStateFlow()

    // Terminal emulator from ConnectBot Terminal library
    val terminalEmulator: TerminalEmulator

    /**
     * Callback invoked when text input dialog is requested (e.g., from camera button)
     */
    var onTextInputRequested: (() -> Unit)? = null

    private val _bellEvents = MutableSharedFlow<Unit>(replay = 0, extraBufferCapacity = 10)
    val bellEvents: SharedFlow<Unit> = _bellEvents.asSharedFlow()

    private val _networkStatusMessages = MutableSharedFlow<String>(replay = 0, extraBufferCapacity = 10)
    val networkStatusMessages: SharedFlow<String> = _networkStatusMessages.asSharedFlow()

    private val authBannerQueue = AuthBannerQueue()
    val authBanners: StateFlow<List<AuthBanner>> = authBannerQueue.authBanners

    // Progress state for OSC 9;4 progress reporting
    data class ProgressInfo(val state: ProgressState, val progress: Int)
    private val _progressState = MutableStateFlow<ProgressInfo?>(null)
    val progressState: StateFlow<ProgressInfo?> = _progressState.asStateFlow()

    // Rolling preview of the latest non-blank line printed in this session,
    // shown in the session drawer so each row hints at what is going on (e.g.
    // what Claude / Grok / Codex is doing). Fed from the decoded output stream
    // in Relay; escape and control sequences are stripped to a plain line.
    private val _activityPreview = MutableStateFlow("")
    val activityPreview: StateFlow<String> = _activityPreview.asStateFlow()
    private val activityBuffer = StringBuilder()

    // Rolling plain-text transcript of the same decoded output (last
    // TranscriptBuffer.DEFAULT_MAX_LINES lines), for the full-screen output reader.
    private val transcript = TranscriptBuffer()

    // The mouse reports the program in the terminal asked for, from the same output, so a
    // tap can reach it as a click (mouseClick).
    private val mouse = TerminalMouse()

    // Whether the Herdr client is what the terminal shows, from the same output.
    private val herdrScreen = HerdrOnScreen(mouse)

    /** Whether the Herdr client is on the terminal now: keys for it land in Herdr, not in a shell. */
    val herdrOnScreen: Boolean
        get() = herdrScreen.active

    // The lines this bridge printed for the current connection attempt
    // ("Connecting to…", host key, auth methods tried, errors). Kept after the
    // session opens, unlike localOutput, so "Copy details" can include them.
    private val connectionLog = TranscriptBuffer(maxLines = CONNECTION_LOG_MAX_LINES, maxChars = CONNECTION_LOG_MAX_CHARS)

    /** First exception seen on the current connection attempt, for diagnostics. */
    @Volatile
    var lastFailure: Throwable? = null
        private set

    /** Epoch millis of the most recent disconnect, or null while never disconnected. */
    @Volatile
    var disconnectedAt: Long? = null
        private set

    // Agent-attention detection: why a session wants the user's eyes.
    enum class AttentionReason { IDLE, BELL }

    // Output seen since the last IDLE attention fired; gates idle so trivial
    // blips (key echo, a prompt redraw) don't ping. Guarded by activityBuffer.
    private var bytesSinceAttention = 0L
    private var idleJob: Job? = null

    var disconnected = false
        private set
    var connecting = false
        private set
    var disconnectReason: DisconnectReason = DisconnectReason.UNKNOWN
        private set
    private var awaitingClose = false

    private var forcedSize = false

    // Network state tracking for grace period
    private data class NetworkState(
        val ipAddresses: Set<String>,
        val networkId: String,
    )

    private var lastKnownNetworkState: NetworkState? = null
    private var networkGracePeriodJob: Job? = null
    private var inGracePeriod: Boolean = false

    private val keyListener: TerminalKeyListener

    var charWidth = -1
    var charHeight = -1
    private var charTop = -1

    private var fontSizeSp: Float = DEFAULT_FONT_SIZE_SP.toFloat()
    private val _fontSizeFlow = MutableStateFlow(-1f)
    val fontSizeFlow: StateFlow<Float> = _fontSizeFlow.asStateFlow()

    @Deprecated("Use fontSizeFlow instead")
    private val fontSizeChangedListeners: MutableList<FontSizeChangedListener>

    private val localOutput: MutableList<String>

    /**
     * Flag indicating if we should perform a full-screen redraw during our next
     * rendering pass.
     */
    private var fullRedraw = false

    val promptManager = PromptManager()

    /**
     * The Herdr side of this session (live agent snapshot, command sheet actions)
     * when the host's post-login command runs Herdr over SSH; null otherwise.
     */
    var herd: HerdSession? = null
        private set

    /**
     * Set on an extra console of a Herdr host ([TerminalManager.openHerdrConsole]): the
     * session it attaches and the workspace it lands on. Null on a host's first console,
     * which attaches through the connect picker as before.
     */
    val console: HerdrConsole?

    /**
     * Set on a console that shows a herdr-core terminal ([TerminalManager.openCoreWatch]): it attaches
     * the terminal as the phone's own view, at the console's font ([CoreWatch.attachCommand]).
     */
    val watch: CoreWatchTarget?

    /** What this console's SSH session runs in place of a shell: the attach of [watch]; null runs the shell. */
    val sessionCommand: String? get() = watch?.let { CoreWatch.sessionCommand(it.address) }

    // A core console shows no sign-in lines unless a prompt or a failure needs them (ConnectText).
    private val connectText by lazy { ConnectText(quiet = watch != null) }

    /** This console's id, unique while the app runs: two consoles of one host share the host's id. */
    val consoleId: Long = nextConsoleId.incrementAndGet()

    /**
     * Give this console's terminal [other]'s size, before it connects: an extra console that
     * opens out of sight then attaches at the size of the console on screen, not 80x24.
     */
    fun sizeLike(other: TerminalBridge) {
        val size = other.terminalEmulator.dimensions
        if (size.rows > 0 && size.columns > 0) terminalEmulator.resize(size.rows, size.columns)
    }

    private val disconnectListeners = CopyOnWriteArrayList<BridgeDisconnectedListener>()

    // One reconnect with no tap after a dropped link (see AutoReconnect).
    private val autoReconnect: AutoReconnect

    /**
     * Create new terminal bridge with following parameters. We will immediately
     * launch thread to start SSH connection and handle any hostkey verification
     * and password authentication.
     */
    constructor(manager: TerminalManager, host: Host, dispatchers: CoroutineDispatchers, console: HerdrConsole? = null, watch: CoreWatchTarget? = null) {
        this.manager = manager
        this.host = host
        this.dispatchers = dispatchers
        this.console = console
        this.watch = watch
        autoReconnect = AutoReconnect(scope, dispatchers, SystemClock::elapsedRealtime) {
            // A tap on Reconnect in the meantime already started one.
            if (disconnected && !connecting) {
                manager.logUsage(UsageActions.SESSION_AUTO_RECONNECT)
                manager.requestReconnect(this)
            }
        }

        // Load profile for this host (always returns a profile, defaulting to Default profile)
        val profile = manager.profileRepository.getByIdOrDefaultBlocking(host.profileId)
        currentProfileId = host.profileId

        emulation = profile.emulation
        scrollback = manager.getScrollback()

        // create our default paint
        defaultPaint = Paint()
        defaultPaint.isAntiAlias = true
        defaultPaint.typeface = Typeface.MONOSPACE
        defaultPaint.isFakeBoldText = true // more readable?

        localOutput = mutableListOf()

        // A prompt during the login (a new host key, a passphrase) needs the lines that explain it.
        if (watch != null) {
            scope.launch { promptManager.promptState.collect { if (it != null) revealConnectText() } }
        }

        fontSizeChangedListeners = mutableListOf()

        // Store encoding and font family from profile for later use
        encoding = profile.encoding
        fontFamily = profile.fontFamily

        // Every SSH session gets a Herdr side: it polls once the session is up, and a
        // host counts as running Herdr as soon as a snapshot answers, whatever its
        // post-login command says. Where Herdr is missing, the monitor backs off to
        // about one try a minute.
        herd = if (host.protocol == "ssh") newHerdSession() else null
        // An extra console shows its own session from the start (its name and its swipes).
        console?.let { herd?.attach(it.session) }

        // Store force size from profile
        profileForceSizeRows = profile.forceSizeRows
        profileForceSizeColumns = profile.forceSizeColumns

        // Set DEL key mode from profile
        _delKeyModeFlow.value = delKeyModeFromProfile(profile)

        // Use settings from profile
        var fontSizeSp = profile.fontSize
        if (fontSizeSp <= 0) {
            fontSizeSp = DEFAULT_FONT_SIZE_SP
        }
        setFontSize(fontSizeSp.toFloat())

        // Load color scheme from profile
        currentColorSchemeId = profile.colorSchemeId
        fullColorPalette = manager.colorRepository.getColorsForSchemeBlocking(profile.colorSchemeId)
        val defaults = manager.colorRepository.getDefaultColorsForSchemeBlocking(profile.colorSchemeId)
        defaultFg = defaults[0]
        defaultBg = defaults[1]

        // Get actual RGB colors for the default foreground/background indices
        val defaultFgColor = fullColorPalette[defaultFg]
        val defaultBgColor = fullColorPalette[defaultBg]

        // Initialize TerminalEmulator with colors from scheme
        // Note: We pass the actual RGB colors (not indices) wrapped in Color objects
        terminalEmulator = TerminalEmulatorFactory.create(
            initialRows = 24, // Will be resized when view is attached
            initialCols = 80,
            defaultForeground = Color(defaultFgColor),
            defaultBackground = Color(defaultBgColor),
            onKeyboardInput = { data ->
                transportOperations.trySend(TransportOperation.WriteData(data))
            },
            onBell = {
                scope.launch {
                    _bellEvents.emit(Unit)
                }
                // The bell almost always means "your turn" from an agent — route
                // it to the manager, which decides whether to notify (gated on the
                // app being away / this session not being on screen).
                manager.onAgentAttention(this@TerminalBridge, AttentionReason.BELL)
            },
            onResize = {
                transportOperations.trySend(
                    TransportOperation.SetDimensions(it.columns, it.rows, 0, 0),
                )
            },
            onClipboardCopy = { text ->
                // OSC 52 clipboard support - copy remote text to local clipboard
                Timber.i("OSC 52 clipboard copy: ${text.length} chars")
                val clipboard = manager.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
                clipboard?.setPrimaryClip(ClipData.newPlainText("terminal", text))
            },
            onProgressChange = { state, progress ->
                // OSC 9;4 progress reporting - update progress state
                Timber.d("OSC 9;4 progress: state=$state, progress=$progress")
                _progressState.value = ProgressInfo(state, progress)
            },
        )

        // Apply color scheme to terminal emulator
        val ansiColors = fullColorPalette.sliceArray(0 until 16)
        terminalEmulator.applyColorScheme(ansiColors, defaultFgColor, defaultBgColor)

        val stickyModifierSetting = when (
            manager.prefs.getString(PreferenceConstants.STICKY_MODIFIERS, PreferenceConstants.NO)
        ) {
            PreferenceConstants.ALT -> StickyModifierSetting.ALT
            PreferenceConstants.YES -> StickyModifierSetting.ALL
            else -> StickyModifierSetting.NONE
        }
        keyListener = TerminalKeyListener(TerminalEmulatorKeyDispatcher(terminalEmulator), stickyModifierSetting)

        // Start the transport operation processor to serialize all writes
        startTransportOperationProcessor()

        // Start observing profile changes for live updates
        startProfileObservation()
    }

    /**
     * Processes transport operations serially to maintain strict ordering.
     * This ensures keyboard input and other writes happen in the correct order.
     */
    private fun startTransportOperationProcessor() {
        scope.launch(dispatchers.io) {
            for (operation in transportOperations) {
                try {
                    when (operation) {
                        is TransportOperation.WriteData -> {
                            transport?.write(operation.data)
                        }

                        is TransportOperation.SetDimensions -> {
                            transport?.setDimensions(
                                operation.columns,
                                operation.rows,
                                operation.width,
                                operation.height,
                            )
                        }

                        is TransportOperation.Flush -> {
                            transport?.flush()
                        }
                    }
                } catch (e: IOException) {
                    Timber.e(e, "Error processing transport operation")
                } catch (e: Exception) {
                    Timber.e(e, "Unexpected error processing transport operation")
                }
            }
        }
    }

    /**
     * Start observing profile changes to apply live updates.
     * Observes both profile attribute changes and host profile_id changes.
     */
    private fun startProfileObservation() {
        profileObservationJob = scope.launch {
            // For temporary hosts (negative IDs), only observe the current profile
            if (host.id <= 0) {
                currentProfileId?.let { profileId ->
                    manager.profileRepository.observeById(profileId)
                        .filterNotNull()
                        .collectLatest { profile ->
                            Timber.d("Profile ${profile.id} changed, applying updates")
                            applyProfileSettings(profile)
                        }
                }
                return@launch
            }

            // For saved hosts, observe the host to detect profile_id changes
            // and switch profile observation when it changes
            manager.hostRepository.observeHost(host.id)
                .filterNotNull()
                .map { it.profileId }
                .distinctUntilChanged()
                .collectLatest { newProfileId ->
                    if (newProfileId != currentProfileId) {
                        Timber.d("Host profile changed from $currentProfileId to $newProfileId")
                        currentProfileId = newProfileId
                    }

                    // Observe the current profile for attribute changes
                    val profileToObserve = newProfileId ?: 1L // Default to profile 1 if null
                    manager.profileRepository.observeById(profileToObserve)
                        .filterNotNull()
                        .collectLatest { profile ->
                            Timber.d("Profile ${profile.id} changed, applying updates")
                            applyProfileSettings(profile)
                        }
                }
        }
    }

    /**
     * Apply changes when the host's profile_id changes.
     */
    private suspend fun applyProfileChanges(newProfileId: Long?) {
        val profile = if (newProfileId != null) {
            manager.profileRepository.getById(newProfileId)
        } else {
            null
        } ?: manager.profileRepository.getDefault()

        applyProfileSettings(profile)
    }

    /**
     * Repaint after a new planet pick in the settings panel. Only a session on the default
     * scheme (Ormus Fusion, drawn in the planet) changes; another scheme keeps its colors.
     */
    fun refreshPlanetColors() {
        if (currentColorSchemeId != DEFAULT_COLOR_SCHEME_ID) return
        fullColorPalette = manager.colorRepository.getColorsForSchemeBlocking(currentColorSchemeId)
        terminalEmulator.applyColorScheme(fullColorPalette.sliceArray(0 until 16), fullColorPalette[defaultFg], fullColorPalette[defaultBg])
    }

    /**
     * Apply profile settings to the terminal.
     */
    private fun applyProfileSettings(profile: org.connectbot.data.entity.Profile) {
        // Apply font size
        val newFontSize = if (profile.fontSize > 0) profile.fontSize else DEFAULT_FONT_SIZE_SP
        if (newFontSize.toFloat() != fontSizeSp) {
            setFontSize(newFontSize.toFloat())
        }

        // Apply color scheme if changed
        if (profile.colorSchemeId != currentColorSchemeId) {
            currentColorSchemeId = profile.colorSchemeId
            fullColorPalette = manager.colorRepository.getColorsForSchemeBlocking(profile.colorSchemeId)
            val defaults = manager.colorRepository.getDefaultColorsForSchemeBlocking(profile.colorSchemeId)
            defaultFg = defaults[0]
            defaultBg = defaults[1]

            // Apply to terminal emulator
            val defaultFgColor = fullColorPalette[defaultFg]
            val defaultBgColor = fullColorPalette[defaultBg]
            val ansiColors = fullColorPalette.sliceArray(0 until 16)
            terminalEmulator.applyColorScheme(ansiColors, defaultFgColor, defaultBgColor)
        }

        // Update force size from profile
        profileForceSizeRows = profile.forceSizeRows
        profileForceSizeColumns = profile.forceSizeColumns

        // Update DEL key mode from profile
        _delKeyModeFlow.value = delKeyModeFromProfile(profile)

        // Note: encoding and fontFamily changes require reconnection to take effect
        // as they are deeply integrated into the terminal initialization
    }

    /**
     * Spawn thread to open connection and start login process.
     */
    fun startConnection() {
        val newTransport = TransportFactory.getTransport(host.protocol)
        if (newTransport == null) {
            Timber.w("No transport found for ${host.protocol}")
            return
        }
        connecting = true
        connectionLog.clear()
        connectText.restart()
        lastFailure = null
        manager.onSessionConnecting(this)

        transport = newTransport
        newTransport.bridge = this
        newTransport.manager = manager
        newTransport.host = host

        // TODO make this more abstract so we don't litter on AbsTransport
        if (newTransport is SSH) {
            newTransport.setCompression(host.compression)
            host.useAuthAgent?.let { newTransport.setUseAuthAgent(it) }
            // The PTY starts at the terminal's size. A console no view has sized yet (an extra
            // console opened out of sight) otherwise asks for 0x0, and Herdr's client refuses to
            // attach: "cannot attach without a usable terminal" (measured on the emulator).
            terminalEmulator.dimensions.let { newTransport.setDimensions(it.columns, it.rows, 0, 0) }
            // A core console opens on the link the Inbox already signed in, when it answered lately.
            if (watch != null) newTransport.sharedLinks = manager.coreConnectionsOrNull
        }
        newTransport.setEmulation(emulation)

        // A core console says only what it opens; `hc attach` clears the screen when it paints (measured).
        watch?.let { target -> synchronized(localOutput) { writeLine(manager.res.getString(R.string.terminal_core_opening, target.label, host.nickname)) } }
        outputLine(manager.res.getString(R.string.terminal_connecting, host.hostname, host.port, host.protocol))

        scope.launch(dispatchers.io) {
            try {
                if (newTransport.canForwardPorts()) {
                    try {
                        for (portForward in manager.hostRepository.getPortForwardsForHost(host.id)) {
                            newTransport.addPortForward(portForward)
                        }
                    } catch (e: Exception) {
                        Timber.e(e, "Failed to load port forwards for ${host.nickname}")
                        manager.reportError(
                            ServiceError.PortForwardLoadFailed(
                                hostNickname = host.nickname,
                                reason = e.message ?: "Failed to load port forwards",
                            ),
                        )
                    }
                }
                Timber.i("Starting connection to ${host.nickname}")
                newTransport.connect()
                // A login that gave up with the link still open (every try refused) ends here with no
                // disconnect: its lines say why. After a login that worked nothing is held.
                revealConnectText()
            } catch (e: Exception) {
                Timber.e(e, "Connection failed for ${host.nickname}")
                recordFailure(e)
                manager.reportError(
                    ServiceError.ConnectionFailed(
                        hostNickname = host.nickname,
                        hostname = host.hostname,
                        reason = e.message ?: "Connection failed",
                    ),
                )
                // A transport that throws (telnet refused, a bad address) would otherwise leave
                // the console at "Connecting to ..." with nothing to act on. Say why and close,
                // so the disconnect overlay offers Reconnect and Copy fix prompt, as SSH does.
                outputLine(manager.res.getString(R.string.terminal_connect_failed, e.message ?: e.javaClass.simpleName))
                dispatchDisconnect(DisconnectReason.IO_ERROR)
            }
        }
    }

    /**
     * @return charset in use by bridge
     */
    val charset: Charset
        get() = relay?.getCharset() ?: Charsets.UTF_8

    /**
     * Sets the encoding used by the terminal. If the connection is live,
     * then the character set is changed for the next read.
     * @param encoding the canonical name of the character encoding
     */
    fun setCharset(encoding: String) {
        relay?.setCharset(encoding)
    }

    /**
     * Convenience method for writing text into the underlying terminal buffer.
     * Should never be called once the session is established.
     */
    fun outputLine(output: String?) {
        if (output == null) return

        if (transport?.isSessionOpen() == true) {
            Timber.e(
                "Session established, cannot use outputLine!",
                IOException("outputLine call traceback"),
            )
        }

        synchronized(localOutput) {
            for (line in output.split("\n".toRegex())) {
                var processedLine = line
                if (processedLine.isNotEmpty() && processedLine[processedLine.length - 1] == '\r') {
                    processedLine = processedLine.substring(0, processedLine.length - 1)
                }

                localOutput.add(processedLine + "\r\n")
                connectionLog.append(processedLine + "\n")

                connectText.line(processedLine).forEach(::writeLine)
            }
        }
    }

    /** Show the sign-in lines a core console held: a prompt asks something, or the login failed. */
    private fun revealConnectText() {
        synchronized(localOutput) { connectText.reveal().forEach(::writeLine) }
    }

    private fun writeLine(line: String) {
        terminalEmulator.writeInput((line + "\r\n").encodeToByteArray())
    }

    /**
     * Inject a specific string into this terminal. Used for post-login strings
     * and pasting clipboard.
     */
    fun injectString(string: String?) {
        if (string == null || string.isEmpty()) {
            return
        }

        transportOperations.trySend(
            TransportOperation.WriteData(string.toByteArray(charset(encoding))),
        )
    }

    /**
     * Enqueue a single byte for transport write. Goes through the same serialized
     * channel as [injectString] so keyboard input cannot interleave with paste data.
     */
    fun sendByte(c: Int) {
        transportOperations.trySend(
            TransportOperation.WriteData(byteArrayOf(c.toByte())),
        )
    }

    /**
     * Enqueue a byte array for transport write. Serialized with all other
     * transport operations (paste, keyboard, resize, flush).
     */
    fun sendBytes(data: ByteArray) {
        if (data.isEmpty()) return
        transportOperations.trySend(TransportOperation.WriteData(data))
    }

    /**
     * Send a left click at the 1-based [col] and [row] when the program in the terminal
     * asked for mouse reports, in the encoding it asked for. Returns whether one was sent.
     */
    fun mouseClick(col: Int, row: Int): Boolean {
        sendBytes(mouse.click(col, row) ?: return false)
        return true
    }

    /** Whether the program in the terminal asked for mouse reports. */
    val mouseReporting: Boolean
        get() = mouse.active

    /** Whether the program in the terminal asked for bracketed paste (DECSET ?2004). */
    val bracketedPaste: Boolean
        get() = mouse.bracketedPaste

    /**
     * Send one wheel notch, [up] or down, at the 1-based [col] and [row] when the program in
     * the terminal asked for mouse reports. Returns whether one was sent.
     */
    fun mouseWheel(col: Int, row: Int, up: Boolean): Boolean {
        sendBytes(mouse.wheel(col, row, up) ?: return false)
        return true
    }

    /** Send [key] as the program in the terminal reads it: ESC O B, not ESC [ B, under application cursor keys. */
    fun arrowKey(key: TerminalArrow) {
        sendBytes(mouse.arrow(key))
    }

    /**
     * Enqueue a flush after any pending writes. Serialized with writes so the
     * flush happens only after preceding bytes have been sent to the transport.
     */
    fun requestFlush() {
        transportOperations.trySend(TransportOperation.Flush)
    }

    /**
     * Request the parent ConsoleScreen to open the floating text input dialog.
     * Called from hardware camera button or other triggers.
     */
    fun requestOpenTextInput() {
        onTextInputRequested?.invoke()
    }

    /**
     * Internal method to request actual PTY terminal once we've finished
     * authentication. If called before authenticated, it will just fail.
     */
    fun onConnected() {
        disconnected = false
        connecting = false

        // We no longer need our local output.
        localOutput.clear()
        connectText.opened()

        // A new connection starts with no program asking for the mouse.
        mouse.reset()

        // previously tried vt100 and xterm for emulation modes
        // "screen" works the best for color and escape codes
        // TODO(Terminal): send TERM variable in response to VT control code ENQ
//        (buffer as vt320).setAnswerBack(emulation)

        // TODO(Terminal): set whether backspace is del (for local echo?)
//        if (HostConstants.DELKEY_BACKSPACE == host.delKey)
//            (buffer as vt320).setBackspace(vt320.DELETE_IS_BACKSPACE)
//        else
//            (buffer as vt320).setBackspace(vt320.DELETE_IS_DEL)

        if (isSessionOpen) {
            // create thread to relay incoming connection data to buffer
            transport?.let { t ->
                relay = Relay(this, t, dispatchers, encoding)
                scope.launch {
                    relay?.start()
                }
            }
        }

        // force font-size to make sure we resizePTY as needed
        setFontSize(fontSizeSp)

        // finally send any post-login string, if requested
        sendPostLogin()

        startHerd()

        // Capture network state after successful connection
        captureNetworkState()

        manager.onSessionOpened(this)

        // Notify manager so the UI recomposes with updated connection state
        manager.notifyBridgeStateChanged()
    }

    /**
     * Send the post-login command. When it attaches Herdr and the host keeps a console list
     * ([HerdrConsoles.onConnect]), this console attaches its first entry and every other one
     * opens beside it, with no picks. Otherwise, when the host's running Herdr sessions have
     * two or more workspaces, offer them first ([HerdrWorkspacePicker]); a workspace in
     * another session attaches that session. Every other case, a slow or failed snapshot
     * included, sends it at once as before.
     */
    private fun sendPostLogin() {
        // A console that shows a core terminal: its SSH session already runs the attach (SSH.startSession),
        // also after a reconnect; any other transport types it into its shell.
        watch?.let { target ->
            if (transport !is SSH) injectString(CoreWatch.attachCommand(target.address))
            attachStartedAt = SystemClock.elapsedRealtime()
            return
        }
        // An automatic reconnect attaches the Herdr session the terminal had, with no picker.
        if (autoReconnect.reconnecting) {
            injectString(AutoReconnect.postLogin(host.postLogin, herd?.attached?.value))
            return
        }
        val ssh = transport as? SSH
        console?.let { console ->
            if (ssh != null) {
                openConsole(ssh, console)
                return
            }
        }
        if (ssh == null || !HerdrWorkspacePicker.offers(host.postLogin)) {
            injectString(host.postLogin)
            return
        }
        val run = runner(ssh)
        scope.launch {
            // The host's list: kept on the phone as listed, then opened as far as its sessions run.
            val listed = HerdrConsoles.read(scope, dispatchers.io, run)
            listed?.let { manager.rememberHerdrConsoles(host, it) }
            val open = listed?.let { HerdrConsoles.running(it, scope, dispatchers.io, run) }?.ifEmpty { null }
            if (open != null) {
                manager.logUsage(UsageActions.HERDR_CONSOLES_ON_CONNECT)
                attachConsole(ssh, open.first())
                withContext(dispatchers.io) { open.drop(1).forEach { manager.openHerdrConsole(host, it) } }
                return@launch
            }
            // The rows marked with their + key: each opens in a console of its own after the attach.
            var alsoOpen = emptyList<WorkspaceChoice>()
            val pick = HerdrWorkspacePicker.offer(
                scope = scope,
                io = dispatchers.io,
                run = run,
                ask = { choices ->
                    manager.logUsage(UsageActions.HERDR_PICKER_SHOW)
                    val answer = promptManager.requestHerdrWorkspace(choices)
                    alsoOpen = answer.alsoOpen
                    answer.pick
                },
            )
            when (pick) {
                null -> Unit

                WorkspacePick.Attach -> manager.logUsage(UsageActions.HERDR_PICKER_ATTACH)

                WorkspacePick.Dismiss -> manager.logUsage(UsageActions.HERDR_PICKER_DISMISS)

                is WorkspacePick.Focus -> {
                    manager.logUsage(UsageActions.HERDR_PICKER_PICK)
                    // Swipes and the Herdr panel act on the session the terminal attaches to.
                    herd?.attach(pick.session)
                }
            }
            injectString(host.postLogin?.let { HerdrWorkspacePicker.postLogin(it, pick) })
            if (pick != WorkspacePick.Dismiss && alsoOpen.isNotEmpty()) {
                withContext(dispatchers.io) {
                    alsoOpen.forEach { manager.openHerdrConsole(host, HerdrConsole(it.session, it.workspaceId, it.label)) }
                }
            }
        }
    }

    // The compose bar's actions on a core console ([CoreCompose]).
    private val coreCompose by lazy {
        CoreCompose(
            exec = { command -> execForWatch(command, CoreSend.SEND_TIMEOUT_MS) },
            settle = { delay(CoreSend.attachWaitLeft(attachStartedAt, SystemClock.elapsedRealtime())) },
            write = ::injectString,
        )
    }

    // When the attach last started (elapsed realtime), for a paste that follows it closely.
    @Volatile
    private var attachStartedAt = 0L

    // A timeout or a dropped link is no answer (null), not a crash.
    private suspend fun execForWatch(command: String, timeoutMs: Long): CommandOutput? = withContext(dispatchers.io) {
        try {
            (transport as? SSH)?.takeIf { it.isConnected() }?.execDetailed(command, timeoutMs)
        } catch (_: IOException) {
            null
        }
    }

    /**
     * Mark the watched terminal read for as long as this runs ([CoreSeen]). The caller runs it while the
     * console is on screen and the app is in front, and cancels it otherwise. Returns at once on any
     * other console.
     */
    suspend fun keepWatchSeen() {
        val target = watch ?: return
        val seen = CoreSeen(target.address)
        while (true) {
            if (isSessionOpen) {
                withContext(dispatchers.io) {
                    seen.look(
                        run = { command ->
                            try {
                                (transport as? SSH)?.takeIf { it.isConnected() }?.execDetailed(command, WATCH_READ_TIMEOUT_MS)
                            } catch (_: IOException) {
                                null
                            }
                        },
                        stillShown = { isActive },
                    )
                }
            }
            delay(CoreSeen.PERIOD_MS)
        }
    }

    /**
     * The compose bar's Send on a core console: `hc send` pastes [text] and presses Enter (it waits
     * for a person's draft and refuses a blocked program). Null on any other console: the caller
     * types into the shell as before.
     */
    suspend fun composeSend(text: String): SendResult? {
        val target = watch ?: return null
        if (transport !is SSH) return null
        return coreCompose.send(target.address, text)
    }

    /**
     * Type [text] into the terminal as a paste, with no Enter (the clipboard, a long press on Send).
     * On a core console it waits until the attach reads, so the paste never lands in the shell.
     */
    fun pasteText(text: String) {
        if (watch == null || transport !is SSH) {
            injectString(BracketedPaste.wrap(text, bracketedPaste))
            return
        }
        scope.launch { coreCompose.type(text) { bracketedPaste } }
    }

    /**
     * Put a photo ([bytes], named [name]) where the agent can read it, and give that path, or why not.
     * It is staged in a private folder of the login user ([PasteUpload.dirScript]) over SFTP; a console
     * watching a core terminal then gets it beside the terminal with `hc put` and its printed path. The
     * staged file stays: nothing says when the agent is done reading it.
     */
    suspend fun sendPhoto(bytes: ByteArray, name: String): PasteOutcome = withContext(dispatchers.io) {
        val ssh = (transport as? SSH)?.takeIf { it.isConnected() }
            ?: return@withContext PasteOutcome.Failed("not connected; no photo was sent")
        val dir = when (val made = PasteUpload.dirOf(execForWatch(PasteUpload.dirCommand(), PasteUpload.DIR_TIMEOUT_MS))) {
            is PasteOutcome.Landed -> made.path
            is PasteOutcome.Failed -> return@withContext made
        }
        val remote = "$dir/$name"
        try {
            ssh.uploadFile(remote, bytes)
        } catch (e: IOException) {
            return@withContext PasteOutcome.Failed("upload failed: ${e.message ?: "link dropped"}")
        } catch (e: IllegalStateException) {
            return@withContext PasteOutcome.Failed("upload failed: ${e.message ?: "not connected"}")
        }
        pathForWatch(remote, bytes.size.toLong())
    }

    /**
     * The path to give for a photo already uploaded to [remote] on the connected machine. A watching
     * console gets it from `hc put`, which copies it beside the terminal on its machine and prints the
     * path; when that cannot be done (too large, no answer, an error) the result is a failure, never
     * [remote], which could be on the wrong machine. Without a watch, [remote] is the path.
     */
    suspend fun pathForWatch(remote: String, bytes: Long): PasteOutcome {
        val target = watch ?: return PasteOutcome.Landed(remote)
        if (!CoreSend.fitsPut(bytes)) return PasteOutcome.Failed("photo is over ${CoreSend.MAX_PUT_BYTES / (1024 * 1024)} MB; hc put does not take it")
        val command = CoreSend.putCommand(target.address, remote) ?: return PasteOutcome.Failed("no terminal to put the photo beside")
        return PasteUpload.putOutcome(execForWatch(command, CoreSend.PUT_TIMEOUT_MS))
    }

    // One command over an exec channel of [ssh] while it is connected, as [HerdrConsoles.land] runs them.
    private fun runner(ssh: SSH): (String, Long) -> CommandOutput? = { command, timeoutMs ->
        ssh.takeIf { it.isConnected() }?.execDetailed(command, timeoutMs)
    }

    /**
     * An extra console's post-login, with no picker: land on its workspace
     * ([HerdrConsoles.land]), then attach its session. Switcher keys wait until Herdr's
     * client is on this terminal, so they never reach a shell; a client that does not
     * come up in [HerdrConsoles.ON_SCREEN_WAIT_MS] gets none and stays where it opened.
     */
    private fun openConsole(ssh: SSH, console: HerdrConsole) {
        scope.launch {
            attachConsole(ssh, console)
            // Then keep what the host lists ([HerdrConsoles.LIST_PATH]) on the phone, so the host
            // list offers its workboards before a connection is up: once per host, by the first
            // of its consoles, after its landing, so the read never races the switcher keys. A
            // read that does not answer keeps what was known.
            if (HerdrWorkspacePicker.offers(host.postLogin) && manager.isFirstConsole(this@TerminalBridge)) {
                HerdrConsoles.read(scope, dispatchers.io, runner(ssh))?.let { manager.rememberHerdrConsoles(host, it) }
            }
        }
    }

    // Land this console's terminal on [console] and attach its session ([openConsole]).
    private suspend fun attachConsole(ssh: SSH, console: HerdrConsole) {
        val herd = herd
        herd?.attach(console.session)
        val landing = if (herd == null || (console.workspaceId == null && console.workspaceLabel == null)) {
            HerdrLanding.AsIs
        } else {
            herd.readKeys()
            herd.readMachines()
            HerdrConsoles.land(
                console = console,
                scope = scope,
                io = dispatchers.io,
                run = runner(ssh),
                keys = herd.keys.value,
                crossesMachines = herd.crossesMachines.value,
                shared = manager.showsHerdrSession(this@TerminalBridge, console.session),
            )
        }
        injectString(host.postLogin?.let { HerdrWorkspacePicker.attachPostLogin(it, console.session) })
        if (landing is HerdrLanding.Keys && herd != null) {
            val up = withTimeoutOrNull(HerdrConsoles.ON_SCREEN_WAIT_MS) {
                while (!herdrOnScreen) delay(ON_SCREEN_POLL_MS)
            }
            if (up != null) {
                delay(HerdrConsoles.SETTLE_MS)
                herd.sendStrokes(landing.strokes)
            }
        }
    }

    /** Poll Herdr beside the PTY while a Herdr session is up; see [herd]. */
    private fun startHerd() {
        if (transport is SSH) herd?.start()
    }

    /**
     * Whether this session runs Herdr: its post-login command launches Herdr, or a Herdr
     * snapshot has answered on its host (a host where Herdr runs without a post-login
     * command).
     */
    val runsHerdr: Boolean
        get() = Herd.runsHerdr(host) || herd?.herdrAnswered == true

    /**
     * Whether this host can open more consoles on its Herdr workspaces
     * ([TerminalManager.openHerdrConsole]): an SSH host whose post-login attaches Herdr's
     * default session, the one a console's attach can retarget ([HerdrWorkspacePicker.offers]).
     */
    val offersConsoles: Boolean
        get() = herd != null && HerdrWorkspacePicker.offers(host.postLogin)

    private fun newHerdSession(): HerdSession = HerdSession(
        hostName = host.nickname,
        // Null (never ran) until an SSH session is up.
        runner = { command -> (transport as? SSH)?.takeIf { it.isConnected() }?.execDetailed(command) },
        sendKeys = { injectString(it) },
        scope = scope,
        io = dispatchers.io,
        isOnScreen = { manager.isOnScreen(this) },
        onNotices = { manager.onHerdNotices(this, it) },
        coreEnabled = { HomeStart.coreOn(manager.prefs) },
        coreAnswers = manager.coreAnswers,
        // Through the emulator: libvterm sends ESC O A rather than ESC [ A while the host has
        // DECCKM on. Its output is posted, so it lands after anything injected before it.
        sendKey = { terminalEmulator.dispatchKey(0, it.vtermKey) },
    )

    /**
     * @return whether a session is open or not
     */
    val isSessionOpen: Boolean
        get() {
            if (transport != null) {
                return transport?.isSessionOpen() == true
            }
            return false
        }

    fun setOnDisconnectedListener(disconnectListener: BridgeDisconnectedListener?) {
        disconnectListeners.clear()
        if (disconnectListener != null) {
            disconnectListeners.add(disconnectListener)
        }
    }

    /**
     * Force disconnection of this terminal bridge.
     *
     * [DisconnectReason.USER_REQUESTED] always takes the immediate-close path,
     * even if the bridge already reached the disconnected state — this is how
     * the "Close" button on the reconnect overlay tears down a session that an
     * IO_ERROR already marked disconnected.
     */
    fun dispatchDisconnect(reason: DisconnectReason) {
        // We don't need to do this multiple times.
        synchronized(this) {
            if (disconnected && reason != DisconnectReason.USER_REQUESTED) {
                return
            }

            disconnected = true
            connecting = false
            disconnectedAt = System.currentTimeMillis()
            if (disconnectReason == DisconnectReason.UNKNOWN) {
                disconnectReason = reason
            }
        }
        manager.onSessionClosed(this, reason)
        if (reason == DisconnectReason.USER_REQUESTED) autoReconnect.cancel() else revealConnectText()

        // Cancel any pending prompts
        promptManager.cancelPrompt()
        herd?.stop()

        // disconnection request hangs if we havent really connected to a host yet
        // temporary fix is to just spawn disconnection into a thread
        scope.launch(dispatchers.io) {
            transport?.let {
                if (it.isConnected()) {
                    it.close()
                }
            }
        }

        when (DisconnectPolicy.decide(reason, host.quickDisconnect, host.stayConnected, endsWithItsProgram = watch != null)) {
            is DisconnectAction.CloseImmediately -> {
                awaitingClose = true
                triggerDisconnectListener()
            }

            is DisconnectAction.AutoReconnect -> {
                manager.requestReconnect(this)
                manager.notifyBridgeStateChanged()
            }

            is DisconnectAction.ShowReconnectOverlay -> {
                autoReconnect.onDrop(
                    reason = reason,
                    transport = transport,
                    networkUp = manager.isNetworkUp(),
                    onScreen = manager.isOnScreen(this),
                    inGracePeriod = inGracePeriod,
                )
                manager.notifyBridgeStateChanged()
            }
        }
    }

    /**
     * Tells the TerminalManager that we can be destroyed now.
     */
    private fun triggerDisconnectListener() {
        Timber.i("Triggering disconnect for ${host.nickname}")
        if (disconnectListeners.isEmpty()) {
            // Clean up even if no listeners
            cleanup()
            return
        }

        // The disconnect listener should be run on the main thread if possible.
        // CopyOnWriteArrayList is safe to iterate even if modified during iteration
        scope.launch(dispatchers.main) {
            for (listener in disconnectListeners) {
                listener.onDisconnected(this@TerminalBridge)
            }
            // Clean up after notifying all listeners
            cleanup()
        }
    }

    @Synchronized
    fun tryKeyVibrate() {
        manager.tryKeyVibrate()
    }

    /**
     * Request a different font size. Will make call to parentChanged() to make
     * sure we resize PTY if needed.
     *
     * @param sizeSp Size of font in sp
     */
    private fun setFontSize(sizeDp: Float) {
        setFontSize(sizeDp, false)
    }

    /**
     * Request a different font size. Will make call to parentChanged() to make
     * sure we resize PTY if needed.
     *
     * @param sizeSp Size of font in sp
     * @param isForced whether the font size was forced
     */
    private fun setFontSize(sizeSp: Float, isForced: Boolean) {
        if (sizeSp <= 0.0) {
            return
        }

        defaultPaint.textSize = sizeSp
        fontSizeSp = sizeSp
        _fontSizeFlow.value = sizeSp

        // read new metrics to get exact pixel dimensions
        val fm = defaultPaint.fontMetrics
        charTop = Math.ceil(fm.top.toDouble()).toInt()

        val widths = FloatArray(1)
        defaultPaint.getTextWidths("X", widths)
        charWidth = Math.ceil(widths[0].toDouble()).toInt()
        charHeight = Math.ceil((fm.descent - fm.top).toDouble()).toInt()

        forcedSize = isForced

//        // refresh any bitmap with new font size
//        parent?.let { parentChanged(it) }

        for (ofscl in fontSizeChangedListeners) {
            ofscl.onFontSizeChanged(sizeSp)
        }
        // Note: Font size is now stored in profiles, not hosts.
        // Runtime font size changes are session-only and not persisted.
    }

//    /**
//     * Something changed in our parent [TerminalView], maybe it's a new
//     * parent, or maybe it's an updated font size. We should recalculate
//     * terminal size information and request a PTY resize.
//     */
//    @Synchronized
//    fun parentChanged(parent: TerminalView) {
//        if (!manager.isResizeAllowed()) {
//            Timber.d("Resize is not allowed now")
//            return
//        }
//
//        this.parent = parent
//        val width = parent.width
//        val height = parent.height
//
//        // Something has gone wrong with our layout; we're 0 width or height!
//        if (width <= 0 || height <= 0)
//            return
//
//        val clipboard = parent.context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
//        keyListener.setClipboardManager(clipboard)
//
//        if (!forcedSize) {
//            // recalculate buffer size
//            val newColumns: Int
//            val newRows: Int
//
//            newColumns = width / charWidth
//            newRows = height / charHeight
//
//            columns = newColumns
//            rows = newRows
//            refreshOverlayFontSize()
//        }
//
//        // clear out any old buffer information
//        defaultPaint.color = android.graphics.Color.BLACK
//        canvas.drawPaint(defaultPaint)
//
//        // Stroke the border of the terminal if the size is being forced;
//        if (forcedSize) {
//            val borderX = (columns * charWidth) + 1
//            val borderY = (rows * charHeight) + 1
//
//            defaultPaint.color = android.graphics.Color.GRAY
//            defaultPaint.strokeWidth = 0.0f
//            if (width >= borderX)
//                canvas.drawLine(borderX.toFloat(), 0f, borderX.toFloat(), (borderY + 1).toFloat(), defaultPaint)
//            if (height >= borderY)
//                canvas.drawLine(0f, borderY.toFloat(), (borderX + 1).toFloat(), borderY.toFloat(), defaultPaint)
//        }
//
//        try {
//            transport?.setDimensions(columns, rows, width, height)
//        } catch (e: Exception) {
//            Timber.e(e, "Problem while trying to resize screen or PTY")
//        }
//
//        // redraw local output if we don't have a session to receive our resize request
//        if (transport == null) {
//            // TODO(Terminal): write local output directly to display
// //            synchronized(localOutput) {
// //                (buffer as vt320).reset()
// //
// //                for (line in localOutput)
// //                    (buffer as vt320).putString(line)
// //            }
//        }
//
//        parent.notifyUser(String.format("%d x %d", columns, rows))
//
//        Timber.i(String.format("parentChanged() now width=%d, height=%d", columns, rows))
//    }

    /**
     * Clean up resources when bridge is being destroyed.
     * Releases bitmap and clears parent reference to prevent memory leaks.
     */
    fun cleanup() {
        // Cancel grace period if active
        networkGracePeriodJob?.cancel()
        inGracePeriod = false

        profileObservationJob?.cancel()
        herd?.stop()
        transportOperations.close()
        scope.cancel()
    }

    /**
     * @return whether underlying transport can forward ports
     */
    fun canFowardPorts(): Boolean = transport?.canForwardPorts() ?: false

    /**
     * Adds the [PortForward] to the list.
     * @param portForward the port forward bean to add
     * @return true on successful addition
     */
    fun addPortForward(portForward: PortForward): Boolean = transport?.addPortForward(portForward) ?: false

    /**
     * Removes the [PortForward] from the list.
     * @param portForward the port forward bean to remove
     * @return true on successful removal
     */
    fun removePortForward(portForward: PortForward): Boolean = transport?.removePortForward(portForward) ?: false

    /**
     * @return the list of port forwards
     */
    val portForwards: List<PortForward>
        get() = transport?.getPortForwards().orEmpty()

    /**
     * Enables a port forward member. After calling this method, the port forward should
     * be operational.
     * @param portForward member of our current port forwards list to enable
     * @return true on successful port forward setup
     */
    fun enablePortForward(portForward: PortForward): Boolean {
        return transport?.let {
            if (!it.isConnected()) {
                Timber.i("Attempt to enable port forward while not connected")
                return false
            }
            it.enablePortForward(portForward)
        } ?: false
    }

    /**
     * Disables a port forward member. After calling this method, the port forward should
     * be non-functioning.
     * @param portForward member of our current port forwards list to enable
     * @return true on successful port forward tear-down
     */
    fun disablePortForward(portForward: PortForward): Boolean {
        return transport?.let {
            if (!it.isConnected()) {
                Timber.i("Attempt to disable port forward while not connected")
                return false
            }
            it.disablePortForward(portForward)
        } ?: false
    }

    /**
     * @return whether the TerminalBridge should close
     */
    fun isAwaitingClose(): Boolean = awaitingClose

    /**
     * @return whether this connection had started and subsequently disconnected
     */
    val isDisconnected: Boolean
        get() = disconnected

    val isConnecting: Boolean
        get() = connecting

    fun scanForURLs(): List<String> = terminalEmulator.getUrls(UrlScanScope.CurrentView).map { it.url }

    fun enqueueAuthBanner(sourceName: String, message: String, urls: List<String>, languageTag: String?) = authBannerQueue.enqueue(sourceName, message, urls, languageTag)

    fun dismissAuthBanner(id: Long) = authBannerQueue.dismiss(id)

    fun dismissAuthBannersFrom(sourceName: String) = authBannerQueue.dismissFrom(sourceName)

    /**
     * @return
     */
    fun isUsingNetwork(): Boolean = transport?.usesNetwork() ?: false

    /**
     * Capture current network state when connection established.
     * Called after successful SSH connection.
     */
    fun captureNetworkState() {
        if (!isUsingNetwork()) return

        val localIp = transport?.getLocalIpAddress()
        val networkInfo = manager.connectivityMonitor.getCurrentNetworkInfo()

        lastKnownNetworkState = when {
            localIp != null -> {
                NetworkState(
                    ipAddresses = setOf(localIp),
                    networkId = networkInfo?.networkId ?: "",
                )
            }

            networkInfo != null -> {
                NetworkState(
                    ipAddresses = networkInfo.ipAddresses,
                    networkId = networkInfo.networkId,
                )
            }

            else -> null
        }
        Timber.d("Captured network state: localIp=$localIp, netId=${lastKnownNetworkState?.networkId}")
    }

    /**
     * Called by TerminalManager when network is lost.
     * Starts 60-second grace period instead of immediate disconnect.
     */
    fun onNetworkLost(network: Network, lostIpAddresses: Set<String>) {
        if (!isUsingNetwork() || disconnected) return

        val state = lastKnownNetworkState ?: return

        // Check if we are using this network or one of these IP addresses
        val isAffected = if (state.ipAddresses.isNotEmpty() && lostIpAddresses.isNotEmpty()) {
            state.ipAddresses.intersect(lostIpAddresses).isNotEmpty()
        } else {
            state.networkId == network.toString()
        }

        if (!isAffected) {
            Timber.d("Network $network lost but bridge not affected")
            return
        }

        // Cancel any existing grace period (rapid network changes)
        networkGracePeriodJob?.cancel()

        inGracePeriod = true

        // Show status message to user
        scope.launch { _networkStatusMessages.emit(manager.res.getString(R.string.network_lost_grace_period)) }

        // Start 60-second timer
        networkGracePeriodJob = scope.launch {
            delay(60_000) // 60 seconds

            // Grace period expired without network restoration
            inGracePeriod = false
            lastKnownNetworkState = null
            Timber.i("Network grace period expired")
            _networkStatusMessages.emit(manager.res.getString(R.string.network_grace_period_expired))

            // Trigger normal disconnect flow
            dispatchDisconnect(DisconnectReason.NETWORK_LOST)
        }
    }

    /**
     * Called by TerminalManager when network is restored.
     * Checks if IP address changed to decide reconnect vs resume.
     */
    fun onNetworkRestored(newNetworkInfo: ConnectivityMonitor.NetworkInfo) {
        if (!inGracePeriod) return

        // Cancel grace period timer
        networkGracePeriodJob?.cancel()
        inGracePeriod = false

        val oldState = lastKnownNetworkState

        if (oldState == null) {
            // No previous state - treat as new connection
            scope.launch { _networkStatusMessages.emit(manager.res.getString(R.string.network_restored_no_previous_state)) }
            lastKnownNetworkState = NetworkState(
                ipAddresses = newNetworkInfo.ipAddresses,
                networkId = newNetworkInfo.networkId,
            )
            // Allow connection to continue
            return
        }

        // Check if ANY IP address matches (lenient - handles IPv4/v6 changes)
        val ipMatches = oldState.ipAddresses.intersect(newNetworkInfo.ipAddresses).isNotEmpty()

        if (ipMatches) {
            // Same IP - SSH session should still be alive, resume normally
            scope.launch { _networkStatusMessages.emit(manager.res.getString(R.string.network_restored_same_ip)) }
            lastKnownNetworkState = NetworkState(
                ipAddresses = newNetworkInfo.ipAddresses,
                networkId = newNetworkInfo.networkId,
            )
            // No action needed - connection continues
        } else {
            // IP changed - TCP connection is broken, must reconnect
            scope.launch { _networkStatusMessages.emit(manager.res.getString(R.string.network_restored_ip_changed)) }
            lastKnownNetworkState = null
            dispatchDisconnect(DisconnectReason.NETWORK_LOST)
        }
    }

    /**
     * @return whether bridge is in network grace period
     */
    fun isInGracePeriod(): Boolean = inGracePeriod

    /**
     * @return
     */
    val keyHandler: TerminalKeyListener
        get() = keyListener

    /**
     * Convenience function to increase the font size by a given step.
     */
    fun increaseFontSize() {
        setFontSize(fontSizeSp + FONT_SIZE_STEP, false)
    }

    /**
     * Convenience function to decrease the font size by a given step.
     */
    fun decreaseFontSize() {
        setFontSize(fontSizeSp - FONT_SIZE_STEP, false)
    }

    /**
     * Feed decoded terminal output to the activity preview. Keeps a small
     * rolling tail, strips escape/control sequences, and publishes the last
     * non-blank line. Called from [Relay] on the IO thread as data arrives.
     */
    fun recordOutput(text: CharSequence) {
        if (text.isEmpty()) return
        watchForHerdrDrop(text)
        watchForHerdrDetach(text)
        // Scans the mouse modes too.
        herdrScreen.scan(text)
        transcript.append(text)
        synchronized(activityBuffer) {
            activityBuffer.append(text)
            TerminalText.keepLast(activityBuffer, ACTIVITY_BUFFER_CHARS)
            TerminalText.latestLine(activityBuffer, ACTIVITY_PREVIEW_CHARS)?.let { _activityPreview.value = it }
            bytesSinceAttention += text.length
        }
        armIdleDetector()
    }

    // The tail of the previous output, so a Herdr drop split across reads is still seen.
    private var herdrDropCarry = ""
    private var lastHerdrReattach = 0L

    /**
     * The Herdr client quit with "lost connection to server" (its output to this session
     * backed up, for one) while the SSH session stayed open: run `herdr` again, at most
     * once a minute. The server kept every pane and agent.
     */
    private fun watchForHerdrDrop(text: CharSequence) {
        val window = herdrDropCarry + text
        herdrDropCarry = window.takeLast(HerdrDrop.CARRY_CHARS)
        if (!HerdrDrop.dropped(window) || !runsHerdr) return
        herdrDropCarry = ""
        val now = System.currentTimeMillis()
        if (now - lastHerdrReattach < HERDR_REATTACH_COOLDOWN_MS) return
        lastHerdrReattach = now
        Timber.i("Herdr client dropped on ${host.nickname}; attaching again")
        // The session the terminal had attached, not always the default.
        val command = HerdrSessions.attachCommand(herd?.attached?.value ?: HerdrCommands.DEFAULT_SESSION)
        scope.launch {
            delay(HERDR_REATTACH_DELAY_MS)
            if (transport?.isSessionOpen() == true) injectString("$command\r")
        }
    }

    // A jump to another Herdr session, between its detach and its attach (jumpToHerdrTab).
    private val herdrReattach = HerdrReattach()

    /**
     * Jump to [target] from the Jump to list: focus its tab in its session over the exec
     * channel, and when that is not the session the terminal shows, leave this one with
     * Herdr's detach key and attach that one once the client is gone ([HerdrJump.clientLeft]).
     * Returns why the terminal stays where it is, or null. With [paneId] (an Agents board
     * card) it focuses that agent's pane, which takes its tab along, instead of the tab.
     */
    fun jumpToHerdrTab(target: JumpTarget, paneId: String? = null): String? {
        val herd = herd ?: return null
        herd.perform(paneId?.let { HerdrAction.FocusAgent(it) } ?: HerdrAction.FocusTab(target.tabId), session = target.session)
        if (target.session == herd.attached.value) return null
        if (!HerdrJump.canReattach(host.postLogin)) return manager.res.getString(R.string.herdr_jump_exec, target.session)
        val detach = herd.keys.value.bytes(HerdrKey.DETACH) ?: return manager.res.getString(R.string.herdr_jump_no_detach, target.session)
        herdrReattach.expect(target.session)
        herd.cancelPrefix()
        injectString(detach)
        // A client that never leaves (the key did something else) is not typed into later.
        scope.launch {
            delay(HERDR_DETACH_WAIT_MS)
            herdrReattach.giveUp(target.session)
        }
        return null
    }

    // After jumpToHerdrTab's detach: once the client has left, the shell is back; attach there.
    private fun watchForHerdrDetach(text: CharSequence) {
        val session = herdrReattach.onOutput(text) ?: return
        herd?.attach(session)
        injectString(HerdrSessions.attachCommand(session) + "\r")
    }

    /** Recent output of this session as plain text, oldest line first. */
    fun transcriptText(): String = transcript.text()

    /** What this bridge printed for the current connection attempt, oldest line first. */
    fun connectionLogText(): String = connectionLog.text()

    /**
     * Remember why the current connection attempt failed. Only the first
     * failure is kept: later ones (relay read errors after the socket closed)
     * are usually consequences of it.
     */
    fun recordFailure(t: Throwable) {
        if (lastFailure == null) lastFailure = t
    }

    /**
     * Fire an IDLE attention once output has streamed and then gone quiet for
     * [IDLE_QUIET_MS] — the shape of an agent finishing its turn and waiting on
     * the user. Re-armed on every chunk so only the trailing lull fires, and
     * gated on a minimum byte count so cursor blinks / echoes don't trigger it.
     */
    private fun armIdleDetector() {
        idleJob?.cancel()
        idleJob = scope.launch {
            delay(IDLE_QUIET_MS)
            val enough = synchronized(activityBuffer) {
                if (bytesSinceAttention >= MIN_OUTPUT_FOR_IDLE) {
                    bytesSinceAttention = 0
                    true
                } else {
                    false
                }
            }
            if (enough && isSessionOpen && !disconnected) {
                manager.onAgentAttention(this@TerminalBridge, AttentionReason.IDLE)
            }
        }
    }

    companion object {
        /** Wait for the shell prompt after Herdr quits, then attach again. */
        private const val HERDR_REATTACH_DELAY_MS = 800L

        /** At most one automatic reattach a minute, so a host that keeps dropping cannot loop. */
        private const val HERDR_REATTACH_COOLDOWN_MS = 60_000L

        /** How long a jump waits for the detached Herdr client to leave before it gives up. */
        private const val HERDR_DETACH_WAIT_MS = 3_000L

        private const val WATCH_READ_TIMEOUT_MS = 5_000L

        /** How often an extra console looks for Herdr's client on its terminal before it lands. */
        private const val ON_SCREEN_POLL_MS = 100L

        // Every console's id, counting from 1 while the app runs.
        private val nextConsoleId = AtomicLong()
        const val TAG = "CB.TerminalBridge"

        private const val DEFAULT_FONT_SIZE_SP = 10

        /** The default scheme, Ormus Fusion: built-in preset 0 (a profile's colorSchemeId default). */
        private const val DEFAULT_COLOR_SCHEME_ID = -1L
        private const val FONT_SIZE_STEP = 2

        private const val ACTIVITY_BUFFER_CHARS = 2048
        private const val ACTIVITY_PREVIEW_CHARS = 80

        // Output must be quiet this long after a burst before we call it "the
        // agent is waiting", and the burst must exceed this many bytes to count.
        private const val IDLE_QUIET_MS = 4000L
        private const val MIN_OUTPUT_FOR_IDLE = 40

        // A connection attempt prints a few dozen lines; a large auth banner fits too.
        private const val CONNECTION_LOG_MAX_LINES = 400
        private const val CONNECTION_LOG_MAX_CHARS = 64 * 1024
    }
}

private fun delKeyModeFromProfile(profile: Profile): DelKeyMode = if (profile.delKey == HostConstants.DELKEY_BACKSPACE) {
    DelKeyMode.Backspace
} else {
    DelKeyMode.Delete
}

/** The emulator's key for a key Herdr's switcher reads. */
internal val HerdrTermKey.vtermKey: Int
    get() = when (this) {
        HerdrTermKey.UP -> VTermKey.UP
        HerdrTermKey.DOWN -> VTermKey.DOWN
        HerdrTermKey.LEFT -> VTermKey.LEFT
        HerdrTermKey.RIGHT -> VTermKey.RIGHT
        HerdrTermKey.ENTER -> VTermKey.ENTER
    }
