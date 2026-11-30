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

import android.util.Log
import com.androidenv.proto.ClientMessage
import com.androidenv.proto.ErrorResponse
import com.androidenv.proto.ServerMessage
import com.google.androidenv.core.ProtoConversions.toCore
import com.google.androidenv.core.ProtoConversions.toProto
import com.google.errorprone.annotations.concurrent.GuardedBy
import java.io.IOException
import java.net.InetSocketAddress
import java.nio.ByteBuffer
import java.util.Collections
import java.util.WeakHashMap
import java.util.concurrent.Executors
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.TimeUnit
import org.java_websocket.WebSocket
import org.java_websocket.exceptions.WebsocketNotConnectedException
import org.java_websocket.handshake.ClientHandshake
import org.java_websocket.server.WebSocketServer

/**
 * WebSocket server that exposes AndroidDeviceEnv over the network. Communicates using serialized
 * Protobuf messages and continuous background state streaming.
 */
class AndroidDeviceEnvWebSocketServer(private val env: AndroidDeviceEnv, port: Int) :
  WebSocketServer(InetSocketAddress("127.0.0.1", port)) {

  private val subscriptionLock = Any()
  // Serialize env.updateSubscriptions() separately from subscriptionLock (LogcatStreamer.stop() can
  // block up to 5s) while using monotonic epochs so out-of-order updates never overwrite newer
  // subscription sets. Lock order: actionLock -> envUpdateLock -> snapshotSendLock ->
  // subscriptionLock.
  private val actionLock = Any()
  private val envUpdateLock = Any()
  // Serialize env.updateSubscriptions() (which can recycle live a11y nodes) against
  // getDeviceState() + toProto() + WebSocket outQueue enqueueing so broadcast frames stay ordered
  // relative to GET_STATE and nodes are never recycled mid-serialization.
  private val snapshotSendLock = Any()
  private val subscriptionExecutor = Executors.newSingleThreadExecutor { runnable ->
    Thread(runnable, "AndroidEnvWS-Subs").apply { isDaemon = true }
  }
  // Track each client's requested signals separately so secondary sessions (such as dual-role MCP
  // servers sharing a device) do not clear signals another open client still reads.
  @GuardedBy("subscriptionLock") private val openConnections = mutableSetOf<WebSocket>()
  @GuardedBy("subscriptionLock")
  private val closedBeforeOpen = Collections.newSetFromMap(WeakHashMap<WebSocket, Boolean>())
  @GuardedBy("subscriptionLock")
  private val clientSubscriptions = mutableMapOf<WebSocket, Set<DeviceSignal>>()
  @GuardedBy("subscriptionLock") private var subscriptionEpoch = 0L
  @GuardedBy("envUpdateLock") private var lastAppliedEpoch = 0L
  // Guard streamerThread lifecycle with a dedicated lock instead of `this` because
  // WebSocketServer.stop() holds `synchronized (this)` while joining the selector thread,
  // which calls onStart() -> startStreaming().
  private val streamLock = Any()
  @GuardedBy("streamLock") private var streamerThread: Thread? = null
  @Volatile private var isStreaming = false
  @Volatile private var isStopped = false

  init {
    isReuseAddr = true
  }

  override fun onOpen(conn: WebSocket, handshake: ClientHandshake) {
    // Multiple read/control clients (e.g. worker + manager MCP roles) may connect concurrently.
    synchronized(subscriptionLock) {
      if (!isStopped && conn.isOpen && !closedBeforeOpen.remove(conn)) {
        openConnections.add(conn)
      }
    }
  }

  override fun onClose(conn: WebSocket, code: Int, reason: String, remote: Boolean) {
    val shouldUpdate =
      synchronized(subscriptionLock) {
        if (!openConnections.remove(conn)) {
          closedBeforeOpen.add(conn)
        }
        val removed = clientSubscriptions.remove(conn) != null
        if (!isStopped && removed) {
          subscriptionEpoch++
          true
        } else {
          false
        }
      }
    if (shouldUpdate && !isStopped) {
      // Offload subscription updates (which can block joining logcat) off the NIO selector thread.
      try {
        subscriptionExecutor.execute {
          try {
            if (!isStopped) {
              applyLatestSubscriptions()
            }
          } catch (e: Exception) {
            if (!isStopped) {
              Log.w(TAG, "Failed to update subscriptions on close: ${e.message}", e)
            }
          }
        }
      } catch (_: RejectedExecutionException) {
        // Executor already shut down during stop().
      }
    }
  }

  override fun onMessage(conn: WebSocket, message: String) {
    sendError(conn, "Text messages are not supported. Use binary protobuf messages.")
  }

  override fun onMessage(conn: WebSocket, message: ByteBuffer) {
    try {
      // Convert ByteBuffer to ByteString for Protobuf parsing
      val byteString = com.google.protobuf.ByteString.copyFrom(message)
      val clientMessage = ClientMessage.parseFrom(byteString)
      handleClientMessage(conn, clientMessage)
    } catch (e: Exception) {
      sendError(conn, "Failed to parse message: ${e.message}")
    }
  }

  override fun onError(conn: WebSocket?, ex: Exception) {
    // Log or handle server errors
  }

  override fun onStart() {
    startStreaming()
  }

  private fun startStreaming() {
    synchronized(streamLock) {
      if (isStreaming || isStopped) return
      isStreaming = true
      streamerThread =
        Thread({ runStreamingLoop() }, "AndroidEnvWS-Streamer").apply {
          isDaemon = true
          start()
        }
    }
  }

  private fun runStreamingLoop() {
    val frameIntervalMs = 33L // ~30 FPS
    while (isStreaming && !isStopped && !Thread.currentThread().isInterrupted) {
      try {
        broadcastLatestDeviceState()
      } catch (_: WebsocketNotConnectedException) {
        // Client disconnected during frame broadcast.
      } catch (e: IOException) {
        Log.w(TAG, "IO error streaming device state: ${e.message}", e)
      } catch (e: RuntimeException) {
        if (!isStopped) {
          Log.w(TAG, "Error streaming device state: ${e.message}", e)
        }
      }
      try {
        Thread.sleep(frameIntervalMs)
      } catch (_: InterruptedException) {
        break
      }
    }
  }

  // Java proto builder required for OSS Bazel java_lite_proto_library compatibility.
  @Suppress("ProtoBuilderUsage", "KotlinReadabilityProtoBuilderUsage")
  internal fun broadcastLatestDeviceState() {
    if (isStopped) return

    synchronized(snapshotSendLock) {
      val readyConns = connections.filter { it.isOpen && !it.hasBufferedData() }
      if (readyConns.isEmpty() || isStopped) return
      val coreState = env.getDeviceState()
      val protoState = coreState.toProto()
      val msgBytes = ServerMessage.newBuilder().setState(protoState).build().toByteArray()

      for (conn in readyConns) {
        if (conn.isOpen && !conn.hasBufferedData()) {
          try {
            conn.send(msgBytes)
          } catch (_: WebsocketNotConnectedException) {
            // Client disconnected concurrently between filter and send().
          }
        }
      }
    }
  }

  private fun stopStreaming(): Boolean {
    val thread =
      synchronized(streamLock) {
        isStreaming = false
        val t = streamerThread
        streamerThread = null
        t?.interrupt()
        t
      }
    if (thread != null && thread !== Thread.currentThread()) {
      try {
        thread.join(1000)
      } catch (_: InterruptedException) {
        return true
      }
    }
    return false
  }

  // Java proto builder required for OSS Bazel java_lite_proto_library compatibility.
  @Suppress("ProtoBuilderUsage", "KotlinReadabilityProtoBuilderUsage")
  private fun handleClientMessage(conn: WebSocket, msg: ClientMessage) {
    if (isStopped) return
    try {
      when (msg.payloadCase) {
        ClientMessage.PayloadCase.UPDATE_SUBSCRIPTIONS -> {
          val protoSignals = msg.updateSubscriptions.activeSignalsList
          val coreSignals = protoSignals.mapNotNull { it.toCore() }.toSet()
          val shouldApply =
            synchronized(subscriptionLock) {
              if (!isStopped && conn in openConnections && conn.isOpen) {
                clientSubscriptions[conn] = coreSignals
                subscriptionEpoch++
                true
              } else {
                false
              }
            }
          if (shouldApply) {
            applyLatestSubscriptions()
          }
        }
        ClientMessage.PayloadCase.INJECT_ACTION -> {
          synchronized(actionLock) {
            if (!isStopped) {
              val protoAction = msg.injectAction.action
              env.injectAction(protoAction.toCore())
            }
          }
        }
        ClientMessage.PayloadCase.GET_STATE -> {
          synchronized(snapshotSendLock) {
            if (isStopped) return
            val peers =
              synchronized(subscriptionLock) {
                openConnections.filter { it != conn && it.isOpen && !it.hasBufferedData() }
              }
            if (!conn.isOpen && peers.isEmpty()) return
            val protoState = env.getDeviceState().toProto()
            val msgBytes =
              ServerMessage.newBuilder()
                .setState(protoState)
                .setIsGetStateResponse(true)
                .build()
                .toByteArray()
            if (conn.isOpen) {
              try {
                conn.send(msgBytes)
              } catch (_: WebsocketNotConnectedException) {
                // Requester disconnected concurrently; still fan out drained deltas to sibling
                // peers.
              }
            }
            if (peers.isNotEmpty()) {
              // Fan out the drained delta snapshot so sibling clients do not lose
              // destructive queue events (logs, accessibility events, audio).
              val broadcastBytes =
                ServerMessage.newBuilder().setState(protoState).build().toByteArray()
              for (peer in peers) {
                if (peer.isOpen && !peer.hasBufferedData()) {
                  try {
                    peer.send(broadcastBytes)
                  } catch (_: WebsocketNotConnectedException) {
                    // Peer disconnected concurrently during GET_STATE fanout.
                  }
                }
              }
            }
          }
        }
        else -> {
          sendError(conn, "Unsupported payload: ${msg.payloadCase}")
        }
      }
    } catch (e: Exception) {
      sendError(conn, "Error handling command: ${e.message}")
    }
  }

  private fun applyLatestSubscriptions() {
    synchronized(envUpdateLock) {
      val (epoch, signals) =
        synchronized(subscriptionLock) {
          if (isStopped || subscriptionEpoch <= lastAppliedEpoch) {
            return
          }
          subscriptionEpoch to mergedActiveSignalsLocked()
        }
      // Hold snapshotSendLock across env.updateSubscriptions() so trackers (e.g.
      // AccessibilityNodeInfo)
      // cannot be recycled concurrently with getDeviceState() + toProto().
      synchronized(snapshotSendLock) {
        if (isStopped) return
        env.updateSubscriptions(signals)
      }
      lastAppliedEpoch = epoch
    }
  }

  @GuardedBy("subscriptionLock")
  private fun mergedActiveSignalsLocked(): Set<DeviceSignal> {
    val merged = mutableSetOf<DeviceSignal>()
    for (signals in clientSubscriptions.values) {
      merged.addAll(signals)
    }
    return merged
  }

  private fun sendError(conn: WebSocket, errorMsg: String) {
    if (isStopped || !conn.isOpen) return
    try {
      val serverMsg =
        ServerMessage.newBuilder().setError(ErrorResponse.newBuilder().setMessage(errorMsg)).build()
      conn.send(serverMsg.toByteArray())
    } catch (_: Exception) {
      // Connection might be closed, ignore
    }
  }

  override fun stop() {
    isStopped = true
    var interrupted = false
    // Shut down the subscription executor first so any blocked updateSubscriptions() cannot
    // hold snapshotSendLock and stall stopStreaming()'s 1s join.
    subscriptionExecutor.shutdownNow()
    if (stopStreaming()) {
      interrupted = true
    }
    try {
      super.stop()
    } catch (_: InterruptedException) {
      interrupted = true
    } finally {
      // NOMUTANTS(SBR): Awaits daemon executor thread exit; worker lock completion already syncs at
      // env.close().
      try {
        // NOMUTANTS(SBR): Same awaitTermination guard as outer try block.
        subscriptionExecutor.awaitTermination(1, TimeUnit.SECONDS)
      } catch (_: InterruptedException) {
        interrupted = true
      }
      synchronized(subscriptionLock) {
        clientSubscriptions.clear()
        openConnections.clear()
        closedBeforeOpen.clear()
      }
      synchronized(actionLock) {
        synchronized(envUpdateLock) { synchronized(snapshotSendLock) { env.close() } }
      }
      if (interrupted) {
        Thread.currentThread().interrupt()
      }
    }
  }

  companion object {
    private const val TAG = "AndroidDeviceEnvWS"
  }
}
