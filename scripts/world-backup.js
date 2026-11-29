const fs = require("fs");
const path = require("path");

const BACKUP_PREFIX = "world-";
const BACKUP_PATTERN = /^world-\d{4}-\d{2}-\d{2}T\d{6}-\d{3}Z$/;
const MAX_BACKUPS = 3;

function listBackups(backupRoot) {
  if (!fs.existsSync(backupRoot)) return [];
  return fs.readdirSync(backupRoot, { withFileTypes: true })
    .filter(entry => entry.isDirectory() && BACKUP_PATTERN.test(entry.name))
    .map(entry => path.join(backupRoot, entry.name))
    .sort()
    .reverse();
}

function restoreWorldIfMissing(worldDirectory, backupRoot, log = console.log) {
  if (fs.existsSync(worldDirectory)) return false;
  const [latestBackup] = listBackups(backupRoot);
  if (!latestBackup) return false;

  fs.cpSync(latestBackup, worldDirectory, {
    recursive: true,
    filter: source => path.basename(source) !== "session.lock"
  });
  log(`Restored missing world from ${path.basename(latestBackup)}.`);
  return true;
}

function backupWorld(worldDirectory, backupRoot, log = console.log) {
  if (!fs.existsSync(path.join(worldDirectory, "level.dat"))) {
    log("World backup skipped: no saved world level.dat exists.");
    return null;
  }

  fs.mkdirSync(backupRoot, { recursive: true });
  const timestamp = new Date().toISOString().replace(/:/g, "").replace(/\.(\d{3})Z$/, "-$1Z");
  const backupName = `${BACKUP_PREFIX}${timestamp}`;
  const temporaryDirectory = path.join(backupRoot, `.${backupName}.tmp`);
  const backupDirectory = path.join(backupRoot, backupName);

  fs.cpSync(worldDirectory, temporaryDirectory, {
    recursive: true,
    filter: source => path.basename(source) !== "session.lock"
  });
  fs.renameSync(temporaryDirectory, backupDirectory);

  for (const oldBackup of listBackups(backupRoot).slice(MAX_BACKUPS)) {
    fs.rmSync(oldBackup, { recursive: true, force: true });
  }

  log(`World snapshot saved to ${path.relative(path.dirname(backupRoot), backupDirectory)}.`);
  return backupDirectory;
}

module.exports = { backupWorld, restoreWorldIfMissing };
