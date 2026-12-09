package nuper.eagler;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import io.papermc.paper.event.entity.EntityMoveEvent;
import io.papermc.paper.event.player.AsyncChatEvent;
import org.bouncycastle.crypto.params.Argon2Parameters;
import org.bouncycastle.crypto.generators.Argon2BytesGenerator;
import org.bukkit.Bukkit;
import org.bukkit.Location;
import org.bukkit.Material;
import org.bukkit.World;
import org.bukkit.attribute.Attribute;
import org.bukkit.attribute.AttributeInstance;
import org.bukkit.block.Block;
import org.bukkit.block.BlockFace;
import org.bukkit.configuration.ConfigurationSection;
import org.bukkit.configuration.file.YamlConfiguration;
import org.bukkit.block.data.Bisected;
import org.bukkit.block.data.Openable;
import org.bukkit.block.data.type.Door;
import org.bukkit.block.data.type.TrapDoor;
import org.bukkit.entity.Entity;
import org.bukkit.entity.Monster;
import org.bukkit.entity.Player;
import org.bukkit.entity.Projectile;
import org.bukkit.event.block.Action;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.Listener;
import org.bukkit.event.block.*;
import org.bukkit.event.entity.PlayerDeathEvent;
import org.bukkit.event.entity.*;
import org.bukkit.event.inventory.InventoryOpenEvent;
import org.bukkit.event.player.*;
import org.bukkit.enchantments.Enchantment;
import org.bukkit.inventory.ItemStack;
import org.bukkit.inventory.RecipeChoice;
import org.bukkit.inventory.ShapedRecipe;
import org.bukkit.inventory.EquipmentSlot;
import org.bukkit.inventory.ItemFlag;
import org.bukkit.inventory.meta.ItemMeta;
import org.bukkit.NamespacedKey;
import org.bukkit.plugin.java.JavaPlugin;
import org.bukkit.persistence.PersistentDataType;
import org.bukkit.projectiles.ProjectileSource;
import org.bukkit.scheduler.BukkitTask;
import net.kyori.adventure.bossbar.BossBar;
import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.TextComponent;
import net.kyori.adventure.text.format.NamedTextColor;
import net.kyori.adventure.title.Title;

import java.io.File;
import java.io.Reader;
import java.io.Writer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.StandardOpenOption;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.time.Duration;
import java.util.*;

public final class EaglerEnhancementsPlugin extends JavaPlugin implements Listener {
    private static final Gson GSON = new GsonBuilder().setPrettyPrinting().create();
    private static final double LOGIN_X = 0.5;
    private static final double LOGIN_Y = 200.0;
    private static final double LOGIN_Z = 0.5;
    private final Set<UUID> unauthenticated = Collections.synchronizedSet(new HashSet<>());
    private final Set<UUID> verifiedDuringLogin = Collections.synchronizedSet(new HashSet<>());
    private final Set<UUID> sanctuaryInside = Collections.synchronizedSet(new HashSet<>());
    private final Map<UUID, AccountData> accounts = new HashMap<>();
    private final Map<UUID, BossBar> hudBars = new HashMap<>();
    private final List<Sanctuary> sanctuaries = new ArrayList<>();
    private final Map<BlockRef, PasswordHash> doorLocks = new HashMap<>();
    private final Map<UUID, PendingDoorInput> pendingDoorInputs = new java.util.concurrent.ConcurrentHashMap<>();
    private final SecureRandom random = new SecureRandom();
    private File accountDirectory;
    private NamespacedKey customItemKey;
    private NamespacedKey extraHeartsKey;
    private boolean authEnabled = true;
    private boolean spawnSanctuaryEnabled = true;
    private int defaultSanctuaryRadius = 11;
    private BukkitTask periodTask;

    @Override
    public void onEnable() {
        saveDefaultConfig();
        accountDirectory = new File(getDataFolder(), "accounts");
        accountDirectory.mkdirs();
        customItemKey = new NamespacedKey(this, "custom_item");
        extraHeartsKey = new NamespacedKey(this, "extra_hearts");
        loadState();
        loadDoorLocks();
        ensureLoginPlatform();
        registerCustomRecipes();

        Bukkit.getPluginManager().registerEvents(this, this);
        registerCommands();

        periodTask = Bukkit.getScheduler().runTaskTimer(this, this::periodicTick, 20L, 10L);
        getLogger().info("EaglerEnhancements enabled. Authentication is " +
            (authEnabled ? "ENABLED" : "DISABLED") +
            "; default spawn sanctuary is " + (spawnSanctuaryEnabled ? "ENABLED" : "DISABLED") + ".");
    }

    @Override
    public void onDisable() {
        if (periodTask != null) periodTask.cancel();
        saveState();
        Bukkit.removeRecipe(new NamespacedKey(this, "shard_of_life"));
        Bukkit.removeRecipe(new NamespacedKey(this, "heart_of_undying"));
        saveDoorLocks();
        for (Player player : Bukkit.getOnlinePlayers()) {
            unauthenticated.remove(player.getUniqueId());
            player.sendActionBar(Component.empty());
            BossBar hudBar = hudBars.get(player.getUniqueId());
            if (hudBar != null) player.hideBossBar(hudBar);
        }
        hudBars.clear();
    }

    private void registerCommands() {
        Objects.requireNonNull(getCommand("auth")).setExecutor(this::authCommand);
        Objects.requireNonNull(getCommand("register")).setExecutor(this::registerCommand);
        Objects.requireNonNull(getCommand("login")).setExecutor(this::loginCommand);
        Objects.requireNonNull(getCommand("changepassword")).setExecutor(this::changePasswordCommand);
        Objects.requireNonNull(getCommand("spawnprotect")).setExecutor(this::spawnProtectCommand);
        Objects.requireNonNull(getCommand("sanctuary")).setExecutor(this::sanctuaryCommand);
        Objects.requireNonNull(getCommand("removesanctuary")).setExecutor(this::removeSanctuaryCommand);
        Objects.requireNonNull(getCommand("lock")).setExecutor(this::lockCommand);
        Objects.requireNonNull(getCommand("unlock")).setExecutor(this::unlockCommand);
        for (String command : List.of("restart", "stop", "reset", "undoreset", "newseed", "undo")) {
            Objects.requireNonNull(getCommand(command)).setExecutor(this::adminWorldCommand);
        }
    }

    private boolean adminWorldCommand(org.bukkit.command.CommandSender sender, org.bukkit.command.Command command,
                                      String label, String[] args) {
        if (!sender.isOp()) {
            redSender(sender, "Only operators may use this command.");
            return true;
        }
        String action = label.equalsIgnoreCase("undoreset") ? "undo-reset" : label.toLowerCase(Locale.ROOT);
        File requestFile = new File(getDataFolder(), "admin-action.json");
        try {
            Files.writeString(requestFile.toPath(), GSON.toJson(Map.of("action", action)), StandardCharsets.UTF_8,
                StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE);
            green(sender, switch (action) {
                case "restart" -> "The server is saving and restarting.";
                case "stop" -> "The server is saving and shutting down.";
                case "reset" -> "The world is being saved and reset.";
                case "undo-reset" -> "Restoring the most recent pre-reset world save.";
                case "newseed" -> "The world is being saved before generating a new seed.";
                default -> "Reverting the most recent reset or seed change.";
            });
        } catch (java.nio.file.FileAlreadyExistsException e) {
            redSender(sender, "A server operation is already in progress.");
        } catch (Exception e) {
            getLogger().severe("Could not request server operation " + action + ": " + e.getMessage());
            redSender(sender, "The server operation could not be started.");
        }
        return true;
    }

    private void registerCustomRecipes() {
        NamespacedKey shardKey = new NamespacedKey(this, "shard_of_life");
        NamespacedKey heartKey = new NamespacedKey(this, "heart_of_undying");
        Bukkit.removeRecipe(shardKey);
        Bukkit.removeRecipe(heartKey);

        ShapedRecipe shardRecipe = new ShapedRecipe(shardKey,
            createCustomItem("shard_of_life", "Shard of Life", NamedTextColor.AQUA));
        shardRecipe.shape("TTT", "TTT", "TTT");
        shardRecipe.setIngredient('T', Material.TOTEM_OF_UNDYING);
        Bukkit.addRecipe(shardRecipe);

        ShapedRecipe heartRecipe = new ShapedRecipe(heartKey,
            createCustomItem("heart_of_undying", "Heart of Undying", NamedTextColor.LIGHT_PURPLE));
        heartRecipe.shape("SSS", "SSS", "SSS");
        heartRecipe.setIngredient('S', RecipeChoice.exactChoice(
            createCustomItem("shard_of_life", "Shard of Life", NamedTextColor.AQUA)));
        Bukkit.addRecipe(heartRecipe);
    }

    private ItemStack createCustomItem(String id, String name, NamedTextColor color) {
        ItemStack item = new ItemStack(Material.TOTEM_OF_UNDYING);
        ItemMeta meta = item.getItemMeta();
        meta.displayName(Component.text(name, color));
        meta.getPersistentDataContainer().set(customItemKey, PersistentDataType.STRING, id);
        if ("heart_of_undying".equals(id)) {
            meta.addEnchant(Enchantment.UNBREAKING, 1, true);
            meta.addItemFlags(ItemFlag.HIDE_ENCHANTS);
        }
        item.setItemMeta(meta);
        return item;
    }

    private boolean isCustomItem(ItemStack item, String id) {
        if (item == null || item.getType() != Material.TOTEM_OF_UNDYING || !item.hasItemMeta()) return false;
        return id.equals(item.getItemMeta().getPersistentDataContainer()
            .get(customItemKey, PersistentDataType.STRING));
    }

    private int extraHearts(Player player) {
        return player.getPersistentDataContainer().getOrDefault(extraHeartsKey, PersistentDataType.INTEGER, 0);
    }

    private void applyExtraHearts(Player player) {
        int extraHearts = extraHearts(player);
        if (extraHearts == 0) return;
        AttributeInstance maxHealth = player.getAttribute(Attribute.MAX_HEALTH);
        if (maxHealth == null) {
            getLogger().severe("Could not restore extra hearts for " + player.getName() + ": max-health attribute is missing.");
            return;
        }
        maxHealth.setBaseValue(20.0 + extraHearts * 2.0);
    }

    private void resetExtraHearts(Player player) {
        player.getPersistentDataContainer().remove(extraHeartsKey);
        AttributeInstance maxHealth = player.getAttribute(Attribute.MAX_HEALTH);
        if (maxHealth == null) {
            getLogger().severe("Could not reset extra hearts for " + player.getName() + ": max-health attribute is missing.");
            return;
        }
        maxHealth.setBaseValue(20.0);
    }

    private void loadState() {
        authEnabled = getConfig().getBoolean("authentication.enabled", true);
        spawnSanctuaryEnabled = getConfig().getBoolean("sanctuary.spawn-enabled", true);
        defaultSanctuaryRadius = getConfig().getInt("sanctuary.default-radius", 11);
        sanctuaries.clear();

        YamlConfiguration cfg = YamlConfiguration.loadConfiguration(new File(getDataFolder(), "state.yml"));
        ConfigurationSection list = cfg.getConfigurationSection("custom-sanctuaries");
        if (list != null) {
            for (String key : list.getKeys(false)) {
                ConfigurationSection s = list.getConfigurationSection(key);
                if (s == null) continue;
                World world = Bukkit.getWorld(Objects.toString(s.getString("world"), ""));
                if (world != null) {
                    sanctuaries.add(new Sanctuary(world, s.getDouble("x"), s.getInt("y"), s.getDouble("z"),
                        s.getInt("radius"), false));
                }
            }
        }
    }

    private void saveState() {
        getConfig().set("authentication.enabled", authEnabled);
        getConfig().set("sanctuary.spawn-enabled", spawnSanctuaryEnabled);
        getConfig().set("sanctuary.default-radius", defaultSanctuaryRadius);
        saveConfig();

        YamlConfiguration cfg = new YamlConfiguration();
        int i = 0;
        for (Sanctuary sanctuary : sanctuaries) {
            String key = "sanctuary-" + i++;
            cfg.set("custom-sanctuaries." + key + ".world", sanctuary.world.getName());
            cfg.set("custom-sanctuaries." + key + ".x", sanctuary.x);
            cfg.set("custom-sanctuaries." + key + ".y", sanctuary.y);
            cfg.set("custom-sanctuaries." + key + ".z", sanctuary.z);
            cfg.set("custom-sanctuaries." + key + ".radius", sanctuary.radius);
        }
        try {
            cfg.save(new File(getDataFolder(), "state.yml"));
        } catch (Exception e) {
            getLogger().warning("Unable to save sanctuary state: " + e.getMessage());
        }
    }

    private File doorLockFile() {
        return new File(getDataFolder(), "door-locks.yml");
    }

    private void loadDoorLocks() {
        doorLocks.clear();
        YamlConfiguration cfg = YamlConfiguration.loadConfiguration(doorLockFile());
        for (Map<?, ?> entry : cfg.getMapList("locks")) {
            try {
                UUID worldId = UUID.fromString(Objects.toString(entry.get("world"), ""));
                BlockRef ref = new BlockRef(worldId, Integer.parseInt(Objects.toString(entry.get("x"), "")),
                    Integer.parseInt(Objects.toString(entry.get("y"), "")),
                    Integer.parseInt(Objects.toString(entry.get("z"), "")));
                String salt = Objects.toString(entry.get("salt"), "");
                String hash = Objects.toString(entry.get("hash"), "");
                if (!salt.isBlank() && !hash.isBlank()) doorLocks.put(ref, new PasswordHash(salt, hash));
            } catch (IllegalArgumentException e) {
                getLogger().warning("Skipped malformed door lock entry in door-locks.yml.");
            }
        }
    }

    private void saveDoorLocks() {
        YamlConfiguration cfg = new YamlConfiguration();
        List<Map<String, Object>> entries = new ArrayList<>();
        for (Map.Entry<BlockRef, PasswordHash> entry : doorLocks.entrySet()) {
            BlockRef ref = entry.getKey();
            PasswordHash password = entry.getValue();
            Map<String, Object> saved = new LinkedHashMap<>();
            saved.put("world", ref.worldId.toString());
            saved.put("x", ref.x);
            saved.put("y", ref.y);
            saved.put("z", ref.z);
            saved.put("salt", password.salt);
            saved.put("hash", password.hash);
            entries.add(saved);
        }
        cfg.set("locks", entries);
        try {
            cfg.save(doorLockFile());
        } catch (Exception e) {
            getLogger().severe("Unable to save door locks: " + e.getMessage());
        }
    }

    private AccountData account(Player player) {
        return accounts.computeIfAbsent(player.getUniqueId(), uuid -> loadAccount(uuid, player.getName()));
    }

    private File accountFile(UUID uuid) {
        return new File(accountDirectory, uuid.toString() + ".json");
    }

    private AccountData loadAccount(UUID uuid, String name) {
        File file = accountFile(uuid);
        if (!file.exists()) return new AccountData(name);
        try (Reader reader = Files.newBufferedReader(file.toPath(), StandardCharsets.UTF_8)) {
            AccountData data = GSON.fromJson(reader, AccountData.class);
            if (data == null) return new AccountData(name);
            data.name = name;
            return data;
        } catch (Exception e) {
            getLogger().warning("Unable to load account for " + name + ": " + e.getMessage());
            return new AccountData(name);
        }
    }

    private void saveAccount(UUID uuid, AccountData data) {
        try (Writer writer = Files.newBufferedWriter(accountFile(uuid).toPath(), StandardCharsets.UTF_8)) {
            GSON.toJson(data, writer);
        } catch (Exception e) {
            getLogger().warning("Unable to save account for " + data.name + ": " + e.getMessage());
        }
    }

    private void ensureLoginPlatform() {
        World world = Bukkit.getWorlds().isEmpty() ? null : Bukkit.getWorlds().getFirst();
        if (world == null) return;
        for (int x = -5; x <= 5; x++) {
            for (int z = -5; z <= 5; z++) {
                if (x * x + z * z <= 25) {
                    world.getBlockAt(x, 199, z).setType(Material.NETHERITE_BLOCK, false);
                    for (int y = 200; y <= 209; y++) world.getBlockAt(x, y, z).setType(Material.AIR, false);
                }
            }
        }
        for (int x = -5; x <= 5; x++) {
            for (int z = -5; z <= 5; z++) {
                boolean edge = Math.abs(x) == 5 || Math.abs(z) == 5;
                if (edge) {
                    for (int y = 200; y <= 209; y++) world.getBlockAt(x, y, z).setType(Material.GLASS, false);
                }
            }
        }
        for (int x = -5; x <= 5; x++) {
            for (int z = -5; z <= 5; z++) {
                if (x * x + z * z <= 25) world.getBlockAt(x, 210, z).setType(Material.GLASS, false);
            }
        }
    }

    private boolean isLoginPlatform(Location location) {
        return location.getWorld() != null && location.getWorld().equals(Bukkit.getWorlds().getFirst())
            && location.getBlockX() >= -5 && location.getBlockX() <= 5
            && location.getBlockZ() >= -5 && location.getBlockZ() <= 5
            && location.getBlockY() >= 199 && location.getBlockY() <= 210;
    }

    private boolean isAuthenticated(Player player) {
        return !authEnabled || !unauthenticated.contains(player.getUniqueId());
    }

    @EventHandler
    public void onJoin(PlayerJoinEvent event) {
        Player player = event.getPlayer();
        Bukkit.getScheduler().runTask(this, () -> {
            if (player.isOnline()) applyExtraHearts(player);
        });
        unauthenticated.remove(player.getUniqueId());
        verifiedDuringLogin.remove(player.getUniqueId());
        if (!authEnabled) return;

        AccountData data = account(player);
        Location joinedAt = player.getLocation();
        if (!isLoginPlatform(joinedAt)) {
            data.previousLocation = serialiseLocation(joinedAt);
            saveAccount(player.getUniqueId(), data);
        }
        unauthenticated.add(player.getUniqueId());
        player.setFallDistance(0.0f);
        player.setAllowFlight(false);
        player.teleport(new Location(Bukkit.getWorlds().getFirst(), LOGIN_X, LOGIN_Y, LOGIN_Z));

        if (data.hash == null) {
            red(player, "You must register before playing!");
            red(player, "Use /register <password> <confirm-password>");
        } else {
            red(player, "Authentication required. Enter your password to continue.");
            red(player, "Use /login <password>");
        }
    }

    @EventHandler
    public void onQuit(PlayerQuitEvent event) {
        Player player = event.getPlayer();
        if (isAuthenticated(player) && !isLoginPlatform(player.getLocation())) {
            AccountData data = account(player);
            data.previousLocation = serialiseLocation(player.getLocation());
            saveAccount(player.getUniqueId(), data);
        }
        unauthenticated.remove(player.getUniqueId());
        verifiedDuringLogin.remove(player.getUniqueId());
        sanctuaryInside.remove(player.getUniqueId());
        pendingDoorInputs.remove(player.getUniqueId());
        BossBar hudBar = hudBars.remove(player.getUniqueId());
        if (hudBar != null) player.hideBossBar(hudBar);
    }

    private boolean authCommand(org.bukkit.command.CommandSender sender, org.bukkit.command.Command command,
                                String label, String[] args) {
        if (!(sender instanceof Player player) || !player.isOp()) {
            redSender(sender, "Only authorised OP players may use /auth.");
            return true;
        }
        if (args.length == 0) {
            redSender(sender, "Usage: /auth enable | disable | status | reset <player>");
            return true;
        }
        switch (args[0].toLowerCase(Locale.ROOT)) {
            case "enable" -> {
                authEnabled = true;
                saveState();
                ensureLoginPlatform();
                green(sender, "Authentication ENABLED. Players must authenticate before playing.");
            }
            case "disable" -> {
                authEnabled = false;
                unauthenticated.clear();
                verifiedDuringLogin.clear();
                saveState();
                green(sender, "Authentication DISABLED. Existing registrations were preserved.");
            }
            case "status" -> sender.sendMessage(Component.text("Authentication is ", NamedTextColor.GOLD)
                .append(Component.text(authEnabled ? "ENABLED" : "DISABLED",
                    authEnabled ? NamedTextColor.GREEN : NamedTextColor.RED)));
            case "reset" -> {
                if (args.length != 2) {
                    redSender(sender, "Usage: /auth reset <player>");
                    return true;
                }
                Player target = Bukkit.getPlayerExact(args[1]);
                UUID uuid = target != null ? target.getUniqueId()
                    : Bukkit.getOfflinePlayer(args[1]).getUniqueId();
                AccountData data = target != null ? account(target) : loadAccount(uuid, args[1]);
                data.hash = null;
                data.salt = null;
                data.previousLocation = null;
                accounts.put(uuid, data);
                saveAccount(uuid, data);
                unauthenticated.remove(uuid);
                verifiedDuringLogin.remove(uuid);
                if (target != null && authEnabled) {
                    unauthenticated.add(uuid);
                    red(target, "Your registration was reset. Register again with /register <password> <confirm-password>");
                    target.teleport(new Location(Bukkit.getWorlds().getFirst(), LOGIN_X, LOGIN_Y, LOGIN_Z));
                }
                green(sender, "Password registration reset for " + args[1] + ".");
            }
            default -> redSender(sender, "Usage: /auth enable | disable | status | reset <player>");
        }
        return true;
    }

    private boolean registerCommand(org.bukkit.command.CommandSender sender, org.bukkit.command.Command command,
                                    String label, String[] args) {
        if (!(sender instanceof Player player)) return true;
        if (!authEnabled) {
            red(player, "Authentication is disabled.");
            return true;
        }
        if (!unauthenticated.contains(player.getUniqueId())) {
            red(player, "You are already authenticated.");
            return true;
        }
        AccountData data = account(player);
        if (data.hash != null) {
            red(player, "This account is already registered. Use /login <password>");
            return true;
        }
        if (args.length != 2) {
            red(player, "Usage: /register <password> <confirm-password>");
            return true;
        }
        String password = args[0];
        if (!validPassword(password) || !password.equals(args[1])) {
            red(player, "Passwords must be 1-30 characters and both entries must match.");
            return true;
        }
        PasswordHash hash = hashPassword(password);
        data.hash = hash.hash;
        data.salt = hash.salt;
        saveAccount(player.getUniqueId(), data);
        completeAuthentication(player);
        green(player, "Registration success!");
        return true;
    }

    private boolean loginCommand(org.bukkit.command.CommandSender sender, org.bukkit.command.Command command,
                                 String label, String[] args) {
        if (!(sender instanceof Player player)) return true;
        if (!authEnabled) return true;
        if (!unauthenticated.contains(player.getUniqueId())) {
            red(player, "You are already authenticated.");
            return true;
        }
        AccountData data = account(player);
        if (data.hash == null) {
            red(player, "You must register before playing!");
            return true;
        }
        if (args.length != 1) {
            red(player, "Usage: /login <password>");
            return true;
        }
        if (!verifyPassword(args[0], data)) {
            red(player, "Incorrect password. Please try again.");
            return true;
        }
        completeAuthentication(player);
        green(player, "Welcome back!");
        return true;
    }

    private boolean changePasswordCommand(org.bukkit.command.CommandSender sender, org.bukkit.command.Command command,
                                          String label, String[] args) {
        if (!(sender instanceof Player player)) return true;
        if (!isAuthenticated(player)) {
            red(player, "You must authenticate before changing your password.");
            return true;
        }
        if (args.length != 2) {
            red(player, "Usage: /changepassword <old-password> <new-password>");
            return true;
        }
        AccountData data = account(player);
        if (data.hash == null || !verifyPassword(args[0], data)) {
            red(player, "Incorrect old password.");
            return true;
        }
        if (!validPassword(args[1])) {
            red(player, "The new password must be 1-30 characters.");
            return true;
        }
        PasswordHash hash = hashPassword(args[1]);
        data.hash = hash.hash;
        data.salt = hash.salt;
        saveAccount(player.getUniqueId(), data);
        green(player, "Password changed successfully.");
        return true;
    }

    private void completeAuthentication(Player player) {
        player.setFallDistance(0.0f);
        verifiedDuringLogin.add(player.getUniqueId());
        AccountData data = account(player);
        Location destination = deserialiseLocation(data.previousLocation);
        if (destination == null) destination = player.getServer().getWorlds().getFirst().getSpawnLocation();
        if (!destination.getBlock().isLiquid() && destination.getWorld() != null) {
            destination = destination.clone();
        } else {
            destination = destination.getWorld() != null
                ? destination.getWorld().getHighestBlockAt(destination).getLocation().add(0.5, 1, 0.5)
                : player.getServer().getWorlds().getFirst().getSpawnLocation();
        }
        Location returnLocation = destination;
        int[] progress = {0};
        player.showTitle(Title.title(Component.empty(),
            Component.text("Remembering where you left off... 0%"),
            Title.Times.times(Duration.ZERO, Duration.ofMillis(500), Duration.ZERO)));
        BukkitTask[] task = new BukkitTask[1];
        task[0] = Bukkit.getScheduler().runTaskTimer(this, () -> {
            if (!player.isOnline()) {
                task[0].cancel();
                return;
            }
            if (progress[0] < 100) {
                progress[0] = Math.min(progress[0] + 5, 100);
                player.showTitle(Title.title(Component.empty(),
                    Component.text("Remembering where you left off... " + progress[0] + "%"),
                    Title.Times.times(Duration.ZERO, Duration.ofMillis(500), Duration.ZERO)));
                return;
            }
            task[0].cancel();
            player.clearTitle();
            unauthenticated.remove(player.getUniqueId());
            verifiedDuringLogin.remove(player.getUniqueId());
            player.setFallDistance(0.0f);
            player.teleport(returnLocation);
        }, 5L, 5L);
    }

    private boolean validPassword(String password) {
        return password != null && password.codePointCount(0, password.length()) >= 1
            && password.codePointCount(0, password.length()) <= 30;
    }

    private PasswordHash hashPassword(String password) {
        byte[] salt = new byte[16];
        random.nextBytes(salt);
        Argon2Parameters parameters = new Argon2Parameters.Builder(Argon2Parameters.ARGON2_id)
            .withSalt(salt).withIterations(3).withMemoryPowOfTwo(16).withParallelism(1).build();
        Argon2BytesGenerator generator = new Argon2BytesGenerator();
        generator.init(parameters);
        byte[] hash = new byte[32];
        generator.generateBytes(password.getBytes(StandardCharsets.UTF_8), hash);
        return new PasswordHash(Base64.getEncoder().encodeToString(salt), Base64.getEncoder().encodeToString(hash));
    }

    private boolean verifyPassword(String password, AccountData data) {
        if (data == null) return false;
        return verifyPassword(password, data.salt, data.hash);
    }

    private boolean verifyPassword(String password, String saltValue, String hashValue) {
        if (hashValue == null || saltValue == null) return false;
        try {
            byte[] salt = Base64.getDecoder().decode(saltValue);
            byte[] expected = Base64.getDecoder().decode(hashValue);
            Argon2Parameters parameters = new Argon2Parameters.Builder(Argon2Parameters.ARGON2_id)
                .withSalt(salt).withIterations(3).withMemoryPowOfTwo(16).withParallelism(1).build();
            Argon2BytesGenerator generator = new Argon2BytesGenerator();
            generator.init(parameters);
            byte[] actual = new byte[expected.length];
            generator.generateBytes(password.getBytes(StandardCharsets.UTF_8), actual);
            return MessageDigest.isEqual(expected, actual);
        } catch (Exception e) {
            return false;
        }
    }

    private String serialiseLocation(Location location) {
        if (location == null || location.getWorld() == null) return null;
        return location.getWorld().getName() + "|" + location.getX() + "|" + location.getY() + "|" +
            location.getZ() + "|" + location.getYaw() + "|" + location.getPitch();
    }

    private Location deserialiseLocation(String value) {
        if (value == null) return null;
        String[] p = value.split("\\|");
        if (p.length != 6) return null;
        World world = Bukkit.getWorld(p[0]);
        try {
            return world == null ? null : new Location(world, Double.parseDouble(p[1]), Double.parseDouble(p[2]),
                Double.parseDouble(p[3]), Float.parseFloat(p[4]), Float.parseFloat(p[5]));
        } catch (Exception e) {
            return null;
        }
    }

    private boolean spawnProtectCommand(org.bukkit.command.CommandSender sender, org.bukkit.command.Command command,
                                        String label, String[] args) {
        if (!(sender instanceof Player player) || !player.isOp()) {
            redSender(sender, "Only authorised OP players may use /spawnprotect.");
            return true;
        }
        spawnSanctuaryEnabled = !spawnSanctuaryEnabled;
        saveState();
        if (!spawnSanctuaryEnabled) sanctuaryInside.clear();
        green(sender, "Default spawn sanctuary " + (spawnSanctuaryEnabled ? "ENABLED" : "DISABLED") +
            " (radius " + defaultSanctuaryRadius + ").");
        return true;
    }

    private boolean sanctuaryCommand(org.bukkit.command.CommandSender sender, org.bukkit.command.Command command,
                                     String label, String[] args) {
        if (!(sender instanceof Player player) || !player.isOp()) {
            redSender(sender, "Only authorised OP players may use /sanctuary.");
            return true;
        }
        if (args.length != 2 || !"r".equalsIgnoreCase(args[0])) {
            redSender(sender, "Usage: /sanctuary r <positive-integer>");
            return true;
        }
        int radius;
        try {
            radius = Integer.parseInt(args[1]);
        } catch (Exception e) {
            redSender(sender, "Radius must be a positive integer.");
            return true;
        }
        if (radius <= 0) {
            redSender(sender, "Radius must be a positive integer.");
            return true;
        }
        Location center = player.getLocation();
        Sanctuary candidate = new Sanctuary(center.getWorld(), center.getBlockX() + 0.5,
            center.getBlockY(), center.getBlockZ() + 0.5, radius, false);
        sanctuaries.add(candidate);
        saveState();
        green(player, "Sanctuary created at (" + center.getBlockX() + ", " + center.getBlockY() + ", " +
            center.getBlockZ() + ") with radius " + radius + ".");
        return true;
    }

    private boolean removeSanctuaryCommand(org.bukkit.command.CommandSender sender, org.bukkit.command.Command command,
                                           String label, String[] args) {
        if (!(sender instanceof Player player) || !player.isOp()) {
            redSender(sender, "Only authorised OP players may use /removesanctuary.");
            return true;
        }

        Location location = player.getLocation();
        Sanctuary spawnSanctuary = defaultSanctuary();
        boolean removeSpawnSanctuary = spawnSanctuary != null && spawnSanctuary.contains(location);
        int previousCount = sanctuaries.size();
        sanctuaries.removeIf(sanctuary -> sanctuary.contains(location));
        int removedCount = previousCount - sanctuaries.size();
        if (removeSpawnSanctuary) {
            spawnSanctuaryEnabled = false;
            removedCount++;
        }
        if (removedCount == 0) {
            red(player, "You are not standing inside a sanctuary.");
            return true;
        }

        saveState();
        green(player, "Removed " + removedCount + (removedCount == 1 ? " sanctuary." : " sanctuaries."));
        return true;
    }

    private boolean lockCommand(org.bukkit.command.CommandSender sender, org.bukkit.command.Command command,
                                String label, String[] args) {
        if (!(sender instanceof Player player) || !player.isOp()) {
            redSender(sender, "Only operators may use /lock.");
            return true;
        }
        giveDoorKey(player, Material.TRIAL_KEY, "door_lock_key", "Door Lock Key", NamedTextColor.YELLOW);
        green(player, "Left-click a door or trapdoor with this key, then enter its password in chat.");
        return true;
    }

    private boolean unlockCommand(org.bukkit.command.CommandSender sender, org.bukkit.command.Command command,
                                  String label, String[] args) {
        if (!(sender instanceof Player player) || !player.isOp()) {
            redSender(sender, "Only operators may use /unlock.");
            return true;
        }
        giveDoorKey(player, Material.OMINOUS_TRIAL_KEY, "door_unlock_key", "Door Unlock Key",
            NamedTextColor.LIGHT_PURPLE);
        green(player, "Left-click a password-locked door or trapdoor with this key to unlock it.");
        return true;
    }

    private void giveDoorKey(Player player, Material material, String marker, String displayName,
                             NamedTextColor color) {
        ItemStack key = new ItemStack(material);
        ItemMeta meta = key.getItemMeta();
        meta.displayName(Component.text(displayName, color));
        meta.getPersistentDataContainer().set(customItemKey, PersistentDataType.STRING, marker);
        key.setItemMeta(meta);
        Map<Integer, ItemStack> overflow = player.getInventory().addItem(key);
        overflow.values().forEach(item -> player.getWorld().dropItemNaturally(player.getLocation(), item));
    }

    private boolean isDoorKey(ItemStack item, String id) {
        if (item == null || !item.hasItemMeta()) return false;
        return id.equals(item.getItemMeta().getPersistentDataContainer()
            .get(customItemKey, PersistentDataType.STRING));
    }

    private void beginDoorLock(Player player, Block clicked) {
        if (!isLockable(clicked)) {
            red(player, "That is not a door or trapdoor.");
            return;
        }
        List<BlockRef> refs = relatedDoorRefs(clicked);
        if (refs.stream().anyMatch(doorLocks::containsKey)) {
            red(player, "That door is already locked. Use /unlock first.");
            return;
        }
        pendingDoorInputs.put(player.getUniqueId(), new PendingDoorInput(
            DoorInputAction.SET_PASSWORD, refs, null));
        player.sendMessage(Component.text(
            "Enter a password in chat (1-30 characters), or type cancel. Your message will not be public.",
            NamedTextColor.YELLOW));
    }

    private void unlockDoor(Player player, Block clicked) {
        if (!isLockable(clicked)) {
            red(player, "That is not a door or trapdoor.");
            return;
        }
        List<BlockRef> refs = relatedDoorRefs(clicked);
        int removed = 0;
        for (BlockRef ref : refs) if (doorLocks.remove(ref) != null) removed++;
        if (removed == 0) {
            red(player, "That door or trapdoor is not locked.");
            return;
        }
        saveDoorLocks();
        green(player, "Door unlocked.");
    }

    private void handleDoorInput(Player player, PendingDoorInput pending, String input) {
        if (!player.isOnline() || !isAuthenticated(player)) return;
        if ("cancel".equalsIgnoreCase(input)) {
            player.sendMessage(Component.text("Door password entry cancelled.", NamedTextColor.GRAY));
            return;
        }
        if (pending.action == DoorInputAction.SET_PASSWORD) {
            if (!validPassword(input)) {
                red(player, "Password must be 1-30 characters. Left-click the door again to retry.");
                return;
            }
            if (pending.blocks.stream().anyMatch(doorLocks::containsKey)) {
                red(player, "That door became locked before the password was set.");
                return;
            }
            PasswordHash password = hashPassword(input);
            for (BlockRef ref : pending.blocks) doorLocks.put(ref, password);
            saveDoorLocks();
            green(player, "Door locked. Players must enter the password in chat to open it.");
            return;
        }

        PasswordHash expected = pending.password;
        if (expected == null || !verifyPassword(input, expected.salt, expected.hash)) {
            red(player, "Incorrect password. The door remains locked.");
            return;
        }
        for (BlockRef ref : pending.blocks) {
            if (expected.equals(doorLocks.get(ref))) setOpen(ref, true);
        }
        player.sendMessage(Component.text("Password accepted. The door will close automatically.",
            NamedTextColor.GREEN));
        Bukkit.getScheduler().runTaskLater(this, () -> {
            for (BlockRef ref : pending.blocks) {
                if (expected.equals(doorLocks.get(ref))) setOpen(ref, false);
            }
        }, 60L);
    }

    private boolean isLockable(Block block) {
        return block.getBlockData() instanceof Door || block.getBlockData() instanceof TrapDoor;
    }

    private boolean isLocked(Block block) {
        if (!isLockable(block)) return false;
        return relatedDoorRefs(block).stream().anyMatch(doorLocks::containsKey);
    }

    private List<BlockRef> relatedDoorRefs(Block clicked) {
        Block base = clicked;
        if (clicked.getBlockData() instanceof Door door && door.getHalf() == Bisected.Half.TOP) {
            base = clicked.getRelative(BlockFace.DOWN);
        }
        List<BlockRef> refs = new ArrayList<>();
        refs.add(BlockRef.from(base));
        if (!(base.getBlockData() instanceof Door door)) return refs;

        List<BlockFace> sides = switch (door.getFacing()) {
            case NORTH, SOUTH -> List.of(BlockFace.EAST, BlockFace.WEST);
            case EAST, WEST -> List.of(BlockFace.NORTH, BlockFace.SOUTH);
            default -> List.of();
        };
        for (BlockFace side : sides) {
            Block candidate = base.getRelative(side);
            if (candidate.getType() != base.getType() || !(candidate.getBlockData() instanceof Door other)) continue;
            if (other.getHalf() == Bisected.Half.BOTTOM && other.getFacing() == door.getFacing() &&
                other.getHinge() != door.getHinge()) {
                refs.add(BlockRef.from(candidate));
            }
        }
        return refs;
    }

    private void setOpen(BlockRef ref, boolean open) {
        World world = Bukkit.getWorld(ref.worldId);
        if (world == null) return;
        Block block = world.getBlockAt(ref.x, ref.y, ref.z);
        if (!(block.getBlockData() instanceof Openable openable)) return;
        openable.setOpen(open);
        block.setBlockData(openable, false);
    }

    private boolean isOpen(Block block) {
        return block.getBlockData() instanceof Openable openable && openable.isOpen();
    }

    private Sanctuary defaultSanctuary() {
        if (!spawnSanctuaryEnabled) return null;
        Location spawn = Bukkit.getWorlds().getFirst().getSpawnLocation();
        return new Sanctuary(spawn.getWorld(), spawn.getBlockX() + 0.5, spawn.getBlockY(),
            spawn.getBlockZ() + 0.5, defaultSanctuaryRadius, true);
    }

    private List<Sanctuary> activeSanctuaries(World world) {
        List<Sanctuary> active = new ArrayList<>();
        Sanctuary defaultSanctuary = defaultSanctuary();
        if (defaultSanctuary != null && Objects.equals(defaultSanctuary.world, world)) active.add(defaultSanctuary);
        for (Sanctuary s : sanctuaries) if (Objects.equals(s.world, world)) active.add(s);
        return active;
    }

    private boolean inAnySanctuary(Location location) {
        if (location == null || location.getWorld() == null) return false;
        World world = location.getWorld();
        if (spawnSanctuaryEnabled && world.equals(Bukkit.getWorlds().getFirst())) {
            Location spawn = world.getSpawnLocation();
            double dx = location.getX() - (spawn.getBlockX() + 0.5);
            double dy = location.getY() - spawn.getBlockY();
            double dz = location.getZ() - (spawn.getBlockZ() + 0.5);
            if (dy >= 0 && dx * dx + dy * dy + dz * dz <=
                (double) defaultSanctuaryRadius * defaultSanctuaryRadius) return true;
        }
        for (Sanctuary s : sanctuaries) {
            if (s.contains(location)) return true;
        }
        return false;
    }

    private void periodicTick() {
        for (Player player : Bukkit.getOnlinePlayers()) {
            if (!isAuthenticated(player)) {
                hideHud(player);
                continue;
            }
            if (inAnySanctuary(player.getLocation())) {
                AttributeInstance maxHealth = player.getAttribute(Attribute.MAX_HEALTH);
                if (maxHealth != null) player.setHealth(maxHealth.getValue());
                player.setFoodLevel(20);
                player.setSaturation(20.0f);
                player.sendActionBar(Component.text("Sanctuary of Protection", NamedTextColor.GOLD));
                sanctuaryInside.add(player.getUniqueId());
            } else {
                if (sanctuaryInside.remove(player.getUniqueId())) {
                    player.sendActionBar(Component.empty());
                }
            }
            sendHud(player);
        }
    }

    private void sendHud(Player player) {
        Location location = player.getLocation();
        long time = (location.getWorld().getTime() + 6000L) % 24000L;
        int hours = (int) (time / 1000L);
        int minutes = (int) ((time % 1000L) * 60L / 1000L);
        String biome = location.getBlock().getBiome().getKey().getKey().replace('_', ' ');
        String text = String.format(Locale.ROOT, "Time: %02d:%02d  |  Biome: %s  |  XYZ: %d, %d, %d",
            hours, minutes, toTitleCase(biome),
            location.getBlockX(), location.getBlockY(), location.getBlockZ());
        BossBar hudBar = hudBars.computeIfAbsent(player.getUniqueId(), uuid -> {
            BossBar bar = BossBar.bossBar(Component.empty(), 0.0f,
                BossBar.Color.WHITE, BossBar.Overlay.PROGRESS);
            player.showBossBar(bar);
            return bar;
        });
        hudBar.name(Component.text(text, NamedTextColor.AQUA));
    }

    private void hideHud(Player player) {
        BossBar hudBar = hudBars.remove(player.getUniqueId());
        if (hudBar != null) player.hideBossBar(hudBar);
    }

    private String toTitleCase(String value) {
        String[] words = value.split(" ");
        StringBuilder result = new StringBuilder();
        for (String word : words) {
            if (!word.isEmpty()) {
                if (!result.isEmpty()) result.append(' ');
                result.append(Character.toUpperCase(word.charAt(0))).append(word.substring(1));
            }
        }
        return result.toString();
    }

    @EventHandler(ignoreCancelled = true)
    public void onMove(PlayerMoveEvent event) {
        Player player = event.getPlayer();
        if (!isAuthenticated(player)) {
            event.setTo(event.getFrom());
            player.setFallDistance(0.0f);
            if (!isLoginPlatform(event.getTo())) {
                player.teleport(new Location(Bukkit.getWorlds().getFirst(), LOGIN_X, LOGIN_Y, LOGIN_Z));
            }
        }
    }

    @EventHandler
    public void onChat(AsyncChatEvent event) {
        Player player = event.getPlayer();
        if (!isAuthenticated(player)) {
            event.setCancelled(true);
            return;
        }
        PendingDoorInput pending = pendingDoorInputs.remove(player.getUniqueId());
        if (pending == null) return;
        event.setCancelled(true);
        String input = plainText(event.message()).strip();
        Bukkit.getScheduler().runTask(this, () -> handleDoorInput(player, pending, input));
    }

    private String plainText(Component component) {
        StringBuilder text = new StringBuilder();
        appendPlainText(component, text);
        return text.toString();
    }

    private void appendPlainText(Component component, StringBuilder text) {
        if (component instanceof TextComponent textComponent) text.append(textComponent.content());
        for (Component child : component.children()) appendPlainText(child, text);
    }

    @EventHandler
    public void onCommand(PlayerCommandPreprocessEvent event) {
        if (isAuthenticated(event.getPlayer()) || verifiedDuringLogin.contains(event.getPlayer().getUniqueId())) return;
        String command = event.getMessage().trim().toLowerCase(Locale.ROOT);
        if (!command.startsWith("/register") && !command.startsWith("/login") &&
            !command.startsWith("/changepassword") && !command.startsWith("/auth")) {
            event.setCancelled(true);
            red(event.getPlayer(), "Authentication required.");
        }
    }

    @EventHandler(ignoreCancelled = true)
    public void onBlockBreak(BlockBreakEvent event) {
        Player player = event.getPlayer();
        Block block = event.getBlock();
        if (!isAuthenticated(player) || isLoginPlatform(block.getLocation())) {
            event.setCancelled(true);
            return;
        }
        if (!player.isOp() && (inAnySanctuary(block.getLocation()) || isLocked(block))) {
            event.setCancelled(true);
            red(player, "This block is protected.");
        } else if (player.isOp() && isLocked(block)) {
            for (BlockRef ref : relatedDoorRefs(block)) doorLocks.remove(ref);
            saveDoorLocks();
        }
    }

    @EventHandler(ignoreCancelled = true)
    public void onBlockPlace(BlockPlaceEvent event) {
        if (!isAuthenticated(event.getPlayer()) || isLoginPlatform(event.getBlock().getLocation())) event.setCancelled(true);
    }

    @EventHandler(ignoreCancelled = true)
    public void onInteract(PlayerInteractEvent event) {
        Player player = event.getPlayer();
        if (!isAuthenticated(player) || (event.getClickedBlock() != null &&
            isLoginPlatform(event.getClickedBlock().getLocation()))) {
            event.setCancelled(true);
            return;
        }
        Block clicked = event.getClickedBlock();
        ItemStack held = event.getItem();
        if (clicked != null && isDoorKey(held, "door_lock_key") &&
            event.getAction() == Action.LEFT_CLICK_BLOCK) {
            event.setCancelled(true);
            if (!player.isOp()) {
                red(player, "Only operators may use this lock key.");
                return;
            }
            beginDoorLock(player, clicked);
            return;
        }
        if (clicked != null && isDoorKey(held, "door_unlock_key") &&
            event.getAction() == Action.LEFT_CLICK_BLOCK) {
            event.setCancelled(true);
            if (!player.isOp()) {
                red(player, "Only operators may use this unlock key.");
                return;
            }
            unlockDoor(player, clicked);
            return;
        }
        if (clicked != null && event.getAction() == Action.RIGHT_CLICK_BLOCK && isLockable(clicked)) {
            List<BlockRef> refs = relatedDoorRefs(clicked);
            PasswordHash lock = refs.stream().map(doorLocks::get).filter(Objects::nonNull).findFirst().orElse(null);
            if (lock != null && !isOpen(clicked)) {
                event.setCancelled(true);
                pendingDoorInputs.put(player.getUniqueId(), new PendingDoorInput(
                    DoorInputAction.ACCESS, refs, lock));
                player.sendMessage(Component.text("Enter the door password in chat. Your message will not be public.",
                    NamedTextColor.YELLOW));
                return;
            }
        }
        if (event.getHand() != EquipmentSlot.HAND || !isCustomItem(event.getItem(), "heart_of_undying") ||
            (event.getAction() != Action.RIGHT_CLICK_AIR && event.getAction() != Action.RIGHT_CLICK_BLOCK)) return;

        AttributeInstance maxHealth = player.getAttribute(Attribute.MAX_HEALTH);
        if (maxHealth == null) {
            getLogger().severe("Could not grant an extra heart to " + player.getName() + ": max-health attribute is missing.");
            return;
        }

        event.setCancelled(true);
        int hearts = extraHearts(player) + 1;
        player.getPersistentDataContainer().set(extraHeartsKey, PersistentDataType.INTEGER, hearts);
        maxHealth.setBaseValue(20.0 + hearts * 2.0);
        player.setHealth(Math.min(maxHealth.getValue(), player.getHealth() + 2.0));

        ItemStack item = event.getItem();
        if (item.getAmount() == 1) {
            player.getInventory().setItemInMainHand(null);
        } else {
            item.setAmount(item.getAmount() - 1);
        }
        player.sendMessage(Component.text("You gained an extra heart. It will be lost when you die.",
            NamedTextColor.LIGHT_PURPLE));
    }

    @EventHandler
    public void onDeath(PlayerDeathEvent event) {
        resetExtraHearts(event.getEntity());
    }

    @EventHandler
    public void onRespawn(PlayerRespawnEvent event) {
        Player player = event.getPlayer();
        Bukkit.getScheduler().runTask(this, () -> {
            if (!player.isOnline()) return;
            resetExtraHearts(player);
            player.setHealth(20.0);
        });
    }

    @EventHandler(ignoreCancelled = true)
    public void onInventoryOpen(InventoryOpenEvent event) {
        if (event.getPlayer() instanceof Player player && !isAuthenticated(player)) event.setCancelled(true);
    }

    @EventHandler(ignoreCancelled = true)
    public void onDrop(PlayerDropItemEvent event) {
        if (!isAuthenticated(event.getPlayer())) event.setCancelled(true);
    }

    @EventHandler(ignoreCancelled = true)
    public void onPickup(EntityPickupItemEvent event) {
        if (event.getEntity() instanceof Player player && !isAuthenticated(player)) event.setCancelled(true);
    }

    @EventHandler(ignoreCancelled = true)
    public void onDamage(EntityDamageEvent event) {
        if (event.getEntity() instanceof Player player) {
            if (!isAuthenticated(player)) event.setCancelled(true);
        }
    }

    @EventHandler(ignoreCancelled = true)
    public void onDamageByEntity(EntityDamageByEntityEvent event) {
        if (event.getEntity() instanceof Player victim) {
            if (!isAuthenticated(victim)) {
                event.setCancelled(true);
                return;
            }
            Player attacker = directOrProjectilePlayer(event.getDamager());
            if (attacker != null && inAnySanctuary(victim.getLocation())) event.setCancelled(true);
        }
    }

    private Player directOrProjectilePlayer(Entity damager) {
        if (damager instanceof Player player) return player;
        if (damager instanceof Projectile projectile) {
            ProjectileSource source = projectile.getShooter();
            if (source instanceof Player player) return player;
        }
        return null;
    }

    @EventHandler(ignoreCancelled = true)
    public void onPistonExtend(BlockPistonExtendEvent event) {
        if (isLoginPlatform(event.getBlock().getLocation())) event.setCancelled(true);
        for (Block block : event.getBlocks()) {
            if (isLoginPlatform(block.getLocation()) || isLocked(block)) event.setCancelled(true);
        }
    }

    @EventHandler(ignoreCancelled = true)
    public void onPistonRetract(BlockPistonRetractEvent event) {
        if (isLoginPlatform(event.getBlock().getLocation())) event.setCancelled(true);
        for (Block block : event.getBlocks()) {
            if (isLoginPlatform(block.getLocation()) || isLocked(block)) event.setCancelled(true);
        }
    }

    @EventHandler(priority = EventPriority.HIGHEST, ignoreCancelled = true)
    public void onEntityExplode(EntityExplodeEvent event) {
        event.blockList().removeIf(this::isLocked);
        for (Block block : event.blockList()) {
            if (isLoginPlatform(block.getLocation()) || inAnySanctuary(block.getLocation())) {
                event.setCancelled(true);
                return;
            }
        }
    }

    @EventHandler(priority = EventPriority.HIGHEST, ignoreCancelled = true)
    public void onBlockExplode(BlockExplodeEvent event) {
        if (isLoginPlatform(event.getBlock().getLocation()) || inAnySanctuary(event.getBlock().getLocation())) {
            event.setCancelled(true);
            return;
        }
        event.blockList().removeIf(this::isLocked);
    }

    @EventHandler(priority = EventPriority.HIGHEST, ignoreCancelled = true)
    public void onLockedDoorPhysics(BlockPhysicsEvent event) {
        Block block = event.getBlock();
        if (!isLockable(block) || !isLocked(block) ||
            (!block.isBlockPowered() && !block.isBlockIndirectlyPowered())) return;
        event.setCancelled(true);
        for (BlockRef ref : relatedDoorRefs(block)) setOpen(ref, false);
    }

    @EventHandler(priority = EventPriority.HIGHEST)
    public void onCreatureSpawn(CreatureSpawnEvent event) {
        Entity entity = event.getEntity();
        if (entity instanceof Monster && inAnySanctuary(entity.getLocation())) event.setCancelled(true);
    }

    @EventHandler(ignoreCancelled = true)
    public void onEntityMove(EntityMoveEvent event) {
        Entity entity = event.getEntity();
        if (entity instanceof Player) return;
        if (entity instanceof Monster && inAnySanctuary(event.getTo())) {
            event.setCancelled(true);
            entity.setVelocity(entity.getVelocity().multiply(0));
        }
    }

    private void red(Player player, String message) {
        player.sendMessage(Component.text(message, NamedTextColor.RED));
    }

    private void green(Player player, String message) {
        player.sendMessage(Component.text(message, NamedTextColor.GREEN));
    }

    private void redSender(org.bukkit.command.CommandSender sender, String message) {
        sender.sendMessage(Component.text(message, NamedTextColor.RED));
    }

    private void green(org.bukkit.command.CommandSender sender, String message) {
        sender.sendMessage(Component.text(message, NamedTextColor.GREEN));
    }

    private record PasswordHash(String salt, String hash) {}

    private enum DoorInputAction {
        SET_PASSWORD,
        ACCESS
    }

    private record PendingDoorInput(DoorInputAction action, List<BlockRef> blocks, PasswordHash password) {}

    private record BlockRef(UUID worldId, int x, int y, int z) {
        private static BlockRef from(Block block) {
            return new BlockRef(block.getWorld().getUID(), block.getX(), block.getY(), block.getZ());
        }
    }

    private static final class AccountData {
        private String name;
        private String salt;
        private String hash;
        private String previousLocation;

        private AccountData() {}
        private AccountData(String name) { this.name = name; }
    }

    private record Sanctuary(World world, double x, int y, double z, int radius, boolean defaultSanctuary) {
        private boolean contains(Location location) {
            if (location == null || location.getWorld() == null || !location.getWorld().equals(world)) return false;
            double dy = location.getY() - y;
            if (dy < 0) return false;
            double dx = location.getX() - x;
            double dz = location.getZ() - z;
            return dx * dx + dy * dy + dz * dz <= (double) radius * radius;
        }
    }
}
