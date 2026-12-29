package com.neurobridge.mcp;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import java.io.*;
import java.net.*;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;

import static java.nio.charset.StandardCharsets.UTF_8;
import static java.util.concurrent.TimeUnit.SECONDS;
import static org.junit.jupiter.api.Assertions.*;

@Timeout(10)
class McpTransportTest {
    private static final InetAddress LOCAL = InetAddress.getLoopbackAddress();

    private static Socket input(byte[] bytes, Runnable advance) {
        return new Socket() {
            final InputStream stream = new ByteArrayInputStream(bytes) {
                @Override public int read(byte[] b, int off, int len) {
                    advance.run();
                    return super.read(b, off, Math.min(len, 1));
                }
            };
            @Override public InputStream getInputStream() { return stream; }
            @Override public void setSoTimeout(int ms) { assertTrue(ms > 0); }
        };
    }

    private static String read(byte[] bytes, int limit) throws IOException {
        return new McpFrames(limit, System::nanoTime).read(input(bytes, () -> {}), 1000, 1000);
    }

    @Test void splitUtf8AndCrLfRespectExactByteBoundaryAndRejectPrefixes() throws Exception {
        assertEquals("я😀", read("я😀\r\n".getBytes(UTF_8), 6));
        assertEquals("я😀", read("я😀\n".getBytes(UTF_8), 6));
        assertNull(read(new byte[0], 6));
        assertThrows(EOFException.class, () -> read("{}".getBytes(UTF_8), 6));
        assertThrows(IOException.class, () -> read("я😀x".getBytes(UTF_8), 6));
        assertThrows(IOException.class, () -> read("я😀\r!\n".getBytes(UTF_8), 6));
        assertThrows(IOException.class, () -> read(new byte[]{(byte) 0xc3, 10}, 6));
        assertEquals(6, McpFrames.reply("я😀", 6).length);
        assertThrows(IOException.class, () -> McpFrames.reply("я😀", 5));
        String screenshot = "{\"data\":\"" + "A".repeat(1920 * 1080 * 4 / 3 * 4) + "\"}";
        assertEquals(screenshot.length(), McpFrames.reply(screenshot, McpFrames.REPLY_BYTES).length);
    }

    @Test void partialReadsCannotExtendTotalDeadline() {
        var clock = new AtomicLong();
        Socket socket = input("ab\n".getBytes(UTF_8), () -> clock.addAndGet(5_000_000L));
        var frames = new McpFrames(8, clock::get);
        assertThrows(SocketTimeoutException.class, () -> frames.read(socket, 100, 10));
    }

    private static JsonObject json(String value) {
        return JsonParser.parseString(value).getAsJsonObject();
    }

    @Test void watchContractsAreDistinct() {
        assertEquals(new McpInput.ScriptWatch(30000, 5000), McpInput.scriptWatch(json("{}")));
        assertEquals(new McpInput.ScriptWatch(200, 0), McpInput.scriptWatch(json("{\"timeoutSeconds\":0.2,\"stallSeconds\":0}")));
        assertEquals(120000, McpInput.scriptWatch(json("{\"timeoutSeconds\":120}")).timeoutMs());
        for (String value : List.of("0.19", "120.01", "1e309", "\"NaN\"", "\"1\"", "null", "true")) {
            assertThrows(IllegalArgumentException.class, () -> McpInput.scriptWatch(json("{\"timeoutSeconds\":" + value + "}")));
        }
        for (String value : List.of("-1", "121", "1e309", "\"NaN\"")) {
            assertThrows(IllegalArgumentException.class, () -> McpInput.scriptWatch(json("{\"stallSeconds\":" + value + "}")));
        }
        assertEquals(10, McpInput.fishWait(json("{}")));
        assertEquals(15, McpInput.fishWait(json("{\"waitSeconds\":15}")));
        assertThrows(IllegalArgumentException.class, () -> McpInput.fishWait(json("{\"waitSeconds\":1.5}")));
        assertThrows(IllegalArgumentException.class, () -> McpInput.fishWait(json("{\"waitSeconds\":16}")));
        assertEquals(600, McpInput.baritoneWatch(json("{\"timeoutSeconds\":600}"), 601));
        assertEquals(60, McpInput.baritoneWatch(json("{}"), 120));
        assertThrows(IllegalArgumentException.class, () -> McpInput.baritoneWatch(json("{\"timeoutSeconds\":120}"), 120));
        assertThrows(IllegalArgumentException.class, () -> McpInput.baritoneWatch(json("{\"timeoutSeconds\":601}"), 1000));
        assertThrows(IllegalArgumentException.class, () -> McpInput.seconds(json("{\"seconds\":1e309}"), "seconds", 1, 0, 120));
    }

    private static Socket connect(int port) throws IOException {
        Socket socket = new Socket(LOCAL, port);
        socket.setSoTimeout(3000);
        return socket;
    }

    private static void send(Socket socket, String text) throws IOException {
        socket.getOutputStream().write(text.getBytes(UTF_8));
    }

    private static BufferedReader replies(Socket socket) throws IOException {
        return new BufferedReader(new InputStreamReader(socket.getInputStream(), UTF_8));
    }

    private static void closed(Socket socket) throws IOException {
        try {
            assertEquals(-1, socket.getInputStream().read());
        } catch (SocketException reset) {
            // Either FIN or RST is terminal.
        }
    }

    static final class Fixture implements AutoCloseable {
        final CountDownLatch entered = new CountDownLatch(1);
        final CountDownLatch release = new CountDownLatch(1);
        final CountDownLatch finished = new CountDownLatch(1);
        final AtomicBoolean stale = new AtomicBoolean();
        final AtomicBoolean interrupted = new AtomicBoolean();
        final McpTransport transport;
        final int port;

        Fixture(int operationMs) throws IOException {
            transport = new McpTransport(new McpTransport.Limits(5, 3, 1, 5000, 1000, operationMs, 500), this::dispatch);
            port = transport.bind(LOCAL, 0);
        }

        String dispatch(String name) {
            if (name.equals("stale")) stale.set(true);
            try (var permit = transport.admit(name)) {
                if (permit == null) return "busy";
                if (name.equals("throw")) throw new IllegalStateException("fixture");
                if (name.equals("notify")) return null;
                if (name.equals("script/watch")) {
                    entered.countDown();
                    if (!release.await(5, SECONDS)) throw new IllegalStateException("fixture stalled");
                }
                return name;
            } catch (InterruptedException failure) {
                interrupted.set(true);
                return null;
            } finally {
                if (name.equals("script/watch")) finished.countDown();
            }
        }

        void startWatch(Socket watch) throws Exception {
            send(watch, "script/watch\n");
            assertTrue(entered.await(3, SECONDS));
        }

        void finishWatch() throws InterruptedException {
            release.countDown();
            assertTrue(finished.await(3, SECONDS));
            assertFalse(interrupted.get());
        }

        @Override public void close() {
            release.countDown();
            transport.close();
        }
    }

    @Test void saturationAndDisconnectedWatchLeaveControlCapacityAndReleasePermit() throws Exception {
        try (var f = new Fixture(5000); var watch = connect(f.port); var control = connect(f.port)) {
            f.startWatch(watch);
            watch.close();
            send(control, "wait\nstatus\r\nscript/abort\n");
            var in = replies(control);
            assertEquals("busy", in.readLine());
            assertEquals("status", in.readLine());
            assertEquals("script/abort", in.readLine());
            f.finishWatch();
            send(control, "notify\nwait\n");
            control.shutdownOutput();
            assertEquals("wait", in.readLine());
            assertNull(in.readLine());
        }
    }

    @Test void thrownHandlerReturnsPermitAndStopDoesNotReplayPipelinedWork() throws Exception {
        try (var f = new Fixture(5000); var failed = connect(f.port); var old = connect(f.port)) {
            send(failed, "throw\n");
            closed(failed);
            send(old, "script/watch\nstale\n");
            assertTrue(f.entered.await(3, SECONDS));
            f.transport.stop();
            closed(old);
            assertFalse(f.transport.running());
            int next = f.transport.bind(LOCAL, 0);
            try (var fresh = connect(next)) {
                send(fresh, "status\n");
                var in = replies(fresh);
                assertEquals("status", in.readLine());
                f.finishWatch();
                send(fresh, "wait\n");
                assertEquals("wait", in.readLine());
                assertFalse(f.stale.get());
            }
        }
    }

    @Test void operationDeadlineDetachesWithoutInterruptOrEarlyPermitReuse() throws Exception {
        try (var f = new Fixture(150); var old = connect(f.port)) {
            f.startWatch(old);
            closed(old);
            assertNull(f.transport.admit("wait"));
            f.finishWatch();
            try (var permit = f.transport.admit("wait")) { assertNotNull(permit); }
        }
    }

    @Test void loopbackOnlyExcessClientsCloseAndIdleExpires() throws Exception {
        var limits = new McpTransport.Limits(1, 2, 1, 500, 100, 1000, 100);
        try (var server = new McpTransport(limits, line -> line)) {
            assertThrows(IOException.class, () -> server.bind(InetAddress.getByAddress(new byte[4]), 0));
            int port = server.bind(LOCAL, 0);
            try (var idle = connect(port)) {
                send(idle, "ready\n");
                assertEquals("ready", replies(idle).readLine());
                try (var extra = connect(port)) { closed(extra); }
                closed(idle);
            }
        }
    }

    @Test void deadlineClosesBlockedWriter() throws Exception {
        var limits = new McpTransport.Limits(1, 2, 1, 1000, 100, 1000, 50);
        var closed = new CountDownLatch(1);
        var stalled = new Socket() {
            @Override public void close() { closed.countDown(); }
            @Override public OutputStream getOutputStream() {
                return new OutputStream() {
                    @Override public void write(int b) throws IOException {
                        try {
                            assertTrue(closed.await(3, SECONDS));
                            throw new IOException("closed");
                        } catch (InterruptedException e) { throw new AssertionError(e); }
                    }
                };
            }
        };
        try (var server = new McpTransport(limits, line -> line)) {
            assertThrows(IOException.class, () -> server.write(stalled, new byte[]{1}));
            assertEquals(0, closed.getCount());
        }
    }
}
