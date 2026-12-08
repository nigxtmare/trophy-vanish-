package dev.codex.trophyvanish;

import org.bukkit.ChatColor;
import org.bukkit.Location;
import org.bukkit.Material;
import org.bukkit.NamespacedKey;
import org.bukkit.SoundCategory;
import org.bukkit.command.Command;
import org.bukkit.command.CommandSender;
import org.bukkit.command.TabExecutor;
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.Listener;
import org.bukkit.event.block.Action;
import org.bukkit.event.player.PlayerInteractEntityEvent;
import org.bukkit.event.player.PlayerInteractEvent;
import org.bukkit.event.player.PlayerJoinEvent;
import org.bukkit.event.player.PlayerQuitEvent;
import org.bukkit.inventory.EquipmentSlot;
import org.bukkit.inventory.ItemStack;
import org.bukkit.inventory.meta.ItemMeta;
import org.bukkit.persistence.PersistentDataContainer;
import org.bukkit.persistence.PersistentDataType;
import org.bukkit.plugin.java.JavaPlugin;
import org.bukkit.potion.PotionEffect;
import org.bukkit.potion.PotionEffectType;
import org.bukkit.scheduler.BukkitTask;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;

/**
 * Trophy of Vanishing.
 * Right-click the trophy to turn invisible. A cooldown stops repeat use.
 *
 * Sounds (all vanilla, no resource pack needed):
 *   use          -> XP orb ding
 *   cooldown     -> villager "no"
 *   ready again  -> beacon activate
 */
public class TrophyVanishPlugin extends JavaPlugin implements Listener, TabExecutor {

    private static final long MAX_CONFIG_SECONDS = 86_400L; // 24 hours

    private NamespacedKey trophyKey;
    private NamespacedKey cooldownKey;
    private Material trophyMaterial = Material.NETHER_STAR;

    private final Map<UUID, BukkitTask> readyTasks = new HashMap<>();

    @Override
    public void onEnable() {
        saveDefaultConfig();
        // An older config.yml from a previous version won't have the new
        // sounds / item-model settings, so fill in anything that's missing.
        getConfig().options().copyDefaults(true);
        saveConfig();
        trophyKey = new NamespacedKey(this, "trophy_item");
        cooldownKey = new NamespacedKey(this, "trophy_cooldown_until");
        loadTrophyMaterial();

        getServer().getPluginManager().registerEvents(this, this);
        if (getCommand("trophy") != null) {
            getCommand("trophy").setExecutor(this);
            getCommand("trophy").setTabCompleter(this);
        }
        getLogger().info("TrophyVanish is ready. Players can use /trophy to get the trophy.");
    }

    @Override
    public void onDisable() {
        readyTasks.values().forEach(BukkitTask::cancel);
        readyTasks.clear();
    }

    private void loadTrophyMaterial() {
        String name = getConfig().getString("trophy.material", "NETHER_STAR");
        Material parsed = Material.matchMaterial(name == null ? "" : name);
        if (parsed == null || parsed.isAir() || !parsed.isItem()) {
            getLogger().warning("Unknown trophy material '" + name + "'; using NETHER_STAR.");
            parsed = Material.NETHER_STAR;
        }
        trophyMaterial = parsed;
    }

    // ------------------------------------------------------------------
    // Events
    // ------------------------------------------------------------------

    @EventHandler(priority = EventPriority.HIGHEST, ignoreCancelled = true)
    public void onRightClick(PlayerInteractEvent event) {
        if (event.getHand() != EquipmentSlot.HAND) {
            return;
        }
        Action action = event.getAction();
        if (action != Action.RIGHT_CLICK_AIR && action != Action.RIGHT_CLICK_BLOCK) {
            return;
        }
        if (!isTrophy(event.getItem())) {
            return;
        }
        event.setCancelled(true);
        useTrophy(event.getPlayer());
    }

    /** Right-clicking a villager/mob/etc. with the trophy should still use it. */
    @EventHandler(priority = EventPriority.HIGHEST, ignoreCancelled = true)
    public void onRightClickEntity(PlayerInteractEntityEvent event) {
        if (event.getHand() != EquipmentSlot.HAND) {
            return;
        }
        Player player = event.getPlayer();
        if (!isTrophy(player.getInventory().getItemInMainHand())) {
            return;
        }
        event.setCancelled(true);
        useTrophy(player);
    }

    @EventHandler
    public void onPlayerJoin(PlayerJoinEvent event) {
        Player player = event.getPlayer();
        long until = getCooldownUntil(player);
        if (until <= 0L) {
            return;
        }
        if (until > System.currentTimeMillis()) {
            scheduleReadyNotice(player, until);
        } else {
            // Cooldown finished while they were offline: just clear it quietly.
            player.getPersistentDataContainer().remove(cooldownKey);
        }
    }

    @EventHandler
    public void onPlayerQuit(PlayerQuitEvent event) {
        BukkitTask task = readyTasks.remove(event.getPlayer().getUniqueId());
        if (task != null) {
            task.cancel();
        }
    }

    // ------------------------------------------------------------------
    // Trophy use
    // ------------------------------------------------------------------

    private void useTrophy(Player player) {
        long now = System.currentTimeMillis();
        long until = getCooldownUntil(player);

        // On cooldown (can still be invisible from the last use) -> villager "no".
        if (until > now) {
            playConfiguredSound(player, "cooldown");
            long secondsLeft = (until - now + 999L) / 1000L;
            player.sendMessage(message("messages.cooldown",
                    "&cTrophy is recharging. Try again in &f{time}&c.")
                    .replace("{time}", formatTime(secondsLeft)));
            return;
        }

        long durationSeconds = configuredSeconds("effect-duration-seconds", 600L);
        long cooldownSeconds = configuredSeconds("cooldown-seconds", 300L);
        int durationTicks = (int) Math.min(durationSeconds * 20L, Integer.MAX_VALUE);

        player.addPotionEffect(new PotionEffect(
                PotionEffectType.INVISIBILITY, durationTicks, 0, false, false, true));

        long newUntil = now + cooldownSeconds * 1000L;
        player.getPersistentDataContainer().set(cooldownKey, PersistentDataType.LONG, newUntil);
        scheduleReadyNotice(player, newUntil);

        // XP ding.
        playConfiguredSound(player, "activate");
        player.sendMessage(message("messages.activated", "&aYou vanished for &f{duration}&a.")
                .replace("{duration}", formatTime(durationSeconds)));
    }

    private void scheduleReadyNotice(Player player, long until) {
        UUID id = player.getUniqueId();
        BukkitTask old = readyTasks.remove(id);
        if (old != null) {
            old.cancel();
        }

        long delayMillis = Math.max(0L, until - System.currentTimeMillis());
        long delayTicks = Math.max(1L, (delayMillis + 49L) / 50L);

        BukkitTask task = getServer().getScheduler().runTaskLater(this, () -> {
            readyTasks.remove(id);
            if (!player.isOnline()) {
                return;
            }
            // Only notify if this is still the cooldown we scheduled for
            // (an admin reset or a newer use would have changed it).
            if (getCooldownUntil(player) != until) {
                return;
            }
            player.getPersistentDataContainer().remove(cooldownKey);
            // Beacon activate.
            playConfiguredSound(player, "ready");
            player.sendMessage(message("messages.ready",
                    "&aYour Trophy of Vanishing is recharged and ready to use!"));
        }, delayTicks);
        readyTasks.put(id, task);
    }

    private long getCooldownUntil(Player player) {
        PersistentDataContainer data = player.getPersistentDataContainer();
        return data.getOrDefault(cooldownKey, PersistentDataType.LONG, 0L);
    }

    private void clearCooldown(Player player) {
        player.getPersistentDataContainer().remove(cooldownKey);
        BukkitTask task = readyTasks.remove(player.getUniqueId());
        if (task != null) {
            task.cancel();
        }
    }

    // ------------------------------------------------------------------
    // Sounds
    // ------------------------------------------------------------------

    /** Plays a sound from config.yml (sounds.<name>) to this player only. */
    private void playConfiguredSound(Player player, String name) {
        String base = "sounds." + name + ".";
        String key = getConfig().getString(base + "sound", "");
        if (key == null || key.isBlank()) {
            return;
        }
        float volume = (float) getConfig().getDouble(base + "volume", 1.0);
        float pitch = (float) getConfig().getDouble(base + "pitch", 1.0);
        Location loc = player.getLocation();
        player.playSound(loc, key.trim().toLowerCase(Locale.ROOT), SoundCategory.PLAYERS, volume, pitch);
    }

    // ------------------------------------------------------------------
    // Item
    // ------------------------------------------------------------------

    private boolean isTrophy(ItemStack item) {
        if (item == null || item.getType() != trophyMaterial || !item.hasItemMeta()) {
            return false;
        }
        ItemMeta meta = item.getItemMeta();
        return meta != null
                && meta.getPersistentDataContainer().has(trophyKey, PersistentDataType.BYTE);
    }

    private ItemStack createTrophy() {
        ItemStack item = new ItemStack(trophyMaterial);
        ItemMeta meta = item.getItemMeta();
        if (meta == null) {
            return item;
        }
        meta.setDisplayName(color(getConfig().getString("trophy.name", "&6&lTrophy of Vanishing")));

        List<String> lore = new ArrayList<>();
        for (String line : getConfig().getStringList("trophy.lore")) {
            lore.add(color(line));
        }
        meta.setLore(lore);

        // Optional custom look (needs the texture resource pack).
        String model = getConfig().getString("trophy.item-model", "");
        if (model != null && !model.isBlank()) {
            NamespacedKey modelKey = NamespacedKey.fromString(model.trim().toLowerCase(Locale.ROOT));
            if (modelKey != null) {
                meta.setItemModel(modelKey);
            } else {
                getLogger().warning("trophy.item-model '" + model + "' is not a valid key.");
            }
        }

        meta.getPersistentDataContainer().set(trophyKey, PersistentDataType.BYTE, (byte) 1);
        item.setItemMeta(meta);
        return item;
    }

    private void giveTrophy(Player target) {
        Map<Integer, ItemStack> leftovers = target.getInventory().addItem(createTrophy());
        for (ItemStack leftover : leftovers.values()) {
            target.getWorld().dropItemNaturally(target.getLocation(), leftover);
        }
        target.sendMessage(message("messages.received", "&6You received a Trophy of Vanishing."));
    }

    // ------------------------------------------------------------------
    // Commands
    // ------------------------------------------------------------------

    @Override
    public boolean onCommand(CommandSender sender, Command command, String label, String[] args) {
        if (args.length == 0) {
            if (!(sender instanceof Player player)) {
                sender.sendMessage("Only a player can use /trophy without a target.");
                return true;
            }
            if (!sender.hasPermission("trophyvanish.use")) {
                sender.sendMessage(color("&cYou don't have permission to use this command."));
                return true;
            }
            giveTrophy(player);
            return true;
        }

        if (args[0].equalsIgnoreCase("give")) {
            if (!sender.hasPermission("trophyvanish.give")) {
                sender.sendMessage(color("&cYou don't have permission to give trophies."));
                return true;
            }
            if (args.length < 2) {
                sender.sendMessage(color("&eUsage: /trophy give <player>"));
                return true;
            }
            Player target = getServer().getPlayerExact(args[1]);
            if (target == null) {
                sender.sendMessage(color("&cThat player is not online."));
                return true;
            }
            giveTrophy(target);
            sender.sendMessage(color("&aGave a trophy to &f" + target.getName() + "&a."));
            return true;
        }

        if (args[0].equalsIgnoreCase("reset")) {
            if (!sender.hasPermission("trophyvanish.reset")) {
                sender.sendMessage(color("&cYou don't have permission to reset trophy cooldowns."));
                return true;
            }
            Player target;
            if (args.length >= 2) {
                target = getServer().getPlayerExact(args[1]);
                if (target == null) {
                    sender.sendMessage(color("&cThat player is not online."));
                    return true;
                }
            } else if (sender instanceof Player self) {
                target = self;
            } else {
                sender.sendMessage(color("&eUsage: /trophy reset <player>"));
                return true;
            }
            clearCooldown(target);
            if (target.equals(sender)) {
                sender.sendMessage(color("&aYour Trophy of Vanishing cooldown has been cleared."));
            } else {
                sender.sendMessage(color("&aCleared the Trophy of Vanishing cooldown for &f"
                        + target.getName() + "&a."));
                target.sendMessage(color("&aYour Trophy of Vanishing cooldown has been cleared."));
            }
            return true;
        }

        sender.sendMessage(color("&eUsage: /trophy [give <player> | reset [player]]"));
        return true;
    }

    @Override
    public List<String> onTabComplete(CommandSender sender, Command command, String alias, String[] args) {
        List<String> out = new ArrayList<>();
        if (args.length == 1) {
            if (sender.hasPermission("trophyvanish.give")) out.add("give");
            if (sender.hasPermission("trophyvanish.reset")) out.add("reset");
            out.removeIf(s -> !s.startsWith(args[0].toLowerCase(Locale.ROOT)));
        } else if (args.length == 2
                && (args[0].equalsIgnoreCase("give") || args[0].equalsIgnoreCase("reset"))) {
            for (Player p : getServer().getOnlinePlayers()) {
                if (p.getName().toLowerCase(Locale.ROOT).startsWith(args[1].toLowerCase(Locale.ROOT))) {
                    out.add(p.getName());
                }
            }
        }
        return out;
    }

    // ------------------------------------------------------------------
    // Helpers
    // ------------------------------------------------------------------

    private long configuredSeconds(String path, long defaultValue) {
        long seconds = getConfig().getLong(path, defaultValue);
        return Math.max(1L, Math.min(seconds, MAX_CONFIG_SECONDS));
    }

    private String message(String path, String fallback) {
        return color(getConfig().getString(path, fallback));
    }

    private String color(String text) {
        return ChatColor.translateAlternateColorCodes('&', text == null ? "" : text);
    }

    private String formatTime(long totalSeconds) {
        long minutes = totalSeconds / 60L;
        long seconds = totalSeconds % 60L;
        return String.format(Locale.ROOT, "%d:%02d", minutes, seconds);
    }
}
