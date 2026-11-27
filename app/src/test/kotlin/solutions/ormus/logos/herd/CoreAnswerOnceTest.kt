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
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.JsonPrimitive
import org.connectbot.transport.CommandOutput
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * One answer per turn (Ormus, 2026-11-26): two quick presses on a core Needs you must send one key, not two. The
 * second would land on the agent's next prompt. Synthetic terminal, one agent `t1`.
 */
class CoreAnswerOnceTest {
    private val menu = "Bash command\n\n  touch a.txt\n\nDo you want to proceed?\n❯ 1. Yes\n  2. Yes, just this once\n  3. No"
    private val mark get() = HerdApproval.noticeTail(menu)!!.hashCode()

    // A scripted herdr-core host: t1 blocked on [screen] in [turn]. Safe to call from several threads.
    private class FakeCore(@Volatile var screen: String, @Volatile var turn: Int = 4, @Volatile var state: String = "blocked") {
        val ran = CopyOnWriteArrayList<String>()

        // Runs inside every `hc get`, before it answers.
        @Volatile var onGet: () -> Unit = {}

        val keys: Int get() = ran.count { "hc keys" in it }

        fun run(command: String): CommandOutput? {
            ran += command
            return when {
                "--version" in command -> CommandOutput("herdr-core 0.1.0\n", "", 0)

                "hc ls" in command -> CommandOutput(
                    """{"terminals":[{"address":"t1","agent":"claude-code","state":"live","status":"$state","turn":$turn,"where":"alpha · ONE / main"}]}""",
                    "",
                    0,
                )

                "hc get" in command -> {
                    onGet()
                    CommandOutput(
                        """{"address":"t1","state":"live","status":{"app":"claude-code","state":"$state","kind":"permission"},"turn":$turn,"screen":${JsonPrimitive(screen)}}""",
                        "",
                        0,
                    )
                }

                else -> CommandOutput("", "", 0)
            }
        }
    }

    private fun session(host: FakeCore, clock: () -> Long = { 0L }) = HerdSession(
        hostName = "box",
        runner = host::run,
        sendKeys = {},
        scope = CoroutineScope(Dispatchers.Unconfined),
        io = Dispatchers.Unconfined,
        clock = clock,
        coreEnabled = { true },
    )

    @Test
    fun `a second press of the same option sends no second key`() = runBlocking {
        val host = FakeCore(menu)
        val s = session(host)
        assertEquals(HerdAnswerOutcome.Sent, s.answerCoreOption("t1", "2", turn = 4, mark = mark))
        val second = s.answerCoreOption("t1", "2", turn = 4, mark = mark)
        assertTrue(second !is HerdAnswerOutcome.Sent, second.toString())
        assertEquals(HerdAnswerOutcome.AlreadyAnswered, second)
        assertEquals(1, host.keys, host.ran.toString())
    }

    @Test
    fun `a press on another option of the same menu is the second press too`() = runBlocking {
        val host = FakeCore(menu)
        val s = session(host)
        assertEquals(HerdAnswerOutcome.Sent, s.answerCoreOption("t1", "1", turn = 4, mark = mark))
        s.answerCoreOption("t1", "3", turn = 4, mark = mark)
        assertEquals(1, host.keys, host.ran.toString())
    }

    @Test
    fun `Approve then Deny on the same permission prompt sends one key`() = runBlocking {
        val screen = "Run it?\n❯ 1. Yes\n2. No"
        val host = FakeCore(screen)
        val s = session(host)
        val prompt = CoreNotices.fingerprint(screen)
        assertEquals(HerdAnswerOutcome.Sent, s.answerCore("t1", HerdAnswer.APPROVE, turn = 4, prompt = prompt))
        s.answerCore("t1", HerdAnswer.DENY, turn = 4, prompt = prompt)
        assertEquals(1, host.keys, host.ran.toString())
    }

    @Test
    fun `two presses at once send one key`() = runBlocking {
        val host = FakeCore(menu)
        // Both presses read the terminal before either has sent: the race of a double tap.
        val both = CountDownLatch(2)
        host.onGet = {
            both.countDown()
            both.await(500, TimeUnit.MILLISECONDS)
        }
        val s = session(host)
        val outcomes = (1..2).map { async(Dispatchers.Default) { s.answerCoreOption("t1", "2", turn = 4, mark = mark) } }.awaitAll()
        assertEquals(1, outcomes.count { it == HerdAnswerOutcome.Sent }, outcomes.toString())
        assertEquals(1, host.keys, host.ran.toString())
    }

    @Test
    fun `a press that finds another screen forgets the answer, so the old question asked again is answered`() = runBlocking {
        val host = FakeCore(menu)
        val s = session(host)
        assertEquals(HerdAnswerOutcome.Sent, s.answerCoreOption("t1", "2", turn = 4, mark = mark))
        // The agent moved on to another question: a press of the old notice sees it, and says so.
        host.screen = menu.replace("touch a.txt", "rm -rf a")
        assertEquals(HerdAnswerOutcome.PromptChanged, s.answerCoreOption("t1", "2", turn = 4, mark = mark))
        // The same question asked again, later in the turn, is a new block with its own notice.
        host.screen = menu
        assertEquals(HerdAnswerOutcome.Sent, s.answerCoreOption("t1", "2", turn = 4, mark = mark))
        assertEquals(2, host.keys, host.ran.toString())
    }

    @Test
    fun `the answered turn is remembered per terminal`() = runBlocking {
        val host = FakeCore(menu)
        val s = session(host)
        assertEquals(HerdAnswerOutcome.Sent, s.answerCoreOption("t1", "2", turn = 4, mark = mark))
        // A later turn is a new question.
        host.turn = 5
        assertEquals(HerdAnswerOutcome.Sent, s.answerCoreOption("t1", "2", turn = 5, mark = mark))
        assertEquals(2, host.keys, host.ran.toString())
    }

    @Test
    fun `the memory ends, so the same question asked again later is answered`() = runBlocking {
        val host = FakeCore(menu)
        var now = 0L
        val s = session(host) { now }
        assertEquals(HerdAnswerOutcome.Sent, s.answerCoreOption("t1", "2", turn = 4, mark = mark))
        now += CoreAnswerOnce.MEMORY_MS
        assertEquals(HerdAnswerOutcome.Sent, s.answerCoreOption("t1", "2", turn = 4, mark = mark))
        assertEquals(2, host.keys, host.ran.toString())
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun `a terminal the poll sees not blocked forgets the answer, so the same question asked again is answered`() = runTest {
        val host = FakeCore(menu)
        val s = HerdSession("box", host::run, {}, backgroundScope, coroutineContext[CoroutineDispatcher]!!, pollIntervalMs = 2_500, coreEnabled = { true })
        s.start()
        advanceTimeBy(100)
        assertEquals(HerdAnswerOutcome.Sent, s.answerCoreOption("t1", "2", turn = 4, mark = mark))
        // The agent moves on (the poll sees it work) and, within the memory's 20 s, asks the very same question again.
        host.state = "working"
        advanceTimeBy(3_000)
        host.state = "blocked"
        assertEquals(HerdAnswerOutcome.Sent, s.answerCoreOption("t1", "2", turn = 4, mark = mark))
        s.stop()
        assertEquals(2, host.keys, host.ran.toString())
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun `the poll forgets only under the terminal's lock, not while a press holds it`() = runTest {
        val host = FakeCore(menu)
        val answers = CoreAnswerOnce()
        val s = HerdSession("box", host::run, {}, backgroundScope, coroutineContext[CoroutineDispatcher]!!, pollIntervalMs = 2_500, coreEnabled = { true }, coreAnswers = answers)
        val key = CoreAnswerOnce.key("box", "t1")
        answers.remember(key, 4, 7, now = System.currentTimeMillis())
        val held = kotlinx.coroutines.CompletableDeferred<Unit>()
        val holder = backgroundScope.launch { answers.alone(key) { held.await() } }
        advanceTimeBy(1)
        host.state = "working"
        s.start()
        advanceTimeBy(3_000)
        // A press is in its read, check and key: the poll waits for it.
        assertTrue(answers.answered(key, 4, 7, System.currentTimeMillis()))
        held.complete(Unit)
        holder.join()
        advanceTimeBy(3_000)
        assertTrue(!answers.answered(key, 4, 7, System.currentTimeMillis()))
        s.stop()
    }

    @Test
    fun `a press remembers the block time it carried, and none when it carried none`() = runBlocking {
        val host = FakeCore(menu)
        val answers = CoreAnswerOnce()
        val s = HerdSession("box", host::run, {}, CoroutineScope(Dispatchers.Unconfined), Dispatchers.Unconfined, coreEnabled = { true }, coreAnswers = answers)
        val key = CoreAnswerOnce.key("box", "t1")
        assertEquals(HerdAnswerOutcome.Sent, s.answerCoreOption("t1", "2", turn = 4, mark = mark, since = 100_000L))
        assertEquals(100_000L, answers.answeredSince(key))
        answers.forget(key)
        assertEquals(HerdAnswerOutcome.Sent, s.answerCoreOption("t1", "2", turn = 4, mark = mark))
        assertEquals(null, answers.answeredSince(key))
        assertTrue(answers.answeredAt(key) != null)
    }

    @Test
    fun `without a block time a duplicate within the slack of the press is the same block`() {
        val answers = CoreAnswerOnce()
        answers.remember("k", 4, 9, now = 50_000L)
        assertTrue(answers.sameBlock("k", since = 51_000L, slackMs = 2_000L))
        assertTrue(!answers.sameBlock("k", since = 60_000L, slackMs = 2_000L))
        answers.remember("k", 4, 9, now = 50_000L, since = 40_000L)
        assertTrue(answers.sameBlock("k", since = 40_000L, slackMs = 2_000L))
        assertTrue(!answers.sameBlock("k", since = 41_000L, slackMs = 2_000L))
    }
}
