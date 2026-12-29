import { existsSync } from 'node:fs';
import { createRequire } from 'node:module';
import { createConnection } from 'node:net';
import { Transform } from 'node:stream';
import { dirname, join } from 'node:path';
import { fileURLToPath } from 'node:url';

const require = createRequire(import.meta.url);
const here = dirname(fileURLToPath(import.meta.url));
const baseDir = existsSync(join(here, 'endpoint.json')) ? here : join(here, 'agent');
const endpointMod = existsSync(join(here, 'endpoint.cjs')) ? join(here, 'endpoint.cjs') : join(here, 'agent', 'endpoint.cjs');
const { parseEndpointCliArgs, resolveEndpoint } = require(endpointMod);

const { FrameReader, REQUEST_BYTES, REPLY_BYTES } = require(join(dirname(endpointMod), 'frames.cjs'));

// Preserve stream backpressure, but don't forward a valid-looking JSON prefix on EOF.
function framed(limit, frameMs) {
    const stream = new Transform({
        transform(chunk, encoding, done) {
            try { frames.push(chunk); } catch (error) { return done(error); }
            done();
        },
        flush(done) {
            try { frames.end(); } catch (error) { return done(error); }
            done();
        }
    });
    const frames = new FrameReader((line, bytes) => {
        stream.push(line + (bytes === Buffer.byteLength(line) + 2 ? '\r\n' : '\n'));
    }, error => stream.destroy(error), limit, frameMs);
    stream.once('close', () => frames.close());
    return stream;
}

try {
    const parsed = parseEndpointCliArgs(process.argv.slice(2));
    const { host, port } = resolveEndpoint({ host: parsed.host, port: parsed.port, baseDir });
    const requests = framed(REQUEST_BYTES, 10000);
    const replies = framed(REPLY_BYTES, 15000);
    const socket = createConnection({ host, port }, () => {
        socket.setNoDelay(true);
        process.stdin.pipe(requests).pipe(socket);
        socket.pipe(replies).pipe(process.stdout, { end: false });
    });
    requests.once('error', error => socket.destroy(error));
    replies.once('error', error => socket.destroy(error));
    socket.on('error', (error) => {
        console.error(`NeuroBridge TCP connection failed: ${error.message}`);
        process.exitCode = 1;
    });
    socket.once('close', () => {
        process.stdin.unpipe(requests);
        requests.destroy();
        if (!socket.readableEnded) replies.destroy();
        process.stdin.pause();
    });
    process.stdin.once('error', (error) => socket.destroy(error));
    process.stdout.once('error', (error) => socket.destroy(error));
} catch (error) {
    console.error(`Usage: node scripts/mcp-stdio.mjs [port] [--port port] [--host host]\n${error.message}`);
    process.exitCode = 1;
}
