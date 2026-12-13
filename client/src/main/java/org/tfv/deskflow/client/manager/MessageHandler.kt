/*
 * MIT License
 *
 * Copyright (c) 2025 Jonathan Glanz
 *
 * Permission is hereby granted, free of charge, to any person obtaining a copy
 * of this software and associated documentation files (the "Software"), to deal
 * in the Software without restriction, including without limitation the rights
 * to use, copy, modify, merge, publish, distribute, sublicense, and/or sell
 * copies of the Software, and to permit persons to whom the Software is
 * furnished to do so, subject to the following conditions:
 *
 * The above copyright notice and this permission notice shall be included in all
 * copies or substantial portions of the Software.
 *
 * THE SOFTWARE IS PROVIDED "AS IS", WITHOUT WARRANTY OF ANY KIND, EXPRESS OR
 * IMPLIED, INCLUDING BUT NOT LIMITED TO THE WARRANTIES OF MERCHANTABILITY,
 * FITNESS FOR A PARTICULAR PURPOSE AND NONINFRINGEMENT. IN NO EVENT SHALL THE
 * AUTHORS OR COPYRIGHT HOLDERS BE LIABLE FOR ANY CLAIM, DAMAGES OR OTHER
 * LIABILITY, WHETHER IN AN ACTION OF CONTRACT, TORT OR OTHERWISE, ARISING FROM,
 * OUT OF OR IN CONNECTION WITH THE SOFTWARE OR THE USE OR OTHER DEALINGS IN THE
 * SOFTWARE.
 */

package org.tfv.deskflow.client.manager

import arrow.core.raise.catch
import java.util.concurrent.Callable
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.TimeUnit
import org.tfv.deskflow.client.ClientEventBus
import org.tfv.deskflow.client.events.ClientEvent
import org.tfv.deskflow.client.events.KeyboardEvent
import org.tfv.deskflow.client.events.MessagesEvent
import org.tfv.deskflow.client.events.MouseEvent
import org.tfv.deskflow.client.events.ScreenEvent
import org.tfv.deskflow.client.io.msgs.*
import org.tfv.deskflow.client.models.ServerTarget
import org.tfv.deskflow.client.net.FullDuplexSocket
import org.tfv.deskflow.client.util.AbstractDisposable
import org.tfv.deskflow.client.util.logging.KLoggingManager

class MessageHandler(
  private val socket: FullDuplexSocket,
  private val target: ServerTarget,
) : AbstractDisposable() {

  @Volatile
  var isScreenActive: Boolean = false
    private set

  private var keepAliveServerTimestamp: Long = 0L
  private var keepAliveFuture: ScheduledFuture<Void>? = null

  val screenName: String
    get() = target.screenName

  val screenSize: Pair<Int, Int>
    get() = Pair(target.width, target.height)

  private val clipboardReceiveManager = ClipboardReceiveManager()

  private val messageExecutor = Executors.newSingleThreadExecutor()
  private val scheduledExecutor = Executors.newScheduledThreadPool(1)

  /** Rolling per-type message counters, reported periodically so we can see what actually arrives. */
  private val messageCounts = java.util.concurrent.ConcurrentHashMap<String, Int>()
  @Volatile private var lastStatsAt = System.currentTimeMillis()
  private var sentMessages = 0
  private var receivedMessages = 0

  private fun countMessage(type: MessageType) {
    receivedMessages += 1
    messageCounts.merge(type.value, 1) { a, b -> a + b }
    val now = System.currentTimeMillis()
    if (now - lastStatsAt >= 5000L) {
      lastStatsAt = now
      val snapshot = messageCounts.entries.joinToString(" ") { "${it.key}=${it.value}" }
      messageCounts.clear()
      log.info {
        "proto stats: received=$receivedMessages sent=$sentMessages screenActive=$isScreenActive " +
          "[$snapshot]"
      }
    }
  }

  init {
    ClientEventBus.on(this::onClientEvent)
    scheduledExecutor.scheduleWithFixedDelay(
      {
        try {
          log.info {
            "proto heartbeat: received=$receivedMessages sent=$sentMessages " +
              "connected=$isConnected screenActive=$isScreenActive " +
              "target=${target.address}:${target.port} screen=${screenName} " +
              "size=${screenSize.first}x${screenSize.second} " +
              "msSinceKeepAlive=${if (keepAliveServerTimestamp > 0L) System.currentTimeMillis() - keepAliveServerTimestamp else -1L}"
          }
        } catch (_: Throwable) {}
      },
      5,
      15,
      TimeUnit.SECONDS,
    )
  }

  /** Event handler, listens specifically for MessagesEvent */
  private fun onClientEvent(event: ClientEvent) {
    when (event) {
      is MessagesEvent -> {
        log.trace { "MessagesEvent(size=${event.messages.size})" }
        onMessages(event.messages)
      }
    }
  }

  /** Called on dispose to clean up resources. */
  override fun onDispose() {
    ClientEventBus.off(this::onClientEvent)
    // cancelKeepAliveCheck() takes this lock, so the executors must be shut down *outside* it:
    // awaiting termination while holding the lock made the scheduled task block on that same lock
    // until awaitTermination timed out, and the old handler then kept running - two live handlers
    // meant two Deskflow connections and two bridge clients at once.
    cancelKeepAliveCheck(true)
    val executors = listOf(scheduledExecutor, messageExecutor).filter { !it.isShutdown }
    executors.forEach { it.shutdownNow() }
    executors.forEach {
      try {
        it.awaitTermination(2, TimeUnit.SECONDS)
      } catch (_: InterruptedException) {
        Thread.currentThread().interrupt()
      }
    }
  }

  private val isConnected: Boolean
    get() = socket.isConnected

  fun sendMessage(message: Message) {
    val socket = this.socket
    if (!isConnected) {
      log.warn { "Socket is not connected, ignoring message" }
      return
    }

    val buf = message.toBytes()
    sentMessages += 1
    log.trace { "Sending ${message.type.value} (${buf.size} bytes)" }
    socket.send(buf)
  }

  /** Handles incoming messages from the server (Deskflow Server Daemon). */
  private fun onMessages(messages: List<Message>) {
    synchronized(this) {
      if (messageExecutor.isShutdown) {
        log.warn { "Message executor is shutdown, ignoring messages" }
        return
      }
      messageExecutor.submit { messages.forEach { message -> handle(message) } }
    }
  }

  private fun handle(message: Message) {
    countMessage(message.type)
    log.trace { "Received message: $message" }
    when (message) {
      is HelloMessage -> {
        log.trace { "Hello message: $message" }
        val helloBackMessage = HelloBackMessage(1, 6, screenName)

        sendMessage(helloBackMessage)
      }

      is HelloBackMessage -> {
        log.warn { "Should not be received by the client ${message.type}" }
      }

      is KeepAliveMessage -> {
        log.trace {
          "CALV: Keep alive received, updating timestamp and responding"
        }
        keepAliveServerTimestamp = System.currentTimeMillis()
        sendKeepAlive()
      }

      is NoOpMessage -> {
        log.error { "Needs to be implemented: ${message.type}" }
      }

      is CloseMessage -> {
        socket.close()
      }

      is EnterMessage -> {
        log.info { "Entered client screen" }
        isScreenActive = true
        ClipboardSendManager.clearPendingClipboardDataMessages()
        ClientEventBus.emit(ScreenEvent.Enter)
      }

      is LeaveMessage -> {
        log.info { "Left client screen" }
        isScreenActive = false
        val pendingClipboardDataMessages =
          ClipboardSendManager.popPendingClipboardDataMessages()
        pendingClipboardDataMessages?.forEach { sendMessage(it) }
        ClientEventBus.emit(ScreenEvent.Leave)
      }

      is ClipboardMessage -> {
        log.info {
          "Grab Clipboard (id=${message.id},sequenceNumber=${message.sequenceNumber})"
        }
        ClipboardSendManager.receivedSequenceNumber(message.sequenceNumber)
      }

      is ClipboardDataMessage -> {
        log.info {
          "Clipboard Data (id=${message.id},sequenceNumber=${message.sequenceNumber},marker=${message.marker})"
        }

        ClipboardSendManager.receivedSequenceNumber(message.sequenceNumber)
        if (isScreenActive) clipboardReceiveManager.submitMessage(message)
        else clipboardReceiveManager.reset()
      }

      is ScreenSaverMessage -> {
        log.error { "Needs to be implemented: ${message.type.name}" }
      }

      is ResetOptionsMessage -> {
        resetOptions()
      }

      is InfoAckMessage -> {
        ClientEventBus.emit(ScreenEvent.AckReceived)
      }

      is KeyDownMessage -> {
        ClientEventBus.emit(
          KeyboardEvent.down(message.id, message.button, message.mask)
        )
      }
      is KeyRepeatMessage -> {
        ClientEventBus.emit(
          KeyboardEvent.repeat(
            message.id,
            message.button,
            message.mask,
            message.count,
          )
        )
      }

      is KeyUpMessage -> {
        ClientEventBus.emit(
          KeyboardEvent.up(message.id, message.button, message.mask)
        )
      }

      is MouseDownMessage -> {
        ClientEventBus.emit(MouseEvent.down(message.buttonId))
      }

      is MouseUpMessage -> {
        ClientEventBus.emit(MouseEvent.up(message.buttonId))
      }

      is MouseMoveMessage -> {
        ClientEventBus.emit(
          MouseEvent.move(message.x.toInt(), message.y.toInt())
        )
      }

      is MouseRelMoveMessage -> {
        ClientEventBus.emit(
          MouseEvent.moveRelative(message.x.toInt(), message.y.toInt())
        )
      }

      is MouseWheelMessage -> {
        ClientEventBus.emit(
          MouseEvent.wheel(message.xDelta.toInt(), message.yDelta.toInt())
        )
      }

      is InfoMessage -> {
        log.warn { "Should not receive: ${message.type.name}" }
      }

      is SetOptionsMessage -> {
        log.warn {
          "TODO: determine if set options handling is needed ${message.type.name}"
        }
      }

      is QueryInfoMessage -> {
        sendInfo()
      }

      is IncompatibleMessage -> {
        log.error { "Needs to be implemented: ${message.type.name}" }
      }

      is BusyMessage -> {
          log.warn { "BUSY MESSAGE RECEIVED, RESET CONNECTION??" }
      //log.warn { "BUSY MESSAGE RECEIVED, RESETTING CONNECTION" }
        //socket.dispose()
      }

      is UnknownMessage -> {
        log.error { "Needs to be implemented: ${message.type.name}" }
      }

      is BadMessage -> {
        log.error { "Needs to be implemented: ${message.type.name}" }
      }

      else -> {
        log.warn { "Unknown message type: ${message.type.name}" }
      }
    }
  }

  fun getInfoMessage(): InfoMessage {
    val screenSize = screenSize
    return InfoMessage(
      0, // X - Position on client system?
      0, // Y - Position on client system?
      screenSize.first.toShort(),
      screenSize.second.toShort(),
      0, // Legacy data, not used according to deskflow core project
      0, // Cursor X
      0, // Cursor Y
    )
  }

  private fun sendKeepAlive() {
    sendMessage(KeepAliveMessage())
  }

  private fun resetOptions() {
    sendKeepAlive()
    scheduleKeepAliveCheck()
  }

  private fun cancelKeepAliveCheck(force: Boolean = false): Boolean {
    synchronized(this) {
      val currentKeepAliveFuture = keepAliveFuture
      if (currentKeepAliveFuture != null) {
        if (
          !currentKeepAliveFuture.isDone &&
            !currentKeepAliveFuture.cancel(force)
        ) {
          log.warn {
            "Keep alive already running, it will reschedule itself when complete"
          }
          return false
        }

        keepAliveFuture = null
      }
      return true
    }
  }

  private val keepAliveRunnable =
    Callable<Void> {
      val milliSinceLastKeepAlive =
        System.currentTimeMillis() - keepAliveServerTimestamp
      if (
        keepAliveServerTimestamp > 0L &&
          milliSinceLastKeepAlive > KEEP_ALIVE_TIMEOUT
      ) {
        // The server sends CALV every "heartbeat" ms (5s in our config), so a long silence means
        // the socket is dead even though the local side still believes it is connected: the
        // Wi-Fi may have dropped while the tablet slept, and the read loop never sees the close.
        // Without this the app stays in a zombie "connected" state and the pointer never arrives.
        log.warn {
          "No traffic from server for ${milliSinceLastKeepAlive}ms, forcing a reconnect"
        }
        try {
          socket.close()
        } catch (e: Exception) {
          log.warn { "Failed to close the stalled socket: $e" }
        }
        return@Callable null
      }

      scheduleKeepAliveCheck()
      return@Callable null
    }

  private fun scheduleKeepAliveCheck() {
    synchronized(this) {
      if (!cancelKeepAliveCheck() || scheduledExecutor.isShutdown) {
        return
      }

      if (!isConnected) {
        log.warn { "Not connected, keep alive will not be scheduled" }
        return
      }

      keepAliveFuture =
        scheduledExecutor.schedule(
          keepAliveRunnable,
          10000,
          TimeUnit.MILLISECONDS,
        )
    }
  }

  private fun sendInfo() {
    sendMessage(getInfoMessage())
  }

  companion object {
    // The server sends CALV every "heartbeat" ms (5s in our config). Four missed heartbeats mean
  // the link is gone, and waiting longer leaves the app in a zombie connected state.
  // Deskflow only sends CALV regularly to the screen that is in use, so an idle client can be
  // silent for a minute or two. Two minutes is long enough to avoid churn while still catching a
  // socket that died while the tablet slept.
  private const val KEEP_ALIVE_TIMEOUT: Long = 120000L
    private val log =
      KLoggingManager.forwardingLogger(MessageHandler::class.java.simpleName)
  }
}
