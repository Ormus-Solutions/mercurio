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

package solutions.ormus.logos.push

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withTimeoutOrNull
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import solutions.ormus.logos.herd.CoreRead
import solutions.ormus.logos.herd.CoreSource
import solutions.ormus.logos.herd.HerdrSessionSnapshot

@OptIn(ExperimentalCoroutinesApi::class)
class PushSyncGateTest {
    private val snapshot = MutableStateFlow<HerdrSessionSnapshot?>(null)
    private val core = MutableStateFlow<CoreRead?>(null)
    private val agents = CoreRead(CoreSource.Result.Agents(emptyList()), 1L)

    private suspend fun answeredWithin(ms: Long): Boolean = withTimeoutOrNull(ms) {
        PushSyncGate.waitForHerdr(snapshot, core)
        true
    } == true

    @Test
    fun theTuiSnapshotAloneOpensTheGate() = runTest {
        snapshot.value = HerdrSessionSnapshot()
        assertTrue(answeredWithin(1_000))
    }

    @Test
    fun aHerdrCoreReadAloneOpensTheGate() = runTest {
        // On a herdr-core host the TUI snapshot never arrives: the core read is the only answer.
        core.value = agents
        assertTrue(answeredWithin(1_000))
    }

    @Test
    fun noAnswerKeepsTheGateShutHoweverLongItWaits() = runTest {
        assertFalse(answeredWithin(24 * 3_600_000L))
    }

    @Test
    fun aCoreReadThatComesLateStillOpensTheGate() = runTest {
        // A setting turned on later, or a core that came up late: no time limit ends the wait.
        var opened = false
        val job = launch {
            PushSyncGate.waitForHerdr(snapshot, core)
            opened = true
        }
        advanceTimeBy(3_600_000L)
        assertFalse(opened)
        core.value = agents
        job.join()
        assertTrue(opened)
    }

    @Test
    fun onlyACoreReadOfAgentsCountsAsAnAnswer() = runTest {
        for (read in listOf(null, CoreRead(CoreSource.Result.Off, 1L), CoreRead(CoreSource.Result.Unavailable("no core"), 1L))) {
            core.value = read
            assertFalse(answeredWithin(1_000))
        }
        core.value = CoreRead(CoreSource.Result.Agents(emptyList()), 1L)
        assertTrue(answeredWithin(1_000))
    }

    @Test
    fun aNewRunForTheSameKeyEndsTheOldOne_andStopEndsTheRunning() = runTest {
        val runs = PushSyncRuns()
        val first = CompletableDeferred<Unit>()
        val second = CompletableDeferred<Unit>()
        runs.start("host", this) { first.await() }
        val old = checkNotNull(runs.job("host"))
        runs.start("host", this) { second.await() }
        advanceTimeBy(1)
        assertTrue(old.isCancelled)
        assertTrue(runs.job("host")?.isActive == true)
        runs.stop("host")
        assertEquals(null, runs.job("host"))
        first.complete(Unit)
        second.complete(Unit)
    }

    @Test
    fun stopCancelsTheRunAndAFinishedRunIsForgotten() = runTest {
        val runs = PushSyncRuns()
        runs.start("a", this) { kotlinx.coroutines.awaitCancellation() }
        val ended: Job = checkNotNull(runs.job("a"))
        runs.stop("a")
        assertTrue(ended.isCancelled)
        runs.start("b", this) { }
        advanceTimeBy(1)
        assertEquals(null, runs.job("b"))
    }

    @Test
    fun aKeyForgottenForGood_refusesALaterStart_butAStoppedOneMayStartAgain() = runTest {
        val runs = PushSyncRuns()
        runs.start("closed", this) { kotlinx.coroutines.awaitCancellation() }
        runs.stop("closed")
        runs.start("closed", this) { kotlinx.coroutines.awaitCancellation() } // the same bridge connects again
        assertTrue(runs.job("closed")?.isActive == true)
        runs.stop("closed")

        runs.start("removed", this) { kotlinx.coroutines.awaitCancellation() }
        runs.forget("removed")
        assertEquals(null, runs.job("removed"))
        runs.start("removed", this) { kotlinx.coroutines.awaitCancellation() } // a late start for a bridge that is gone
        assertEquals(null, runs.job("removed"))
    }
}
