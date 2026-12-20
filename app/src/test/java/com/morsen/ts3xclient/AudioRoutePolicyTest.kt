package com.morsen.ts3xclient

import android.media.AudioDeviceInfo as Device
import org.junit.Assert.*
import org.junit.Test

class AudioRoutePolicyTest {
    private val speaker = AudioPort(1, Device.TYPE_BUILTIN_SPEAKER)
    private val ear = AudioPort(2, Device.TYPE_BUILTIN_EARPIECE)
    private val mic = AudioPort(3, Device.TYPE_BUILTIN_MIC)
    private val stereo = AudioPort(4, Device.TYPE_BLUETOOTH_A2DP, "headset", "Headset")
    private val sco = AudioPort(5, Device.TYPE_BLUETOOTH_SCO, "headset", "Headset")
    private val scoMic = sco.copy(id = 6)
    private val le = AudioPort(7, Device.TYPE_BLE_HEADSET, "le")
    private val leMic = le.copy(id = 8)
    private val column = AudioPort(9, Device.TYPE_BLUETOOTH_A2DP, "speaker")
    private val default = AudioPortPreference(null)

    private fun select(
        inputs: List<AudioPort> = listOf(mic),
        outputs: List<AudioPort> = listOf(speaker, ear),
        communication: List<AudioPort> = outputs.filterNot { AudioRoutePolicy.isMediaOnly(it.type) },
        input: AudioPortPreference = default, output: AudioPortPreference = default,
        active: Int? = null
    ) = AudioRoutePolicy.select(inputs, outputs, communication, input, output, active)

    @Test fun systemDefaultUsesMediaOnlyBluetoothSpeakerAndLocalMic() {
        val route = select(outputs = listOf(speaker, column))
        assertEquals(column, route.output)
        assertEquals(mic, route.input)
        assertTrue(route.media)
    }

    @Test fun systemDefaultSelectsHeadsetCallProfileWhenBothProfilesAvailable() {
        val route = select(listOf(mic, scoMic), listOf(speaker, stereo, sco))
        assertEquals(sco, route.output)
        assertNull(route.input)
        assertTrue(route.classicSco)
        assertFalse(route.media)
    }

    @Test fun explicitStereoDoesNotActivateScoEvenWithBluetoothMicPreference() {
        val route = select(listOf(mic, scoMic), listOf(speaker, stereo, sco),
            input = AudioPortPreference.of(scoMic), output = AudioPortPreference.of(stereo))
        assertEquals(stereo, route.output)
        assertEquals(mic, route.input)
        assertTrue(route.media)
    }

    @Test fun localMicrophonePreferenceSelectsStereoOnDualProfileHeadset() {
        val route = select(listOf(mic, scoMic), listOf(speaker, stereo, sco),
            input = AudioPortPreference.of(mic), active = sco.id)
        assertEquals(stereo, route.output)
        assertEquals(mic, route.input)
    }

    @Test fun explicitSpeakerOverridesAutomaticBluetooth() {
        val route = select(listOf(mic, scoMic), listOf(speaker, stereo, sco),
            output = AudioPortPreference.of(speaker))
        assertEquals(speaker, route.output)
        assertFalse(route.media)
        assertFalse(route.classicSco)
    }

    @Test fun reconnectResolvesSavedKeyRatherThanReusedId() {
        val preference = AudioPortPreference.of(stereo)
        val reconnected = stereo.copy(id = 45)
        assertEquals(reconnected, preference.resolve(listOf(column.copy(id = stereo.id), reconnected)))
        assertNull(preference.resolve(listOf(column.copy(id = stereo.id))))
        assertEquals(reconnected, select(outputs = listOf(speaker, reconnected), output = preference).output)
    }

    @Test fun removedExplicitDeviceFallsBackToAvailableRoute() {
        val route = select(output = AudioPortPreference.of(stereo))
        assertNull(route.output)
        assertFalse(route.media)
    }

    @Test fun leAudioIsPreferredToClassicScoWhenNoRouteIsActive() {
        val route = select(listOf(mic, scoMic, leMic), listOf(speaker, sco, le, stereo))
        assertEquals(le, route.output)
        assertFalse(route.classicSco)
        assertFalse(route.media)
    }

    @Test fun explicitHeadsetInputSelectsItsMatchingOutput() {
        val other = sco.copy(id = 20, address = "other")
        val route = select(listOf(mic, scoMic), listOf(speaker, other, sco),
            input = AudioPortPreference.of(scoMic), active = other.id)
        assertEquals(sco, route.output)
        assertEquals(scoMic, route.input)
    }

    @Test fun stereoVoiceDuplicatedAndMusicPreservesStereo() {
        assertArrayEquals(shortArrayOf(10, 10, -20, -20),
            convertPlaybackPcm(shortArrayOf(10, -20), 2, 1, 2))
        assertArrayEquals(shortArrayOf(100, -50, -100, 50),
            convertPlaybackPcm(shortArrayOf(100, -50, -100, 50), 2, 2, 2))
    }

    @Test fun scoDownmixDoesNotClipOrDiscardOneChannel() {
        assertArrayEquals(shortArrayOf(32767, -32768, 0),
            convertPlaybackPcm(shortArrayOf(32767, 32767, -32768, -32768, 30000, -30000), 3, 2, 1, 2f))
    }
}
