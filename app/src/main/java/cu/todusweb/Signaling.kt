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
                auth = T
