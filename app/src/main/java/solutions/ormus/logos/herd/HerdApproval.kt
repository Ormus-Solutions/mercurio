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

/** An answer to a blocked agent from its notification; [key] is the Herdr key name sent to the pane. */
enum class HerdAnswer(val key: String) {
    /** Enter: takes the highlighted option, which is "Yes" on a fresh approval prompt. */
    APPROVE("enter"),

    /** Esc: declines and interrupts the agent's turn. */
    DENY("esc"),
}

/** What came of an answer. */
sealed interface HerdAnswerOutcome {
    /** The key went to the pane. */
    data object Sent : HerdAnswerOutcome

    /** The pane was no longer blocked (or no longer an answerable agent), so nothing was sent. */
    data object NotBlocked : HerdAnswerOutcome

    /** The agent is still blocked, but Herdr's state changed since the prompt was shown, so nothing was sent. */
    data object PromptChanged : HerdAnswerOutcome

    /**
     * The notice carried no mark of the prompt it showed (a notice from an earlier build), so nothing proves
     * which prompt a tap would answer; nothing was sent. The agent may well still be waiting.
     */
    data object Unproven : HerdAnswerOutcome

    /**
     * This block of the core terminal was already answered by an earlier press (a double tap): nothing was sent, and
     * the agent is on its way to the next step.
     */
    data object AlreadyAnswered : HerdAnswerOutcome

    /** Nothing or something unknown reached the pane; [reason] is one line for the notification. */
    data class Failed(val reason: String) : HerdAnswerOutcome
}

/**
 * A permission prompt Approve and Deny answer: Enter takes [approve], the highlighted
 * first option, and Esc takes [deny]. Both are the options as numbered on screen.
 */
data class ApprovalPrompt(val approve: String, val deny: String)

/**
 * The numbered prompt at the end of a screen, as a "Needs you" shows it: [question], the line that asks it (null
 * when nothing sits above its options), [options] as numbered on screen ("1. Yes"), and [shown], the screen's own
 * lines from a few above the question through the last option, less the footer under it and any running timer.
 * [cut]: [shown] leaves out part of what the dialog says (the start of a long command above its question, the
 * middle of a long question): every cut carries a mark in [shown], and an option button must not answer it, since
 * it could approve what the notice did not show.
 */
data class ScreenAsk(val question: String?, val options: List<String>, val shown: String, val cut: Boolean = false)

/**
 * Which "Needs you" notices get Approve and Deny, and the commands behind them.
 *
 * Measured on Sun (herdr 0.9.0, own throwaway session): at a blocked permission
 * prompt, `herdr pane send-keys <pane> enter` ran the command and `esc`
 * declined it, for claude 2.1.289 and codex 0.159.3. Other agent kinds are not
 * proven, so they get no actions.
 */
object HerdApproval {
    /** Agent kinds where Enter and Esc were proven to mean yes and no. */
    val PROVEN_KINDS = setOf("claude", "codex")

    /**
     * Agent kinds where a numbered option's own number picks it. Measured in the lab (issue
     * #145): at a claude prompt, `herdr pane send-keys <pane> N` selects option N and submits
     * it, no Enter. codex is not measured, so its options stay text.
     */
    val OPTION_KINDS = setOf("claude")

    /** Lines of recent output to read; the prompt is near the bottom. */
    const val READ_LINES = 40

    /** Lines of the prompt the notification shows. */
    const val TAIL_LINES = 12

    // Herdr pane ids; anything else is refused before it reaches a shell.
    private val PANE_ID = Regex("[A-Za-z0-9_.:-]+")

    // Herdr key names and option numbers; the same.
    private val KEYS = Regex("[a-z0-9]+")

    /** Whether [agent] is blocked and of a kind whose prompt Enter and Esc answer. */
    fun offersAnswers(agent: HerdrAgentInfo): Boolean = if (agent.core != null) {
        CoreNotices.offersAnswers(agent)
    } else {
        agent.agentStatus == HerdrAgentStatus.BLOCKED && agent.agent in PROVEN_KINDS
    }

    /** Whether [paneId] is still an answerable blocked agent in [snapshot]. */
    fun stillBlocked(snapshot: HerdrSessionSnapshot, paneId: String): Boolean = snapshot.agents.any { it.paneId == paneId && offersAnswers(it) }

    /**
     * Whether an answer to [paneId] may go out, judged on a fresh [snapshot]: null when it
     * may, else why not. [seq] is the `state_change_seq` the user saw the prompt at; a
     * different one means the agent moved on and blocked again, on a prompt not yet shown.
     */
    fun guard(snapshot: HerdrSessionSnapshot, paneId: String, seq: Long?): HerdAnswerOutcome? {
        val agent = snapshot.agents.firstOrNull { it.paneId == paneId }
        return when {
            agent == null || !offersAnswers(agent) -> HerdAnswerOutcome.NotBlocked
            seq != null && agent.seqMark != seq -> HerdAnswerOutcome.PromptChanged
            else -> null
        }
    }

    /**
     * The yes-or-no permission prompt at the bottom of a pane's [screen], or null when the
     * screen ends on anything else (a question with picks, a plan, a trust check, no prompt).
     * It is one only when its numbered options start at a highlighted "Yes" (what Enter
     * takes), end at a plain "No" (what Esc takes), and nothing but a footer sits below.
     */
    fun classify(screen: String): ApprovalPrompt? = parse(screen)?.prompt

    /**
     * The prompt itself in [screen]: the lines just above its first option (the question and the command, less any
     * running timer line),
     * then its options through the last one; not the footer or any status line under it, which change while the
     * prompt stays. Null when [classify] finds no prompt. What a hash of "the prompt the notice showed" covers.
     */
    fun promptRegion(screen: String): String? = parse(screen)?.region

    /**
     * The menu at the end of [screen], any kind of it (a permission, a question with picks, a plan): its question
     * and every option, so a notice says what is needed. Read from the whole screen: blank lines end a paragraph, so
     * a question that wraps is one question. Null when the screen does not end on a menu: options numbered from 1 in
     * a row, the cursor on exactly one of them (a list in the agent's own text has none), at most a footer below.
     * Only text: whether a key may answer it is [classify]'s and [CoreNotices.guard]'s to say.
     */
    fun ask(screen: String): ScreenAsk? {
        // Each line without its frame, for showing; [text] the same trimmed, for matching. Blank lines and rules stay:
        // they end a paragraph.
        val all = screen.lineSequence()
            .map { line -> line.trimEnd().trimEnd { it in BOX_DRAWING || it.isWhitespace() }.trimStart { it in BOX_DRAWING } }
            .toList()
        val text = all.map { line -> line.trim().trim { it in BOX_DRAWING || it.isWhitespace() } }
        val screenLines = screen.lines()
        val lines = all.indices.filter { text[it].isNotEmpty() }
        val last = lines.indexOfLast { OPTION.matches(text[it]) }
        if (last < 0) return null
        // The last option's own lines (a description, wrapped text) run to the first blank line, a few at most; the
        // footer is below. More lines than that close against it are the agent's text after a menu, not a menu.
        var end = last
        while (end + 1 < lines.size && lines[end + 1] == lines[end] + 1) {
            if (end - last == FOOTER_LINES) return null
            end++
        }
        if (lines.size - 1 - end > FOOTER_LINES) return null
        // Up from the last option to the one numbered 1; a description or wrapped text may sit between.
        val options = ArrayList<Pair<Int, MatchResult>>()
        var gap = 0
        for (p in last downTo 0) {
            val match = OPTION.matchEntire(text[lines[p]])
            if (match == null) {
                if (++gap > FOOTER_LINES) return null
                continue
            }
            val number = match.groupValues[2].toInt()
            if (options.isNotEmpty() && number != options.last().second.groupValues[2].toInt() - 1) return null
            options += p to match
            gap = 0
            if (number == 1) break
        }
        val first = options.last().first
        if (options.last().second.groupValues[2] != "1" || options.count { it.second.groupValues[1].isNotEmpty() } != 1) return null
        // Above the options, paragraph by paragraph (a blank line or a rule ends one), the agent's status line left out.
        val paragraphs = ArrayList<MutableList<Int>>()
        for (i in lines.subList(0, first).filterNot { STATUS.containsMatchIn(text[it]) }) {
            val prev = paragraphs.lastOrNull()?.last()
            if (prev != null && (prev + 1 until i).none { text[it].isEmpty() }) paragraphs.last() += i else paragraphs += mutableListOf(i)
        }
        // The question: the nearest of the last few paragraphs that asks one (judged on its end), else the one just above.
        val near = paragraphs.takeLast(QUESTION_PARAGRAPHS)
        val asked = near.lastOrNull { p -> p.takeLast(QUESTION_LINES).joinToString(" ") { text[it] }.endsWith("?") } ?: near.lastOrNull()
        val at = asked?.let { paragraphs.indexOf(it) } ?: paragraphs.size
        // A question longer than a tail keeps its start and its end, where it asks.
        val questionCut = asked != null && asked.size > TAIL_LINES
        val question = asked?.let { p -> (if (p.size <= TAIL_LINES) p.map { text[it] } else listOf(text[p.first()], "…") + p.takeLast(TAIL_LINES - 2).map { text[it] }).joinToString(" ") }
        // Room, in lines: the menu whole, the question whole, then what it asks about (a command), then what is above.
        val menu = (first..end).map { lines[it] }
        var room = TAIL_LINES - menu.size - (if (question != null) 1 else 0)
        // What the dialog says starts at the topmost solid rule above its options that has a dialog header right under
        // it ("Bash command", "Create file", a question's tab bar). The topmost, not the nearest: a rule drawn inside a
        // command must not end the dialog, and anything above a real top that this misses counts as dialog (more
        // notices cut, never fewer). What the notice leaves out of the dialog is a cut; what it leaves out above the
        // top (the agent's own output) is not.
        // Structural, measured on the collie fixtures: Claude's dialog top is a rule that starts at column 0, and the line right
        // under it is one space and a header name. A command's lines are shown with three leading spaces (an edit's with a line
        // number), so a rule or a "Bash command" that a command prints is indented and cannot be taken for the top. PREMISE
        // (inferred, not measured on a real long command): wrapped continuation lines of a long command keep that indent.
        val top = (0 until lines[first]).firstOrNull { i ->
            val raw = screenLines[i].trimEnd()
            raw.length >= RULE_MIN && raw.all { c -> c in RULE_CHARS } && screenLines.getOrNull(i + 1)?.let { isHeader(it) } == true
        }
        val rule = top ?: -1
        // The header line: the first line under the top rule. Only it may be left out without a cut.
        val headerAt = top?.let { t -> lines.first { it > t } }
        var cut = questionCut
        // The paragraph next to the menu gets its room first (a command), then the ones above it. One longer than the room
        // keeps its first line and its end, with a mark where lines were left out.
        val between = paragraphs.drop(at + 1).asReversed().map { p ->
            val fit = maxOf(room, 2)
            room -= minOf(p.size, fit)
            if (p.size <= fit) {
                p.joinToString("\n") { all[it] }
            } else {
                cut = true
                (listOf(all[p.first()], CUT) + p.takeLast(fit - 1).map { all[it] }).joinToString("\n")
            }
        }.asReversed()
        val context = ArrayList<String>()
        for (p in paragraphs.take(at).asReversed()) {
            val inDialog = p.first() > rule

            // A header on its own line that is left out says nothing the notice needs: the command under it is whole.
            val headerOnly = p.size == 1 && p.first() == headerAt
            if (room <= 0) {
                // Out of room: the paragraph is left out whole. A dialog's own paragraph is a cut; older output is not.
                // And it leaves its mark, so the notice's text says it too (the phone reads the cut from the mark).
                if (inDialog && !headerOnly) {
                    cut = true
                    context.add(0, CUT)
                }
                break
            }
            if (p.size <= room) {
                context.add(0, p.joinToString("\n") { all[it] })
            } else {
                // The first line, a mark, then the end (as much as the room holds): the start of a long command is
                // never dropped without a trace.
                if (inDialog) cut = true
                // With room for one line, the mark alone says it: the notice stays within its lines.
                context.add(0, (if (room < 2) listOf(CUT) else listOf(all[p.first()], CUT) + p.takeLast(room - 2).map { all[it] }).joinToString("\n"))
            }
            room -= p.size
        }
        // What a notice carries is this text, read again on the phone: the cut it made is then only its mark, so a mark
        // in the text is a cut too (a lone "…" line, or one inside the question).
        if (paragraphs.any { p -> p.first() > rule && p.any { text[it] == "…" } } || question?.contains(" … ") == true) cut = true
        val blocks = context + listOfNotNull(question) + between
        return ScreenAsk(
            question = question,
            options = options.asReversed().map { (_, m) -> "${m.groupValues[2]}. ${m.groupValues[3]}" },
            shown = (blocks.joinToString("\n\n").ifEmpty { null }?.let { it + "\n" } ?: "") + menu.joinToString("\n") { all[it] },
            cut = cut,
        )
    }

    /**
     * What a "Needs you" shows of [screen]: its menu ([ask]) when it ends on one, else its last lines ([tail]).
     * The phone reads the menu again from this text, so it holds what [ask] needs: every option, the question, and
     * above them only what is left of the tail's room.
     */
    fun noticeTail(screen: String): String? = ask(screen)?.shown ?: tail(screen)

    private class Parsed(val prompt: ApprovalPrompt, val region: String)

    private fun parse(screen: String): Parsed? {
        val lines = screen.lineSequence()
            .map { line -> line.trim().trim { it in BOX_DRAWING || it.isWhitespace() } }
            .filter { it.isNotEmpty() }
            .toList()
        val end = lines.indexOfLast { OPTION.matches(it) }
        if (end < 0 || lines.size - 1 - end > FOOTER_LINES) return null
        // Up from the last option to the one numbered 1; wrapped option text may sit between.
        val options = ArrayList<MatchResult>()
        var gap = 0
        var firstAt = end
        for (i in end downTo 0) {
            val match = OPTION.matchEntire(lines[i])
            if (match == null) {
                if (++gap > FOOTER_LINES) return null
                continue
            }
            val number = match.groupValues[2].toInt()
            if (options.isNotEmpty() && number != options.last().groupValues[2].toInt() - 1) return null
            options += match
            firstAt = i
            gap = 0
            if (match.groupValues[2] == "1") break
        }
        val first = options.last()
        val last = options.first()
        val ok = first.groupValues[2] == "1" &&
            first.groupValues[1].isNotEmpty() &&
            APPROVE.matches(first.groupValues[3]) &&
            DENY.matches(last.groupValues[3]) &&
            options.count { NO.containsMatchIn(it.groupValues[3]) } == 1
        if (!ok) return null
        return Parsed(
            ApprovalPrompt("1. ${first.groupValues[3]}", "${last.groupValues[2]}. ${last.groupValues[3]}"),
            (lines.subList(0, firstAt).filterNot { VOLATILE.containsMatchIn(it) }.takeLast(QUESTION_LINES) + lines.subList(firstAt, end + 1)).joinToString("\n"),
        )
    }

    /**
     * The keys that pick each of [options] ("1. Yes", "2. No") on [agent]'s prompt, in order:
     * the option's number, one digit. Null when [agent] is not of a kind where that was
     * measured, or an option is not numbered 1 to 9 in a row from 1.
     */
    fun optionKeys(agent: String?, options: List<String>): List<String>? {
        if (agent !in OPTION_KINDS || options.isEmpty()) return null
        val keys = options.map { it.substringBefore('.') }
        return keys.takeIf { it == (1..keys.size).map(Int::toString) && keys.size <= 9 }
    }

    /** `herdr pane send-keys <pane> <key>` through a login shell, in [session]. */
    fun sendKeysCommand(paneId: String, answer: HerdAnswer, session: String = HerdrCommands.DEFAULT_SESSION): String = sendKeysCommand(paneId, answer.key, session)

    /** `herdr pane send-keys <pane> <keys>` through a login shell, in [session]; [keys] a key name or an option number. */
    fun sendKeysCommand(paneId: String, keys: String, session: String = HerdrCommands.DEFAULT_SESSION): String {
        require(PANE_ID.matches(paneId)) { "Unexpected Herdr pane id: $paneId" }
        require(KEYS.matches(keys)) { "Unexpected Herdr keys: $keys" }
        val herdr = if (HerdrSessions.isDefault(session)) "herdr" else "herdr --session ${HerdrSessions.quoted(session)}"
        return HerdrApi.loginShell("$herdr pane send-keys ${HerdrApi.shQuote(paneId)} $keys")
    }

    /**
     * The last [lines] lines of a pane read worth reading: blank lines and rules made
     * only of box-drawing characters are dropped. Null when nothing is left.
     */
    fun tail(text: String, lines: Int = TAIL_LINES): String? = text.lineSequence()
        .map { it.trimEnd() }
        .filter { line -> line.any { !it.isWhitespace() && it !in BOX_DRAWING } }
        .toList()
        .takeLast(lines)
        .joinToString("\n")
        .ifEmpty { null }

    private val BOX_DRAWING = '─'..'╿'

    // Lines above a prompt's first option that belong to it: the question and the command.
    private const val QUESTION_LINES = 4

    // The agent's own status line above a prompt (a spinner, "esc to interrupt"): no part of what it asks.
    private val STATUS = Regex("""^[✢✳✶✻✽]\s|\(\s*\d+\s*[smh]\b[^)]*esc to interrupt[^)]*\)\s*$""", RegexOption.IGNORE_CASE)

    // Where a notice leaves out the middle of a long command.
    private const val CUT = "  …"

    // The rule on top of a dialog: a solid line, at least RULE_MIN long. The dashed lines inside an edit's dialog
    // (around its diff) are no top: what they close off is part of what the dialog asks.
    private const val RULE_MIN = 3
    private const val RULE_CHARS = "─━═"

    // The first line of a dialog under its top rule: a tool's header, exactly, or the tab bar of a question.
    private val HEADER_NAME = Regex("""Bash command|Create file|Edit file|Read file|Write file|Update file|Delete file|Fetch|Web search|Tool use|Ready to code""", RegexOption.IGNORE_CASE)
    private val HEADER_TABS = Regex("""^[☐☒✔←].*""")

    // Exactly one leading space, then a header name or the tab bar of a question.
    private fun isHeader(line: String) = line.startsWith(" ") && !line.startsWith("  ") && line.substring(1).trimEnd().let { HEADER_NAME.matches(it) || HEADER_TABS.matches(it) }

    // How many paragraphs above a menu may hold its question (Codex puts its question four up, over the command).
    private const val QUESTION_PARAGRAPHS = 4

    // A running timer or token count: it ticks while the prompt stays, so it is not part of what the prompt says.
    private val VOLATILE = Regex("""\(\d+\s*[smh]\b|esc to interrupt|\d[\d.,]*k?\s+tokens""", RegexOption.IGNORE_CASE)

    // Lines a prompt's footer (and wrapped option text) may take below or between its options.
    private const val FOOTER_LINES = 3

    // "❯ 1. Yes", "› 1. Yes, proceed (y)", "  3. No": a numbered option and its highlight.
    private val OPTION = Regex("""^([❯›>]\s*)?(\d{1,2})[.)]\s+(.+)$""")

    // The first option Enter takes: a plain yes, never "Yes, and ..." with more attached.
    private val APPROVE = Regex("""Yes(?:, proceed)?(?: \(y\))?""")

    // The last option Esc takes: a plain no, or no and tell the agent what to do instead.
    private val DENY = Regex("""No(?:, and tell \S+ what to do differently)?(?: \(esc\))?""")
    private val NO = Regex("""^No\b""")
}
