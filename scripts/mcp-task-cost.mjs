// Summarize JSONL task traces produced by a client or a controlled replay.
// node scripts/mcp-task-cost.mjs trace.jsonl (omit the path to read stdin)
import { createReadStream } from 'node:fs';
import { createInterface } from 'node:readline';

const input = process.argv[2] ? createReadStream(process.argv[2], 'utf8') : process.stdin;
const runs = new Map();
const totals = new Map();

function add(group, sample) {
    group.calls += 1;
    group.textChars += sample.textChars ?? 0;
    group.images += sample.images ?? 0;
    if (sample.tokens === undefined) group.unmetered += 1;
    else group.tokens += sample.tokens;
}

function counters() {
    return { calls: 0, textChars: 0, images: 0, tokens: 0, unmetered: 0 };
}

for await (const line of createInterface({ input, crlfDelay: Infinity })) {
    if (!line.trim()) continue;
    const event = JSON.parse(line);
    if (typeof event.task !== 'string' || typeof event.run !== 'string' || !event.task || !event.run) {
        throw new Error('Each event needs task and run strings');
    }
    const key = JSON.stringify([event.task, event.run]);
    if (!runs.has(key)) runs.set(key, { task: event.task, calls: [], ok: undefined });
    const run = runs.get(key);
    if (event.kind === 'result') {
        if (typeof event.ok !== 'boolean' || run.ok !== undefined) throw new Error('Expected one boolean result per run');
        run.ok = event.ok;
        continue;
    }
    if (event.kind !== 'call' || typeof event.reason !== 'string' || !event.reason.trim()) {
        throw new Error('Expected a call with a reason or a result');
    }
    for (const field of ['textChars', 'images', 'tokens']) {
        if (event[field] !== undefined && (!Number.isSafeInteger(event[field]) || event[field] < 0)) {
            throw new Error(field + ' must be a nonnegative integer');
        }
    }
    run.calls.push(event);
}

for (const run of runs.values()) {
    if (!totals.has(run.task)) totals.set(run.task, {
        completed: 0, failed: 0, unfinished: 0, ...counters(), reasons: new Map()
    });
    const task = totals.get(run.task);
    if (run.ok === true) task.completed++;
    else if (run.ok === false) task.failed++;
    else task.unfinished++;
    for (const call of run.calls) {
        if (!task.reasons.has(call.reason)) task.reasons.set(call.reason, counters());
        add(task, call);
        add(task.reasons.get(call.reason), call);
    }
}

for (const [task, summary] of totals) {
    const { reasons, ...counts } = summary;
    console.log(JSON.stringify({
        task,
        ...counts,
        tokensPerSuccess: counts.completed && counts.unmetered === 0 ? counts.tokens / counts.completed : null,
        byReason: Object.fromEntries(reasons)
    }));
}
