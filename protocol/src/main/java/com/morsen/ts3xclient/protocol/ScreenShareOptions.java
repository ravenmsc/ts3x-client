package com.morsen.ts3xclient.protocol;

import java.util.Objects;

/** Immutable source and quality parameters bound to one capture consent ticket. */
public final class ScreenShareOptions {
    public enum Source { SCREEN, CAMERA }
    public enum ScreenTarget { APPLICATION, FULL_SCREEN }
    public enum CameraFacing { FRONT, BACK }

    public static final ScreenShareOptions DEFAULT = new ScreenShareOptions(1280, 20, 1_500_000, false, 96_000);

    public final Source source;
    public final ScreenTarget screenTarget;
    public final CameraFacing cameraFacing;
    public final int maxLongEdge, maxShortEdge, framesPerSecond, videoBitrateBps, audioBitrateBps;
    public final boolean captureAudio;

    public ScreenShareOptions(int maxLongEdge, int framesPerSecond, int videoBitrateBps,
                              boolean captureAudio, int audioBitrateBps) {
        this(Source.SCREEN, ScreenTarget.FULL_SCREEN, CameraFacing.FRONT, maxLongEdge, maxLongEdge,
                framesPerSecond, videoBitrateBps, captureAudio, audioBitrateBps);
    }

    private ScreenShareOptions(Source source, ScreenTarget target, CameraFacing facing, int maxLongEdge,
                               int maxShortEdge, int framesPerSecond, int videoBitrateBps,
                               boolean captureAudio, int audioBitrateBps) {
        if (maxLongEdge < 480 || maxLongEdge > 2560 || maxShortEdge < 480 || maxShortEdge > maxLongEdge ||
                framesPerSecond < 10 || framesPerSecond > 60 ||
                videoBitrateBps < 250_000 || videoBitrateBps > 8_000_000 ||
                audioBitrateBps < 16_000 || audioBitrateBps > 320_000)
            throw new IllegalArgumentException("Invalid stream settings");
        this.source = Objects.requireNonNull(source);
        this.screenTarget = Objects.requireNonNull(target);
        this.cameraFacing = Objects.requireNonNull(facing);
        this.maxLongEdge = maxLongEdge;
        this.maxShortEdge = maxShortEdge;
        this.framesPerSecond = framesPerSecond;
        this.videoBitrateBps = videoBitrateBps;
        this.captureAudio = captureAudio;
        this.audioBitrateBps = audioBitrateBps;
    }

    public static ScreenShareOptions preset(Source source, ScreenTarget target, CameraFacing facing,
                                            int resolution, boolean captureAudio) {
        int edge, video, audio;
        switch (resolution) {
            case 480: edge = 854; video = 1_000_000; audio = 128_000; break;
            case 720: edge = 1280; video = 2_500_000; audio = 256_000; break;
            case 1080: edge = 1920; video = 5_000_000; audio = 320_000; break;
            default: throw new IllegalArgumentException("Unknown stream preset");
        }
        return new ScreenShareOptions(source, target, facing, edge, resolution, 30, video,
                captureAudio, source == Source.CAMERA ? 96_000 : audio);
    }

    /** Fit both bounds without upscaling or changing aspect ratio; encoders need even dimensions. */
    public int[] captureSize(int width, int height) {
        if (width <= 0 || height <= 0) throw new IllegalArgumentException("Invalid capture size");
        double scale = Math.min(1d, Math.min((double) maxLongEdge / Math.max(width, height),
                (double) maxShortEdge / Math.min(width, height)));
        return new int[] {
            Math.max(2, (int)Math.round(width * scale) / 2 * 2),
            Math.max(2, (int)Math.round(height * scale) / 2 * 2)
        };
    }
}
