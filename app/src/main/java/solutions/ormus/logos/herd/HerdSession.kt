/*
 * ConnectBot: simple, powerful, open-source SSH client for Android
 * Copyright 2026 Kenny Root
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

package solutions.ormus.logos.herd

import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.connectbot.service.FixPrompt
import org.connectbot.transport.CommandOutput
import timber.log.Timber

/** How the last Herdr action went, for the one result line in the command sheet. */
sealed interface HerdResult {
    val action: HerdrAction

    data class Running(override val action: HerdrAction) : HerdResult

    /** It worked; [output] is what it printed when the sheet should show it (explain). */
    data class Succeeded(override val action: HerdrAction, val output: String? = null) : HerdResult

    /** Nothing to act on yet (no focused pane, no blocked agent, a blank name). */
    data class Unavailable(override val action: HerdrAction) : HerdResult

    /** It failed; [message] is Herdr's error, one short line. */
    data class Failed(override val action: HerdrAction, val message: String) : HerdResult
}

/**
 * A Herdr command that failed: what ran, its exit code (null when it threw or never ran),
 * and its output. [sessionUp] is false when no SSH session was there to run it.
 */
data class HerdrFailure(
    val command: String,
    val exitCode: Int?,
    val stderr: String,
    val stdout: String,
    val sessionUp: Boolean,
)

// Esc leaves Herdr's prefix mode and is swallowed there.
private val ESC: String = 27.toChar().toString()

/** One herdr-core read of a host: what it said, and when it began (epoch milliseconds, the session's clock). */
data class CoreRead(val result: CoreSource.Result, val at: Long)

/**
 * The live Herdr side of one SSH session whose host runs Herdr: polls the
 * snapshot with [HerdrMonitor] while the session is up, and runs the command
 * sheet's actions against the focused ids in the latest snapshot.
 *
 * The host may run more Herdr sessions than the default one ([sessions]). The
 * monitor, the attention rules and [snapshot] stay on the default session; the
 * others are fetched when asked ([refresh] with a session name, kept in [others]),
 * and [perform] and [answer] take the session to act on. When the terminal attached
 * another session ([attached]), each poll fetches that one too.
 *
 * [runner] runs one command over an exec channel beside the PTY and blocks
 * (SSH.execDetailed); null means no answer (it may never have run, or it ran and its answer did not come). [sendKeys] writes client
 * keystrokes to the PTY; [sendKey] presses a key there through the terminal, which
 * encodes it in the host's modes (DECCKM for arrows) and writes it after what was sent
 * before. Blocking work runs on [io].
 */
class HerdSession(
    private val hostName: String,
    private val runner: (String) -> CommandOutput?,
    private val sendKeys: (String) -> Unit,
    private val scope: CoroutineScope,
    private val io: CoroutineDispatcher,
    private val commands: HerdrCommands = HerdrCommands(),
    private val pollIntervalMs: Long = POLL_INTERVAL_MS,
    /** The time for the attention rules (a fake clock in tests). */
    private val clock: () -> Long = System::currentTimeMillis,
    /** Whether this session's console is on screen now (the user is looking at its focused pane). */
    private val isOnScreen: () -> Boolean = { false },
    /** Notifications the attention rules want posted. */
    private val onNotices: (List<HerdAttention.Notice>) -> Unit = {},
    private val sendKey: (HerdrTermKey) -> Unit = {},
    /** Whether the herdr-core setting is on (read when the session starts); off runs no `hc` command. */
    private val coreEnabled: () -> Boolean = { false },
    /** Which core blocks were answered, and the lock per terminal: shared by every session of a process, so a double press meets itself. */
    private val coreAnswers: CoreAnswerOnce = CoreAnswerOnce(),
) {
    // The notification rules keep per-pane memory, and pane ids repeat across sessions: one set per session.
    private val attentions = HashMap<String, HerdAttention>()

    private fun attentionFor(session: String): HerdAttention = synchronized(attentions) { attentions.getOrPut(session) { HerdAttention(clock) } }

    /** When each agent entered its state, from every snapshot this side reads (the Agents board). */
    val since = AgentSince(clock)

    private val _snapshot = MutableStateFlow<HerdrSessionSnapshot?>(null)

    /** The default session's latest snapshot, null until the first poll lands. */
    val snapshot: StateFlow<HerdrSessionSnapshot?> = _snapshot.asStateFlow()

    private val _sessions = MutableStateFlow(listOf(HerdrCommands.DEFAULT_SESSION))

    /** The running Herdr sessions on the host, the default first; just the default until listed. */
    val sessions: StateFlow<List<String>> = _sessions.asStateFlow()

    private val _others = MutableStateFlow<Map<String, HerdrSessionSnapshot>>(emptyMap())

    /** The latest snapshot of each other running session that was fetched, by name. */
    val others: StateFlow<Map<String, HerdrSessionSnapshot>> = _others.asStateFlow()

    private val _attached = MutableStateFlow(HerdrCommands.DEFAULT_SESSION)

    /** The Herdr session the terminal attached to: the default unless the connect picker attached another. */
    val attached: StateFlow<String> = _attached.asStateFlow()

    private val _chosen = MutableStateFlow(HerdrCommands.DEFAULT_SESSION)

    /** The session the Herdr panel acts on: the attached one until the user picks another. */
    val chosen: StateFlow<String> = _chosen.asStateFlow()

    private val _failure = MutableStateFlow<HerdrFailure?>(null)

    /** The last Herdr command that failed on this host, null once one succeeds. */
    val failure: StateFlow<HerdrFailure?> = _failure.asStateFlow()

    private val _result = MutableStateFlow<HerdResult?>(null)

    /** The last action's outcome, null before any. */
    val result: StateFlow<HerdResult?> = _result.asStateFlow()

    private val _keys = MutableStateFlow(HerdrKeys.DEFAULT)

    /** Herdr's prefix and client keys on this host, read from its config when the session starts. */
    val keys: StateFlow<HerdrKeys> = _keys.asStateFlow()

    private val _crossesMachines = MutableStateFlow(false)

    /**
     * Whether the host's Herdr client has a saved machine enabled ([HerdrMachines]): workspace
     * swipes then go through Herdr's switcher, the one way to reach another machine.
     */
    val crossesMachines: StateFlow<Boolean> = _crossesMachines.asStateFlow()

    // The view a host URI intent asked for on this host, until the console takes it.
    private val _requestedView = MutableStateFlow<HerdView?>(null)

    /** Ask the console to open [view] on this host; it replaces a request not taken yet. */
    fun requestView(view: HerdView) {
        _requestedView.value = view
    }

    /**
     * Wait for a requested view and for the first snapshot (the SSH session is up and Herdr
     * answered), then hand the view over and clear it, so it opens once. A view asked for before
     * the snapshot lands waits for it rather than being dropped.
     */
    suspend fun takeView(): HerdView {
        _snapshot.first { it != null }
        val view = _requestedView.filterNotNull().first()
        _requestedView.compareAndSet(view, null)
        return view
    }

    private val monitor = HerdrMonitor(
        hostName = hostName,
        runCommand = { command -> stdoutOrNull(command) },
        scope = CoroutineScope(scope.coroutineContext + io),
        pollIntervalMs = pollIntervalMs,
        onSnapshot = { snapshot ->
            since.observe(HerdrCommands.DEFAULT_SESSION, snapshot)
            _snapshot.value = snapshot
            // The console shows the attached session: the default's focused pane is looked at only while that is the default.
            val notices = attentionFor(HerdrCommands.DEFAULT_SESSION).onSnapshot(snapshot, isOnScreen() && HerdrSessions.isDefault(_attached.value))
            if (notices.isNotEmpty()) onNotices(notices.map(::withPaneTail))
        },
    )

    // A "Needs you" carries the end of its pane, so the notification shows what Approve
    // answers. Runs on the poller's io thread; the text is never logged.
    private fun withPaneTail(notice: HerdAttention.Notice): HerdAttention.Notice {
        if (notice !is HerdAttention.Notice.NeedsYou) return notice
        val read = stdoutOrNull(AgentsBoard.readCommand(notice.session, notice.agent.paneId, HerdApproval.READ_LINES))
        return notice.copy(paneTail = read?.let { HerdApproval.noticeTail(it) }, prompt = read?.let(CoreNotices::fingerprint), cut = read?.let { HerdApproval.ask(it)?.cut } == true)
    }

    // The attached session's own poll, beside the monitor's poll of the default: its agents get the same
    // notices, and its focused ids stay as fresh as the default's for the swipes. On its own rhythm, so a
    // host whose default session is down still tells of the session the console shows.
    private var attachedPoll: Job? = null

    private fun watchAttached() {
        attachedPoll?.cancel()
        val session = _attached.value
        if (HerdrSessions.isDefault(session)) return
        attachedPoll = scope.launch(io) {
            while (isActive) {
                stdoutOrNull(HerdrSessions.snapshotCommand(session))?.let(::parseHerdrSnapshot)?.let { snapshot ->
                    keep(session, snapshot)
                    val notices = attentionFor(session).onSnapshot(snapshot, isOnScreen()).map { it.inSession(session) }
                    if (notices.isNotEmpty()) onNotices(notices.map(::withPaneTail))
                }
                delay(pollIntervalMs)
            }
        }
    }

    // The herdr-core terminals of this host, beside the TUI's: the same attention rules on their own memory
    // (terminal addresses are not pane ids), polled only while the setting is on. Failures stay out of
    // [failure]: a host without herdr-core is no Herdr fault.
    private val coreSource = CoreSource()
    private val coreAttention = HerdAttention(clock)
    private var corePoll: Job? = null

    private val _coreRead = MutableStateFlow<CoreRead?>(null)

    // A read in flight when the session stops or starts again ends after the clear: it is of the old connection and stores nothing.
    private val coreLock = Any()
    private var coreGeneration = 0

    private fun clearCoreRead() = synchronized(coreLock) {
        coreGeneration++
        _coreRead.value = null
    }

    /**
     * The last herdr-core read of this host's poll, whatever it said (agents, or why there are none), with the time
     * it began. The Inbox takes it instead of polling the same host again only when it is an agents read, is
     * fresh and began after the last write; any other answer it asks the host for itself. Null before the first
     * read, after [start] or [stop], and with the setting off.
     */
    val coreRead: StateFlow<CoreRead?> = _coreRead.asStateFlow()

    /** What the last `herdr-core --version` of this host said, first line; null before one did. */
    val coreVersion: String?
        get() = coreSource.version

    // The loop asks the setting each round, so switching it takes effect without a reconnect; off runs nothing.
    private fun watchCore() {
        corePoll?.cancel()
        corePoll = scope.launch(io) {
            while (isActive) {
                if (coreEnabled()) pollCore()
                delay(pollIntervalMs)
            }
        }
    }

    private suspend fun pollCore() {
        val began = clock()
        val generation = synchronized(coreLock) { coreGeneration }
        val read = coreSource.read(true, hostName, began, ::runQuiet)
        synchronized(coreLock) { if (generation == coreGeneration) _coreRead.value = CoreRead(read, began) }
        val result = read as? CoreSource.Result.Agents ?: return
        // A terminal seen not blocked has moved on from what was answered: its next block is a new one.
        // Under the terminal's lock: a press in its read, check and key is not undone from beside it.
        result.agents.filter { it.state !is AgentState.NeedsYou }.forEach { a -> CoreAnswerOnce.key(hostName, a.address).let { k -> coreAnswers.alone(k) { coreAnswers.forget(k) } } }
        // The console shows a TUI session: no core terminal is what he looks at yet.
        val notices = coreAttention.onSnapshot(CoreNotices.snapshot(result.agents), sessionOnScreen = false)
        // A new "Needs you" is a new question, though its screen may read as the one answered a moment ago.
        notices.filterIsInstance<HerdAttention.Notice.NeedsYou>().forEach { n -> CoreAnswerOnce.key(hostName, n.agent.paneId).let { k -> coreAnswers.alone(k) { coreAnswers.forget(k) } } }
        if (notices.isNotEmpty()) onNotices(notices.map { withCoreScreen(it.inSession(CoreNotices.SESSION)) })
    }

    /**
     * The panes of the tab the watched herdr-core terminal [watch] sits in, for a console that shows them ([CoreTabPanes.of]: the tab
     * that draws its address, else the tab the watch names with no pane watched); null when the setting is off, the host has no
     * herdr-core, or no tab is found. Cold: nothing is read until it is collected, and the read stops
     * with the collector. It reads at once, then every [periodMs], with the read the Spaces list makes ([CoreSpaces.read]), and
     * announces only a change. One failed read keeps the last panes (as the Spaces list keeps its states for a refresh); a second in
     * a row drops them. A host without herdr-core is no Herdr fault: [failure] is not touched.
     */
    fun tabPanes(watch: CoreWatchTarget, periodMs: Long = TAB_PANES_POLL_MS): Flow<CoreTabPanes.TabPanes?> = flow {
        var last: CoreTabPanes.TabPanes? = null
        var misses = 0
        while (true) {
            if (!coreEnabled()) {
                last = null
                misses = 0
            } else {
                when (val read = CoreSpaces.read(true, ::runQuiet)) {
                    is CoreSpaces.Result.Spaces -> {
                        misses = 0
                        last = CoreTabPanes.of(read.spaces, watch)
                    }

                    else -> if (++misses > 1) last = null
                }
            }
            emit(last)
            delay(periodMs)
        }
    }.flowOn(io).distinctUntilChanged()

    // A core "Needs you" carries the end of the terminal's screen, as a TUI one carries its pane.
    private fun withCoreScreen(notice: HerdAttention.Notice): HerdAttention.Notice {
        if (notice !is HerdAttention.Notice.NeedsYou) return notice
        val screen = runQuiet(CoreNotices.getCommand(notice.agent.paneId))?.takeIf { it.exitCode == null || it.exitCode == 0 }?.stdout?.let(CoreNotices::screenOf)
        return notice.copy(paneTail = screen?.let { HerdApproval.noticeTail(it) }, prompt = screen?.let(CoreNotices::fingerprint), cut = screen?.let { HerdApproval.ask(it)?.cut } == true)
    }

    private fun runQuiet(command: String): CommandOutput? = try {
        runner(command)
    } catch (e: Exception) {
        Timber.w(e, "herdr-core command failed on %s", hostName)
        null
    }

    /** Whether Herdr answered on this host: a snapshot of the default session, or of one the console attached. */
    val herdrAnswered: Boolean
        get() = _snapshot.value != null || _others.value.isNotEmpty()

    /** Start polling (again); a restart forgets the old state so it is not read as a transition. */
    fun start() {
        synchronized(attentions) { attentions.values.forEach { it.reset() } }
        coreAttention.reset()
        coreSource.recheck()
        clearCoreRead()
        monitor.stop()
        monitor.start()
        watchAttached()
        watchCore()
        scope.launch {
            readKeys()
            refreshSessions()
            readMachines()
        }
    }

    fun stop() {
        monitor.stop()
        attachedPoll?.cancel()
        corePoll?.cancel()
        clearCoreRead()
    }

    /** Fetch [session]'s snapshot now, outside the poll rhythm (after an action, or on opening a screen). */
    suspend fun refresh(session: String = HerdrCommands.DEFAULT_SESSION) {
        val raw = withContext(io) { stdoutOrNull(HerdrSessions.snapshotCommand(session)) } ?: return
        parseHerdrSnapshot(raw)?.let { keep(session, it) }
    }

    /** List the running sessions again and fetch every one's snapshot (the Jump to list). */
    suspend fun refreshAll() {
        refreshSessions()
        readMachines()
        _sessions.value.forEach { refresh(it) }
    }

    /** Fetch every running session the monitor does not poll (neither the default nor the attached one), one read each. */
    suspend fun refreshOthers() {
        val polled = setOf(HerdrCommands.DEFAULT_SESSION, _attached.value)
        _sessions.value.filter { it !in polled }.forEach { refresh(it) }
    }

    /** The Agents board's reads while it shows: every session at once, then the unpolled ones every [BOARD_POLL_MS]. */
    suspend fun pollBoard() {
        refreshAll()
        while (true) {
            delay(BOARD_POLL_MS)
            refreshOthers()
        }
    }

    /**
     * Keep the Needs you count fresh for the sessions the monitor does not poll while this
     * session's console shows with neither the board nor Jump to open: one read of each every
     * [OTHERS_POLL_MS] while [foreground] holds, nothing while the app is in the background.
     */
    suspend fun pollOthers(foreground: Flow<Boolean>) {
        foreground.distinctUntilChanged().collectLatest { shown ->
            while (shown) {
                delay(OTHERS_POLL_MS)
                refreshOthers()
            }
        }
    }

    /** The last [lines] lines of [paneId] in [session], as plain text; null when the read failed. */
    suspend fun readPane(paneId: String, session: String, lines: Int = HerdApproval.READ_LINES): String? = withContext(io) { stdoutOrNull(AgentsBoard.readCommand(session, paneId, lines)) }

    /** [session]'s latest snapshot, null until one landed. */
    fun snapshotOf(session: String): HerdrSessionSnapshot? = if (HerdrSessions.isDefault(session)) _snapshot.value else _others.value[session]

    /**
     * List the host's running Herdr sessions again. Off the failure line, like [readKeys]: a
     * Herdr without `session list --json` simply keeps the default session alone.
     */
    suspend fun refreshSessions() {
        val out = withContext(io) { runCatching { runner(HerdrSessions.listCommand) }.getOrNull() }
        val running = out?.takeIf { it.exitCode == null || it.exitCode == 0 }?.stdout?.let(HerdrSessions::parse) ?: return
        val names = (listOf(HerdrCommands.DEFAULT_SESSION) + running).distinct()
        _sessions.value = names
        _others.update { snapshots -> snapshots.filterKeys { it in names } }
        if (_chosen.value !in names) _chosen.value = HerdrCommands.DEFAULT_SESSION
    }

    /**
     * Read whether the host's Herdr client has saved machines. Off the failure line, like
     * [refreshSessions]: a Herdr without `machine list` simply has none; a read that never
     * ran keeps what was known.
     */
    suspend fun readMachines() {
        val out = withContext(io) { runCatching { runner(HerdrMachines.listCommand) }.getOrNull() } ?: return
        _crossesMachines.value = out.takeIf { it.exitCode == null || it.exitCode == 0 }?.stdout?.let(HerdrMachines::anyEnabled) ?: false
    }

    /** Act on [session] from now on in the Herdr panel; its snapshot follows. */
    fun choose(session: String) {
        _chosen.value = session
    }

    /**
     * The terminal attached [session]: swipes and the panel act on it from now on, and its agents get
     * notices. A session attached again starts its rules afresh: what changed while the console was
     * elsewhere is not news.
     */
    fun attach(session: String) {
        if (session != _attached.value) attentionFor(session).reset()
        _attached.value = session
        _chosen.value = session
        if (attachedPoll != null || monitor.isRunning()) watchAttached()
    }

    private fun keep(session: String, snapshot: HerdrSessionSnapshot) {
        since.observe(session, snapshot)
        if (HerdrSessions.isDefault(session)) _snapshot.value = snapshot else _others.update { it + (session to snapshot) }
    }

    /**
     * Read Herdr's keys from the host's config. Off the failure line on purpose: a
     * config that cannot be read is the prefix's [HerdrPrefix.problem], not a Herdr failure.
     */
    suspend fun readKeys() {
        val out = withContext(io) {
            try {
                runner(HerdrPrefix.readCommand)
            } catch (e: Exception) {
                Timber.w(e, "Reading the Herdr keys failed on %s", hostName)
                null
            }
        }
        _keys.value = HerdrKeys.fromRead(out)
    }

    /** Set on the session of a core terminal's console: no Herdr TUI there to type its keys into. */
    @Volatile
    var keysOff: Boolean = false

    // Whether Herdr's prefix ([keys]) went ahead of the next keystroke: the Herdr key
    // sends it as the panel opens. Herdr stays in prefix mode until a key arrives
    // (measured on Sun, herdr 0.9.0), so it is either used by the next Herdr keystroke
    // or cancelled with Esc, which Herdr swallows.
    private var prefixArmed = false

    /** Send Herdr's prefix now, so the next Herdr keystroke needs only its key. */
    fun armPrefix() {
        if (prefixArmed || keysOff) return
        prefixArmed = true
        sendKeys(_keys.value.prefix.bytes)
    }

    /** Leave prefix mode without acting: Esc, which Herdr swallows. Nothing when not armed. */
    fun cancelPrefix() {
        if (!prefixArmed) return
        prefixArmed = false
        sendKeys(ESC)
    }

    /**
     * What to write for [sequence] given the armed prefix: a Herdr keystroke (prefix, then
     * key) sends just its key; anything else cancels prefix mode first.
     */
    fun keystroke(sequence: String): String {
        if (!prefixArmed) return sequence
        val prefix = _keys.value.prefix.bytes
        if (sequence.startsWith(prefix)) {
            prefixArmed = false
            return sequence.removePrefix(prefix)
        }
        cancelPrefix()
        return sequence
    }

    /**
     * Move the attached client one workspace [down] (the next in the sidebar) or up through
     * Herdr's own switcher, which walks every connected machine's workspaces where `workspace
     * focus` reaches only this host's. The keys go out together: herdr 0.9.3 took them in one
     * write every time (measured). Returns why nothing was sent when the host binds a switcher
     * key to nothing Mercurio can send.
     */
    fun switchWorkspace(down: Boolean): String? {
        if (keysOff) return KEYS_OFF_REASON
        val keys = _keys.value
        val strokes = keys.switchWorkspace(down) ?: return keys.switchProblem(down)
        sendStrokes(strokes)
        scope.launch { refresh(_attached.value) }
        return null
    }

    /** Type [strokes] into the attached client, in order and together (see [switchWorkspace]). */
    fun sendStrokes(strokes: List<HerdrStroke>) {
        if (keysOff) return
        strokes.forEach { stroke ->
            when (stroke) {
                is HerdrStroke.Bytes -> sendKeys(keystroke(stroke.bytes))
                is HerdrStroke.Key -> sendKey(stroke.key)
            }
        }
    }

    /** Clear the result line (the sheet closed). */
    fun clearResult() {
        _result.value = null
    }

    /**
     * Run [action] (with [text] for a rename) in [session]. Keystrokes go to the PTY at
     * once, whatever the session; commands run off the main thread, and success refreshes
     * that session's snapshot.
     */
    fun perform(action: HerdrAction, text: String? = null, session: String = HerdrCommands.DEFAULT_SESSION) {
        val builder = if (HerdrSessions.isDefault(session)) commands else HerdrSessions.commands(session)
        when (val invocation = builder.build(action, snapshotOf(session), text, _keys.value)) {
            null -> _result.value = HerdResult.Unavailable(action)

            is HerdrInvocation.Keys -> if (keysOff) {
                _result.value = HerdResult.Unavailable(action)
            } else {
                sendKeys(keystroke(invocation.sequence))
                _result.value = HerdResult.Succeeded(action)
            }

            is HerdrInvocation.Cli -> {
                // A command runs beside the PTY; a waiting prefix would eat the next keystroke.
                cancelPrefix()
                _result.value = HerdResult.Running(action)
                scope.launch {
                    val out = withContext(io) { run(invocation.command) }
                    val error = HerdrApi.parseCommandError(out)
                    _result.value = if (error != null) {
                        HerdResult.Failed(action, oneLine(error.message.ifBlank { error.code }))
                    } else {
                        HerdResult.Succeeded(action, out?.stdout?.trim()?.takeIf { action == HerdrAction.ExplainDetection })
                    }
                    if (error == null) refresh(session)
                }
            }
        }
    }

    /**
     * Answer the blocked agent in [session]'s [paneId] from its notification: read a fresh
     * snapshot of that session and send [answer]'s key only if that pane is still blocked
     * on an answerable agent, and, when [seq] is given, at the `state_change_seq` the
     * prompt was shown at.
     */
    suspend fun answer(paneId: String, answer: HerdAnswer, session: String = HerdrCommands.DEFAULT_SESSION, seq: Long?): HerdAnswerOutcome = answer(paneId, answer.key, session, seq)

    /**
     * [answer] with [keys] from a notification or a card: only for the prompt it showed, so one with neither a
     * [seq] nor a [prompt] (the hash of the prompt the notice carried) to hold the answer to is refused
     * as [HerdAnswerOutcome.Unproven].
     */
    suspend fun answerShown(paneId: String, keys: String, session: String, seq: Long?, prompt: Int?): HerdAnswerOutcome = if (seq == null && prompt == null) {
        HerdAnswerOutcome.Unproven
    } else {
        answer(paneId, keys, session, seq, prompt)
    }

    /**
     * [answer] with [keys] for the key: a Herdr key name, or the number of the option a tap picked. A null [seq]
     * holds the answer to no state change: only a caller that means that passes it. [prompt], when given, is
     * the hash of the prompt the user saw ([CoreNotices.fingerprint]): the pane is read again and the key goes
     * only if it still shows that prompt.
     */
    suspend fun answer(paneId: String, keys: String, session: String = HerdrCommands.DEFAULT_SESSION, seq: Long?, prompt: Int? = null): HerdAnswerOutcome = withContext(io) {
        val snapshot = stdoutOrNull(HerdrSessions.snapshotCommand(session))?.let { parseHerdrSnapshot(it) }
            ?: return@withContext HerdAnswerOutcome.Failed(FixPrompt.herdrReason(_failure.value))
        keep(session, snapshot)
        HerdApproval.guard(snapshot, paneId, seq)?.let { return@withContext it }
        if (prompt != null) {
            val screen = stdoutOrNull(AgentsBoard.readCommand(session, paneId, HerdApproval.READ_LINES))
            if (screen == null || CoreNotices.fingerprint(screen) != prompt) return@withContext HerdAnswerOutcome.PromptChanged
            // A screen that reads as cut gets no answer: what the notice showed may have hidden the command.
            if (HerdApproval.ask(screen)?.cut == true) return@withContext HerdAnswerOutcome.Unproven
        }
        val error = HerdrApi.parseCommandError(run(HerdApproval.sendKeysCommand(paneId, keys, session)))
        if (error != null) return@withContext HerdAnswerOutcome.Failed(oneLine(error.message.ifBlank { error.code }))
        attentionFor(session).answered(paneId)
        HerdAnswerOutcome.Sent
    }

    /**
     * Answer the core agent blocked in terminal [address] from its notification: re-read the terminal
     * (`hc get`) and press [answer]'s key only while it still blocks on a permission prompt and its turn
     * is still [turn], the one the notice was raised at, and its screen still the one [prompt] fingerprints.
     * One answer per block: a second press of the same block is [HerdAnswerOutcome.AlreadyAnswered] ([CoreAnswerOnce]).
     */
    suspend fun answerCore(address: String, answer: HerdAnswer, turn: Int?, prompt: Int?, since: Long? = null): HerdAnswerOutcome = answerCoreOnce(
        address,
        since,
        guard = { fresh, screen -> CoreNotices.guard(fresh, turn, screen, prompt) },
        keys = { CoreNotices.keysCommand(address, answer) },
    )

    /**
     * Pick option [option] (its number) on the core agent's menu in terminal [address], from its notification's
     * button: re-read the terminal and press the number only while [CoreNotices.guardOption] allows it (the same
     * turn, the menu [mark] showed, an option of it). One answer per block, as [answerCore].
     */
    suspend fun answerCoreOption(address: String, option: String, turn: Int?, mark: Int?, since: Long? = null): HerdAnswerOutcome = answerCoreOnce(
        address,
        since,
        guard = { fresh, screen -> CoreNotices.guardOption(fresh, turn, screen, mark, option) },
        keys = { CoreNotices.optionKeysCommand(address, option) },
    )

    /**
     * Read, check and press on terminal [address] with no other press of it in between ([CoreAnswerOnce.alone]).
     * [guard] judges the fresh read; [keys] builds the command only once the check passed.
     */
    private suspend fun answerCoreOnce(
        address: String,
        since: Long?,
        guard: (Agent?, String?) -> HerdAnswerOutcome?,
        keys: () -> String,
    ): HerdAnswerOutcome = withContext(io) {
        if (!CoreNotices.isAddress(address)) return@withContext HerdAnswerOutcome.Failed("not a terminal address")
        val key = CoreAnswerOnce.key(hostName, address)
        coreAnswers.alone(key) {
            val got = runQuiet(CoreNotices.getCommand(address))
            if (got == null || (got.exitCode != null && got.exitCode != 0)) return@alone HerdAnswerOutcome.Failed("could not read the terminal")
            val fresh = CoreSource().parseOne(got.stdout, hostName, clock())
            val screen = CoreNotices.screenOf(got.stdout)
            guard(fresh, screen)?.let {
                // Not blocked, or blocked on something else: what was answered is over.
                if (it == HerdAnswerOutcome.NotBlocked || it == HerdAnswerOutcome.PromptChanged) coreAnswers.forget(key)
                return@alone it
            }
            // The guard passed, so the agent has a turn and a screen.
            val turn = checkNotNull(fresh?.turn)
            val shown = screen?.let(HerdApproval::noticeTail)?.hashCode()
            if (coreAnswers.answered(key, turn, shown, clock())) return@alone HerdAnswerOutcome.AlreadyAnswered
            val sent = runQuiet(keys())
            if (sent == null || (sent.exitCode != null && sent.exitCode != 0)) return@alone HerdAnswerOutcome.Failed(oneLine(sent?.stderr.orEmpty()).ifBlank { "the key did not reach the terminal" })
            coreAnswers.remember(key, turn, shown, clock(), since)
            coreAttention.answered(address)
            HerdAnswerOutcome.Sent
        }
    }

    /**
     * Reply to the agent waiting in [session]'s [paneId] from its board card: read a fresh
     * snapshot of that session and run [command], the reply typed into that pane, only if
     * the pane still holds a blocked agent.
     */
    suspend fun reply(paneId: String, session: String, command: String): HerdAnswerOutcome = withContext(io) {
        val snapshot = stdoutOrNull(HerdrSessions.snapshotCommand(session))?.let { parseHerdrSnapshot(it) }
            ?: return@withContext HerdAnswerOutcome.Failed(FixPrompt.herdrReason(_failure.value))
        keep(session, snapshot)
        if (snapshot.agents.none { it.paneId == paneId && it.agentStatus == HerdrAgentStatus.BLOCKED }) return@withContext HerdAnswerOutcome.NotBlocked
        val error = HerdrApi.parseCommandError(run(command))
        if (error != null) return@withContext HerdAnswerOutcome.Failed(oneLine(error.message.ifBlank { error.code }))
        HerdAnswerOutcome.Sent
    }

    /**
     * Run [command] on the host's connection without touching the Herdr failure state: for readers
     * that are not Herdr, such as the Inbox's herdr-core read. Null when it did not answer: it may never have run, or it ran and
     * its answer did not come (a timeout after the host took the command).
     */
    fun exec(command: String): CommandOutput? = try {
        runner(command)
    } catch (e: Exception) {
        Timber.w(e, "Command failed on %s", hostName)
        null
    }

    private fun stdoutOrNull(command: String): String? = run(command)?.takeIf { it.exitCode == null || it.exitCode == 0 }?.stdout

    private fun run(command: String): CommandOutput? {
        val out = try {
            runner(command)
        } catch (e: Exception) {
            // Timeouts, a dropped connection: report it as "no answer" (the command may have run), not a crash.
            Timber.w(e, "Herdr command failed on %s", hostName)
            _failure.value = HerdrFailure(command, exitCode = null, stderr = e.toString(), stdout = "", sessionUp = true)
            return null
        }
        _failure.value = when {
            out == null -> HerdrFailure(command, exitCode = null, stderr = "", stdout = "", sessionUp = false)
            out.exitCode != null && out.exitCode != 0 -> HerdrFailure(command, out.exitCode, out.stderr, out.stdout, sessionUp = true)
            else -> null
        }
        return out
    }

    private fun oneLine(message: String): String = message.lineSequence().firstOrNull { it.isNotBlank() }?.trim()?.take(MAX_ERROR_CHARS) ?: message

    companion object {
        /** Why a Herdr key is not sent on a core terminal's console. */
        const val KEYS_OFF_REASON = "Herdr keys are not sent to a core terminal"

        const val POLL_INTERVAL_MS = 4_000L

        /** How often a console reads the panes of its watched terminal's tab: as often as the Spaces list reads. */
        const val TAB_PANES_POLL_MS = 10_000L

        /** How often the open Agents board reads the sessions the monitor does not poll. */
        const val BOARD_POLL_MS = 3 * POLL_INTERVAL_MS

        /** How often the console reads them for the Needs you count, with the board and Jump to closed. */
        const val OTHERS_POLL_MS = 30_000L
        private const val MAX_ERROR_CHARS = 160
    }
}
