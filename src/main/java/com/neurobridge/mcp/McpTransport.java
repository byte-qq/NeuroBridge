package com.neurobridge.mcp;

import java.io.Closeable;
import java.io.IOException;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.util.HashSet;
import java.util.Set;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Function;

import static java.util.concurrent.TimeUnit.MILLISECONDS;
import static java.util.concurrent.TimeUnit.SECONDS;

/** Shared bounds survive rebinds. No request or connection waits in an executor queue. */
final class McpTransport implements AutoCloseable {
    record Limits(int clients, int workers, int operations, int idleMs, int frameMs, int operationMs, int writeMs) {}
    static final Limits DEFAULTS = new Limits(16, 8, 6, 300_000, 10_000, 660_000, 15_000);

    private final Limits limits;
    private final Function<String, String> dispatch;
    private final ExecutorService readers, workers;
    private final Semaphore operations;
    private final ScheduledThreadPoolExecutor writes = new ScheduledThreadPoolExecutor(1, factory("WriteDeadline"));
    private final Set<Client> clients = new HashSet<>();
    private volatile ServerSocket listener;

    McpTransport(Limits limits, Function<String, String> dispatch) {
        this.limits = limits;
        this.dispatch = dispatch;
        readers = pool("Client", limits.clients);
        workers = pool("Worker", limits.workers);
        operations = new Semaphore(limits.operations);
        writes.setRemoveOnCancelPolicy(true);
        writes.setKeepAliveTime(30, SECONDS);
        writes.allowCoreThreadTimeOut(true);
    }

    private static ThreadFactory factory(String role) {
        return runnable -> {
            Thread thread = new Thread(runnable, "NeuroBridge-MCP-" + role);
            // Library save/patch validates GraalJS on the dispatch thread.
            thread.setContextClassLoader(McpTransport.class.getClassLoader());
            thread.setDaemon(true);
            return thread;
        };
    }

    private static ExecutorService pool(String role, int max) {
        return new ThreadPoolExecutor(0, max, 30, SECONDS, new SynchronousQueue<>(), factory(role));
    }

    boolean running() {
        return listener != null;
    }

    synchronized int bind(InetAddress address, int port) throws IOException {
        if (readers.isShutdown()) throw new IOException("MCP transport closed");
        if (!address.isLoopbackAddress()) throw new IOException("MCP requires a loopback address");
        if (listener != null && listener.getLocalPort() == port && listener.getInetAddress().equals(address)) stop();
        ServerSocket next = new ServerSocket(port, limits.clients, address);
        // Keep a different endpoint alive if bind failed.
        stop();
        listener = next;
        factory("Accept").newThread(() -> accept(next)).start();
        return next.getLocalPort();
    }

    private void accept(ServerSocket generation) {
        try {
            while (!generation.isClosed()) register(generation, generation.accept());
        } catch (IOException failure) {
            synchronized (this) {
                if (listener == generation) stop();
            }
        }
    }

    private synchronized void register(ServerSocket generation, Socket socket) {
        if (listener != generation || clients.size() >= limits.clients) {
            closeQuietly(socket);
            return;
        }
        Client client = new Client(socket);
        clients.add(client);
        try {
            readers.execute(client);
        } catch (RejectedExecutionException full) {
            clients.remove(client);
            closeQuietly(socket);
        }
    }

    synchronized void stop() {
        if (listener != null) closeQuietly(listener);
        listener = null;
        for (Client client : clients) client.detach();
        clients.clear();
    }

    @Override public synchronized void close() {
        stop();
        readers.shutdown();
        workers.shutdown();
        writes.shutdown();
    }

    // Default to the bounded lane even for newly added tools. Keep status and cancellation available.
    interface Permit extends AutoCloseable {
        @Override void close();
    }

    Permit admit(String name) {
        return switch (name) {
            case "health", "status", "script/status", "script/abort", "baritone/status", "baritone/stop",
                 "player/fish/status", "player/fish/cancel", "combat/status", "procedure/flow/status",
                 "procedure/flow/cancel" -> () -> {};
            default -> operations.tryAcquire() ? operations::release : null;
        };
    }

    private static void closeQuietly(Closeable connection) {
        try { connection.close(); } catch (IOException ignored) {}
    }

    private final class Client implements Runnable {
        private final Socket socket;
        private volatile FutureTask<String> current;

        Client(Socket socket) { this.socket = socket; }

        void detach() {
            closeQuietly(socket);
            FutureTask<String> task = current;
            // Interrupting ScriptEngine.await aborts gameplay. Only discard delivery.
            if (task != null) task.cancel(false);
        }

        @Override public void run() {
            try {
                socket.setTcpNoDelay(true);
                McpFrames frames = new McpFrames(McpFrames.REQUEST_BYTES, System::nanoTime);
                while (!socket.isClosed()) {
                    String line = frames.read(socket, limits.idleMs, limits.frameMs);
                    if (line == null) return;
                    if (line.isBlank()) continue;
                    current = new FutureTask<>(() -> socket.isClosed() ? null : dispatch.apply(line));
                    if (socket.isClosed()) return;
                    workers.execute(current);
                    String reply = current.get(limits.operationMs, MILLISECONDS);
                    current = null;
                    if (reply != null && !socket.isClosed()) write(socket, McpFrames.reply(reply, McpFrames.REPLY_BYTES));
                }
            } catch (IOException | ExecutionException | TimeoutException | CancellationException | RejectedExecutionException lost) {
                // A failed exchange is terminal. A mutation may already have completed.
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
            } finally {
                detach();
                synchronized (McpTransport.this) { clients.remove(this); }
            }
        }

    }

    void write(Socket socket, byte[] bytes) throws IOException {
        // SO_TIMEOUT covers reads only. A stale timer must not close a later exchange.
        AtomicBoolean writing = new AtomicBoolean(true);
        ScheduledFuture<?> deadline = writes.schedule(() -> {
            if (writing.getAndSet(false)) closeQuietly(socket);
        }, limits.writeMs, MILLISECONDS);
        try {
            var out = socket.getOutputStream();
            out.write(bytes);
            out.write('\n');
            out.flush();
            if (!writing.getAndSet(false)) throw new IOException("MCP write deadline");
        } finally {
            writing.set(false);
            deadline.cancel(false);
        }
    }
}
