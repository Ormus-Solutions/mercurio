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
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runTest
import org.connectbot.data.entity.Host
import org.connectbot.transport.CommandOutput
import solutions.ormus.logos.herd.HerdAttention.Notice
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** Notices and Approve or Deny for herdr-core agents, from synthetic terminals. */
class CoreNoticesTest {
    private var now = 0L
    private val attention = HerdAttention(clock = { now })

    private fun agent(
        address: String = "t1",
        state: AgentState,
        kind: String? = "claude-code",
        turn: Int? = 4,
        parent: String? = null,
    ) = Agent(
        address = address,
        engine = AgentEngine.CORE,
        machine = "box",
        space = "alpha · ONE",
        tab = "main",
        kind = kind,
        state = state,
        turn = turn,
        parent = parent,
    )

    private val permission = AgentState.NeedsYou(NeedsYouKind.PERMISSION)

    private fun poll(atMs: Long, vararg agents: Agent): List<Notice> {
        now = atMs
        return attention.onSnapshot(CoreNotices.snapshot(agents.toList()), sessionOnScreen = false)
    }

    @Test
    fun `first snapshot posts nothing`() {
        assertTrue(poll(0, agent(state = permission)).isEmpty())
    }

    @Test
    fun `a core agent that stays blocked gets one Needs you with its place`() {
        poll(0, agent(state = AgentState.Working))
        assertTrue(poll(1_000, agent(state = permission)).isEmpty())
        val notice = poll(7_000, agent(state = permission)).single() as Notice.NeedsYou
        assertEquals("t1", notice.agent.paneId)
        assertEquals("claude-code", notice.agent.agent)
        assertEquals("alpha · ONE", notice.workspaceLabel)
        assertEquals("main", notice.tabLabel)
        assertEquals(1_000L, notice.since)
        assertTrue(poll(70_000, agent(state = permission)).isEmpty())
    }

    @Test
    fun `a core agent that finishes gets one Finished`() {
        poll(0, agent(state = AgentState.Working))
        val notice = poll(4_000, agent(state = AgentState.Done)).single()
        assertTrue(notice is Notice.Finished)
        assertTrue(poll(8_000, agent(state = AgentState.Done)).isEmpty())
    }

    @Test
    fun `a helper never notifies`() {
        poll(0, agent("t2", AgentState.Working, parent = "t1"))
        assertTrue(poll(1_000, agent("t2", permission, parent = "t1")).isEmpty())
        assertTrue(poll(7_000, agent("t2", permission, parent = "t1")).isEmpty())
        assertTrue(poll(8_000, agent("t2", AgentState.Done, parent = "t1")).isEmpty())
    }

    @Test
    fun `Approve and Deny show only for a permission block of a claude agent with a turn`() {
        fun offers(a: Agent) = HerdApproval.offersAnswers(CoreNotices.snapshot(listOf(a)).agents.single())
        assertTrue(offers(agent(state = permission)))
        assertFalse(offers(agent(state = AgentState.NeedsYou(NeedsYouKind.QUESTION))))
        assertFalse(offers(agent(state = AgentState.NeedsYou(NeedsYouKind.AUTH))))
        assertFalse(offers(agent(state = AgentState.NeedsYou(null))))
        assertFalse(offers(agent(state = AgentState.Working)))
        assertFalse(offers(agent(state = permission, kind = "codex")))
        assertFalse(offers(agent(state = permission, turn = null)))
    }

    @Test
    fun `an answer goes only while the turn is unchanged`() {
        val screen = "Run it?\n❯ 1. Yes\n2. No"
        assertNull(CoreNotices.guard(agent(state = permission, turn = 4), turn = 4, screen = screen, prompt = CoreNotices.fingerprint(screen)))
        assertEquals(HerdAnswerOutcome.PromptChanged, CoreNotices.guard(agent(state = permission, turn = 5), turn = 4, screen = null, prompt = null))
        assertEquals(HerdAnswerOutcome.NotBlocked, CoreNotices.guard(agent(state = AgentState.Working, turn = 4), turn = 4, screen = null, prompt = null))
        assertEquals(HerdAnswerOutcome.NotBlocked, CoreNotices.guard(agent(state = AgentState.NeedsYou(NeedsYouKind.QUESTION)), turn = 4, screen = null, prompt = null))
        assertEquals(HerdAnswerOutcome.NotBlocked, CoreNotices.guard(null, turn = 4, screen = null, prompt = null))
    }

    @Test
    fun `a second prompt in the same turn is not the one the notice showed`() {
        val first = "Run tool A?\n❯ 1. Yes\n2. No"
        val second = "Run tool B?\n❯ 1. Yes\n2. No"
        val seen = CoreNotices.fingerprint(first)
        val blocked = agent(state = permission, turn = 4)
        assertNull(CoreNotices.guard(blocked, turn = 4, screen = first, prompt = seen))
        assertEquals(HerdAnswerOutcome.PromptChanged, CoreNotices.guard(blocked, turn = 4, screen = second, prompt = seen))
        // A screen that cannot be read counts as changed when the notice showed one.
        assertEquals(HerdAnswerOutcome.PromptChanged, CoreNotices.guard(blocked, turn = 4, screen = null, prompt = seen))
    }

    @Test
    fun `an answer with no fingerprint of the prompt is refused, even in the same turn`() = runTest {
        val screen = "Run it?\n❯ 1. Yes\n2. No"
        assertEquals(HerdAnswerOutcome.Unproven, CoreNotices.guard(agent(state = permission, turn = 4), turn = 4, screen = screen, prompt = null))
        val core = Core("blocked", kind = "permission", turn = 4)
        assertEquals(HerdAnswerOutcome.Unproven, session(core, enabled = true).answerCore("t1", HerdAnswer.APPROVE, turn = 4, prompt = null))
        assertTrue(core.ran.none { "hc keys" in it }, core.ran.toString())
    }

    @Test
    fun `a core answer goes through a changed status line under the prompt and not through another command`() {
        fun screen(command: String, status: String) = "Bash command\n  $command\nDo you want to proceed?\n❯ 1. Yes\n  2. No\n\nEsc to cancel\n$status"
        val shown = CoreNotices.fingerprint(screen("make", "ctx 0% (0k/1M)"))
        val blocked = agent(state = permission, turn = 4)
        assertNull(CoreNotices.guard(blocked, turn = 4, screen = screen("make", "ctx 9% (90k/1M)"), prompt = shown))
        assertEquals(HerdAnswerOutcome.PromptChanged, CoreNotices.guard(blocked, turn = 4, screen = screen("make clean", "ctx 0% (0k/1M)"), prompt = shown))
    }

    @Test
    fun `a bad address from the host is dropped from the snapshot and refused by answerCore`() = runTest {
        val bad = listOf("--help", "t1; x", "")
        assertTrue(CoreNotices.snapshot(bad.map { agent(address = it, state = permission) }).agents.isEmpty())
        assertFalse(CoreNotices.isAddress("--help"))
        assertTrue(CoreNotices.isAddress("t15"))
        val core = Core("blocked", kind = "permission")
        val s = session(core, enabled = true)
        assertTrue(s.answerCore("--help", HerdAnswer.APPROVE, turn = 4, prompt = null) is HerdAnswerOutcome.Failed)
        assertTrue(core.ran.isEmpty(), core.ran.toString())
    }

    // INFERRED, not measured on herdr-core: the keys are the TUI path's (same agent, same prompt).
    @Test
    fun `the keys pinned - Approve is enter, Deny is esc, through the login shell`() {
        assertEquals("bash -lc 'hc keys t7 enter'", CoreNotices.keysCommand("t7", HerdAnswer.APPROVE))
        assertEquals("bash -lc 'hc keys t7 esc'", CoreNotices.keysCommand("t7", HerdAnswer.DENY))
        assertEquals("bash -lc 'hc get t7 --json'", CoreNotices.getCommand("t7"))
    }

    @Test
    fun `an address that is not a terminal address never reaches a shell`() {
        for (bad in listOf("t1; rm x", "", "t 1", "\$(x)")) {
            assertTrue(runCatching { CoreNotices.keysCommand(bad, HerdAnswer.APPROVE) }.isFailure)
            assertTrue(runCatching { CoreNotices.getCommand(bad) }.isFailure)
        }
    }

    @Test
    fun `the screen is read from hc get`() {
        assertEquals("Run it?\n❯ 1. Yes\n2. No", CoreNotices.screenOf("""{"address":"t1","screen":"Run it?\n❯ 1. Yes\n2. No"}"""))
        assertNull(CoreNotices.screenOf("not json"))
        assertNull(CoreNotices.screenOf("""{"address":"t1"}"""))
    }

    @Test
    fun `the core session is no name Herdr could give`() {
        assertFalse(HerdrSessions.isName(CoreNotices.SESSION))
        assertTrue(CoreNotices.isCore(CoreNotices.SESSION))
        assertFalse(CoreNotices.isCore("work"))
    }

    @Test
    fun `CoreSource reads parent and a single hc get`() {
        val get = """{"address":"t9","parent":"t1","state":"live","status":{"app":"claude-code","state":"blocked","kind":"permission"},"status_ms":1700,"turn":6,"screen":"x"}"""
        val a = CoreSource().parseOne(get, "box", 5_000L)!!
        assertEquals("t1", a.parent)
        assertEquals("claude-code", a.kind)
        assertEquals(6, a.turn)
        assertEquals(AgentState.NeedsYou(NeedsYouKind.PERMISSION), a.state)
        assertNull(CoreSource().parseOne("nope", "box", 0))
    }

    @Test
    fun `CoreSource reads parent from hc ls too`() {
        val ls = """{"terminals":[{"address":"t2","agent":"claude-code","status":"working","turn":1,"where":"alpha · ONE / main","parent":"t1"}]}"""
        val r = CoreSource().read(true, "box", 0L) { if ("--version" in it) CommandOutput("herdr-core 0.1.0", "", 0) else CommandOutput(ls, "", 0) }
        assertEquals("t1", (r as CoreSource.Result.Agents).agents.single().parent)
    }

    // A scripted herdr-core host with one terminal, t1.
    private class Core(var state: String, var kind: String? = null, var turn: Int = 4, var screen: String = "Run it?\n❯ 1. Yes\n2. No") {
        val ran = mutableListOf<String>()

        fun run(command: String): CommandOutput? {
            ran += command
            val kindJson = kind?.let { ""","kind":"$it"""" }.orEmpty()
            return when {
                "--version" in command -> CommandOutput("herdr-core 0.1.0\n", "", 0)

                "hc ls" in command -> CommandOutput(
                    """{"terminals":[{"address":"t1","agent":"claude-code","state":"live","status":"$state","turn":$turn,"where":"alpha · ONE / main"}]}""",
                    "",
                    0,
                )

                "hc get" in command -> CommandOutput(
                    """{"address":"t1","state":"live","status":{"app":"claude-code","state":"$state"$kindJson},"turn":$turn,"screen":${kotlinx.serialization.json.JsonPrimitive(screen)}}""",
                    "",
                    0,
                )

                else -> CommandOutput("", "", 0)
            }
        }
    }

    private var clockMs = 0L

    private fun TestScope.session(core: Core, enabled: Boolean, posted: MutableList<Notice> = mutableListOf()) = HerdSession(
        hostName = "box",
        runner = core::run,
        sendKeys = {},
        scope = backgroundScope,
        io = coroutineContext[CoroutineDispatcher]!!,
        pollIntervalMs = 2_500,
        clock = { clockMs },
        onNotices = { posted += it },
        coreEnabled = { enabled },
    )

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun `setting off runs no hc command`() = runTest {
        val core = Core("working")
        val s = session(core, enabled = false)
        s.start()
        advanceTimeBy(10_000)
        s.stop()
        assertTrue(core.ran.none { "hc " in it || "herdr-core" in it }, core.ran.toString())
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun `the setting is read each poll - off stops hc, on starts it`() = runTest {
        val core = Core("working")
        var on = false
        val s = HerdSession("box", core::run, {}, backgroundScope, coroutineContext[CoroutineDispatcher]!!, pollIntervalMs = 2_500, coreEnabled = { on })
        s.start()
        advanceTimeBy(6_000)
        assertTrue(core.ran.none { "hc " in it || "herdr-core" in it }, core.ran.toString())
        on = true
        advanceTimeBy(6_000)
        assertTrue(core.ran.any { "hc ls" in it })
        core.ran.clear()
        on = false
        advanceTimeBy(6_000)
        s.stop()
        assertTrue(core.ran.none { "hc " in it || "herdr-core" in it }, core.ran.toString())
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun `each poll leaves its read in coreRead with the time it was taken`() = runTest {
        val core = Core("working")
        val s = session(core, enabled = true)
        assertNull(s.coreRead.value)
        s.start()
        advanceTimeBy(100)
        val first = s.coreRead.value
        assertTrue(first?.result is CoreSource.Result.Agents, first.toString())
        assertEquals(0L, first?.at)
        clockMs = 2_500
        advanceTimeBy(2_500)
        assertEquals(2_500L, s.coreRead.value?.at)
        s.stop()
        assertNull(s.coreRead.value, "a stopped session serves no read")
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun `the read carries the time it began, not the time it ended`() = runTest {
        val core = Core("working")
        // The clock moves while the read runs: a read that began before a write and ended after it must not look newer than the write.
        val run = { cmd: String ->
            if (CoreSource.LIST_CMD in cmd) clockMs += 800
            core.run(cmd)
        }
        val s = HerdSession("box", run, {}, backgroundScope, coroutineContext[CoroutineDispatcher]!!, pollIntervalMs = 2_500, clock = { clockMs }, coreEnabled = { true })
        s.start()
        advanceTimeBy(100)
        assertEquals(800L, clockMs)
        assertEquals(0L, s.coreRead.value?.at)
        s.stop()
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun `start clears the read of the session before it`() = runTest {
        val s = session(Core("working"), enabled = true)
        s.start()
        advanceTimeBy(100)
        assertTrue(s.coreRead.value != null)
        s.start()
        assertNull(s.coreRead.value)
        s.stop()
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun `a read in flight while the session stops is not kept`() = runTest {
        val core = Core("working")
        lateinit var s: HerdSession
        var stopping = true
        val run = { cmd: String ->
            if ("hc ls" in cmd && stopping) {
                stopping = false
                s.stop()
            }
            core.run(cmd)
        }
        s = HerdSession("box", run, {}, backgroundScope, coroutineContext[CoroutineDispatcher]!!, pollIntervalMs = 2_500, clock = { clockMs }, coreEnabled = { true })
        s.start()
        advanceTimeBy(100)
        assertNull(s.coreRead.value)
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun `a read in flight while the session restarts does not outlive the restart`() = runTest {
        val core = Core("working")
        lateinit var s: HerdSession
        var restarting = true
        val run = { cmd: String ->
            if ("hc ls" in cmd && restarting) {
                restarting = false
                clockMs = 1_000
                s.start()
            }
            core.run(cmd)
        }
        s = HerdSession("box", run, {}, backgroundScope, coroutineContext[CoroutineDispatcher]!!, pollIntervalMs = 2_500, clock = { clockMs }, coreEnabled = { true })
        val seen = mutableListOf<Long?>()
        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) { s.coreRead.collect { seen += it?.at } }
        s.start()
        advanceTimeBy(100)
        s.stop()
        assertFalse(0L in seen, "the read begun before the restart was stored: $seen")
        assertTrue(1_000L in seen, "the read after the restart was stored: $seen")
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun `a read that found no herdr-core is kept too, so a reader shows its note`() = runTest {
        val run = { cmd: String -> if ("--version" in cmd) CommandOutput("", "", 127) else CommandOutput("", "", 0) }
        val s = HerdSession("box", run, {}, backgroundScope, coroutineContext[CoroutineDispatcher]!!, pollIntervalMs = 2_500, clock = { clockMs }, coreEnabled = { true })
        s.start()
        advanceTimeBy(100)
        assertEquals(CoreSource.Result.Unavailable(CoreSource.NOT_INSTALLED), s.coreRead.value?.result)
        s.stop()
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun `setting off leaves no read`() = runTest {
        val s = session(Core("working"), enabled = false)
        s.start()
        advanceTimeBy(10_000)
        s.stop()
        assertNull(s.coreRead.value)
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun `a host without herdr-core is probed once, and again after a restart of the session`() = runTest {
        val ran = mutableListOf<String>()
        val run = { cmd: String ->
            ran += cmd
            if ("--version" in cmd) CommandOutput("", "", 127) else CommandOutput("", "", 0)
        }
        val s = HerdSession("box", run, {}, backgroundScope, coroutineContext[CoroutineDispatcher]!!, pollIntervalMs = 2_500, clock = { clockMs }, coreEnabled = { true })
        s.start()
        advanceTimeBy(10_000)
        s.stop()
        assertEquals(1, ran.count { "--version" in it })
        s.start()
        advanceTimeBy(10_000)
        s.stop()
        assertEquals(2, ran.count { "--version" in it })
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun `setting on posts a Needs you with the screen in session core`() = runTest {
        val core = Core("working")
        val posted = mutableListOf<Notice>()
        val s = session(core, enabled = true, posted = posted)
        s.start()
        advanceTimeBy(100)
        core.state = "blocked"
        core.kind = "permission"
        repeat(4) {
            clockMs += 2_500
            advanceTimeBy(2_500)
        }
        s.stop()
        val notice = posted.single() as Notice.NeedsYou
        assertEquals(CoreNotices.SESSION, notice.session)
        assertEquals("t1", notice.agent.paneId)
        assertEquals(4, notice.agent.core?.turn)
        assertEquals("Run it?\n❯ 1. Yes\n2. No", notice.paneTail)
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun `answer sends the key while the turn holds and nothing when it moved`() = runTest {
        val core = Core("blocked", kind = "permission", turn = 4)
        val s = session(core, enabled = true)
        assertEquals(HerdAnswerOutcome.Sent, s.answerCore("t1", HerdAnswer.APPROVE, turn = 4, prompt = CoreNotices.fingerprint("Run it?\n❯ 1. Yes\n2. No")))
        assertTrue(core.ran.contains("bash -lc 'hc keys t1 enter'"), core.ran.toString())
        core.ran.clear()
        core.turn = 5
        assertEquals(HerdAnswerOutcome.PromptChanged, s.answerCore("t1", HerdAnswer.DENY, turn = 4, prompt = CoreNotices.fingerprint("Run it?\n❯ 1. Yes\n2. No")))
        assertTrue(core.ran.none { "hc keys" in it }, core.ran.toString())
        // The check re-reads the terminal first.
        assertEquals("bash -lc 'hc get t1 --json'", core.ran.first())
    }

    @Test
    fun `the notice route lets one console of the machine post a core notice`() {
        val a = Host(nickname = "n", hostname = "h", username = "u", port = 22)
        val b = a.copy(nickname = "n2")
        val picked = HerdNoticeRoute.poster(listOf(a, b), b, CoreNotices.SESSION, { it }, { "default" }, { true }, { false })
        assertEquals(a, picked)
    }

    // One button per option on a core Needs you (Ormus, 2026-11-26: "Needs you: full question"; the options 1, 2, 3,
    // not only yes or no), each held to the exact menu the notice showed.

    private val menu = "Bash command\n\n  touch a.txt\n\nDo you want to proceed?\n❯ 1. Yes\n  2. Yes, but only in scratch/\n  3. No, and tell Claude what to do differently (esc)\n\nEsc to cancel"
    private val question = AgentState.NeedsYou(NeedsYouKind.QUESTION)

    private fun info(a: Agent) = CoreNotices.snapshot(listOf(a)).agents.single()

    @Test
    fun `option picks show for a menu of a claude agent with a turn, up to three, never free text`() {
        val ask = HerdApproval.ask(menu)!!
        assertEquals(listOf("1. Yes", "2. Yes, but only in scratch/", "3. No, and tell Claude what to do differently (esc)"), CoreNotices.optionPicks(info(agent(state = permission)), ask))
        val picks = HerdApproval.ask("Which store?\n❯ 1. Files\n  2. Database\n  3. Type something.\n  4. Chat about this")!!
        assertEquals(listOf("1. Files", "2. Database"), CoreNotices.optionPicks(info(agent(state = question)), picks))
        // Four answers do not fit a notice's three buttons.
        assertNull(CoreNotices.optionPicks(info(agent(state = question)), HerdApproval.ask("Pick?\n❯ 1. A\n  2. B\n  3. C\n  4. D")!!))
        // A number toggles a box in a multi-select, and moves on in a set of questions: no buttons.
        assertNull(CoreNotices.optionPicks(info(agent(state = question)), HerdApproval.ask("Which ones?\n❯ 1. [ ] Files\n  2. [ ] Database")!!))
        assertNull(CoreNotices.optionPicks(info(agent(state = question)), HerdApproval.ask("←  ☐ Store  ☐ Size  ✔ Submit  →\n\nWhich store?\n❯ 1. Files\n  2. Database")!!))
        // Not proven there, or nothing to hold the answer to.
        assertNull(CoreNotices.optionPicks(info(agent(state = permission, kind = "codex")), ask))
        assertNull(CoreNotices.optionPicks(info(agent(state = AgentState.NeedsYou(NeedsYouKind.AUTH))), ask))
        assertNull(CoreNotices.optionPicks(info(agent(state = permission, turn = null)), ask))
        assertNull(CoreNotices.optionPicks(info(agent(state = AgentState.Working)), ask))
    }

    @Test
    fun `an option pick goes only while the turn and the menu hold`() {
        val mark = HerdApproval.noticeTail(menu)!!.hashCode()
        val blocked = agent(state = permission, turn = 4)
        assertNull(CoreNotices.guardOption(blocked, turn = 4, screen = menu, mark = mark, option = "2"))
        assertNull(CoreNotices.guardOption(agent(state = question, turn = 4), turn = 4, screen = menu, mark = mark, option = "3"))
        assertEquals(HerdAnswerOutcome.PromptChanged, CoreNotices.guardOption(agent(state = permission, turn = 5), turn = 4, screen = menu, mark = mark, option = "2"))
        assertEquals(HerdAnswerOutcome.PromptChanged, CoreNotices.guardOption(blocked, turn = 4, screen = menu.replace("touch a.txt", "rm -rf a"), mark = mark, option = "2"))
        assertEquals(HerdAnswerOutcome.PromptChanged, CoreNotices.guardOption(blocked, turn = 4, screen = null, mark = mark, option = "2"))
        assertEquals(HerdAnswerOutcome.PromptChanged, CoreNotices.guardOption(blocked, turn = 4, screen = menu, mark = mark, option = "4"))
        assertEquals(HerdAnswerOutcome.Unproven, CoreNotices.guardOption(blocked, turn = 4, screen = menu, mark = null, option = "2"))
        assertEquals(HerdAnswerOutcome.NotBlocked, CoreNotices.guardOption(agent(state = AgentState.Working), turn = 4, screen = menu, mark = mark, option = "2"))
        assertEquals(HerdAnswerOutcome.NotBlocked, CoreNotices.guardOption(agent(state = permission, kind = "codex"), turn = 4, screen = menu, mark = mark, option = "2"))
        assertEquals(HerdAnswerOutcome.NotBlocked, CoreNotices.guardOption(null, turn = 4, screen = menu, mark = mark, option = "2"))
    }

    @Test
    fun `the option key is its number alone, through the login shell`() {
        assertEquals("bash -lc 'hc keys t7 3'", CoreNotices.optionKeysCommand("t7", "3"))
        listOf("0", "10", "a", "enter", "1 2", "").forEach { bad ->
            assertTrue(runCatching { CoreNotices.optionKeysCommand("t7", bad) }.isFailure, bad)
        }
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun `answerCoreOption sends the option's number while the menu holds, and nothing when it moved`() = runTest {
        val core = Core("blocked", kind = "permission", turn = 4, screen = menu)
        val s = session(core, enabled = true)
        val mark = HerdApproval.noticeTail(menu)!!.hashCode()
        assertEquals(HerdAnswerOutcome.Sent, s.answerCoreOption("t1", "2", turn = 4, mark = mark))
        assertTrue(core.ran.contains("bash -lc 'hc keys t1 2'"), core.ran.toString())
        assertEquals("bash -lc 'hc get t1 --json'", core.ran.first())
        core.ran.clear()
        core.screen = menu.replace("touch a.txt", "rm -rf a")
        assertEquals(HerdAnswerOutcome.PromptChanged, s.answerCoreOption("t1", "2", turn = 4, mark = mark))
        assertTrue(core.ran.none { "hc keys" in it }, core.ran.toString())
        assertTrue(s.answerCoreOption("--help", "2", turn = 4, mark = mark) is HerdAnswerOutcome.Failed)
    }

    @Test
    fun `a set of questions whose tab bar the notice text left out is still refused when the button is pressed`() {
        // Long described options fill the notice's room, so the tab bar above the question is not in its text.
        val screen = "←  ☐ Store  ☐ Size  ✔ Submit  →\n\nWhich store?\n" +
            (1..3).joinToString("\n") { n -> (if (n == 1) "❯ " else "  ") + "$n. Option $n\n     a$n\n     b$n\n     c$n" } +
            "\n\nEnter to select · Esc to cancel"
        val mark = HerdApproval.noticeTail(screen)!!.hashCode()
        assertFalse(HerdApproval.noticeTail(screen)!!.contains("Submit"))
        assertEquals(HerdAnswerOutcome.Unproven, CoreNotices.guardOption(agent(state = question), turn = 4, screen = screen, mark = mark, option = "1"))
    }

    @Test
    fun `free text gets no button, its number sends nothing, and a cursor on it means no buttons`() {
        val plan = HerdApproval.ask("Would you like to proceed?\n❯ 1. Yes, and use auto mode\n  2. Yes, manually approve edits\n  3. Tell Claude what to change")!!
        // "Yes, and use auto mode" grants more than this plan: no button (Ormus, 2026-11-26).
        assertEquals(listOf("2. Yes, manually approve edits"), CoreNotices.optionPicks(info(agent(state = permission)), plan))
        val onFree = HerdApproval.ask("Which store?\n  1. Files\n  2. Database\n❯ 3. Type something.")!!
        assertNull(CoreNotices.optionPicks(info(agent(state = question)), onFree))
        val screen = "Which store?\n❯ 1. Files\n  2. Database\n  3. Type something."
        val mark = HerdApproval.noticeTail(screen)!!.hashCode()
        assertEquals(HerdAnswerOutcome.PromptChanged, CoreNotices.guardOption(agent(state = question), turn = 4, screen = screen, mark = mark, option = "3"))
        assertNull(CoreNotices.guardOption(agent(state = question), turn = 4, screen = screen, mark = mark, option = "2"))
    }
}
