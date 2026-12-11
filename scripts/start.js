const fs = require("fs");
const path = require("path");
const os = require("os");
const readline = require("readline/promises");
const { stdin, stdout } = require("process");
const { spawn, spawnSync } = require("child_process");
const {
  ROOT, PROXY, BACKEND, readConfig, saveConfig, ensureDirs, checkJava25,
  patchClient, writeServerProperties, patchVelocityToml, ensureVelocityToml, patchEaglerConfigs,
  patchPaperVelocity, patchViaVersionConfig, walkFiles, portInUse
} = require("./common");
const { createClientServer } = require("./client-server");
const { backupWorld, restoreWorldIfMissing } = require("./world-backup");
const { executeWorldAction } = require("./admin-world-control");

function prefixLines(stream, prefix) {
  let pending = "";
  stream.setEncoding("utf8");
  stream.on("data", chunk => {
    pending += chunk;
    const lines = pending.split(/\r?\n/);
    pending = lines.pop();
    for (const line of lines) if (line.length) console.log(`${prefix}${line}`);
  });
  stream.on("end", () => { if (pending.length) console.log(`${prefix}${pending}`); });
}

function lanIps() {
  const out = [];
  for (const list of Object.values(os.networkInterfaces())) for (const a of list || []) {
    if (a.family === "IPv4" && !a.internal) out.push(a.address);
  }
  return out;
}

async function acceptEula(cfg) {
  if (cfg.acceptMinecraftEula) {
    fs.writeFileSync(path.join(BACKEND, "eula.txt"), "eula=true\n");
    return cfg;
  }
  console.log("\nMinecraft EULA acceptance is required before Paper can start:");
  console.log("https://aka.ms/MinecraftEULA\n");
  if (!stdin.isTTY) throw new Error("Set acceptMinecraftEula to true in config.json after reviewing the Minecraft EULA.");
  const rl = readline.createInterface({ input: stdin, output: stdout });
  const answer = (await rl.question("Do you accept the Minecraft EULA? Type YES to continue: ")).trim();
  rl.close();
  if (answer !== "YES") throw new Error("EULA not accepted. Server startup cancelled.");
  cfg.acceptMinecraftEula = true;
  saveConfig(cfg);
  fs.writeFileSync(path.join(BACKEND, "eula.txt"), "eula=true\n");
  return cfg;
}

function binariesPresent() {
  return fs.existsSync(path.join(BACKEND, "paper.jar")) &&
    fs.existsSync(path.join(PROXY, "velocity.jar")) &&
    fs.existsSync(path.join(PROXY, "plugins", "EaglerXServer.jar"));
}

function runSetupSync() {
  console.log("Required server binaries are missing. Running setup...");
  const r = spawnSync(process.execPath, [path.join(ROOT, "scripts", "install.js")], { cwd: ROOT, stdio: "inherit" });
  if (r.status !== 0) throw new Error("Automatic setup failed. Run `npm run setup` and retry.");
}

function buildPlugins() {
  const script = path.join(ROOT, "scripts", "build-plugin-if-needed.js");
  const result = spawnSync(process.execPath, [script, "--required"], {
    cwd: ROOT,
    stdio: "inherit"
  });
  if (result.error) throw result.error;
  if (result.status !== 0) throw new Error("One or more server plugins failed to build.");
}

function findListenerCfg() {
  // Recent EaglerXServer releases use TOML; older releases used CFG.
  return walkFiles(path.join(PROXY, "plugins"), "listeners.toml")[0] ||
    walkFiles(path.join(PROXY, "plugins"), "listeners.cfg")[0] || null;
}

async function bootstrapVelocityIfNeeded(cfg, javaExecutable) {
  const velocityToml = path.join(PROXY, "velocity.toml");
  const viaConfig = path.join(PROXY, "plugins", "viaversion", "config.yml");
  if (fs.existsSync(velocityToml) && findListenerCfg() && fs.existsSync(viaConfig)) {
    patchVelocityToml(cfg);
    patchEaglerConfigs(cfg);
    patchViaVersionConfig(cfg);
    patchPaperVelocity();
    return;
  }

  // Seed/patch Velocity before the bootstrap process starts. This prevents Velocity
  // from ever touching its default port 25565 during first-run config generation.
  ensureVelocityToml(cfg);
  patchVelocityToml(cfg);

  console.log(`\n[first run] generating EaglerXServer configuration on port ${cfg.eaglerPort}...`);
  const child = spawn(javaExecutable, ["-Xms256M", "-Xmx512M", "-jar", "velocity.jar"], {
    cwd: PROXY,
    stdio: ["pipe", "pipe", "pipe"]
  });
  prefixLines(child.stdout, "[velocity-setup] ");
  prefixLines(child.stderr, "[velocity-setup] ");

  const deadline = Date.now() + 45000;
  while (Date.now() < deadline) {
    if (fs.existsSync(velocityToml) && findListenerCfg() && fs.existsSync(viaConfig)) break;
    if (child.exitCode !== null) break;
    await new Promise(r => setTimeout(r, 500));
  }

  if (child.exitCode === null) {
    try { child.stdin.write("shutdown\n"); } catch (_) {}
    await Promise.race([
      new Promise(r => child.once("exit", r)),
      new Promise(r => setTimeout(r, 6000))
    ]);
    if (child.exitCode === null) child.kill("SIGTERM");
  }

  if (!fs.existsSync(velocityToml)) throw new Error("Velocity did not generate velocity.toml during first-run setup.");
  if (!findListenerCfg()) throw new Error("EaglerXServer did not generate its listener config. Check the Velocity setup log above.");
  if (!fs.existsSync(viaConfig)) throw new Error("ViaVersion did not generate plugins/viaversion/config.yml. Check the Velocity setup log above.");
  patchVelocityToml(cfg);
  patchEaglerConfigs(cfg);
  patchViaVersionConfig(cfg);
  patchPaperVelocity();
  console.log("[first run] configuration generated and patched.");
}

async function waitForPort(port, timeoutMs = 120000, child = null) {
  const end = Date.now() + timeoutMs;
  while (Date.now() < end) {
    if (child && child.exitCode !== null) return false;
    if (await portInUse(port)) return true;
    await new Promise(r => setTimeout(r, 500));
  }
  return false;
}

async function stopStartupChildren(children) {
  for (const process of children) {
    if (process.child.exitCode === null) {
      try { process.child.stdin.write(process.stop); } catch (_) {}
    }
  }
  const exits = children.map(({ child }) => child.exitCode !== null
    ? Promise.resolve()
    : new Promise(resolve => child.once("exit", resolve)));
  await Promise.race([Promise.all(exits), new Promise(resolve => setTimeout(resolve, 12000))]);
  for (const process of children) {
    if (process.child.exitCode === null) process.child.kill("SIGTERM");
  }
  await Promise.race([Promise.all(exits), new Promise(resolve => setTimeout(resolve, 3000))]);
}

async function bootstrapPaperIfNeeded(cfg, javaExecutable) {
  const paperGlobal = path.join(BACKEND, "config", "paper-global.yml");
  const paperApi = path.join(
    BACKEND, "libraries", "io", "papermc", "paper", "paper-api",
    "26.2.build.135-stable", "paper-api-26.2.build.135-stable.jar"
  );
  if (fs.existsSync(paperGlobal) && fs.existsSync(paperApi)) return;

  console.log("\n[first run] preparing Paper configuration and plugin build dependencies...");
  const paper = spawn(javaExecutable, [`-Xms${cfg.paperMemoryMin}`, `-Xmx${cfg.paperMemoryMax}`, "-jar", "paper.jar", "--nogui"], {
    cwd: BACKEND, stdio: ["pipe", "pipe", "pipe"]
  });
  prefixLines(paper.stdout, "[paper-setup] ");
  prefixLines(paper.stderr, "[paper-setup] ");
  let startupDone = false;
  paper.stdout.on("data", chunk => {
    if (/\bDone\s+\([^\n]*\)!/.test(String(chunk))) startupDone = true;
  });

  // First boot may need extra time on low-cost ARM instances while Paper
  // generates world data and initializes its registries.
  const deadline = Date.now() + 300000;
  while (Date.now() < deadline && (!fs.existsSync(paperGlobal) || !startupDone) && paper.exitCode === null) {
    await new Promise(r => setTimeout(r, 500));
  }

  if (paper.exitCode !== null && (!fs.existsSync(paperGlobal) || !startupDone)) {
    throw new Error(`Paper exited during first-run configuration generation (code ${paper.exitCode}).`);
  }
  if (!fs.existsSync(paperGlobal) || !startupDone) {
    paper.kill("SIGTERM");
    throw new Error("Paper did not finish first-run configuration generation within 300 seconds.");
  }

  try { paper.stdin.write("stop\n"); } catch (_) {}
  await Promise.race([
    new Promise(resolve => paper.once("exit", resolve)),
    new Promise(resolve => setTimeout(resolve, 6000))
  ]);
  if (paper.exitCode === null) paper.kill("SIGTERM");
}

(async () => {
  ensureDirs();
  const javaExecutable = checkJava25();
  if (!binariesPresent()) runSetupSync();
  let cfg = readConfig();
  cfg = await acceptEula(cfg);
  patchClient(cfg);
  writeServerProperties(cfg);
  patchPaperVelocity();

  for (const [label, port] of [["client", cfg.clientPort], ["Eagler/Velocity", cfg.eaglerPort], ["Paper backend", cfg.backendPort]]) {
    if (await portInUse(port)) throw new Error(`${label} port ${port} is already in use. Stop the other program or change config.json.`);
  }

  const actionRequest = path.join(BACKEND, "plugins", "EaglerEnhancements", "admin-action.json");
  if (fs.existsSync(actionRequest)) {
    fs.rmSync(actionRequest);
    console.log("[admin] discarded a stale server operation request from a previous run.");
  }

  const worldDirectory = path.join(BACKEND, "world");
  const worldBackupDirectory = path.join(BACKEND, "backups", "world");
  restoreWorldIfMissing(worldDirectory, worldBackupDirectory);
  backupWorld(worldDirectory, worldBackupDirectory);

  await bootstrapPaperIfNeeded(cfg, javaExecutable);
  buildPlugins();
  await bootstrapVelocityIfNeeded(cfg, javaExecutable);
  patchVelocityToml(cfg);
  patchEaglerConfigs(cfg);
  patchViaVersionConfig(cfg);
  if (!patchPaperVelocity()) throw new Error("Paper config/paper-global.yml is missing. Start Paper once or re-extract this full ZIP.");

  const clientServer = await createClientServer(cfg.clientPort);
  const children = [];

  console.log("\nstarting Paper 26.2...");
  const paper = spawn(javaExecutable, [`-Xms${cfg.paperMemoryMin}`, `-Xmx${cfg.paperMemoryMax}`, "-jar", "paper.jar", "--nogui"], {
    cwd: BACKEND, stdio: ["pipe", "pipe", "pipe"]
  });
  children.push({ child: paper, stop: "stop\n", name: "paper" });
  prefixLines(paper.stdout, "[paper] ");
  prefixLines(paper.stderr, "[paper] ");

  console.log("starting Velocity + EaglerXServer + ViaVersion + ViaBackwards...");
  const velocity = spawn(javaExecutable, [`-Xms${cfg.velocityMemoryMin}`, `-Xmx${cfg.velocityMemoryMax}`, "-jar", "velocity.jar"], {
    cwd: PROXY, stdio: ["pipe", "pipe", "pipe"]
  });
  children.push({ child: velocity, stop: "shutdown\n", name: "velocity" });
  prefixLines(velocity.stdout, "[velocity] ");
  prefixLines(velocity.stderr, "[velocity] ");

  const [paperReady, velocityReady] = await Promise.all([
    waitForPort(cfg.backendPort, 120000, paper),
    waitForPort(cfg.eaglerPort, 60000, velocity)
  ]);
  if (!paperReady || !velocityReady) {
    await stopStartupChildren(children);
    throw new Error(!paperReady
      ? `Paper did not open port ${cfg.backendPort} within 120 seconds.`
      : `Velocity/EaglerXServer did not open port ${cfg.eaglerPort}. Check the logs above.`);
  }

  console.log("\nREADY");
  console.log(`Client: http://localhost:${cfg.clientPort}`);
  console.log(`Eagler: ws://localhost:${cfg.eaglerPort}/`);
  console.log(`Paper:  127.0.0.1:${cfg.backendPort} (internal)`);
  for (const ip of lanIps()) {
    console.log(`LAN client: http://${ip}:${cfg.clientPort}`);
    console.log(`LAN Eagler: ws://${ip}:${cfg.eaglerPort}/`);
  }
  console.log("\nThe server is already added to the Multiplayer screen.");
  console.log("Press Ctrl+C to stop everything cleanly.\n");

  let stopping = false;
  let actionPoll;
  async function stopAll(action = "stop") {
    if (stopping) return;
    stopping = true;
    if (actionPoll) clearInterval(actionPoll);
    console.log(`\n${action === "stop" ? "stopping..." : "saving and stopping for " + action + "..."}`);
    const clientClosed = new Promise(resolve => clientServer.close(resolve));
    const paperProcess = children.find(p => p.name === "paper");
    if (paperProcess && paperProcess.child.exitCode === null) {
      try { paperProcess.child.stdin.write("save-all flush\n"); } catch (_) {}
    }
    for (const p of children.slice().reverse()) {
      if (p.child.exitCode === null) {
        try { p.child.stdin.write(p.stop); } catch (_) {}
      }
    }
    const childrenClosed = Promise.all(children.map(({ child }) => child.exitCode !== null
      ? Promise.resolve()
      : new Promise(resolve => child.once("exit", resolve))));
    await Promise.race([childrenClosed, new Promise(resolve => setTimeout(resolve, 15000))]);
    for (const p of children) if (p.child.exitCode === null) p.child.kill("SIGTERM");
    await Promise.race([childrenClosed, new Promise(resolve => setTimeout(resolve, 3000))]);
    await Promise.race([clientClosed, new Promise(resolve => setTimeout(resolve, 3000))]);

    if (action !== "stop") {
      try {
        if (["reset", "newseed", "undo", "undo-reset"].includes(action)) {
          executeWorldAction(BACKEND, action);
        }
        const nextServer = spawn(process.execPath, [path.join(ROOT, "scripts", "start.js")], {
          cwd: ROOT,
          detached: true,
          stdio: "inherit"
        });
        nextServer.unref();
        console.log(`Server process started for ${action}.`);
      } catch (error) {
        console.error(`Server operation ${action} failed: ${error.message}`);
        const recoveryServer = spawn(process.execPath, [path.join(ROOT, "scripts", "start.js")], {
          cwd: ROOT,
          detached: true,
          stdio: "inherit"
        });
        recoveryServer.unref();
      }
    }
    process.exit(0);
  }
  process.on("SIGINT", stopAll);
  process.on("SIGTERM", stopAll);
  process.on("SIGHUP", stopAll);

  actionPoll = setInterval(() => {
    if (stopping || !fs.existsSync(actionRequest)) return;
    try {
      const { action } = JSON.parse(fs.readFileSync(actionRequest, "utf8"));
      fs.unlinkSync(actionRequest);
      if (!["restart", "stop", "reset", "undo", "undo-reset", "newseed"].includes(action)) {
        console.error(`[admin] ignored unknown action: ${action}`);
        return;
      }
      stopAll(action);
    } catch (error) {
      console.error(`[admin] could not process server action: ${error.message}`);
    }
  }, 500);

  paper.on("exit", code => {
    if (!stopping) {
      console.error(`[paper] exited with code ${code}`);
      stopAll();
    }
  });
  velocity.on("exit", code => {
    if (!stopping) {
      console.error(`[velocity] exited with code ${code}`);
      stopAll();
    }
  });
})().catch(err => {
  console.error("\nSTARTUP FAILED\n");
  console.error(err && err.message ? err.message : err);
  console.error("\nRun `npm run doctor` for checks.");
  process.exit(1);
});
