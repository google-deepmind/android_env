// Copyright 2026 DeepMind Technologies Limited.
//
// Licensed under the Apache License, Version 2.0 (the "License");
// you may not use this file except in compliance with the License.
// You may obtain a copy of the License at
//
//     http://www.apache.org/licenses/LICENSE-2.0
//
// Unless required by applicable law or agreed to in writing, software
// distributed under the License is distributed on an "AS IS" BASIS,
// WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
// See the License for the specific language governing permissions and
// limitations under the License.

package com.google.androidenv.core

import androidx.test.ext.junit.runners.AndroidJUnit4
import com.androidenv.proto.ClientMessage
import com.androidenv.proto.DeviceSignal
import com.androidenv.proto.GetStateRequest
import com.androidenv.proto.InjectActionRequest
import com.androidenv.proto.ServerMessage
import com.androidenv.proto.UpdateSubscriptionsRequest
import com.google.common.truth.Truth.assertThat
import java.net.URI
import java.nio.ByteBuffer
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import org.java_websocket.WebSocket
import org.java_websocket.client.WebSocketClient
import org.java_websocket.exceptions.WebsocketNotConnectedException
import org.java_websocket.handshake.ClientHandshake
import org.java_websocket.handshake.ServerHandshake
import org.junit.After
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.mockito.kotlin.any
import org.mockito.kotlin.argumentCaptor
import org.mockito.kotlin.atLeastOnce
import org.mockito.kotlin.clearInvocations
import org.mockito.kotlin.doReturn
import org.mockito.kotlin.doThrow
import org.mockito.kotlin.mock
import org.mockito.kotlin.never
import org.mockito.kotlin.timeout
import org.mockito.kotlin.times
import org.mockito.kotlin.verify
import org.mockito.kotlin.whenever

@RunWith(AndroidJUnit4::class)
class AndroidDeviceEnvWebSocketServerTest {

  private val mockEnv = mock<AndroidDeviceEnv>()
  private var serverPort = 0
  private var server: AndroidDeviceEnvWebSocketServer? = null

  @Before
  fun setUp() {
    val dummyState =
      DeviceState(
        screenshot = StreamedSignal.empty(),
        accessibilityRoot = StreamedSignal.empty(),
        activePackage = StreamedSignal.empty(),
        activeActivity = StreamedSignal.empty(),
        systemLogs = StreamedSignal.empty(),
        runningProcesses = StreamedSignal.empty(),
        deviceSettings = StreamedSignal.empty(),
        accelerometer = StreamedSignal.empty(),
        gyroscope = StreamedSignal.empty(),
        magnetometer = StreamedSignal.empty(),
        barometer = StreamedSignal.empty(),
        ambientTemp = StreamedSignal.empty(),
        lightLevel = StreamedSignal.empty(),
        proximity = StreamedSignal.empty(),
        locationGps = StreamedSignal.empty(),
        heartRate = StreamedSignal.empty(),
        audioOutput = StreamedSignal.empty(),
        snapshotTimestampUs = 12345L,
      )
    whenever(mockEnv.getDeviceState()).doReturn(dummyState)

    // Find an available port and start server
    val socket = java.net.ServerSocket(0)
    serverPort = socket.localPort
    socket.close()

    server = AndroidDeviceEnvWebSocketServer(mockEnv, serverPort)
    server?.start()
    // Wait for server to start
    Thread.sleep(200)
  }

  @After
  fun tearDown() {
    server?.stop()
  }

  @Test
  fun testWebSocketServer_startAndConnect() {
    var connected = false
    val client =
      object : WebSocketClient(URI("ws://127.0.0.1:$serverPort")) {
        override fun onOpen(handshakedata: ServerHandshake?) {
          connected = true
        }

        override fun onMessage(message: String?) {}

        override fun onMessage(bytes: java.nio.ByteBuffer?) {}

        override fun onClose(code: Int, reason: String?, remote: Boolean) {}

        override fun onError(ex: Exception?) {}
      }

    client.connectBlocking()
    assertThat(connected).isTrue()
    client.close()
  }

  @Test
  fun testWebSocketServer_handleUpdateSubscriptions() {
    val client =
      object : WebSocketClient(URI("ws://127.0.0.1:$serverPort")) {
        override fun onOpen(handshakedata: ServerHandshake?) {}

        override fun onMessage(message: String?) {}

        override fun onMessage(bytes: java.nio.ByteBuffer?) {}

        override fun onClose(code: Int, reason: String?, remote: Boolean) {}

        override fun onError(ex: Exception?) {}
      }

    client.connectBlocking()

    val req =
      UpdateSubscriptionsRequest.newBuilder()
        .addActiveSignals(DeviceSignal.DEVICE_SIGNAL_SCREENSHOT)
        .build()
    val msg = ClientMessage.newBuilder().setUpdateSubscriptions(req).build()
    client.send(msg.toByteArray())

    Thread.sleep(150)
    verify(mockEnv).updateSubscriptions(setOf(com.google.androidenv.core.DeviceSignal.SCREENSHOT))
    client.close()
  }

  @Test
  fun testWebSocketServer_handleInjectAction() {
    val client =
      object : WebSocketClient(URI("ws://127.0.0.1:$serverPort")) {
        override fun onOpen(handshakedata: ServerHandshake?) {}

        override fun onMessage(message: String?) {}

        override fun onMessage(bytes: java.nio.ByteBuffer?) {}

        override fun onClose(code: Int, reason: String?, remote: Boolean) {}

        override fun onError(ex: Exception?) {}
      }

    client.connectBlocking()

    val action =
      com.androidenv.proto.Action.newBuilder()
        .setActionType(com.androidenv.proto.ActionType.ACTION_TYPE_TOUCH_DOWN)
        .build()
    val req = InjectActionRequest.newBuilder().setAction(action).build()
    val msg = ClientMessage.newBuilder().setInjectAction(req).build()
    client.send(msg.toByteArray())

    Thread.sleep(150)
    verify(mockEnv).injectAction(any())
    client.close()
  }

  // Java proto builder required for OSS Bazel java_lite_proto_library compatibility.
  @Suppress("ProtoBuilderUsage", "KotlinReadabilityProtoBuilderUsage")
  @Test
  fun testWebSocketServer_mergesSubscriptionsAcrossClientsAndCleansUpOnClose() {
    val workerClient = createTestClient()
    val managerClient = createTestClient()
    val idleClient = createTestClient()

    workerClient.connectBlocking()
    managerClient.connectBlocking()
    idleClient.connectBlocking()

    // Closing a client that never subscribed must not re-push subscriptions.
    idleClient.closeBlocking()
    verify(mockEnv, never()).updateSubscriptions(any())

    // Manager subscribes to battery power; worker subscribes only to screenshots.
    managerClient.send(
      ClientMessage.newBuilder()
        .setUpdateSubscriptions(
          UpdateSubscriptionsRequest.newBuilder()
            .addActiveSignals(DeviceSignal.DEVICE_SIGNAL_BATTERY_POWER)
        )
        .build()
        .toByteArray()
    )
    verify(mockEnv, timeout(2000))
      .updateSubscriptions(setOf(com.google.androidenv.core.DeviceSignal.BATTERY_POWER))

    workerClient.send(
      ClientMessage.newBuilder()
        .setUpdateSubscriptions(
          UpdateSubscriptionsRequest.newBuilder()
            .addActiveSignals(DeviceSignal.DEVICE_SIGNAL_SCREENSHOT)
        )
        .build()
        .toByteArray()
    )
    verify(mockEnv, timeout(2000))
      .updateSubscriptions(
        setOf(
          com.google.androidenv.core.DeviceSignal.BATTERY_POWER,
          com.google.androidenv.core.DeviceSignal.SCREENSHOT,
        )
      )

    // Closing the manager drops BATTERY_POWER while keeping worker's SCREENSHOT subscription.
    clearInvocations(mockEnv)
    managerClient.closeBlocking()
    verify(mockEnv, timeout(2000))
      .updateSubscriptions(setOf(com.google.androidenv.core.DeviceSignal.SCREENSHOT))

    // Closing the final subscribed client resets subscriptions to empty.
    clearInvocations(mockEnv)
    workerClient.closeBlocking()
    verify(mockEnv, timeout(2000)).updateSubscriptions(emptySet())
  }

  // Java proto builder required for OSS Bazel java_lite_proto_library compatibility.
  @Suppress("ProtoBuilderUsage", "KotlinReadabilityProtoBuilderUsage")
  @Test
  fun testWebSocketServer_getStateMarksDirectResponseFlag() {
    val directReplyLatch = CountDownLatch(1)
    val client =
      createTestClient(
        onBinaryMessage = { resp ->
          if (resp.isGetStateResponse) {
            directReplyLatch.countDown()
          }
        }
      )

    client.connectBlocking()
    client.send(
      ClientMessage.newBuilder()
        .setGetState(GetStateRequest.getDefaultInstance())
        .build()
        .toByteArray()
    )
    assertThat(directReplyLatch.await(2, TimeUnit.SECONDS)).isTrue()
    client.closeBlocking()
  }

  // Java proto builder required for OSS Bazel java_lite_proto_library compatibility.
  @Suppress("ProtoBuilderUsage", "KotlinReadabilityProtoBuilderUsage")
  @Test
  fun testWebSocketServer_getStateFansOutToSiblingClients() {
    val requesterReadyLatch = CountDownLatch(1)
    val peerReadyLatch = CountDownLatch(1)
    val requesterDirectLatch = CountDownLatch(1)
    val peerFanoutLatch = CountDownLatch(1)
    val peerSawDirectFlag = AtomicBoolean(true)
    val directState = emptyDeviceState(snapshotTimestampUs = 99999L)
    val dummyState = emptyDeviceState(snapshotTimestampUs = 12345L)
    whenever(mockEnv.getDeviceState()).thenAnswer {
      if ("AndroidEnvWS-Streamer" !in Thread.currentThread().name) {
        directState
      } else {
        dummyState
      }
    }

    val requester =
      createTestClient(
        onBinaryMessage = { resp ->
          if (
            resp.hasState() && resp.state.snapshotTimestampUs == 12345L && !resp.isGetStateResponse
          ) {
            requesterReadyLatch.countDown()
          }
          if (resp.isGetStateResponse && resp.state.snapshotTimestampUs == 99999L) {
            requesterDirectLatch.countDown()
          }
        }
      )
    val peer =
      createTestClient(
        onBinaryMessage = { resp ->
          if (
            resp.hasState() && resp.state.snapshotTimestampUs == 12345L && !resp.isGetStateResponse
          ) {
            peerReadyLatch.countDown()
          }
          if (resp.hasState() && resp.state.snapshotTimestampUs == 99999L) {
            peerSawDirectFlag.set(resp.isGetStateResponse)
            peerFanoutLatch.countDown()
          }
        }
      )

    requester.connectBlocking()
    peer.connectBlocking()
    // Wait until server onOpen() has registered both clients for periodic broadcasts.
    assertThat(requesterReadyLatch.await(2, TimeUnit.SECONDS)).isTrue()
    assertThat(peerReadyLatch.await(2, TimeUnit.SECONDS)).isTrue()
    requester.send(
      ClientMessage.newBuilder()
        .setGetState(GetStateRequest.getDefaultInstance())
        .build()
        .toByteArray()
    )
    assertThat(requesterDirectLatch.await(2, TimeUnit.SECONDS)).isTrue()
    assertThat(peerFanoutLatch.await(2, TimeUnit.SECONDS)).isTrue()
    assertThat(peerSawDirectFlag.get()).isFalse()
    requester.closeBlocking()
    peer.closeBlocking()
  }

  @Test
  fun testWebSocketServer_broadcastSkipsGetDeviceStateWhenClientsAreBackedUp() {
    val unstartedServer = AndroidDeviceEnvWebSocketServer(mockEnv, 0)
    val conn = mock<WebSocket>()
    whenever(conn.isOpen).doReturn(true)
    whenever(conn.hasBufferedData()).doReturn(true)
    unstartedServer.onWebsocketOpen(conn, mock<ClientHandshake>())
    assertThat(unstartedServer.connections).contains(conn)
    clearInvocations(mockEnv)

    unstartedServer.broadcastLatestDeviceState()

    verify(mockEnv, never()).getDeviceState()
    verify(conn, never()).send(any<ByteArray>())

    whenever(conn.hasBufferedData()).doReturn(false)
    unstartedServer.broadcastLatestDeviceState()

    verify(mockEnv, atLeastOnce()).getDeviceState()
    verify(conn, atLeastOnce()).send(any<ByteArray>())
  }

  @Test
  @Suppress("ProtoBuilderUsage", "KotlinReadabilityProtoBuilderUsage")
  fun testWebSocketServer_closeBeforeOpenPreventsRegistrationAndIgnoresSubs() {
    val racedConn = mock<WebSocket>()
    whenever(racedConn.isOpen).doReturn(true)
    server!!.onClose(racedConn, 1000, "closed", true)
    server!!.onOpen(racedConn, mock<ClientHandshake>())

    val req =
      UpdateSubscriptionsRequest.newBuilder()
        .addActiveSignals(DeviceSignal.DEVICE_SIGNAL_BATTERY_POWER)
        .build()
    val msg = ClientMessage.newBuilder().setUpdateSubscriptions(req).build()
    server!!.onMessage(racedConn, ByteBuffer.wrap(msg.toByteArray()))

    verify(mockEnv, never()).updateSubscriptions(any())
  }

  @Test
  @Suppress("ProtoBuilderUsage", "KotlinReadabilityProtoBuilderUsage")
  fun testWebSocketServer_updateSubscriptionsSerializesWithGetDeviceState() {
    val conn = mock<WebSocket>()
    whenever(conn.isOpen).doReturn(true)
    server!!.onOpen(conn, mock<ClientHandshake>())

    val inGetState = CountDownLatch(1)
    val releaseGetState = CountDownLatch(1)
    val releaseAwaitSucceeded = AtomicBoolean(false)
    val subApplied = CountDownLatch(1)
    val concurrentViolation = AtomicBoolean(false)

    whenever(mockEnv.getDeviceState()).thenAnswer {
      inGetState.countDown()
      releaseAwaitSucceeded.set(releaseGetState.await(5, TimeUnit.SECONDS))
      emptyDeviceState(100L)
    }
    whenever(mockEnv.updateSubscriptions(any())).thenAnswer {
      if (releaseGetState.count > 0) {
        concurrentViolation.set(true)
      }
      subApplied.countDown()
      Unit
    }

    val getStateMsg =
      ClientMessage.newBuilder().setGetState(GetStateRequest.getDefaultInstance()).build()
    val getStateThread = Thread {
      server!!.onMessage(conn, ByteBuffer.wrap(getStateMsg.toByteArray()))
    }
    getStateThread.start()
    assertThat(inGetState.await(2, TimeUnit.SECONDS)).isTrue()

    val subReq =
      UpdateSubscriptionsRequest.newBuilder()
        .addActiveSignals(DeviceSignal.DEVICE_SIGNAL_ACCESSIBILITY_TREE)
        .build()
    val subMsg = ClientMessage.newBuilder().setUpdateSubscriptions(subReq).build()
    val subThread = Thread { server!!.onMessage(conn, ByteBuffer.wrap(subMsg.toByteArray())) }
    subThread.start()

    assertThat(subApplied.await(150, TimeUnit.MILLISECONDS)).isFalse()
    releaseGetState.countDown()
    assertThat(subApplied.await(2, TimeUnit.SECONDS)).isTrue()
    getStateThread.join(2000)
    subThread.join(2000)
    assertThat(getStateThread.isAlive).isFalse()
    assertThat(subThread.isAlive).isFalse()
    assertThat(releaseAwaitSucceeded.get()).isTrue()
    assertThat(concurrentViolation.get()).isFalse()
  }

  @Test
  fun testWebSocketServer_streamerRunsAsDaemonBroadcastsAndIgnoresCallsAfterStop() {
    val periodicBroadcastLatch = CountDownLatch(1)
    val client =
      createTestClient(
        onBinaryMessage = { resp ->
          if (resp.hasState() && !resp.isGetStateResponse) {
            periodicBroadcastLatch.countDown()
          }
        }
      )
    client.connectBlocking()

    val activeStreamers =
      Thread.getAllStackTraces().keys.filter { it.name == "AndroidEnvWS-Streamer" && it.isAlive }
    assertThat(activeStreamers).isNotEmpty()
    assertThat(activeStreamers.all { it.isDaemon }).isTrue()
    assertThat(periodicBroadcastLatch.await(2, TimeUnit.SECONDS)).isTrue()

    // A duplicate onStart() while already streaming must not spawn an extra streamer thread.
    val initialThreadCount =
      Thread.getAllStackTraces().keys.count { it.name == "AndroidEnvWS-Streamer" && it.isAlive }
    server!!.onStart()
    val afterOnStartCount =
      Thread.getAllStackTraces().keys.count { it.name == "AndroidEnvWS-Streamer" && it.isAlive }
    assertThat(afterOnStartCount).isEqualTo(initialThreadCount)
    client.closeBlocking()

    val conn = mock<WebSocket>()
    whenever(conn.isOpen).doReturn(true)
    whenever(conn.hasBufferedData()).doReturn(false)
    server!!.onWebsocketOpen(conn, mock<ClientHandshake>())

    server!!.stop()
    // Mock WebSocket stays in `connections`, so only the early isStopped guard prevents
    // inspecting conn.isOpen in broadcastLatestDeviceState() after stop().
    assertThat(server!!.connections).contains(conn)
    clearInvocations(conn, mockEnv)

    // Calling broadcastLatestDeviceState() or onStart() after stop() must be a no-op.
    server!!.broadcastLatestDeviceState()
    server!!.onStart()

    verify(conn, never()).isOpen
    verify(mockEnv, never()).getDeviceState()
    val remainingStreamers =
      Thread.getAllStackTraces().keys.filter { it.name == "AndroidEnvWS-Streamer" && it.isAlive }
    assertThat(remainingStreamers).isEmpty()
    assertThat(activeStreamers.none { it.isAlive }).isTrue()
  }

  @Test
  @Suppress("ProtoBuilderUsage", "KotlinReadabilityProtoBuilderUsage")
  fun testWebSocketServer_getStateExcludesRequesterClosedAndBackedUpPeersFromFanout() {
    val requester = mock<WebSocket>()
    whenever(requester.isOpen).doReturn(true)
    whenever(requester.hasBufferedData()).doReturn(true)
    val closedPeer = mock<WebSocket>()
    whenever(closedPeer.isOpen).doReturn(true)
    val backedUpPeer = mock<WebSocket>()
    whenever(backedUpPeer.isOpen).doReturn(true)
    whenever(backedUpPeer.hasBufferedData()).doReturn(true)
    server!!.onOpen(requester, mock<ClientHandshake>())
    server!!.onOpen(closedPeer, mock<ClientHandshake>())
    server!!.onOpen(backedUpPeer, mock<ClientHandshake>())
    whenever(closedPeer.isOpen).doReturn(false)
    clearInvocations(requester, closedPeer, backedUpPeer, mockEnv)

    val getStateMsg =
      ClientMessage.newBuilder().setGetState(GetStateRequest.getDefaultInstance()).build()
    server!!.onMessage(requester, ByteBuffer.wrap(getStateMsg.toByteArray()))

    // Requester still receives direct reply even with buffered data; closed and backed-up
    // peers do not receive fanout.
    verify(requester, times(1)).send(any<ByteArray>())
    verify(closedPeer, never()).send(any<ByteArray>())
    verify(backedUpPeer, never()).send(any<ByteArray>())

    // If requester is closed and no ready peers exist, getDeviceState() is skipped entirely.
    val closedRequester = mock<WebSocket>()
    whenever(closedRequester.isOpen).doReturn(false)
    clearInvocations(mockEnv)
    server!!.onMessage(closedRequester, ByteBuffer.wrap(getStateMsg.toByteArray()))
    verify(mockEnv, never()).getDeviceState()
  }

  @Test
  @Suppress("ProtoBuilderUsage", "KotlinReadabilityProtoBuilderUsage")
  fun testWebSocketServer_unsubscribedCloseSkippedAndSubsThreadIsDaemon() {
    val subConn = mock<WebSocket>()
    whenever(subConn.isOpen).doReturn(true)
    val unsubConn = mock<WebSocket>()
    whenever(unsubConn.isOpen).doReturn(true)
    server!!.onOpen(subConn, mock<ClientHandshake>())
    server!!.onOpen(unsubConn, mock<ClientHandshake>())

    // Force an unapplied epoch by throwing on the initial UPDATE_SUBSCRIPTIONS apply.
    val failApply = AtomicBoolean(true)
    whenever(mockEnv.updateSubscriptions(any())).thenAnswer {
      if (failApply.get()) {
        throw RuntimeException("transient error")
      }
      Unit
    }
    val subMsg =
      ClientMessage.newBuilder()
        .setUpdateSubscriptions(
          UpdateSubscriptionsRequest.newBuilder()
            .addActiveSignals(DeviceSignal.DEVICE_SIGNAL_BATTERY_POWER)
        )
        .build()
    server!!.onMessage(subConn, ByteBuffer.wrap(subMsg.toByteArray()))

    // Allow updateSubscriptions to succeed, then close the unsubscribed client: onClose must NOT
    // schedule an env update even though subscriptionEpoch > lastAppliedEpoch.
    failApply.set(false)
    clearInvocations(mockEnv)
    server!!.onClose(unsubConn, 1000, "closed", true)
    Thread.sleep(100)
    verify(mockEnv, never()).updateSubscriptions(any())

    // Closing the subscribed client schedules on AndroidEnvWS-Subs, which must be a daemon thread.
    server!!.onClose(subConn, 1000, "closed", true)
    verify(mockEnv, timeout(2000)).updateSubscriptions(emptySet())
    val subsThreads =
      Thread.getAllStackTraces().keys.filter { it.name == "AndroidEnvWS-Subs" && it.isAlive }
    assertThat(subsThreads).isNotEmpty()
    assertThat(subsThreads.all { it.isDaemon }).isTrue()
  }

  @Test
  @Suppress("ProtoBuilderUsage", "KotlinReadabilityProtoBuilderUsage")
  fun testWebSocketServer_onStartDoesNotLockMonitorAndStopInterruptsSubExecutor() {
    val activeServer = checkNotNull(server)
    val onStartFinished = CountDownLatch(1)
    // Simulate WebSocketServer.stop() holding `this` monitor while selector thread runs onStart().
    synchronized(activeServer) {
      val starter = Thread {
        activeServer.onStart()
        onStartFinished.countDown()
      }
      starter.start()
      assertThat(onStartFinished.await(2, TimeUnit.SECONDS)).isTrue()
      starter.join(2000)
    }

    val subConn = mock<WebSocket>()
    whenever(subConn.isOpen).doReturn(true)
    activeServer.onOpen(subConn, mock<ClientHandshake>())
    val subMsg =
      ClientMessage.newBuilder()
        .setUpdateSubscriptions(
          UpdateSubscriptionsRequest.newBuilder()
            .addActiveSignals(DeviceSignal.DEVICE_SIGNAL_BATTERY_POWER)
        )
        .build()
    activeServer.onMessage(subConn, ByteBuffer.wrap(subMsg.toByteArray()))

    val inCloseUpdate = CountDownLatch(1)
    val workerInterrupted = AtomicBoolean(false)
    val releaseGate = CountDownLatch(1)
    whenever(mockEnv.updateSubscriptions(any())).thenAnswer {
      inCloseUpdate.countDown()
      try {
        releaseGate.await(5, TimeUnit.SECONDS)
      } catch (_: InterruptedException) {
        workerInterrupted.set(true)
      }
      Unit
    }
    activeServer.onClose(subConn, 1000, "closed", true)
    assertThat(inCloseUpdate.await(2, TimeUnit.SECONDS)).isTrue()

    activeServer.stop()
    assertThat(workerInterrupted.get()).isTrue()
  }

  @Test
  fun testWebSocketServer_stopInterruptsBlockedStreamerThread() {
    val activeServer = checkNotNull(server)
    val inStreamerGetState = CountDownLatch(1)
    val releaseStreamer = CountDownLatch(1)
    val streamerInterrupted = AtomicBoolean(false)
    whenever(mockEnv.getDeviceState()).thenAnswer {
      if ("AndroidEnvWS-Streamer" in Thread.currentThread().name) {
        inStreamerGetState.countDown()
        try {
          releaseStreamer.await(5, TimeUnit.SECONDS)
        } catch (_: InterruptedException) {
          streamerInterrupted.set(true)
        }
      }
      emptyDeviceState(100L)
    }

    val conn = mock<WebSocket>()
    whenever(conn.isOpen).doReturn(true)
    whenever(conn.hasBufferedData()).doReturn(false)
    activeServer.onWebsocketOpen(conn, mock<ClientHandshake>())

    assertThat(inStreamerGetState.await(2, TimeUnit.SECONDS)).isTrue()
    try {
      activeServer.stop()
    } finally {
      releaseStreamer.countDown()
    }

    assertThat(streamerInterrupted.get()).isTrue()
    val remainingStreamers =
      Thread.getAllStackTraces().keys.filter { it.name == "AndroidEnvWS-Streamer" && it.isAlive }
    assertThat(remainingStreamers).isEmpty()
  }

  @Test
  @Suppress("ProtoBuilderUsage", "KotlinReadabilityProtoBuilderUsage")
  fun testWebSocketServer_onMessageReturnsImmediatelyWhileStopClosesEnv() {
    val activeServer = checkNotNull(server)
    val conn = mock<WebSocket>()
    whenever(conn.isOpen).doReturn(true)
    activeServer.onOpen(conn, mock<ClientHandshake>())

    val inClose = CountDownLatch(1)
    val releaseClose = CountDownLatch(1)
    val msgHandled = CountDownLatch(1)
    whenever(mockEnv.close()).thenAnswer {
      inClose.countDown()
      releaseClose.await(5, TimeUnit.SECONDS)
      Unit
    }

    val stopThread = Thread { activeServer.stop() }
    stopThread.start()
    try {
      assertThat(inClose.await(2, TimeUnit.SECONDS)).isTrue()
      val action =
        com.androidenv.proto.Action.newBuilder()
          .setActionType(com.androidenv.proto.ActionType.ACTION_TYPE_TOUCH_DOWN)
          .build()
      val msg =
        ClientMessage.newBuilder()
          .setInjectAction(InjectActionRequest.newBuilder().setAction(action))
          .build()
      val msgThread = Thread {
        activeServer.onMessage(conn, ByteBuffer.wrap(msg.toByteArray()))
        msgHandled.countDown()
      }
      msgThread.start()
      assertThat(msgHandled.await(1, TimeUnit.SECONDS)).isTrue()
      msgThread.join(2000)
      verify(mockEnv, never()).injectAction(any())
    } finally {
      releaseClose.countDown()
      stopThread.join(2000)
    }
  }

  @Test
  fun testWebSocketServer_stopClosesSocketAndEnv() {
    val activeServer = checkNotNull(server)
    val initialClient = createTestClient()
    assertThat(initialClient.connectBlocking(2, TimeUnit.SECONDS)).isTrue()
    initialClient.closeBlocking()

    activeServer.stop()

    verify(mockEnv).close()
    val postStopClient = createTestClient()
    try {
      assertThat(postStopClient.connectBlocking(1, TimeUnit.SECONDS)).isFalse()
    } finally {
      postStopClient.close()
    }
  }

  @Test
  fun testWebSocketServer_stopPreservesInterruptAndClosesEnv() {
    val activeServer = checkNotNull(server)
    val interruptedAfterStop: Boolean
    Thread.currentThread().interrupt()
    try {
      activeServer.stop()
    } finally {
      interruptedAfterStop = Thread.interrupted()
    }

    assertThat(interruptedAfterStop).isTrue()
    verify(mockEnv).close()
  }

  @Test
  @Suppress("ProtoBuilderUsage", "KotlinReadabilityProtoBuilderUsage")
  fun testWebSocketServer_onOpenIgnoresClosedOrStoppedConnections() {
    val activeServer = checkNotNull(server)
    val closedConn = mock<WebSocket>()
    whenever(closedConn.isOpen).doReturn(false)
    activeServer.onOpen(closedConn, mock<ClientHandshake>())

    val subMsg =
      ClientMessage.newBuilder()
        .setUpdateSubscriptions(
          UpdateSubscriptionsRequest.newBuilder()
            .addActiveSignals(DeviceSignal.DEVICE_SIGNAL_SCREENSHOT)
        )
        .build()
    activeServer.onMessage(closedConn, ByteBuffer.wrap(subMsg.toByteArray()))
    verify(mockEnv, never()).updateSubscriptions(any())

    activeServer.stop()
    val lateConn = mock<WebSocket>()
    whenever(lateConn.isOpen).doReturn(true)
    activeServer.onOpen(lateConn, mock<ClientHandshake>())
    activeServer.onMessage(lateConn, ByteBuffer.wrap(subMsg.toByteArray()))
    verify(mockEnv, never()).updateSubscriptions(any())
  }

  @Test
  @Suppress("ProtoBuilderUsage", "KotlinReadabilityProtoBuilderUsage")
  fun testWebSocketServer_stopUnstartedAwaitsSubscriptionExecutorAndPreservesInterrupt() {
    val unstarted = AndroidDeviceEnvWebSocketServer(mockEnv, 0)
    val inSubUpdate = CountDownLatch(1)
    val releaseSubUpdate = CountDownLatch(1)
    val updateFinished = AtomicBoolean(false)

    val conn = mock<WebSocket>()
    whenever(conn.isOpen).doReturn(true)
    unstarted.onOpen(conn, mock<ClientHandshake>())
    val subMsg =
      ClientMessage.newBuilder()
        .setUpdateSubscriptions(
          UpdateSubscriptionsRequest.newBuilder()
            .addActiveSignals(DeviceSignal.DEVICE_SIGNAL_SCREENSHOT)
        )
        .build()
    unstarted.onMessage(conn, ByteBuffer.wrap(subMsg.toByteArray()))

    // Stub after onMessage so only async onClose dispatches onto subscriptionExecutor and blocks.
    whenever(mockEnv.updateSubscriptions(any())).thenAnswer {
      inSubUpdate.countDown()
      try {
        releaseSubUpdate.await(2, TimeUnit.SECONDS)
      } catch (_: InterruptedException) {
        // Executor task exits cleanly when stop() calls shutdownNow().
      } finally {
        updateFinished.set(true)
      }
    }
    unstarted.onClose(conn, 1000, "closed", true)
    assertThat(inSubUpdate.await(2, TimeUnit.SECONDS)).isTrue()

    try {
      // Uninterrupted stop() awaits subscriptionExecutor termination after shutdownNow().
      unstarted.stop()
      assertThat(updateFinished.get()).isTrue()
    } finally {
      releaseSubUpdate.countDown()
    }

    // Interrupted stop() preserves the caller's interrupt flag while still closing env.
    val interruptedServer = AndroidDeviceEnvWebSocketServer(mockEnv, 0)
    val interruptedAfterStop: Boolean
    Thread.currentThread().interrupt()
    try {
      interruptedServer.stop()
    } finally {
      interruptedAfterStop = Thread.interrupted()
    }

    assertThat(interruptedAfterStop).isTrue()
    verify(mockEnv, times(2)).close()
  }

  @Test
  @Suppress("ProtoBuilderUsage", "KotlinReadabilityProtoBuilderUsage")
  fun testWebSocketServer_sendsErrorsForTextMalformedUnsupportedAndThrowingMessages() {
    val activeServer = checkNotNull(server)
    val conn = mock<WebSocket>()
    whenever(conn.isOpen).doReturn(true)
    activeServer.onOpen(conn, mock<ClientHandshake>())

    activeServer.onMessage(conn, "text not supported")
    activeServer.onMessage(conn, ByteBuffer.wrap(byteArrayOf(0x08, 0x80.toByte())))
    activeServer.onMessage(conn, ByteBuffer.wrap(ClientMessage.getDefaultInstance().toByteArray()))

    doThrow(RuntimeException("action boom")).whenever(mockEnv).injectAction(any())
    val action =
      com.androidenv.proto.Action.newBuilder()
        .setActionType(com.androidenv.proto.ActionType.ACTION_TYPE_TOUCH_DOWN)
        .build()
    val actionMsg =
      ClientMessage.newBuilder()
        .setInjectAction(InjectActionRequest.newBuilder().setAction(action))
        .build()
    activeServer.onMessage(conn, ByteBuffer.wrap(actionMsg.toByteArray()))

    val sentCaptor = argumentCaptor<ByteArray>()
    verify(conn, times(4)).send(sentCaptor.capture())
    val errors = sentCaptor.allValues.map { ServerMessage.parseFrom(it).error.message }
    assertThat(errors[0]).contains("Text messages are not supported")
    assertThat(errors[1]).contains("Failed to parse message")
    assertThat(errors[2]).contains("Unsupported payload")
    assertThat(errors[3]).contains("Error handling command: action boom")

    val closedConn = mock<WebSocket>()
    whenever(closedConn.isOpen).doReturn(false)
    activeServer.onMessage(closedConn, "ignored")
    verify(closedConn, never()).send(any<ByteArray>())

    doThrow(RuntimeException("send failed")).whenever(conn).send(any<ByteArray>())
    activeServer.onMessage(conn, "still ignored")
  }

  @Test
  @Suppress("ProtoBuilderUsage", "KotlinReadabilityProtoBuilderUsage")
  fun testWebSocketServer_getStateFansOutToHealthyPeersWhenRequesterOrPeerDisconnects() {
    val activeServer = checkNotNull(server)
    val disconnectedRequester = mock<WebSocket>()
    whenever(disconnectedRequester.isOpen).doReturn(true)
    val throwingRequester = mock<WebSocket>()
    whenever(throwingRequester.isOpen).doReturn(true)
    val failingPeer = mock<WebSocket>()
    whenever(failingPeer.isOpen).doReturn(true)
    whenever(failingPeer.hasBufferedData()).doReturn(false)
    val healthyPeer = mock<WebSocket>()
    whenever(healthyPeer.isOpen).doReturn(true)
    whenever(healthyPeer.hasBufferedData()).doReturn(false)

    activeServer.onOpen(disconnectedRequester, mock<ClientHandshake>())
    activeServer.onOpen(throwingRequester, mock<ClientHandshake>())
    activeServer.onOpen(failingPeer, mock<ClientHandshake>())
    activeServer.onOpen(healthyPeer, mock<ClientHandshake>())

    whenever(disconnectedRequester.isOpen).doReturn(false)
    doThrow(WebsocketNotConnectedException()).whenever(throwingRequester).send(any<ByteArray>())
    doThrow(WebsocketNotConnectedException()).whenever(failingPeer).send(any<ByteArray>())

    val getStateMsg =
      ClientMessage.newBuilder().setGetState(GetStateRequest.getDefaultInstance()).build()
    activeServer.onMessage(disconnectedRequester, ByteBuffer.wrap(getStateMsg.toByteArray()))
    verify(disconnectedRequester, never()).send(any<ByteArray>())
    val peerCaptor = argumentCaptor<ByteArray>()
    verify(healthyPeer, times(1)).send(peerCaptor.capture())
    assertThat(ServerMessage.parseFrom(peerCaptor.firstValue).isGetStateResponse).isFalse()

    activeServer.onMessage(throwingRequester, ByteBuffer.wrap(getStateMsg.toByteArray()))
    verify(healthyPeer, times(2)).send(any<ByteArray>())
  }

  @Test
  fun testWebSocketServer_streamingRecoversFromTransientGetStateErrors() {
    val recovered = CountDownLatch(1)
    val validState = emptyDeviceState(987L)
    whenever(mockEnv.getDeviceState())
      .thenThrow(RuntimeException("transient runtime"))
      .thenReturn(validState)

    val client = createTestClient { msg ->
      if (msg.hasState() && msg.state.snapshotTimestampUs == 987L) {
        recovered.countDown()
      }
    }
    assertThat(client.connectBlocking(2, TimeUnit.SECONDS)).isTrue()
    try {
      assertThat(recovered.await(3, TimeUnit.SECONDS)).isTrue()
    } finally {
      client.close()
    }
  }

  @Test
  @Suppress("ProtoBuilderUsage", "KotlinReadabilityProtoBuilderUsage")
  fun testWebSocketServer_onCloseRecoversFromExecutorFailureAndSkipsAfterStop() {
    val activeServer = checkNotNull(server)
    val conn1 = mock<WebSocket>()
    whenever(conn1.isOpen).doReturn(true)
    val conn2 = mock<WebSocket>()
    whenever(conn2.isOpen).doReturn(true)
    activeServer.onOpen(conn1, mock<ClientHandshake>())
    activeServer.onOpen(conn2, mock<ClientHandshake>())

    val subMsg =
      ClientMessage.newBuilder()
        .setUpdateSubscriptions(
          UpdateSubscriptionsRequest.newBuilder()
            .addActiveSignals(DeviceSignal.DEVICE_SIGNAL_SCREENSHOT)
        )
        .build()
    activeServer.onMessage(conn1, ByteBuffer.wrap(subMsg.toByteArray()))
    verify(mockEnv, timeout(1000)).updateSubscriptions(any())
    clearInvocations(mockEnv)

    doThrow(RuntimeException("close sub failure"))
      .doNothing()
      .whenever(mockEnv)
      .updateSubscriptions(any())
    activeServer.onClose(conn1, 1000, "closed", true)
    // Wait for conn1's close failure to consume doThrow before conn2 triggers the next update.
    verify(mockEnv, timeout(1000)).updateSubscriptions(any())
    clearInvocations(mockEnv)
    activeServer.onMessage(conn2, ByteBuffer.wrap(subMsg.toByteArray()))
    verify(mockEnv, timeout(1000)).updateSubscriptions(any())

    clearInvocations(mockEnv)
    activeServer.stop()
    activeServer.onClose(conn2, 1000, "after stop", true)
    verify(mockEnv, never()).updateSubscriptions(any())
  }

  private fun createTestClient(onBinaryMessage: (ServerMessage) -> Unit = {}): WebSocketClient =
    object : WebSocketClient(URI("ws://127.0.0.1:$serverPort")) {
      override fun onOpen(handshakedata: ServerHandshake?) {}

      override fun onMessage(message: String?) {}

      override fun onMessage(bytes: ByteBuffer?) {
        if (bytes == null) return
        val arr = ByteArray(bytes.remaining())
        bytes.get(arr)
        onBinaryMessage(ServerMessage.parseFrom(arr))
      }

      override fun onClose(code: Int, reason: String?, remote: Boolean) {}

      override fun onError(ex: Exception?) {}
    }

  private fun emptyDeviceState(snapshotTimestampUs: Long): DeviceState =
    DeviceState(
      screenshot = StreamedSignal.empty(),
      accessibilityRoot = StreamedSignal.empty(),
      activePackage = StreamedSignal.empty(),
      activeActivity = StreamedSignal.empty(),
      systemLogs = StreamedSignal.empty(),
      runningProcesses = StreamedSignal.empty(),
      deviceSettings = StreamedSignal.empty(),
      accelerometer = StreamedSignal.empty(),
      gyroscope = StreamedSignal.empty(),
      magnetometer = StreamedSignal.empty(),
      barometer = StreamedSignal.empty(),
      ambientTemp = StreamedSignal.empty(),
      lightLevel = StreamedSignal.empty(),
      proximity = StreamedSignal.empty(),
      locationGps = StreamedSignal.empty(),
      heartRate = StreamedSignal.empty(),
      audioOutput = StreamedSignal.empty(),
      snapshotTimestampUs = snapshotTimestampUs,
    )
}
