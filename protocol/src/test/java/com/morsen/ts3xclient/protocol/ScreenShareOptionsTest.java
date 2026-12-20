package com.morsen.ts3xclient.protocol;

import org.junit.Test;
import static org.junit.Assert.*;

public class ScreenShareOptionsTest {
    @Test public void defaultPreservesExistingSilentStream() {
        ScreenShareOptions options = ScreenShareOptions.DEFAULT;
        assertEquals(20, options.framesPerSecond);
        assertEquals(1_500_000, options.videoBitrateBps);
        assertFalse(options.captureAudio);
        assertArrayEquals(new int[]{1280, 720}, options.captureSize(1920, 1080));
        assertArrayEquals(new int[]{720, 1280}, options.captureSize(1080, 1920));
        assertEquals("0", TeamSpeakStreams.setup("screen").parameters.get("audio"));
    }

    @Test public void configuredBitrateAndAudioAreAnnouncedToServer() {
        ScreenShareOptions options = new ScreenShareOptions(1920, 30, 4_000_000, true, 128_000);
        TeamSpeakStreams.Command cmd = TeamSpeakStreams.setup("screen", options);
        assertEquals("4000", cmd.parameters.get("bitrate"));
        assertEquals("1", cmd.parameters.get("audio"));
        assertEquals("4", cmd.parameters.get("viewer_limit"));
        assertArrayEquals(new int[]{1920, 1080}, options.captureSize(3840, 2160));
        assertArrayEquals(new int[]{1080, 1920}, options.captureSize(2160, 3840));
    }

    @Test public void resolutionDoesNotUpscaleAndIsEven() {
        ScreenShareOptions options = new ScreenShareOptions(854, 15, 500_000, false, 96_000);
        assertArrayEquals(new int[]{640, 480}, options.captureSize(641, 481));
        assertArrayEquals(new int[]{854, 480}, options.captureSize(1920, 1080));
        assertArrayEquals(new int[]{480, 854}, options.captureSize(1080, 1920));
        assertThrows(IllegalArgumentException.class, () -> options.captureSize(0, 640));
    }

    @Test public void screenPresetsBindTargetAndBitrates() {
        int[] qualities = {480, 720, 1080};
        int[] audioRates = {128_000, 256_000, 320_000};
        int[] videoRates = {1_000_000, 2_500_000, 5_000_000};
        for (int i = 0; i < qualities.length; i++) {
            ScreenShareOptions options = ScreenShareOptions.preset(ScreenShareOptions.Source.SCREEN,
                    ScreenShareOptions.ScreenTarget.APPLICATION, ScreenShareOptions.CameraFacing.FRONT, qualities[i], true);
            assertEquals(ScreenShareOptions.ScreenTarget.APPLICATION, options.screenTarget);
            assertEquals(audioRates[i], options.audioBitrateBps);
            assertEquals(videoRates[i], options.videoBitrateBps);
            assertEquals(30, options.framesPerSecond);
            assertTrue(options.captureAudio);
            assertEquals("1", TeamSpeakStreams.setup("screen", options).parameters.get("audio"));
            assertEquals(qualities[i], options.captureSize(1920, 1080)[1]);
            assertEquals(qualities[i], options.captureSize(1080, 1920)[0]);
        }
    }

    @Test public void cameraPresetsRetainFacingAndAudioChoice() {
        ScreenShareOptions options = ScreenShareOptions.preset(ScreenShareOptions.Source.CAMERA,
                ScreenShareOptions.ScreenTarget.FULL_SCREEN, ScreenShareOptions.CameraFacing.BACK, 480, false);
        assertEquals(ScreenShareOptions.Source.CAMERA, options.source);
        assertEquals(ScreenShareOptions.CameraFacing.BACK, options.cameraFacing);
        assertEquals(96_000, options.audioBitrateBps);
        assertArrayEquals(new int[]{640, 480}, options.captureSize(1600, 1200));
        assertArrayEquals(new int[]{320, 240}, options.captureSize(320, 240));
        assertEquals("0", TeamSpeakStreams.setup("camera", options).parameters.get("audio"));
        assertThrows(IllegalArgumentException.class, () -> ScreenShareOptions.preset(ScreenShareOptions.Source.CAMERA,
                ScreenShareOptions.ScreenTarget.FULL_SCREEN, ScreenShareOptions.CameraFacing.FRONT, 1440, true));
    }

    @Test public void invalidOptionsAreRejectedBeforeCapture() {
        assertThrows(IllegalArgumentException.class, () -> new ScreenShareOptions(0, 30, 500_000, false, 96_000));
        assertThrows(IllegalArgumentException.class, () -> new ScreenShareOptions(1280, 100, 500_000, false, 96_000));
        assertThrows(IllegalArgumentException.class, () -> new ScreenShareOptions(1280, 30, 9_000_000, true, 96_000));
        assertThrows(IllegalArgumentException.class, () -> new ScreenShareOptions(1280, 30, 500_000, true, 0));
    }
}
