const { setTimeout: delay } = require("node:timers/promises");

const REPLY_MARGIN_MS = 500;
const MIN_INTERVAL_MS = 250;
const UUID_PATTERN = /^[0-9a-f]{8}-(?:[0-9a-f]{4}-){3}[0-9a-f]{12}$/i;
const STAGES = ["WITHDRAW", "LOAD", "COLLECT", "DEPOSIT", "DONE"];
const COUNTS = ["withdrawn", "loaded", "collected", "deposited"];

function classify(tool, action) {
  if (tool === "script/watch") return "script";
  if (tool === "player/fish/watch" || (tool === "player/fish" && action === "watch")) return "fish";
  if (tool === "procedure/smeltIron/advance" || (tool === "procedure/smeltIron" && action === "advance")) return "smelt";
  throw new Error("--until supports script/watch, player/fish watch and procedure/smeltIron advance");
}

function boundedSeconds(value, fallback, min, max, key) {
  const number = value ?? fallback;
  if (typeof number !== "number" || !Number.isFinite(number) || number < min || number > max ||
      (key === "waitSeconds" && !Number.isInteger(number))) {
    throw new Error(key + " must be between " + min + " and " + max);
  }
  return number;
}

function checkScript(reply, startedAt, warningAfter, watchWarnings) {
  if (!Number.isSafeInteger(reply.startedAtMs) || reply.startedAtMs < 1) return "script_identity_unavailable";
  if (startedAt !== undefined && reply.startedAtMs !== startedAt) return "script_changed";
  if ((reply.event === "timeout" && reply.running !== true) ||
      (reply.event === "script_finished" && reply.running !== false)) return "script_state_changed";
  if ((reply.event === "timeout" || reply.event === "script_finished") && reply.lastError) return "script_failed";
  if (warningAfter && (typeof reply.telemetry?.warningCursor !== "string" ||
      warningAfter.split(":")[0] !== reply.telemetry.warningCursor.split(":")[0])) return "warning_session_changed";
  if (reply.event === "timeout" && watchWarnings && warningAfter &&
      typeof reply.telemetry?.latestWarning === "string" &&
      warningAfter !== reply.telemetry.warningCursor) return "baritone_warning";
  return undefined;
}

function checkSmelt(reply, previous) {
  if (!STAGES.includes(reply.stage) || !Number.isInteger(reply.target) || reply.target < 1 || reply.target > 64 ||
      COUNTS.some((field) => !Number.isInteger(reply[field]) || reply[field] < 0 || reply[field] > reply.target)) {
    return "invalid_checkpoint";
  }
  let remaining = reply.target;
  const stage = STAGES.indexOf(reply.stage);
  for (const [index, field] of COUNTS.entries()) {
    if (reply[field] > remaining || (index < stage && reply[field] !== reply.target) ||
        (index === stage && reply[field] >= reply.target) || (index > stage && reply[field] !== 0)) {
      return "invalid_checkpoint";
    }
    remaining = reply[field];
  }
  if (previous && (reply.target !== previous.target || stage < STAGES.indexOf(previous.stage) ||
      COUNTS.some((field) => reply[field] < previous[field]))) return "checkpoint_changed";
  if (reply.pending != null) return "needs_check";
  if (reply.event === "completed" && reply.stage !== "DONE") return "invalid_checkpoint";
  if (reply.event === "waiting" && reply.stage !== "COLLECT") return "invalid_checkpoint";
  if (reply.event === "ready" && (reply.stage === "DONE" ||
      !COUNTS.some((field) => reply[field] > (previous?.[field] ?? 0)))) return "no_verified_progress";
  return undefined;
}

function stopped(reason, last, runId) {
  return { event: "stopped", reason, runId, last };
}

async function waitUntil(client, tool, args, options, print, payloads) {
  if (args.since !== undefined) throw new Error("--until requires full replies, omit since");
  const kind = classify(tool, args.action);
  const isScript = kind === "script";
  if (options.scriptStartedAt && !isScript) throw new Error("--script-started-at requires script/watch");
  if (!isScript && (typeof args.runId !== "string" || !UUID_PATTERN.test(args.runId))) {
    throw new Error("--until requires a runId UUID");
  }
  const timeKey = isScript ? "timeoutSeconds" : "waitSeconds";
  const minimum = isScript ? 0.2 : 1;
  const perCall = boundedSeconds(args[timeKey], isScript ? 110 : 15, minimum, isScript ? 120 : 15, timeKey);
  const request = { ...args };
  if (isScript) {
    if (args.warningAfter != null && typeof args.warningAfter !== "string") {
      throw new Error("warningAfter must be a warning cursor string");
    }
    request.compactTelemetry ??= true;
    request.watchDamage ??= true;
  }
  let startedAt = options.scriptStartedAt;
  let previous;
  const deadline = performance.now() + options.until * 1000;
  while (true) {
    const remaining = deadline - performance.now();
    let seconds = Math.min(perCall, (remaining - REPLY_MARGIN_MS) / 1000);
    if (!isScript) seconds = Math.floor(seconds);
    if (seconds < minimum) return print(stopped("deadline", previous, request.runId), true);
    request[timeKey] = seconds;
    const callStarted = performance.now();
    let reply;
    try {
      const res = await client.callTool(tool, request, deadline - callStarted);
      if (res.error || res.result?.isError) return print(res, true);
      const values = payloads(res);
      if (values.length !== 1 || !values[0] || typeof values[0] !== "object" || Array.isArray(values[0])) {
        return print(stopped("invalid_result", values, request.runId), true);
      }
      reply = values[0];
    } catch (error) {
      const reason = kind === "smelt" ? "unconfirmed_advance" : "transport_error";
      return print({ ...stopped(reason, previous, request.runId), detail: error.message }, true);
    }
    if (reply.ok === false || reply.result?.ok === false) return print(reply, true);
    if (isScript) {
      const reason = checkScript(reply, startedAt, request.warningAfter, request.watchWarnings !== false);
      if (reason) return print(stopped(reason, reply), true);
      if (reply.event !== "timeout") return print(reply, reply.event !== "script_finished");
      startedAt = reply.startedAtMs;
      if (typeof reply.telemetry?.warningCursor === "string") request.warningAfter = reply.telemetry.warningCursor;
    } else {
      const runId = kind === "fish" ? reply.result?.runId : reply.runId;
      if (typeof runId !== "string" || runId.toLowerCase() !== request.runId.toLowerCase()) {
        return print(stopped("run_changed", reply, request.runId), true);
      }
      if (kind === "fish") {
        if (reply.event !== "wait_timeout" || reply.result.running !== true) {
          return print(reply, reply.event !== "finished" || reply.result.running !== false);
        }
      } else {
        if (reply.event === "blocked" || reply.event === "needs_check") return print(reply, true);
        const reason = checkSmelt(reply, previous);
        if (reason) return print(stopped(reason, reply, request.runId), true);
        if (reply.event !== "ready" && reply.event !== "waiting") return print(reply, reply.event !== "completed");
      }
    }
    previous = reply;
    const pause = Math.min(deadline - performance.now(), MIN_INTERVAL_MS - (performance.now() - callStarted));
    if (pause > 0) await delay(pause);
  }
}

module.exports = { waitUntil };
