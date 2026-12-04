const crypto = require("crypto");
const fs = require("fs");
const path = require("path");

const VALID_ACTIONS = new Set(["reset", "newseed", "undo", "undo-reset"]);

function readProperty(propertiesPath, key, fallback = "") {
  if (!fs.existsSync(propertiesPath)) return fallback;
  const escapedKey = key.replace(/[.*+?^${}()|[\]\\]/g, "\\$&");
  const match = fs.readFileSync(propertiesPath, "utf8").match(new RegExp(`^${escapedKey}=(.*)$`, "m"));
  return match ? match[1] : fallback;
}

function writeProperty(propertiesPath, key, value) {
  const source = fs.existsSync(propertiesPath) ? fs.readFileSync(propertiesPath, "utf8") : "";
  const lines = source.split(/\r?\n/);
  const escapedKey = key.replace(/[.*+?^${}()|[\]\\]/g, "\\$&");
  const expression = new RegExp(`^${escapedKey}=`);
  const index = lines.findIndex(line => expression.test(line));
  if (index === -1) lines.push(`${key}=${value}`);
  else lines[index] = `${key}=${value}`;
  fs.writeFileSync(propertiesPath, lines.join("\n"));
}

function worldNames(levelName) {
  if (!levelName || levelName === "." || levelName === ".." ||
      path.basename(levelName) !== levelName || /[\\/]/.test(levelName)) {
    throw new Error(`Unsafe level-name in server.properties: ${levelName}`);
  }
  return [levelName, `${levelName}_nether`, `${levelName}_the_end`];
}

function listSnapshots(backupRoot) {
  if (!fs.existsSync(backupRoot)) return [];
  return fs.readdirSync(backupRoot, { withFileTypes: true })
    .filter(entry => entry.isDirectory() && !entry.name.startsWith("."))
    .map(entry => {
      const directory = path.join(backupRoot, entry.name);
      try {
        return { directory, metadata: JSON.parse(fs.readFileSync(path.join(directory, "metadata.json"), "utf8")) };
      } catch {
        return null;
      }
    })
    .filter(Boolean)
    .sort((a, b) => b.metadata.createdAt - a.metadata.createdAt);
}

function createSnapshot(backendDirectory, backupRoot, action) {
  const propertiesPath = path.join(backendDirectory, "server.properties");
  const levelName = readProperty(propertiesPath, "level-name", "world");
  const names = worldNames(levelName);
  const createdAt = Date.now();
  const id = `${new Date(createdAt).toISOString().replace(/:/g, "").replace(/\.(\d{3})Z$/, "-$1Z")}-${action}-${crypto.randomBytes(3).toString("hex")}`;
  const temporaryDirectory = path.join(backupRoot, `.${id}.tmp`);
  const snapshotDirectory = path.join(backupRoot, id);
  fs.mkdirSync(path.join(temporaryDirectory, "worlds"), { recursive: true });

  try {
    const savedWorlds = [];
    for (const name of names) {
      const source = path.join(backendDirectory, name);
      if (!fs.existsSync(source)) continue;
      fs.cpSync(source, path.join(temporaryDirectory, "worlds", name), { recursive: true, errorOnExist: true });
      savedWorlds.push(name);
    }
    const metadata = {
      action,
      createdAt,
      levelName,
      seed: readProperty(propertiesPath, "level-seed", ""),
      worldDirs: savedWorlds
    };
    fs.writeFileSync(path.join(temporaryDirectory, "metadata.json"), JSON.stringify(metadata, null, 2));
    fs.mkdirSync(backupRoot, { recursive: true });
    fs.renameSync(temporaryDirectory, snapshotDirectory);
    return { directory: snapshotDirectory, metadata };
  } catch (error) {
    fs.rmSync(temporaryDirectory, { recursive: true, force: true });
    throw error;
  }
}

function restoreSnapshot(backendDirectory, snapshot) {
  const propertiesPath = path.join(backendDirectory, "server.properties");
  const currentLevelName = readProperty(propertiesPath, "level-name", "world");
  const namesToReplace = new Set([
    ...worldNames(currentLevelName),
    ...worldNames(snapshot.metadata.levelName)
  ]);
  for (const name of namesToReplace) {
    fs.rmSync(path.join(backendDirectory, name), { recursive: true, force: true });
  }
  for (const name of snapshot.metadata.worldDirs) {
    const savedWorld = path.join(snapshot.directory, "worlds", name);
    if (fs.existsSync(savedWorld)) {
      fs.cpSync(savedWorld, path.join(backendDirectory, name), { recursive: true, errorOnExist: true });
    }
  }
  writeProperty(propertiesPath, "level-name", snapshot.metadata.levelName);
  writeProperty(propertiesPath, "level-seed", snapshot.metadata.seed);
}

function markSnapshot(snapshot, state) {
  snapshot.metadata.state = state;
  fs.writeFileSync(path.join(snapshot.directory, "metadata.json"), JSON.stringify(snapshot.metadata, null, 2));
}

function createFreshWorld(backendDirectory, backupRoot, action, log) {
  const snapshot = createSnapshot(backendDirectory, backupRoot, action);
  const names = worldNames(snapshot.metadata.levelName);
  try {
    for (const name of names) fs.rmSync(path.join(backendDirectory, name), { recursive: true, force: true });
    if (action === "newseed") {
      writeProperty(path.join(backendDirectory, "server.properties"), "level-seed",
        crypto.randomBytes(8).readBigInt64BE().toString());
    }
    log(`${action === "reset" ? "World reset" : "New seed selected"}; recovery snapshot: ${path.basename(snapshot.directory)}.`);
  } catch (error) {
    try {
      restoreSnapshot(backendDirectory, snapshot);
      markSnapshot(snapshot, "failed");
    } catch (restoreError) {
      throw new Error(`World operation failed (${error.message}) and recovery failed (${restoreError.message}).`);
    }
    throw error;
  }
}

function undoWorld(backendDirectory, backupRoot, resetOnly, log) {
  const target = listSnapshots(backupRoot).find(({ metadata }) =>
    (!metadata.state || metadata.state === "active") &&
    (metadata.action === "reset" || metadata.action === "newseed") &&
    (!resetOnly || metadata.action === "reset"));
  if (!target) throw new Error(resetOnly ? "No reset snapshot is available to restore." : "No reset or seed change is available to undo.");

  const safetySnapshot = createSnapshot(backendDirectory, backupRoot, "safety");
  try {
    restoreSnapshot(backendDirectory, target);
  } catch (error) {
    try {
      restoreSnapshot(backendDirectory, safetySnapshot);
      fs.rmSync(safetySnapshot.directory, { recursive: true, force: true });
    } catch (restoreError) {
      throw new Error(`Undo failed (${error.message}) and current-state recovery failed (${restoreError.message}).`);
    }
    throw error;
  }

  markSnapshot(target, "undone");
  for (const snapshot of listSnapshots(backupRoot)) {
    if (snapshot.metadata.createdAt > target.metadata.createdAt &&
        (!snapshot.metadata.state || snapshot.metadata.state === "active")) {
      markSnapshot(snapshot, "superseded");
    }
  }
  fs.rmSync(safetySnapshot.directory, { recursive: true, force: true });
  log(`Restored saved world from ${path.basename(target.directory)}.`);
}

function executeWorldAction(backendDirectory, action, log = console.log) {
  if (!VALID_ACTIONS.has(action)) throw new Error(`Unsupported world operation: ${action}`);
  const backupRoot = path.join(backendDirectory, "backups", "admin-world");
  if (action === "undo" || action === "undo-reset") {
    undoWorld(backendDirectory, backupRoot, action === "undo-reset", log);
  } else {
    createFreshWorld(backendDirectory, backupRoot, action, log);
  }
}

module.exports = { executeWorldAction };
