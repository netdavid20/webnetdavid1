package cu.todusweb

import android.content.Context
import android.util.Log
import org.json.JSONObject
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

class Signaling(
    private val context: Context,
    private val apkPhone: String,
    private val serverPhone: String,
    private val log: (String) -> Unit,
    private val onTunnelReady: (TcpMux) -> Unit,
    private val onTunnelClosed: () -> Unit,
    private val onError: (String) -> Unit = {}
) {
    companion object { private const val TAG = "Signaling" }

    private var auth: TodusAuth? = null
    private var xmpp: XmppClient? = null
    private var tunnel: WebRtcTunnel? = null
    private var mux: TcpMux? = null

    @Volatile private var acceptedLatch = CountDownLatch(1)
    @Volatile private var answeredLatch = CountDownLatch(1)
    @Volatile private var acceptedServerPhone: String? = null
    @Volatile private var acceptedTurn: TurnCreds? = null
    @Volatile private var answerSdp: String? = null
    @Volatile private var serverJid: String? = null
    @Volatile private var running = false

    fun start() {
        running = true
        Thread {
            try {
                auth = TodusAuth()
                log("🔐 Login como $apkPhone...")
                val jwt = auth!!.login(apkPhone)
                log("✅ JWT obtenido")

                log("🔌 Conectando XMPP...")
                xmpp = XmppClient(apkPhone, jwt,
                    onMessage = { handleMessage(it) },
                    onClosed = {
                        log("❌ XMPP cerrado")
                        if (running) onTunnelClosed()
                    })
                xmpp!!.connect()
                log("✅ XMPP conectado")

                val serverJidFull = serverPhone + "@im.todus.cu"
                log("📞 CALL a $serverJidFull")
                xmpp!!.sendMessage(serverJidFull, "CALL:$apkPhone")

                if (!acceptedLatch.await(60, TimeUnit.SECONDS)) {
                    onError("Timeout esperando ACCEPT"); return@Thread
                }
                val srv = acceptedServerPhone
                val turn = acceptedTurn
                if (srv == null || turn == null) {
                    onError("Servidor ocupado"); return@Thread
                }
                log("✅ ACCEPT: server=$srv")

                // Declarar var t antes del lambda para que sea accesible
                var t: WebRtcTunnel? = null
                t = WebRtcTunnel(
                    context = context,
                    onOpen = {
                        log("✅ DataChannel ABIERTO")
                        val m = TcpMux { frame -> t?.sendFrame(frame) ?: false }
                        mux = m
                        onTunnelReady(m)
                    },
                    onClose = {
                        log("❌ DataChannel cerrado")
                        if (running) onTunnelClosed()
                    },
                    onFrame = { bytes ->
                        var off = 0
                        while (off < bytes.size) {
                            val f = TunnelProtocol.decodeFrame(bytes, off) ?: break
                            off += f.consumed
                            mux?.onFrame(f)
                        }
                    }
                )
                tunnel = t

                log("📡 Creando OFFER...")
                val offerSdp = t.createOffer(turn)
                log("📤 OFFER (${offerSdp.length} chars)")
                val targetJid = serverJid ?: (serverPhone + "@im.todus.cu")
                xmpp!!.sendMessage(targetJid, "OFFER:$offerSdp")

                if (!answeredLatch.await(60, TimeUnit.SECONDS)) {
                    onError("Timeout esperando ANSWER"); return@Thread
                }
                log("📥 ANSWER recibido")
                t.setRemoteAnswer(answerSdp!!)

                log("⏳ Esperando DataChannel...")
                if (!t.waitDataChannelOpen(60)) {
                    onError("DataChannel no abrió")
                }
            } catch (e: Exception) {
                Log.e(TAG, "error", e)
                onError(e.message ?: "error desconocido")
            }
        }.start()
    }

    private fun handleMessage(msg: String) {
        when {
            msg.startsWith("ACCEPT:") -> {
                try {
                    val j = JSONObject(msg.substring(7))
                    acceptedServerPhone = j.getString("server_phone")
                    serverJid = j.getString("server_jid")
                    val tr = j.getJSONObject("turn")
                    val uris = ArrayList<String>()
                    val arr = tr.getJSONArray("uris")
                    for (i in 0 until arr.length()) uris.add(arr.getString(i))
                    acceptedTurn = TurnCreds(
                        uris = uris,
                        username = tr.getString("username"),
                        password = tr.getString("password"),
                        ttl = tr.optLong("ttl", 3600)
                    )
                    acceptedLatch.countDown()
                } catch (e: Exception) { log("❌ ACCEPT parse: ${e.message}") }
            }
            msg.startsWith("BUSY:") -> {
                log("⏳ Servidor ocupado, esperando CHANNEL_FREE...")
            }
            msg.startsWith("CHANNEL_FREE:") -> {
                val newPhone = msg.substring(13)
                log("✅ Canal libre: $newPhone → CALL")
                xmpp?.sendMessage("$newPhone@im.todus.cu", "CALL:$apkPhone")
            }
            msg.startsWith("ANSWER:") -> {
                answerSdp = msg.substring(7)
                answeredLatch.countDown()
            }
            else -> log("📩 ${msg.take(80)}")
        }
    }

    fun stop() {
        running = false
        try { xmpp?.sendMessage(serverPhone + "@im.todus.cu", "CLOSED") } catch (_: Exception) {}
        try { tunnel?.close() } catch (_: Exception) {}
        try { xmpp?.close() } catch (_: Exception) {}
    }
}
