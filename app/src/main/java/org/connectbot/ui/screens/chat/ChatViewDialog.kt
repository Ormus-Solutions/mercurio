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

package org.connectbot.ui.screens.chat

import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectHorizontalDragGestures
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.layout.wrapContentHeight
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.Terminal
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextField
import androidx.compose.material3.TextFieldDefaults
import androidx.compose.material3.pulltorefresh.PullToRefreshBox
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.SubcomposeLayout
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.em
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.hilt.lifecycle.viewmodel.compose.hiltViewModel
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.repeatOnLifecycle
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import org.connectbot.R
import org.connectbot.service.TerminalBridge
import org.connectbot.ui.components.BubbleAuthor
import org.connectbot.ui.components.KeyTone
import org.connectbot.ui.components.OrmusBubble
import org.connectbot.ui.components.OrmusKey
import org.connectbot.ui.components.WORD_KEY_PADDING
import org.connectbot.ui.theme.Ormus
import org.connectbot.ui.theme.OrmusContainerShape
import org.connectbot.ui.theme.OrmusCornerShape
import org.connectbot.ui.theme.OrmusMono
import org.connectbot.usage.LocalUsageLog
import org.connectbot.usage.UsageActions
import solutions.ormus.logos.herd.AgentsBoard
import solutions.ormus.logos.herd.BoardCard
import solutions.ormus.logos.herd.HerdAnswer
import solutions.ormus.logos.herd.HerdAnswerOutcome
import solutions.ormus.logos.herd.HerdApproval
import solutions.ormus.logos.herd.HerdrAgentStatus
import solutions.ormus.logos.herd.HerdrCommands
import solutions.ormus.logos.herd.HerdrSessions
import kotlin.math.abs

/** Test tags on the chat's parts. */
const val CHAT_LIST_TAG = "chat_list"
const val CHAT_USER_TAG = "chat_user"
const val CHAT_AGENT_TAG = "chat_agent"
const val CHAT_TOOL_TAG = "chat_tool"
const val CHAT_TOOLS_TAG = "chat_tools"
const val CHAT_TURN_TAG = "chat_turn"
const val CHAT_REPLY_TAG = "chat_reply"
const val CHAT_WAITING_TAG = "chat_waiting"
const val CHAT_ASK_TAG = "chat_ask"

/** Test tag on the strip of agent chips under the header, one per active agent. */
const val CHAT_SCAN_TAG = "chat_scan"

/** Full screen, drawn edge to edge: [ChatContent] keeps its own parts clear of the bars. */
internal val CHAT_DIALOG_PROPERTIES = DialogProperties(usePlatformDefaultWidth = false, decorFitsSystemWindows = false)

// A user bubble leaves the left of the screen to the agent, like a messaging app.
private val BUBBLE_MAX_WIDTH = 320.dp

// An agent reply reads at about 75 characters a line at most (16sp Inter) on a wide screen.
private val REPLY_MAX_WIDTH = 560.dp

// A reply longer than this many lines shows its start and a Show more key.
private const val REPLY_LINES = 12

// The working card's elapsed time reads in minutes; this keeps it current.
private const val ASK_TICK_MS = 15_000L

/**
 * The agent conversation in [pane], or the pane focused when it opened, as a phone chat: your messages on the right,
 * each agent turn under a hairline and its label, each run of tool calls one line that opens on a tap. Reads
 * while it is on screen (quick while the agent works, slower while it idles); the reply
 * box types into that pane, wherever Herdr's focus has moved since. [onOpenReader] shows the pane's raw
 * terminal output instead.
 */
@Composable
fun ChatViewDialog(
    bridge: TerminalBridge,
    onDismiss: () -> Unit,
    onOpenReader: () -> Unit,
    /** The Herdr session whose focused pane the chat opens on. */
    session: String = HerdrCommands.DEFAULT_SESSION,
    /** The pane to open on instead of the focused one (an Agents board card). */
    pane: String? = null,
    /** Every active agent, in the Agents board's order, for the strip and the swipe between conversations. */
    agents: List<BoardCard> = emptyList(),
    /** Another agent chosen in the strip or by a swipe: the caller moves the chat to its session and pane. */
    onSwitch: ((BoardCard) -> Unit)? = null,
    viewModel: ChatViewModel = hiltViewModel(),
) {
    val host = remember(bridge, session) { BridgeChatHost(bridge, session) }
    val lifecycle = LocalLifecycleOwner.current
    // Reads only while the chat is on screen: leaving the app or closing the chat stops them.
    LaunchedEffect(host, pane) {
        viewModel.open(pane)
        lifecycle.repeatOnLifecycle(Lifecycle.State.STARTED) { viewModel.follow(host) }
    }
    val state by viewModel.uiState.collectAsState()
    Dialog(
        onDismissRequest = onDismiss,
        properties = CHAT_DIALOG_PROPERTIES,
    ) {
        ChatContent(
            state = state,
            fallbackTitle = bridge.host.nickname,
            onClose = onDismiss,
            onRefresh = viewModel::refresh,
            onSend = { viewModel.send(host, it) },
            onAnswer = { viewModel.answer(host, it) },
            onPick = { viewModel.answer(host, it) },
            onOpenReader = onOpenReader,
            agents = agents,
            currentSession = session,
            currentPane = state.target?.paneId ?: pane,
            onSwitch = onSwitch,
        )
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun ChatContent(
    state: ChatUiState,
    fallbackTitle: String,
    onClose: () -> Unit,
    onRefresh: () -> Unit,
    onSend: (String) -> Unit,
    onAnswer: (HerdAnswer) -> Unit,
    /** A tap on an option key of the ask: that option's keys. */
    onPick: (String) -> Unit,
    onOpenReader: () -> Unit,
    modifier: Modifier = Modifier,
    /** The bars and keyboard to keep clear of: the dialog draws edge to edge, under the status bar. */
    windowInsets: WindowInsets = WindowInsets.safeDrawing,
    /** Every active agent, for the strip under the header; the strip shows only when there are two or more. */
    agents: List<BoardCard> = emptyList(),
    currentSession: String = HerdrCommands.DEFAULT_SESSION,
    currentPane: String? = null,
    /** Another agent chosen: a tap on its chip, or a swipe across the transcript to the next or previous one. */
    onSwitch: ((BoardCard) -> Unit)? = null,
) {
    val usage = LocalUsageLog.current
    val density = LocalDensity.current
    val swipeThreshold = with(density) { SWIPE_PANE_THRESHOLD.toPx() }
    val listState = rememberLazyListState()
    val scope = rememberCoroutineScope()
    val ask = remember(state.target?.status, state.items, state.screen) { state.ask }
    // The reply box keeps its text when it moves under the ask card and back.
    var reply by rememberSaveable { mutableStateOf("") }
    LaunchedEffect(state.unsent) {
        state.unsent?.let { if (reply.isBlank()) reply = it.text }
    }
    // Each run of tool calls is one row; the rows around them: the "earlier not shown" note before, the empty note after.
    val chatRows = remember(state.items) { ChatRow.of(state.items) }
    val lead = if (state.truncated) 1 else 0
    val rows = lead + chatRows.size + 1
    val atBottom by remember {
        derivedStateOf {
            val last = listState.layoutInfo.visibleItemsInfo.lastOrNull()?.index ?: 0
            last >= listState.layoutInfo.totalItemsCount - 2
        }
    }
    // Follow the newest message while you are at the bottom; reading further up stays put.
    LaunchedEffect(state.items, state.target?.status) {
        if (state.items.isNotEmpty() && (atBottom || listState.firstVisibleItemIndex == 0)) {
            listState.scrollToItem(rows - 1)
        }
    }

    Surface(modifier = modifier.fillMaxSize(), color = MaterialTheme.colorScheme.background) {
        Column(
            modifier = Modifier
                .fillMaxSize()
                .windowInsetsPadding(windowInsets),
        ) {
            ChatHeader(
                state = state,
                fallbackTitle = fallbackTitle,
                onClose = {
                    usage.log(UsageActions.CHAT_CLOSE)
                    onClose()
                },
                onRefresh = {
                    usage.log(UsageActions.CHAT_REFRESH)
                    onRefresh()
                },
                onOpenReader = {
                    usage.log(UsageActions.CHAT_TERMINAL)
                    onOpenReader()
                },
            )
            val replyBar = @Composable {
                ReplyBar(
                    text = reply,
                    onText = { reply = it },
                    agent = state.target?.agent,
                    enabled = state.target != null,
                    primary = !state.blocked,
                    onSend = { text ->
                        usage.log(UsageActions.CHAT_SEND)
                        onSend(text)
                    },
                )
            }
            ask?.let {
                AskCard(
                    ask = it,
                    state = state,
                    onAnswer = onAnswer,
                    onPick = onPick,
                    onOpen = {
                        usage.log(UsageActions.CHAT_ASK)
                        it.item?.let { item -> scope.launch { listState.animateScrollToItem(lead + ChatRow.indexOf(chatRows, item)) } }
                    },
                )
            }
            // While the agent waits, the reply goes right under its question.
            if (state.blocked) replyBar()
            if (agents.size > 1 && onSwitch != null) {
                AgentStrip(
                    agents = agents,
                    currentSession = currentSession,
                    currentPane = currentPane,
                    onPick = { card ->
                        usage.log(UsageActions.CHAT_PANE)
                        onSwitch(card)
                    },
                )
            }
            state.problem?.let { problem -> ProblemLine(problem) }
            state.answer?.let { outcome -> AnswerLine(outcome) }
            state.unsent?.let { unsent -> UnsentLine(unsent) }
            PullToRefreshBox(
                isRefreshing = state.loading,
                onRefresh = {
                    usage.log(UsageActions.CHAT_REFRESH)
                    onRefresh()
                },
                modifier = Modifier
                    .weight(1f)
                    .fillMaxWidth(),
            ) {
                LazyColumn(
                    state = listState,
                    contentPadding = PaddingValues(horizontal = Ormus.spacing.md, vertical = Ormus.spacing.sm),
                    verticalArrangement = Arrangement.spacedBy(Ormus.spacing.sm),
                    modifier = Modifier
                        .fillMaxSize()
                        .testTag(CHAT_LIST_TAG)
                        // A swipe across the transcript moves to the next (left) or previous
                        // (right) agent; a vertical scroll is untouched.
                        .pointerInput(agents, currentSession, currentPane, onSwitch) {
                            if (onSwitch == null || agents.size < 2) return@pointerInput
                            var travelled = 0f
                            detectHorizontalDragGestures(
                                onDragStart = { travelled = 0f },
                                onHorizontalDrag = { _, dx -> travelled += dx },
                                onDragEnd = {
                                    if (abs(travelled) >= swipeThreshold) {
                                        val step = if (travelled < 0) 1 else -1
                                        AgentsBoard.neighbor(agents, currentSession, currentPane, step)?.let { card ->
                                            usage.log(UsageActions.CHAT_SWIPE_PANE)
                                            onSwitch(card)
                                        }
                                    }
                                },
                            )
                        },
                ) {
                    if (state.truncated) {
                        item { MicroLabel(stringResource(R.string.chat_earlier)) }
                    }
                    items(chatRows) { row ->
                        val item = state.items[row.first]
                        Column {
                            if (row.turn) TurnLabel(state.target?.agent)
                            when {
                                row.author(state.items) == BubbleAuthor.YOU -> UserBubble(item.text)

                                row.count > 1 -> ToolRun(
                                    calls = state.items.subList(row.first, row.first + row.count),
                                    onOpen = { usage.log(UsageActions.CHAT_TOOLS) },
                                    onOpenCall = { usage.log(UsageActions.CHAT_TOOL) },
                                )

                                item.isTool -> ToolRow(item, onOpen = { usage.log(UsageActions.CHAT_TOOL) })

                                else -> AgentText(item.text, onMore = { usage.log(UsageActions.CHAT_MORE) })
                            }
                        }
                    }
                    item { EmptyRow(state) }
                }
            }
            if (!state.blocked) replyBar()
        }
    }
}

/** How far a finger travels across the transcript before it counts as a move to the next agent. */
private val SWIPE_PANE_THRESHOLD = 72.dp

/**
 * One chip per active agent, in the board's order, the one on screen gold and the rest ghost;
 * the agent's kind and tab number, with the session when it is not the default. The chip's
 * description is the agent's title, what it is working on.
 */
@Composable
private fun AgentStrip(agents: List<BoardCard>, currentSession: String, currentPane: String?, onPick: (BoardCard) -> Unit) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .horizontalScroll(rememberScrollState())
            .padding(horizontal = Ormus.spacing.sm, vertical = Ormus.spacing.xs)
            .testTag(CHAT_SCAN_TAG),
        horizontalArrangement = Arrangement.spacedBy(Ormus.spacing.xs),
    ) {
        agents.forEach { card ->
            val current = card.session == currentSession && card.paneId == currentPane
            val kind = card.agent ?: stringResource(R.string.chat_scan_agent)
            OrmusKey(
                label = if (HerdrSessions.isDefault(card.session)) {
                    stringResource(R.string.chat_scan_chip, kind, card.tabNumber)
                } else {
                    stringResource(R.string.chat_scan_chip_session, kind, card.session, card.tabNumber)
                },
                onClick = { if (!current) onPick(card) },
                tone = if (current) KeyTone.ACCENT else KeyTone.PLAIN,
                description = card.title ?: card.tabLabel,
                contentPadding = WORD_KEY_PADDING,
            )
        }
    }
}

@Composable
private fun ChatHeader(
    state: ChatUiState,
    fallbackTitle: String,
    onClose: () -> Unit,
    onRefresh: () -> Unit,
    onOpenReader: () -> Unit,
) {
    val target = state.target
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = Ormus.spacing.xs, vertical = Ormus.spacing.xs),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        IconButton(onClick = onClose) {
            Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = stringResource(R.string.chat_close))
        }
        Column(modifier = Modifier.weight(1f)) {
            Text(
                listOfNotNull(target?.agent, target?.place).joinToString(" · ").ifEmpty { fallbackTitle },
                style = MaterialTheme.typography.titleMedium,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            target?.title?.let { title ->
                Text(
                    title,
                    style = MaterialTheme.typography.bodySmall.copy(fontFamily = OrmusMono),
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }
        IconButton(onClick = onOpenReader) {
            Icon(Icons.Default.Terminal, contentDescription = stringResource(R.string.chat_terminal))
        }
        IconButton(onClick = onRefresh, enabled = !state.loading) {
            Icon(Icons.Default.Refresh, contentDescription = stringResource(R.string.chat_refresh))
        }
    }
}

/** The brand's micro-label: JetBrains Mono, uppercase, tracked, prefixed with "/ ". */
@Composable
private fun MicroLabel(text: String, modifier: Modifier = Modifier, color: Color = MaterialTheme.colorScheme.onSurfaceVariant) {
    Text(
        "/ " + text.uppercase(),
        style = MaterialTheme.typography.labelSmall,
        fontFamily = OrmusMono,
        letterSpacing = 0.08.em,
        color = color,
        modifier = modifier,
    )
}

/** The start of an agent turn: a hairline across, then "/ CLAUDE". */
@Composable
private fun TurnLabel(agent: String?) {
    Column(
        modifier = Modifier
            .padding(top = Ormus.spacing.md, bottom = Ormus.spacing.sm)
            .testTag(CHAT_TURN_TAG),
        verticalArrangement = Arrangement.spacedBy(Ormus.spacing.sm),
    ) {
        HorizontalDivider(color = Ormus.extras.hairline)
        MicroLabel(agent ?: stringResource(R.string.chat_agent))
    }
}

/** Your message: a gold-tinted bubble on the right. */
@Composable
private fun UserBubble(text: String) {
    OrmusBubble(
        author = BubbleAuthor.YOU,
        bubbleModifier = Modifier
            .widthIn(max = BUBBLE_MAX_WIDTH)
            .testTag(CHAT_USER_TAG),
    ) {
        SelectionContainer {
            Text(text, style = MaterialTheme.typography.bodyLarge)
        }
    }
}

/** An agent reply in a bubble on the left: body text at 16sp, headings bold at that size; past [REPLY_LINES] lines, its start and Show more. */
@Composable
private fun AgentText(text: String, onMore: () -> Unit) {
    val blocks = remember(text) { ChatMarkdown.blocks(text) }
    val code = SpanStyle(fontFamily = OrmusMono, background = MaterialTheme.colorScheme.surfaceContainerHighest)
    val cap = with(LocalDensity.current) { (MaterialTheme.typography.bodyLarge.lineHeight * REPLY_LINES).toDp() }
    var more by rememberSaveable(text) { mutableStateOf(false) }
    // The cap counts the text, so the bubble's own padding comes on top of it.
    OrmusBubble(
        author = BubbleAuthor.AGENT,
        bubbleModifier = Modifier
            .widthIn(max = REPLY_MAX_WIDTH + Ormus.spacing.md * 2)
            .testTag(CHAT_AGENT_TAG),
    ) {
        CutToHeight(
            cap = cap,
            open = more,
            more = {
                OrmusKey(
                    label = stringResource(R.string.chat_more),
                    onClick = {
                        onMore()
                        more = true
                    },
                    contentPadding = WORD_KEY_PADDING,
                )
            },
        ) {
            SelectionContainer { AgentBlocks(blocks, code) }
        }
    }
}

/**
 * [content] cut to [cap] tall with [more] under it, when it is taller and not [open]; all of it
 * otherwise. Decided in one layout pass, so the list it sits in does not jump a frame later.
 */
@Composable
private fun CutToHeight(cap: Dp, open: Boolean, more: @Composable () -> Unit, modifier: Modifier = Modifier, content: @Composable () -> Unit) {
    SubcomposeLayout(modifier) { constraints ->
        val loose = constraints.copy(minWidth = 0, minHeight = 0, maxHeight = Constraints.Infinity)
        val body = subcompose(CutPart.BODY) {
            Box(Modifier.clipToBounds()) {
                Box(Modifier.wrapContentHeight(Alignment.Top, unbounded = true)) { content() }
            }
        }.single()
        val capPx = cap.roundToPx()
        val cut = !open && body.maxIntrinsicHeight(constraints.maxWidth) > capPx
        val shown = body.measure(if (cut) loose.copy(maxHeight = capPx) else loose)
        val key = if (cut) subcompose(CutPart.MORE, more).map { it.measure(loose) } else emptyList()
        val gap = if (cut) Ormus.spacing.xs.roundToPx() else 0
        val width = (key.map { it.width } + shown.width).max().coerceIn(constraints.minWidth, constraints.maxWidth)
        layout(width, shown.height + gap + key.sumOf { it.height }) {
            shown.place(0, 0)
            key.forEach { it.place(0, shown.height + gap) }
        }
    }
}

private enum class CutPart { BODY, MORE }

@Composable
private fun AgentBlocks(blocks: List<ChatBlock>, code: SpanStyle, modifier: Modifier = Modifier) {
    Column(modifier = modifier, verticalArrangement = Arrangement.spacedBy(Ormus.spacing.sm)) {
        blocks.forEach { block ->
            when (block) {
                is ChatBlock.Code -> Surface(
                    color = MaterialTheme.colorScheme.surfaceContainerLowest,
                    shape = OrmusCornerShape,
                    modifier = Modifier
                        .fillMaxWidth()
                        .border(1.dp, Ormus.extras.hairline, OrmusCornerShape),
                ) {
                    Text(
                        block.text,
                        fontFamily = OrmusMono,
                        style = MaterialTheme.typography.bodySmall,
                        softWrap = false,
                        modifier = Modifier
                            .horizontalScroll(rememberScrollState())
                            .padding(Ormus.spacing.sm),
                    )
                }

                // Bold at body size: a heading never reads larger than the reply around it.
                is ChatBlock.Heading -> Text(
                    ChatMarkdown.inline(block.text, code),
                    style = MaterialTheme.typography.bodyLarge,
                    fontWeight = FontWeight.SemiBold,
                )

                is ChatBlock.Item -> Row(modifier = Modifier.padding(start = Ormus.spacing.md * block.depth)) {
                    Text(
                        block.marker,
                        style = MaterialTheme.typography.bodyLarge,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.widthIn(min = 20.dp),
                    )
                    Text(ChatMarkdown.inline(block.text, code), style = MaterialTheme.typography.bodyLarge)
                }

                is ChatBlock.Paragraph -> Text(ChatMarkdown.inline(block.text, code), style = MaterialTheme.typography.bodyLarge)
            }
        }
    }
}

/** A tool call on one mono line, no bubble; a tap opens its full target. */
@Composable
private fun ToolRow(item: ChatItem, onOpen: () -> Unit) {
    var open by rememberSaveable(item.line, item.detail) { mutableStateOf(false) }
    val state = when (item.state) {
        "error" -> stringResource(R.string.chat_tool_failed)
        "run" -> stringResource(R.string.chat_tool_running)
        else -> null
    }
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .clickable(enabled = item.detail.isNotEmpty()) {
                if (!open) onOpen()
                open = !open
            }
            .padding(horizontal = Ormus.spacing.sm, vertical = Ormus.spacing.xs)
            .testTag(CHAT_TOOL_TAG),
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(
                (if (open) "▾ " else "▸ ") + item.line,
                fontFamily = OrmusMono,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f),
            )
            state?.let {
                Text(
                    it,
                    fontFamily = OrmusMono,
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurface,
                    modifier = Modifier.padding(start = Ormus.spacing.sm),
                )
            }
        }
        if (open) {
            SelectionContainer {
                Text(
                    item.detail,
                    fontFamily = OrmusMono,
                    style = MaterialTheme.typography.bodySmall,
                    modifier = Modifier.padding(top = Ormus.spacing.xs),
                )
            }
        }
    }
}

/** A run of tool calls on one mono row, "5 tool calls"; a tap lists them, each opening on its own tap. */
@Composable
private fun ToolRun(calls: List<ChatItem>, onOpen: () -> Unit, onOpenCall: () -> Unit) {
    var open by rememberSaveable(calls.first().line, calls.first().detail) { mutableStateOf(false) }
    val state = when {
        calls.last().state == "run" -> stringResource(R.string.chat_tool_running)
        calls.any { it.state == "error" } -> stringResource(R.string.chat_tool_failed)
        else -> null
    }
    Column(verticalArrangement = Arrangement.spacedBy(Ormus.spacing.xs)) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .clickable {
                    if (!open) onOpen()
                    open = !open
                }
                .padding(horizontal = Ormus.spacing.sm, vertical = Ormus.spacing.xs)
                .testTag(CHAT_TOOLS_TAG),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(
                (if (open) "▾ " else "▸ ") + pluralStringResource(R.plurals.chat_tool_calls, calls.size, calls.size),
                fontFamily = OrmusMono,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.weight(1f),
            )
            state?.let {
                Text(
                    it,
                    fontFamily = OrmusMono,
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurface,
                    modifier = Modifier.padding(start = Ormus.spacing.sm),
                )
            }
        }
        if (open) {
            calls.forEach { call ->
                Box(modifier = Modifier.padding(start = Ormus.spacing.md)) { ToolRow(call, onOpen = onOpenCall) }
            }
        }
    }
}

/**
 * The ask pinned under the header: a blocked agent's prompt with a key per option where
 * a tap picks it, else Approve and Deny; what a working agent is doing and for how long; the start of a quiet agent's last
 * reply. A tap scrolls the conversation to the turn it came from.
 */
@Composable
private fun AskCard(ask: ChatAsk, state: ChatUiState, onAnswer: (HerdAnswer) -> Unit, onPick: (String) -> Unit, onOpen: () -> Unit) {
    val usage = LocalUsageLog.current
    val target = state.target ?: return
    val blocked = ask is ChatAsk.Blocked
    OrmusBubble(
        author = if (blocked) BubbleAuthor.ASK else BubbleAuthor.AGENT,
        modifier = Modifier.padding(horizontal = Ormus.spacing.md, vertical = Ormus.spacing.xs),
        bubbleModifier = Modifier
            .clip(OrmusContainerShape)
            .clickable(enabled = ask.item != null, onClick = onOpen)
            .testTag(if (blocked) CHAT_WAITING_TAG else CHAT_ASK_TAG),
    ) {
        Column(verticalArrangement = Arrangement.spacedBy(Ormus.spacing.sm)) {
            when (ask) {
                is ChatAsk.Blocked -> {
                    MicroLabel(stringResource(R.string.chat_waiting), color = MaterialTheme.colorScheme.onPrimaryContainer)
                    val call = ask.item?.let { state.items.getOrNull(it) }?.takeIf { it.isTool }
                    call?.let { Text(it.line, fontFamily = OrmusMono, style = MaterialTheme.typography.bodySmall) }
                    if (ask.question.isNotEmpty() && ask.question != call?.line) AskQuestion(ask.question)
                    // An option key answers the prompt itself; Approve and Deny stay only without them.
                    val keys = HerdApproval.optionKeys(target.agent, ask.options)
                    AskOptions(ask.options, keys) { picked ->
                        usage.log(UsageActions.CHAT_OPTION)
                        onPick(picked)
                    }
                    if (keys == null && target.agent in HerdApproval.PROVEN_KINDS) {
                        Row(horizontalArrangement = Arrangement.spacedBy(Ormus.spacing.sm)) {
                            OrmusKey(
                                label = stringResource(R.string.chat_approve),
                                onClick = {
                                    usage.log(UsageActions.CHAT_APPROVE)
                                    onAnswer(HerdAnswer.APPROVE)
                                },
                                tone = KeyTone.ON,
                                contentPadding = WORD_KEY_PADDING,
                            )
                            OrmusKey(
                                label = stringResource(R.string.chat_deny),
                                onClick = {
                                    usage.log(UsageActions.CHAT_DENY)
                                    onAnswer(HerdAnswer.DENY)
                                },
                                contentPadding = WORD_KEY_PADDING,
                            )
                        }
                    }
                }

                is ChatAsk.Working -> {
                    // Ticks the elapsed time while the card is on screen.
                    var now by remember { mutableLongStateOf(System.currentTimeMillis()) }
                    LaunchedEffect(state.since) {
                        while (true) {
                            now = System.currentTimeMillis()
                            delay(ASK_TICK_MS)
                        }
                    }
                    MicroLabel(stringResource(R.string.chat_working))
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Text(
                            stringResource(R.string.chat_working_line, ask.line),
                            fontFamily = OrmusMono,
                            style = MaterialTheme.typography.bodySmall,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                            modifier = Modifier.weight(1f),
                        )
                        Text(
                            AgentsBoard.age(now - state.since),
                            fontFamily = OrmusMono,
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.padding(start = Ormus.spacing.sm),
                        )
                    }
                }

                is ChatAsk.Quiet -> {
                    MicroLabel(stringResource(if (target.status == HerdrAgentStatus.DONE) R.string.chat_done else R.string.chat_idle))
                    Text(
                        ask.text,
                        style = MaterialTheme.typography.bodyMedium,
                        maxLines = ChatAsk.QUIET_LINES,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }
        }
    }
}

/** The conversation's end: says so when there are no messages yet. */
@Composable
private fun EmptyRow(state: ChatUiState) {
    if (state.target != null && state.items.isEmpty() && state.problem == null && !state.loading) {
        Text(stringResource(R.string.chat_empty), color = MaterialTheme.colorScheme.onSurfaceVariant)
    }
}

@Composable
private fun ProblemLine(problem: ChatProblem) {
    val text = when (problem) {
        ChatProblem.NotAgent -> stringResource(R.string.chat_not_agent)
        ChatProblem.NoTranscript -> stringResource(R.string.chat_no_transcript)
        ChatProblem.PaneGone -> stringResource(R.string.chat_pane_gone)
        is ChatProblem.ReadFailed -> stringResource(R.string.chat_read_failed, problem.reason)
    }
    Text(
        text,
        style = MaterialTheme.typography.bodySmall,
        color = MaterialTheme.colorScheme.primary,
        modifier = Modifier.padding(horizontal = Ormus.spacing.lg, vertical = Ormus.spacing.xs),
    )
}

@Composable
private fun AnswerLine(outcome: HerdAnswerOutcome) {
    val text = when (outcome) {
        HerdAnswerOutcome.NotBlocked -> stringResource(R.string.chat_not_blocked)
        HerdAnswerOutcome.PromptChanged -> stringResource(R.string.board_answer_prompt_changed)
        HerdAnswerOutcome.Unproven -> stringResource(R.string.notification_herd_open_app)
        HerdAnswerOutcome.AlreadyAnswered -> stringResource(R.string.notification_herd_nothing_more_sent)
        is HerdAnswerOutcome.Failed -> stringResource(R.string.chat_answer_failed, outcome.reason)
        HerdAnswerOutcome.Sent -> return
    }
    Text(
        text,
        style = MaterialTheme.typography.bodySmall,
        color = MaterialTheme.colorScheme.primary,
        modifier = Modifier.padding(horizontal = Ormus.spacing.lg, vertical = Ormus.spacing.xs),
    )
}

@Composable
private fun UnsentLine(unsent: ChatUnsent) {
    Text(
        when (val reason = unsent.reason) {
            is ChatProblem.ReadFailed -> stringResource(R.string.chat_not_sent_failed, reason.reason)
            else -> stringResource(R.string.chat_not_sent_gone)
        },
        style = MaterialTheme.typography.bodySmall,
        color = MaterialTheme.colorScheme.primary,
        modifier = Modifier.padding(horizontal = Ormus.spacing.lg, vertical = Ormus.spacing.xs),
    )
}

/** The reply box: what you type goes into the agent's pane, then Enter. A reply that was not sent comes back. */
@Composable
private fun ReplyBar(text: String, onText: (String) -> Unit, agent: String?, enabled: Boolean, primary: Boolean, onSend: (String) -> Unit) {
    fun send() {
        if (text.isBlank()) return
        onSend(text)
        onText("")
    }
    Surface(color = MaterialTheme.colorScheme.surfaceContainer, modifier = Modifier.fillMaxWidth()) {
        Row(
            modifier = Modifier.padding(horizontal = Ormus.spacing.sm, vertical = 6.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(Ormus.spacing.sm),
        ) {
            TextField(
                value = text,
                onValueChange = onText,
                enabled = enabled,
                placeholder = { Text(stringResource(R.string.chat_reply_hint, agent ?: ""), maxLines = 1) },
                maxLines = 5,
                keyboardOptions = KeyboardOptions(imeAction = ImeAction.Send),
                keyboardActions = KeyboardActions(onSend = { send() }),
                colors = TextFieldDefaults.colors(
                    focusedContainerColor = MaterialTheme.colorScheme.surfaceContainerHighest,
                    unfocusedContainerColor = MaterialTheme.colorScheme.surfaceContainerHighest,
                    disabledContainerColor = MaterialTheme.colorScheme.surfaceContainerHighest,
                    focusedIndicatorColor = Color.Transparent,
                    unfocusedIndicatorColor = Color.Transparent,
                    disabledIndicatorColor = Color.Transparent,
                    cursorColor = MaterialTheme.colorScheme.primary,
                ),
                shape = OrmusCornerShape,
                modifier = Modifier
                    .weight(1f)
                    .testTag(CHAT_REPLY_TAG),
            )
            OrmusKey(
                label = stringResource(R.string.chat_send),
                onClick = { send() },
                enabled = enabled && text.isNotBlank(),
                tone = if (primary) KeyTone.ON else KeyTone.PLAIN,
                contentPadding = WORD_KEY_PADDING,
            )
        }
    }
}
