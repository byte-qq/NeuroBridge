import { createConnection } from 'node:net';

const port = Number(process.argv[2] ?? '25566');
if (!Number.isInteger(port) || port < 1 || port > 65535) {
    console.error('Usage: node scripts/mcp-stdio.mjs [port]');
    process.exitCode = 1;
} else {
    const socket = createConnection({ host: '127.0.0.1', port }, () => {
        socket.setNoDelay(true);
        process.stdin.pipe(socket);
        socket.pipe(process.stdout, { end: false });
    });
    socket.on('error', (error) => {
        console.error(`NeuroBridge TCP connection failed: ${error.message}`);
        process.exitCode = 1;
    });
    socket.once('close', () => {
        process.stdin.unpipe(socket);
        process.stdin.pause();
    });
    process.stdin.once('error', (error) => socket.destroy(error));
    process.stdout.once('error', (error) => socket.destroy(error));
}
