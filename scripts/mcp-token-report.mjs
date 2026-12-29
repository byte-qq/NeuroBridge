// Measures what the MCP endpoint costs an agent's context.
//
// Two numbers matter: the tool list, measured separately from model usage, and the
// payload of the calls an agent actually makes. Run it against a live client:
//
//   node scripts/mcp-token-report.mjs 25566
//
// With --mock it starts a local stand-in server first, so the script can be checked without
// Minecraft running.

import { existsSync } from 'node:fs';
import { createRequire } from 'node:module';
import { createServer } from 'node:net';
import { dirname, join } from 'node:path';
import { fileURLToPath } from 'node:url';

const require = createRequire(import.meta.url);
const here = dirname(fileURLToPath(import.meta.url));
const baseDir = existsSync(join(here, 'endpoint.json')) ? here : join(here, 'agent');
const endpointMod = existsSync(join(here, 'endpoint.cjs')) ? join(here, 'endpoint.cjs') : join(here, 'agent', 'endpoint.cjs');
const { parseEndpointCliArgs, resolveEndpoint } = require(endpointMod);

const PROTOCOL = '2024-11-05';
const TEXT_TOKENS_PER_CHAR = 0.25; // ~4 characters per token, the usual English/code ratio
const IMAGE_TOKENS_PER_PIXEL = 1 / 750; // rough, for a 960-wide screenshot on a vision model

const { McpClient } = require(join(dirname(endpointMod), 'client.cjs'));
const { FrameReader, REQUEST_BYTES } = require(join(dirname(endpointMod), 'frames.cjs'));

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
    ['gui', { action: 'enumerateWidgets' }],
    ['gui', { action: 'enumerateWidgets', compact: true }, 'gui (compact)'],
    ['gui/screenshot', { maxWidth: 960 }],
    ['inv/furnaceStatus', {}]
];

function report({ toolList, calls, label }) {
    const toolChars = toolList.tools.reduce((sum, tool) => sum + JSON.stringify(tool).length, 0);
    console.log(`\n# ${label}`);
    console.log(`\ntools/list: ${toolList.tools.length} tools, ${toolChars} chars, ` +
        `~${Math.ceil(toolChars * TEXT_TOKENS_PER_CHAR)} estimated text tokens before client caching\n`);

    const aliases = toolList.tools.filter(tool => tool.description?.startsWith('Use '));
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

async function run(port, label, host = '127.0.0.1') {
    const client = new McpClient({ host, port }, { name: 'mcp-token-report', version: '1' });
    async function request(method, params) {
        const response = await client.request(method, params, 20000);
        if (response.error) throw Error(response.error.message ?? 'JSON-RPC error');
        return response.result;
    }
    try {
        return await measure(request, label);
    } finally {
        client.close();
    }
}

async function measure(request, label) {
    const toolList = await request('tools/list', {});
    const calls = [];
    const names = new Set(toolList.tools.map(tool => tool.name));
    for (const [name, args, rowName = name] of SCENARIO) {
        if (!names.has(name)) continue;
        if (args.compact && !toolList.tools.find(tool => tool.name === 'gui')?.inputSchema.properties?.compact &&
            !toolList.tools.find(tool => tool.name === name)?.inputSchema.properties?.compact) continue;
        try {
            const result = await request('tools/call', { name, arguments: args });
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
        const frames = new FrameReader(line => {
            if (!line.trim()) return;
            const message = JSON.parse(line);
            if (message.id === undefined) return;
            let result = {};
            if (message.method === 'initialize') result = { protocolVersion: PROTOCOL, capabilities: { tools: {} }, serverInfo: { name: 'mock', version: '1' } };
            else if (message.method === 'tools/list') result = { tools };
            else if (message.method === 'tools/call') {
                const name = message.params?.name;
                const text = name === 'health' ? health : name === 'world/snapshot' ? snapshot : name === 'script/status' ? script : '{"ok":false,"reason":"mock"}';
                result = { content: [{ type: 'text', text }] };
            }
            socket.write(JSON.stringify({ jsonrpc: '2.0', id: message.id, result }) + '\n');
        }, () => socket.destroy(), REQUEST_BYTES);
        socket.on('data', chunk => {
            try { frames.push(chunk); } catch { socket.destroy(); }
        });
        socket.on('error', () => socket.destroy());
        socket.on('close', () => frames.close());
    });
    await new Promise((resolve) => server.listen(0, '127.0.0.1', resolve));
    return { server, port: server.address().port };
}

const args = process.argv.slice(2);
let parsed;
try {
    parsed = parseEndpointCliArgs(args, ['--mock']);
} catch (error) {
    console.error(`Usage: node scripts/mcp-token-report.mjs [port] [--port port] [--host host] [--mock]\n${error.message}`);
    process.exit(1);
}
if (parsed.flags.mock) {
    const { server, port } = await mockServer();
    try { await run(port, 'mock server (self-test)'); } finally { server.close(); }
} else {
    let endpoint;
    try {
        endpoint = resolveEndpoint({ host: parsed.host, port: parsed.port, baseDir });
    } catch (error) {
        console.error(`Usage: node scripts/mcp-token-report.mjs [port] [--port port] [--host host] [--mock]\n${error.message}`);
        process.exit(1);
    }
    await run(endpoint.port, `${endpoint.host}:${endpoint.port}`, endpoint.host);
}
