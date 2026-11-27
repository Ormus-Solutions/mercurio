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

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * No button grants a standing permission (Ormus, 2026-11-26, asked whether to keep the buttons for "Yes, and don't
 * ask again" and its kind: "Remove them"). A button answers this one action; an option that grants more stays in the
 * notice's text, and he picks it in the terminal. Real screens of Claude Code (`herdr/collie`).
 */
class GrantButtonsTest {
    private fun collie(name: String): String = checkNotNull(javaClass.getResourceAsStream("/herdr/collie/$name.txt")).readBytes().decodeToString()

    private fun info(kind: NeedsYouKind) = CoreNotices.snapshot(
        listOf(Agent(address = "t1", engine = AgentEngine.CORE, machine = "box", space = "alpha · ONE", tab = "main", kind = "claude-code", state = AgentState.NeedsYou(kind), turn = 4, parent = null)),
    ).agents.single()

    private fun picks(fixture: String, kind: NeedsYouKind = NeedsYouKind.PERMISSION): List<String> {
        val ask = assertNotNull(HerdApproval.ask(collie(fixture)), fixture)
        return CoreNotices.optionPicks(info(kind), ask).orEmpty()
    }

    @Test
    fun `a permission menu's standing grant gets no button`() {
        val bash = picks("claude--permission-bash")
        assertTrue(bash.none { "ask again" in it }, bash.toString())
        assertEquals(listOf("1. Yes", "3. No"), bash)
    }

    @Test
    fun `allow all edits during this session gets no button`() {
        val edit = picks("claude--permission-edit")
        assertTrue(edit.none { "this session" in it }, edit.toString())
        assertEquals(listOf("1. Yes", "3. No"), edit)
    }

    @Test
    fun `a plan's auto mode gets no button, its one-time approval does`() {
        val plan = picks("claude--plan-approval")
        assertTrue(plan.none { "auto mode" in it }, plan.toString())
        assertTrue(plan.any { it.startsWith("2. Yes, manually approve edits") }, plan.toString())
    }

    @Test
    fun `a question's own options are all still buttons`() {
        assertEquals(listOf("1. Red", "2. Green", "3. Blue"), picks("claude--select-menu", NeedsYouKind.QUESTION))
    }

    @Test
    fun `the grant's number sends nothing when an old notice presses it`() {
        val screen = collie("claude--permission-bash")
        val mark = checkNotNull(HerdApproval.noticeTail(screen)).hashCode()
        val blocked = Agent(address = "t1", engine = AgentEngine.CORE, machine = "box", space = "alpha · ONE", tab = "main", kind = "claude-code", state = AgentState.NeedsYou(NeedsYouKind.PERMISSION), turn = 4, parent = null)
        // A press of an older notice on a grant's number: not a moved prompt, nothing proves what it would pick.
        assertEquals(HerdAnswerOutcome.Unproven, CoreNotices.guardOption(blocked, turn = 4, screen = screen, mark = mark, option = "2"))
        assertEquals(null, CoreNotices.guardOption(blocked, turn = 4, screen = screen, mark = mark, option = "3"))
    }

    private fun permission(grant: String) = HerdApproval.ask("Do you want to proceed?\n❯ 1. Yes\n  2. $grant\n  3. No")!!

    private fun assertNoButtonFor(grant: String) {
        assertEquals(listOf("1. Yes", "3. No"), CoreNotices.optionPicks(info(NeedsYouKind.PERMISSION), permission(grant)), grant)
    }

    @Test
    fun `auto-accept edits gets no button`() = assertNoButtonFor("Yes, auto-accept edits")

    @Test
    fun `clear context and auto-accept edits gets no button`() = assertNoButtonFor("Yes, clear context and auto-accept edits")

    @Test
    fun `bypass permissions gets no button`() = assertNoButtonFor("Yes, bypass permissions")

    @Test
    fun `for the rest of the session gets no button`() = assertNoButtonFor("Yes, for the rest of the session")

    @Test
    fun `don't ask me again gets no button`() = assertNoButtonFor("Yes, and don't ask me again")

    @Test
    fun `Yes, always gets no button`() = assertNoButtonFor("Yes, always")

    @Test
    fun `I trust this folder gets no button`() = assertNoButtonFor("Yes, I trust this folder")

    @Test
    fun `a question's ordinary answers are never taken for grants`() {
        val scope = HerdApproval.ask("Where should the change go?\n❯ 1. Continue in this session\n  2. Use tabs from now on\n  3. Always ask first")!!
        assertEquals(listOf("1. Continue in this session", "2. Use tabs from now on", "3. Always ask first"), CoreNotices.optionPicks(info(NeedsYouKind.QUESTION), scope))
        // Four options never shrink to three buttons that look complete.
        val four = HerdApproval.ask("Where?\n❯ 1. Continue in this session\n  2. Use tabs from now on\n  3. Start fresh\n  4. Elsewhere")!!
        assertNull(CoreNotices.optionPicks(info(NeedsYouKind.QUESTION), four))
    }

    @Test
    fun `a plan that arrives as a question still loses its auto mode option`() {
        val plan = HerdApproval.ask("Would you like to proceed?\n❯ 1. Yes, and use auto mode\n  2. Yes, manually approve edits\n  3. Tell Claude what to change")!!
        assertEquals(listOf("2. Yes, manually approve edits"), CoreNotices.optionPicks(info(NeedsYouKind.QUESTION), plan))
    }
}
