package com.neurobridge.mcp;

import com.mojang.blaze3d.pipeline.RenderTarget;
import com.mojang.blaze3d.platform.GlStateManager;
import com.mojang.blaze3d.platform.NativeImage;
import com.mojang.blaze3d.systems.RenderSystem;
import com.neurobridge.api.ApiFailure;
import net.minecraft.client.Camera;
import net.minecraft.client.Minecraft;
import net.minecraftforge.client.event.ViewportEvent;
import org.lwjgl.opengl.GL11;
import org.lwjgl.opengl.GL15;
import org.lwjgl.opengl.GL21;

import javax.imageio.ImageIO;
import java.awt.Color;
import java.awt.Font;
import java.awt.Graphics2D;
import java.awt.RenderingHints;
import java.awt.image.BufferedImage;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.util.Base64;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicReference;

public final class ScreenshotCapture {
    public static final int DEFAULT_MAX_WIDTH = 640;
    public static final int DEFAULT_MAX_HEIGHT = 360;
    static final int MAX_WIDTH = 1920;
    static final int MAX_HEIGHT = 1080;

    private static final ScreenshotCapture INSTANCE = new ScreenshotCapture();

    private final AtomicReference<Request> pending = new AtomicReference<>();
    // The Forge camera hook and frame completion both run on the render thread.
    private Aim aimedFrame;

    private ScreenshotCapture() {}

    public static ScreenshotCapture get() {
        return INSTANCE;
    }

    public String captureBase64(int maxWidth, boolean grid) {
        return captureBase64(maxWidth, MAX_HEIGHT, grid);
    }

    public String captureBase64(int maxWidth, int maxHeight, boolean grid) {
        int width = maxWidth <= 0 ? MAX_WIDTH : Math.min(maxWidth, MAX_WIDTH);
        int height = maxHeight <= 0 ? MAX_HEIGHT : Math.min(maxHeight, MAX_HEIGHT);
        try {
            return Base64.getEncoder().encodeToString(capture(width, height, grid).png());
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("Screenshot capture interrupted.", e);
        } catch (IOException e) {
            throw new IllegalStateException(e.getMessage(), e);
        }
    }

    Screenshot capture(int maxWidth, boolean grid) throws IOException, InterruptedException {
        return capture(maxWidth, MAX_HEIGHT, grid);
    }

    Screenshot capture(int maxWidth, int maxHeight, boolean grid) throws IOException, InterruptedException {
        return capture(maxWidth, maxHeight, grid, null);
    }

    Screenshot capture(int maxWidth, int maxHeight, boolean grid, ScreenshotTarget lookAt)
            throws IOException, InterruptedException {
        if (RenderSystem.isOnRenderThread()) {
            throw new IOException("Cannot wait for a screenshot on the render thread.");
        }
        Request request = new Request(lookAt, new CompletableFuture<>());
        if (!pending.compareAndSet(null, request)) {
            throw new IOException("Another screenshot is in progress.");
        }
        Frame frame;
        try {
            frame = request.frame().get(5, TimeUnit.SECONDS);
        } catch (TimeoutException e) {
            throw new IOException("Timed out waiting for a rendered frame.");
        } catch (ExecutionException e) {
            if (e.getCause() instanceof ApiFailure failure) throw failure;
            if (e.getCause() instanceof IllegalArgumentException invalid) throw invalid;
            throw new IOException("Failed to read the rendered frame: " + e.getCause().getMessage(), e.getCause());
        } finally {
            pending.compareAndSet(request, null);
        }
        return encode(frame, maxWidth, maxHeight, grid);
    }

    public void onCameraAngles(ViewportEvent.ComputeCameraAngles event) {
        Request request = pending.get();
        if (request == null || request.lookAt() == null || request.frame().isDone() || aimedFrame != null
                || !worldVisible()) return;
        Camera camera = event.getCamera();
        var origin = camera.getPosition();
        try {
            var angles = request.lookAt().from(origin.x, origin.y, origin.z, event.getYaw());
            aimedFrame = new Aim(request, camera, event.getYaw(), event.getPitch());
            event.setYaw(angles.yaw());
            event.setPitch(angles.pitch());
        } catch (IllegalArgumentException e) {
            request.frame().completeExceptionally(e);
        }
    }

    void onRenderFrame() {
        Aim aim = aimedFrame;
        aimedFrame = null;
        Request request = pending.get();
        if (request == null || request.frame().isDone() || aim != null && aim.request() != request) {
            if (aim != null) aim.restore();
            return;
        }
        if (request.lookAt() != null && aim == null) {
            if (!worldVisible()) {
                request.frame().completeExceptionally(new ApiFailure("camera_unavailable",
                        "A targeted screenshot requires an open world view. Close the current screen first."));
            }
            return;
        }
        Frame frame;
        try {
            frame = readFrame();
        } catch (RuntimeException e) {
            request.frame().completeExceptionally(e);
            return;
        } finally {
            if (aim != null) aim.restore();
        }
        request.frame().complete(frame);
    }

    private static boolean worldVisible() {
        Minecraft mc = Minecraft.getInstance();
        return mc.level != null && mc.player != null && mc.screen == null && mc.getOverlay() == null;
    }

    private static Frame readFrame() {
        Minecraft mc = Minecraft.getInstance();
        RenderTarget target = mc.getMainRenderTarget();
        int width = target.width;
        int height = target.height;
        int viewWidth = target.viewWidth;
        int viewHeight = target.viewHeight;
        if (width <= 0 || height <= 0 || (long) width * height > Integer.MAX_VALUE / 4
                || viewWidth <= 0 || viewWidth > width || viewHeight <= 0 || viewHeight > height) {
            throw new IllegalStateException("Invalid render target size.");
        }

        int texture = GlStateManager._getInteger(GL11.GL_TEXTURE_BINDING_2D);
        int alignment = GlStateManager._getInteger(GL11.GL_PACK_ALIGNMENT);
        int rowLength = GlStateManager._getInteger(GL11.GL_PACK_ROW_LENGTH);
        int skipRows = GlStateManager._getInteger(GL11.GL_PACK_SKIP_ROWS);
        int skipPixels = GlStateManager._getInteger(GL11.GL_PACK_SKIP_PIXELS);
        int packBuffer = GlStateManager._getInteger(GL21.GL_PIXEL_PACK_BUFFER_BINDING);
        try {
            // Restore the raw binding before returning to RenderSystem, without changing its cache.
            GL11.glBindTexture(GL11.GL_TEXTURE_2D, target.getColorTextureId());
            if (GL11.glGetTexLevelParameteri(GL11.GL_TEXTURE_2D, 0, GL11.GL_TEXTURE_WIDTH) != width
                    || GL11.glGetTexLevelParameteri(GL11.GL_TEXTURE_2D, 0, GL11.GL_TEXTURE_HEIGHT) != height) {
                throw new IllegalStateException("Render target and texture sizes differ.");
            }
            if (packBuffer != 0) GL15.glBindBuffer(GL21.GL_PIXEL_PACK_BUFFER, 0);
            GlStateManager._pixelStore(GL11.GL_PACK_ROW_LENGTH, 0);
            GlStateManager._pixelStore(GL11.GL_PACK_SKIP_ROWS, 0);
            GlStateManager._pixelStore(GL11.GL_PACK_SKIP_PIXELS, 0);

            try (NativeImage image = new NativeImage(width, height, true)) {
                image.downloadTexture(0, false);
                return new Frame(image.getPixelsRGBA(), width, viewWidth, viewHeight,
                        mc.getWindow().getWidth(), mc.getWindow().getHeight());
            }
        } finally {
            if (packBuffer != 0) GL15.glBindBuffer(GL21.GL_PIXEL_PACK_BUFFER, packBuffer);
            GlStateManager._pixelStore(GL11.GL_PACK_ALIGNMENT, alignment);
            GlStateManager._pixelStore(GL11.GL_PACK_ROW_LENGTH, rowLength);
            GlStateManager._pixelStore(GL11.GL_PACK_SKIP_ROWS, skipRows);
            GlStateManager._pixelStore(GL11.GL_PACK_SKIP_PIXELS, skipPixels);
            GL11.glBindTexture(GL11.GL_TEXTURE_2D, texture);
        }
    }

    private static Screenshot encode(Frame frame, int maxWidth, int maxHeight, boolean grid) throws IOException {
        int viewWidth = frame.viewWidth;
        int viewHeight = frame.viewHeight;
        BufferedImage source = new BufferedImage(viewWidth, viewHeight, BufferedImage.TYPE_INT_RGB);
        int[] row = new int[viewWidth];
        for (int y = 0; y < viewHeight; y++) {
            // Crop the lower-left viewport before converting OpenGL's bottom-up rows.
            int offset = (viewHeight - 1 - y) * frame.textureStride;
            for (int x = 0; x < viewWidth; x++) {
                int abgr = frame.pixels[offset + x];
                row[x] = ((abgr & 0xff) << 16) | (abgr & 0xff00) | ((abgr >>> 16) & 0xff);
            }
            source.setRGB(0, y, viewWidth, 1, row, 0, viewWidth);
        }

        int[] size = ScreenshotFit.fit(viewWidth, viewHeight, maxWidth, maxHeight);
        int width = size[0];
        int height = size[1];
        BufferedImage output = source;
        if (width != viewWidth || height != viewHeight) {
            output = new BufferedImage(width, height, BufferedImage.TYPE_INT_RGB);
            Graphics2D graphics = output.createGraphics();
            try {
                graphics.setRenderingHint(RenderingHints.KEY_INTERPOLATION, RenderingHints.VALUE_INTERPOLATION_BILINEAR);
                graphics.drawImage(source, 0, 0, width, height, null);
            } finally {
                graphics.dispose();
            }
        }
        if (grid) drawGrid(output, frame.inputWidth, frame.inputHeight);

        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        if (!ImageIO.write(output, "png", bytes)) throw new IOException("PNG encoder is unavailable.");
        return new Screenshot(bytes.toByteArray(), width, height, viewWidth, viewHeight,
                frame.inputWidth, frame.inputHeight);
    }

    private static void drawGrid(BufferedImage image, int inputWidth, int inputHeight) {
        int width = image.getWidth();
        int height = image.getHeight();
        Graphics2D graphics = image.createGraphics();
        try {
            graphics.setFont(new Font("Monospaced", Font.PLAIN, 11));
            graphics.setColor(new Color(255, 255, 255, 55));
            for (int x = 100; x < width; x += 100) graphics.drawLine(x, 0, x, height);
            for (int y = 100; y < height; y += 100) graphics.drawLine(0, y, width, y);
            graphics.setColor(new Color(255, 255, 80, 200));
            for (int x = 100; x < width; x += 100) graphics.drawString(String.valueOf(Math.round((double) x * inputWidth / width)), x + 2, 12);
            for (int y = 100; y < height; y += 100) graphics.drawString(String.valueOf(Math.round((double) y * inputHeight / height)), 2, y - 2);
        } finally {
            graphics.dispose();
        }
    }

    record Screenshot(byte[] png, int width, int height, int sourceWidth, int sourceHeight,
                      int inputWidth, int inputHeight) {}

    private record Frame(int[] pixels, int textureStride, int viewWidth, int viewHeight,
                         int inputWidth, int inputHeight) {}

    private record Request(ScreenshotTarget lookAt, CompletableFuture<Frame> frame) {}

    private record Aim(Request request, Camera camera, float yaw, float pitch) {
        void restore() {
            camera.setAnglesInternal(yaw, pitch);
        }
    }
}
