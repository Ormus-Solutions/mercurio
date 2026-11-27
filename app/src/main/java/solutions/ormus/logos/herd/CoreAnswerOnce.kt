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

import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.util.concurrent.ConcurrentHashMap

/**
 * One answer per block on a core terminal (Ormus, 2026-11-26). Answering is two commands, `hc get` to check and
 * `hc keys` to send, and a notice keeps its buttons until the outcome: two quick presses could both pass the check
 * and send two keys, and the second would land on the agent's next prompt. This holds one lock per terminal around
 * read, check and key, and remembers the block that was answered, so a second press of it is refused.
 *
 * A block is the terminal's turn and what its screen shows ([HerdApproval.noticeTail]). The memory ends when a
 * press finds the terminal no longer blocked or showing something else, when the poll sees it not blocked, when a
 * new "Needs you" is posted for it (the same question asked again in one turn is a new block with its own
 * notice), and after [MEMORY_MS] at the latest.
 *
 * One instance for the whole process, shared by every session of a host, so a press answered through a throwaway
 * login meets the one answered through a terminal's own session.
 */
class CoreAnswerOnce {
    private class Done(val turn: Int, val screen: Int, val at: Long, val since: Long?)

    private val locks = ConcurrentHashMap<String, Mutex>()
    private val done = ConcurrentHashMap<String, Done>()

    /**
     * Run [answer] for [key] (the host and the terminal address) alone: no other press of that terminal reads or
     * sends while it runs.
     */
    suspend fun <T> alone(key: String, answer: suspend () -> T): T = locks.getOrPut(key) { Mutex() }.withLock { answer() }

    /** Whether the block of [turn] and [screen] on [key] was answered less than [MEMORY_MS] before [now]. */
    fun answered(key: String, turn: Int, screen: Int?, now: Long): Boolean {
        val last = done[key] ?: return false
        return screen != null && last.turn == turn && last.screen == screen && now - last.at in 0 until MEMORY_MS
    }

    /** The host time the block answered last on [key] began (carried by the press), or null when the press carried none. */
    fun answeredSince(key: String): Long? = done[key]?.since

    /** When the block last answered on [key] was answered (phone clock), or null when none is remembered. */
    fun answeredAt(key: String): Long? = done[key]?.at

    /**
     * Whether a push whose block began at [since] (host time) is the block answered last on [key]: by the block time the
     * press carried, none later; with none carried (an older notice, an app press) by the press time and [slackMs].
     */
    fun sameBlock(key: String, since: Long, slackMs: Long): Boolean {
        val last = done[key] ?: return false
        return last.since?.let { since <= it } ?: (since <= last.at + slackMs)
    }

    /** A key went to the block of [turn] and [screen] on [key]; [since] is the host time that block began, when the press knew it. */
    fun remember(key: String, turn: Int, screen: Int?, now: Long, since: Long? = null) {
        if (screen == null) done.remove(key) else done[key] = Done(turn, screen, now, since)
    }

    /** The terminal is no longer blocked on what was answered: the next block is a new one. */
    fun forget(key: String) {
        done.remove(key)
    }

    companion object {
        /** The one instance of the process: sessions, the offline answer and the notifier (which clears it) share it. */
        val shared = CoreAnswerOnce()

        /** The key of a terminal: its host's name and its address. */
        fun key(hostName: String, address: String) = "$hostName/$address"

        /**
         * How long an answered block is refused a second press: a double tap, not a later question that happens to
         * read the same.
         */
        const val MEMORY_MS = 20_000L
    }
}
