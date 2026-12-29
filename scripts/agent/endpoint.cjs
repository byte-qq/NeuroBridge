"use strict";
const fs = require("node:fs");
const path = require("node:path");

const DEFAULT_HOST = "127.0.0.1";
const DEFAULT_PORT = 25566;
const DEFAULT_DELTA = "brief";
const MIN_PORT = 1;
const MAX_PORT = 65535;

function parsePort(raw, label = "port") {
  if (raw === undefined || raw === null) return undefined;
  let value = raw;
  if (typeof value === "string") {
    const trimmed = value.trim();
    if (!trimmed || !/^\d+$/.test(trimmed)) {
      throw new Error(`Invalid ${label}: ${raw}`);
    }
    value = Number(trimmed);
  }
  if (typeof value !== "number" || !Number.isInteger(value) || value < MIN_PORT || value > MAX_PORT) {
    throw new Error(`Invalid ${label}: ${raw} (expected integer ${MIN_PORT}-${MAX_PORT})`);
  }
  return value;
}

function parseHost(raw, label = "host") {
  if (raw === undefined || raw === null) return undefined;
  if (typeof raw !== "string" || !raw.trim()) {
    throw new Error(`Invalid ${label}`);
  }
  return raw.trim();
}

function readJsonObject(filePath) {
  if (!fs.existsSync(filePath)) return undefined;
  const parsed = JSON.parse(fs.readFileSync(filePath, "utf8").replace(/^\uFEFF/, ""));
  if (!parsed || typeof parsed !== "object" || Array.isArray(parsed)) {
    throw new Error(`Expected JSON object in ${filePath}`);
  }
  return parsed;
}

function validateEndpointFields(obj, sourceLabel) {
  if (!obj) return {};
  const out = {};
  if (Object.hasOwn(obj, "host")) out.host = parseHost(obj.host, `${sourceLabel}.host`);
  if (Object.hasOwn(obj, "port")) out.port = parsePort(obj.port, `${sourceLabel}.port`);
  if (Object.hasOwn(obj, "profile") && obj.profile !== undefined) {
    if (typeof obj.profile !== "string" || !obj.profile.trim()) {
      throw new Error(`Invalid profile name in ${sourceLabel}`);
    }
    out.profile = obj.profile.trim();
  }
  if (Object.hasOwn(obj, "delta") && obj.delta !== undefined) {
    if (typeof obj.delta !== "string" || !obj.delta.trim()) {
      throw new Error(`Invalid delta in ${sourceLabel}`);
    }
    out.delta = obj.delta.trim();
  }
  if (Object.hasOwn(obj, "stateDir") && obj.stateDir !== undefined) {
    if (typeof obj.stateDir !== "string" || !obj.stateDir.trim()) {
      throw new Error(`Invalid stateDir in ${sourceLabel}`);
    }
    out.stateDir = obj.stateDir.trim();
  }
  return out;
}

function selectProfileOverride(container, profileName, sourceLabel) {
  if (!container) return undefined;
  const direct = validateEndpointFields(container, sourceLabel);
  if (profileName && container.profiles && typeof container.profiles === "object" && !Array.isArray(container.profiles)) {
    if (Object.hasOwn(container.profiles, profileName)) {
      const entry = container.profiles[profileName];
      if (!entry || typeof entry !== "object" || Array.isArray(entry)) {
        throw new Error(`Invalid profile entry '${profileName}' in ${sourceLabel}`);
      }
      return { ...direct, ...validateEndpointFields(entry, `${sourceLabel}.profiles.${profileName}`) };
    }
  }
  return direct;
}

function inferSkillRoot(baseDir) {
  if (!baseDir) return undefined;
  return path.basename(baseDir) === "scripts" ? path.dirname(baseDir) : baseDir;
}

function normalizeForCompare(targetPath) {
  const resolved = path.resolve(targetPath);
  return process.platform === "win32" ? resolved.toLowerCase() : resolved;
}

function isPathInside(candidatePath, containerPath) {
  const rel = path.relative(normalizeForCompare(containerPath), normalizeForCompare(candidatePath));
  return rel === "" || (!rel.startsWith("..") && !path.isAbsolute(rel));
}

function hasGradleProjectMarker(dirPath) {
  return ["build.gradle.kts", "build.gradle", "settings.gradle.kts", "settings.gradle"]
    .some((name) => fs.existsSync(path.join(dirPath, name)));
}

function detectDisposableBuildSkill(skillRoot) {
  const resolvedRoot = path.resolve(skillRoot);
  const skillsDir = path.dirname(resolvedRoot);
  const buildDir = path.dirname(skillsDir);
  if (path.basename(skillsDir).toLowerCase() !== "skills" || path.basename(buildDir).toLowerCase() !== "build") {
    return null;
  }
  const projectRoot = path.dirname(buildDir);
  const hasProjectRoot = projectRoot !== buildDir && hasGradleProjectMarker(projectRoot);
  const skillName = path.basename(resolvedRoot);
  return {
    skillRoot: resolvedRoot,
    buildDir,
    projectRoot,
    hasProjectRoot,
    persistentRoot: hasProjectRoot ? path.join(projectRoot, ".neurobridge", "skills", skillName) : null,
  };
}

function findDisposableSkillState(skillRoot) {
  const found = [];
  const dotNb = path.join(skillRoot, ".neurobridge");
  if (fs.existsSync(dotNb)) {
    const stat = fs.lstatSync(dotNb);
    if (!stat.isDirectory() || fs.readdirSync(dotNb).length > 0) {
      found.push(".neurobridge");
    }
  }
  const scriptsDir = path.join(skillRoot, "scripts");
  if (fs.existsSync(scriptsDir) && fs.lstatSync(scriptsDir).isDirectory()) {
    for (const entry of fs.readdirSync(scriptsDir)) {
      if (entry.endsWith(".local.json")) {
        found.push(path.join("scripts", entry));
      }
    }
  }
  for (const entry of fs.existsSync(skillRoot) ? fs.readdirSync(skillRoot) : []) {
    if (entry.endsWith(".local.json")) {
      found.push(entry);
    }
  }
  return found;
}

function assertNotDisposableBuildPath(targetDir, label = "state directory") {
  if (!targetDir) return;
  const resolved = path.resolve(targetDir);
  const parts = normalizeForCompare(resolved).split(path.sep).filter(Boolean);
  for (let i = 0; i + 1 < parts.length; i++) {
    if (parts[i] === "build" && parts[i + 1] === "skills") {
      throw new Error(
        `Refusing to write ${label} inside disposable Gradle build output (${resolved}). ` +
        `Copy the skill outside build/ or set an explicit external state directory.`
      );
    }
  }
}

function loadProfileEndpoint(baseDir) {
  if (!baseDir) return {};
  const endpointFile = path.join(baseDir, "endpoint.json");
  const localEndpointFile = path.join(baseDir, "endpoint.local.json");
  const skillRoot = inferSkillRoot(baseDir);
  const disposable = skillRoot ? detectDisposableBuildSkill(skillRoot) : null;
  const localProfileFile = disposable
    ? (disposable.persistentRoot ? path.join(disposable.persistentRoot, "profile.local.json") : undefined)
    : (skillRoot ? path.join(skillRoot, ".neurobridge", "profile.local.json") : undefined);

  const baseObj = readJsonObject(endpointFile);
  const localObj = disposable ? undefined : readJsonObject(localEndpointFile);
  const skillLocalObj = localProfileFile ? readJsonObject(localProfileFile) : undefined;

  const base = baseObj ? validateEndpointFields(baseObj, endpointFile) : {};
  const profileName = skillLocalObj?.profile || localObj?.profile || base.profile;
  const local = localObj ? selectProfileOverride(localObj, profileName, localEndpointFile) : {};
  const skillLocal = skillLocalObj ? selectProfileOverride(skillLocalObj, profileName, localProfileFile) : {};

  return { ...base, ...local, ...skillLocal };
}

function resolveEndpoint(options = {}) {
  const env = options.env ?? process.env;
  const profile = options.baseDir ? loadProfileEndpoint(options.baseDir) : {};

  const envHost = Object.hasOwn(env, "NEUROBRIDGE_HOST") && env.NEUROBRIDGE_HOST !== undefined
    ? parseHost(env.NEUROBRIDGE_HOST, "NEUROBRIDGE_HOST")
    : undefined;
  const envPort = Object.hasOwn(env, "NEUROBRIDGE_PORT") && env.NEUROBRIDGE_PORT !== undefined
    ? parsePort(env.NEUROBRIDGE_PORT, "NEUROBRIDGE_PORT")
    : undefined;

  const explicitHost = options.host !== undefined ? parseHost(options.host, "--host") : undefined;
  const explicitPort = options.port !== undefined ? parsePort(options.port, "--port") : undefined;

  return {
    host: explicitHost ?? envHost ?? profile.host ?? DEFAULT_HOST,
    port: explicitPort ?? envPort ?? profile.port ?? DEFAULT_PORT,
  };
}

function sanitizeProfileKey(name) {
  return String(name).replace(/[^a-zA-Z0-9._-]+/g, "_");
}

function resolveDirRelative(rawDir, anchorDir) {
  return path.isAbsolute(rawDir) ? path.normalize(rawDir) : path.resolve(anchorDir, rawDir);
}

function resolveBenchProfile(options = {}) {
  const skillRoot = path.resolve(options.skillRoot);
  const scriptsDir = path.join(skillRoot, "scripts");
  const endpointFile = path.join(scriptsDir, "endpoint.json");
  const disposable = detectDisposableBuildSkill(skillRoot);

  if (disposable) {
    const existing = findDisposableSkillState(skillRoot);
    if (existing.length) {
      const targetHint = disposable.persistentRoot
        ? `an installed skill directory outside build/ (or move overrides into ${disposable.persistentRoot})`
        : "an installed skill directory outside build/";
      throw new Error(
        `Refusing to run from disposable Gradle build output (${skillRoot}) because existing state/overrides exist (${existing.join(", ")}). ` +
        `Gradle Sync and clean can delete them. Move ${skillRoot} or its state/overrides to ${targetHint} before continuing.`
      );
    }
    if (!disposable.hasProjectRoot) {
      throw new Error(
        `Refusing to run from disposable build output (${skillRoot}) without a verified Gradle project root. ` +
        `Copy ${skillRoot} to an installed skill directory outside build/ before running node nb.`
      );
    }
  }

  const localEndpointFile = path.join(scriptsDir, "endpoint.local.json");
  const localProfileFile = disposable
    ? path.join(disposable.persistentRoot, "profile.local.json")
    : path.join(skillRoot, ".neurobridge", "profile.local.json");
  const localProfileAnchor = disposable ? disposable.persistentRoot : skillRoot;

  const baseObj = readJsonObject(endpointFile);
  if (!baseObj && !options.profileName && options.port === undefined) {
    throw new Error(`Missing client profile in ${endpointFile}`);
  }
  const baseFields = baseObj ? validateEndpointFields(baseObj, endpointFile) : {};
  const profileName = options.profileName !== undefined
    ? String(options.profileName).trim()
    : baseFields.profile;

  if (options.profileName !== undefined && (!profileName || !/^[a-zA-Z0-9._-]+$/.test(profileName))) {
    throw new Error(`Invalid profile name: ${options.profileName}`);
  }

  let templateFields = {};
  if (profileName) {
    const templateFile = path.join(scriptsDir, "profiles", `${profileName}.json`);
    const templateObj = readJsonObject(templateFile);
    if (templateObj) templateFields = validateEndpointFields(templateObj, templateFile);
  }

  const localObj = disposable ? undefined : readJsonObject(localEndpointFile);
  const localFields = localObj ? selectProfileOverride(localObj, profileName, localEndpointFile) : {};

  const skillLocalObj = readJsonObject(localProfileFile);
  const skillLocalFields = skillLocalObj ? selectProfileOverride(skillLocalObj, profileName, localProfileFile) : {};

  if (options.profileName !== undefined && !Object.keys(templateFields).length &&
      !(localObj?.profiles && Object.hasOwn(localObj.profiles, profileName)) &&
      !(skillLocalObj?.profiles && Object.hasOwn(skillLocalObj.profiles, profileName)) &&
      baseFields.profile !== profileName) {
    throw new Error(`Unknown client profile: ${profileName}`);
  }

  // When switching profiles explicitly via --profile, don't let endpoint.json's default port override the template.
  const activeBase = options.profileName !== undefined && baseFields.profile !== profileName
    ? {}
    : baseFields;

  const merged = { ...templateFields, ...activeBase, ...localFields, ...skillLocalFields };
  const host = options.host !== undefined ? parseHost(options.host, "--host") : (merged.host ?? DEFAULT_HOST);
  const port = options.port !== undefined ? parsePort(options.port, "--port") : parsePort(merged.port, "client profile port");
  if (port === undefined) {
    throw new Error("Client profile requires a valid port");
  }

  let stateDir;
  if (skillLocalFields.stateDir) {
    stateDir = resolveDirRelative(skillLocalFields.stateDir, localProfileAnchor);
  } else if (localFields.stateDir) {
    stateDir = resolveDirRelative(localFields.stateDir, scriptsDir);
  } else if (activeBase.stateDir) {
    stateDir = resolveDirRelative(activeBase.stateDir, scriptsDir);
  } else if (templateFields.stateDir) {
    stateDir = resolveDirRelative(templateFields.stateDir, path.join(scriptsDir, "profiles"));
  } else {
    const key = sanitizeProfileKey(profileName || `port-${port}`);
    stateDir = disposable
      ? path.join(disposable.persistentRoot, "state", key)
      : path.join(skillRoot, ".neurobridge", "state", key);
  }

  if (disposable && isPathInside(stateDir, disposable.buildDir)) {
    throw new Error(
      `Refusing to store persistent state (${stateDir}) inside disposable Gradle build output (${disposable.buildDir}). ` +
      `Configure stateDir outside build/ or copy the skill to an installed directory outside build/.`
    );
  }

  return {
    profile: profileName || `port-${port}`,
    host,
    port,
    stateDir,
    delta: merged.delta ?? DEFAULT_DELTA,
  };
}

function parseEndpointCliArgs(argv, allowedFlags = []) {
  const flags = new Set(allowedFlags);
  const foundFlags = {};
  const positional = [];
  let host;
  let port;
  for (let i = 0; i < argv.length; i++) {
    const arg = argv[i];
    if (arg === "--port" || arg === "--host") {
      if (i + 1 >= argv.length) throw new Error(`${arg} requires a value`);
      const value = argv[++i];
      if (arg === "--port") port = parsePort(value, "--port");
      else host = parseHost(value, "--host");
      continue;
    }
    if (arg.startsWith("--")) {
      if (!flags.has(arg)) throw new Error(`Unknown option: ${arg}`);
      foundFlags[arg.slice(2)] = true;
      continue;
    }
    positional.push(arg);
  }
  if (positional.length > 1) {
    throw new Error(`Unexpected extra arguments: ${positional.slice(1).join(" ")}`);
  }
  if (positional.length === 1) {
    const positionalPort = parsePort(positional[0], "port");
    if (port !== undefined && port !== positionalPort) {
      throw new Error("Conflicting positional port and --port option");
    }
    port = positionalPort;
  }
  return { host, port, flags: foundFlags };
}

module.exports = {
  DEFAULT_HOST,
  DEFAULT_PORT,
  DEFAULT_DELTA,
  MIN_PORT,
  MAX_PORT,
  parsePort,
  parseHost,
  resolveEndpoint,
  resolveBenchProfile,
  parseEndpointCliArgs,
  detectDisposableBuildSkill,
  assertNotDisposableBuildPath,
};
