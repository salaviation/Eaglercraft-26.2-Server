const fs = require("fs");
const path = require("path");
const { spawnSync } = require("child_process");
const { ROOT, BACKEND } = require("./common");

const plugins = {
  enhancements: {
    pom: "pom.xml",
    artifact: "target/eagler-enhancements-1.0.0.jar",
    installed: "EaglerEnhancements.jar"
  },
  elytra: {
    pom: "optional-plugins/elytra-chestplate/pom.xml",
    artifact: "optional-plugins/elytra-chestplate/build-output/elytra-chestplate-1.0.0.jar",
    installed: "ElytraChestplate.jar"
  },
  uncrafting: {
    pom: "optional-plugins/uncrafting-table/pom.xml",
    artifact: "optional-plugins/uncrafting-table/build-output/uncrafting-table-1.0.0.jar",
    installed: "UncraftingTable.jar"
  }
};

const plugin = plugins[process.argv[2]];
if (!plugin) throw new Error("Specify one of: enhancements, elytra, uncrafting.");

const maven = process.platform === "win32" ? "mvn.cmd" : "mvn";
const args = ["-q"];
if (plugin.pom !== "pom.xml") args.push("-f", plugin.pom);
args.push("package");

const result = spawnSync(maven, args, {
  cwd: ROOT,
  stdio: "inherit",
  shell: process.platform === "win32"
});
if (result.error) throw result.error;
if (result.status !== 0) process.exit(result.status || 1);

const artifact = path.join(ROOT, plugin.artifact);
if (!fs.existsSync(artifact)) throw new Error(`Build did not create ${plugin.artifact}.`);
const installed = path.join(BACKEND, "plugins", plugin.installed);
fs.mkdirSync(path.dirname(installed), { recursive: true });
fs.copyFileSync(artifact, installed);
console.log(`Installed ${path.relative(ROOT, installed)}.`);
