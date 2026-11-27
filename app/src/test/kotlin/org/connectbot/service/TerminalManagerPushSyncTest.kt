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

package org.connectbot.service

import androidx.test.ext.junit.runners.AndroidJUnit4
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import org.connectbot.data.entity.Host
import org.connectbot.di.CoroutineDispatchers
import org.connectbot.transport.SSH
import org.connectbot.usage.UsageActions
import org.connectbot.usage.UsageTracker
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test
import org.junit.runner.RunWith
import org.mockito.kotlin.any
import org.mockito.kotlin.doReturn
import org.mockito.kotlin.mock
import org.mockito.kotlin.timeout
import org.mockito.kotlin.verify
import solutions.ormus.logos.herd.CoreRead
import solutions.ormus.logos.herd.CoreSource
import solutions.ormus.logos.herd.HerdSession
import solutions.ormus.logos.herd.HerdrSessionSnapshot
import solutions.ormus.logos.push.PushEndpoints

/** The seam: what [TerminalManager] hands the push-address sync, and when it ends it. */
@RunWith(AndroidJUnit4::class)
class TerminalManagerPushSyncTest {
    private val snapshot = MutableStateFlow<HerdrSessionSnapshot?>(null)
    private val coreRead = MutableStateFlow<CoreRead?>(null)
    private val herd = mock<HerdSession> {
        on { snapshot } doReturn snapshot
        on { coreRead } doReturn coreRead
    }
    private val ssh = mock<SSH> { on { isConnected() } doReturn true }
    private val bridge = mock<TerminalBridge> {
        on { herd } doReturn herd
        on { host } doReturn Host(id = 7, nickname = "Sun", hostname = "100.100.1.1")
        on { transport } doReturn ssh
    }
    private val endpoints = mock<PushEndpoints> { on { endpoint } doReturn MutableStateFlow("http://push.example/upAbc") }
    private val usage = mock<UsageTracker>()
    private val manager = TerminalManager().also {
        val dispatcher = UnconfinedTestDispatcher()
        it.dispatchers = CoroutineDispatchers(default = dispatcher, io = dispatcher, main = dispatcher)
        it.pushEndpoints = endpoints
        it.usageTracker = usage
        it.connectionNotifier = mock()
    }

    private fun open() = manager.onSessionOpened(bridge)

    @Test
    fun anOpenedSession_waitsForHerdrCoreToAnswer_thenWritesTheAddress() {
        whenSynced(true)
        open()
        assertNotNull(manager.pushSyncs.job(bridge))
        verifyNoSync()

        coreRead.value = CoreRead(CoreSource.Result.Agents(emptyList()), 1L)

        verify(endpoints, timeout(5_000)).syncTo(any(), any())
        verify(usage, timeout(5_000)).log(UsageActions.PUSH_HOST_SYNCED)
    }

    @Test
    fun aClosedSession_endsItsWait() {
        open()
        val run = checkNotNull(manager.pushSyncs.job(bridge))

        manager.onSessionClosed(bridge, DisconnectReason.USER_REQUESTED)

        assertNull(manager.pushSyncs.job(bridge))
        org.junit.Assert.assertTrue(run.isCancelled)
    }

    @Test
    fun aRemovedBridge_endsAWaitThatStartedAfterItsSessionClosed() {
        manager.onSessionClosed(bridge, DisconnectReason.USER_REQUESTED)
        open() // what the endpoint-change collector does for a bridge it still lists
        assertNotNull(manager.pushSyncs.job(bridge))

        manager.onDisconnected(bridge)

        assertNull(manager.pushSyncs.job(bridge))
    }

    @Test
    fun aBridgeAlreadyRemoved_getsNoWaitFromTheEndpointChangeCollector() {
        // The collector lists the bridges, then starts runs: one removed in between must not get an endless wait.
        manager.onDisconnected(bridge)
        open()
        assertNull(manager.pushSyncs.job(bridge))
    }

    private fun whenSynced(result: Boolean) {
        org.mockito.kotlin.whenever(endpoints.syncTo(any(), any())).thenReturn(result)
    }

    private fun verifyNoSync() = verify(endpoints, org.mockito.kotlin.never()).syncTo(any(), any())
}
