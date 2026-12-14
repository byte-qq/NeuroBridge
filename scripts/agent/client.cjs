const net = require("node:net");

const PROTOCOL = "2024-11-05";
const DEFAULT_TIMEOUT_MS = 125000;
// Only the standalone bench package ships an endpoint override.
const endpointFile = require("node:path").join(__dirname, "endpoint.json");
const defaultPort = require("node:fs").existsSync(endpointFile) ? require(endpointFile).port : 25566;

function connectionEndpoint() {
  const host = process.env.NEUROBRIDGE_HOST ?? "127.0.0.1";
  const port = Number(process.env.NEUROBRIDGE_PORT ?? defaultPort);
  if (!Number.isInteger(port) || port < 1 || port > 65535) throw new Error("Invalid NEUROBRIDGE_PORT");
  return { host, port };
}

class McpClient {
  #socket;
  #pending;
  #closed = false;
  #nextId = 1;

  async request(method, params = {}, timeoutMs = DEFAULT_TIMEOUT_MS) {
    if (this.#closed) throw new Error("MCP connection is already closed");
    if (!this.#socket) {
      const { host, port } = connectionEndpoint();
      this.#connect(host, port);
      const started = performance.now();
      const init = await this.#exchange("initialize", {
        protocolVersion: PROTOCOL,
        capabilities: {},
        clientInfo: { name: "neurobridge-agent", version: "3.1" },
      }, timeoutMs);
      if (init.error || !init.result) throw new Error("MCP initialization failed: " + JSON.stringify(init.error));
      timeoutMs -= performance.now() - started;
    }
    this.replyBytes = 0;
    return this.#exchange(method, params, timeoutMs);
  }

  callTool(name, args, timeoutMs) {
    return this.request("tools/call", { name, arguments: args }, timeoutMs);
  }

  close() {
    this.#closed = true;
    this.#socket?.destroy();
  }

  #connect(host, port) {
    const socket = this.#socket = net.createConnection({ host, port }).setEncoding("utf8").setNoDelay(true);
    let partial = "";
    socket.on("data", (chunk) => {
      partial += chunk;
      let newline;
      while ((newline = partial.indexOf("\n")) !== -1) {
        const line = partial.slice(0, newline);
        partial = partial.slice(newline + 1);
        if (!line.trim()) continue;
        let reply;
        try {
          reply = JSON.parse(line);
        } catch {
          this.#fail(new Error("Invalid JSON in MCP reply"));
          return;
        }
        if (reply?.id !== this.#pending?.id || !this.#pending) continue;
        const { resolve, timer } = this.#pending;
        this.#pending = undefined;
        clearTimeout(timer);
        this.replyBytes = Buffer.byteLength(line) + 1;
        resolve(reply);
      }
    });
    socket.on("error", (error) => this.#fail(error));
    socket.on("close", () => this.#fail(new Error("MCP connection closed before the reply")));
  }

  #fail(error) {
    if (this.#pending) {
      clearTimeout(this.#pending.timer);
      this.#pending.reject(error);
      this.#pending = undefined;
    }
    this.close();
  }

  #exchange(method, params, timeoutMs) {
    if (this.#closed) throw new Error("MCP connection is closed");
    if (this.#pending) throw new Error("MCP client already has a pending request");
    if (timeoutMs <= 0) throw new Error("MCP TCP deadline expired before request");
    const id = this.#nextId++;
    return new Promise((resolve, reject) => {
      const timer = setTimeout(() => this.#fail(new Error("MCP TCP deadline expired while awaiting " + method)), timeoutMs);
      this.#pending = { id, resolve, reject, timer };
      this.#socket.write(JSON.stringify({ jsonrpc: "2.0", id, method, params }) + "\n");
    });
  }
}

module.exports = { McpClient, connectionEndpoint };
