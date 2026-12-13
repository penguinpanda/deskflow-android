package org.tfv.deskflow.services

import java.io.PrintWriter
import java.io.BufferedReader
import java.io.InputStreamReader
import java.net.InetSocketAddress
import java.net.Socket
import org.tfv.deskflow.client.util.logging.KLoggingManager

/**
 * 连接到本机的 UHID 桥接进程（127.0.0.1:24801）。
 *
 * 桥接进程用 adb 以 shell 身份运行，在 /dev/uhid 上创建一个虚拟 USB 鼠标+键盘。
 * 一旦连上，输入事件就走真正的 HID 栈：系统光标、原生拖拽/滚轮、原生按键，
 * 不再依赖无障碍手势注入。
 */
class UhidBridgeClient {

  companion object {
    private val log = KLoggingManager.logger("UhidBridge")
    private const val HOST = "127.0.0.1"
    private const val PORT = 24801
    private const val RECONNECT_MS = 2000L
  }

  @Volatile private var socket: Socket? = null
  @Volatile private var writer: PrintWriter? = null
  @Volatile private var running = false
  private var connectThread: Thread? = null
  private var readerThread: Thread? = null

  val isConnected: Boolean
    get() = socket?.isConnected == true && writer != null

  fun start() {
    if (running) return
    running = true
    connectThread =
      Thread({ connectLoop() }, "uhid-bridge-client").apply {
        isDaemon = true
        start()
      }
  }

  fun stop() {
    running = false
    closeQuietly()
    connectThread?.interrupt()
    connectThread = null
  }

  private fun connectLoop() {
    while (running) {
      if (!isConnected) connect()
      try {
        Thread.sleep(RECONNECT_MS)
      } catch (err: InterruptedException) {
        return
      }
    }
  }

  private fun connect() {
    try {
      val candidate = Socket()
      candidate.connect(InetSocketAddress(HOST, PORT), 800)
      candidate.soTimeout = 1500
      val input = BufferedReader(InputStreamReader(candidate.getInputStream(), Charsets.UTF_8))
      if (input.readLine() != "READY") throw IllegalStateException("UHID bridge did not report READY")
      candidate.soTimeout = 0
      socket = candidate
      writer = PrintWriter(candidate.getOutputStream(), true)
      // Socket.isConnected() stays true after the peer goes away, so a reader is the only reliable
      // way to notice that the bridge died. Without it the client keeps "connected" to a dead
      // socket and never reconnects when the bridge is restarted.
      readerThread =
        Thread({
          try {
            while (input.readLine() != null) { /* wait for bridge closure */ }
          } catch (_: Exception) {
            // treated as a disconnect below
          } finally {
            if (socket === candidate) {
              log.warn { "UHID bridge went away, reconnecting" }
              closeQuietly()
            }
          }
        }, "uhid-bridge-reader").apply {
          isDaemon = true
          start()
        }
      log.info { "UHID bridge connected on $HOST:$PORT" }
    } catch (err: Exception) {
      log.debug { "UHID bridge unavailable: ${err.message}" }
      closeQuietly()
    }
  }

  private fun closeQuietly() {
    try {
      writer?.close()
    } catch (_: Exception) {}
    try {
      socket?.close()
    } catch (_: Exception) {}
    writer = null
    socket = null
  }

  @Synchronized
  private fun send(command: String) {
    val current = writer ?: return
    if (current.checkError()) {
      closeQuietly()
      return
    }
    current.println(command)
    if (current.checkError()) closeQuietly()
  }

  fun moveTo(x: Int, y: Int) = send("M $x $y")

  fun button(button: Int, down: Boolean) = send("B $button ${if (down) 1 else 0}")

  fun wheel(delta: Int) = send("W $delta")

  fun modifiers(mask: Int) = send("KM $mask")

  fun key(usage: Int, down: Boolean) = send(if (down) "KD $usage" else "KU $usage")
}
