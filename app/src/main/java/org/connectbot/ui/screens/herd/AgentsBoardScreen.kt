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

package org.connectbot.ui.screens.herd

import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.ExpandLess
import androidx.compose.material.icons.filled.ExpandMore
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextField
import androidx.compose.material3.TextFieldDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.repeatOnLifecycle
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import org.connectbot.R
import org.connectbot.ui.components.DotStyle
import org.connectbot.ui.components.KeyTone
import org.connectbot.ui.components.MonoLabel
import org.connectbot.ui.components.OrmusGroup
import org.connectbot.ui.components.OrmusKey
import org.connectbot.ui.components.StatusDot
import org.connectbot.ui.components.WORD_KEY_PADDING
import org.connectbot.ui.screens.chat.AgentChat
import org.connectbot.ui.screens.chat.AskOptions
import org.connectbot.ui.screens.chat.AskQuestion
import org.connectbot.ui.screens.chat.ChatAsk
import org.connectbot.ui.theme.Ormus
import org.connectbot.ui.theme.OrmusCornerShape
import org.connectbot.ui.theme.OrmusMono
import org.connectbot.usage.LocalUsageLog
import org.connectbot.usage.UsageActions
import solutions.ormus.logos.herd.AgentsBoard
import solutions.ormus.logos.herd.BoardCard
import solutions.ormus.logos.herd.BoardColumn
import solutions.ormus.logos.herd.CoreNotices
import solutions.ormus.logos.herd.HerdAnswer
import solutions.ormus.logos.herd.HerdAnswerOutcome
import solutions.ormus.logos.herd.HerdApproval
import solutions.ormus.logos.herd.HerdSession
import solutions.ormus.logos.herd.HerdrAgentStatus
import solutions.ormus.logos.herd.HerdrCommands
import solutions.ormus.logos.herd.HerdrSessionSnapshot
import solutions.ormus.logos.herd.HerdrSessions

/** Test tag on every agent card, in the order shown. */
const val BOARD_CARD_TAG = "board_card"

/** Test tag on every section's group container: its label and its cards. */
const val BOARD_GROUP_TAG = "board_group"

/** Test tag on a waiting agent's reply box. */
const val BOARD_REPLY_TAG = "board_reply"

/** Full screen, drawn edge to edge: [AgentsBoardContent] keeps its own parts clear of the bars. */
internal val BOARD_DIALOG_PROPERTIES = DialogProperties(usePlatformDefaultWidth = false, decorFitsSystemWindows = false)

/** The board lays its sections side by side from this width (a tablet, an open foldable). */
private val BOARD_COLUMNS_MIN_WIDTH = 720.dp

/** How often the cards' "in this state for" ages move on. */
private const val AGE_TICK_MS = 30_000L

/** Lines of an open card's screen it shows. */
private const val SCREEN_LINES = 8

/**
 * The Agents board, full screen: every agent of every running Herdr session on the host,
 * in Needs you, Working, Done and Idle. Live from the snapshots the Herdr side already
 * polls (the default session and the attached one); the other sessions are read as it
 * opens and every few polls while it shows. A tap opens the agent's chat ([onChat]), or
 * jumps to it when it has none ([onJump], also a long press); its option keys (or Approve
 * and Deny) and the reply box answer a waiting agent in its own session.
 */
@Composable
fun AgentsBoardDialog(
    session: HerdSession,
    onChat: (BoardCard) -> Unit,
    onJump: (BoardCard) -> Unit,
    onDismiss: () -> Unit,
) {
    val sessions by session.sessions.collectAsState()
    val primary by session.snapshot.collectAsState()
    val others by session.others.collectAsState()
    val lifecycle = LocalLifecycleOwner.current
    val scope = rememberCoroutineScope()
    LaunchedEffect(session) {
        lifecycle.repeatOnLifecycle(Lifecycle.State.STARTED) { session.pollBoard() }
    }
    val now by produceState(System.currentTimeMillis()) {
        while (true) {
            delay(AGE_TICK_MS)
            value = System.currentTimeMillis()
        }
    }
    val snapshots = boardSnapshots(primary, others, sessions)
    // What came of the last answer on each card that did not reach its agent, by card key.
    var answers by remember { mutableStateOf(mapOf<String, HerdAnswerOutcome>()) }
    fun outcome(card: BoardCard, outcome: HerdAnswerOutcome) {
        answers = if (outcome is HerdAnswerOutcome.Sent) answers - card.key else answers + (card.key to outcome)
    }

    // Approve, Deny or an option key, then the agent's state read again, so the card moves on.
    fun answer(card: BoardCard, keys: String, prompt: Int?) = scope.launch {
        val outcome = session.answerShown(card.paneId, keys, card.session, card.seq, prompt)
        outcome(card, outcome)
        if (outcome is HerdAnswerOutcome.Sent) session.refresh(card.session)
    }
    Dialog(
        onDismissRequest = onDismiss,
        properties = BOARD_DIALOG_PROPERTIES,
    ) {
        AgentsBoardContent(
            cards = AgentsBoard.cards(snapshots, session.since::of),
            loading = primary == null,
            now = now,
            canChat = { card -> canChat(snapshots[card.session], card) },
            onChat = onChat,
            onJump = onJump,
            onAnswer = { card, reply, prompt -> answer(card, reply.key, prompt) },
            onPick = { card, keys -> answer(card, keys, null) },
            onReply = { card, text ->
                scope.launch { outcome(card, session.reply(card.paneId, card.session, AgentChat.sendCommand(card.paneId, text, card.session))) }
            },
            readScreen = { card -> session.readPane(card.paneId, card.session) },
            onRefresh = { scope.launch { session.refreshAll() } },
            onClose = onDismiss,
            answers = answers,
        )
    }
}

private fun canChat(snapshot: HerdrSessionSnapshot?, card: BoardCard): Boolean = AgentChat.target(snapshot, pane = card.paneId, herdrSession = card.session) != null

@Composable
fun AgentsBoardContent(
    cards: List<BoardCard>,
    loading: Boolean,
    now: Long,
    canChat: (BoardCard) -> Boolean,
    onChat: (BoardCard) -> Unit,
    onJump: (BoardCard) -> Unit,
    onAnswer: (BoardCard, HerdAnswer, Int?) -> Unit,
    /** A tap on an option key of a card's ask: the card and that option's keys. */
    onPick: (BoardCard, String) -> Unit,
    onReply: (BoardCard, String) -> Unit,
    readScreen: suspend (BoardCard) -> String?,
    onRefresh: () -> Unit,
    onClose: () -> Unit,
    modifier: Modifier = Modifier,
    /** By card key, the last Approve, Deny, option or reply that did not reach that card's agent. */
    answers: Map<String, HerdAnswerOutcome> = emptyMap(),
    /** The bars and keyboard to keep clear of: the dialog draws edge to edge, under the status bar. */
    windowInsets: WindowInsets = WindowInsets.safeDrawing,
) {
    val usage = LocalUsageLog.current
    val sections = AgentsBoard.sections(cards)
    // Open cards by session and pane; an open card shows its screen and context use.
    var open by rememberSaveable { mutableStateOf(setOf<String>()) }
    val actions = CardActions(
        now = now,
        isOpen = { "${it.session}/${it.paneId}" in open },
        toggle = { card ->
            val key = "${card.session}/${card.paneId}"
            if (key !in open) usage.log(UsageActions.BOARD_MORE)
            open = if (key in open) open - key else open + key
        },
        tap = { card ->
            if (canChat(card)) {
                usage.log(UsageActions.BOARD_CHAT)
                onChat(card)
            } else {
                usage.log(UsageActions.BOARD_JUMP)
                onJump(card)
            }
        },
        longPress = { card ->
            usage.log(UsageActions.BOARD_JUMP)
            onJump(card)
        },
        answer = { card, reply, prompt ->
            usage.log(if (reply == HerdAnswer.APPROVE) UsageActions.BOARD_APPROVE else UsageActions.BOARD_DENY)
            onAnswer(card, reply, prompt)
        },
        pick = { card, keys ->
            usage.log(UsageActions.BOARD_OPTION)
            onPick(card, keys)
        },
        reply = { card, text ->
            usage.log(UsageActions.BOARD_REPLY)
            onReply(card, text)
        },
        readScreen = readScreen,
        outcome = { answers[it.key] },
    )
    Surface(modifier = modifier.fillMaxSize(), color = MaterialTheme.colorScheme.background) {
        Column(
            modifier = Modifier
                .fillMaxSize()
                .windowInsetsPadding(windowInsets),
        ) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 4.dp, vertical = 4.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                IconButton(onClick = {
                    usage.log(UsageActions.BOARD_CLOSE)
                    onClose()
                }) {
                    Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = stringResource(R.string.board_close))
                }
                Text(stringResource(R.string.board_title), style = MaterialTheme.typography.titleLarge, modifier = Modifier.weight(1f))
                IconButton(onClick = {
                    usage.log(UsageActions.BOARD_REFRESH)
                    onRefresh()
                }) {
                    Icon(Icons.Default.Refresh, contentDescription = stringResource(R.string.board_refresh))
                }
            }
            when {
                loading -> Note(stringResource(R.string.board_loading))

                cards.isEmpty() -> Note(stringResource(R.string.board_empty))

                else -> BoxWithConstraints(modifier = Modifier.weight(1f).fillMaxWidth()) {
                    if (maxWidth >= BOARD_COLUMNS_MIN_WIDTH) {
                        // Wide: a kanban, one scrolling column per section, each section one group.
                        Row(modifier = Modifier.fillMaxSize().padding(horizontal = 8.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            sections.forEach { (column, inColumn) ->
                                LazyColumn(modifier = Modifier.weight(1f)) {
                                    section(column, inColumn, actions)
                                }
                            }
                        }
                    } else {
                        // A phone: the sections stacked, each one group with its cards.
                        LazyColumn(modifier = Modifier.fillMaxSize().padding(horizontal = 12.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                            sections.forEach { (column, inColumn) ->
                                section(column, inColumn, actions)
                            }
                        }
                    }
                }
            }
        }
    }
}

/** What a card does on a tap, a long press, its fold key, its answer and option keys and its reply box. */
private class CardActions(
    val now: Long,
    val isOpen: (BoardCard) -> Boolean,
    val toggle: (BoardCard) -> Unit,
    val tap: (BoardCard) -> Unit,
    val longPress: (BoardCard) -> Unit,
    val answer: (BoardCard, HerdAnswer, Int?) -> Unit,
    val pick: (BoardCard, String) -> Unit,
    val reply: (BoardCard, String) -> Unit,
    val readScreen: suspend (BoardCard) -> String?,
    val outcome: (BoardCard) -> HerdAnswerOutcome?,
)

/** One section as one group: its name and count over a container holding its cards, or the empty line. */
private fun LazyListScope.section(column: BoardColumn, cards: List<BoardCard>, actions: CardActions) {
    item(key = column.name) {
        // Needs you speaks in gold while anyone waits.
        val gold = column == BoardColumn.NEEDS_YOU && cards.isNotEmpty()
        OrmusGroup(
            label = stringResource(R.string.board_section, stringResource(sectionName(column)), cards.size),
            labelColor = if (gold) Ormus.extras.status.blocked else MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.padding(bottom = 4.dp).testTag(BOARD_GROUP_TAG),
        ) {
            if (cards.isEmpty()) {
                row { EmptyLine(column) }
            } else {
                cards.forEach { card -> row(key = "${card.session}/${card.paneId}") { AgentCard(card, actions) } }
            }
        }
    }
}

@Composable
private fun Note(text: String) {
    Text(
        text,
        style = MaterialTheme.typography.bodyMedium,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
        modifier = Modifier.padding(horizontal = 16.dp, vertical = 12.dp),
    )
}

private fun sectionName(column: BoardColumn): Int = when (column) {
    BoardColumn.NEEDS_YOU -> R.string.board_needs_you
    BoardColumn.WORKING -> R.string.board_working
    BoardColumn.DONE -> R.string.board_done
    BoardColumn.IDLE -> R.string.board_idle
}

@Composable
private fun EmptyLine(column: BoardColumn) {
    Text(
        stringResource(
            when (column) {
                BoardColumn.NEEDS_YOU -> R.string.board_needs_you_empty
                BoardColumn.WORKING -> R.string.board_working_empty
                BoardColumn.DONE -> R.string.board_done_empty
                BoardColumn.IDLE -> R.string.board_idle_empty
            },
        ),
        style = MaterialTheme.typography.bodySmall,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
        modifier = Modifier.padding(horizontal = 12.dp, vertical = 10.dp),
    )
}

/**
 * One agent: its kind and how long it has been in this state, its task (the terminal
 * title), where it lives. A waiting agent's card reads its screen for the ask, set apart in
 * its own block with a key per option where a tap picks it, else Approve and Deny (when
 * they answer its prompt), and a reply box. The fold key reads the
 * screen once, for the screen's last lines and the context use.
 */
@Composable
private fun AgentCard(card: BoardCard, actions: CardActions) {
    val status = Ormus.extras.status
    val (color, style) = when (card.state) {
        HerdrAgentStatus.BLOCKED -> status.blocked to DotStyle.FILLED
        HerdrAgentStatus.WORKING -> status.working to DotStyle.RING
        HerdrAgentStatus.DONE -> status.done to DotStyle.FILLED
        HerdrAgentStatus.IDLE, HerdrAgentStatus.UNKNOWN -> status.idle to DotStyle.HOLLOW
    }
    val isOpen = actions.isOpen(card)
    Surface(
        modifier = Modifier
            .fillMaxWidth()
            .testTag(BOARD_CARD_TAG)
            .combinedClickable(role = Role.Button, onClick = { actions.tap(card) }, onLongClick = { actions.longPress(card) }),
        // The section's group is the container: a card is a row of it, split by its hairlines.
        color = Color.Transparent,
    ) {
        Column(modifier = Modifier.padding(start = 12.dp, end = 4.dp, top = 4.dp, bottom = 10.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                StatusDot(color = color, style = style, size = 8.dp)
                Spacer(Modifier.width(8.dp))
                Text(
                    (card.agent ?: stringResource(R.string.board_agent)).uppercase(),
                    style = MaterialTheme.typography.labelLarge,
                    fontFamily = OrmusMono,
                    color = if (card.state == HerdrAgentStatus.BLOCKED) status.blocked else MaterialTheme.colorScheme.onSurface,
                )
                card.since?.let { since ->
                    Text(
                        " · " + AgentsBoard.age(actions.now - since),
                        style = MaterialTheme.typography.labelLarge,
                        fontFamily = OrmusMono,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                Spacer(Modifier.weight(1f))
                IconButton(onClick = { actions.toggle(card) }) {
                    Icon(
                        if (isOpen) Icons.Default.ExpandLess else Icons.Default.ExpandMore,
                        contentDescription = stringResource(if (isOpen) R.string.board_less else R.string.board_more),
                    )
                }
            }
            card.title?.let { title ->
                Text(
                    title,
                    style = MaterialTheme.typography.bodyMedium,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.padding(end = 8.dp),
                )
            }
            MonoLabel(
                listOf(
                    card.workspaceLabel.ifBlank { card.workspaceNumber.toString() },
                    card.tabLabel.ifBlank { card.tabNumber.toString() },
                    card.session,
                ).joinToString(" · "),
                modifier = Modifier.padding(top = 4.dp, end = 8.dp),
            )
            val blocked = card.state == HerdrAgentStatus.BLOCKED
            val screen = paneScreen(card, actions.readScreen, wanted = blocked || isOpen)
            // Keys only off a read of this prompt: a newer one waits for its own read.
            val current = screen.text?.takeIf { screen.seq == card.seq }
            val ask = screen.text?.takeIf { blocked }?.let(ChatAsk::onScreen)
            val keys = ask?.options?.takeIf { current != null && card.answerable }?.let { HerdApproval.optionKeys(card.agent, it) }
            if (blocked) Ask(screen, ask, keys) { actions.pick(card, it) }
            if (isOpen) Screen(screen, saysReading = !blocked)
            if (keys == null && card.approval(current) != null) {
                Row(modifier = Modifier.padding(top = 8.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    OrmusKey(
                        label = stringResource(R.string.chat_approve),
                        onClick = { actions.answer(card, HerdAnswer.APPROVE, CoreNotices.fingerprint(current.orEmpty())) },
                        tone = KeyTone.ON,
                        contentPadding = WORD_KEY_PADDING,
                    )
                    OrmusKey(
                        label = stringResource(R.string.chat_deny),
                        onClick = { actions.answer(card, HerdAnswer.DENY, CoreNotices.fingerprint(current.orEmpty())) },
                        contentPadding = WORD_KEY_PADDING,
                    )
                }
            }
            actions.outcome(card)?.let { AnswerLine(it) }
            if (blocked) ReplyBox(card, actions.reply)
        }
    }
}

/** Why this card's last answer did not reach its agent, in gold: the only raised voice, never red. */
@Composable
private fun AnswerLine(outcome: HerdAnswerOutcome) {
    val text = when (outcome) {
        HerdAnswerOutcome.Sent -> return
        HerdAnswerOutcome.NotBlocked -> stringResource(R.string.board_answer_not_blocked)
        HerdAnswerOutcome.PromptChanged -> stringResource(R.string.board_answer_prompt_changed)
        HerdAnswerOutcome.Unproven -> stringResource(R.string.notification_herd_open_app)
        HerdAnswerOutcome.AlreadyAnswered -> stringResource(R.string.notification_herd_nothing_more_sent)
        is HerdAnswerOutcome.Failed -> stringResource(R.string.board_answer_failed, outcome.reason)
    }
    Text(
        text,
        style = MaterialTheme.typography.bodyMedium,
        color = MaterialTheme.colorScheme.primary,
        modifier = Modifier.padding(top = 6.dp, end = 8.dp),
    )
}

/** A card's read of its pane's screen: [read] once it came back, [text] null when it failed, [seq] the agent's state when read. */
private class PaneScreen(val read: Boolean, val text: String?, val seq: Long? = null)

/** [card]'s screen while [wanted]: one read when it is wanted and when the agent changes state, never on a timer. */
@Composable
private fun paneScreen(card: BoardCard, readScreen: suspend (BoardCard) -> String?, wanted: Boolean): PaneScreen {
    var screen by remember { mutableStateOf(PaneScreen(read = false, text = null)) }
    val reader by rememberUpdatedState(readScreen)
    LaunchedEffect(card.session, card.paneId, card.state, card.seq, wanted) {
        if (wanted) screen = PaneScreen(read = true, text = reader(card), seq = card.seq)
    }
    return screen
}

/**
 * A waiting agent's [ask], found on its [screen] the way the chat finds it, in a block of
 * its own: the question in gold, then its options, keys when [keys] picks them ([onPick]).
 */
@Composable
private fun Ask(screen: PaneScreen, ask: ChatAsk.Blocked?, keys: List<String>?, onPick: (String) -> Unit) {
    Surface(
        color = MaterialTheme.colorScheme.surfaceContainerHighest,
        shape = OrmusCornerShape,
        modifier = Modifier.padding(top = 6.dp, end = 8.dp).fillMaxWidth(),
    ) {
        Column(modifier = Modifier.padding(8.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            when {
                !screen.read -> MonoLabel(stringResource(R.string.board_reading))

                screen.text == null -> MonoLabel(stringResource(R.string.board_read_failed))

                ask != null -> {
                    if (ask.question.isNotEmpty()) AskQuestion(ask.question)
                    AskOptions(ask.options, keys, onPick)
                }
            }
        }
    }
}

/**
 * An open card's screen: the context use a Claude Code status line shows, then the screen's
 * last lines. [saysReading] when no ask above it already says the read is under way or failed.
 */
@Composable
private fun Screen(screen: PaneScreen, saysReading: Boolean) {
    val text = screen.text
    Column(modifier = Modifier.padding(top = 6.dp, end = 8.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
        when {
            !screen.read -> if (saysReading) MonoLabel(stringResource(R.string.board_reading))

            text == null -> if (saysReading) MonoLabel(stringResource(R.string.board_read_failed))

            else -> {
                AgentsBoard.contextUse(text)?.let { use ->
                    MonoLabel(
                        if (use.detail != null) stringResource(R.string.board_context_detail, use.percent, use.detail) else stringResource(R.string.board_context, use.percent),
                        color = MaterialTheme.colorScheme.onSurface,
                    )
                }
                HerdApproval.tail(text, SCREEN_LINES)?.let { tail ->
                    Surface(color = MaterialTheme.colorScheme.surfaceContainerHighest, shape = OrmusCornerShape) {
                        Text(
                            tail,
                            style = MaterialTheme.typography.bodySmall,
                            fontFamily = OrmusMono,
                            modifier = Modifier.padding(8.dp).fillMaxWidth(),
                        )
                    }
                }
            }
        }
    }
}

/** A waiting agent's reply box: what you type goes into its pane, in its session, then Enter. */
@Composable
private fun ReplyBox(card: BoardCard, onReply: (BoardCard, String) -> Unit) {
    var text by rememberSaveable(card.session, card.paneId) { mutableStateOf("") }
    fun send() {
        if (text.isBlank()) return
        onReply(card, text)
        text = ""
    }
    Row(
        modifier = Modifier.padding(top = 8.dp, end = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        TextField(
            value = text,
            onValueChange = { text = it },
            placeholder = { Text(stringResource(R.string.chat_reply_hint, card.agent ?: stringResource(R.string.board_agent)), maxLines = 1) },
            maxLines = 3,
            keyboardOptions = KeyboardOptions(imeAction = ImeAction.Send),
            keyboardActions = KeyboardActions(onSend = { send() }),
            colors = TextFieldDefaults.colors(
                focusedContainerColor = MaterialTheme.colorScheme.surfaceContainerHighest,
                unfocusedContainerColor = MaterialTheme.colorScheme.surfaceContainerHighest,
                focusedIndicatorColor = Color.Transparent,
                unfocusedIndicatorColor = Color.Transparent,
                cursorColor = MaterialTheme.colorScheme.primary,
            ),
            shape = OrmusCornerShape,
            modifier = Modifier
                .weight(1f)
                .testTag(BOARD_REPLY_TAG),
        )
        OrmusKey(
            label = stringResource(R.string.chat_send),
            onClick = { send() },
            enabled = text.isNotBlank(),
            contentPadding = WORD_KEY_PADDING,
        )
    }
}

/** The Herdr panel's key that opens the board, naming how many agents need the user in gold. */
@Composable
internal fun BoardKey(needsYou: Int, onClick: () -> Unit) {
    OrmusKey(
        label = if (needsYou > 0) stringResource(R.string.board_open_count, needsYou) else stringResource(R.string.board_open),
        onClick = onClick,
        tone = if (needsYou > 0) KeyTone.ACCENT else KeyTone.PLAIN,
        contentPadding = WORD_KEY_PADDING,
    )
}

/** The snapshots the board shows: [primary] (the default session's) and the [others] still running. */
internal fun boardSnapshots(primary: HerdrSessionSnapshot?, others: Map<String, HerdrSessionSnapshot>, sessions: List<String>): Map<String, HerdrSessionSnapshot> = buildMap {
    primary?.let { put(HerdrCommands.DEFAULT_SESSION, it) }
    putAll(others.filterKeys { it in sessions && !HerdrSessions.isDefault(it) })
}

/** How many agents wait for the user in every session the Herdr side holds a snapshot of. */
internal fun boardNeedsYou(primary: HerdrSessionSnapshot?, others: Map<String, HerdrSessionSnapshot>, sessions: List<String>): Int = AgentsBoard.needsYou(boardSnapshots(primary, others, sessions))
