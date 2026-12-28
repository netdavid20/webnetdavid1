package cu.todusweb

import android.util.Log
import java.io.InputStream
import java.io.OutputStream
import java.io.PipedInputStream
import java.io.PipedOutputStream
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

class TcpMux(private val sender: (ByteArray) -> Unit) {
    companion object { private const val TAG = "TcpMux" }

    private val nextId = AtomicInteger(1)
    private val streams = ConcurrentHashMap<Int, Stream>()

    inner class Stream(val id: Int, val hostPort: String) {
        val outputIn: PipedInputStream
        val outputOut: PipedOutputStream
        private val openedLatch = CountDownLatch(1)
        @Volatile var opened = false
        @Volatile var closed = false
        @Volatile var errMsg: String? = null

        init {
            outputIn = PipedInputStream(256 * 1024)
            outputOut = PipedOutputStream(outputIn)
        }

        fun inputStream(): InputStream = outputIn
        fun outputStream(): OutputStream = outputOut

        fun waitOpened(timeoutMs: Long = 15000): Boolean =
            openedLatch.await(timeoutMs, TimeUnit.MILLISECONDS)

        internal fun markOpened() { opened = true; openedLatch.countDown() }
        internal fun markError(msg: String) { errMsg = msg; openedLatch.countDown() }
    }

    fun open(hostPort: String): Stream {
        val id = nextId.getAndIncrement()
        val s = Stream(id, hostPort)
        streams[id] = s
        sender(TunnelProtocol.encodeOpen(id, hostPort))
        Log.d(TAG, "OPEN sid=$id target=$hostPort")
        return s
    }

    fun write(sid: Int, data: ByteArray) {
        for (frame in TunnelProtocol.chunked(sid, data)) sender(frame)
    }

    fun close(sid: Int) {
        streams.remove(sid)
        sender(TunnelProtocol.encodeClose(sid))
    }

    fun onFrame(f: TunnelProtocol.DecodedFrame) {
        val s = streams[f.streamId]
        when (f.type) {
            TunnelProtocol.FRAME_OPENED -> {
                Log.d(TAG, "OPENED sid=${f.streamId}")
                s?.markOpened()
            }
            TunnelProtocol.FRAME_DATA -> {
                if (s != null && !s.closed) {
                    try { s.outputOut.write(f.payload); s.outputOut.flush() }
                    catch (e: Exception) { Log.w(TAG, "DATA write: ${e.message}") }
                }
            }
            TunnelProtocol.FRAME_CLOSE -> {
                Log.d(TAG, "CLOSE sid=${f.streamId}")
                if (s != null) {
                    s.closed = true
                    try { s.outputOut.close() } catch (_: Exception) {}
                }
                streams.remove(f.streamId)
            }
            TunnelProtocol.FRAME_ERR -> {
                val code = if (f.payload.isNotEmpty()) f.payload[0] else 0
                val msg = if (f.payload.size > 1)
                    String(f.payload, 1, f.payload.size - 1, Charsets.UTF_8) else ""
                Log.w(TAG, "ERR sid=${f.streamId} code=$code msg=$msg")
                s?.markError(msg)
                if (s != null) {
                    s.closed = true
                    try { s.outputOut.close() } catch (_: Exception) {}
                }
                streams.remove(f.streamId)
            }
            TunnelProtocol.FRAME_PING -> sender(TunnelProtocol.encodePong())
        }
    }
}
