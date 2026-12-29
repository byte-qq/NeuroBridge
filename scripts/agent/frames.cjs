"use strict";

const REQUEST_BYTES = 2 * 1024 * 1024;
const REPLY_BYTES = 16 * 1024 * 1024;

function encodeRequest(message) {
  const json = JSON.stringify(message);
  if (Buffer.byteLength(json) > REQUEST_BYTES) throw Error("Oversized MCP request, not sent");
  return json + "\n";
}

// Scan each chunk once. Retain at most one frame plus a possible CR, never a list of fragments.
class FrameReader {
  #buffer;
  #length = 0;
  #timer;
  #started;
  #decoder = new TextDecoder("utf-8", { fatal: true, ignoreBOM: true });

  constructor(onFrame, onTimeout, limit = REPLY_BYTES, frameMs = 15000, now = () => performance.now()) {
    Object.assign(this, { onFrame, onTimeout, limit, frameMs, now });
  }

  push(chunk) {
    for (let from = 0; from < chunk.length;) {
      const newline = chunk.indexOf(10, from);
      const end = newline < 0 ? chunk.length : newline;
      const size = this.#length + end - from;
      if (this.#length && this.now() - this.#started >= this.frameMs) throw Error("MCP frame deadline expired");
      if (size > this.limit + 1) throw Error("Oversized MCP frame");
      let line = chunk.subarray(from, end);
      if (this.#length || newline < 0) {
        if (!this.#length) {
          this.#started = this.now();
          this.#timer = setTimeout(() => this.onTimeout(Error("MCP frame deadline expired")), this.frameMs);
        }
        if (!this.#buffer || this.#buffer.length < size) {
          const capacity = Math.min(this.limit + 1, Math.max(size, (this.#buffer?.length ?? 4096) * 2));
          const next = Buffer.allocUnsafe(capacity);
          this.#buffer?.copy(next, 0, 0, this.#length);
          this.#buffer = next;
        }
        line.copy(this.#buffer, this.#length);
        this.#length = size;
        line = this.#buffer.subarray(0, size);
      }
      const cr = line.at(-1) === 13;
      if (size > this.limit && !cr) throw Error("Oversized MCP frame");
      if (newline < 0) return;
      this.close();
      this.onFrame(this.#decoder.decode(cr ? line.subarray(0, -1) : line), size + 1);
      from = newline + 1;
    }
  }

  end() {
    if (this.#length) throw Error("Incomplete MCP frame at EOF");
  }

  close() {
    clearTimeout(this.#timer);
    this.#buffer = undefined;
    this.#length = 0;
  }
}

module.exports = { FrameReader, encodeRequest, REQUEST_BYTES, REPLY_BYTES };
