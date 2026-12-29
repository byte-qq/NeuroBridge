const fs = require("node:fs");
const path = require("node:path");
const { randomUUID } = require("node:crypto");
const { assertNotDisposableBuildPath } = require("./endpoint.cjs");

function storageAction(tool, args) {
  return tool === "storage" ? args.action : tool.startsWith("storage/") ? tool.slice(8) : undefined;
}

function storageTimeout(tool, args) {
  const action = storageAction(tool, args);
  if (!["scan", "inspect", "take"].includes(action)) return undefined;
  const seconds = args.timeout ?? args.seconds ?? (action === "take" ? 90 : 60);
  // JVM action gets another 5 s plus 2 s cancellation grace. Allow for client-thread
  // preflight, initialization and transport outside that deadline too.
  if (!Number.isInteger(seconds) || seconds < 1 || seconds > 280) throw Error("Expected timeout 1..280");
  return Math.max(125000, (seconds + 60) * 1000);
}

function rememberTake(args, directory, endpoint) {
  const runId = args.runId ?? randomUUID();
  if (typeof runId !== "string" || !/^[0-9a-f]{8}-(?:[0-9a-f]{4}-){3}[0-9a-f]{12}$/i.test(runId))
    throw Error("Expected take runId UUID");
  const root = directory || path.resolve(".neurobridge");
  assertNotDisposableBuildPath(root, "take journal");
  fs.mkdirSync(root, {recursive:true});
  const file = path.join(root, "takes.jsonl");
  const fd = fs.openSync(file, "a", 0o600);
  try {
    const {scanId, items} = args;
    fs.writeFileSync(fd, JSON.stringify({at:Date.now(), endpoint, runId, scanId, items}) + "\n");
    fs.fsyncSync(fd);
  } finally {
    fs.closeSync(fd);
  }
  return {...args, runId};
}

const INSPECT_KEYS = new Set(["action", "radius", "limit", "timeout", "seconds", "walk", "summary", "x", "y", "z"]);
const TAKE_KEYS = new Set(["action", "scanId", "items", "runId", "timeout", "seconds"]);
const UUID_RE = /^[0-9a-f]{8}-(?:[0-9a-f]{4}-){3}[0-9a-f]{12}$/i;

function validateInspectArgs(args) {
  if (!args || typeof args !== "object" || Array.isArray(args)) {
    throw new Error("Expected inspect argument object");
  }
  for (const key of Object.keys(args)) {
    if (!INSPECT_KEYS.has(key)) throw new Error(`Unknown inspect option: ${key}`);
  }
  if (Object.hasOwn(args, "action") && args.action !== "inspect" && args.action !== "scan") {
    throw new Error(`Invalid inspect action: ${args.action}`);
  }
  const intRange = (key, min, max) => {
    if (!Object.hasOwn(args, key)) return;
    const v = args[key];
    if (!Number.isInteger(v) || v < min || v > max) {
      throw new Error(`${key} must be an integer from ${min} to ${max}`);
    }
  };
  intRange("radius", 1, 64);
  intRange("limit", 1, 64);
  intRange("timeout", 1, 280);
  intRange("seconds", 1, 280);
  for (const flag of ["walk", "summary"]) {
    if (Object.hasOwn(args, flag) && typeof args[flag] !== "boolean") {
      throw new Error(`${flag} must be a boolean`);
    }
  }
  const coords = ["x", "y", "z"].filter((k) => Object.hasOwn(args, k));
  if (coords.length > 0 && coords.length < 3) {
    throw new Error("Provide x, y and z together");
  }
  if (coords.length === 3) {
    intRange("x", -30000000, 30000000);
    intRange("y", -2048, 2048);
    intRange("z", -30000000, 30000000);
  }
  return args;
}

function validateTakeArgs(args) {
  if (!args || typeof args !== "object" || Array.isArray(args)) {
    throw new Error("Expected take argument object");
  }
  for (const key of Object.keys(args)) {
    if (!TAKE_KEYS.has(key)) throw new Error(`Unknown take option: ${key}`);
  }
  if (Object.hasOwn(args, "action") && args.action !== "take") {
    throw new Error(`Invalid take action: ${args.action}`);
  }
  if (typeof args.scanId !== "string" || !args.scanId.trim() || args.scanId.trim().length > 32) {
    throw new Error("Usage: take scanId=<id> <item>=<count> ...");
  }
  if (Object.hasOwn(args, "runId") && args.runId !== null) {
    if (typeof args.runId !== "string" || !UUID_RE.test(args.runId)) {
      throw new Error("Expected take runId UUID");
    }
  }
  for (const tKey of ["timeout", "seconds"]) {
    if (Object.hasOwn(args, tKey) && (!Number.isInteger(args[tKey]) || args[tKey] < 1 || args[tKey] > 280)) {
      throw new Error("Expected timeout 1..280");
    }
  }
  if (!args.items || typeof args.items !== "object" || Array.isArray(args.items)) {
    throw new Error("Usage: take scanId=<id> <item>=<count> ...");
  }
  const entries = Object.entries(args.items);
  if (entries.length < 1 || entries.length > 32) {
    throw new Error("Expected 1-32 items for take");
  }
  for (const [k, v] of entries) {
    if (!k.trim() || k.trim().length > 160) throw new Error("Invalid item ID in take");
    if (!Number.isInteger(v) || v < 1 || v > 2304) {
      throw new Error(`Expected integer count 1..2304 for ${k}`);
    }
  }
  return args;
}

module.exports = {storageAction, storageTimeout, rememberTake, validateInspectArgs, validateTakeArgs};
