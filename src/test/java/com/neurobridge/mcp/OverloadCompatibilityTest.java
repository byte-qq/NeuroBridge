package com.neurobridge.mcp;

import com.google.gson.JsonObject;
import com.neurobridge.script.TelemetryTracker;
import org.junit.jupiter.api.Test;

import java.lang.invoke.MethodHandles;
import static java.lang.invoke.MethodType.methodType;

class OverloadCompatibilityTest {
    // Resolve the actual JVM descriptors without starting a render thread or draining live logs.
    @Test void publicTelemetryOverloadsRemainLinkable() throws ReflectiveOperationException {
        var client = MethodHandles.publicLookup();
        client.findVirtual(TelemetryTracker.class,"buildSnapshot",methodType(JsonObject.class,long.class));
        client.findVirtual(TelemetryTracker.class,"buildSnapshot",
                methodType(JsonObject.class,long.class,boolean.class,String.class));
    }

    @Test void screenshotEntryPointsRemainLinkable() throws ReflectiveOperationException {
        var client = MethodHandles.publicLookup();
        client.findVirtual(ScreenshotCapture.class,"captureBase64",methodType(String.class,int.class,boolean.class));
        client.findVirtual(ScreenshotCapture.class,"captureBase64",
                methodType(String.class,int.class,int.class,boolean.class));
        var internal = MethodHandles.lookup();
        internal.findVirtual(ScreenshotCapture.class,"capture",
                methodType(ScreenshotCapture.Screenshot.class,int.class,int.class,boolean.class));
        internal.findVirtual(ScreenshotCapture.class,"capture",
                methodType(ScreenshotCapture.Screenshot.class,int.class,int.class,boolean.class,ScreenshotTarget.class));
    }
}
