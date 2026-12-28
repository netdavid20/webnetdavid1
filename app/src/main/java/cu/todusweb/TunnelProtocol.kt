package cu.todusweb

import java.nio.ByteBuffer

object TunnelProtocol {
    const val FRAME_OPEN: Byte = 0
    const val FRAME_DATA: Byte = 1
    const val FRAME_CLOSE: Byte = 2
    const val FRAME_ERR: Byte = 3
    const val FRAME_OPENED: Byte = 4
    const val FRAME_PING: Byte = 5
    const val FRAME_PONG: Byte = 6

    const val CTRL_STREAM_ID = 0
    const val MAX_PAYLOAD = 16384
    const val HEADER_LEN = 7

    fun encodeFrame(type: Byte, streamId: Int, payload: ByteArray): ByteArray {
        val n = minOf(payload.size, 0xFFFF)
        val out = ByteArray(HEADER_LEN + n)
        out[0] = type
        ByteBuffer.wrap(out, 1, 4).putInt(streamId)
        ByteBuffer.wrap(out, 5, 2).putShort(n.toShort())
        System.arraycopy(payload, 0, out, HEADER_LEN, n)
        return out
    }

    fun encodeOpen(streamId: Int, hostPort: String): ByteArray =
        encodeFrame(FRAME_OPEN, streamId, hostPort.toByteArray(Charsets.UTF_8))

    fun encodeData(streamId: Int, data: ByteArray): ByteArray =
        encodeFrame(FRAME_DATA, streamId, data)

    fun encodeClose(streamId: Int): ByteArray =
        encodeFrame(FRAME_CLOSE, streamId, ByteArray(0))

    fun encodePing(): ByteArray = encodeFrame(FRAME_PING, CTRL_STREAM_ID, ByteArray(0))
    fun encodePong(): ByteArray = encodeFrame(FRAME_PONG, CTRL_STREAM_ID, ByteArray(0))

    data class DecodedFrame(val type: Byte, val streamId: Int, val payload: ByteArray, val consumed: Int)

    fun decodeFrame(buf: ByteArray, offset: Int = 0): DecodedFrame? {
        if (buf.size - offset < HEADER_LEN) return null
        val bb = ByteBuffer.wrap(buf, offset, buf.size - offset)
        val type = bb.get()
        val streamId = bb.getInt()
        val plen = bb.getShort().toInt() and 0xFFFF
        if (buf.size - offset < HEADER_LEN + plen) return null
        val payload = ByteArray(plen)
        System.arraycopy(buf, offset + HEADER_LEN, payload, 0, plen)
        return DecodedFrame(type, streamId, payload, HEADER_LEN + plen)
    }

    fun chunked(streamId: Int, data: ByteArray): List<ByteArray> {
        if (data.isEmpty()) return listOf(encodeData(streamId, ByteArray(0)))
        val out = ArrayList<ByteArray>()
        var start = 0
        while (start < data.size) {
            val end = minOf(start + MAX_PAYLOAD, data.size)
            out.add(encodeData(streamId, data.copyOfRange(start, end)))
            start = end
        }
        return out
    }
}
