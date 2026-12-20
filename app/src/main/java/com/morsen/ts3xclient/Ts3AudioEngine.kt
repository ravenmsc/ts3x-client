package com.morsen.ts3xclient

import android.Manifest
import android.content.Context
import android.content.BroadcastReceiver
import android.content.Intent
import android.content.IntentFilter
import android.annotation.SuppressLint
import android.content.pm.PackageManager
import android.media.*
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.media.audiofx.AcousticEchoCanceler
import android.media.audiofx.NoiseSuppressor
import android.media.audiofx.AutomaticGainControl
import android.media.audiofx.AudioEffect
import android.util.Log
import androidx.core.content.ContextCompat
import org.concentus.OpusApplication
import org.concentus.OpusDecoder
import org.concentus.OpusEncoder
import org.concentus.OpusSignal
import java.lang.reflect.Field
import java.lang.reflect.Method
import java.lang.reflect.Proxy
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import kotlin.math.abs
import kotlin.math.max

data class AudioStats(
    val attached: Boolean,
    val transmitting: Boolean,
    val captureActive: Boolean,
    val inputMode: AudioInputMode,
    val inputMuted: Boolean,
    val playbackMuted: Boolean,
    val txPackets: Long,
    val rxPackets: Long,
    val micReadyCalls: Long,
    val micProvideCalls: Long,
    val activeSpeakers: Int,
    val micLevel: Float,
    val lastError: String?
)

/**
 * Android audio bridge for ts3j.
 *
 * Outgoing:
 * AudioRecord PCM16 mono / 48 kHz / 20 ms -> Concentus Opus -> ts3j Microphone
 *
 * Incoming:
 * ts3j voice Consumer -> Concentus Opus decoder per remote client -> AudioTrack
 *
 * ts3j's audio hooks are connected reflectively because the project is tracking
 * a JitPack snapshot and those interface package names are not stable API.
 */
data class AudioDeviceOption(
    val id: Int?,
    val label: String,
    val type: Int = 0
)

class Ts3AudioEngine(
    context: Context,
    private val settings: AppSettingsStore
) {
    private val appContext = context.applicationContext

    private val outgoingPackets = ArrayBlockingQueue<ByteArray>(MAX_TX_QUEUE)
    private val transmitting = AtomicBoolean(false)
    private val captureActive = AtomicBoolean(false)
    private val alwaysOnRequested = AtomicBoolean(false)
    private val attached = AtomicBoolean(false)
    private val txPackets = AtomicLong(0)
    private val rxPackets = AtomicLong(0)
    private val micReadyCalls = AtomicLong(0)
    private val micProvideCalls = AtomicLong(0)

    @Volatile
    private var inputMuted = false

    @Volatile
    private var playbackMuted = false

    @Volatile
    private var inputMode: AudioInputMode = settings.audioInputMode()

    @Volatile
    private var voiceActivationThreshold: Float = settings.voiceActivationThreshold()

    @Volatile
    private var processing = settings.audioProcessingSettings()

    fun audioProcessingSettings(): AudioProcessingSettings = processing

    fun setAudioProcessingSettings(value: AudioProcessingSettings) {
        settings.setAudioProcessingSettings(value)
        processing = value
    }

    @Volatile
    private var inputPreference = settings.inputDevicePreference()

    @Volatile
    private var outputPreference = settings.outputDevicePreference()

    @Volatile
    private var micLevel = 0f

    @Volatile
    private var lastError: String? = null

    @Volatile
    private var captureThread: Thread? = null

    @Volatile
    private var microphoneProxy: Any? = null

    @Volatile
    private var voiceHandlerProxy: Any? = null

    @Volatile
    private var whisperHandlerProxy: Any? = null

    private val individualVolumes = ConcurrentHashMap<Int, Float>()

    fun clientVolume(id: Int): Float = individualVolumes[id] ?: 1f

    fun setClientVolume(id: Int, value: Float) {
        val volume = value.coerceIn(0f, 2f)
        individualVolumes[id] = volume
        playbackSessions[id]?.setIndividualVolume(volume)
    }

    private val playbackSessions = ConcurrentHashMap<Int, PlaybackSession>()
    // Last received Opus packet timestamp per remote speaker, in monotonic time.
    private val recentVoicePackets = ConcurrentHashMap<Int, Long>()

    fun activeVoiceClientIds(): Set<Int> {
        val now = android.os.SystemClock.elapsedRealtime()
        recentVoicePackets.entries.removeIf { now - it.value > 120L }
        return recentVoicePackets.entries.asSequence()
            .filter { now - it.value <= 100L }
            .map { it.key }.toSet()
    }


    private val audioManager =
        appContext.getSystemService(Context.AUDIO_SERVICE) as AudioManager

    private data class RoutedAudio(val plan: VoiceAudioRoute, val generation: Long, val ready: Boolean = true)
    @Volatile private var route = RoutedAudio(VoiceAudioRoute(null, null, false), 0)
    @Volatile private var routeThread: HandlerThread? = null
    private var routeHandler: Handler? = null
    private var deviceCallback: AudioDeviceCallback? = null
    private var refreshRoute: Runnable? = null
    private var ownsAudioMode = false
    private var legacyScoRequested = false
    private var requestedCommunicationId: Int? = null
    private var lastCommunicationId: Int? = null
    private var lastRouteAttemptAt = 0L
    private var routeAttempts = 0
    private var legacyScoConnected = false
    private var lastScoConnected = false
    private var scoReceiver: BroadcastReceiver? = null
    private var communicationListener: AudioManager.OnCommunicationDeviceChangedListener? = null

    private fun AudioDeviceInfo.port() = AudioPort(
        id, type, if (Build.VERSION.SDK_INT >= 28) address else "", productName.toString()
    )

    private fun availableInputs() = audioManager.getDevices(AudioManager.GET_DEVICES_INPUTS)
        .filter { it.isSource && isPhysicalInputType(it.type) }

    private fun availableOutputs() = audioManager.getDevices(AudioManager.GET_DEVICES_OUTPUTS)
        .filter { it.isSink && isPhysicalOutputType(it.type) }

    private fun communicationOutputs() = if (Build.VERSION.SDK_INT >= 31) {
        audioManager.availableCommunicationDevices.filter { it.isSink && isPhysicalOutputType(it.type) }
    } else {
        availableOutputs().filterNot { AudioRoutePolicy.isMediaOnly(it.type) }
    }

    // Include media-only sinks (A2DP speakers/headphones) as well as call sinks.
    private fun selectableOutputs() = (availableOutputs() + communicationOutputs()).distinctBy { it.id }

    private fun logRoute(kind: String, details: String) {
        ConnectionDiagnostics.event("audio.$kind", details)
    }

    private fun startRouteMonitoring() {
        val thread = HandlerThread("TS3-AudioRouting").apply { start() }
        val handler = Handler(thread.looper)
        routeThread = thread
        routeHandler = handler
        val refresh = Runnable {
            synchronized(this) {
                if (routeThread === thread && attached.get()) {
                    runCatching { applyCommunicationRoute() }
                        .onFailure { logRoute("refresh.failed", "type=${it.javaClass.simpleName}") }
                }
            }
        }
        refreshRoute = refresh
        val callback = object : AudioDeviceCallback() {
            override fun onAudioDevicesAdded(addedDevices: Array<out AudioDeviceInfo>) = changed()
            override fun onAudioDevicesRemoved(removedDevices: Array<out AudioDeviceInfo>) = changed()
            private fun changed() {
                // Bluetooth often exposes input and output in separate callbacks.
                handler.removeCallbacks(refresh)
                handler.postDelayed(refresh, 120L)
                // A second pass handles OEM policies publishing call routes later.
                handler.postDelayed(refresh, 1000L)
                handler.postDelayed(refresh, 3000L)
            }
        }
        deviceCallback = callback
        audioManager.registerAudioDeviceCallback(callback, handler)
        if (Build.VERSION.SDK_INT >= 31) {
            val listener = AudioManager.OnCommunicationDeviceChangedListener { _ ->
                // Do not cancel the delayed topology retry if the policy changes mid-switch.
                handler.post(refresh)
            }
            audioManager.addOnCommunicationDeviceChangedListener({ task -> handler.post(task) }, listener)
            communicationListener = listener
        } else {
            @Suppress("DEPRECATION")
            val receiver = object : BroadcastReceiver() {
                override fun onReceive(context: Context, intent: Intent) {
                    synchronized(this@Ts3AudioEngine) {
                        if (routeThread !== thread) return
                        legacyScoConnected = intent.getIntExtra(AudioManager.EXTRA_SCO_AUDIO_STATE, -1) ==
                            AudioManager.SCO_AUDIO_STATE_CONNECTED
                        logRoute("sco.state", "connected=$legacyScoConnected")
                        handler.post(refresh)
                    }
                }
            }
            @Suppress("DEPRECATION")
            val filter = IntentFilter(AudioManager.ACTION_SCO_AUDIO_STATE_UPDATED)
            // Only API 26–30; this sticky system event reports asynchronously established SCO.
            @Suppress("UnspecifiedRegisterReceiverFlag")
            appContext.registerReceiver(receiver, filter, null, handler)
            scoReceiver = receiver
        }
    }

    private fun stopRouteMonitoring() {
        deviceCallback?.let { runCatching { audioManager.unregisterAudioDeviceCallback(it) } }
        deviceCallback = null
        if (Build.VERSION.SDK_INT >= 31) {
            communicationListener?.let { runCatching { audioManager.removeOnCommunicationDeviceChangedListener(it) } }
        }
        communicationListener = null
        scoReceiver?.let { runCatching { appContext.unregisterReceiver(it) } }
        scoReceiver = null
        legacyScoConnected = false
        lastScoConnected = false
        routeHandler?.removeCallbacksAndMessages(null)
        routeThread?.quitSafely()
        routeThread = null
        routeHandler = null
        refreshRoute = null
    }

    private val encoder: OpusEncoder = OpusEncoder(
        SAMPLE_RATE,
        TX_CHANNELS,
        OpusApplication.OPUS_APPLICATION_VOIP
    ).also { opus: OpusEncoder ->
        opus.setBitrate(TX_BITRATE)
        opus.setComplexity(5)
        opus.setUseVBR(true)
        opus.setSignalType(OpusSignal.OPUS_SIGNAL_VOICE)
        opus.setUseInbandFEC(true)
        opus.setPacketLossPercent(10)
    }

    @Synchronized
    fun attach(socket: Any): Result<Unit> = runCatching {
        detach()

        micReadyCalls.set(0)
        micProvideCalls.set(0)
        txPackets.set(0)
        rxPackets.set(0)

        installMicrophone(socket)
        installVoiceConsumer(socket, "setVoiceHandler", whisper = false)
        installVoiceConsumer(socket, "setWhisperHandler", whisper = true)

        attached.set(true)
        ownsAudioMode = true
        applyCommunicationRoute()
        startRouteMonitoring()
        lastError = null

        if (inputMode == AudioInputMode.ALWAYS_ON) {
            alwaysOnRequested.set(true)
            if (
                ContextCompat.checkSelfPermission(appContext, Manifest.permission.RECORD_AUDIO) ==
                PackageManager.PERMISSION_GRANTED && !inputMuted
            ) {
                startAlwaysOn().getOrThrow()
            }
        }


        Unit
    }.onFailure {
        detach()
        lastError = rootMessage(it)
        Log.e(TAG, "Audio attach failed: ${rootMessage(it)}", rootThrowable(it))
    }

    @Synchronized
    fun detach() {
        attached.set(false)
        stopRouteMonitoring()
        stopCapture(keepAlwaysOnRequest = false)
        alwaysOnRequested.set(inputMode == AudioInputMode.ALWAYS_ON)

        playbackSessions.values.forEach { it.close() }
        playbackSessions.clear()
        recentVoicePackets.clear()

        microphoneProxy = null
        voiceHandlerProxy = null
        whisperHandlerProxy = null

        outgoingPackets.clear()
        micLevel = 0f

        // Monitoring/metadata-only backends never acquired the audio mode.
        if (ownsAudioMode) {
            ownsAudioMode = false
            awaitMicrophoneRelease()
            runCatching { releaseCommunicationRoute() }
            runCatching { audioManager.mode = AudioManager.MODE_NORMAL }
            logRoute("released", "mode=${audioManager.mode}")
        }
    }

    @Synchronized
    fun startTransmit(): Result<Unit> = runCatching {
        check(inputMode == AudioInputMode.PTT) {
            "Push-to-Talk is disabled while AlwaysOn mode is selected"
        }
        checkAudioCaptureAvailable()

        if (!captureActive.get()) check(awaitMicrophoneRelease()) { "Previous microphone capture is still stopping" }
        if (!captureActive.compareAndSet(false, true)) {
            transmitting.set(true)
            return@runCatching Unit
        }

        outgoingPackets.clear()
        transmitting.set(false)
        startCaptureThread(AudioInputMode.PTT)
        Unit
    }.onFailure {
        transmitting.set(false)
        captureActive.set(false)
        lastError = rootMessage(it)
        Log.e(TAG, "PTT start failed: ${rootMessage(it)}", rootThrowable(it))
    }

    fun stopTransmit() {
        if (inputMode != AudioInputMode.PTT) return
        stopCapture(keepAlwaysOnRequest = true)
    }

    @Synchronized
    fun startAlwaysOn(): Result<Unit> = runCatching {
        check(inputMode == AudioInputMode.ALWAYS_ON) {
            "AlwaysOn mode is not selected"
        }
        alwaysOnRequested.set(true)
        checkAudioCaptureAvailable()

        if (!captureActive.get()) check(awaitMicrophoneRelease()) { "Previous microphone capture is still stopping" }
        if (!captureActive.compareAndSet(false, true)) {
            return@runCatching Unit
        }

        outgoingPackets.clear()
        transmitting.set(false)
        startCaptureThread(AudioInputMode.ALWAYS_ON)
        Unit
    }.onFailure {
        captureActive.set(false)
        transmitting.set(false)
        lastError = rootMessage(it)
        Log.e(TAG, "AlwaysOn start failed: ${rootMessage(it)}", rootThrowable(it))
    }

    fun stopAlwaysOn() {
        alwaysOnRequested.set(false)
        stopCapture(keepAlwaysOnRequest = false)
    }

    fun isAlwaysOnActive(): Boolean =
        inputMode == AudioInputMode.ALWAYS_ON && captureActive.get()

    fun audioInputMode(): AudioInputMode = inputMode

    fun voiceActivationThreshold(): Float = voiceActivationThreshold

    @Synchronized
    fun setAudioInputSettings(
        mode: AudioInputMode,
        threshold: Float
    ): Result<Unit> = runCatching {
        val normalized = threshold.coerceIn(0.005f, 0.50f)
        if (inputMode != mode) stopCapture(keepAlwaysOnRequest = false)

        inputMode = mode
        voiceActivationThreshold = normalized
        settings.setAudioInputSettings(mode, normalized)

        if (mode == AudioInputMode.ALWAYS_ON) {
            alwaysOnRequested.set(true)
            if (
                attached.get() && !inputMuted &&
                ContextCompat.checkSelfPermission(appContext, Manifest.permission.RECORD_AUDIO) ==
                PackageManager.PERMISSION_GRANTED
            ) {
                startAlwaysOn().getOrThrow()
            }
        } else {
            alwaysOnRequested.set(false)
        }
        Unit
    }

    private fun checkAudioCaptureAvailable() {
        check(attached.get()) { "Audio bridge is not attached" }
        check(!inputMuted) { "Microphone is muted" }
        if (
            ContextCompat.checkSelfPermission(appContext, Manifest.permission.RECORD_AUDIO) !=
            PackageManager.PERMISSION_GRANTED
        ) {
            error("RECORD_AUDIO permission is not granted")
        }
    }

    private fun startCaptureThread(mode: AudioInputMode) {
        val thread = Thread(
            { captureLoop(mode) },
            if (mode == AudioInputMode.ALWAYS_ON) "TS3-VoiceActivation" else "TS3-Microphone"
        ).apply {
            priority = Thread.MAX_PRIORITY
        }
        captureThread = thread
        thread.start()
    }

    @Synchronized
    private fun stopCapture(keepAlwaysOnRequest: Boolean) {
        val wasSending = transmitting.getAndSet(false)
        captureActive.set(false)
        captureThread?.interrupt()
        // Keep the thread reference until its finally block has released AudioRecord.
        // A camera stream must not open its recorder while this thread is still alive.
        outgoingPackets.clear()
        if (wasSending) offerPacket(ByteArray(0))
        micLevel = 0f
        if (!keepAlwaysOnRequest) alwaysOnRequested.set(false)
    }


    /**
     * Manual microphone mute.
     *
     * We intentionally keep ts3j Microphone.isMuted() false because its current
     * MicrophoneTask has a TODO in that branch and would not close an active
     * voice stream. Local mute is implemented by stopping AudioRecord and making
     * isReady() false; the backend separately publishes client_input_muted.
     */
    @Synchronized
    fun setInputMuted(muted: Boolean) {
        inputMuted = muted
        if (muted) {
            stopCapture(keepAlwaysOnRequest = true)
        }

        outgoingPackets.clear()
        micLevel = 0f

        if (
            !muted && inputMode == AudioInputMode.ALWAYS_ON &&
            alwaysOnRequested.get() && attached.get() &&
            ContextCompat.checkSelfPermission(appContext, Manifest.permission.RECORD_AUDIO) ==
            PackageManager.PERMISSION_GRANTED
        ) {
            startAlwaysOn()
        }


    }

    /** Wait for the stopped capture thread to release the physical microphone. */
    @Synchronized
    internal fun awaitMicrophoneRelease(): Boolean {
        val thread = captureThread ?: return true
        if (thread.isAlive) {
            try { thread.join(750) } catch (_: InterruptedException) {
                Thread.currentThread().interrupt()
                return false
            }
        }
        if (thread.isAlive) return false
        captureThread = null
        return true
    }

    fun isInputMuted(): Boolean = inputMuted

    fun inputDevices(): List<AudioDeviceOption> =
        listOf(AudioDeviceOption(null, "System default")) +
            availableInputs().map { AudioDeviceOption(it.id, deviceLabel(it), it.type) }

    fun outputDevices(): List<AudioDeviceOption> =
        listOf(AudioDeviceOption(null, "System default")) +
            selectableOutputs().map { AudioDeviceOption(it.id, deviceLabel(it), it.type) }

    private fun isPhysicalInputType(type: Int): Boolean =
        type == AudioDeviceInfo.TYPE_BUILTIN_MIC ||
            type == AudioDeviceInfo.TYPE_WIRED_HEADSET ||
            type == AudioDeviceInfo.TYPE_BLUETOOTH_SCO ||
            type == AudioDeviceInfo.TYPE_USB_DEVICE ||
            type == AudioDeviceInfo.TYPE_USB_HEADSET ||
            type == AudioDeviceInfo.TYPE_USB_ACCESSORY ||
            (android.os.Build.VERSION.SDK_INT >= 31 && type == AudioDeviceInfo.TYPE_BLE_HEADSET)

    private fun isPhysicalOutputType(type: Int): Boolean =
        type == AudioDeviceInfo.TYPE_BUILTIN_EARPIECE ||
            type == AudioDeviceInfo.TYPE_BUILTIN_SPEAKER ||
            type == AudioDeviceInfo.TYPE_WIRED_HEADSET ||
            type == AudioDeviceInfo.TYPE_WIRED_HEADPHONES ||
            type == AudioDeviceInfo.TYPE_BLUETOOTH_SCO ||
            type == AudioDeviceInfo.TYPE_BLUETOOTH_A2DP ||
            type == AudioDeviceInfo.TYPE_USB_DEVICE ||
            type == AudioDeviceInfo.TYPE_USB_HEADSET ||
            type == AudioDeviceInfo.TYPE_USB_ACCESSORY ||
            (Build.VERSION.SDK_INT >= 28 && type == AudioDeviceInfo.TYPE_HEARING_AID) ||
            (android.os.Build.VERSION.SDK_INT >= 31 &&
                (type == AudioDeviceInfo.TYPE_BLE_HEADSET || type == AudioDeviceInfo.TYPE_BLE_SPEAKER))


    fun preferredInputDeviceId(): Int? = inputPreference.resolve(availableInputs().map { it.port() })?.id

    fun preferredOutputDeviceId(): Int? = outputPreference.resolve(selectableOutputs().map { it.port() })?.id

    @Synchronized
    fun setPreferredDevices(inputId: Int?, outputId: Int?, changeInput: Boolean, changeOutput: Boolean): Result<Unit> = runCatching {
        val input = availableInputs().firstOrNull { it.id == inputId }
        val output = selectableOutputs().firstOrNull { it.id == outputId }
        check(!changeInput || inputId == null || input != null) { "Input device disconnected" }
        check(!changeOutput || outputId == null || output != null) { "Output device disconnected" }
        if (changeInput) {
            inputPreference = AudioPortPreference.of(input?.port())
            settings.setInputDevicePreference(inputPreference)
        }
        if (changeOutput) {
            outputPreference = AudioPortPreference.of(output?.port())
            settings.setOutputDevicePreference(outputPreference)
        }
        if (changeInput || changeOutput) {
            lastRouteAttemptAt = 0L
            routeAttempts = 0
        }
        if (attached.get()) {
            val accepted = applyCommunicationRoute()
            refreshRoute?.let { refresh ->
                routeHandler?.postDelayed(refresh, 1000L)
                routeHandler?.postDelayed(refresh, 3000L)
            }
            check(accepted) { "Android rejected the selected communication device" }
        }
    }.onFailure {
        lastError = rootMessage(it)
        Log.e(TAG, "Audio routing failed: ${rootMessage(it)}", rootThrowable(it))
    }

    fun setPlaybackMuted(muted: Boolean) {
        playbackMuted = muted

        playbackSessions.values.forEach { session ->
            session.setMuted(muted)
        }


    }

    fun stats(): AudioStats = AudioStats(
        attached = attached.get(),
        transmitting = transmitting.get(),
        captureActive = captureActive.get(),
        inputMode = inputMode,
        inputMuted = inputMuted,
        playbackMuted = playbackMuted,
        txPackets = txPackets.get(),
        rxPackets = rxPackets.get(),
        micReadyCalls = micReadyCalls.get(),
        micProvideCalls = micProvideCalls.get(),
        activeSpeakers = playbackSessions.size,
        micLevel = micLevel,
        lastError = lastError
    )

    private fun installMicrophone(socket: Any) {
        val setter = socket.javaClass.methods.firstOrNull {
            it.name == "setMicrophone" &&
                it.parameterTypes.size == 1
        } ?: error("ts3j setMicrophone(...) not found")

        val microphoneType = setter.parameterTypes[0]
        check(microphoneType.isInterface) {
            "ts3j microphone type is not an interface: ${microphoneType.name}"
        }

        val proxy = Proxy.newProxyInstance(
            microphoneType.classLoader,
            arrayOf(microphoneType)
        ) { instance, method, args ->
            when (method.name) {
                "toString" -> "AndroidTs3Microphone"
                "hashCode" -> System.identityHashCode(instance)
                "equals" -> instance === args?.firstOrNull()

                // Keep false: upstream ts3j's isMuted branch currently has a TODO.
                // Manual mute is represented by isReady=false + TS3 clientupdate.
                "isMuted" -> false

                "isReady" -> {
                    val calls = micReadyCalls.incrementAndGet()
                    val ready = !inputMuted &&
                        (transmitting.get() || outgoingPackets.isNotEmpty())

                    if (calls <= 5L || calls % 250L == 0L) {

                    }

                    ready
                }

                "getCodec" -> {
                    val constants = method.returnType.enumConstants
                        ?: error("Microphone.getCodec() does not return an enum")

                    constants.firstOrNull {
                        (it as? Enum<*>)?.name == "OPUS_VOICE"
                    } ?: constants.firstOrNull {
                        (it as? Enum<*>)?.name == "OPUS_MUSIC"
                    } ?: error(
                        "No OPUS codec in ${method.returnType.name}: " +
                            constants.joinToString()
                    )
                }

                "provide" -> {
                    val calls = micProvideCalls.incrementAndGet()
                    val packet = outgoingPackets.poll() ?: ByteArray(0)

                    if (packet.isNotEmpty()) {
                        val tx = txPackets.incrementAndGet()
                        if (tx <= 5L || tx % 100L == 0L) {

                        }
                    } else if (calls <= 5L || calls % 250L == 0L) {

                    }

                    packet
                }

                else -> defaultReturn(method.returnType)
            }
        }

        setter.invoke(socket, proxy)
        microphoneProxy = proxy


    }

    private fun installVoiceConsumer(
        socket: Any,
        setterName: String,
        whisper: Boolean
    ) {
        val setter = socket.javaClass.methods.firstOrNull {
            it.name == setterName &&
                it.parameterTypes.size == 1
        }

        if (setter == null) {
            Log.w(TAG, "$setterName(...) not found")
            return
        }

        val consumerType = setter.parameterTypes[0]
        check(consumerType.isInterface) {
            "$setterName parameter is not an interface: ${consumerType.name}"
        }

        val proxy = Proxy.newProxyInstance(
            consumerType.classLoader,
            arrayOf(consumerType)
        ) { instance, method, args ->
            when (method.name) {
                "toString" -> if (whisper) {
                    "AndroidTs3WhisperConsumer"
                } else {
                    "AndroidTs3VoiceConsumer"
                }

                "hashCode" -> System.identityHashCode(instance)
                "equals" -> instance === args?.firstOrNull()

                "accept" -> {
                    val packet = args?.firstOrNull()
                    if (packet != null) {
                        handleIncoming(packet, whisper)
                    }
                    null
                }

                else -> defaultReturn(method.returnType)
            }
        }

        setter.invoke(socket, proxy)

        if (whisper) {
            whisperHandlerProxy = proxy
        } else {
            voiceHandlerProxy = proxy
        }


    }

    private fun captureLoop(mode: AudioInputMode) {
        try {
            while (captureActive.get() && !Thread.currentThread().isInterrupted) {
                val selectedRoute = route
                // Some OEMs confirm the communication route only after recording
                // begins. The capture loop discards mismatched Bluetooth input.
                captureRoute(mode, selectedRoute)
                if (selectedRoute == route) break
            }
        } finally {
            if (transmitting.getAndSet(false)) {
                outgoingPackets.clear()
                offerPacket(ByteArray(0))
            }
            captureActive.set(false)
            micLevel = 0f
        }
    }

    @Suppress("MissingPermission")
    private fun captureRoute(mode: AudioInputMode, selectedRoute: RoutedAudio) {
        var recorder: AudioRecord? = null
        var aec: AcousticEchoCanceler? = null
        var ns: NoiseSuppressor? = null
        var agc: AutomaticGainControl? = null

        fun configure(effect: AudioEffect?, enabled: Boolean, name: String) {
            if (effect == null) return
            runCatching {
                val result = effect.setEnabled(enabled)
                if (result != AudioEffect.SUCCESS) Log.w(TAG, "$name control returned $result")
            }.onFailure { Log.w(TAG, "$name unavailable", it) }
        }

        try {
            val minBuffer = AudioRecord.getMinBufferSize(
                SAMPLE_RATE, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT
            )
            check(minBuffer > 0) { "AudioRecord unsupported: minBuffer=$minBuffer" }
            val bufferBytes = max(minBuffer * 2, FRAME_SAMPLES * 2 * 4)

            val source = if (selectedRoute.plan.media) MediaRecorder.AudioSource.VOICE_RECOGNITION
                else MediaRecorder.AudioSource.VOICE_COMMUNICATION
            recorder = createRecorder(source, bufferBytes, selectedRoute.plan)
                ?: createRecorder(MediaRecorder.AudioSource.MIC, bufferBytes, selectedRoute.plan)
                ?: error("Could not initialize AudioRecord at 48 kHz mono")

            val session = recorder.audioSessionId
            // OEM effects are optional and must never prevent voice capture.
            aec = runCatching { if (AcousticEchoCanceler.isAvailable()) AcousticEchoCanceler.create(session) else null }.getOrNull()
            ns = runCatching { if (NoiseSuppressor.isAvailable()) NoiseSuppressor.create(session) else null }.getOrNull()
            agc = runCatching { if (AutomaticGainControl.isAvailable()) AutomaticGainControl.create(session) else null }.getOrNull()
            var applied: AudioProcessingSettings? = null
            fun applyProcessingIfChanged() {
                val requested = processing
                if (requested == applied) return
                configure(aec, requested.echoCancellation, "AEC")
                configure(ns, requested.noiseSuppression, "NS")
                configure(agc, requested.automaticGain, "AGC")
                applied = requested
            }
            applyProcessingIfChanged()

            val pcm = ShortArray(FRAME_SAMPLES)
            val encoded = ByteArray(MAX_OPUS_PACKET)
            var lastVoiceAt = 0L
            var voiceOpen = false
            if (!captureActive.get() || selectedRoute != route || Thread.currentThread().isInterrupted) return
            recorder.startRecording()
            check(recorder.recordingState == AudioRecord.RECORDSTATE_RECORDING) { "AudioRecord did not start" }
            val recording = recorder
            val routingListener = AudioRouting.OnRoutingChangedListener { routing ->
                logRoute("capture.routed", "type=${routing.routedDevice?.type} id=${routing.routedDevice?.id}")
            }
            recording.addOnRoutingChangedListener(routingListener, null)
            try {
                logRoute("capture.started", "mode=$mode source=$source route=${selectedRoute.plan.input?.type} actual=${recording.routedDevice?.type}")
                while (captureActive.get() && selectedRoute == route && !Thread.currentThread().isInterrupted) {
                    applyProcessingIfChanged()
                    var offset = 0
                    while (offset < FRAME_SAMPLES && captureActive.get() && selectedRoute == route && !Thread.currentThread().isInterrupted) {
                        val read = recorder.read(pcm, offset, FRAME_SAMPLES - offset, AudioRecord.READ_BLOCKING)
                        if (read < 0) error("AudioRecord.read failed: $read")
                        offset += read
                    }
                    if (offset != FRAME_SAMPLES || selectedRoute != route || !captureActive.get()) break
                    if (selectedRoute.plan.output?.let { AudioRoutePolicy.isBluetoothMic(it.type) } == true &&
                        (!selectedRoute.ready || recording.routedDevice?.type != selectedRoute.plan.output.type)) {
                        // Wait for the paired headset source; don't leak samples from another mic.
                        micLevel = 0f
                        if (transmitting.getAndSet(false)) {
                            outgoingPackets.clear()
                            offerPacket(ByteArray(0))
                            voiceOpen = false
                        }
                        continue
                    }

                    updateMicLevel(pcm)
                    val shouldSend = when (mode) {
                        AudioInputMode.PTT -> true
                        AudioInputMode.ALWAYS_ON -> {
                            val now = System.currentTimeMillis()
                            if (micLevel >= voiceActivationThreshold) lastVoiceAt = now
                            lastVoiceAt > 0L && now - lastVoiceAt <= VOX_HANGOVER_MS
                        }
                    }

                    val activeVoice = shouldSend && !inputMuted

                    if (!activeVoice) {
                        transmitting.set(false)
                        if (voiceOpen) {
                            outgoingPackets.clear()
                            offerPacket(ByteArray(0))
                            voiceOpen = false
                        }
                        continue
                    }

                    transmitting.set(true)
                    voiceOpen = true

                    val bytes: Int = synchronized(encoder) {
                        encoder.encode(pcm, 0, FRAME_SAMPLES, encoded, 0, encoded.size)
                    }
                    if (bytes > 0 && selectedRoute == route && captureActive.get() && !inputMuted) {
                        offerPacket(encoded.copyOf(bytes))
                    }
                }
            } finally { recording.removeOnRoutingChangedListener(routingListener) }
        } catch (t: Throwable) {
            lastError = rootMessage(t)
            Log.e(TAG, "Capture loop failed: ${rootMessage(t)}", rootThrowable(t))
        } finally {
            runCatching {
                if (recorder?.recordingState == AudioRecord.RECORDSTATE_RECORDING) recorder?.stop()
            }
            runCatching { aec?.release() }
            runCatching { ns?.release() }
            runCatching { agc?.release() }
            runCatching { recorder?.release() }
            if (selectedRoute != route && transmitting.getAndSet(false)) {
                outgoingPackets.clear()
                offerPacket(ByteArray(0))
            }
            logRoute("capture.stopped", "mode=$mode reroute=${selectedRoute != route}")
        }
    }


    @Suppress("MissingPermission")
    private fun createRecorder(
        source: Int,
        bufferBytes: Int,
        plan: VoiceAudioRoute
    ): AudioRecord? = runCatching {
        val recorder = AudioRecord(
            source,
            SAMPLE_RATE,
            AudioFormat.CHANNEL_IN_MONO,
            AudioFormat.ENCODING_PCM_16BIT,
            bufferBytes
        )

        if (recorder.state != AudioRecord.STATE_INITIALIZED) {
            recorder.release()
            return@runCatching null
        }

        try {
            val device = plan.input?.let { port -> availableInputs().firstOrNull { it.id == port.id } }
            if (device != null) {
                val applied = recorder.setPreferredDevice(device)
                logRoute("capture.preference", "id=${device.id} type=${device.type} accepted=$applied")
            }
            recorder
        } catch (error: Throwable) {
            recorder.release()
            throw error
        }
    }.getOrNull()

    @Suppress("DEPRECATION")
    private fun releaseCommunicationRoute() {
        if (Build.VERSION.SDK_INT >= 31) {
            audioManager.clearCommunicationDevice()
        } else {
            if (legacyScoRequested) {
                audioManager.stopBluetoothSco()
                legacyScoRequested = false
            }
            audioManager.isBluetoothScoOn = false
            audioManager.isSpeakerphoneOn = false
        }
        requestedCommunicationId = null
        lastCommunicationId = null
        lastRouteAttemptAt = 0L
        routeAttempts = 0
    }

    /** Recompute the route independently of PTT. Never change global mode on a PTT press. */
    @Suppress("DEPRECATION")
    private fun applyCommunicationRoute(): Boolean {
        if (!attached.get()) return true
        val inputs = availableInputs()
        val outputs = selectableOutputs()
        val communication = communicationOutputs()
        // Migrate legacy IDs to stable device keys once the original port is present.
        if (inputPreference.key == null && inputPreference.id != null) {
            inputPreference.resolve(inputs.map { it.port() })?.let {
                inputPreference = AudioPortPreference.of(it)
                settings.setInputDevicePreference(inputPreference)
            }
        }
        if (outputPreference.key == null && outputPreference.id != null) {
            outputPreference.resolve(outputs.map { it.port() })?.let {
                outputPreference = AudioPortPreference.of(it)
                settings.setOutputDevicePreference(outputPreference)
            }
        }
        val plan = AudioRoutePolicy.select(
            inputs.map { it.port() }, outputs.map { it.port() }, communication.map { it.port() },
            inputPreference, outputPreference,
            if (Build.VERSION.SDK_INT >= 31) audioManager.communicationDevice?.id else null
        )
        val mode = if (plan.media) AudioManager.MODE_NORMAL else AudioManager.MODE_IN_COMMUNICATION
        val changed = route.plan != plan
        if (changed) routeAttempts = 0
        val now = android.os.SystemClock.elapsedRealtime()
        val modeChanged = route.generation == 0L || changed || lastRouteAttemptAt == 0L
        var accepted = true
        if (plan.media) {
            if (changed || requestedCommunicationId != null || legacyScoRequested) releaseCommunicationRoute()
            if (modeChanged && audioManager.mode != mode) audioManager.mode = mode
        } else {
            if (modeChanged && audioManager.mode != mode) audioManager.mode = mode
            val device = communication.firstOrNull { it.id == plan.output?.id }
            if (Build.VERSION.SDK_INT >= 31) {
                if (device == null) {
                    if (changed || requestedCommunicationId != null) releaseCommunicationRoute()
                } else if (changed || lastRouteAttemptAt == 0L ||
                    ((requestedCommunicationId != device.id || audioManager.communicationDevice?.id != device.id) &&
                        routeAttempts < 3 && now - lastRouteAttemptAt >= 900L)) {
                    routeAttempts++
                    lastRouteAttemptAt = now
                    accepted = audioManager.setCommunicationDevice(device)
                    if (!accepted) {
                        audioManager.clearCommunicationDevice()
                        accepted = audioManager.setCommunicationDevice(device)
                    }
                    requestedCommunicationId = if (accepted) device.id else null
                    logRoute("communication.request", "type=${device.type} id=${device.id} accepted=$accepted actual=${audioManager.communicationDevice?.id}")
                }
            } else {
                val sco = device?.type == AudioDeviceInfo.TYPE_BLUETOOTH_SCO
                if (sco && !legacyScoRequested) {
                    audioManager.startBluetoothSco()
                    legacyScoRequested = true
                    audioManager.isBluetoothScoOn = true
                } else if (!sco && legacyScoRequested) {
                    audioManager.stopBluetoothSco()
                    audioManager.isBluetoothScoOn = false
                    legacyScoRequested = false
                }
                if (changed || lastRouteAttemptAt == 0L) {
                    audioManager.isSpeakerphoneOn = device?.type == AudioDeviceInfo.TYPE_BUILTIN_SPEAKER
                    lastRouteAttemptAt = now
                }
                requestedCommunicationId = device?.id
            }
        }
        val actualId = if (Build.VERSION.SDK_INT >= 31 && !plan.media) audioManager.communicationDevice?.id else null
        val effectiveChanged = actualId != lastCommunicationId || lastScoConnected != legacyScoConnected
        lastCommunicationId = actualId
        lastScoConnected = legacyScoConnected
        if (modeChanged) lastRouteAttemptAt = now
        val bluetoothCall = plan.output?.let { AudioRoutePolicy.isBluetoothMic(it.type) } == true
        val ready = !bluetoothCall || if (Build.VERSION.SDK_INT >= 31) {
            actualId == plan.output?.id
        } else legacyScoConnected
        if (changed || effectiveChanged || modeChanged || ready != route.ready) {
            route = RoutedAudio(plan, route.generation + 1, ready)
            // Preserve decoder state and individual volume, but release incompatible AudioTracks
            // now, so the next packet opens a track with fresh Android routing/attributes.
            playbackSessions.values.forEach { it.invalidateTrack() }
            logRoute("changed", "generation=${route.generation} media=${plan.media} output=${plan.output?.type}:${plan.output?.id} input=${plan.input?.type}:${plan.input?.id} mode=${audioManager.mode} ready=$ready")
            logRoute("devices", "inputs=${inputs.joinToString(",") { "${it.type}:${it.id}" }} outputs=${outputs.joinToString(",") { "${it.type}:${it.id}" }} communication=${communication.joinToString(",") { "${it.type}:${it.id}" }}")
        }
        return accepted
    }

    @SuppressLint("InlinedApi")
    private fun deviceLabel(device: AudioDeviceInfo): String {
        val type = when (device.type) {
            AudioDeviceInfo.TYPE_BUILTIN_EARPIECE -> "Earpiece"
            AudioDeviceInfo.TYPE_BUILTIN_SPEAKER -> "Speaker"
            AudioDeviceInfo.TYPE_BUILTIN_MIC -> "Built-in mic"
            AudioDeviceInfo.TYPE_WIRED_HEADSET -> "Wired headset"
            AudioDeviceInfo.TYPE_WIRED_HEADPHONES -> "Wired headphones"
            AudioDeviceInfo.TYPE_BLUETOOTH_SCO -> "Bluetooth headset (calls)"
            AudioDeviceInfo.TYPE_BLUETOOTH_A2DP -> "Bluetooth audio (stereo)"
            AudioDeviceInfo.TYPE_BLE_HEADSET -> "Bluetooth LE headset"
            AudioDeviceInfo.TYPE_BLE_SPEAKER -> "Bluetooth LE speaker"
            AudioDeviceInfo.TYPE_HEARING_AID -> "Hearing aid"
            AudioDeviceInfo.TYPE_USB_DEVICE -> "USB audio"
            AudioDeviceInfo.TYPE_USB_HEADSET -> "USB headset"
            AudioDeviceInfo.TYPE_USB_ACCESSORY -> "USB accessory"
            AudioDeviceInfo.TYPE_TELEPHONY -> "Telephony"
            else -> "Audio device ${device.type}"
        }

        val product = device.productName?.toString()?.trim().orEmpty()

        return if (
            product.isNotBlank() &&
            !product.equals(type, ignoreCase = true)
        ) {
            "$type — $product"
        } else {
            type
        }
    }

    private fun offerPacket(packet: ByteArray) {
        if (!outgoingPackets.offer(packet)) {
            // Voice must stay real-time. Drop the oldest packet rather than
            // increasing latency without bound.
            outgoingPackets.poll()
            outgoingPackets.offer(packet)
            Log.w(TAG, "TX queue overflow; dropped oldest voice frame")
        }
    }

    private fun updateMicLevel(pcm: ShortArray) {
        var peak = 0

        for (sample in pcm) {
            peak = max(peak, abs(sample.toInt()))
        }

        micLevel = (peak / 32768f).coerceIn(0f, 1f)
    }

    private fun handleIncoming(packet: Any, whisper: Boolean) {
        if (!attached.get()) return
        try {
            val payload = extractByteArray(packet)

            if (payload == null) {
                Log.w(
                    TAG,
                    "Voice packet has no byte[] payload: ${describeObject(packet)}"
                )
                return
            }

            val clientId = extractInt(
                packet,
                "getClientId",
                "getClientID",
                "getSourceClientId",
                "getSourceClientID",
                "getSenderId",
                "getSenderID"
            ) ?: -1

            val codecName = extractEnumName(
                packet,
                "getCodec",
                "getCodecType"
            ) ?: "OPUS_VOICE"

            if (!codecName.contains("OPUS", ignoreCase = true)) {
                Log.w(
                    TAG,
                    "Unsupported incoming codec=$codecName client=$clientId"
                )
                return
            }

            if (payload.isEmpty()) {
                playbackSessions.remove(clientId)?.close()

                return
            }

            val channels = if (
                codecName.contains("MUSIC", ignoreCase = true)
            ) {
                2
            } else {
                1
            }

            val session = playbackSessions.compute(clientId) { _, existing ->
                if (existing == null || existing.channels != channels) {
                    existing?.close()
                    PlaybackSession(
                        clientId = clientId,
                        channels = channels,
                        muted = playbackMuted
                    )
                } else {
                    existing
                }
            } ?: return

            // A valid packet represents actual remote transmission, not merely
            // an enabled microphone. Refresh the ring while packets arrive.
            if (clientId > 0) {
                recentVoicePackets[clientId] = android.os.SystemClock.elapsedRealtime()
            }
            session.decodeAndPlay(payload)
            rxPackets.incrementAndGet()

            if (rxPackets.get() <= 5L || rxPackets.get() % 100L == 0L) {

            }
        } catch (t: Throwable) {
            lastError = rootMessage(t)
            Log.e(
                TAG,
                "Voice decode failed: ${rootMessage(t)}; packet=${describeObject(packet)}",
                rootThrowable(t)
            )
        }
    }

    /**
     * ts3j snapshot classes have changed names over time, so inspect all simple
     * zero-arg byte[] getters and then byte[] fields.
     */
    private fun extractByteArray(target: Any): ByteArray? {
        val preferredNames = listOf(
            "getData",
            "getPayload",
            "getVoiceData",
            "getAudioData",
            "getPacketData",
            "getCodecData"
        )

        preferredNames.forEach { name ->
            val value = runCatching {
                target.javaClass.methods.firstOrNull {
                    it.name.equals(name, ignoreCase = true) &&
                        it.parameterTypes.isEmpty() &&
                        it.returnType == ByteArray::class.java
                }?.invoke(target)
            }.getOrNull()

            if (value is ByteArray) {
                return value
            }
        }

        target.javaClass.methods.firstOrNull {
            it.parameterTypes.isEmpty() &&
                it.returnType == ByteArray::class.java
        }?.let { method ->
            val value = runCatching { method.invoke(target) }.getOrNull()
            if (value is ByteArray) return value
        }

        allFields(target.javaClass).firstOrNull {
            it.type == ByteArray::class.java
        }?.let { field ->
            field.isAccessible = true
            val value = runCatching { field.get(target) }.getOrNull()
            if (value is ByteArray) return value
        }

        return null
    }

    private fun extractInt(
        target: Any,
        vararg names: String
    ): Int? {
        names.forEach { name ->
            val value = runCatching {
                target.javaClass.methods.firstOrNull {
                    it.name.equals(name, ignoreCase = true) &&
                        it.parameterTypes.isEmpty()
                }?.invoke(target)
            }.getOrNull()

            if (value is Number) return value.toInt()
        }

        return null
    }

    private fun extractEnumName(
        target: Any,
        vararg names: String
    ): String? {
        names.forEach { name ->
            val value = runCatching {
                target.javaClass.methods.firstOrNull {
                    it.name.equals(name, ignoreCase = true) &&
                        it.parameterTypes.isEmpty()
                }?.invoke(target)
            }.getOrNull()

            if (value is Enum<*>) return value.name
            if (value != null) return value.toString()
        }

        return null
    }

    private fun describeObject(target: Any): String {
        val methods = target.javaClass.methods
            .filter { it.parameterTypes.isEmpty() }
            .map(Method::getName)
            .distinct()
            .sorted()
            .take(30)

        val fields = allFields(target.javaClass)
            .map { "${it.name}:${it.type.simpleName}" }
            .take(20)

        return "${target.javaClass.name} methods=$methods fields=$fields"
    }

    private fun allFields(type: Class<*>): List<Field> {
        val result = mutableListOf<Field>()
        var current: Class<*>? = type

        while (current != null && current != Any::class.java) {
            result += current.declaredFields
            current = current.superclass
        }

        return result
    }

    private fun defaultReturn(type: Class<*>): Any? = when (type) {
        java.lang.Boolean.TYPE -> false
        java.lang.Byte.TYPE -> 0.toByte()
        java.lang.Short.TYPE -> 0.toShort()
        java.lang.Integer.TYPE -> 0
        java.lang.Long.TYPE -> 0L
        java.lang.Float.TYPE -> 0f
        java.lang.Double.TYPE -> 0.0
        java.lang.Character.TYPE -> '\u0000'
        java.lang.Void.TYPE -> null
        else -> null
    }

    private fun rootThrowable(t: Throwable): Throwable {
        var current = t
        while (current.cause != null && current.cause !== current) {
            current = current.cause!!
        }
        return current
    }

    private fun rootMessage(t: Throwable): String {
        val root = rootThrowable(t)
        return root.message ?: root.toString()
    }

    private inner class PlaybackSession(
        val clientId: Int,
        val channels: Int,
        muted: Boolean
    ) {
        private val decoder: OpusDecoder = OpusDecoder(SAMPLE_RATE, channels)

        private var audioTrack: AudioTrack? = null
        private var trackListener: AudioRouting.OnRoutingChangedListener? = null
        private var trackGeneration = -1L
        private val pcm = ShortArray(MAX_DECODE_SAMPLES * channels)
        private val convertedPcm = ShortArray(MAX_DECODE_SAMPLES * 2)

        @Volatile private var mutedNow = muted
        @Volatile private var individualVolume = clientVolume(clientId)
        @Volatile private var closed = false

        private fun newTrack(selectedRoute: RoutedAudio): AudioTrack {
            val plan = selectedRoute.plan
            // OPUS_VOICE is mono, but duplicate it to stereo PCM for media sinks.
            // OPUS_MUSIC retains the original left/right channels.
            val playbackChannels = if (plan.media) 2 else if (plan.classicSco) 1 else channels
            val mask = if (playbackChannels == 2) AudioFormat.CHANNEL_OUT_STEREO else AudioFormat.CHANNEL_OUT_MONO
            val track = AudioTrack.Builder()
                .setAudioAttributes(AudioAttributes.Builder()
                    .setUsage(if (plan.media) AudioAttributes.USAGE_MEDIA else AudioAttributes.USAGE_VOICE_COMMUNICATION)
                    .setContentType(if (channels == 2) AudioAttributes.CONTENT_TYPE_MUSIC else AudioAttributes.CONTENT_TYPE_SPEECH)
                    .build())
                .setAudioFormat(AudioFormat.Builder().setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                    .setSampleRate(SAMPLE_RATE).setChannelMask(mask).build())
                .setBufferSizeInBytes(max(AudioTrack.getMinBufferSize(SAMPLE_RATE, mask,
                    AudioFormat.ENCODING_PCM_16BIT), SAMPLE_RATE * playbackChannels))
                .setTransferMode(AudioTrack.MODE_STREAM)
                .build()
            try {
                check(track.state == AudioTrack.STATE_INITIALIZED) { "AudioTrack initialization failed" }
                // Communication routing is owned by AudioManager, not per-track hints.
                // A2DP/media sinks are intentionally outside availableCommunicationDevices.
                if (plan.media || Build.VERSION.SDK_INT < 31 && !plan.classicSco) {
                    val device = plan.output?.let { port -> availableOutputs().firstOrNull { it.id == port.id } }
                    val accepted = track.setPreferredDevice(device)
                    logRoute("playback.preference", "type=${device?.type} id=${device?.id} accepted=$accepted")
                }
                track.setVolume(if (mutedNow) 0f else individualVolume.coerceAtMost(1f))
                val listener = AudioRouting.OnRoutingChangedListener { routing ->
                    logRoute("playback.routed", "type=${routing.routedDevice?.type} id=${routing.routedDevice?.id}")
                }
                track.addOnRoutingChangedListener(listener, null)
                trackListener = listener
                track.play()
                logRoute("playback.opened", "media=${plan.media} channels=$playbackChannels actual=${track.routedDevice?.type}")
                return track
            } catch (error: Throwable) {
                trackListener?.let { runCatching { track.removeOnRoutingChangedListener(it) } }
                trackListener = null
                track.release()
                throw error
            }
        }

        @Synchronized
        fun decodeAndPlay(payload: ByteArray) {
            if (closed || !attached.get()) return
            val selectedRoute = route
            val samples = decoder.decode(payload, 0, payload.size, pcm, 0, MAX_DECODE_SAMPLES, false)
            if (samples <= 0) return
            if (trackGeneration != selectedRoute.generation || audioTrack == null) {
                invalidateTrack()
                audioTrack = newTrack(selectedRoute)
                trackGeneration = selectedRoute.generation
            }
            val track = audioTrack ?: return
            val outputChannels = track.channelCount
            val gain = if (individualVolume > 1f && !mutedNow) individualVolume else 1f
            val total = samples * outputChannels
            // An active track may be required to trigger asynchronous BT routing.
            // Feed silence until the desired communication route is confirmed.
            val output = if (!selectedRoute.ready) {
                convertedPcm.fill(0, 0, total)
                convertedPcm
            } else convertPlaybackPcm(pcm, samples, channels, outputChannels, gain, convertedPcm)
            val deadline = android.os.SystemClock.elapsedRealtime() + 20L
            var offset = 0
            while (offset < total && attached.get() && route == selectedRoute) {
                val written = track.write(output, offset, total - offset, AudioTrack.WRITE_NON_BLOCKING)
                if (written < 0) {
                    logRoute("playback.write.failed", "code=$written")
                    invalidateTrack()
                    break
                }
                offset += written
                if (offset == total || android.os.SystemClock.elapsedRealtime() >= deadline) break
                if (written == 0) {
                    try { Thread.sleep(2L) } catch (_: InterruptedException) { Thread.currentThread().interrupt(); break }
                }
            }
        }

        @Synchronized
        fun setMuted(muted: Boolean) {
            mutedNow = muted
            applyVolume()
        }

        @Synchronized
        fun setIndividualVolume(value: Float) {
            individualVolume = value
            applyVolume()
        }

        private fun applyVolume() {
            runCatching { audioTrack?.setVolume(if (mutedNow) 0f else individualVolume.coerceAtMost(1f)) }
        }

        @Synchronized
        fun invalidateTrack() {
            val track = audioTrack ?: return
            audioTrack = null
            trackGeneration = -1
            trackListener?.let { runCatching { track.removeOnRoutingChangedListener(it) } }
            trackListener = null
            runCatching { track.pause() }
            runCatching { track.flush() }
            runCatching { track.release() }
        }

        @Synchronized
        fun close() {
            if (closed) return
            closed = true
            invalidateTrack()
        }
    }

    companion object {
        private const val TAG = "TS3AUDIO"

        private const val SAMPLE_RATE = 48_000
        private const val TX_CHANNELS = 1
        private const val FRAME_SAMPLES = 960 // 20 ms @ 48 kHz
        private const val TX_BITRATE = 32_000
        private const val MAX_OPUS_PACKET = 1275
        private const val MAX_DECODE_SAMPLES = 5760 // 120 ms @ 48 kHz
        private const val MAX_TX_QUEUE = 12
        private const val VOX_HANGOVER_MS = 420L
    }
}
