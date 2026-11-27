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

import android.app.NotificationManager
import android.content.Context
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runTest
import org.connectbot.data.HostRepository
import org.connectbot.data.entity.Host
import org.connectbot.service.ConnectionNotifier
import org.connectbot.usage.UsageActions
import org.connectbot.usage.UsageTracker
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.mockito.kotlin.any
import org.mockito.kotlin.doReturn
import org.mockito.kotlin.mock
import org.mockito.kotlin.verify
import solutions.ormus.logos.herd.HerdrAgentStatus

/** A herdr-core terminal whose block was answered elsewhere takes its "Needs you" down; nothing else does. */
@RunWith(AndroidJUnit4::class)
class HerdPushClearedTest {
    private val context = ApplicationProvider.getApplicationContext<Context>()
    private val manager = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
    private val sun = Host(id = 7, nickname = "Sun", hostname = "100.100.1.1", postLogin = "herdr")
    private val hosts = mock<HostRepository> { onBlocking { getSshHosts() } doReturn listOf(sun) }
    private val usage = mock<UsageTracker>()
    private val tail = mock<HerdPushTail> { onBlocking { read(any(), any(), any()) } doReturn HerdPushTail.Read.Missed }
    private val scope = CoroutineScope(UnconfinedTestDispatcher())
    private val notices = HerdPushNotices(hosts, ConnectionNotifier(), usage, tail, scope) { 10_000L }

    // Pushes of the last minute: an old push posts no Needs you (see HerdPushAlert.isStale), so the times are the clock's.
    private val base = System.currentTimeMillis() / 1000 - 60

    private fun core(state: String, address: String = "t1", ts: Long = base, host: String = "Sun", session: String = "@core", tsMs: Long? = null): ByteArray {
        val kind = if (state == "blocked") "\"permission\"" else "null"
        return (
            """{"v":1,"event":"pane.agent_status_changed","state":"$state","host":"$host","session":"$session","pane_id":"$address",""" +
                """"agent":"claude-code","kind":$kind,"turn":1,"workspace":"alpha","tab":"build","ts":$ts${tsMs?.let { ""","ts_ms":$it""" } ?: ""}}"""
            ).toByteArray()
    }

    private fun showing() = manager.activeNotifications.map { it.tag }

    @Test
    fun cleared_takesDownTheNeedsYouOfThatTerminalOnly() = runTest {
        notices.post(context, core("blocked", "t1", ts = base))
        notices.post(context, core("blocked", "t2", ts = base))
        assertEquals(2, manager.activeNotifications.size)

        assertTrue(notices.post(context, core("cleared", "t1", ts = base + 5)))

        assertEquals(listOf("herd:@100.100.1.1:22:@core/t2"), showing())
        verify(usage).log(UsageActions.PUSH_CLEARED)
    }

    @Test
    fun cleared_leavesTheNoticeOfALaterBlock_whenTheClearingArrivesLate() = runTest {
        // The terminal blocked again 100 s on, after the clearing's second (50 s on): the clearing is about the old block.
        notices.post(context, core("blocked", "t1", ts = base + 100))

        assertTrue(notices.post(context, core("cleared", "t1", ts = base + 50)))

        assertEquals(1, manager.activeNotifications.size)
    }

    @Test
    fun cleared_withoutMilliseconds_takesDownTheBlockOfThatSecond() = runTest {
        // Whole seconds cannot order the two: an older watcher's push is taken down, the safe side for a stale notice.
        notices.post(context, core("blocked", "t1", ts = base + 50))
        assertTrue(notices.post(context, core("cleared", "t1", ts = base + 50)))
        assertTrue(manager.activeNotifications.isEmpty())
    }

    @Test
    fun cleared_withMilliseconds_takesDownTheEarlierBlockOfTheSameSecond() = runTest {
        val sec = base + 50
        notices.post(context, core("blocked", "t1", ts = sec, tsMs = sec * 1000 + 10))
        assertTrue(notices.post(context, core("cleared", "t1", ts = sec, tsMs = sec * 1000 + 20)))
        assertTrue(manager.activeNotifications.isEmpty())
    }

    @Test
    fun cleared_withMilliseconds_leavesALaterBlockOfTheSameSecond_whenTheClearingArrivesLate() = runTest {
        val sec = base + 50
        // The block after the answer was pushed first and the clearing before it arrives after it.
        notices.post(context, core("blocked", "t1", ts = sec, tsMs = sec * 1000 + 30))
        assertTrue(notices.post(context, core("cleared", "t1", ts = sec, tsMs = sec * 1000 + 20)))
        assertEquals(1, manager.activeNotifications.size)
    }

    @Test
    fun cleared_withNothingShowing_isHarmless() = runTest {
        assertTrue(notices.post(context, core("cleared", "t1")))
        assertTrue(manager.activeNotifications.isEmpty())
    }

    @Test
    fun cleared_fromAHostThePhoneDoesNotKnow_isIgnored() = runTest {
        notices.post(context, core("blocked", "t1"))
        assertFalse(notices.post(context, core("cleared", "t1", host = "Nowhere")))
        assertEquals(1, manager.activeNotifications.size)
        verify(usage).log(UsageActions.PUSH_IGNORED)
    }

    @Test
    fun cleared_ofATuiPane_isIgnored_theWatcherSendsNoneForThem() = runTest {
        notices.post(context, core("blocked", "t1"))
        assertFalse(notices.post(context, core("cleared", "t1", session = "default")))
        assertEquals(1, manager.activeNotifications.size)
    }

    @Test
    fun cleared_parsesAsAClearing_andOldPhonesWouldReadItAsUnknown() {
        val alert = checkNotNull(HerdPushAlert.parse(core("cleared")))
        assertTrue(alert.cleared)
        assertEquals(HerdrAgentStatus.UNKNOWN, alert.state)
        assertNull(alert.notice())
        assertFalse(checkNotNull(HerdPushAlert.parse(core("blocked"))).cleared)
        assertFalse(checkNotNull(HerdPushAlert.parse(core("somethingelse"))).cleared)
    }

    @Test
    fun aBlockedPushNoNewerThanTheClearing_isALateRetryAfterTheAnswer_andIsIgnored() = runTest {
        notices.post(context, core("blocked", "t1", ts = base))
        notices.post(context, core("cleared", "t1", ts = base + 5))

        assertFalse(notices.post(context, core("blocked", "t1", ts = base + 1)))
        assertTrue(manager.activeNotifications.isEmpty())

        // A block after the answer is a new one.
        assertTrue(notices.post(context, core("blocked", "t1", ts = base + 6)))
        assertEquals(1, manager.activeNotifications.size)
        verify(usage).log(UsageActions.PUSH_IGNORED)
    }

    @Test
    fun aBlockInTheSameSecondAsTheClearing_withoutMilliseconds_isNeverLost() = runTest {
        // Whole seconds cannot order two events of one second: the safe side is to ring.
        notices.post(context, core("cleared", "t1", ts = base + 5))
        assertTrue(notices.post(context, core("blocked", "t1", ts = base + 5)))
        assertEquals(1, manager.activeNotifications.size)
    }

    @Test
    fun aBlockAfterTheClearingInTheSameSecond_withMilliseconds_rings() = runTest {
        notices.post(context, core("cleared", "t1", ts = base + 5, tsMs = (base + 5) * 1000 + 100))
        assertTrue(notices.post(context, core("blocked", "t1", ts = base + 5, tsMs = (base + 5) * 1000 + 101)))
        assertEquals(1, manager.activeNotifications.size)
    }

    @Test
    fun aBlockBeforeTheClearingInTheSameSecond_withMilliseconds_isALateRetry() = runTest {
        notices.post(context, core("cleared", "t1", ts = base + 5, tsMs = (base + 5) * 1000 + 100))
        assertFalse(notices.post(context, core("blocked", "t1", ts = base + 5, tsMs = (base + 5) * 1000 + 99)))
        assertFalse(notices.post(context, core("blocked", "t1", ts = base + 5, tsMs = (base + 5) * 1000 + 100)))
        assertTrue(manager.activeNotifications.isEmpty())
    }

    @Test
    fun aClearingWithoutMilliseconds_andABlockWithThem_compareInWholeSeconds_strictly() = runTest {
        notices.post(context, core("cleared", "t1", ts = base + 5))
        assertTrue(notices.post(context, core("blocked", "t1", ts = base + 5, tsMs = (base + 5) * 1000 + 1)))
        manager.cancelAll()
        assertFalse(notices.post(context, core("blocked", "t1", ts = base + 4, tsMs = (base + 4) * 1000 + 999)))
    }

    @Test
    fun aClearingOfOnePane_holdsBackNoOtherPane() = runTest {
        notices.post(context, core("cleared", "t1", ts = base + 5))
        assertTrue(notices.post(context, core("blocked", "t2", ts = base + 1)))
        assertEquals(listOf("herd:@100.100.1.1:22:@core/t2"), showing())
    }

    @Test
    fun anOlderClearingThatArrivesLate_doesNotLowerWhatTheNewerOneSet() = runTest {
        notices.post(context, core("cleared", "t1", ts = base + 9))
        notices.post(context, core("cleared", "t1", ts = base + 2))
        assertFalse(notices.post(context, core("blocked", "t1", ts = base + 8)))
        assertTrue(manager.activeNotifications.isEmpty())
    }
}
