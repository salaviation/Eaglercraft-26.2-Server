const fs = require("fs");
const path = require("path");
const crypto = require("crypto");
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

function fingerprint(paths) {
  const digest = crypto.createHash("sha256");
  for (const file of paths.sort()) {
    digest.update(path.relative(ROOT, file).replace(/\\/g, "/"));
    digest.update("\0");
    digest.update(fs.readFileSync(file));
    digest.update("\0");
  }
  return digest.digest("hex");
}

const plugins = [
  {
    name: "EaglerEnhancements",
    id: "enhancements",
    output: path.join(BACKEND, "plugins", "EaglerEnhancements.jar"),
    source: [path.join(ROOT, "pom.xml"), ...sourceFiles(path.join(ROOT, "src", "main"))],
  },
  {
    name: "ElytraChestplate",
    id: "elytra",
    output: path.join(BACKEND, "plugins", "ElytraChestplate.jar"),
    source: [
      path.join(ROOT, "optional-plugins", "elytra-chestplate", "pom.xml"),
      ...sourceFiles(path.join(ROOT, "optional-plugins", "elytra-chestplate", "src", "main"))
    ],
  },
  {
    name: "UncraftingTable",
    id: "uncrafting",
    output: path.join(BACKEND, "plugins", "UncraftingTable.jar"),
    source: [
      path.join(ROOT, "optional-plugins", "uncrafting-table", "pom.xml"),
      ...sourceFiles(path.join(ROOT, "optional-plugins", "uncrafting-table", "src", "main"))
    ],
  }
];

const paperApi = path.join(
  BACKEND, "libraries", "io", "papermc", "paper", "paper-api",
  "26.2.build.135-stable", "paper-api-26.2.build.135-stable.jar"
);
if (!fs.existsSync(paperApi)) {
  if (process.argv.includes("--required")) {
    throw new Error("Paper API is still missing after Paper setup; cannot build the server plugins.");
  }
  console.log("Paper API is not installed yet; plugin builds will run after Paper's first setup.");
  process.exit(0);
}

const buildStateFile = path.join(BACKEND, "cache", "plugin-build-hashes.json");
let previousHashes = {};
try {
  previousHashes = JSON.parse(fs.readFileSync(buildStateFile, "utf8"));
} catch (error) {
  if (error.code !== "ENOENT" && !(error instanceof SyntaxError)) throw error;
}

let changed = false;
for (const plugin of plugins) {
  const sourceHash = fingerprint(plugin.source);
  if (fs.existsSync(plugin.output) && previousHashes[plugin.name] === sourceHash) {
    console.log(`${plugin.name} is up to date; skipping build.`);
    continue;
  }

  console.log(`${plugin.name} is missing or its source changed; building from repository source.`);
  const result = spawnSync(process.execPath, [
    path.join(ROOT, "scripts", "build-server-plugin.js"),
    plugin.id
  ], { cwd: ROOT, stdio: "inherit" });
  if (result.error) throw result.error;
  if (result.status !== 0) process.exit(result.status || 1);
  if (!fs.existsSync(plugin.output)) {
    throw new Error(`${plugin.name} build completed without producing ${path.relative(ROOT, plugin.output)}.`);
  }
  previousHashes[plugin.name] = sourceHash;
  changed = true;
}

if (changed || !fs.existsSync(buildStateFile)) {
  fs.mkdirSync(path.dirname(buildStateFile), { recursive: true });
  fs.writeFileSync(buildStateFile, JSON.stringify(previousHashes, null, 2) + "\n");
}
