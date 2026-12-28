package cu.todusweb

import android.content.Context
import android.util.Log
import org.webrtc.DataChannel
import org.webrtc.DefaultVideoDecoderFactory
import org.webrtc.DefaultVideoEncoderFactory
import org.webrtc.EglBase
import org.webrtc.IceCandidate
import org.webrtc.MediaConstraints
import org.webrtc.MediaStream
import org.webrtc.PeerConnection
import org.webrtc.PeerConnectionFactory
import org.webrtc.RtpReceiver
import org.webrtc.SdpObserver
import org.webrtc.SessionDescription
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

data class TurnCreds(
    val uris: List<String>,
    val username: String,
    val password: String,
    val ttl: Long
)

class WebRtcTunnel(
    private val context: Context,
    private val onOpen: () -> Unit,
    private val onClose: () -> Unit,
    private val onFrame: (ByteArray) -> Unit
) {
    companion object {
        private const val TAG = "WebRtcTunnel"
        @Volatile private var initialized = false
        @Volatile private var eglBase: EglBase? = null

        fun initOnce(ctx: Context) {
            if (initialized) return
            synchronized(this) {
                if (initialized) return
                PeerConnectionFactory.initialize(
                    PeerConnectionFactory.InitializationOptions.builder(ctx.applicationContext)
                        .createInitializationOptions()
                )
                eglBase = EglBase.create()
                initialized = true
            }
        }
    }

    private var factory: PeerConnectionFactory? = null
    private var pc: PeerConnection? = null
    private var dc: DataChannel? = null
    @Volatile private var dcOpen = false
    private val dcReadyLatch = CountDownLatch(1)

    fun createOffer(turn: TurnCreds): String {
        initOnce(context)
        val egl = eglBase
        factory = PeerConnectionFactory.builder()
            .setVideoDecoderFactory(DefaultVideoDecoderFactory(egl?.eglBaseContext))
            .setVideoEncoderFactory(DefaultVideoEncoderFactory(egl?.eglBaseContext, true, true))
            .createPeerConnectionFactory()

        val iceServers = turn.uris.map { uri ->
            PeerConnection.IceServer.builder(uri)
                .setUsername(turn.username)
                .setPassword(turn.password)
                .createIceServer()
        }

        val config = PeerConnection.RTCConfiguration(iceServers).apply {
            sdpSemantics = PeerConnection.SdpSemantics.UNIFIED_PLAN
            iceTransportsType = PeerConnection.IceTransportsType.RELAY
            continualGatheringPolicy = PeerConnection.ContinualGatheringPolicy.GATHER_ONCE
        }

        pc = factory!!.createPeerConnection(config, object : PeerConnection.Observer {
            override fun onIceCandidate(candidate: IceCandidate?) {}
            override fun onIceCandidatesRemoved(candidates: Array<out IceCandidate>?) {}
            override fun onSignalingChange(state: PeerConnection.SignalingState?) {}
            override fun onIceConnectionChange(state: PeerConnection.IceConnectionState?) {
                Log.d(TAG, "ICE: $state")
            }
            override fun onIceConnectionReceivingChange(receiving: Boolean) {}
            override fun onIceGatheringChange(state: PeerConnection.IceGatheringState?) {}
            override fun onAddStream(stream: MediaStream?) {}
            override fun onRemoveStream(stream: MediaStream?) {}
            override fun onDataChannel(channel: DataChannel?) {}
            override fun onRenegotiationNeeded() {}
            override fun onAddTrack(receiver: RtpReceiver?, streams: Array<out MediaStream>?) {}
        })

        val dcInit = DataChannel.Init().apply { ordered = true }
        dc = pc!!.createDataChannel("tunnel", dcInit)
        dc!!.registerObserver(object : DataChannel.Observer {
            override fun onBufferedAmountChange(previousAmount: Long) {}
            override fun onStateChange() {
                val st = dc?.state()
                if (st == DataChannel.State.OPEN) {
                    dcOpen = true
                    dcReadyLatch.countDown()
                    onOpen()
                } else if (st == DataChannel.State.CLOSED) {
                    dcOpen = false
                    onClose()
                }
            }
            override fun onMessage(buffer: DataChannel.Buffer) {
                val bytes = ByteArray(buffer.data.remaining())
                buffer.data.get(bytes)
                onFrame(bytes)
            }
        })

        val offerLatch = CountDownLatch(1)
        pc!!.createOffer(object : SdpObserver {
            override fun onCreateSuccess(sdp: SessionDescription?) {
                if (sdp == null) { offerLatch.countDown(); return }
                pc!!.setLocalDescription(object : SdpObserver {
                    override fun onCreateSuccess(sdp: SessionDescription?) {}
                    override fun onSetSuccess() { offerLatch.countDown() }
                    override fun onCreateFailure(error: String?) { offerLatch.countDown() }
                    override fun onSetFailure(error: String?) { offerLatch.countDown() }
                }, sdp)
            }
            override fun onCreateFailure(error: String?) { offerLatch.countDown() }
            override fun onSetSuccess() {}
            override fun onSetFailure(error: String?) {}
        }, MediaConstraints())

        offerLatch.await(10, TimeUnit.SECONDS)

        val deadline = System.currentTimeMillis() + 15000
        while (System.currentTimeMillis() < deadline) {
            val st = pc?.iceGatheringState()
            if (st == PeerConnection.IceGatheringState.COMPLETE) break
            Thread.sleep(100)
        }

        return pc!!.localDescription?.description ?: ""
    }

    fun setRemoteAnswer(sdp: String) {
        pc?.setRemoteDescription(object : SdpObserver {
            override fun onCreateSuccess(sdp: SessionDescription?) {}
            override fun onSetSuccess() { Log.d(TAG, "setRemoteAnswer OK") }
            override fun onCreateFailure(error: String?) { Log.e(TAG, "setRemote: $error") }
            override fun onSetFailure(error: String?) { Log.e(TAG, "setRemote: $error") }
        }, SessionDescription(SessionDescription.Type.ANSWER, sdp))
    }

    fun waitDataChannelOpen(timeoutSec: Long = 30): Boolean {
        return dcReadyLatch.await(timeoutSec, TimeUnit.SECONDS)
    }

    fun sendFrame(frame: ByteArray): Boolean {
        if (!dcOpen) return false
        val buf = DataChannel.Buffer(java.nio.ByteBuffer.wrap(frame), false)
        return dc!!.send(buf)
    }

    fun close() {
        try { dc?.close() } catch (_: Exception) {}
        try { pc?.close() } catch (_: Exception) {}
        try { factory?.dispose() } catch (_: Exception) {}
        dcOpen = false
    }
}
