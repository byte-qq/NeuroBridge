package com.neurobridge.mcp;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;

/** An image costs area, so the box it has to fit in needs two dimensions. */
class ScreenshotFitTest {

    @Test
    void wideFramesFitByWidth() {
        assertArrayEquals(new int[]{640, 360}, ScreenshotFit.fit(1920, 1080, 640, 360));
        assertArrayEquals(new int[]{640, 480}, ScreenshotFit.fit(1280, 960, 640, 1080));
    }

    @Test
    void tallFramesFitByHeight() {
        assertArrayEquals(new int[]{180, 360}, ScreenshotFit.fit(1000, 2000, 640, 360));
    }

    @Test
    void smallFramesAreNotUpscaled() {
        assertArrayEquals(new int[]{320, 180}, ScreenshotFit.fit(320, 180, 640, 360));
    }

    @Test
    void theResultNeverExceedsTheBoxAfterRounding() {
        int[] size = ScreenshotFit.fit(1919, 1079, 640, 361);
        org.junit.jupiter.api.Assertions.assertTrue(size[0] <= 640, "width " + size[0]);
        org.junit.jupiter.api.Assertions.assertTrue(size[1] <= 361, "height " + size[1]);
    }

    @Test
    void degenerateFramesStillProduceOnePixel() {
        assertArrayEquals(new int[]{1, 1}, ScreenshotFit.fit(0, 0, 640, 360));
        assertArrayEquals(new int[]{1, 1}, ScreenshotFit.fit(-4, 10, 640, 360));
    }

    @Test
    void theBoxItselfIsClampedToAtLeastOnePixel() {
        assertArrayEquals(new int[]{1, 1}, ScreenshotFit.fit(100, 100, 0, 0));
    }
}
