package com.neurobridge.control;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;

class InputInjectorTest {
    @Test
    void scalesCursorAndFramebufferCoordinatesOnceWithoutDoubleScaling() {
        // HiDPI window: 1280x720 screen space, 2560x1440 framebuffer, 320x180 GUI space (GUI scale 4/8).
        double cursorGuiX = InputInjector.scaleToGui(640.0, 1280.0, 320.0);
        double cursorGuiY = InputInjector.scaleToGui(180.0, 720.0, 180.0);
        assertEquals(160.0, cursorGuiX, 1e-9);
        assertEquals(45.0, cursorGuiY, 1e-9);

        double pixelGuiX = InputInjector.scaleToGui(1280.0, 2560.0, 320.0);
        double pixelGuiY = InputInjector.scaleToGui(360.0, 1440.0, 180.0);
        assertEquals(160.0, pixelGuiX, 1e-9);
        assertEquals(45.0, pixelGuiY, 1e-9);

        assertEquals(42.0, InputInjector.scaleToGui(42.0, 0.0, 180.0), 1e-9);
    }
}
