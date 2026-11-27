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

@file:OptIn(ExperimentalStdlibApi::class)

package solutions.ormus.logos.herd

import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import org.connectbot.transport.CommandOutput
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import solutions.ormus.logos.herd.HerdrAgentStatus.BLOCKED
import solutions.ormus.logos.herd.HerdrAgentStatus.IDLE
import solutions.ormus.logos.herd.HerdrAgentStatus.WORKING

/** Approve and Deny from a "Needs you": which agents get them, and the still-blocked check before a key is sent. */
class HerdApprovalTest {
    private fun agent(kind: String?, status: HerdrAgentStatus = BLOCKED, pane: String = "w1:p1") = HerdrAgentInfo(paneId = pane, agent = kind, agentStatus = status)

    private fun snapshot(vararg agents: HerdrAgentInfo) = HerdrSessionSnapshot(agents = agents.toList())

    @Test
    fun offersAnswers_onlyForBlockedAgentsOfProvenKinds() {
        assertTrue(HerdApproval.offersAnswers(agent("claude")))
        assertTrue(HerdApproval.offersAnswers(agent("codex")))
        // Not proven: Enter and Esc may mean something else there.
        assertFalse(HerdApproval.offersAnswers(agent("grok")))
        assertFalse(HerdApproval.offersAnswers(agent("gemini")))
        assertFalse(HerdApproval.offersAnswers(agent(null)))
        // Not waiting on anyone.
        assertFalse(HerdApproval.offersAnswers(agent("claude", WORKING)))
        assertFalse(HerdApproval.offersAnswers(agent("claude", IDLE)))
    }

    @Test
    fun stillBlocked_onlyWhenThatPaneIsStillAnAnswerableBlockedAgent() {
        assertTrue(HerdApproval.stillBlocked(snapshot(agent("claude")), "w1:p1"))
        assertFalse("answered elsewhere", HerdApproval.stillBlocked(snapshot(agent("claude", WORKING)), "w1:p1"))
        assertFalse("pane closed", HerdApproval.stillBlocked(snapshot(agent("claude", pane = "w1:p2")), "w1:p1"))
        assertFalse("another kind took the pane", HerdApproval.stillBlocked(snapshot(agent("grok")), "w1:p1"))
    }

    @Test
    fun guard_sendsOnlyAtTheSameSeqWhileBlocked() {
        val seen = agent("claude").copy(stateChangeSeq = 7)
        assertNull(HerdApproval.guard(snapshot(seen), "w1:p1", seq = 7))
        assertNull("no seq to hold it to", HerdApproval.guard(snapshot(seen), "w1:p1", seq = null))
        assertEquals(HerdAnswerOutcome.PromptChanged, HerdApproval.guard(snapshot(seen.copy(stateChangeSeq = 9)), "w1:p1", seq = 7))
        assertEquals(HerdAnswerOutcome.NotBlocked, HerdApproval.guard(snapshot(seen.copy(agentStatus = WORKING, stateChangeSeq = 8)), "w1:p1", seq = 7))
        assertEquals(HerdAnswerOutcome.NotBlocked, HerdApproval.guard(snapshot(), "w1:p1", seq = 7))
    }

    // Pane reads copied from Collie (MIT, see NOTICE): the prompt's last lines as each agent drew them.
    private fun collie(name: String): String = checkNotNull(javaClass.getResourceAsStream("/herdr/collie/$name.txt")).readBytes().decodeToString()

    @Test
    fun classify_yesOrNoPermissionPrompts_onCollieFixtures() {
        assertEquals(ApprovalPrompt("1. Yes", "3. No"), HerdApproval.classify(collie("claude--permission-bash")))
        assertEquals(ApprovalPrompt("1. Yes", "3. No"), HerdApproval.classify(collie("claude--permission-edit")))
        val codexNo = "No, and tell Codex what to do differently (esc)"
        assertEquals(ApprovalPrompt("1. Yes, proceed (y)", "2. $codexNo"), HerdApproval.classify(collie("codex--v0156-approval-exec-2opt")))
        assertEquals(ApprovalPrompt("1. Yes, proceed (y)", "3. $codexNo"), HerdApproval.classify(collie("codex--v0156-approval-patch")))
        // Option text wrapped onto the next lines at 50 columns.
        assertEquals(
            ApprovalPrompt("1. Yes, proceed (y)", "3. No, and tell Codex what to do differently"),
            HerdApproval.classify(collie("codex--v0156-approval-exec-wrapped-50")),
        )
    }

    @Test
    fun classify_anythingElse_isNoPrompt_onCollieFixtures() {
        // A question with picks: Enter takes Red, Esc no "No".
        assertNull(HerdApproval.classify(collie("claude--select-menu")))
        // A plan: its "No" refines the plan elsewhere, and its yes switches modes.
        assertNull(HerdApproval.classify(collie("claude--plan-approval")))
        // Grok draws its options without the numbered grammar.
        assertNull(HerdApproval.classify(collie("grok--permission-rm")))
        assertNull(HerdApproval.classify(""))
    }

    @Test
    fun classify_needsTheHighlightOnYes_andTheNoAtTheEnd() {
        val prompt = collie("claude--permission-bash")
        assertNull("Enter would take option 2", HerdApproval.classify(prompt.replace(" ❯ 1. Yes", "   1. Yes").replace("   2. Yes,", " ❯ 2. Yes,")))
        assertNull("the prompt is not at the bottom", HerdApproval.classify(prompt + "\n● Bash(ls)\n  ⎿  a\n  b\n  c\n  d"))
    }

    @Test
    fun sendKeys_quotesThePaneAndRefusesOddIds() {
        assertEquals("bash -lc 'herdr pane send-keys '\\''w1:p1'\\'' enter'", HerdApproval.sendKeysCommand("w1:p1", HerdAnswer.APPROVE))
        assertEquals("bash -lc 'herdr pane send-keys '\\''w1:p1'\\'' esc'", HerdApproval.sendKeysCommand("w1:p1", HerdAnswer.DENY))
        assertTrue(runCatching { HerdApproval.sendKeysCommand("w1:p1; rm -rf ~", HerdAnswer.APPROVE) }.isFailure)
        assertEquals(
            "bash -lc 'herdr --session '\\''work'\\'' pane send-keys '\\''w1:p1'\\'' enter'",
            HerdApproval.sendKeysCommand("w1:p1", HerdAnswer.APPROVE, "work"),
        )
    }

    @Test
    fun optionKeys_claudeTakesEachOptionsNumber_otherKindsNone() {
        val options = listOf("1. Yes", "2. Yes, and always allow access to scratch/ from this project", "3. No")
        assertEquals(listOf("1", "2", "3"), HerdApproval.optionKeys("claude", options))
        // codex is not measured; grok and an unknown kind are not proven at all.
        assertNull(HerdApproval.optionKeys("codex", options))
        assertNull(HerdApproval.optionKeys("grok", options))
        assertNull(HerdApproval.optionKeys(null, options))
        assertNull("no options", HerdApproval.optionKeys("claude", emptyList()))
        assertNull("not from 1", HerdApproval.optionKeys("claude", listOf("2. Yes", "3. No")))
        assertNull("one digit only", HerdApproval.optionKeys("claude", (1..10).map { "$it. pick $it" }))
    }

    @Test
    fun sendKeys_anOptionsNumber_sendsJustThatNumber() {
        assertEquals("bash -lc 'herdr pane send-keys '\\''w1:p1'\\'' 3'", HerdApproval.sendKeysCommand("w1:p1", "3"))
        assertEquals(
            "bash -lc 'herdr --session '\\''work'\\'' pane send-keys '\\''w1:p1'\\'' 2'",
            HerdApproval.sendKeysCommand("w1:p1", "2", "work"),
        )
        assertTrue(runCatching { HerdApproval.sendKeysCommand("w1:p1", "1; rm -rf ~") }.isFailure)
    }

    @Test
    fun tail_keepsThePromptWithoutRulesOrBlankLines() {
        // Claude Code's permission prompt as `herdr pane read` printed it on Sun (path shortened).
        val read = """
            ● Creating empty file approve-yes.txt
              ⎿  ${'$'} touch approve-yes.txt

            ────────────────────────────────────────
             Bash command

             Create empty file approve-yes.txt
            ╌╌╌╌╌╌╌╌╌╌╌╌╌╌╌╌╌╌╌╌╌╌╌╌╌╌╌╌╌╌╌╌╌╌╌╌╌╌╌╌
             touch approve-yes.txt
            ╌╌╌╌╌╌╌╌╌╌╌╌╌╌╌╌╌╌╌╌╌╌╌╌╌╌╌╌╌╌╌╌╌╌╌╌╌╌╌╌
             Do you want to proceed?
             ❯ 1. Yes
               2. Yes, and always allow access to scratch/ from this project
               3. No

             Esc to cancel · Tab to amend
        """.trimIndent()

        assertEquals(
            listOf(
                " touch approve-yes.txt",
                " Do you want to proceed?",
                " ❯ 1. Yes",
                "   2. Yes, and always allow access to scratch/ from this project",
                "   3. No",
                " Esc to cancel · Tab to amend",
            ),
            HerdApproval.tail(read, lines = 6)?.lines(),
        )
        assertNull(HerdApproval.tail("\n  \n────\n"))
    }

    // HerdSession.answer against a scripted host: every command is recorded; the
    // snapshot command answers with [agents], send-keys with [sendKeys].
    private class Host(var agents: String, val sendKeys: CommandOutput? = CommandOutput("", "", 0), var screen: String? = null) {
        val ran = mutableListOf<String>()

        fun run(command: String): CommandOutput? {
            ran += command
            return when {
                "api snapshot" in command -> if (agents.isEmpty()) null else CommandOutput("""{"result":{"snapshot":{"agents":[$agents]}}}""", "", 0)
                "send-keys" in command -> sendKeys
                "pane read" in command -> screen?.let { CommandOutput(it, "", 0) }
                else -> CommandOutput("", "", 0)
            }
        }
    }

    private fun TestScope.session(host: Host) = HerdSession(
        hostName = "Sun",
        runner = host::run,
        sendKeys = {},
        scope = backgroundScope,
        io = coroutineContext[CoroutineDispatcher]!!,
    )

    private val blockedClaude = """{"pane_id":"w1:p1","agent":"claude","agent_status":"blocked"}"""

    @Test
    fun answer_stillBlocked_sendsTheKey() = runTest {
        val host = Host(blockedClaude)

        assertEquals(HerdAnswerOutcome.Sent, session(host).answer("w1:p1", HerdAnswer.APPROVE, seq = null))
        assertEquals(1, host.ran.count { "api snapshot" in it })
        assertEquals(HerdApproval.sendKeysCommand("w1:p1", HerdAnswer.APPROVE), host.ran.last())
    }

    @Test
    fun answer_anOption_sameSeqStillBlocked_sendsItsNumberOnly() = runTest {
        val host = Host(blockedAt(7))

        assertEquals(HerdAnswerOutcome.Sent, session(host).answer("w1:p1", "3", "default", seq = 7))
        assertEquals(listOf(HerdApproval.sendKeysCommand("w1:p1", "3")), host.ran.filter { "send-keys" in it })
        // A newer prompt than the one the key was on: nothing goes out.
        val moved = Host(blockedAt(9))
        assertEquals(HerdAnswerOutcome.PromptChanged, session(moved).answer("w1:p1", "3", "default", seq = 7))
        assertTrue(moved.ran.none { "send-keys" in it })
    }

    // The card saw this prompt at seq 7.
    private fun blockedAt(seq: Long, status: String = "blocked") = """{"pane_id":"w1:p1","agent":"claude","agent_status":"$status","state_change_seq":$seq}"""

    @Test
    fun answer_sameSeqStillBlocked_sendsOneKeyWithTheChosenOption() = runTest {
        for (answer in HerdAnswer.entries) {
            val host = Host(blockedAt(7))

            assertEquals(HerdAnswerOutcome.Sent, session(host).answer("w1:p1", answer, seq = 7))
            val sent = host.ran.filter { "send-keys" in it }
            assertEquals(listOf(HerdApproval.sendKeysCommand("w1:p1", answer)), sent)
            assertTrue(sent.single().endsWith(" ${answer.key}'"))
        }
    }

    @Test
    fun answer_seqChanged_sendsNothingAndSaysThePromptChanged() = runTest {
        val host = Host(blockedAt(9))

        assertEquals(HerdAnswerOutcome.PromptChanged, session(host).answer("w1:p1", HerdAnswer.APPROVE, seq = 7))
        assertTrue(host.ran.none { "send-keys" in it })
    }

    private val promptA = "Run tool A?\n❯ 1. Yes\n2. No"
    private val promptB = "Run tool B?\n❯ 1. Yes\n2. No"

    @Test
    fun answerShown_withASeq_sendsOnlyAtThatSeq() = runTest {
        val same = Host(blockedAt(7))
        assertEquals(HerdAnswerOutcome.Sent, session(same).answerShown("w1:p1", HerdAnswer.APPROVE.key, "default", seq = 7, prompt = null))
        val moved = Host(blockedAt(9))
        assertEquals(HerdAnswerOutcome.PromptChanged, session(moved).answerShown("w1:p1", HerdAnswer.APPROVE.key, "default", seq = 7, prompt = null))
        assertTrue(moved.ran.none { "send-keys" in it })
    }

    @Test
    fun answerShown_withNoSeq_sendsOnlyWhileThePanesEndIsTheOneShown() = runTest {
        val shown = CoreNotices.fingerprint(promptA)
        val same = Host(blockedClaude, screen = promptA)
        assertEquals(HerdAnswerOutcome.Sent, session(same).answerShown("w1:p1", HerdAnswer.APPROVE.key, "default", seq = null, prompt = shown))

        val changed = Host(blockedClaude, screen = promptB)
        assertEquals(HerdAnswerOutcome.PromptChanged, session(changed).answerShown("w1:p1", HerdAnswer.APPROVE.key, "default", seq = null, prompt = shown))
        assertTrue(changed.ran.none { "send-keys" in it })

        val unread = Host(blockedClaude, screen = null)
        assertEquals(HerdAnswerOutcome.PromptChanged, session(unread).answerShown("w1:p1", HerdAnswer.APPROVE.key, "default", seq = null, prompt = shown))
        assertTrue(unread.ran.none { "send-keys" in it })
    }

    @Test
    fun answerShown_withNeitherASeqNorAPrompt_sendsNothing() = runTest {
        val host = Host(blockedClaude, screen = promptA)
        // Not "no longer waiting": it may well still be, there is just nothing to prove which prompt it is.
        assertEquals(HerdAnswerOutcome.Unproven, session(host).answerShown("w1:p1", HerdAnswer.APPROVE.key, "default", seq = null, prompt = null))
        assertTrue(host.ran.none { "send-keys" in it })
    }

    // Claude Code's prompt with the owner's status lines under it, which change as the session goes on.
    private fun withStatus(command: String, context: String, sentinel: String, above: Int = 20) = buildString {
        repeat(above) { appendLine(" transcript line $it") }
        appendLine("────────────────────────────────────────")
        appendLine(" Bash command")
        appendLine()
        appendLine("   $command")
        appendLine("   Run the build")
        appendLine(" Do you want to proceed?")
        appendLine(" ❯ 1. Yes")
        appendLine("   2. Yes, and don't ask again for this command")
        appendLine("   3. No")
        appendLine()
        appendLine(" Esc to cancel")
        appendLine(" Sonnet 5.5  ~/.claude/plans  ctx $context")
        appendLine(" project-sentinel: ◆ Context $sentinel")
    }

    @Test
    fun fingerprint_coversThePromptAndNotTheStatusLinesUnderIt() {
        val shown = withStatus("./gradlew build", "0% (0k/1M)", "4% · Work 5/5")
        val later = withStatus("./gradlew build", "3% (30k/1M)", "5% · Work 5/5 · Cache 9m")
        assertEquals(CoreNotices.fingerprint(shown), CoreNotices.fingerprint(later))
        assertTrue(CoreNotices.fingerprint(shown) != null)
        // Another command is another prompt.
        assertTrue(CoreNotices.fingerprint(shown) != CoreNotices.fingerprint(withStatus("rm -rf build", "0% (0k/1M)", "4% · Work 5/5")))
    }

    @Test
    fun fingerprint_ofTheNoticesTail_isTheFingerprintOfTheWholeRead() {
        // The notice carries the last 12 lines; the answer reads more. Both must hash the same prompt.
        val full = withStatus("./gradlew build", "0% (0k/1M)", "4% · Work 5/5")
        val tail = checkNotNull(HerdApproval.tail(full))
        assertEquals(CoreNotices.fingerprint(full), CoreNotices.fingerprint(tail))
    }

    @Test
    fun fingerprint_ignoresARunningTimerLineAboveThePrompt() {
        fun screen(timer: String) = "Bash command\n  make\n$timer\nDo you want to proceed?\n❯ 1. Yes\n  2. No\nEsc to cancel"
        val shown = CoreNotices.fingerprint(screen("✻ Running… (3s · esc to interrupt)"))
        assertTrue(shown != null)
        assertEquals(shown, CoreNotices.fingerprint(screen("✻ Running… (41s · ↑ 1.2k tokens · esc to interrupt)")))
        assertEquals(shown, CoreNotices.fingerprint("Bash command\n  make\nDo you want to proceed?\n❯ 1. Yes\n  2. No\nEsc to cancel"))
        assertTrue(shown != CoreNotices.fingerprint(screen("✻ Running… (3s · esc to interrupt)").replace("make", "make clean")))
    }

    @Test
    fun fingerprint_isNullWhenThereIsNoPermissionPrompt() {
        assertNull(CoreNotices.fingerprint("just\nsome\noutput"))
        assertNull(CoreNotices.fingerprint("Pick one\n1. red\n2. blue"))
    }

    @Test
    fun answerShown_goesThroughAChangedStatusLine_butNotAChangedCommand() = runTest {
        val shown = CoreNotices.fingerprint(withStatus("./gradlew build", "0% (0k/1M)", "4% · Work 5/5"))
        val statusMoved = Host(blockedAt(7), screen = withStatus("./gradlew build", "3% (30k/1M)", "5% · Work 5/5 · Cache 9m"))
        assertEquals(HerdAnswerOutcome.Sent, session(statusMoved).answerShown("w1:p1", HerdAnswer.APPROVE.key, "default", seq = 7, prompt = shown))

        val commandMoved = Host(blockedAt(7), screen = withStatus("rm -rf build", "0% (0k/1M)", "4% · Work 5/5"))
        assertEquals(HerdAnswerOutcome.PromptChanged, session(commandMoved).answerShown("w1:p1", HerdAnswer.APPROVE.key, "default", seq = 7, prompt = shown))
        assertTrue(commandMoved.ran.none { "send-keys" in it })
    }

    @Test
    fun aSnapshotWithoutAStateChangeSeq_hasNoSeqMark_soNoAnswerPassesOnZero() {
        val minimal = checkNotNull(parseHerdrSnapshot("""{"result":{"snapshot":{"agents":[{"pane_id":"w1:p1","agent":"claude","agent_status":"blocked"}]}}}"""))
        assertNull(minimal.agents.single().seqMark)
        assertEquals(42L, agent("claude").copy(stateChangeSeq = 42).seqMark)
        assertNull("0 is what a missing field parses to", agent("claude").copy(stateChangeSeq = 0).seqMark)
    }

    @Test
    fun answer_leftBlocked_sendsNothingAndSaysItNoLongerWaits() = runTest {
        // Same seq or not, an agent that is not blocked gets nothing.
        for (seq in listOf(7L, 8L)) {
            val host = Host(blockedAt(seq, status = "working"))

            assertEquals(HerdAnswerOutcome.NotBlocked, session(host).answer("w1:p1", HerdAnswer.APPROVE, seq = 7))
            assertTrue(host.ran.none { "send-keys" in it })
        }
    }

    @Test
    fun answer_inAnotherSession_checksAndSendsThere() = runTest {
        val host = Host(blockedClaude)

        assertEquals(HerdAnswerOutcome.Sent, session(host).answer("w1:p1", HerdAnswer.APPROVE, "work", seq = null))
        assertEquals(listOf(HerdrSessions.snapshotCommand("work"), HerdApproval.sendKeysCommand("w1:p1", HerdAnswer.APPROVE, "work")), host.ran)
    }

    @Test
    fun answer_noLongerBlocked_sendsNothing() = runTest {
        val host = Host("""{"pane_id":"w1:p1","agent":"claude","agent_status":"working"}""")

        assertEquals(HerdAnswerOutcome.NotBlocked, session(host).answer("w1:p1", HerdAnswer.DENY, seq = null))
        assertTrue(host.ran.none { "send-keys" in it })
    }

    @Test
    fun answer_unprovenKind_sendsNothing() = runTest {
        val host = Host("""{"pane_id":"w1:p1","agent":"grok","agent_status":"blocked"}""")

        assertEquals(HerdAnswerOutcome.NotBlocked, session(host).answer("w1:p1", HerdAnswer.APPROVE, seq = null))
        assertTrue(host.ran.none { "send-keys" in it })
    }

    @Test
    fun answer_snapshotFails_sendsNothingAndSaysWhy() = runTest {
        val host = Host("")

        val outcome = session(host).answer("w1:p1", HerdAnswer.APPROVE, seq = null)
        assertEquals(HerdAnswerOutcome.Failed("No SSH session is up, so Mercurio could not run any Herdr command."), outcome)
        assertTrue(host.ran.none { "send-keys" in it })
    }

    @Test
    fun answer_sendKeysFails_reportsHerdrsError() = runTest {
        val error = CommandOutput("", """{"error":{"code":"pane_not_found","message":"pane w1:p1 not found"}}""", 1)
        val host = Host(blockedClaude, sendKeys = error)

        assertEquals(HerdAnswerOutcome.Failed("pane w1:p1 not found"), session(host).answer("w1:p1", HerdAnswer.APPROVE, seq = null))
    }

    // A Needs you says what is needed (Ormus, 2026-11-26: "I want it to be easier to know what is needed from me"):
    // the question and every option, not only a yes or no. The prompt is read from the whole screen.

    private val permission = """
        ⏺ Bash(touch a.txt)

         Bash command

           touch a.txt
           Make a file

         Do you want to proceed?
         ❯ 1. Yes
           2. Yes, and always allow access to scratch/ from this project
           3. No, and tell Claude what to do differently (esc)

         Esc to cancel · Tab to amend
    """.trimIndent()

    // Claude Code's question with picks: a question that wraps, options with descriptions, below 30 lines of output.
    private val picks = (1..30).joinToString("\n") { "output line $it" } + "\n" + """
         ☐ Store

         Which store should the cache use when the
         server restarts often?

         ❯ 1. Files
              One folder, easy to clear
           2. Database
              Shared with the app
           3. Memory
              Fast, lost on restart
           4. Redis
              Needs a server
           5. Type something.
           6. Chat about this

         Enter to select · ↑/↓ to navigate · Esc to cancel
    """.trimIndent()

    private fun assertSameAsk(ask: ScreenAsk) {
        // What the notice carries is read again on the phone: it must give the same question and options.
        val again = checkNotNull(HerdApproval.ask(ask.shown))
        assertEquals(ask.question, again.question)
        assertEquals(ask.options, again.options)
    }

    @Test
    fun ask_onAPermissionPrompt_isItsQuestionAndEveryOption_lessTheFooter() {
        val ask = checkNotNull(HerdApproval.ask(permission))

        assertEquals("Do you want to proceed?", ask.question)
        assertEquals(
            listOf("1. Yes", "2. Yes, and always allow access to scratch/ from this project", "3. No, and tell Claude what to do differently (esc)"),
            ask.options,
        )
        assertTrue(ask.shown.contains("touch a.txt"))
        assertTrue(ask.shown.endsWith("  3. No, and tell Claude what to do differently (esc)"))
        assertFalse(ask.shown.contains("Esc to cancel"))
        assertSameAsk(ask)
    }

    @Test
    fun ask_onAWrappedQuestionWithManyPicks_keepsTheWholeQuestionAndEveryOption() {
        val ask = checkNotNull(HerdApproval.ask(picks))

        assertEquals("Which store should the cache use when the server restarts often?", ask.question)
        assertEquals(listOf("1. Files", "2. Database", "3. Memory", "4. Redis", "5. Type something.", "6. Chat about this"), ask.options)
        assertTrue(ask.shown.contains("One folder, easy to clear"))
        assertFalse(ask.shown.contains("Enter to select"))
        // The agent's output above it is cut, and says so: its first line and the mark, never thirty lines.
        // With one line of room only the mark stays, so the notice holds its TAIL_LINES.
        assertEquals(ask.shown, 0, ask.shown.lines().count { "output line" in it })
        assertTrue(ask.shown, ask.shown.lines().any { it.trim() == "…" })
        assertTrue(ask.cut)
        assertTrue(ask.shown.lines().count { it.isNotBlank() } <= HerdApproval.TAIL_LINES)
        assertSameAsk(ask)
    }

    @Test
    fun noticeTail_ofAPrompt_isWhatTheNoticeShows_andOfAnythingElseTheTail() {
        assertEquals(HerdApproval.ask(picks)!!.shown, HerdApproval.noticeTail(picks))
        val text = "I changed the parser.\n\nShould I also update the docs?"
        assertEquals(HerdApproval.tail(text), HerdApproval.noticeTail(text))
        assertNull(HerdApproval.noticeTail("\n  \n────\n"))
    }

    @Test
    fun ask_onACodexPrompt_isTheQuestionAboveTheCommand() {
        val screen = "Would you like to run the following command?\n\n  \$ rm -rf build\n\n› 1. Yes, proceed (y)\n  2. No, and tell Codex what to do differently (esc)\n\nPress enter to confirm or esc to cancel"
        val ask = checkNotNull(HerdApproval.ask(screen))

        assertEquals("Would you like to run the following command?", ask.question)
        assertTrue(ask.shown.contains("\$ rm -rf build"))
        assertSameAsk(ask)
    }

    @Test
    fun ask_isNotAListInTheAgentsOwnText() {
        // No option has the menu's cursor: the agent printed a list and asks in words below it.
        val screen = "⏺ I found three ways to do it:\n  1. Cache the result\n  2. Batch the calls\n  3. Drop the field\n\n  Which one should I take?\n\n╭──────╮\n│ >    │\n╰──────╯\n  ? for shortcuts"
        assertNull(HerdApproval.ask(screen))
        assertTrue(HerdApproval.noticeTail(screen)!!.contains("Which one should I take?"))
        assertNull(HerdApproval.ask("Will delete:\n1. build/\n2. dist/\nContinue? [y/N]"))
    }

    @Test
    fun ask_keepsContentThatLooksLikeATimer_andLeavesOutTheStatusLine() {
        val screen = "Bash command\n\n  ./count.sh\n\n✻ Running… (3s · esc to interrupt)\n\nRaise the limit to 8000 tokens per call?\n❯ 1. Yes\n    Waits (30s) between calls\n  2. No"
        val ask = checkNotNull(HerdApproval.ask(screen))

        assertEquals("Raise the limit to 8000 tokens per call?", ask.question)
        assertTrue(ask.shown.contains("Waits (30s) between calls"))
        assertFalse(ask.shown.contains("Running"))
    }

    @Test
    fun ask_keepsEveryOption_whenThePromptIsLongerThanTheTail() {
        val options = (1..9).map { if (it == 1) "❯ 1. Option 1" else "  $it. Option $it" }
        val screen = (listOf("line a", "line b", "line c", "line d", "", "Pick one?") + options).joinToString("\n")
        val ask = checkNotNull(HerdApproval.ask(screen))

        assertEquals((1..9).map { "$it. Option $it" }, ask.options)
        assertEquals("Pick one?", ask.question)
        assertTrue(ask.shown.lines().count { it.isNotBlank() } <= HerdApproval.TAIL_LINES)
        // What did not fit is cut with its first line and a mark, not dropped without a trace.
        assertFalse(ask.shown.contains("line c"))
        assertTrue(ask.shown, ask.shown.contains("line a") && ask.shown.contains(" …"))
        assertTrue(ask.cut)
    }

    @Test
    fun ask_isNullWithoutAMenuAtTheEnd() {
        assertNull(HerdApproval.ask("just\nsome\noutput"))
        // Options that do not start at 1.
        assertNull(HerdApproval.ask("Pick?\n❯ 2. Two\n  3. Three"))
        // A menu far above the end is not what the agent waits on.
        assertNull(HerdApproval.ask("Pick?\n❯ 1. One\n  2. Two\nline\nline\nline\nline"))
        // Two cursors is no menu.
        assertNull(HerdApproval.ask("Pick?\n❯ 1. One\n❯ 2. Two"))
        assertNull(HerdApproval.ask("\n  \n────\n"))
    }

    // The menus of the real screens in collie/: each gives its question and every option, and reads the same again.

    @Test
    fun ask_onTheRealScreens_isTheirQuestionAndEveryOption() {
        fun ask(name: String) = checkNotNull(HerdApproval.ask(collie(name))) { name }.also(::assertSameAsk)

        ask("claude--permission-bash").let {
            assertEquals("Do you want to proceed?", it.question)
            assertEquals(3, it.options.size)
            assertTrue(it.shown.contains("mkfifo fixture-fifo"))
            assertFalse(it.shown.contains("Esc to cancel"))
        }
        ask("claude--select-menu").let {
            assertEquals("Which color theme should the dashboard use?", it.question)
            assertEquals(listOf("1. Red", "2. Green", "3. Blue", "4. Type something.", "5. Chat about this"), it.options)
            assertTrue(it.shown.contains("A cool, professional theme"))
            assertFalse(it.shown.contains("Enter to select"))
        }
        ask("claude--plan-approval").let {
            assertEquals("Claude has written up a plan and is ready to execute. Would you like to proceed?", it.question)
            assertEquals(4, it.options.size)
            // The last option's own line under it stays; the footer after the blank line goes.
            assertTrue(it.shown.contains("shift+tab to approve with this feedback"))
            assertFalse(it.shown.contains("ctrl+g"))
        }
        ask("codex--v0156-approval-exec-2opt").let {
            assertEquals("Reason: May I write `multi.txt` by running the exact heredoc command you provided?", it.question)
            assertTrue(it.shown.contains("\$ cat <<'EOF' > multi.txt"))
            assertTrue(it.shown.lines().any { line -> line.trim() == "EOF" })
        }
        ask("codex--v0156-approval-exec-wrapped-50").let {
            assertEquals("Reason: May I run `touch narrow-approval-test.txt` to create the requested file?", it.question)
            assertEquals(3, it.options.size)
            assertTrue(it.shown.contains("(p)"))
            assertTrue(it.shown.trimEnd().endsWith("(esc)"))
        }
        listOf("claude--permission-edit", "codex--v0156-approval-patch").forEach { name ->
            val it = ask(name)
            assertTrue(name, it.question != null && it.options.size >= 2)
        }
    }

    @Test
    fun ask_keepsAQuestionOfSixLines_whole() {
        val question = (1..6).joinToString("\n") { "part $it of the question," } + "\nso, may I go on?"
        val ask = checkNotNull(HerdApproval.ask("output\n\n$question\n\n❯ 1. Yes\n  2. No\n\nEsc to cancel"))
        assertEquals((1..6).joinToString(" ") { "part $it of the question," } + " so, may I go on?", ask.question)
        assertSameAsk(ask)
    }

    @Test
    fun ask_keepsTheFirstLineOfALongCommandUnderTheQuestion() {
        val command = "  \$ cat <<'EOF' > conf\n" + (1..6).joinToString("\n") { "  line $it" } + "\n  EOF"
        val screen = "Would you like to run the following command?\n\n$command\n\n› 1. Yes, proceed (y)\n  2. No, and tell Codex what to do differently (esc)\n\nPress enter to confirm or esc to cancel"
        val ask = checkNotNull(HerdApproval.ask(screen))

        assertEquals("Would you like to run the following command?", ask.question)
        assertTrue(ask.shown.contains("\$ cat <<'EOF' > conf"))
        assertTrue(ask.shown.lines().any { it.trim() == "EOF" })
        assertSameAsk(ask)
    }

    @Test
    fun ask_keepsAQuestionThatSaysEscToInterrupt_andTheLastOptionsDescription() {
        val screen = "Should esc to interrupt stop the build too?\n❯ 1. Yes\n  2. No\n     It goes on in the background\n\nEsc to cancel"
        val ask = checkNotNull(HerdApproval.ask(screen))
        assertEquals("Should esc to interrupt stop the build too?", ask.question)
        assertTrue(ask.shown.contains("It goes on in the background"))
        assertSameAsk(ask)
    }

    // Codex at 50 columns, with a Reason that is no question: the command next to the menu gets its room first.
    private val codexHeredoc = """
          Would you like to run the following command?

          Environment: local

          Reason: I write the file with the exact
          heredoc command you gave.

          ${'$'} cat <<'EOF' > multi.txt
          line one
          line two
          EOF

        › 1. Yes, proceed (y)
          2. Yes, and don't ask again for commands that
             start with `cat`
             (p)
          3. No, and tell Codex what to do differently
             (esc)

          Press enter to confirm or esc to cancel
    """.trimIndent()

    @Test
    fun ask_givesTheCommandNextToTheMenuItsRoomFirst() {
        val ask = checkNotNull(HerdApproval.ask(codexHeredoc))

        assertEquals("Would you like to run the following command?", ask.question)
        listOf("${'$'} cat <<'EOF' > multi.txt", "line one", "line two").forEach { assertTrue(it, ask.shown.contains(it)) }
        // Back in screen order: what sits above the command stays above it, and the command ends next to the menu.
        val at = listOf("Environment: local", "Reason: I write", "${'$'} cat <<'EOF'").map { ask.shown.indexOf(it) }
        assertTrue("$at", at.all { it >= 0 } && at == at.sorted())
        val lines = ask.shown.lines().filter { it.isNotBlank() }
        assertEquals("EOF", lines[lines.indexOfFirst { it.trim().startsWith("› 1.") } - 1].trim())
        assertSameAsk(ask)
    }

    @Test
    fun ask_cutsACommandTooLongForTheRoom_keepingItsFirstLineAndItsEnd() {
        val command = "  ${'$'} cat <<'EOF' > conf\n" + (1..20).joinToString("\n") { "  line $it" } + "\n  EOF"
        val ask = checkNotNull(HerdApproval.ask("Would you like to run the following command?\n\n$command\n\n› 1. Yes, proceed (y)\n  2. No (esc)\n\nPress enter to confirm or esc to cancel"))

        assertTrue(ask.shown.contains("${'$'} cat <<'EOF' > conf"))
        assertTrue(ask.shown.lines().any { it.trim() == "…" })
        assertTrue(ask.shown.lines().any { it.trim() == "EOF" })
        assertFalse(ask.shown.contains("line 5\n"))
        assertSameAsk(ask)
    }

    @Test
    fun ask_keepsTheStartAndTheEndOfAQuestionLongerThanTheTail() {
        val question = (1..14).joinToString("\n") { "part $it of the question," } + "\nso, may I go on?"
        val ask = checkNotNull(HerdApproval.ask("Earlier text?\n\n$question\n\n❯ 1. Yes\n  2. No"))

        assertTrue(ask.question!!, ask.question!!.startsWith("part 1 of the question,"))
        assertTrue(ask.question!!, ask.question!!.endsWith("so, may I go on?"))
        assertSameAsk(ask)
    }
}
