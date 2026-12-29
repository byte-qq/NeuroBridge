const assert = require("node:assert/strict");
const { execFile } = require("node:child_process");
const { once } = require("node:events");
const fs = require("node:fs");
const net = require("node:net");
const os = require("node:os");
const path = require("node:path");
const test = require("node:test");

const {
  DEFAULT_HOST,
  DEFAULT_PORT,
  parsePort,
  resolveEndpoint,
  resolveBenchProfile,
  parseEndpointCliArgs,
  detectDisposableBuildSkill,
  assertNotDisposableBuildPath,
} = require("./endpoint.cjs");
const { rememberTake } = require("./storage.cjs");
const { remember: rememberFlow } = require("./sequence.cjs");
const { catalog } = require("./catalog.cjs");

const REPO_ROOT = path.resolve(__dirname, "../..");
const STDIO_SCRIPT = path.join(REPO_ROOT, "scripts/mcp-stdio.mjs");
const TOKEN_REPORT_SCRIPT = path.join(REPO_ROOT, "scripts/mcp-token-report.mjs");
const NB_SOURCE = path.join(REPO_ROOT, "skills/neurobridge-play/nb");

function runNode(script, args = [], { cwd = REPO_ROOT, env = process.env, stdin = "" } = {}) {
  return new Promise((resolve) => {
    const child = execFile(process.execPath, [script, ...args], { cwd, env, timeout: 8000 }, (error, stdout, stderr) => {
      resolve({ code: error ? error.code : 0, stdout, stderr });
    });
    child.stdin.on("error", () => {});
    child.stdin.end(stdin);
  });
}

test("endpoint resolution enforces explicit > env > profile > default precedence and rejects invalid ports", (t) => {
  const dir = fs.mkdtempSync(path.join(os.tmpdir(), "nb-endpoint-"));
  t.after(() => fs.rmSync(dir, { recursive: true, force: true }));

  assert.deepEqual(resolveEndpoint({ baseDir: dir, env: {} }), { host: DEFAULT_HOST, port: DEFAULT_PORT });

  fs.writeFileSync(path.join(dir, "endpoint.json"), JSON.stringify({ host: "127.0.0.2", port: 25571 }));
  assert.deepEqual(resolveEndpoint({ baseDir: dir, env: {} }), { host: "127.0.0.2", port: 25571 });

  assert.deepEqual(
    resolveEndpoint({ baseDir: dir, env: { NEUROBRIDGE_HOST: "127.0.0.3", NEUROBRIDGE_PORT: "25572" } }),
    { host: "127.0.0.3", port: 25572 }
  );

  assert.deepEqual(
    resolveEndpoint({
      baseDir: dir,
      env: { NEUROBRIDGE_HOST: "127.0.0.3", NEUROBRIDGE_PORT: "25572" },
      host: "127.0.0.4",
      port: 25800,
    }),
    { host: "127.0.0.4", port: 25800 }
  );

  for (const bad of ["", "   ", "0", "65536", "-1", "25566abc", "1.5", "NaN", 0, 65536, 1.5]) {
    assert.throws(() => parsePort(bad), /Invalid port/);
    assert.throws(() => resolveEndpoint({ baseDir: dir, env: { NEUROBRIDGE_PORT: String(bad) } }), /Invalid NEUROBRIDGE_PORT/);
    assert.throws(() => parseEndpointCliArgs([String(bad)]), /Invalid port/);
  }
});

test("client profiles isolate state and override the ambient environment", (t) => {
  const skillRoot = fs.mkdtempSync(path.join(os.tmpdir(), "nb-no-e-skill-"));
  t.after(() => fs.rmSync(skillRoot, { recursive: true, force: true }));
  const scriptsDir = path.join(skillRoot, "scripts");
  const profilesDir = path.join(scriptsDir, "profiles");
  fs.mkdirSync(profilesDir, { recursive: true });

  fs.writeFileSync(path.join(scriptsDir, "endpoint.json"), JSON.stringify({ profile: "primary", host: "127.0.0.1", port: 25571 }));
  fs.writeFileSync(path.join(profilesDir, "primary.json"), JSON.stringify({ profile: "primary", host: "127.0.0.1", port: 25571 }));
  fs.writeFileSync(path.join(profilesDir, "secondary.json"), JSON.stringify({ profile: "secondary", host: "127.0.0.1", port: 25572 }));

  const p31 = resolveBenchProfile({ skillRoot });
  const p42 = resolveBenchProfile({ skillRoot, profileName: "secondary" });

  assert.equal(p31.port, 25571);
  assert.equal(p42.port, 25572);
  assert.notEqual(p31.stateDir, p42.stateDir);
  assert.ok(p31.stateDir.startsWith(skillRoot));
  assert.ok(p42.stateDir.startsWith(skillRoot));
  assert.ok(!/^[eE]:/.test(p31.stateDir) || skillRoot.toLowerCase().startsWith("e:"));

  const overrideState = path.join(skillRoot, "existing-primary-state");
  fs.mkdirSync(path.join(skillRoot, ".neurobridge"), { recursive: true });
  fs.writeFileSync(
    path.join(skillRoot, ".neurobridge", "profile.local.json"),
    JSON.stringify({ profiles: { primary: { stateDir: overrideState } } })
  );
  const overridden = resolveBenchProfile({ skillRoot });
  assert.equal(overridden.stateDir, overrideState);
  assert.equal(resolveBenchProfile({ skillRoot, profileName: "secondary" }).stateDir, p42.stateDir);

  for (const shipped of [
    NB_SOURCE,
    path.join(REPO_ROOT, "scripts/agent/endpoint.cjs"),
    path.join(REPO_ROOT, "skills/neurobridge-play/scripts/endpoint.json"),
    path.join(REPO_ROOT, "skills/neurobridge-play/SKILL.md"),
  ]) {
    const content = fs.readFileSync(shipped, "utf8");
    assert.doesNotMatch(content, /[eE]:\/work/, `Machine-specific path leaked in ${shipped}`);
  }
});

test("packaged nb pins profile and resolves packaged scripts even under conflicting ambient env", async (t) => {
  const pkgRoot = fs.mkdtempSync(path.join(os.tmpdir(), "nb-packaged-"));
  t.after(() => fs.rmSync(pkgRoot, { recursive: true, force: true }));

  const pkgScripts = path.join(pkgRoot, "scripts");
  fs.mkdirSync(path.join(pkgScripts, "profiles"), { recursive: true });
  fs.copyFileSync(NB_SOURCE, path.join(pkgRoot, "nb"));
  for (const file of fs.readdirSync(path.join(REPO_ROOT, "scripts/agent"))) {
    if (file.endsWith(".cjs") && !file.endsWith(".test.cjs")) {
      fs.copyFileSync(path.join(REPO_ROOT, "scripts/agent", file), path.join(pkgScripts, file));
    }
  }
  fs.writeFileSync(path.join(pkgScripts, "profiles/primary.json"), JSON.stringify({ profile: "primary", host: "127.0.0.1", port: 25571 }));
  fs.writeFileSync(path.join(pkgScripts, "profiles/secondary.json"), JSON.stringify({ profile: "secondary", host: "127.0.0.1", port: 25572 }));

  const calls = [];
  const server = net.createServer((socket) => {
    socket.setEncoding("utf8");
    let buf = "";
    socket.on("data", (chunk) => {
      buf += chunk;
      const lines = buf.split("\n");
      buf = lines.pop();
      for (const line of lines) {
        if (!line.trim()) continue;
        const msg = JSON.parse(line);
        if (msg.method === "initialize") {
          socket.write(JSON.stringify({ jsonrpc: "2.0", id: msg.id, result: { protocolVersion: "2024-11-05" } }) + "\n");
        } else {
          calls.push(msg.params);
          const text = msg.params.name === "health"
            ? JSON.stringify({ version: "1.0.0", inWorld: true, scriptRunning: false, baritoneAvailable: true })
            : JSON.stringify({ ok: true, points: [], scripts: [] });
          socket.write(JSON.stringify({ jsonrpc: "2.0", id: msg.id, result: { content: [{ type: "text", text }] } }) + "\n");
        }
      }
    });
  });
  server.listen(0, "127.0.0.1");
  await once(server, "listening");
  t.after(() => server.close());

  const benchPort = server.address().port;
  fs.writeFileSync(path.join(pkgScripts, "endpoint.json"), JSON.stringify({ profile: "primary", host: "127.0.0.1", port: benchPort }));

  const conflictingEnv = {
    ...process.env,
    NEUROBRIDGE_HOST: "127.0.0.9",
    NEUROBRIDGE_PORT: "25572",
    NEUROBRIDGE_STATE: path.join(pkgRoot, "wrong-client-state"),
    NEUROBRIDGE_DELTA: "full",
  };

  const res = await runNode(path.join(pkgRoot, "nb"), ["start"], { cwd: pkgRoot, env: conflictingEnv });
  assert.equal(res.code, 0, res.stderr);
  assert.deepEqual(calls.map((c) => c.name), ["health", "script/library"]);

  const stateFiles = fs.readdirSync(path.join(pkgRoot, ".neurobridge", "state", "primary"));
  assert.ok(stateFiles.some((name) => name.startsWith("catalog-") && name.endsWith(".json")));
  assert.equal(fs.existsSync(path.join(pkgRoot, "wrong-client-state")), false);
});

test("mcp-stdio and mcp-token-report share endpoint resolution and reject invalid ports", async (t) => {
  const server = net.createServer((socket) => {
    socket.setEncoding("utf8");
    let buf = "";
    socket.on("data", (chunk) => {
      buf += chunk;
      const lines = buf.split("\n");
      buf = lines.pop();
      for (const line of lines) {
        if (!line.trim()) continue;
        const msg = JSON.parse(line);
        if (msg.id === undefined) continue;
        let result = {};
        if (msg.method === "initialize") {
          result = { protocolVersion: "2024-11-05", capabilities: { tools: {} }, serverInfo: { name: "mock", version: "1" } };
        } else if (msg.method === "tools/list") {
          result = { tools: [{ name: "health", description: "Health", inputSchema: { type: "object", properties: {} } }] };
        } else if (msg.method === "tools/call") {
          result = { content: [{ type: "text", text: JSON.stringify({ ok: true, port: server.address().port }) }] };
        }
        socket.write(JSON.stringify({ jsonrpc: "2.0", id: msg.id, result }) + "\n");
      }
    });
    socket.on("end", () => socket.end());
  });
  server.listen(0, "127.0.0.1");
  await once(server, "listening");
  t.after(() => server.close());

  const port = String(server.address().port);
  const envFromEnv = { ...process.env, NEUROBRIDGE_HOST: "127.0.0.1", NEUROBRIDGE_PORT: port };

  const tokenEnv = await runNode(TOKEN_REPORT_SCRIPT, [], { env: envFromEnv });
  assert.equal(tokenEnv.code, 0, tokenEnv.stderr);
  assert.match(tokenEnv.stdout, new RegExp(`# 127\\.0\\.0\\.1:${port}`));

  const tokenExplicit = await runNode(TOKEN_REPORT_SCRIPT, [port], { env: { ...process.env, NEUROBRIDGE_PORT: "1" } });
  assert.equal(tokenExplicit.code, 0, tokenExplicit.stderr);
  assert.match(tokenExplicit.stdout, new RegExp(`# 127\\.0\\.0\\.1:${port}`));

  const tokenMock = await runNode(TOKEN_REPORT_SCRIPT, ["--mock"]);
  assert.equal(tokenMock.code, 0, tokenMock.stderr);
  assert.match(tokenMock.stdout, /mock server/);

  const stdioInit = JSON.stringify({ jsonrpc: "2.0", id: 1, method: "initialize", params: { protocolVersion: "2024-11-05" } }) + "\n";
  const stdioEnv = await runNode(STDIO_SCRIPT, [], { env: envFromEnv, stdin: stdioInit });
  assert.equal(stdioEnv.code, 0, stdioEnv.stderr);
  assert.equal(JSON.parse(stdioEnv.stdout.trim()).id, 1);

  const stdioExplicit = await runNode(STDIO_SCRIPT, [port], { env: { ...process.env, NEUROBRIDGE_PORT: "1" }, stdin: stdioInit });
  assert.equal(stdioExplicit.code, 0, stdioExplicit.stderr);
  assert.equal(JSON.parse(stdioExplicit.stdout.trim()).id, 1);

  for (const bad of ["0", "65536", "badport"]) {
    const badStdio = await runNode(STDIO_SCRIPT, [bad]);
    assert.equal(badStdio.code, 1);
    assert.match(badStdio.stderr, /Invalid port/);

    const badReport = await runNode(TOKEN_REPORT_SCRIPT, [bad]);
    assert.equal(badReport.code, 1);
    assert.match(badReport.stderr, /Invalid port/);
  }
});

test("build/skills execution persists state outside build/, keeps primary/secondary isolated, and refuses legacy disposable state", async (t) => {
  const fakeRepo = fs.mkdtempSync(path.join(os.tmpdir(), "nb-gradle-skill-"));
  t.after(() => fs.rmSync(fakeRepo, { recursive: true, force: true }));

  fs.writeFileSync(path.join(fakeRepo, "build.gradle.kts"), "// synthetic gradle marker\n");
  const buildSkillRoot = path.join(fakeRepo, "build", "skills", "neurobridge-play");
  const buildScripts = path.join(buildSkillRoot, "scripts");
  fs.mkdirSync(path.join(buildScripts, "profiles"), { recursive: true });
  fs.copyFileSync(NB_SOURCE, path.join(buildSkillRoot, "nb"));
  for (const file of fs.readdirSync(path.join(REPO_ROOT, "scripts/agent"))) {
    if (file.endsWith(".cjs") && !file.endsWith(".test.cjs")) {
      fs.copyFileSync(path.join(REPO_ROOT, "scripts/agent", file), path.join(buildScripts, file));
    }
  }
  fs.writeFileSync(path.join(buildScripts, "profiles/primary.json"), JSON.stringify({ profile: "primary", host: "127.0.0.1", port: 25571 }));
  fs.writeFileSync(path.join(buildScripts, "profiles/secondary.json"), JSON.stringify({ profile: "secondary", host: "127.0.0.1", port: 25572 }));
  fs.writeFileSync(path.join(buildScripts, "endpoint.json"), JSON.stringify({ profile: "primary", host: "127.0.0.1", port: 25571 }));

  const detected = detectDisposableBuildSkill(buildSkillRoot);
  assert.ok(detected);
  assert.equal(detected.hasProjectRoot, true);
  assert.equal(detected.persistentRoot, path.join(fakeRepo, ".neurobridge", "skills", "neurobridge-play"));

  const p31 = resolveBenchProfile({ skillRoot: buildSkillRoot });
  const p42 = resolveBenchProfile({ skillRoot: buildSkillRoot, profileName: "secondary" });
  assert.equal(p31.port, 25571);
  assert.equal(p42.port, 25572);
  assert.notEqual(p31.stateDir, p42.stateDir);
  assert.ok(p31.stateDir.startsWith(detected.persistentRoot), p31.stateDir);
  assert.ok(p42.stateDir.startsWith(detected.persistentRoot), p42.stateDir);
  assert.equal(fs.existsSync(path.join(buildSkillRoot, ".neurobridge")), false);

  // External persistent override in <repo>/.neurobridge/skills/neurobridge-play/profile.local.json works across sync/clean.
  const externalCustomState = path.join(fakeRepo, "external-primary-state");
  fs.mkdirSync(detected.persistentRoot, { recursive: true });
  fs.writeFileSync(
    path.join(detected.persistentRoot, "profile.local.json"),
    JSON.stringify({ profiles: { primary: { stateDir: externalCustomState } } })
  );
  assert.equal(resolveBenchProfile({ skillRoot: buildSkillRoot }).stateDir, externalCustomState);

  // An override pointing stateDir back inside disposable build/ is refused before writing.
  fs.writeFileSync(
    path.join(detected.persistentRoot, "profile.local.json"),
    JSON.stringify({ profiles: { primary: { stateDir: path.join(fakeRepo, "build", "unsafe-state") } } })
  );
  assert.throws(() => resolveBenchProfile({ skillRoot: buildSkillRoot }), /Refusing to store persistent state/);
  fs.rmSync(path.join(detected.persistentRoot, "profile.local.json"));

  // Legacy state or local overrides inside disposable build/skills trigger pre-write refusal without relocation/deletion.
  const legacyDir = path.join(buildSkillRoot, ".neurobridge", "state", "primary");
  fs.mkdirSync(legacyDir, { recursive: true });
  fs.writeFileSync(path.join(legacyDir, "takes.jsonl"), "{\"sentinel\":true}\n");
  assert.throws(() => resolveBenchProfile({ skillRoot: buildSkillRoot }), /existing state\/overrides exist/);
  assert.equal(fs.existsSync(path.join(legacyDir, "takes.jsonl")), true);
  fs.rmSync(path.join(buildSkillRoot, ".neurobridge"), { recursive: true, force: true });

  fs.writeFileSync(path.join(buildScripts, "endpoint.local.json"), JSON.stringify({ port: 25999 }));
  assert.throws(() => resolveBenchProfile({ skillRoot: buildSkillRoot }), /endpoint\.local\.json/);
  fs.rmSync(path.join(buildScripts, "endpoint.local.json"));

  // Running packaged nb start writes catalog pin outside build/, leaving build/skills/.neurobridge untouched.
  const server = net.createServer((socket) => {
    socket.setEncoding("utf8");
    let buf = "";
    socket.on("data", (chunk) => {
      buf += chunk;
      const lines = buf.split("\n");
      buf = lines.pop();
      for (const line of lines) {
        if (!line.trim()) continue;
        const msg = JSON.parse(line);
        const text = msg.method === "initialize"
          ? undefined
          : msg.params.name === "health"
            ? JSON.stringify({ version: "1.0.0", inWorld: true, scriptRunning: false, baritoneAvailable: true })
            : JSON.stringify({ ok: true, points: [], scripts: [] });
        const result = msg.method === "initialize"
          ? { protocolVersion: "2024-11-05" }
          : { content: [{ type: "text", text }] };
        socket.write(JSON.stringify({ jsonrpc: "2.0", id: msg.id, result }) + "\n");
      }
    });
  });
  server.listen(0, "127.0.0.1");
  await once(server, "listening");
  t.after(() => server.close());

  fs.writeFileSync(path.join(buildScripts, "endpoint.json"), JSON.stringify({ profile: "primary", host: "127.0.0.1", port: server.address().port }));
  const run = await runNode(path.join(buildSkillRoot, "nb"), ["start"], { cwd: buildSkillRoot });
  assert.equal(run.code, 0, run.stderr);
  assert.equal(fs.existsSync(path.join(buildSkillRoot, ".neurobridge")), false);
  const persisted = fs.readdirSync(path.join(detected.persistentRoot, "state", "primary"));
  assert.ok(persisted.some((f) => f.startsWith("catalog-") && f.endsWith(".json")));

  // Disposable build/skills without a verified Gradle project root is refused.
  const orphanRoot = fs.mkdtempSync(path.join(os.tmpdir(), "nb-orphan-"));
  t.after(() => fs.rmSync(orphanRoot, { recursive: true, force: true }));
  const orphanSkill = path.join(orphanRoot, "build", "skills", "neurobridge-play");
  fs.mkdirSync(path.join(orphanSkill, "scripts"), { recursive: true });
  fs.writeFileSync(path.join(orphanSkill, "scripts", "endpoint.json"), JSON.stringify({ profile: "primary", port: 25571 }));
  assert.throws(() => resolveBenchProfile({ skillRoot: orphanSkill }), /without a verified Gradle project root/);

  // Direct storage/flow/catalog writers refuse build/skills paths.
  assert.throws(() => assertNotDisposableBuildPath(path.join(buildSkillRoot, ".neurobridge")), /disposable Gradle build output/);
  assert.throws(() => rememberTake({ scanId: "v1", items: { bread: 1 } }, path.join(buildSkillRoot, ".neurobridge"), { host: "127.0.0.1", port: 25571 }), /disposable Gradle build output/);
  assert.throws(() => rememberFlow({ runId: "11111111-1111-4111-8111-111111111111" }, path.join(buildSkillRoot, ".neurobridge"), { host: "127.0.0.1", port: 25571 }), /disposable Gradle build output/);
  assert.throws(() => catalog(path.join(buildSkillRoot, ".neurobridge"), { host: "127.0.0.1", port: 25571 }).sync({ version: "1.0.0", catalogHash: "x" }), /disposable Gradle build output/);
});

test("the distributed skill uses the local Minecraft client", () => {
  const skillRoot = path.join(REPO_ROOT, "skills/neurobridge-play");
  const config = JSON.parse(fs.readFileSync(path.join(skillRoot, "scripts/endpoint.json"), "utf8"));
  assert.deepEqual(config, {profile: "default", host: "127.0.0.1", port: 25566});
});
