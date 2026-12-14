const fs = require("node:fs");
const path = require("node:path");
const { createHash, randomUUID } = require("node:crypto");

const CURSOR_FORMAT = /^[0-9a-f]{8}-(?:[0-9a-f]{4}-){3}[0-9a-f]{12}:[0-9]{1,19}$/i;

function isScriptObserver(tool) {
  return tool === "script/status" || tool === "script/watch";
}

function isStartedAt(value) {
  return Number.isSafeInteger(value) && value > 0;
}

function chatStream(tool) {
  if (tool === "chat/read") return { name: "chat-read", argument: "afterId" };
  if (tool === "status" || tool === "health") return { name: "chat-summary", argument: "chatAfterId" };
  return undefined;
}

class CursorStore {
  constructor(directory, { host, port }) {
    this.directory = path.resolve(directory);
    this.endpoint = [host.toLowerCase(), port];
  }

  prepare(tool, args, startedAt) {
    if (isScriptObserver(tool)) {
      if (Object.hasOwn(args, "warningAfter") || args.compactTelemetry === false) return args;
      const warningAfter = isStartedAt(startedAt) ? this.#read("warning/" + startedAt) : undefined;
      return { ...args, compactTelemetry: true, warningAfter };
    }
    const chat = chatStream(tool);
    if (!chat || Object.hasOwn(args, chat.argument)) return args;
    const cursor = this.#read(chat.name);
    return cursor ? { ...args, [chat.argument]: cursor } : args;
  }

  capture(tool, originalArgs, reply, startedAt) {
    if (isScriptObserver(tool)) {
      if (isStartedAt(reply.startedAtMs) && (!isStartedAt(startedAt) || startedAt === reply.startedAtMs)) {
        this.#write("warning/" + reply.startedAtMs, reply.telemetry?.warningCursor);
      }
      return;
    }
    const chat = chatStream(tool);
    if (!chat || Object.hasOwn(originalArgs, chat.argument)) return;
    this.#write(chat.name, tool === "chat/read" ? reply.nextAfterId : reply.chat?.latest?.id);
  }

  observe(fields, reply) {
    const name = "observe/" + fields;
    const valid = /^[0-9a-f]{8}-[1-9][0-9]*$/i;
    if (reply === undefined) return this.#read(name, valid) || "0";
    if (!valid.test(reply.rev) || reply.truncated || reply.omitted) throw new Error("Incomplete status delta");
    this.#save(name, reply.rev);
  }

  #file(name) {
    const hash = createHash("sha256").update(JSON.stringify([this.endpoint, name])).digest("hex");
    return path.join(this.directory, hash + ".cursor");
  }

  #read(name, format = CURSOR_FORMAT) {
    try {
      const cursor = fs.readFileSync(this.#file(name), "utf8").trim();
      if (!format.test(cursor)) throw new Error("Invalid saved " + name + " cursor in " + this.directory);
      return cursor;
    } catch (error) {
      if (error.code !== "ENOENT") throw error;
      return undefined;
    }
  }

  #write(name, cursor) {
    if (typeof cursor !== "string" || !CURSOR_FORMAT.test(cursor)) return;
    const previous = this.#read(name);
    if (previous) {
      const [oldSession, oldSequence] = previous.split(":");
      const [session, sequence] = cursor.split(":");
      if (oldSession === session && BigInt(oldSequence) >= BigInt(sequence)) return;
    }

    this.#save(name, cursor);
  }

  #save(name, cursor) {
    fs.mkdirSync(this.directory, { recursive: true });
    const destination = this.#file(name);
    const temporary = destination + "." + randomUUID() + ".tmp";
    try {
      fs.writeFileSync(temporary, cursor + "\n", { flag: "wx" });
      fs.renameSync(temporary, destination);
    } finally {
      try {
        fs.unlinkSync(temporary);
      } catch (error) {
        if (error.code !== "ENOENT") throw error;
      }
    }
  }
}

module.exports = { CursorStore, isScriptObserver, isStartedAt };
