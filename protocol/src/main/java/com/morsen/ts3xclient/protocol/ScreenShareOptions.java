package com.morsen.ts3xclient.protocol;

/** Immutable parameters bound to one screen-capture consent ticket. */
public final class ScreenShareOptions {
    public static final ScreenShareOptions DEFAULT = new ScreenShareOptions(1280, 20, 1_500_000, false, 96_000);

    public final int maxLongEdge, framesPerSecond, videoBitrateBps, audioBitrateBps;
    public final boolean captureAudio;

    public ScreenShareOptions(int maxLongEdge, int framesPerSecond, int videoBitrateBps,
                              boolean captureAudio, int audioBitrateBps) {
        if (maxLongEdge < 480 || maxLongEdge > 2560 || framesPerSecond < 10 || framesPerSecond > 60 ||
                videoBitrateBps < 250_000 || videoBitrateBps > 8_000_000 ||
                audioBitrateBps < 16_000 || audioBitrateBps > 192_000)
            throw new IllegalArgumentException("Invalid screen sharing settings");
        this.maxLongEdge = maxLongEdge;
        this.framesPerSecond = framesPerSecond;
        this.videoBitrateBps = videoBitrateBps;
        this.captureAudio = captureAudio;
        this.audioBitrateBps = audioBitrateBps;
    }

    /** Fit the long edge without upscaling; common video encoders need even dimensions. */
    public int[] captureSize(int width, int height) {
        if (width <= 0 || height <= 0) throw new IllegalArgumentException("Invalid capture size");
        double scale = Math.min(1d, (double) maxLongEdge / Math.max(width, height));
        return new int[] {
            Math.max(2, (int)Math.round(width * scale) / 2 * 2),
            Math.max(2, (int)Math.round(height * scale) / 2 * 2)
        };
    }
}
