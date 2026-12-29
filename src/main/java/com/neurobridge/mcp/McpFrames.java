package com.neurobridge.mcp;

import java.io.EOFException;
import java.io.IOException;
import java.io.InputStream;
import java.net.Socket;
import java.net.SocketTimeoutException;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.function.LongSupplier;

/** One reader per socket. Decode only complete LF or CRLF terminated UTF-8 frames. */
final class McpFrames {
    static final int REQUEST_BYTES = 2 * 1024 * 1024;
    static final int REPLY_BYTES = 16 * 1024 * 1024;

    private final int limit;
    private final LongSupplier clock;
    private final byte[] chunk = new byte[8192];
    private int offset, end;

    McpFrames(int limit, LongSupplier clock) {
        this.limit = limit;
        this.clock = clock;
    }

    String read(Socket socket, int idleMs, int frameMs) throws IOException {
        InputStream input = socket.getInputStream();
        byte[] frame = new byte[Math.min(8192, limit + 1)];
        int length = 0;
        long started = 0;
        long budget = frameMs * 1_000_000L;
        while (true) {
            if (offset == end) {
                int timeout = idleMs;
                if (length != 0) {
                    long left = budget - (clock.getAsLong() - started);
                    if (left <= 0) throw new SocketTimeoutException("MCP frame deadline");
                    timeout = (int) ((left + 999_999) / 1_000_000);
                }
                socket.setSoTimeout(timeout);
                end = input.read(chunk);
                offset = 0;
                if (end < 0) {
                    if (length == 0) return null;
                    throw new EOFException("Incomplete MCP frame");
                }
            }
            if (length == 0) started = clock.getAsLong();
            else if (clock.getAsLong() - started >= budget) throw new SocketTimeoutException("MCP frame deadline");

            int from = offset;
            while (offset < end && chunk[offset] != '\n') offset++;
            int size = length + offset - from;
            if (size > limit + 1) throw new IOException("Oversized MCP request");
            if (size > frame.length) frame = Arrays.copyOf(frame, Math.min(limit + 1, Math.max(frame.length * 2, size)));
            System.arraycopy(chunk, from, frame, length, size - length);
            length = size;
            if (length > limit && frame[length - 1] != '\r') throw new IOException("Oversized MCP request");
            if (offset < end) {
                offset++;
                if (length > 0 && frame[length - 1] == '\r') length--;
                return StandardCharsets.UTF_8.newDecoder().decode(ByteBuffer.wrap(frame, 0, length)).toString();
            }
        }
    }

    static byte[] reply(String json, int limit) throws IOException {
        if (json.length() > limit) throw new IOException("Oversized MCP reply");
        byte[] bytes = json.getBytes(StandardCharsets.UTF_8);
        if (bytes.length > limit) throw new IOException("Oversized MCP reply");
        return bytes;
    }
}
