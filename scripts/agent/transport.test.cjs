"use strict";

const assert = require("node:assert/strict");
const test = require("node:test");
const net = require("node:net");
const { once } = require("node:events");
const { FrameReader, encodeRequest, REQUEST_BYTES, REPLY_BYTES } = require("./frames.cjs");
const { McpClient } = require("./client.cjs");
const { validateWait } = require("./wait.cjs");

test("exact UTF-8 byte limit excludes LF/CRLF, even across byte splits", t => {
  const received = [];
  const frames = new FrameReader((...frame) => received.push(frame), assert.fail, 6);
  t.after(() => frames.close());
  for (const byte of Buffer.from("я😀\r\n")) frames.push(Buffer.of(byte));
  frames.push(Buffer.from("a\nb\nя😀\n"));
  frames.end();
  assert.deepEqual(received, [["я😀", 8], ["a", 2], ["b", 2], ["я😀", 7]]);
  assert.throws(() => frames.push(Buffer.from("я😀!")), /Oversized/);
  assert.equal(received.length, 4);
});

test("incomplete, invalid UTF-8 and slow trickle frames never reach JSON parsing", t => {
  let now = 0;
  const frames = new FrameReader(assert.fail, assert.fail, 8, 1000, () => now);
  t.after(() => frames.close());
  frames.push(Buffer.from("{}"));
  assert.throws(() => frames.end(), /EOF/);
  frames.close();
  assert.throws(() => frames.push(Buffer.of(0xc3, 10)), /encoded|encoding/i);
  frames.push(Buffer.from("a"));
  now = 999;
  frames.push(Buffer.from("b"));
  now++;
  assert.throws(() => frames.push(Buffer.from("\n")), /deadline/);
});

test("limits include serialized request wrapper and leave room for a full screenshot", () => {
  const overhead = Buffer.byteLength(JSON.stringify({ code: "" }));
  const code = "x".repeat(REQUEST_BYTES - overhead);
  assert.equal(Buffer.byteLength(encodeRequest({ code })), REQUEST_BYTES + 1);
  assert.throws(() => encodeRequest({ code: code + "x" }), /not sent/);
  const base64 = "A".repeat(1920 * 1080 * 4 / 3 * 4);
  const reply = Buffer.from(JSON.stringify({ id: 2, result: { content: [{ type: "image", data: base64 }] } }) + "\n");
  assert.ok(reply.length < REPLY_BYTES);
  let count = 0;
  const frames = new FrameReader(line => {
    count++;
    assert.equal(JSON.parse(line).result.content[0].data.length, base64.length);
  }, assert.fail);
  for (let i = 0; i < reply.length; i += 4093) frames.push(reply.subarray(i, i + 4093));
  assert.equal(count, 1);
});

test("direct, --until, fish and Baritone waits keep separate defaults and ranges", () => {
  assert.equal(validateWait("script/watch", {}), 30);
  assert.equal(validateWait("script/watch", {}, true), 110);
  assert.equal(validateWait("script/watch", { timeoutSeconds: 0.2, stallSeconds: 0 }), 0.2);
  assert.equal(validateWait("script/watch", { timeoutSeconds: 120 }), 120);
  for (const val of [0.19, 120.01, Infinity, NaN, "1", null, false]) {
    assert.throws(() => validateWait("script/watch", { timeoutSeconds: val }), /timeoutSeconds/);
  }
  for (const val of [-1, 121, Infinity, null]) {
    assert.throws(() => validateWait("script/watch", { stallSeconds: val }, true), /stallSeconds/);
  }
  assert.equal(validateWait("player/fish", { action: "watch" }), 10);
  assert.equal(validateWait("player/fish/watch", {}, true), 15);
  for (const val of [0, 1.5, 16, NaN]) {
    assert.throws(() => validateWait("player/fish", { action: "watch", waitSeconds: val }), /waitSeconds/);
  }
  const client = new McpClient();
  client.request = (method, params, timeout) => timeout;
  assert.equal(client.callTool("baritone/watch", { timeoutSeconds: 600 }), 620000);
  assert.equal(client.callTool("baritone/watch", { timeoutSeconds: 1.25 }), 125000);
  assert.throws(() => client.callTool("baritone/watch", { timeoutSeconds: 601 }), /timeoutSeconds/);
  assert.throws(() => validateWait("wait", { seconds: Infinity }), /seconds/);
});

async function fixture(t, respond) {
  const requests = [];
  const server = net.createServer(socket => {
    socket.on("error", () => {});
    const frames = new FrameReader(line => {
      const request = JSON.parse(line);
      requests.push(request);
      if (request.method === "initialize") {
        socket.write(JSON.stringify({ id: request.id, result: {} }) + "\r\n");
      } else {
        respond(socket, request);
      }
    }, assert.fail, REQUEST_BYTES);
    socket.on("data", data => frames.push(data));
    socket.on("close", () => frames.close());
  });
  server.listen(0, "127.0.0.1");
  await once(server, "listening");
  const client = new McpClient({ host: "127.0.0.1", port: server.address().port });
  t.after(() => {
    client.close();
    server.close();
  });
  return { client, requests };
}

test("one handshake, notifications and delayed IDs cannot answer another request", async t => {
  const { client, requests } = await fixture(t, (socket, { id }) => {
    socket.write('{"method":"note"}\n' + JSON.stringify({ id: id - 1, result: "late" }) + "\n" +
      JSON.stringify({ id, result: "✓" + id }) + "\r\n");
  });
  assert.equal((await client.request("ping")).result, "✓2");
  assert.equal((await client.request("ping")).result, "✓3");
  assert.equal(client.replyBytes, Buffer.byteLength('{"id":3,"result":"✓3"}\r\n'));
  assert.deepEqual(requests.map(r => r.method), ["initialize", "ping", "ping"]);
});

test("complete-looking mutation reply without LF is unknown, never replayed", async t => {
  const { client, requests } = await fixture(t, (socket, { id }) => {
    socket.end(JSON.stringify({ id, result: { ok: true } }));
  });
  await assert.rejects(client.callTool("script/eval", { code: "once()" }), /EOF.*outcome unknown/);
  await assert.rejects(client.request("ping"), /closed/);
  assert.deepEqual(requests.map(r => r.method), ["initialize", "tools/call"]);
});
