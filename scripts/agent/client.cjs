"use strict";

const net = require("node:net");
const { resolveEndpoint } = require("./endpoint.cjs");
const { FrameReader, encodeRequest } = require("./frames.cjs");
const { validateWait } = require("./wait.cjs");

const PROTOCOL = "2024-11-05";
const DEFAULT_TIMEOUT_MS = 125000;

function connectionEndpoint(explicit = {}) {
  return resolveEndpoint({ ...explicit, baseDir: __dirname });
}

class McpClient {
  #socket;
  #frames;
  #pending;
  #closed = false;
  #nextId = 1;
  #endpoint;
  #clientInfo;

  constructor(endpoint = {}, clientInfo) {
    this.#endpoint = endpoint;
    this.#clientInfo = clientInfo;
  }

  setEndpoint(endpoint = {}) {
    this.#endpoint = endpoint;
  }

  async request(method, params = {}, timeoutMs = DEFAULT_TIMEOUT_MS) {
    if (this.#closed) throw new Error("MCP connection is already closed");
    if (this.#pending) throw new Error("MCP client already has a pending request");
    if (!Number.isFinite(timeoutMs) || timeoutMs <= 0 || timeoutMs > 1800000) throw Error("Invalid MCP deadline");
    if (method === "tools/call") validateWait(params.name, params.arguments ?? {});
    const deadline = performance.now() + timeoutMs;
    if (!this.#socket) {
      const { host, port } = connectionEndpoint(this.#endpoint);
      this.#connect(host, port);
      const init = await this.#exchange("initialize", {
        protocolVersion: PROTOCOL,
        capabilities: {},
        clientInfo: this.#clientInfo ?? { name: "neurobridge-agent", version: "3.1" },
      }, deadline);
      if (init.error || !init.result) {
        this.close();
        throw new Error("MCP initialization failed: " + JSON.stringify(init.error));
      }
      if (this.#clientInfo && !this.#closed) {
        this.#socket.write(encodeRequest({ jsonrpc: "2.0", method: "notifications/initialized" }));
      }
    }
    this.replyBytes = 0;
    return this.#exchange(method, params, deadline);
  }

  callTool(name, args = {}, timeoutMs) {
    const baritone = name === "baritone/watch" || name === "baritone/goto";
    const extended = baritone
      ? Math.max(DEFAULT_TIMEOUT_MS, Math.ceil((validateWait(name, args) + 20) * 1000)) : undefined;
    return this.request("tools/call", { name, arguments: args },
      timeoutMs ?? extended ?? require("./storage.cjs").storageTimeout(name, args));
  }

  close() {
    this.#fail(new Error("MCP connection closed before the reply"));
  }

  #connect(host, port) {
    const socket = this.#socket = net.createConnection({ host, port }).setNoDelay(true);
    this.#frames = new FrameReader((line, bytes) => {
      if (!line.trim()) return;
      let reply;
      try {
        reply = JSON.parse(line);
      } catch {
        throw new Error("Invalid JSON in MCP reply");
      }
      if (!this.#pending || reply?.id !== this.#pending.id) return;
      const { resolve, timer, deadline } = this.#pending;
      if (performance.now() >= deadline) throw Error("MCP TCP deadline expired before reply");
      this.#pending = undefined;
      clearTimeout(timer);
      this.replyBytes = bytes;
      resolve(reply);
    }, error => this.#fail(error));
    socket.on("data", chunk => {
      if (this.#closed) return;
      try { this.#frames.push(chunk); } catch (error) { this.#fail(error); }
    });
    socket.on("end", () => {
      try { this.#frames.end(); } catch (error) { this.#fail(error); }
      this.close();
    });
    socket.on("error", error => this.#fail(error));
    socket.on("close", () => this.close());
  }

  #fail(error) {
    this.#closed = true;
    this.#frames?.close();
    if (this.#pending) {
      const { timer, reject, method } = this.#pending;
      this.#pending = undefined;
      clearTimeout(timer);
      if (method === "tools/call") error.message += " (outcome unknown, request not replayed)";
      reject(error);
    }
    this.#socket?.destroy();
  }

  #exchange(method, params, deadline) {
    if (this.#closed) throw new Error("MCP connection is closed");
    const id = this.#nextId++;
    const frame = encodeRequest({ jsonrpc: "2.0", id, method, params });
    const left = Math.ceil(deadline - performance.now());
    if (left <= 0) throw new Error("MCP TCP deadline expired before request");
    return new Promise((resolve, reject) => {
      const timer = setTimeout(() => this.#fail(new Error("MCP TCP deadline expired while awaiting " + method)), left);
      this.#pending = { id, resolve, reject, timer, method, deadline };
      try { this.#socket.write(frame); } catch (error) { this.#fail(error); }
    });
  }
}

module.exports = { McpClient, connectionEndpoint };
