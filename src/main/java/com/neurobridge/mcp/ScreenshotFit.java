package com.neurobridge.mcp;

/**
 * Fits a captured frame inside a width and a height limit, keeping the aspect ratio.
 *
 * <p>An image is the most expensive block an agent can ask for: cost grows with area, so the box is
 * two-dimensional. Pure so the arithmetic can be tested without a client.
 */
final class ScreenshotFit {

    private ScreenshotFit() {}

    /** Result is {@code {width, height}}, never larger than the source and never larger than the box. */
    static int[] fit(int sourceWidth, int sourceHeight, int maxWidth, int maxHeight) {
        if (sourceWidth <= 0 || sourceHeight <= 0) return new int[]{1, 1};
        int boxWidth = Math.max(1, maxWidth);
        int boxHeight = Math.max(1, maxHeight);
        double scale = Math.min(1.0D, Math.min((double) boxWidth / sourceWidth, (double) boxHeight / sourceHeight));
        int width = Math.max(1, (int) Math.round(sourceWidth * scale));
        int height = Math.max(1, (int) Math.round(sourceHeight * scale));
        return new int[]{Math.min(width, boxWidth), Math.min(height, boxHeight)};
    }
}
