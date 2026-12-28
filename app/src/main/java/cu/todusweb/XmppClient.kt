package cu.todusweb

import android.util.Log
import java.io.BufferedInputStream
import java.io.OutputStream
import java.net.Socket
import java.security.MessageDigest
import java.security.cert.X509Certificate
import java.util.Base64
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLSocket
import javax.net.ssl.TrustManager
import javax.net.ssl.X509TrustManager
import kotlin.random.Random

class XmppClient(
    private val phone: String,
    private val token: String,
    private val onMessage: (String) -> Unit,
    private val onClosed: () -> Unit
) {
    companion object {
        private const val TAG = "XmppClient"
        private const val HOST = "im.todus.cu"
        private const val PORT = 1756
    }

    private var socket: SSLSocket? = null
    private var out: OutputStream? = null
    private var readerThread: Thread? = null
    private var heartbeatThread: Thread? = null
    @Volatile private var running = false
    @Volatile private var dead = false
    private var input: BufferedInputStream? = null

    val jid: String get() = normalize(phone) + "@im.todus.cu"

    private fun normalize(p: String): String {
        val c = p.filter { it.isDigit() }
        return when {
            c.length == 10 && c.startsWith("53") -> c
            c.length == 12 && c.startsWith("53") -> c.substring(2)
            else -> c
        }
    }

    private fun md5Hex(s: String): String {
        val md = MessageDigest.getInstance("MD5")
        return md.digest(s.toByteArray()).joinToString("") { "%02x".format(it) }
    }

    private fun randomId(n: Int): String {
        val chars = "abcdefghijklmnopqrstuvwxyzABCDEFGHIJKLMNOPQRSTUVWXYZ0123456789"
        return (1..n).map { chars[Random.nextInt(chars.length)] }.joinToString("")
    }

    private fun escapeXml(s: String): String = s
        .replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;")
        .replace("'", "&apos;").replace("\"", "&quot;")

    private fun unescapeXml(s: String): String = s
        .replace("&amp;", "&").replace("&lt;", "<").replace("&gt;", ">")
        .replace("&apos;", "'").replace("&quot;", "\"")

    fun connect() {
        running = true
        dead = false
        val ctx = SSLContext.getInstance("TLS")
        ctx.init(null, arrayOf<TrustManager>(object : X509TrustManager {
            override fun checkClientTrusted(chain: Array<X509Certificate>, authType: String) {}
            override fun checkServerTrusted(chain: Array<X509Certificate>, authType: String) {}
            override fun getAcceptedIssuers(): Array<X509Certificate> = emptyArray()
        }), null)

        val raw = Socket()
        raw.connect(java.net.InetSocketAddress(HOST, PORT), 15000)
        socket = ctx.socketFactory.createSocket(raw, HOST, PORT, true) as SSLSocket
        socket!!.startHandshake()
        out = socket!!.outputStream
        input = BufferedInputStream(socket!!.inputStream)

        handshake()

        readerThread = Thread { readLoop() }.apply { isDaemon = true; start() }
        heartbeatThread = Thread { heartbeatLoop() }.apply { isDaemon = true; start() }
    }

    private fun writeRaw(s: String) {
        synchronized(this) {
            out?.write(s.toByteArray(Charsets.UTF_8))
            out?.flush()
        }
    }

    private fun readUntil(terminator: String): String {
        val buf = StringBuilder()
        val deadline = System.currentTimeMillis() + 15000
        while (System.currentTimeMillis() < deadline) {
            if (input!!.available() == 0) { Thread.sleep(30); continue }
            val b = input!!.read()
            if (b == -1) break
            buf.append(b.toChar())
            if (buf.toString().contains(terminator)) return buf.toString()
        }
        throw RuntimeException("timeout esperando $terminator")
    }

    private fun readUntilAny(vararg terminators: String): String {
        val buf = StringBuilder()
        val deadline = System.currentTimeMillis() + 15000
        while (System.currentTimeMillis() < deadline) {
            if (input!!.available() == 0) { Thread.sleep(30); continue }
            val b = input!!.read()
            if (b == -1) break
            buf.append(b.toChar())
            val s = buf.toString()
            for (t in terminators) if (s.contains(t)) return s
        }
        throw RuntimeException("timeout esperando $terminators")
    }

    private fun handshake() {
        val phone10 = normalize(phone)
        writeRaw("<stream:stream xmlns='jc' o='im.todus.cu' xmlns:stream='x1' v='1.0'>")
        readUntil("<stream:features>")

        val authBytes = byteArrayOf(0) + phone10.toByteArray() + byteArrayOf(0) + token.toByteArray()
        val b64 = Base64.getEncoder().encodeToString(authBytes)
        writeRaw("<ah xmlns='ah:ns' e='PLAIN'>$b64</ah>")
        val resp = readUntilAny("<ok", "<not-authorized", "<failure")
        if (resp.contains("<not-authorized") || resp.contains("<failure")) {
            throw RuntimeException("XMPP auth rechazada")
        }

        writeRaw("<stream:stream xmlns='jc' o='im.todus.cu' xmlns:stream='x1' v='1.0'>")
        readUntil("<stream:features>")

        val resource = md5Hex(phone10) + "_Android"
        writeRaw("<iq i='${randomId(12)}' t='set'><b1 xmlns='x4'><re>$resource</re></b1></iq>")
        readUntil("</iq>")

        writeRaw("<p/>")
    }

    private fun readLoop() {
        val accum = StringBuilder()
        while (running) {
            try {
                val b = input!!.read()
                if (b == -1) break
                val c = b.toChar()
                if ((c == ' ' || c == '\n' || c == '\r' || c == '\t') && accum.isEmpty()) continue
                accum.append(c)
                while (true) {
                    val (stanza, rest) = extractStanza(accum.toString()) ?: break
                    accum.setLength(0)
                    accum.append(rest)
                    dispatch(stanza)
                }
            } catch (e: Exception) {
                if (running) markDead()
                break
            }
        }
    }

    private fun extractStanza(s: String): Pair<String, String>? {
        val start = s.indexOf('<')
        if (start < 0) return null
        val after = s.substring(start)
        val sc = after.indexOf("/>")
        if (sc >= 0) {
            val gt = after.indexOf('>')
            if (gt < 0 || sc < gt) {
                val total = sc + 2
                return after.substring(0, total) to (s.substring(0, start) + after.substring(total))
            }
        }
        val closeOpen = after.indexOf('>')
        if (closeOpen < 0) return null
        var tagName = after.substring(1, closeOpen).substringBefore(' ').substringBefore('\t').removeSuffix("/")
        val closeTag = "</$tagName>"
        val end = after.indexOf(closeTag)
        if (end < 0) return null
        val total = end + closeTag.length
        return after.substring(0, total) to (s.substring(0, start) + after.substring(total))
    }

    private fun dispatch(stanza: String) {
        if (stanza.startsWith("<m ") || stanza.startsWith("<m>")) {
            val body = extractMessageBody(stanza)
            if (body.isNotEmpty()) onMessage(body)
        }
    }

    private fun extractMessageBody(stanza: String): String {
        val start = stanza.indexOf("<b")
        if (start < 0) return ""
        val gt = stanza.indexOf('>', start)
        if (gt < 0) return ""
        if (stanza.substring(start, gt + 1).endsWith("/>")) return ""
        val content = stanza.substring(gt + 1)
        var depth = 1
        var idx = 0
        while (idx < content.length) {
            val nextOpen = content.indexOf("<b", idx)
            val nextClose = content.indexOf("</b>", idx)
            if (nextClose < 0) break
            if (nextOpen >= 0 && nextOpen < nextClose) { depth++; idx = nextOpen + 2; continue }
            depth--
            if (depth == 0) return unescapeXml(content.substring(0, idx + nextClose))
            idx = nextClose + 4
        }
        return unescapeXml(content)
    }

    private fun heartbeatLoop() {
        while (running) {
            try {
                Thread.sleep(45000)
                if (!running) break
                writeRaw(" ")
            } catch (e: Exception) {
                markDead(); break
            }
        }
    }

    private fun markDead() {
        if (dead) return
        dead = true; running = false
        try { socket?.close() } catch (_: Exception) {}
        onClosed()
    }

    fun sendMessage(toJID: String, body: String) {
        val id = randomId(16)
        val stanza = "<m o='$toJID' t='c' i='$id' xmlns='jc'>" +
                "<k xmlns='x8'/>" +
                "<b>${escapeXml(body)}</b>" +
                "</m>"
        writeRaw(stanza)
    }

    fun close() {
        running = false
        try { socket?.close() } catch (_: Exception) {}
        markDead()
    }
}
