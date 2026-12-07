const fs = require("fs");
const path = require("path");
const { spawnSync } = require("child_process");
const { ROOT, BACKEND } = require("./common");

function sourceFiles(directory) {
  const files = [];
  for (const entry of fs.readdirSync(directory, { withFileTypes: true })) {
    const file = path.join(directory, entry.name);
    if (entry.isDirectory()) files.push(...sourceFiles(file));
    else if (entry.isFile()) files.push(file);
  }
  return files;
}

const installedJar = path.join(BACKEND, "plugins", "EaglerEnhancements.jar");
const sources = [
  ...sourceFiles(path.join(ROOT, "src", "main")),
  path.join(ROOT, "pom.xml")
];
const jarMtime = fs.existsSync(installedJar) ? fs.statSync(installedJar).mtimeMs : 0;
const newestSourceMtime = Math.max(...sources.map(file => fs.statSync(file).mtimeMs));

if (jarMtime >= newestSourceMtime) {
  console.log("EaglerEnhancements is up to date; skipping plugin build.");
  process.exit(0);
}

console.log("EaglerEnhancements sources changed; rebuilding plugin.");
const result = spawnSync("npm", ["run", "build:plugin"], { cwd: ROOT, stdio: "inherit" });
if (result.error) throw result.error;
if (result.status !== 0) process.exit(result.status || 1);
