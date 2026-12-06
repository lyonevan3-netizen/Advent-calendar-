package com.rbst.advent;

import org.bukkit.Bukkit;
import org.bukkit.ChatColor;
import org.bukkit.Material;
import org.bukkit.NamespacedKey;
import org.bukkit.OfflinePlayer;
import org.bukkit.command.Command;
import org.bukkit.command.CommandSender;
import org.bukkit.configuration.ConfigurationSection;
import org.bukkit.configuration.file.YamlConfiguration;
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.Listener;
import org.bukkit.event.inventory.InventoryClickEvent;
import org.bukkit.event.inventory.InventoryDragEvent;
import org.bukkit.inventory.Inventory;
import org.bukkit.inventory.InventoryHolder;
import org.bukkit.inventory.ItemStack;
import org.bukkit.inventory.meta.ItemMeta;
import org.bukkit.persistence.PersistentDataType;
import org.bukkit.plugin.java.JavaPlugin;

import java.io.File;
import java.sql.*;
import java.time.LocalDate;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;

public final class AdventCalendarPlugin extends JavaPlugin implements Listener {
    private final Map<Integer, Day> days = new LinkedHashMap<>();
    private final Set<UUID> processing = ConcurrentHashMap.newKeySet();
    private volatile Connection connection;
    private ZoneId zone;
    private NamespacedKey dayKey;
    private volatile boolean shuttingDown;

    private record Day(int number, LocalDate date, List<String> commands) {}
    private static final DateTimeFormatter DATE_FORMAT = DateTimeFormatter.ofPattern("d MMMM", Locale.UK);

    @Override public void onEnable() {
        saveDefaultConfig();
        if (!new File(getDataFolder(), "rewards.yml").exists()) saveResource("rewards.yml", false);
        dayKey = new NamespacedKey(this, "advent-day");
        loadSettings();
        loadDays();
        Bukkit.getPluginManager().registerEvents(this, this);
        getServer().getScheduler().runTaskAsynchronously(this, () -> {
            try {
                openDatabase();
                getLogger().info("SQLite storage is ready.");
            } catch (SQLException ex) {
                getLogger().severe("Could not initialise SQLite: " + ex.getMessage());
                Bukkit.getScheduler().runTask(this, () -> Bukkit.getPluginManager().disablePlugin(this));
            }
        });
        long interval = Math.max(60L, getConfig().getLong("settings.announcement-interval-seconds", 3600));
        Bukkit.getScheduler().runTaskTimer(this, () -> {
            Day current = today();
            if (getConfig().getBoolean("settings.hourly-announcements", true) && current != null) {
                String date = current.date().format(DATE_FORMAT);
                String message = getConfig().getString("messages.hourly", "&eUse /advent")
                        .replace("%day%", String.valueOf(current.number()))
                        .replace("%date%", date)
                        .replace("%reward%", String.join(", ", rewardLore(current)));
                Bukkit.broadcastMessage(color(message));
            }
        }, interval * 20L, interval * 20L);
        getLogger().info("RBST Advent Calendar enabled for " + zone + ".");
    }

    @Override public void onDisable() {
        shuttingDown = true;
        try { if (connection != null && !connection.isClosed()) connection.close(); }
        catch (SQLException ex) { getLogger().warning("Could not close SQLite cleanly: " + ex.getMessage()); }
    }

    private void loadSettings() {
        try { zone = ZoneId.of(getConfig().getString("settings.timezone", "Europe/London")); }
        catch (Exception ex) { zone = ZoneId.of("Europe/London"); getLogger().warning("Invalid timezone; using Europe/London."); }
    }

    private void loadDays() {
        days.clear();
        YamlConfiguration yaml = YamlConfiguration.loadConfiguration(new File(getDataFolder(), "rewards.yml"));
        ConfigurationSection section = yaml.getConfigurationSection("days");
        if (section == null) return;
        for (String key : section.getKeys(false)) {
            try {
                int number = Integer.parseInt(key);
                String dateText = section.getString(key + ".date");
                List<String> commands = section.getStringList(key + ".rewards");
                if (number < 1 || dateText == null || commands.isEmpty()) continue;
                days.put(number, new Day(number, LocalDate.parse(dateText), List.copyOf(commands)));
            } catch (Exception ex) { getLogger().warning("Skipping invalid reward day " + key + ": " + ex.getMessage()); }
        }
    }

    private synchronized void openDatabase() throws SQLException {
        if (connection != null && !connection.isClosed()) return;
        getDataFolder().mkdirs();
        connection = DriverManager.getConnection("jdbc:sqlite:" + new File(getDataFolder(), "advent.db").getAbsolutePath());
        try (Statement st = connection.createStatement()) {
            st.execute("PRAGMA journal_mode=WAL");
            st.execute("PRAGMA busy_timeout=5000");
            st.executeUpdate("CREATE TABLE IF NOT EXISTS claims (uuid TEXT NOT NULL, day INTEGER NOT NULL, claimed_at TEXT NOT NULL, PRIMARY KEY(uuid, day))");
        }
    }

    private synchronized boolean isClaimed(UUID uuid, int day) throws SQLException {
        try (PreparedStatement ps = connection.prepareStatement("SELECT 1 FROM claims WHERE uuid=? AND day=?")) {
            ps.setString(1, uuid.toString()); ps.setInt(2, day);
            try (ResultSet rs = ps.executeQuery()) { return rs.next(); }
        }
    }

    private synchronized boolean saveClaim(UUID uuid, int day) throws SQLException {
        try (PreparedStatement ps = connection.prepareStatement("INSERT OR IGNORE INTO claims(uuid,day,claimed_at) VALUES(?,?,?)")) {
            ps.setString(1, uuid.toString()); ps.setInt(2, day); ps.setString(3, java.time.Instant.now().toString());
            return ps.executeUpdate() == 1;
        }
    }

    private synchronized Set<Integer> claimedDays(UUID uuid) throws SQLException {
        Set<Integer> result = new HashSet<>();
        try (PreparedStatement ps = connection.prepareStatement("SELECT day FROM claims WHERE uuid=?")) {
            ps.setString(1, uuid.toString());
            try (ResultSet rs = ps.executeQuery()) { while (rs.next()) result.add(rs.getInt(1)); }
        }
        return result;
    }

    private synchronized int claimCount(UUID uuid) throws SQLException {
        try (PreparedStatement ps = connection.prepareStatement("SELECT COUNT(*) FROM claims WHERE uuid=?")) {
            ps.setString(1, uuid.toString()); try (ResultSet rs = ps.executeQuery()) { return rs.next() ? rs.getInt(1) : 0; }
        }
    }

    private synchronized int resetClaims(UUID uuid) throws SQLException {
        try (PreparedStatement ps = connection.prepareStatement("DELETE FROM claims WHERE uuid=?")) {
            ps.setString(1, uuid.toString()); return ps.executeUpdate();
        }
    }

    private boolean isEventDate(LocalDate date) {
        return days.values().stream().anyMatch(d -> d.date().equals(date));
    }
    private Day today() { LocalDate now = LocalDate.now(zone); return days.values().stream().filter(d -> d.date().equals(now)).findFirst().orElse(null); }
    private String msg(String key) { return color(getConfig().getString("messages." + key, "&cMissing message: " + key)); }
    private static String color(String s) { return ChatColor.translateAlternateColorCodes('&', s == null ? "" : s); }
    private static ItemStack item(Material material, String name, List<String> lore) {
        ItemStack stack = new ItemStack(material);
        ItemMeta meta = stack.getItemMeta();
        meta.setDisplayName(color(name));
        meta.setLore(lore.stream().map(AdventCalendarPlugin::color).toList());
        stack.setItemMeta(meta);
        return stack;
    }
    private Material material(String path, Material fallback) {
        Material found = Material.matchMaterial(getConfig().getString(path, fallback.name()));
        return found == null ? fallback : found;
    }
    private List<String> rewardLore(Day day) {
        List<String> lines = new ArrayList<>();
        for (String command : day.commands()) {
            // Read the reward amount from the final command argument. The player
            // placeholder is deliberately never parsed as a number.
            String[] parts = command.trim().split("\\s+");
            if (parts.length < 2) continue;
            try {
                if (command.startsWith("eco give ") && parts.length >= 4) {
                    long amount = Long.parseLong(parts[parts.length - 1]);
                    lines.add("&a$" + String.format(Locale.US, "%,d", amount));
                } else if (command.startsWith("score add ") && parts.length >= 5) {
                    long amount = Long.parseLong(parts[parts.length - 1]);
                    lines.add("&e" + String.format(Locale.US, "%,d", amount) + " Embers");
                } else if (command.startsWith("crate givekey ") && parts.length >= 5) {
                    long amount = Long.parseLong(parts[parts.length - 1]);
                    lines.add("&b" + amount + "x " + parts[3] + " Key" + (amount == 1 ? "" : "s"));
                } else if (command.startsWith("kitgive ") && parts.length >= 4) {
                    lines.add("&d" + parts[2] + " Kit");
                }
            } catch (NumberFormatException ex) {
                getLogger().warning("Could not create Advent reward lore for day " + day.number() + ": " + command);
            }
        }
        return lines;
    }

    private void openCalendar(Player player) {
        if (connection == null) { player.sendMessage(msg("busy")); return; }
        UUID uuid = player.getUniqueId();
        Bukkit.getScheduler().runTaskAsynchronously(this, () -> {
            Set<Integer> claimedDays;
            try { claimedDays = claimedDays(uuid); }
            catch (SQLException ex) {
                getLogger().warning("Could not load Advent GUI claim data: " + ex.getMessage());
                Bukkit.getScheduler().runTask(this, () -> player.sendMessage(msg("error")));
                return;
            }
            Bukkit.getScheduler().runTask(this, () -> {
                if (player.isOnline()) renderCalendar(player, claimedDays);
            });
        });
    }

    private void renderCalendar(Player player, Set<Integer> claimedDays) {
        LocalDate now = LocalDate.now(zone);
        Inventory inv = Bukkit.createInventory(new AdventHolder(), 54, color(getConfig().getString("settings.inventory-title", "&8❄ &6&lRBST CHRISTMAS ADVENT &8❄")));
        ItemStack filler = item(material("gui.filler", Material.BLACK_STAINED_GLASS_PANE), " ", List.of());
        for (int i=0;i<54;i++) inv.setItem(i, filler);
        Material infoMat = material("gui.info-material", Material.NETHER_STAR);
        inv.setItem(getConfig().getInt("gui.info-slot", 4), item(infoMat, "&6&lCHRISTMAS ADVENT", List.of("&7December 6th - 24th", "", "&fClaim the reward for today's date.", "&cMissed days cannot be reclaimed.", "&7Your progress does not reset.")));
        List<Integer> slots = getConfig().getIntegerList("gui.day-slots");
        for (Day day : days.values()) {
            if (day.number() > slots.size()) continue;
            int slot = slots.get(day.number()-1);
            boolean claimed = claimedDays.contains(day.number());
            boolean available = day.date().equals(now);
            boolean expired = day.date().isBefore(now);
            Material mat = claimed ? material("gui.claimed", Material.EMERALD_BLOCK) : available ? material("gui.available", Material.LIME_GLAZED_TERRACOTTA) : expired ? material("gui.expired", Material.RED_STAINED_GLASS_PANE) : material("gui.upcoming", Material.GRAY_STAINED_GLASS_PANE);
            String status = claimed ? "&aCLAIMED" : available ? "&aAVAILABLE NOW" : expired ? "&cEXPIRED" : "&7LOCKED";
            List<String> lore = new ArrayList<>();
            lore.add("&7Date: &f" + day.date().format(DATE_FORMAT)); lore.add(""); lore.add("&6Rewards:");
            for (String line : rewardLore(day)) lore.add("&f• " + line);
            lore.add(""); lore.add("&7Status: " + status);
            if (available && !claimed) lore.add("&eClick to claim your reward!");
            else if (expired && !claimed) lore.add("&cThis day can no longer be claimed.");
            else if (!available && !expired && !claimed) lore.add("&7Available on " + day.date().format(DATE_FORMAT) + ".");
            inv.setItem(slot, item(mat, "&6&lDAY " + day.number() + " &8- &f" + day.date().format(DATE_FORMAT), lore));
            ItemMeta meta = inv.getItem(slot).getItemMeta(); meta.getPersistentDataContainer().set(dayKey, PersistentDataType.INTEGER, day.number()); inv.getItem(slot).setItemMeta(meta);
        }
        player.openInventory(inv);
    }

    private void beginClaim(Player player, int dayNumber) {
        Day day = days.get(dayNumber); LocalDate now = LocalDate.now(zone);
        if (day == null || !day.date().equals(now)) { player.sendMessage(msg("expired")); return; }
        if (!processing.add(player.getUniqueId())) { player.sendMessage(msg("busy")); return; }
        UUID uuid = player.getUniqueId();
        Bukkit.getScheduler().runTaskAsynchronously(this, () -> {
            boolean already;
            try { already = isClaimed(uuid, dayNumber); }
            catch (SQLException ex) { already = true; getLogger().severe("Claim lookup failed: " + ex.getMessage()); }
            boolean finalAlready = already;
            Bukkit.getScheduler().runTask(this, () -> {
                if (!player.isOnline()) { processing.remove(uuid); return; }
                if (finalAlready) { processing.remove(uuid); player.sendMessage(msg("already-claimed")); openCalendar(player); return; }
                // Commands are deliberately dispatched on the server thread. Bukkit command APIs are not async-safe.
                try {
                    for (String command : day.commands()) {
                        String rendered = command.replace("%player%", player.getName());
                        if (!Bukkit.dispatchCommand(Bukkit.getConsoleSender(), rendered))
                            getLogger().warning("Command returned false for Advent day " + dayNumber + ": " + rendered);
                    }
                    Bukkit.getScheduler().runTaskAsynchronously(this, () -> {
                        boolean saved = false;
                        try { saved = saveClaim(uuid, dayNumber); }
                        catch (SQLException ex) { getLogger().severe("Could not save claim for " + player.getName() + ": " + ex.getMessage()); }
                        boolean success = saved;
                        Bukkit.getScheduler().runTask(this, () -> {
                            processing.remove(uuid);
                            if (!player.isOnline()) return;
                            if (!success) { player.sendMessage(msg("error")); return; }
                            player.sendMessage(msg("claimed"));
                            String date = day.date().format(DateTimeFormatter.ofPattern("d' 'MMMM", Locale.UK));
                            Bukkit.broadcastMessage(color(getConfig().getString("messages.claimed-broadcast", "&e%player% claimed day %date%").replace("%player%", player.getName()).replace("%date%", date)));
                            openCalendar(player);
                        });
                    });
                } catch (Exception ex) {
                    processing.remove(uuid); getLogger().severe("Reward dispatch failed for " + player.getName() + ": " + ex.getMessage()); player.sendMessage(msg("error"));
                }
            });
        });
    }

    @EventHandler public void onClick(InventoryClickEvent event) {
        if (!(event.getView().getTopInventory().getHolder() instanceof AdventHolder)) return;
        event.setCancelled(true);
        if (!(event.getWhoClicked() instanceof Player player)) return;
        ItemStack clicked = event.getCurrentItem(); if (clicked == null || !clicked.hasItemMeta()) return;
        Integer day = clicked.getItemMeta().getPersistentDataContainer().get(dayKey, PersistentDataType.INTEGER);
        if (day != null) beginClaim(player, day);
    }
    @EventHandler public void onDrag(InventoryDragEvent event) {
        if (event.getView().getTopInventory().getHolder() instanceof AdventHolder) event.setCancelled(true);
    }

    @Override public boolean onCommand(CommandSender sender, Command command, String label, String[] args) {
        if (args.length == 0) {
            if (!(sender instanceof Player player)) { sender.sendMessage(msg("player-only")); return true; }
            openCalendar(player); return true;
        }
        if (!sender.hasPermission("rbstadvent.admin")) { sender.sendMessage(msg("no-permission")); return true; }
        switch (args[0].toLowerCase(Locale.ROOT)) {
            case "reload" -> {
                reloadConfig(); loadSettings(); loadDays(); sender.sendMessage(msg("reloaded"));
            }
            case "info" -> {
                if (args.length < 2) { sender.sendMessage(color("&cUsage: /advent info <player>")); return true; }
                OfflinePlayer target = Bukkit.getOfflinePlayer(args[1]);
                Bukkit.getScheduler().runTaskAsynchronously(this, () -> {
                    int count = 0; try { count = claimCount(target.getUniqueId()); } catch (SQLException ex) { getLogger().warning(ex.getMessage()); }
                    int result = count; Bukkit.getScheduler().runTask(this, () -> sender.sendMessage(color(getConfig().getString("messages.info").replace("%player%", args[1]).replace("%count%", String.valueOf(result)))));
                });
            }
            case "reset" -> {
                if (args.length < 2) { sender.sendMessage(color("&cUsage: /advent reset <player>")); return true; }
                OfflinePlayer target = Bukkit.getOfflinePlayer(args[1]);
                Bukkit.getScheduler().runTaskAsynchronously(this, () -> {
                    try { resetClaims(target.getUniqueId()); Bukkit.getScheduler().runTask(this, () -> sender.sendMessage(color(getConfig().getString("messages.reset").replace("%player%", args[1])))); }
                    catch (SQLException ex) { Bukkit.getScheduler().runTask(this, () -> sender.sendMessage(msg("error"))); }
                });
            }
            default -> sender.sendMessage(color("&e/advent &7- Open calendar\n&e/advent reload &7- Reload configuration\n&e/advent info <player> &7- View claims\n&e/advent reset <player> &7- Reset claims"));
        }
        return true;
    }

    private static final class AdventHolder implements InventoryHolder {
        @Override public Inventory getInventory() { return null; }
    }
}
