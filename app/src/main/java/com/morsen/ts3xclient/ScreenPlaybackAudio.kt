package com.morsen.ts3xclient

import android.Manifest
import android.content.Context
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioPlaybackCaptureConfiguration
import android.media.AudioRecord
import android.media.MediaRecorder
import android.media.projection.MediaProjection
import android.os.Build
import androidx.annotation.RequiresApi
import androidx.annotation.RequiresPermission
import org.webrtc.audio.JavaAudioDeviceModule
import java.nio.ByteBuffer
import java.util.concurrent.locks.LockSupport
import kotlin.math.min

internal interface StreamPcmCapture : AutoCloseable {
    fun read(destination: ByteBuffer): Int

    companion object { const val SAMPLE_RATE = 48_000 }
}

/**
 * Captures only permitted media/game playback in the user's profile.
 * The same MediaProjection instance as the video is used; no second consent token,
 * no microphone input and no capture of the app's own (potentially remote) audio.
 */
@RequiresApi(Build.VERSION_CODES.Q)
internal class ScreenPlaybackAudio @RequiresPermission(Manifest.permission.RECORD_AUDIO) constructor(
    context: Context, projection: MediaProjection
) : StreamPcmCapture {
    private val lock = Any()
    private var recorder: AudioRecord? = null

    init {
        val config = AudioPlaybackCaptureConfiguration.Builder(projection)
            .addMatchingUsage(AudioAttributes.USAGE_MEDIA)
            .addMatchingUsage(AudioAttributes.USAGE_GAME)
            .addMatchingUsage(AudioAttributes.USAGE_UNKNOWN)
            .excludeUid(context.applicationInfo.uid)
            .build()
        val minimum = AudioRecord.getMinBufferSize(SAMPLE_RATE, AudioFormat.CHANNEL_IN_MONO,
            AudioFormat.ENCODING_PCM_16BIT)
        check(minimum > 0) { "Playback capture format is unavailable" }
        val record = AudioRecord.Builder()
            .setAudioPlaybackCaptureConfig(config)
            .setAudioFormat(AudioFormat.Builder().setSampleRate(SAMPLE_RATE)
                .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                .setChannelMask(AudioFormat.CHANNEL_IN_MONO).build())
            .setBufferSizeInBytes(maxOf(minimum * 2, SAMPLE_RATE / 10 * 2))
            .build()
        try {
            check(record.state == AudioRecord.STATE_INITIALIZED) { "Cannot initialize playback capture" }
            record.startRecording()
            check(record.recordingState == AudioRecord.RECORDSTATE_RECORDING) { "Cannot start playback capture" }
            recorder = record
        } catch (error: Throwable) {
            runCatching { record.release() }
            throw error
        }
    }

    // Nonblocking so stopping a stream cannot deadlock on the WebRTC record callback.
    override fun read(destination: ByteBuffer): Int = synchronized(lock) {
        recorder?.read(destination, destination.capacity(), AudioRecord.READ_NON_BLOCKING) ?: 0
    }

    override fun close() = synchronized(lock) {
        recorder?.let {
            recorder = null
            runCatching { it.stop() }
            runCatching { it.release() }
        }
        Unit
    }

    companion object {
        const val SAMPLE_RATE = StreamPcmCapture.SAMPLE_RATE
    }
}

/** The channel recorder has already been muted and released before opening this mic. */
internal class StreamMicrophoneAudio @RequiresPermission(Manifest.permission.RECORD_AUDIO) constructor() : StreamPcmCapture {
    private val lock = Any()
    private var recorder: AudioRecord? = null

    init {
        val rate = StreamPcmCapture.SAMPLE_RATE
        val minimum = AudioRecord.getMinBufferSize(rate, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT)
        check(minimum > 0) { "Microphone capture format is unavailable" }
        val record = AudioRecord.Builder()
            .setAudioSource(MediaRecorder.AudioSource.VOICE_COMMUNICATION)
            .setAudioFormat(AudioFormat.Builder().setSampleRate(rate)
                .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                .setChannelMask(AudioFormat.CHANNEL_IN_MONO).build())
            .setBufferSizeInBytes(maxOf(minimum * 2, rate / 10 * 2))
            .build()
        try {
            check(record.state == AudioRecord.STATE_INITIALIZED) { "Cannot initialize stream microphone" }
            record.startRecording()
            check(record.recordingState == AudioRecord.RECORDSTATE_RECORDING) { "Cannot start stream microphone" }
            recorder = record
        } catch (error: Throwable) {
            runCatching { record.release() }
            throw error
        }
    }

    override fun read(destination: ByteBuffer): Int = synchronized(lock) {
        recorder?.read(destination, destination.capacity(), AudioRecord.READ_NON_BLOCKING) ?: 0
    }

    override fun close() = synchronized(lock) {
        recorder?.let {
            recorder = null
            runCatching { it.stop() }
            runCatching { it.release() }
        }
        Unit
    }
}

/**
 * WebRTC's external PCM callback runs without a hardware mic. Pace its 10 ms
 * frames explicitly since there is no blocking microphone read to do so.
 * Missing or short frames are padded with silence; only the explicitly selected source is read.
 */
internal class ScreenAudioInput(
    private val capture: () -> StreamPcmCapture?,
    private val onFailure: (StreamPcmCapture, Throwable) -> Unit
) : JavaAudioDeviceModule.AudioBufferCallback {
    private var nextFrameAt = 0L
    private var failedCapture: StreamPcmCapture? = null

    override fun onBuffer(buffer: ByteBuffer, audioFormat: Int, channelCount: Int,
                          sampleRate: Int, bytesRead: Int, captureTimeNs: Long): Long {
        val length = buffer.capacity()
        val now = System.nanoTime()
        val interval = if (sampleRate > 0 && channelCount > 0)
            (length * 1_000_000_000L / (sampleRate.toLong() * channelCount * 2)).coerceIn(1_000_000L, 40_000_000L)
            else 10_000_000L
        val target = if (nextFrameAt == 0L || now - nextFrameAt > interval * 2) now else nextFrameAt
        var remaining = target - System.nanoTime()
        while (remaining > 0 && !Thread.currentThread().isInterrupted) {
            LockSupport.parkNanos(remaining)
            remaining = target - System.nanoTime()
        }
        nextFrameAt = target + interval

        buffer.clear()
        var copied = 0
        run {
            val input = capture()
            if (input !== failedCapture) failedCapture = null
            if (input != null && input !== failedCapture) {
                try {
                    check(audioFormat == AudioFormat.ENCODING_PCM_16BIT && channelCount == 1 &&
                        sampleRate == StreamPcmCapture.SAMPLE_RATE) { "Unexpected WebRTC audio format" }
                    val count = input.read(buffer)
                    check(count >= 0) { "Stream audio capture failed ($count)" }
                    copied = min(count, length)
                } catch (error: Exception) {
                    failedCapture = input
                    onFailure(input, error)
                }
            }
        }
        // AudioRecord writes at the start of the direct buffer, independent of position.
        for (i in copied until length) buffer.put(i, 0.toByte())
        buffer.clear()
        return System.nanoTime()
    }
}
