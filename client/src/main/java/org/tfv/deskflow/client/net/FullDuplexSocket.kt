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

@file:OptIn(ExperimentalAtomicApi::class)

package org.tfv.deskflow.client.net


import java.net.InetSocketAddress
import java.security.MessageDigest
import java.nio.ByteBuffer
import java.nio.channels.SelectionKey
import java.nio.channels.Selector
import java.nio.channels.SocketChannel
import java.util.concurrent.LinkedBlockingQueue
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLEngine
import javax.net.ssl.SSLEngineResult
import javax.net.ssl.SSLException
import javax.net.ssl.SSLSession
import javax.net.ssl.TrustManagerFactory
import javax.net.ssl.X509TrustManager
import java.security.cert.X509Certificate
import java.security.KeyStore
import kotlin.concurrent.atomics.AtomicBoolean
import kotlin.concurrent.atomics.ExperimentalAtomicApi
import org.tfv.deskflow.client.io.DynamicByteBuffer
import org.tfv.deskflow.client.util.AbstractDisposable
import org.tfv.deskflow.client.util.ISimpleEventEmitter
import org.tfv.deskflow.client.util.SimpleEventEmitter
import org.tfv.deskflow.client.util.logging.KLoggingManager

class FullDuplexSocket(
  private val host: String,
  private val port: Int,
  private val useTls: Boolean,
) :
  AbstractDisposable(),
  ISimpleEventEmitter<FullDuplexSocket.SocketEvent> by SimpleEventEmitter<
    SocketEvent
  >() {

  /** The socket channel used for communication */
  @Volatile private var channel: SocketChannel? = null

  /** Queue for outbound messages */
  private val outbound = LinkedBlockingQueue<ByteBuffer>()

  /** The thread that runs the socket connection */
  @Volatile private var thread: Thread? = null

  /** Lock to synchronize access to the socket thread */
  private val threadLock = Any()

  /** The selector used to manage the socket channel */
  @Volatile private var selector: Selector? = null

  // TLS support
  private var sslContext: SSLContext? = null
  private var sslEngine: SSLEngine? = null
  private var netOutBuffer: ByteBuffer? = null
  private var netInBuffer: ByteBuffer? = null
  private var appInBuffer: ByteBuffer? = null

  /** Check if the socket thread is running */
  val isRunning: Boolean
    get() = thread?.isAlive ?: false

  /** Check if the socket is connected. */
  val isConnected: Boolean
    get() = isRunning && channel?.isConnected ?: false

  /** Start the socket connection. */
  fun start() {
    log.trace { "Connecting to $host:$port" }
    synchronized(threadLock) {
      if (thread != null || isRunning) {
        return@start
      }
    }
    thread = Thread({ runLoop() }, FullDuplexSocket::class.java.simpleName)
    thread!!.start()
  }

  private val isStopped = AtomicBoolean(false)

  fun stop(skipEmit: Boolean = false) {
    synchronized(threadLock) {
      if (isStopped.exchange(true)) {
        log.warn { "Socket is already stopped" }
        return@stop
      }

      val thread = this.thread

      log.trace { "Interrupting socket" }
      try {
        thread?.interrupt()
      } catch (err: Exception) {}

      log.trace { "Joining socket" }
      try {
        // NOTE(DBY-W09 build): the read loop calls stop() on EOF. Joining itself would block
        // this thread forever, leaving the client stuck in a fake "connected" state.
        if (thread != Thread.currentThread()) {
          thread?.join()
        }
      } catch (err: Exception) {}
      this.thread = null

      val channel = channel
      if (channel != null) {
        if (channel.isConnected) {
          try {
            channel.close()
          } catch (err: Error) {}
        }
        this.channel = null
      }

      val selector = selector
      if (selector != null) {
        try {
          selector.close()
        } catch (err: Error) {}
        this.selector = null
      }

      log.trace { "Stopped socket" }
      if (!skipEmit) {
        emit(SocketEvent.DisconnectEvent(this))
      }
      this.clear()
    }
  }

  override fun onDispose() {
    clear()
    stop(true)
  }

  fun waitFor() {
    val thread = this.thread
    if (thread == null || !thread.isAlive) {
      return
    }
    thread.join()
  }

  fun send(data: ByteArray) {
    synchronized(threadLock) {
      if (!isRunning) {
        log.warn { "Socket is not running" }
        return
      }

      // Enqueue the next message
      outbound.put(ByteBuffer.wrap(data))
      // Only ask the selector for write-readiness while data is pending
      val sel = selector
      if (sel != null) {
        channel?.let { ch ->
          try {
            val k = ch.keyFor(sel)
            if (k != null && k.isValid) {
              k.interestOps(k.interestOps() or SelectionKey.OP_WRITE)
            }
          } catch (_: Exception) {}
        }
        sel.wakeup()
      }
    }

    log.trace { "Send message queued ${data.size}" }
  }

  @Throws(SSLException::class)
  private fun doHandshake(sc: SocketChannel, sel: Selector) {
    val sslEngine = sslEngine ?: throw SSLException("SSLEngine is null")
    val netInBuffer = netInBuffer ?: throw SSLException("netInBuffer is null")
    val netOutBuffer =
      netOutBuffer ?: throw SSLException("netOutBuffer is null")
    var hsStatus = sslEngine.handshakeStatus
    while (
      hsStatus != SSLEngineResult.HandshakeStatus.FINISHED &&
        hsStatus != SSLEngineResult.HandshakeStatus.NOT_HANDSHAKING
    ) {
      when (hsStatus) {
        SSLEngineResult.HandshakeStatus.NEED_UNWRAP -> {
          if (sc.read(netInBuffer) < 0)
            throw SSLException("Channel closed during handshake")
          netInBuffer.flip()
          val res = sslEngine.unwrap(netInBuffer, appInBuffer)
          netInBuffer.compact()
          hsStatus = res.handshakeStatus
        }
        SSLEngineResult.HandshakeStatus.NEED_WRAP -> {
          netOutBuffer.clear()
          val res = sslEngine.wrap(ByteBuffer.allocate(0), netOutBuffer)
          netOutBuffer.flip()
          while (netOutBuffer.hasRemaining()) sc.write(netOutBuffer)
          hsStatus = res.handshakeStatus
        }
        SSLEngineResult.HandshakeStatus.NEED_TASK -> {
          var task: Runnable? = sslEngine.delegatedTask
          while (task != null) {
            task.run()
            task = sslEngine.delegatedTask
          }
          hsStatus = sslEngine.handshakeStatus
        }
        else -> throw SSLException("Unexpected handshake status: $hsStatus")
      }
    }
  }

  private fun runLoop() {

    log.trace { "Socket thread started" }

    try {
      selector = Selector.open()
      val readBuffer = DynamicByteBuffer()
      val sel = selector!!

      channel =
        when {
          useTls -> {
            // Initialize SSL context and engine for client mode
            sslContext = SSLContext.getInstance("TLS")
            val sslContext = sslContext!!
            // Use Android's CA store by default; a configured leaf pin is an
            // explicit trust anchor for private or self-signed Deskflow servers.
            val trustFactory = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm())
            trustFactory.init(null as KeyStore?)
            val platformTrust = trustFactory.trustManagers.filterIsInstance<X509TrustManager>().first()
            val certificatePin = TlsIdentity.serverCertificatePin()?.filter(Char::isLetterOrDigit)?.lowercase()
            val trustManagers =
              if (certificatePin.isNullOrBlank()) arrayOf(platformTrust)
              else arrayOf(PinnedTrustManager(platformTrust, certificatePin))
            sslContext.init(TlsIdentity.keyManagers(), trustManagers, null)
            sslEngine = sslContext.createSSLEngine(host, port)
            val sslEngine = sslEngine!!
            sslEngine.useClientMode = true
            // Private/self-signed or CN-only certificates use the configured leaf pin.
            // Without a pin, retain standard CA-chain and HTTPS host-name verification.
            sslEngine.sslParameters = sslEngine.sslParameters.apply {
              endpointIdentificationAlgorithm = if (certificatePin.isNullOrBlank()) "HTTPS" else ""
            }

            sslEngine.beginHandshake()
            val session: SSLSession = sslEngine.session

            // Allocate buffers based on session sizes
            netOutBuffer = ByteBuffer.allocate(session.packetBufferSize)
            netInBuffer = ByteBuffer.allocate(session.packetBufferSize)
            appInBuffer = ByteBuffer.allocate(session.applicationBufferSize)

            // Open non-blocking channel for TLS handshake
            SocketChannel.open().apply {
              configureBlocking(false)
              connect(InetSocketAddress(host, port))
              register(sel, SelectionKey.OP_CONNECT)
            }
          }

          else ->
            SocketChannel.open().apply {
              configureBlocking(false)
              connect(InetSocketAddress(host, port))
              register(sel, SelectionKey.OP_CONNECT)
            }
        }
      while (!Thread.currentThread().isInterrupted) {
        // blocks until an event or wakeup()
        sel.select()

        // Get selected keys
        val iter = sel.selectedKeys().iterator()

        // Process selected keys
        while (iter.hasNext()) {
          val key = iter.next().also { iter.remove() }

          when {
            key.isConnectable -> {
              val sc = key.channel() as SocketChannel
              if (sc.finishConnect()) {
                if (useTls) {
                  doHandshake(sc, sel)
                }

                // NOTE(DBY-W09 build): only poll for writes while there is queued data.
                // A permanent OP_WRITE makes select() return immediately forever, which pins a
                // CPU core at 100% and heats the tablet.
                sc.register(sel, SelectionKey.OP_READ)
                emit(SocketEvent.ConnectEvent(this))
              }
            }

            key.isReadable -> {
              val sc = key.channel() as SocketChannel
              if (useTls) {
                val bytesRead = sc.read(netInBuffer)
                if (bytesRead > 0) {
                  val netInBuffer =
                    netInBuffer ?: throw SSLException("netInBuffer is null")
                  val appInBuffer =
                    appInBuffer ?: throw SSLException("appInBuffer is null")
                  val sslEngine =
                    sslEngine ?: throw SSLException("sslEngine is null")
                  netInBuffer.flip()
                  while (netInBuffer.hasRemaining()) {
                    val res = sslEngine.unwrap(netInBuffer, appInBuffer)
                    if (res.bytesProduced() > 0) {
                      appInBuffer.flip()
                      readBuffer.append(appInBuffer, appInBuffer.remaining())
                      appInBuffer.compact()
                    }
                    if (
                      res.handshakeStatus !=
                        SSLEngineResult.HandshakeStatus.NOT_HANDSHAKING
                    ) {
                      doHandshake(sc, sel)
                    }
                  }
                  netInBuffer.compact()
                  emit(SocketEvent.ReceiveEvent(readBuffer, this))
                } else if (bytesRead < 0) {
                  sc.close()
                  stop()
                }
              } else {
                // existing plaintext read logic
                val buf = ByteBuffer.allocate(4096)
                val bytes = sc.read(buf)
                if (bytes > 0) {
                  buf.flip()
                  readBuffer.append(buf, bytes)
                  emit(SocketEvent.ReceiveEvent(readBuffer, this))
                } else if (bytes < 0) {
                  sc.close()
                  stop()
                }
              }
            }

            key.isWritable -> {
              val sc = key.channel() as SocketChannel
              if (useTls) {
                val msg = outbound.poll()
                if (msg != null) {
                  val netOutBuffer =
                    netOutBuffer ?: throw SSLException("netOutBuffer is null")
                  val sslEngine =
                    sslEngine ?: throw SSLException("sslEngine is null")
                  netOutBuffer.clear()
                  val res = sslEngine.wrap(msg, netOutBuffer)
                  netOutBuffer.flip()
                  while (netOutBuffer.hasRemaining()) sc.write(netOutBuffer)
                  if (msg.hasRemaining()) outbound.put(msg)
                  if (
                    res.handshakeStatus !=
                      SSLEngineResult.HandshakeStatus.NOT_HANDSHAKING
                  ) {
                    doHandshake(sc, sel)
                  }
                }
              } else { // Drain one message at a time
                val msg = outbound.poll()

                if (msg != null) {
                  log.trace { "Writing ${msg.remaining()} bytes" }
                  sc.write(msg) // If not fully written, put remainder back
                  if (msg.hasRemaining()) {
                    outbound.put(msg)
                  }
                }
              }

              if (outbound.isEmpty()) {
                key.interestOps(key.interestOps() and SelectionKey.OP_WRITE.inv())
              }
            }
          }
        }
      }
    } catch (err: Exception) {
      log.warn(err) { "Error in socket thread" }
      emit(SocketEvent.ErrorEvent(err, this))
      try {
        dispose()
      } catch (_: Exception) {}
    }
  }

  sealed class SocketEvent() {
    data class ConnectEvent(val socket: FullDuplexSocket) : SocketEvent()

    data class DisconnectEvent(val socket: FullDuplexSocket) : SocketEvent()

    data class ReceiveEvent(
      val buf: DynamicByteBuffer,
      val socket: FullDuplexSocket,
    ) : SocketEvent()

    data class ErrorEvent(val err: Exception, val socket: FullDuplexSocket) :
      SocketEvent()
  }

  companion object {

    private val log =
      KLoggingManager.logger(FullDuplexSocket::class.java.simpleName)


  }

  private class PinnedTrustManager(
    private val delegate: X509TrustManager,
    private val expectedPin: String,
  ) : X509TrustManager {
    override fun checkServerTrusted(chain: Array<X509Certificate>, authType: String) {
      val leaf = chain.firstOrNull()
        ?: throw java.security.cert.CertificateException("Deskflow server sent an empty certificate chain")
      leaf.checkValidity()
      val actual = MessageDigest.getInstance("SHA-256").digest(leaf.encoded)
        .joinToString("") { "%02x".format(it) }
      if (!MessageDigest.isEqual(actual.toByteArray(), expectedPin.toByteArray())) {
        throw java.security.cert.CertificateException("Deskflow server certificate pin mismatch")
      }
    }

    override fun checkClientTrusted(chain: Array<X509Certificate>, authType: String) =
      delegate.checkClientTrusted(chain, authType)

    override fun getAcceptedIssuers(): Array<X509Certificate> = delegate.acceptedIssuers
  }

}
