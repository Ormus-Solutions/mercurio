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

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.merge
import kotlinx.coroutines.launch
import solutions.ormus.logos.herd.CoreRead
import solutions.ormus.logos.herd.CoreSource
import solutions.ormus.logos.herd.HerdrSessionSnapshot
import java.util.Collections
import java.util.WeakHashMap

/**
 * When the phone may write its push address into a host: once Herdr answers there. A host without Herdr
 * never pushes, so it gets no file. Herdr answers by either way: the TUI's session snapshot, or a
 * herdr-core read. A host with only herdr-core never gets the first, so waiting for it alone left that
 * host without an address.
 */
object PushSyncGate {
    /**
     * Suspends until Herdr has answered, by its TUI [snapshot] or a herdr-core [coreRead]. No time limit: a core read
     * that comes late, or one that starts when the herdr-core setting is turned on, still counts. The caller ends the
     * wait by cancelling it when the connection ends ([PushSyncRuns]).
     */
    suspend fun waitForHerdr(snapshot: Flow<HerdrSessionSnapshot?>, coreRead: Flow<CoreRead?>) {
        merge(snapshot.map { it != null }, coreRead.map(::coreAnswered)).first { it }
    }

    /** A core read that found the host's terminals (even none) is an answer; off, unavailable and no read yet are not. */
    fun coreAnswered(read: CoreRead?): Boolean = read?.result is CoreSource.Result.Agents
}

/** The push-address sync running for each connection, by key: a new one ends the old, and so does [stop]. */
class PushSyncRuns {
    private val jobs = HashMap<Any, Job>()

    // Keys that are gone for good (a bridge removed): a start for one is refused. Weak, so it holds nothing alive.
    private val gone: MutableSet<Any> = Collections.newSetFromMap(WeakHashMap())

    fun start(key: Any, scope: CoroutineScope, block: suspend () -> Unit) {
        synchronized(jobs) {
            if (key in gone) return
            jobs.remove(key)?.cancel()
            val job = scope.launch { block() }
            jobs[key] = job
            job.invokeOnCompletion { synchronized(jobs) { if (jobs[key] === job) jobs.remove(key) } }
        }
    }

    fun stop(key: Any) {
        synchronized(jobs) { jobs.remove(key)?.cancel() }
    }

    /** [key] is gone for good: end its run, and refuse a start that comes late (a list of bridges taken before it was removed). */
    fun forget(key: Any) {
        synchronized(jobs) {
            gone.add(key)
            jobs.remove(key)?.cancel()
        }
    }

    internal fun job(key: Any): Job? = synchronized(jobs) { jobs[key] }
}
