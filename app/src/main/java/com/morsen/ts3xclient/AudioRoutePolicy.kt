package com.morsen.ts3xclient

import android.media.AudioDeviceInfo as Device
import android.annotation.SuppressLint

/** A device ID is only valid for the current connection to Android's audio service. */
internal data class AudioPort(val id: Int, val type: Int, val address: String = "", val name: String = "") {
    val key: String get() = "$type:${address.ifBlank { name }}"
}

internal data class AudioPortPreference(val id: Int?, val key: String? = null) {
    fun resolve(ports: List<AudioPort>): AudioPort? {
        if (key == null) return ports.firstOrNull { it.id == id }
        val matches = ports.filter { it.key == key }
        return matches.firstOrNull { it.id == id } ?: matches.singleOrNull()
    }

    companion object {
        fun of(port: AudioPort?) = AudioPortPreference(port?.id, port?.key)
    }
}

internal data class VoiceAudioRoute(
    val output: AudioPort?,
    val input: AudioPort?,
    val media: Boolean
) {
    val classicSco: Boolean get() = output?.type == Device.TYPE_BLUETOOTH_SCO
}

// Device type constants are inlined ints, and unavailable types never appear in the device list.
@SuppressLint("InlinedApi")
internal object AudioRoutePolicy {
    fun isBluetoothMic(type: Int) = type == Device.TYPE_BLUETOOTH_SCO || type == Device.TYPE_BLE_HEADSET
    fun isMediaOnly(type: Int) = type == Device.TYPE_BLUETOOTH_A2DP ||
        type == Device.TYPE_BLE_SPEAKER || type == Device.TYPE_HEARING_AID
    private fun isExternal(type: Int) = type != Device.TYPE_BUILTIN_SPEAKER &&
        type != Device.TYPE_BUILTIN_EARPIECE && type != Device.TYPE_BUILTIN_MIC

    private fun sameAccessory(a: AudioPort, b: AudioPort): Boolean =
        if (a.address.isNotBlank() && b.address.isNotBlank()) a.address == b.address
        else a.name.isNotBlank() && a.name == b.name

    fun select(
        inputs: List<AudioPort>,
        outputs: List<AudioPort>,
        communication: List<AudioPort>,
        inputPreference: AudioPortPreference,
        outputPreference: AudioPortPreference,
        currentCommunicationId: Int? = null
    ): VoiceAudioRoute {
        val requestedInput = inputPreference.resolve(inputs)
        val requestedOutput = outputPreference.resolve(outputs)
        val builtInMic = inputs.firstOrNull { it.type == Device.TYPE_BUILTIN_MIC }
        val externalCommunication = communication.filter { isExternal(it.type) && !isMediaOnly(it.type) }
        val externalMedia = outputs.filter { isMediaOnly(it.type) }
        val stereoPreferred = requestedInput != null && !isBluetoothMic(requestedInput.type)
        val matchingHeadset = requestedInput?.takeIf { isBluetoothMic(it.type) }?.let { mic ->
            externalCommunication.firstOrNull { it.type == mic.type && sameAccessory(it, mic) }
                ?: externalCommunication.filter { it.type == mic.type }.singleOrNull()
        }
        val active = externalCommunication.firstOrNull { it.id == currentCommunicationId }
        val stereo = externalMedia.firstOrNull { candidate ->
            candidate.type == Device.TYPE_BLUETOOTH_A2DP &&
                externalCommunication.any { it.type == Device.TYPE_BLUETOOTH_SCO && sameAccessory(it, candidate) }
        } ?: externalMedia.firstOrNull()
        val automatic = matchingHeadset
            ?: active?.takeUnless { stereoPreferred && it.type == Device.TYPE_BLUETOOTH_SCO }
            ?: externalCommunication.firstOrNull { it.type == Device.TYPE_BLE_HEADSET }
            ?: externalCommunication.firstOrNull { !isBluetoothMic(it.type) }
            ?: stereo?.takeIf { stereoPreferred }
            ?: externalCommunication.firstOrNull()
            ?: externalMedia.firstOrNull()
        val output = requestedOutput ?: automatic
        // An explicit local microphone and explicit SCO sink are incompatible on
        // many OEMs. Report the effective paired route rather than silently asking
        // Android to combine two incompatible endpoints.
        val media = output != null && (isMediaOnly(output.type) || communication.none { it.id == output.id })
        val input = when {
            media -> requestedInput?.takeUnless { isBluetoothMic(it.type) } ?: builtInMic
            output != null && isBluetoothMic(output.type) -> {
                // Android selects the matching input for a communication sink.
                // Do not pin an input to another Bluetooth accessory or force A2DP + SCO.
                requestedInput?.takeIf { it.type == output.type && sameAccessory(it, output) }
            }
            requestedInput != null && isBluetoothMic(requestedInput.type) -> null
            else -> requestedInput
        }
        return VoiceAudioRoute(output, input, media)
    }
}

/** Convert PCM channel layout without pretending mono voice contains stereo information. */
internal fun convertPlaybackPcm(pcm: ShortArray, frames: Int, from: Int, to: Int, gain: Float = 1f,
                                scratch: ShortArray? = null): ShortArray {
    fun scale(sample: Int): Short = (sample * gain).toInt()
        .coerceIn(Short.MIN_VALUE.toInt(), Short.MAX_VALUE.toInt()).toShort()
    if (from == to) {
        if (gain != 1f) for (i in 0 until frames * from) pcm[i] = scale(pcm[i].toInt())
        return pcm
    }
    val output = scratch?.takeIf { it.size >= frames * to } ?: ShortArray(frames * to)
    for (i in 0 until frames) {
        if (from == 1) {
            val sample = scale(pcm[i].toInt())
            output[i * 2] = sample
            output[i * 2 + 1] = sample
        } else {
            output[i] = scale((pcm[i * 2].toInt() + pcm[i * 2 + 1].toInt()) / 2)
        }
    }
    return output
}
