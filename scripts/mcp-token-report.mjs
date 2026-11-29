// Measures what the MCP endpoint costs an agent's context.
//
// Two numbers matter: the tool list, which every client pays on every single request, and the
// payload of the calls an agent actually makes. Run it against a live client:
//
//   node scripts/mcp-token-report.mjs 25566
//
// With --mock it starts a local stand-in server first, so the script can be checked without
// Minecraft running.

import { createConnection, createServer } from 'node:net';

const PROTOCOL = '2024-11-05';
const TEXT_TOKENS_PER_CHAR = 0.25; // ~4 characters per token, the usual English/code ratio
const IMAGE_TOKENS_PER_PIXEL = 1 / 750; // rough, for a 960-wide screenshot on a vision model

/** A minimal newline-delimited JSON-RPC client for the NeuroBridge TCP transport. */
class Client {
    constructor(socket) {
        this.socket = socket;
        this.nextId = 1;
        this.pending = new Map();
        this.buffer = '';
        socket.setEncoding('utf8');
        socket.on('data', (chunk) => {
            this.buffer += chunk;
            let index;
            while ((index = this.buffer.indexOf('\n')) >= 0) {
                const line = this.buffer.slice(0, index).trim();
                this.buffer = this.buffer.slice(index + 1);
                if (line) this.receive(line);
            }
        });
        socket.on('error', (error) => {
            for (const entry of this.pending.values()) entry.reject(error);
            this.pending.clear();
        });
    }

    receive(line) {
        let message;
        try {
            message = JSON.parse(line);
        } catch {
            return; // not ours; the server may log to the same stream in some setups
        }
        const entry = this.pending.get(message.id);
        if (!entry) return;
        this.pending.delete(message.id);
        if (message.error) entry.reject(new Error(message.error.message ?? 'JSON-RPC error'));
        else entry.resolve(message.result);
    }

    request(method, params, timeoutMs = 20000) {
        const id = this.nextId++;
        const payload = { jsonrpc: '2.0', id, method };
        if (params !== undefined) payload.params = params;
        return new Promise((resolve, reject) => {
            const timer = setTimeout(() => {
                this.pending.delete(id);
                reject(new Error(`${method} timed out`));
            }, timeoutMs);
            this.pending.set(id, {
                resolve: (value) => { clearTimeout(timer); resolve(value); },
                reject: (error) => { clearTimeout(timer); reject(error); }
            });
            this.socket.write(JSON.stringify(payload) + '\n');
        });
    }

    notify(method, params) {
        const payload = { jsonrpc: '2.0', method };
        if (params !== undefined) payload.params = params;
        this.socket.write(JSON.stringify(payload) + '\n');
    }
}

const bytes = (text) => Buffer.byteLength(text, 'utf8');

/** Splits a tools/call result into the part that lands in context. */
function measureResult(result) {
    const content = result?.content ?? [];
    let chars = 0;
    let images = 0;
    for (const block of content) {
        if (block?.type === 'text' && typeof block.text === 'string') chars += block.text.length;
        else if (block?.type === 'image') images += 1;
    }
    return { chars, images, text: content.filter((b) => b?.type === 'text').map((b) => b.text).join('\n') };
}

const SCENARIO = [
    ['status', {}],
    ['health', {}],
    ['combat/status', {}],
    ['baritone/status', {}],
    ['script/status', {}],
    ['world/snapshot', {}],
    ['gui/enumerateWidgets', {}],
    ['gui/enumerateWidgets', { compact: true }, 'gui/enumerateWidgets (compact)'],
    ['gui/screenshot', { maxWidth: 960 }],
    ['inv/furnaceStatus', {}]
];

function report({ toolList, calls, label }) {
    const toolChars = toolList.tools.reduce((sum, tool) => sum + JSON.stringify(tool).length, 0);
    console.log(`\n# ${label}`);
    console.log(`\ntools/list: ${toolList.tools.length} tools, ${toolChars} chars, ` +
        `~${Math.ceil(toolChars * TEXT_TOKENS_PER_CHAR)} tokens on every request\n`);

    const aliases = toolList.tools.filter(tool => tool.description?.startsWith('Legacy.'));
    if (aliases.length > 0) {
        const sizes = aliases.map(tool => JSON.stringify(tool).length);
        console.log(`${toolList.tools.length - aliases.length} primary tools, ${aliases.length} aliases: ` +
            `${sizes.reduce((sum, size) => sum + size, 0)} alias chars (largest ${Math.max(...sizes)})\n`);
    }

    console.log('| tool | definition chars | description chars | schema chars |');
    console.log('| --- | --- | --- | --- |');
    for (const tool of [...toolList.tools].sort((a, b) => JSON.stringify(b).length - JSON.stringify(a).length).slice(0, 8)) {
        const description = (tool.description ?? '').length;
        console.log(`| ${tool.name} | ${JSON.stringify(tool).length} | ${description} | ` +
            `${JSON.stringify(tool).length - description} |`);
    }

    console.log('\n| call | ok | text chars | images | ~tokens |');
    console.log('| --- | --- | --- | --- | --- |');
    let totalChars = 0;
    for (const entry of calls) {
        const tokens = Math.ceil(entry.chars * TEXT_TOKENS_PER_CHAR + entry.images * 960 * 540 * IMAGE_TOKENS_PER_PIXEL);
        totalChars += entry.chars;
        console.log(`| ${entry.name} | ${entry.ok ? 'yes' : 'no'} | ${entry.chars} | ${entry.images} | ${tokens} |`);
    }
    console.log(`\nscenario: ${calls.length} calls, ${totalChars} chars, ` +
        `~${Math.ceil(totalChars * TEXT_TOKENS_PER_CHAR)} tokens in total\n`);
    if (calls.length > 0) {
        const biggest = [...calls].sort((a, b) => b.chars - a.chars)[0];
        console.log(`largest payload: ${biggest.name} (${biggest.chars} chars)\n`);
    }
}

async function run(port, label) {
    const socket = createConnection({ host: '127.0.0.1', port });
    await new Promise((resolve, reject) => {
        socket.once('connect', resolve);
        socket.once('error', reject);
    });
    const client = new Client(socket);
    await client.request('initialize', {
        protocolVersion: PROTOCOL,
        capabilities: {},
        clientInfo: { name: 'mcp-token-report', version: '1' }
    });
    client.notify('notifications/initialized');
    const toolList = await client.request('tools/list', {});
    const calls = [];
    const names = new Set(toolList.tools.map(tool => tool.name));
    for (const [name, args, rowName = name] of SCENARIO) {
        if (!names.has(name)) continue;
        if (args.compact && !toolList.tools.find(tool => tool.name === 'gui')?.inputSchema.properties?.compact &&
            !toolList.tools.find(tool => tool.name === name)?.inputSchema.properties?.compact) continue;
        try {
            const result = await client.request('tools/call', { name, arguments: args });
            const measured = measureResult(result);
            calls.push({ name: rowName, chars: measured.chars, images: measured.images, ok: !result?.isError, text: measured.text });
        } catch (error) {
            calls.push({ name: rowName, chars: 0, images: 0, ok: false, text: error.message });
        }
    }
    report({ toolList, calls, label });
    const poll = ['health', 'combat/status', 'world/snapshot'].map(name =>
        calls.find(entry => entry.name === name && entry.ok));
    if (poll.every(Boolean)) {
        console.log(`combined poll: ${poll.reduce((sum, call) => sum + call.chars, 0)} chars\n`);
    }
    socket.end();
    return { toolList, calls };
}

async function mockServer() {
    const tools = [
        { name: 'health', description: 'Report game, player, screen, and Baritone status.', inputSchema: { type: 'object', properties: {} } },
        { name: 'world/snapshot', description: 'One compact read-only snapshot.', inputSchema: { type: 'object', properties: {} } },
        { name: 'script/status', description: 'Get current/last script execution status.', inputSchema: { type: 'object', properties: {} } }
    ];
    const health = JSON.stringify({ mod: 'NeuroBridge', version: '2.3.0', port: 25566, inWorld: true, screen: 'none', clientTicks: 40213, combat: { mode: 'auto', state: 'idle', threats: [] }, baritoneAvailable: true, hp: 20, isDay: true, dayTime: 6000 });
    const snapshot = JSON.stringify({ pos: { x: 0.5, y: 170, z: 0.5 }, hp: 20, lightLevel: 15, phase: 'day', mobs: [{ id: 4, type: 'zombie', distance: 6.2 }], inventory: '3 stacks' });
    const script = JSON.stringify({ running: false, lastResult: 'x'.repeat(900), telemetry: { progress: '', baritoneWarnings: [] } });
    const server = createServer((socket) => {
        let buffer = '';
        socket.setEncoding('utf8');
        socket.on('data', (chunk) => {
            buffer += chunk;
            let index;
            while ((index = buffer.indexOf('\n')) >= 0) {
                const line = buffer.slice(0, index).trim();
                buffer = buffer.slice(index + 1);
                if (!line) continue;
                const message = JSON.parse(line);
                if (message.id === undefined) continue;
                let result = {};
                if (message.method === 'initialize') result = { protocolVersion: PROTOCOL, capabilities: { tools: {} }, serverInfo: { name: 'mock', version: '1' } };
                else if (message.method === 'tools/list') result = { tools };
                else if (message.method === 'tools/call') {
                    const name = message.params?.name;
                    const text = name === 'health' ? health : name === 'world/snapshot' ? snapshot : name === 'script/status' ? script : '{"ok":false,"reason":"mock"}';
                    result = { content: [{ type: 'text', text }] };
                }
                socket.write(JSON.stringify({ jsonrpc: '2.0', id: message.id, result }) + '\n');
            }
        });
    });
    await new Promise((resolve) => server.listen(0, '127.0.0.1', resolve));
    return { server, port: server.address().port };
}

const args = process.argv.slice(2);
if (args.includes('--mock')) {
    const { server, port } = await mockServer();
    await run(port, 'mock server (self-test)');
    server.close();
} else {
    const port = Number(args[0] ?? '25566');
    if (!Number.isInteger(port) || port < 1 || port > 65535) {
        console.error('Usage: node scripts/mcp-token-report.mjs [port] [--mock]');
        process.exit(1);
    }
    await run(port, `127.0.0.1:${port}`);
}
