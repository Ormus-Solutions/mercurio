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

import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

/**
 * Notices and Approve or Deny for herdr-core agents, on the machinery the TUI's agents use.
 *
 * A core [Agent] is shown to [HerdAttention] as a [HerdrAgentInfo] in a one-workspace-per-space
 * snapshot, so the hold, the repeat window and the Finished rule are the same code. The notice
 * carries [SESSION] where a TUI notice carries a Herdr session name, and that is how the answer
 * is routed to `hc` instead of `herdr`.
 */
object CoreNotices {
    /**
     * The session a core notice is in. Not a name Herdr could give a session ([HerdrSessions.isName]),
     * so it never meets a real one.
     */
    const val SESSION = "@core"

    /** Agent kinds whose permission prompt Enter and Esc answer. INFERRED from the TUI path ([HerdApproval.PROVEN_KINDS]): same agent, same prompt; not measured on herdr-core. */
    val PROVEN_KINDS = setOf("claude", "claude-code")

    /**
     * Agent kinds whose menu option's own number picks it and answers. INFERRED from the TUI path
     * ([HerdApproval.OPTION_KINDS], measured for claude): same agent, same menu; not measured on herdr-core.
     */
    val OPTION_KINDS = setOf("claude", "claude-code")

    /** At most this many option buttons: what a notification shows. */
    const val MAX_PICKS = 3

    // An option that opens a text box instead of answering ("Type something.", "Chat about this", a plan's "Tell Claude
    // what to change"); and the cursor on one, where a digit may type into that box instead of picking.
    private const val FREE = """(Type something|Chat about this|Tell (Claude|Codex) what to change)"""
    private val FREE_TEXT = Regex("""^\d+\.\s+$FREE\b""", RegexOption.IGNORE_CASE)
    private val CURSOR_ON_FREE_TEXT = Regex("""^\s*[❯›>]\s*\d+[.)]\s+$FREE""", setOf(RegexOption.IGNORE_CASE, RegexOption.MULTILINE))

    // An option that grants more than this one action: a standing permission ("Yes, and don't ask again for ...", "Yes,
    // allow all edits during this session", "Yes, and always allow access to ...", "Yes, and use auto mode"). It gets
    // no button (Ormus, 2026-11-26, asked whether to keep them: "Remove them"); its text stays in the notice and he
    // picks it in the terminal.
    private val GRANT = Regex(
        """don['’‘]?t ask (me )?again|do not ask again|never ask|always allow|\balways\b|allow all\b|this session\b|rest of the session|auto mode|auto-accept|bypass|from now on|all future|trust (this|the) folder""",
        RegexOption.IGNORE_CASE,
    )

    // An option that says yes: what a plan menu's grant starts with, whatever kind herdr-core calls that menu.
    private val YES = Regex("""^\d+\.\s+Yes\b""", RegexOption.IGNORE_CASE)

    /**
     * Whether [option] ("2. Yes, and ...") grants a standing permission, on a menu of [kind]. A permission menu is judged on
     * every option. A question's answers are its own words ("Continue in this session", "Use tabs from now on"): only an
     * option that says yes counts there, so a plan menu that arrives as a question still loses its "Yes, and use auto mode".
     */
    private fun grants(option: String, kind: NeedsYouKind?): Boolean = GRANT.containsMatchIn(option) && (kind == NeedsYouKind.PERMISSION || YES.containsMatchIn(option))

    /** Whether a button may stand for [option]: not free text, not a standing grant. */
    private fun pickable(option: String, kind: NeedsYouKind?): Boolean = !FREE_TEXT.containsMatchIn(option) && !grants(option, kind)

    // A multi-select box: a number there toggles it and answers nothing.
    private val CHECKBOX = Regex("""^\d+\.\s+(\[[ xX✓✔]?]|[☐☑☒◯◉○●])""")

    // The tab bar of a set of questions: a number there moves on to the next question.
    private val QUESTION_SET = Regex("""✔\s*Submit""")

    // An option's number as a key: one digit, 1 to 9.
    private val OPTION_KEY = Regex("[1-9]")

    // herdr-core terminal addresses ("t15", "box/t7"); anything else is refused before it reaches a shell.
    // The first character is a letter or digit, so an address is never read as an option of `hc`.
    private val ADDRESS = Regex("[A-Za-z0-9][A-Za-z0-9_.:/-]*")

    /** Whether [address] is one `hc` could have given a terminal. The host's answer is data: check before use. */
    fun isAddress(address: String): Boolean = ADDRESS.matches(address)

    fun isCore(session: String): Boolean = session == SESSION

    /**
     * [agents] as the snapshot [HerdAttention] reads. A helper (a terminal with a parent) is left out,
     * so it never notifies: not for a block, not for finishing.
     */
    fun snapshot(agents: List<Agent>): HerdrSessionSnapshot {
        val own = agents.filter { it.parent == null && isAddress(it.address) }
        val spaces = own.map { it.space }.distinct()
        val tabs = own.map { it.space to it.tab }.distinct()
        return HerdrSessionSnapshot(
            workspaces = spaces.map { HerdrWorkspaceInfo(workspaceId = it, label = it) },
            tabs = tabs.map { (space, tab) -> HerdrTabInfo(tabId = tabId(space, tab), workspaceId = space, label = tab) },
            agents = own.map { a ->
                HerdrAgentInfo(
                    paneId = a.address,
                    workspaceId = a.space,
                    tabId = tabId(a.space, a.tab),
                    agent = a.kind,
                    agentStatus = statusOf(a.state),
                    terminalTitle = a.title,
                    core = CoreFacts((a.state as? AgentState.NeedsYou)?.kind, a.turn),
                )
            },
        )
    }

    private fun tabId(space: String, tab: String) = "$space / $tab"

    private fun statusOf(state: AgentState): HerdrAgentStatus = when (state) {
        is AgentState.NeedsYou -> HerdrAgentStatus.BLOCKED
        AgentState.Working -> HerdrAgentStatus.WORKING
        AgentState.Done -> HerdrAgentStatus.DONE
        AgentState.Idle -> HerdrAgentStatus.IDLE
        AgentState.Unknown -> HerdrAgentStatus.UNKNOWN
    }

    /** Whether Approve and Deny may show for [agent]: a core permission block of a proven kind, with a turn to guard on. */
    fun offersAnswers(agent: HerdrAgentInfo): Boolean {
        val core = agent.core ?: return false
        return agent.agentStatus == HerdrAgentStatus.BLOCKED &&
            core.needs == NeedsYouKind.PERMISSION &&
            core.turn != null &&
            agent.agent in PROVEN_KINDS
    }

    /**
     * The options of [ask] that a core "Needs you" offers as buttons, one each (Ormus, 2026-11-26: the options
     * 1, 2, 3, not only yes or no): a permission or a question block of a kind where the option's number picks it,
     * with a turn to hold the answer to. Free-text options are left out (they open a box, they answer nothing).
     * Null when nothing may show: more picks than [MAX_PICKS], a multi-select, a set of questions, or a notice that cut
     * what the dialog says ([ScreenAsk.cut]); Approve and Deny stay as they are, with their own guard.
     */
    fun optionPicks(agent: HerdrAgentInfo, ask: ScreenAsk): List<String>? {
        val core = agent.core ?: return null
        if (agent.agentStatus != HerdrAgentStatus.BLOCKED || core.turn == null || agent.agent !in OPTION_KINDS) return null
        if (core.needs != NeedsYouKind.PERMISSION && core.needs != NeedsYouKind.QUESTION) return null
        // A notice that cut what the dialog says (the start of a command, the middle of a question) has no button: it could approve what it did not show.
        if (ask.cut) return null
        if (ask.options.any { CHECKBOX.containsMatchIn(it) } || QUESTION_SET.containsMatchIn(ask.shown) || CURSOR_ON_FREE_TEXT.containsMatchIn(ask.shown)) return null
        return ask.options.filter { pickable(it, core.needs) }.takeIf { it.size in 1..MAX_PICKS }
    }

    /**
     * Whether option [option] (its number) may go to the core agent re-read just now ([fresh], its [screen]): null
     * when it may, else why not. It goes only while the agent blocks on a menu in the turn the notice was raised at
     * ([turn]), the menu still reads as the notice showed it ([mark]: the hash of the notice's text,
     * [HerdApproval.noticeTail]), and [option] is one of its picks. A notice with no [mark] cannot prove it.
     */
    fun guardOption(fresh: Agent?, turn: Int?, screen: String?, mark: Int?, option: String): HerdAnswerOutcome? {
        val state = fresh?.state
        val menu = state is AgentState.NeedsYou && (state.kind == NeedsYouKind.PERMISSION || state.kind == NeedsYouKind.QUESTION)
        return when {
            fresh == null || !menu || fresh.kind !in OPTION_KINDS -> HerdAnswerOutcome.NotBlocked

            turn == null || fresh.turn != turn -> HerdAnswerOutcome.PromptChanged

            mark == null -> HerdAnswerOutcome.Unproven

            else -> {
                val ask = screen?.let(HerdApproval::ask)
                val kind = (state as? AgentState.NeedsYou)?.kind
                val picks = ask?.options?.filter { pickable(it, kind) }.orEmpty()
                when {
                    ask == null || ask.shown.hashCode() != mark -> HerdAnswerOutcome.PromptChanged

                    // A press of an older notice on a grant's number: the menu is as it was, nothing proves what it would pick.
                    ask.options.any { it.substringBefore('.') == option && grants(it, kind) } -> HerdAnswerOutcome.Unproven

                    picks.none { it.substringBefore('.') == option } -> HerdAnswerOutcome.PromptChanged

                    // Judged on the whole screen, not only on what the notice showed: a set of questions whose tab bar
                    // the notice left out, a multi-select, a cursor on free text. A number there does not just answer.
                    ask.cut || QUESTION_SET.containsMatchIn(screen) || ask.options.any { CHECKBOX.containsMatchIn(it) } || CURSOR_ON_FREE_TEXT.containsMatchIn(ask.shown) -> HerdAnswerOutcome.Unproven

                    else -> null
                }
            }
        }
    }

    /**
     * What identifies the prompt a notice showed: a hash of the permission prompt on its screen (the question,
     * the command and the options, [HerdApproval.promptRegion]), not of the footer or status lines under it,
     * which change while the prompt stays. Null when the screen shows no such prompt. Whether `turn` changes on
     * every block (two permission asks in one turn) is not measured, so the answer also checks the screen still
     * shows the prompt he saw. The same hash serves a plain Herdr notice.
     */
    fun fingerprint(screen: String): Int? = HerdApproval.promptRegion(screen)?.hashCode()

    /**
     * Whether an answer to a notice raised at [turn] showing the prompt [prompt] may go out, judged on
     * [fresh], the terminal re-read just now, and its [screen]: null when it may, else why not. A different
     * turn, or a screen other than the one the notice showed, means the agent moved on and may be asking
     * something else. A notice that carried no [prompt] cannot prove it, so its answer is refused as
     * [HerdAnswerOutcome.Unproven] (it is not offered either, see `ConnectionNotifier`).
     */
    fun guard(fresh: Agent?, turn: Int?, screen: String?, prompt: Int?): HerdAnswerOutcome? {
        val state = fresh?.state
        return when {
            fresh == null || state !is AgentState.NeedsYou || state.kind != NeedsYouKind.PERMISSION || fresh.kind !in PROVEN_KINDS -> HerdAnswerOutcome.NotBlocked

            turn == null || fresh.turn != turn -> HerdAnswerOutcome.PromptChanged

            prompt == null -> HerdAnswerOutcome.Unproven

            screen == null || fingerprint(screen) != prompt -> HerdAnswerOutcome.PromptChanged

            // A screen that reads as cut gets no Approve or Deny: Approve is the key of "1. Yes".
            HerdApproval.ask(screen)?.cut == true -> HerdAnswerOutcome.Unproven

            else -> null
        }
    }

    /** `hc get <address> --json` through the login shell: ssh exec has no `~/.local/bin` on its PATH. */
    fun getCommand(address: String): String = HerdrApi.loginShell("hc get ${checked(address)} --json")

    /** `hc keys <address> <key>` through the login shell: Enter approves, Esc denies (inferred, see [PROVEN_KINDS]). */
    fun keysCommand(address: String, answer: HerdAnswer): String = HerdrApi.loginShell("hc keys ${checked(address)} ${answer.key}")

    /** `hc keys <address> <n>` through the login shell: the option's number alone picks it (inferred, see [OPTION_KINDS]). */
    fun optionKeysCommand(address: String, option: String): String {
        require(OPTION_KEY.matches(option)) { "Unexpected option key: $option" }
        return HerdrApi.loginShell("hc keys ${checked(address)} $option")
    }

    private fun checked(address: String): String {
        require(ADDRESS.matches(address)) { "Unexpected herdr-core address: $address" }
        return address
    }

    /** The `screen` of an `hc get --json` answer, or null when there is none. */
    fun screenOf(getOutput: String): String? {
        val start = getOutput.indexOf('{')
        if (start < 0) return null
        val root = try {
            Json.parseToJsonElement(getOutput.substring(start))
        } catch (_: SerializationException) {
            return null
        }
        return ((root as? JsonObject)?.get("screen") as? JsonPrimitive)?.takeIf { it.isString }?.content
    }
}
