package com.morsen.ts3xclient

import android.Manifest
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.media.projection.MediaProjection
import android.os.Handler
import android.os.HandlerThread
import android.os.Looper
import android.os.SystemClock
import com.morsen.ts3xclient.protocol.TeamSpeakStreams
import com.morsen.ts3xclient.protocol.ScreenShareOptions
import androidx.core.content.ContextCompat
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import org.json.JSONObject
import org.webrtc.*
import java.util.UUID
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference
import org.webrtc.audio.JavaAudioDeviceModule
import org.webrtc.audio.AudioProcessingOptions

internal data class ScreenShareState(
    val supported: Boolean = false,
    val starting: Boolean = false,
    val publishing: Boolean = false,
    val streams: List<TeamSpeakStreams.Info> = emptyList(),
    val watching: TeamSpeakStreams.Info? = null,
    val receiving: Boolean = false,
    val error: String? = null
)

/** One controller per interactive voice session, retained across Activity recreation.
 * All peer/directory/capture state belongs to the signalling handler. No SDP or ICE is logged.
 */
internal class ScreenShareController(private val context: Context, private val backend: Ts3jBackend) {
    private val thread = HandlerThread("TS3X screen sharing").apply { start() }
    private val handler = Handler(thread.looper)
    private val main = Handler(Looper.getMainLooper())
    private val io = ThreadPoolExecutor(2, 2, 30, TimeUnit.SECONDS, ArrayBlockingQueue(128)) {
        runnable -> Thread(runnable, "TS3X stream command").apply { isDaemon = true }
    }
    private val mutableState = MutableStateFlow(ScreenShareState())
    val state = mutableState.asStateFlow()
    private val directory = TeamSpeakStreams.Directory()
    private var session: Any? = null
    private var channel: Long? = null
    private var own: TeamSpeakStreams.Info? = null
    private var attemptName: String? = null
    private var attemptDeadline = 0L
    private val abandonedNames = LinkedHashSet<String>()
    private val discovered = HashMap<Int, Pair<String, Long>>()
    private var pendingInfoRequest: Any? = null
    private var nextInfoRequestAt = 0L
    private val owners = HashMap<String, String>()
    private var egl: EglBase? = null
    private var factory: PeerConnectionFactory? = null
    private var source: VideoSource? = null
    private var localTrack: VideoTrack? = null
    private var streamOptions = ScreenShareOptions.DEFAULT
    @Volatile private var streamAudio: StreamPcmCapture? = null
    private var microphoneLease: Ts3jBackend.StreamMicrophoneLease? = null
    private var audioSource: AudioSource? = null
    private var screenAudioTrack: AudioTrack? = null
    private var audioDevice: JavaAudioDeviceModule? = null
    private var capturer: VideoCapturer? = null
    private var captureTicket: String? = null
    private var texture: SurfaceTextureHelper? = null
    private var lastRotation = -1
    private var activeCaptureSize: Pair<Int, Int>? = null
    private var capturedContentSizeKnown = false
    private val publishers = HashMap<Int, Peer>()
    private var viewer: Peer? = null
    private var watchDeadline = 0L
    private var remoteVideo: VideoTrack? = null
    private val sinks = LinkedHashSet<VideoSink>()
    private class RendererBinding(var active: Boolean = true, var ready: Boolean = false)
    private val renderers = HashMap<SurfaceViewRenderer, RendererBinding>()
    private data class Ticket(val id: String, val socket: Any, val channel: Long?,
                              val expires: Long, val options: ScreenShareOptions)
    private val ticket = AtomicReference<Ticket?>()
    private val participantRefresh = Runnable { runCatching { tick() }.onFailure(::report) }

    private class Peer(val stream: TeamSpeakStreams.Info, val client: Int, val uid: String, val socket: Any) {
        val created = SystemClock.elapsedRealtime()
        lateinit var pc: PeerConnection
        var remoteSet = false
        var announced = false
        var closed = false
        var disconnectedDeadline = 0L
        val incomingIce = ArrayList<IceCandidate>()
        val outgoingIce = ArrayList<IceCandidate>()
        val audio = ArrayList<AudioTrack>()
    }

    init {
        handler.post(object : Runnable {
            override fun run() {
                runCatching { tick() }.onFailure { report(it) }
                handler.postDelayed(this, 1000)
            }
        })
    }

    private fun post(block: () -> Unit) { handler.post { runCatching(block).onFailure { report(it) } } }
    private fun report(error: Throwable) {
        var cause = error
        while (cause.cause != null && cause.cause !== cause) cause = cause.cause!!
        mutableState.value = mutableState.value.copy(error = cause.message?.take(240) ?: "Stream operation failed")
    }
    fun dismissError() = post { mutableState.value = mutableState.value.copy(error = null) }
    private fun supported() = backend.screenShareSocket() != null &&
        backend.serverProtocolProfile().extensions.contains("stream_p2p")

    /** A fresh, memory-only consent ticket binds the Android result to this exact server session. */
    fun prepareCapture(options: ScreenShareOptions): String? {
        val socket = backend.screenShareSocket() ?: return null
        if (!supported() || state.value.starting || state.value.publishing) return null
        val now = SystemClock.elapsedRealtime()
        val previous = ticket.get()
        if (previous != null && previous.socket === socket &&
            previous.channel == backend.currentChannelId && previous.expires > now) return null
        val next = Ticket(UUID.randomUUID().toString(), socket, backend.currentChannelId, now + 120_000, options)
        return next.id.takeIf { ticket.compareAndSet(previous, next) }
    }
    fun cancelCapture(id: String?) { ticket.get()?.takeIf { it.id == id }?.let { ticket.compareAndSet(it, null) } }
    fun captureFailed(id: String?, error: Throwable) { cancelCapture(id); post { report(error) } }
    fun projectionServiceStopped(id: String?) = post {
        if (id != null && captureTicket == id) stopPublication(true)
    }
    fun captureOptions(id: String): ScreenShareOptions? = ticket.get()?.takeIf {
        it.id == id && it.expires >= SystemClock.elapsedRealtime() &&
            it.socket === backend.screenShareSocket() && it.channel == backend.currentChannelId
    }?.options

    fun startCapture(id: String, data: Intent?) = post {
        val consent = ticket.get()
        if (consent?.id != id || !ticket.compareAndSet(consent, null) ||
            consent.socket !== backend.screenShareSocket() || consent.channel != backend.currentChannelId ||
            consent.expires < SystemClock.elapsedRealtime() || !supported()) {
            context.stopService(Intent(context, ScreenShareService::class.java))
            return@post
        }
        refreshSession()
        if (capturer != null || own != null) return@post
        captureTicket = id
        streamOptions = consent.options
        publishState()
        try {
            ensureFactory()
            val camera = streamOptions.source == ScreenShareOptions.Source.CAMERA
            source = factory!!.createVideoSource(!camera)
            texture = SurfaceTextureHelper.create("TS3X stream frames", egl!!.eglBaseContext)
            val capture: VideoCapturer
            val size: Pair<Int, Int>
            val output: Pair<Int, Int>
            if (camera) {
                check(ContextCompat.checkSelfPermission(context, Manifest.permission.CAMERA) ==
                    PackageManager.PERMISSION_GRANTED) { context.getString(R.string.stream_permissions) }
                val selected = cameraCapture(id)
                capture = selected.first
                size = selected.second
                output = captureSize(size.first, size.second)
            } else {
                capture = ScreenCapturerAndroid(checkNotNull(data), object : MediaProjection.Callback() {
                    override fun onStop() { projectionServiceStopped(id) }

                    // Android 14+ reports the selected app/display size and its changes.
                    override fun onCapturedContentResize(width: Int, height: Int) {
                        post {
                            if (captureTicket == id && width > 0 && height > 0) {
                                capturedContentSizeKnown = true
                                resizeCapture(captureSize(width, height))
                            }
                        }
                    }
                })
                size = captureSize()
                output = size
            }
            capturer = capture
            capture.initialize(texture, context, source!!.capturerObserver)
            source!!.adaptOutputFormat(output.first, output.second, streamOptions.framesPerSecond)
            capture.startCapture(size.first, size.second, streamOptions.framesPerSecond)
            if (streamOptions.captureAudio) {
                check(ContextCompat.checkSelfPermission(context, Manifest.permission.RECORD_AUDIO) ==
                    PackageManager.PERMISSION_GRANTED) { context.getString(R.string.stream_permissions) }
                streamAudio = if (camera) {
                    microphoneLease = backend.acquireStreamMicrophone(consent.socket)
                    StreamMicrophoneAudio()
                } else if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                    ScreenPlaybackAudio(context, checkNotNull((capture as ScreenCapturerAndroid).mediaProjection))
                } else throw IllegalStateException(context.getString(R.string.screen_share_audio_unavailable))
                val constraints = MediaConstraints().apply {
                    listOf("googEchoCancellation", "googAutoGainControl", "googNoiseSuppression",
                        "googHighpassFilter").forEach { key ->
                        optional.add(MediaConstraints.KeyValuePair(key, if (camera) "true" else "false"))
                    }
                }
                audioSource = factory!!.createAudioSource(constraints)
                screenAudioTrack = factory!!.createAudioTrack("stream-audio", audioSource)
                check(screenAudioTrack!!.setAudioProcessingOptions(
                    if (camera) AudioProcessingOptions.communication() else AudioProcessingOptions.raw()).isSuccess) {
                    "Cannot configure stream audio"
                }
            }
            activeCaptureSize = size
            lastRotation = context.resources.configuration.orientation
            localTrack = factory!!.createVideoTrack("screen", source)
            val prefix = if (camera) "TS3X camera " else "TS3X screen "
            attemptName = prefix + UUID.randomUUID().toString().take(8)
            val startedName = attemptName!!
            attemptDeadline = SystemClock.elapsedRealtime() + 15_000
            publishState()
            send(TeamSpeakStreams.setup(startedName, streamOptions), onError = {
                if (attemptName == startedName || own?.name == startedName) {
                    stopPublication(true); report(it)
                }
            }) { reply ->
                // Some servers return info in the command reply, others announce before its ACK.
                TeamSpeakStreams.Info.parse(reply)?.let { announce(it, justStarted = true) }
            }
        } catch (error: Throwable) {
            stopPublication(true); report(error)
        }
    }

    private fun cameraCapture(id: String): Pair<CameraVideoCapturer, Pair<Int, Int>> {
        val enumerator: CameraEnumerator = if (Camera2Enumerator.isSupported(context))
            Camera2Enumerator(context) else Camera1Enumerator(true)
        val front = streamOptions.cameraFacing == ScreenShareOptions.CameraFacing.FRONT
        val name = enumerator.deviceNames.firstOrNull {
            if (front) enumerator.isFrontFacing(it) else enumerator.isBackFacing(it)
        } ?: error(context.getString(R.string.stream_camera_unavailable))
        val formats = enumerator.getSupportedFormats(name).orEmpty()
        // Prefer the closest supported resolution/aspect ratio; the track is
        // additionally capped at the selected preset, including after rotation.
        val format = formats.minByOrNull {
            kotlin.math.abs(maxOf(it.width, it.height) - streamOptions.maxLongEdge) +
                kotlin.math.abs(minOf(it.width, it.height) - streamOptions.maxShortEdge)
        }
        val size = (format?.width ?: streamOptions.maxLongEdge) to (format?.height ?: streamOptions.maxShortEdge)
        fun fail(message: String) = post {
            if (captureTicket == id) {
                stopPublication(true)
                report(IllegalStateException(message))
            }
        }
        val capture = enumerator.createCapturer(name, object : CameraVideoCapturer.CameraEventsHandler {
            override fun onCameraError(message: String) { fail(message) }
            override fun onCameraDisconnected() { fail(context.getString(R.string.stream_camera_unavailable)) }
            override fun onCameraFreezed(message: String) { fail(message) }
            override fun onCameraOpening(cameraName: String) = Unit
            override fun onCameraClosed() = Unit
            override fun onFirstFrameAvailable() = Unit
        }) ?: error(context.getString(R.string.stream_camera_unavailable))
        return capture to size
    }

    fun stopPublishing() {
        ticket.set(null)
        post { stopPublication(true) }
    }
    fun leave() = post { leaveWatch(true) }
    fun connectionEnded() = post { reset() }
    fun participantsChanged() {
        handler.removeCallbacks(participantRefresh)
        handler.post(participantRefresh)
    }

    fun watch(requestedStream: TeamSpeakStreams.Info) = post {
        refreshSession()
        val stream = directory.snapshot()[requestedStream.id] ?: return@post
        if (!supported() || stream.publisher != requestedStream.publisher || stream.mode != 1) return@post
        leaveWatch(true)
        discovered.remove(stream.publisher)
        val client = backend.screenShareClient(stream.publisher) ?: return@post
        if (client.channelId != backend.currentChannelId || client.isServerQuery) {
            report(IllegalStateException(context.getString(R.string.screen_share_same_channel))); return@post
        }
        if (stream.publisher == backend.ownClientId) {
            if (own?.id == stream.id && localTrack != null) {
                mutableState.value = mutableState.value.copy(watching = stream, receiving = true, error = null)
                updateVideo(localTrack)
            }
            return@post
        }
        ensureFactory()
        val peer = newPeer(stream, client)
        viewer = peer // Set before sending: notifications can overtake the ACK.
        watchDeadline = SystemClock.elapsedRealtime() + 30_000
        mutableState.value = mutableState.value.copy(watching = stream, receiving = false, error = null)
        send(TeamSpeakStreams.join(stream.id, stream.publisher, false), onError = { failPeer(peer, it) }) { }
    }

    fun onNotification(socket: Any, command: String, values: Map<String, String>) = post {
        if (backend.screenShareSocket() !== socket) return@post
        refreshSession()
        when (command) {
            "notifystreamstarted", "notifystreaminfo" -> TeamSpeakStreams.Info.parse(values)?.let {
                announce(it, justStarted = command == "notifystreamstarted")
            }
            "notifystreamstopped" -> {
                val id = values["id"] ?: return@post
                directory.stop(id); owners.remove(id)
                if (own?.id == id) stopPublication(false)
                if (mutableState.value.watching?.id == id) leaveWatch(false)
                publishState()
            }
            "notifyjoinstreamrequest" -> onJoin(values)
            "notifyrespondjoinstreamrequest" -> {
                val peer = viewer?.takeIf { it.stream.id == values["id"] } ?: return@post
                if (values["decision"] != "1") {
                    failPeer(peer, IllegalStateException("The publisher declined the stream request")); return@post
                }
                val offer = values["offer"].orEmpty()
                if (offer.isEmpty()) failPeer(peer, IllegalStateException("The publisher sent an empty offer"))
                else {
                    discovered.remove(peer.stream.publisher)
                    acceptOffer(peer, offer)
                }
            }
            "notifystreamsignaling" -> onSignal(values)
            "notifystreamclientjoined" -> {
                val id = values["id"] ?: return@post
                val client = values["clid"]?.toIntOrNull() ?: return@post
                if (directory.viewerChanged(id, client, true)) publishState()
            }
            "notifystreamclientleft" -> {
                val client = values["clid"]?.toIntOrNull() ?: return@post
                publishers[client]?.takeIf { it.stream.id == values["id"] }?.let { closePeer(it) }
                if (client == backend.ownClientId && viewer?.stream?.id == values["id"]) leaveWatch(false)
                val id = values["id"] ?: return@post
                if (directory.viewerChanged(id, client, false)) publishState()
            }
        }
    }

    private fun announce(info: TeamSpeakStreams.Info, justStarted: Boolean = false) {
        if (info.publisher == backend.ownClientId && info.name in abandonedNames) {
            send(TeamSpeakStreams.stop(info, backend.ownClientId)) { }; return
        }
        val client = backend.screenShareClient(info.publisher) ?: return
        if (!directory.put(info, justStarted)) return
        owners[info.id] = client.uniqueId
        if (info.publisher == backend.ownClientId && info.name == attemptName && capturer != null) {
            own = info; attemptName = null
        }
        publishState()
    }

    private fun onJoin(p: Map<String, String>) {
        val stream = own?.takeIf { it.id == p["id"] } ?: return
        val id = p["clid"]?.toIntOrNull()?.takeIf { it != backend.ownClientId && it > 0 } ?: return
        if (p["is_remove"] == "1") { publishers[id]?.let(::closePeer); return }
        if (publishers.containsKey(id)) return
        val client = backend.screenShareClient(id)
        // STREAM_P2P relays requests without enforcing channel/accessibility/viewer_limit.
        if (client == null || client.isServerQuery || client.channelId != backend.currentChannelId ||
            publishers.size >= TeamSpeakStreams.VIEWER_LIMIT) {
            send(TeamSpeakStreams.respond(stream.id, id, "", false)) { }; return
        }
        val peer = newPeer(stream, client)
        publishers[id] = peer
        try {
            val direction = RtpTransceiver.RtpTransceiverDirection.SEND_ONLY
            // Native TS6 viewers require an audio m-section before video, even for a silent screen.
            // The optional track contains only the audio source selected for this stream.
            val track = screenAudioTrack
            val audio = if (track != null) {
                peer.pc.addTransceiver(track,
                    RtpTransceiver.RtpTransceiverInit(direction, listOf("ts3x-screen")))
            } else {
                peer.pc.addTransceiver(MediaStreamTrack.MediaType.MEDIA_TYPE_AUDIO,
                    RtpTransceiver.RtpTransceiverInit(direction))
            }
            preferCodec(audio, "opus", true)
            if (track != null) {
                val audioParams = audio.sender.parameters
                audioParams.encodings.forEach { it.maxBitrateBps = streamOptions.audioBitrateBps }
                check(audio.sender.setParameters(audioParams)) { "Cannot configure audio bitrate" }
            }
            val video = peer.pc.addTransceiver(localTrack!!,
                RtpTransceiver.RtpTransceiverInit(direction, listOf("ts3x-screen")))
            preferCodec(video, "VP8", true)
            val parameters = video.sender.parameters
            parameters.encodings.forEach { it.maxBitrateBps = streamOptions.videoBitrateBps; it.maxFramerate = streamOptions.framesPerSecond }
            check(video.sender.setParameters(parameters)) { "Cannot configure screen bitrate" }
            peer.pc.createOffer(sdp(peer, onCreated = { description ->
                peer.pc.setLocalDescription(sdp(peer, onSet = {
                    send(TeamSpeakStreams.respond(stream.id, id, description.description, true),
                        onError = { failPeer(peer, it) }) { announceIce(peer) }
                }), description)
            }), MediaConstraints())
        } catch (error: Throwable) { failPeer(peer, error) }
    }

    private fun onSignal(p: Map<String, String>) {
        val id = p["clid"]?.toIntOrNull() ?: return
        val peer = viewer?.takeIf { it.client == id && it.stream.id == p["id"] }
            ?: publishers[id]?.takeIf { it.stream.id == p["id"] } ?: return
        if (!valid(peer)) { closePeer(peer); return }
        val text = p["json"]?.takeIf { it.length <= 16_384 } ?: return
        try {
            val json = JSONObject(text)
            val args = json.optJSONObject("args")
            when (json.optString("cmd")) {
                "answer" -> {
                    if (publishers[id] !== peer) return
                    val answer = args?.optString("answer").orEmpty()
                    if (answer.isNotEmpty()) setRemote(peer, SessionDescription(SessionDescription.Type.ANSWER, answer)) { }
                }
                "offer", "reconnectOffer" -> {
                    if (viewer !== peer) return
                    val offer = args?.optString("offer")?.takeIf { it.isNotEmpty() }
                        ?: args?.optString("sdp")?.takeIf { it.isNotEmpty() }
                        ?: (json.opt("args") as? String) ?: return
                    acceptOffer(peer, offer)
                }
                "iceCandidate" -> {
                    if (args == null) return
                    val candidate = args.optString("sdp").takeIf { it.startsWith("candidate:") && it.length < 2048 } ?: return
                    val index = args.optInt("mLine", 0).takeIf { it in 0..65535 } ?: return
                    val mid = if (args.isNull("mid")) null else args.optString("mid")
                    val ice = IceCandidate(mid, index, candidate)
                    if (peer.remoteSet) peer.pc.addIceCandidate(ice)
                    else if (peer.incomingIce.size < 128) peer.incomingIce.add(ice)
                }
            }
        } catch (error: Throwable) { failPeer(peer, error) }
    }

    private fun acceptOffer(peer: Peer, offer: String) {
        if (!valid(peer)) return
        setRemote(peer, SessionDescription(SessionDescription.Type.OFFER, offer)) {
            peer.pc.transceivers.forEach { transceiver ->
                check(transceiver.setDirection(RtpTransceiver.RtpTransceiverDirection.RECV_ONLY))
                preferAnswerCodec(transceiver, offer)
            }
            peer.pc.createAnswer(sdp(peer, onCreated = { answer ->
                peer.pc.setLocalDescription(sdp(peer, onSet = {
                    send(TeamSpeakStreams.signal(peer.stream.id, peer.client,
                        signalJson("answer", JSONObject().put("answer", answer.description))),
                        onError = { failPeer(peer, it) }) { announceIce(peer) }
                }), answer)
            }), MediaConstraints())
        }
    }
    private fun setRemote(peer: Peer, description: SessionDescription, done: () -> Unit) {
        peer.pc.setRemoteDescription(sdp(peer, onSet = {
            peer.remoteSet = true
            peer.incomingIce.forEach { peer.pc.addIceCandidate(it) }; peer.incomingIce.clear()
            done()
        }), description)
    }
    private fun sdp(peer: Peer, onCreated: (SessionDescription) -> Unit = {}, onSet: () -> Unit = {}) = object : SdpObserver {
        override fun onCreateSuccess(value: SessionDescription) { post {
            if (valid(peer)) runCatching { onCreated(value) }.onFailure { failPeer(peer, it) }
        } }
        override fun onSetSuccess() { post {
            if (valid(peer)) runCatching(onSet).onFailure { failPeer(peer, it) }
        } }
        override fun onCreateFailure(message: String) { post { failPeer(peer, IllegalStateException(message)) } }
        override fun onSetFailure(message: String) { post { failPeer(peer, IllegalStateException(message)) } }
    }
    private fun preferCodec(transceiver: RtpTransceiver, name: String, sending: Boolean) {
        val capabilities = if (sending) factory!!.getRtpSenderCapabilities(transceiver.mediaType)
            else factory!!.getRtpReceiverCapabilities(transceiver.mediaType)
        val codecs = capabilities.codecs.filter { it.name.equals(name, ignoreCase = true) }
        check(codecs.isNotEmpty()) { "Required WebRTC codec is unavailable: $name" }
        transceiver.setCodecPreferences(codecs).throwError()
    }
    private fun preferAnswerCodec(transceiver: RtpTransceiver, offer: String) {
        val video = transceiver.mediaType == MediaStreamTrack.MediaType.MEDIA_TYPE_VIDEO
        val kind = if (video) "video" else "audio"
        val section = offer.split("m=").firstOrNull { it.startsWith("$kind ") } ?: return
        val offered = Regex("(?m)^a=rtpmap:\\d+ ([^/]+)").findAll(section)
            .map { it.groupValues[1].lowercase() }.toSet()
        val available = factory!!.getRtpReceiverCapabilities(transceiver.mediaType).codecs
        val preferences = if (video) listOf("vp8", "h264", "vp9", "av1") else listOf("opus", "pcmu", "pcma")
        val choice = preferences.firstOrNull { name -> name in offered && available.any { it.name.equals(name, true) } } ?: return
        transceiver.setCodecPreferences(available.filter { it.name.equals(choice, true) }).throwError()
    }
    private fun newPeer(stream: TeamSpeakStreams.Info, client: BackendClient): Peer {
        val peer = Peer(stream, client.id, client.uniqueId, session!!)
        val configuration = PeerConnection.RTCConfiguration(listOf(
            PeerConnection.IceServer.builder("stun:stun.l.google.com:19302").createIceServer()
        )).apply {
            sdpSemantics = PeerConnection.SdpSemantics.UNIFIED_PLAN
            bundlePolicy = PeerConnection.BundlePolicy.MAXBUNDLE
        }
        peer.pc = checkNotNull(factory!!.createPeerConnection(configuration, object : PeerConnection.Observer {
            override fun onSignalingChange(state: PeerConnection.SignalingState) { }
            override fun onIceConnectionChange(state: PeerConnection.IceConnectionState) { }
            override fun onIceConnectionReceivingChange(receiving: Boolean) { }
            override fun onIceGatheringChange(state: PeerConnection.IceGatheringState) { }
            override fun onIceCandidatesRemoved(candidates: Array<out IceCandidate>) { }
            override fun onAddStream(stream: MediaStream) { }
            override fun onRemoveStream(stream: MediaStream) { }
            override fun onDataChannel(channel: DataChannel) { channel.close(); channel.dispose() }
            override fun onRenegotiationNeeded() { }
            override fun onIceCandidate(candidate: IceCandidate) { post {
                if (!valid(peer)) return@post
                if (peer.announced) sendIce(peer, candidate)
                else if (peer.outgoingIce.size < 128) peer.outgoingIce.add(candidate)
            } }
            override fun onConnectionChange(value: PeerConnection.PeerConnectionState) { post {
                if (!valid(peer)) return@post
                if (value == PeerConnection.PeerConnectionState.CONNECTED) {
                    peer.disconnectedDeadline = 0
                    if (viewer === peer && remoteVideo != null) {
                        mutableState.value = mutableState.value.copy(receiving = true)
                        watchDeadline = 0
                    }
                } else if (value == PeerConnection.PeerConnectionState.DISCONNECTED) {
                    peer.disconnectedDeadline = SystemClock.elapsedRealtime() + 10_000
                }
                if (value == PeerConnection.PeerConnectionState.FAILED) {
                    failPeer(peer, IllegalStateException("P2P connection failed. Check network/NAT restrictions."))
                }
            } }
            override fun onTrack(transceiver: RtpTransceiver) { post {
                if (!valid(peer) || viewer !== peer) return@post
                when (val track = transceiver.receiver.track()) {
                    is VideoTrack -> {
                        updateVideo(track)
                        if (peer.pc.connectionState() == PeerConnection.PeerConnectionState.CONNECTED) {
                            mutableState.value = mutableState.value.copy(receiving = true)
                            watchDeadline = 0
                        }
                    }
                    is AudioTrack -> { peer.audio.add(track); track.setEnabled(!backend.audioStats().playbackMuted) }
                }
            } }
        })) { "Cannot create a WebRTC peer" }
        // setAudioRecording is shared by the factory's voice engine, so a receive-only
        // peer must not disable it for publishers. The ADM never opens a microphone.
        return peer
    }
    private fun valid(peer: Peer): Boolean {
        if (peer.closed || peer.socket !== session || session !== backend.screenShareSocket()) return false
        if (viewer !== peer && publishers[peer.client] !== peer) return false
        val client = backend.screenShareClient(peer.client) ?: return false
        return client.uniqueId == peer.uid && !client.isServerQuery && client.channelId == backend.currentChannelId
    }
    private fun announceIce(peer: Peer) {
        if (!valid(peer)) return
        peer.announced = true
        peer.outgoingIce.forEach { sendIce(peer, it) }; peer.outgoingIce.clear()
    }
    private fun sendIce(peer: Peer, ice: IceCandidate) {
        val args = JSONObject().put("sdp", ice.sdp).put("mid", ice.sdpMid ?: JSONObject.NULL).put("mLine", ice.sdpMLineIndex)
        send(TeamSpeakStreams.signal(peer.stream.id, peer.client, signalJson("iceCandidate", args)),
            onError = { failPeer(peer, it) }) { }
    }
    private fun signalJson(command: String, args: JSONObject) = JSONObject().put("cmd", command).put("args", args).toString()

    private fun send(command: TeamSpeakStreams.Command, onError: (Throwable) -> Unit = { report(it) },
                     done: (Map<String, String>) -> Unit) {
        val socket = session ?: return
        try {
            io.execute {
                val result = runCatching { backend.executeStreamCommand(socket, command) }
                post {
                    if (socket !== session || socket !== backend.screenShareSocket()) return@post
                    result.onSuccess(done).onFailure(onError)
                }
            }
        } catch (error: Throwable) { onError(error) }
    }
    private fun failPeer(peer: Peer, error: Throwable) {
        if (peer.closed) return
        if (viewer === peer) { leaveWatch(true); report(error) }
        else closePeer(peer)
    }
    private fun closePeer(peer: Peer) {
        if (peer.closed) return
        peer.closed = true
        if (publishers[peer.client] === peer) publishers.remove(peer.client)
        peer.incomingIce.clear(); peer.outgoingIce.clear()
        peer.pc.close(); peer.pc.dispose()
    }
    private fun leaveWatch(notify: Boolean) {
        val watching = mutableState.value.watching
        updateVideo(null)
        viewer?.let { closePeer(it) }; viewer = null; watchDeadline = 0
        mutableState.value = mutableState.value.copy(watching = null, receiving = false)
        if (notify && watching != null && watching.publisher != backend.ownClientId && session === backend.screenShareSocket())
            send(TeamSpeakStreams.join(watching.id, watching.publisher, true)) {
                discovered.remove(watching.publisher)
            }
        releaseFactoryIfIdle()
    }
    private fun stopPublication(notify: Boolean) {
        val hadCapture = captureTicket != null || capturer != null || own != null || attemptName != null
        captureTicket = null
        activeCaptureSize = null
        capturedContentSizeKnown = false
        val stream = own
        val pending = attemptName
        if (pending != null) {
            abandonedNames.add(pending)
            if (abandonedNames.size > 32) abandonedNames.remove(abandonedNames.first())
        }
        own = null; attemptName = null; attemptDeadline = 0
        if (mutableState.value.watching?.publisher == backend.ownClientId) leaveWatch(false)
        // Release the stream recorder before allowing the normal channel mic to resume.
        val audioCapture = streamAudio
        streamAudio = null
        audioCapture?.close()
        publishers.values.toList().forEach(::closePeer)
        screenAudioTrack?.dispose(); screenAudioTrack = null
        audioSource?.dispose(); audioSource = null
        capturer?.let { runCatching { it.stopCapture() }; runCatching { it.dispose() } }; capturer = null
        localTrack?.dispose(); localTrack = null
        streamOptions = ScreenShareOptions.DEFAULT
        source?.dispose(); source = null
        texture?.dispose(); texture = null
        microphoneLease?.let { lease ->
            microphoneLease = null
            backend.releaseStreamMicrophone(lease).onFailure(::report)
        }
        if (stream != null) {
            directory.stop(stream.id); owners.remove(stream.id)
            if (notify && session === backend.screenShareSocket()) send(TeamSpeakStreams.stop(stream, backend.ownClientId)) { }
        }
        if (hadCapture) context.stopService(Intent(context, ScreenShareService::class.java))
        publishState()
        releaseFactoryIfIdle()
    }
    private fun publishState() {
        val streams = directory.snapshot()
        val previous = mutableState.value
        mutableState.value = previous.copy(supported = supported(), starting = captureTicket != null && own == null,
            publishing = own != null, streams = streams.values.toList(),
            watching = previous.watching?.let { streams[it.id] ?: it })
    }
    private fun refreshSession() {
        val current = backend.screenShareSocket()
        if (current !== session) { reset(); session = current; channel = backend.currentChannelId }
    }
    private fun reset() {
        // A consent dialog for the new socket can already be open when the old session is cleared.
        ticket.get()?.takeIf { it.socket !== backend.screenShareSocket() }?.let { ticket.compareAndSet(it, null) }
        leaveWatch(false); stopPublication(false)
        session = null; directory.clear(); owners.clear(); discovered.clear(); abandonedNames.clear()
        pendingInfoRequest = null; nextInfoRequestAt = 0L
        mutableState.value = ScreenShareState()
        io.queue.clear()
    }
    private fun tick() {
        refreshSession()
        if (session == null) return
        if (!supported()) { publishState(); return }
        if (channel != backend.currentChannelId) {
            ticket.get()?.takeIf { it.channel != backend.currentChannelId }?.let { ticket.compareAndSet(it, null) }
            leaveWatch(true); stopPublication(true); channel = backend.currentChannelId
        }
        val clients = backend.screenShareClients().associateBy { it.id }
        directory.snapshot().values.forEach { info ->
            val client = clients[info.publisher]
            if (client == null || client.uniqueId != owners[info.id]) {
                directory.stop(info.id); owners.remove(info.id)
                if (mutableState.value.watching?.id == info.id) leaveWatch(true)
            }
        }
        publishers.values.toList().filter { !valid(it) ||
            (it.disconnectedDeadline > 0 && SystemClock.elapsedRealtime() > it.disconnectedDeadline) ||
            (SystemClock.elapsedRealtime() - it.created > 30_000 &&
                it.pc.connectionState() != PeerConnection.PeerConnectionState.CONNECTED)
        }.forEach(::closePeer)
        viewer?.let { peer ->
            if (!valid(peer)) leaveWatch(true)
            else if (peer.disconnectedDeadline > 0 && SystemClock.elapsedRealtime() > peer.disconnectedDeadline)
                failPeer(peer, IllegalStateException("Stream connection lost"))
            else peer.audio.forEach { it.setEnabled(!backend.audioStats().playbackMuted) }
        }
        val now = SystemClock.elapsedRealtime()
        if (attemptName != null && now > attemptDeadline) {
            stopPublication(true); report(IllegalStateException("The server did not announce the screen stream"))
        }
        if (watchDeadline > 0 && now > watchDeadline) {
            leaveWatch(true); report(IllegalStateException("Timed out waiting for the stream. Check the publisher and network/NAT restrictions."))
        }
        if (capturer is ScreenCapturerAndroid && !capturedContentSizeKnown) {
            val rotation = context.resources.configuration.orientation
            if (rotation != lastRotation) {
                resizeCapture(captureSize())
                lastRotation = rotation
            }
        }
        refreshStreamInfo(clients, now)
        publishState()
    }

    /**
     * TS6 reports the viewer count in notifystreaminfo. Not every spectator receives
     * leave notifications, so poll slowly as well as consuming the push events.
     * One in-flight request, a global interval and least-recently-requested scheduling
     * prevent large channels or repeated client events from saturating the command queue.
     */
    private fun refreshStreamInfo(clients: Map<Int, BackendClient>, now: Long) {
        if (pendingInfoRequest != null || now < nextInfoRequestAt) return
        discovered.keys.retainAll(clients.keys)
        val streams = directory.snapshot().values
        val known = streams.mapTo(HashSet()) { it.publisher }
        val watchingPublisher = mutableState.value.watching?.publisher
        val ownPublisher = own?.publisher
        val candidate = clients.values.asSequence().filter { client ->
            !client.isServerQuery && (client.isStreaming || client.id in known)
        }.filter { client ->
            val interval = if (client.id == watchingPublisher || client.id == ownPublisher) 5_000L else 15_000L
            discovered[client.id]?.let { it.first != client.uniqueId || now - it.second >= interval } != false
        }.minWithOrNull(compareBy<BackendClient> {
            // All eligible publishers get a turn; ties favour the open stream.
            discovered[it.id]?.takeIf { stamp -> stamp.first == it.uniqueId }?.second ?: Long.MIN_VALUE
        }.thenBy { if (it.id == watchingPublisher) 0 else 1 }.thenBy { it.id }) ?: return

        discovered[candidate.id] = candidate.uniqueId to now
        nextInfoRequestAt = now + 2_000L
        val request = Any()
        pendingInfoRequest = request
        fun finish() {
            if (pendingInfoRequest === request) pendingInfoRequest = null
        }
        send(TeamSpeakStreams.info(candidate.id), onError = { finish() }) {
            // The pinned ts3j routes notifystreaminfo (including multipart replies)
            // through onUnknownEvent, separately from the command acknowledgement.
            finish()
        }
    }
    private fun resizeCapture(size: Pair<Int, Int>) {
        val capture = capturer as? ScreenCapturerAndroid ?: return
        if (activeCaptureSize == size) return
        val (width, height) = size
        source?.adaptOutputFormat(width, height, streamOptions.framesPerSecond)
        capture.changeCaptureFormat(width, height, streamOptions.framesPerSecond)
        activeCaptureSize = size
    }
    private fun captureSize(): Pair<Int, Int> {
        val metrics = context.resources.displayMetrics
        return captureSize(metrics.widthPixels, metrics.heightPixels)
    }
    private fun captureSize(width: Int, height: Int): Pair<Int, Int> {
        val size = streamOptions.captureSize(width.coerceAtLeast(1), height.coerceAtLeast(1))
        return size[0] to size[1]
    }
    private fun ensureFactory() {
        if (factory != null) {
            return
        }
        PeerConnectionFactory.initialize(PeerConnectionFactory.InitializationOptions.builder(context).createInitializationOptions())
        egl = EglBase.create()
        try {
            val adm = JavaAudioDeviceModule.builder(context)
                .setInputSampleRate(48_000)
                .setUseStereoInput(false)
                .setUseHardwareAcousticEchoCanceler(false)
                .setUseHardwareNoiseSuppressor(false)
                .setAudioBufferCallback(ScreenAudioInput({ streamAudio }) { input, error ->
                    post {
                        if (streamAudio === input) {
                            stopPublication(true)
                            report(error)
                        }
                    }
                })
                .createAudioDeviceModule()
            audioDevice = adm
            // Always use explicit external PCM; hardware mic capture never starts
            // implicitly when a peer is created.
            adm.setAudioRecordEnabled(false)
            adm.setMicrophoneMute(true)
            factory = PeerConnectionFactory.builder()
                .setAudioDeviceModule(adm)
                .setVideoEncoderFactory(DefaultVideoEncoderFactory(egl!!.eglBaseContext, true, true))
                .setVideoDecoderFactory(DefaultVideoDecoderFactory(egl!!.eglBaseContext))
                .createPeerConnectionFactory()
        } catch (error: Throwable) {
            audioDevice?.release(); audioDevice = null
            egl?.release(); egl = null
            throw error
        }
    }
    private fun releaseFactoryIfIdle() {
        // EGL stays alive while UI sinks exist; the renderer releases before removing its sink.
        if (capturer == null && viewer == null && renderers.isEmpty()) {
            factory?.dispose(); factory = null
            audioDevice?.release(); audioDevice = null
            egl?.release(); egl = null
        }
    }
    private fun updateVideo(track: VideoTrack?) {
        if (remoteVideo === track) return
        remoteVideo?.let { old -> sinks.forEach { old.removeSink(it) } }
        remoteVideo = track
        track?.let { current -> sinks.forEach { current.addSink(it) } }
    }
    fun attachRenderer(renderer: SurfaceViewRenderer) = post {
        ensureFactory()
        val binding = RendererBinding()
        renderers[renderer] = binding
        val eglContext = egl!!.eglBaseContext
        main.post {
            val result = runCatching { renderer.init(eglContext, null) }
            post {
                binding.ready = true
                if (result.isFailure) {
                    binding.active = false; leaveWatch(true); report(result.exceptionOrNull()!!)
                }
                if (binding.active) { sinks.add(renderer); remoteVideo?.addSink(renderer) }
                else releaseRenderer(renderer)
            }
        }
    }
    fun detachRenderer(renderer: SurfaceViewRenderer) = post {
        val binding = renderers[renderer] ?: return@post
        binding.active = false
        if (binding.ready) releaseRenderer(renderer)
    }
    private fun releaseRenderer(renderer: SurfaceViewRenderer) {
        remoteVideo?.removeSink(renderer); sinks.remove(renderer)
        renderer.release(); renderers.remove(renderer); releaseFactoryIfIdle()
    }
}
