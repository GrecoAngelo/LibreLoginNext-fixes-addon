package dev.custom.limbopos;

import org.bukkit.Bukkit;
import org.bukkit.Location;
import org.bukkit.World;
import org.bukkit.configuration.ConfigurationSection;
import org.bukkit.configuration.file.YamlConfiguration;
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.Listener;
import org.bukkit.event.player.PlayerChangedWorldEvent;
import org.bukkit.event.player.PlayerJoinEvent;
import org.bukkit.event.player.PlayerQuitEvent;
import org.spigotmc.event.player.PlayerSpawnLocationEvent;

import java.io.File;
import java.io.IOException;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Core fix.
 *
 * LibreLogin Next (like most limbo-based auth plugins) always places an
 * unauthenticated player at the limbo world's spawn point on join - it does
 * not remember where they were standing in limbo before they disconnected.
 *
 * The listener keeps limbo positions in memory and persists each player's
 * last non-limbo location, restoring it after they leave limbo.
 *
 * This does not call any LibreLogin Next API directly, so it keeps working
 * even across LibreLogin Next updates as long as the limbo world names in
 * config.yml still match LibreLogin Next's own "limbo" list.
 */
public class LimboPositionListener implements Listener {

    private final LimboPositionFix plugin;
    private final Map<UUID, Location> savedLimboLocations = new ConcurrentHashMap<>();
    private final Map<UUID, SavedLocation> savedGameLocations = new ConcurrentHashMap<>();
    private final File locationsFile;
    private List<String> limboWorlds;
    private long restoreDelayTicks;

    public LimboPositionListener(LimboPositionFix plugin) {
        this.plugin = plugin;
        this.locationsFile = new File(plugin.getDataFolder(), "locations.yml");
        reloadSettings();
        loadGameLocations();
    }

    public void reloadSettings() {
        this.limboWorlds = plugin.getLimboWorlds();
        this.restoreDelayTicks = plugin.getRestoreDelayTicks();
    }

    public void clearAll() {
        saveGameLocations();
        savedLimboLocations.clear();
        savedGameLocations.clear();
    }

    private boolean isLimboWorld(String worldName) {
        return limboWorlds.stream().anyMatch(w -> w.equalsIgnoreCase(worldName));
    }

    @EventHandler(priority = EventPriority.LOWEST)
    public void onSpawnLocation(PlayerSpawnLocationEvent event) {
        // Capture the normal saved spawn before LibreLogin changes it to limbo at HIGHEST priority.
        Location initialLocation = event.getSpawnLocation();
        World world = initialLocation.getWorld();
        if (world == null || isLimboWorld(world.getName())) {
            return;
        }

        UUID uuid = event.getPlayer().getUniqueId();
        savedGameLocations.put(uuid, SavedLocation.from(initialLocation));
        saveGameLocations();
        plugin.getLogger().fine("Captured pre-auth game location for " + event.getPlayer().getName());
    }

    @EventHandler(priority = EventPriority.MONITOR)
    public void onQuit(PlayerQuitEvent event) {
        Player player = event.getPlayer();
        String worldName = player.getWorld().getName();

        if (isLimboWorld(worldName)) {
            savedLimboLocations.put(player.getUniqueId(), player.getLocation().clone());
            plugin.getLogger().fine("Saved limbo location for " + player.getName());
        } else {
            savedGameLocations.put(player.getUniqueId(), SavedLocation.from(player.getLocation()));
            saveGameLocations();
            plugin.getLogger().fine("Saved game location for " + player.getName());
        }
    }

    @EventHandler(priority = EventPriority.MONITOR)
    public void onJoin(PlayerJoinEvent event) {
        Player player = event.getPlayer();
        UUID uuid = player.getUniqueId();

        if (!savedLimboLocations.containsKey(uuid)) {
            return;
        }

        // Wait a couple of ticks so this runs AFTER LibreLogin Next's own
        // teleport-to-limbo-spawn on join, so we overwrite it rather than
        // get overwritten by it.
        Bukkit.getScheduler().runTaskLater(plugin, () -> {
            if (!player.isOnline()) {
                return;
            }

            Location saved = savedLimboLocations.get(uuid);
            if (saved == null) {
                return;
            }

            String currentWorld = player.getWorld().getName();

            // Only restore if the player is still sitting in a limbo world
            // (i.e. still unauthenticated). If LibreLogin Next already sent
            // them to the real lobby (fast autologin, premium, etc.) do
            // nothing and let onChangedWorld below clean up the entry.
            if (isLimboWorld(currentWorld) && saved.getWorld() != null
                    && saved.getWorld().getName().equalsIgnoreCase(currentWorld)) {
                player.teleport(saved);
                plugin.getLogger().fine("Restored limbo location for " + player.getName());
            }
        }, restoreDelayTicks);
    }

    @EventHandler(priority = EventPriority.MONITOR)
    public void onChangedWorld(PlayerChangedWorldEvent event) {
        Player player = event.getPlayer();
        String fromWorld = event.getFrom().getName();
        String toWorld = player.getWorld().getName();

        // Leaving limbo means authentication completed; restore their last game location.
        if (isLimboWorld(fromWorld) && !isLimboWorld(toWorld)) {
            savedLimboLocations.remove(player.getUniqueId());
            plugin.getLogger().fine("Cleared limbo location for " + player.getName());
            Bukkit.getScheduler().runTaskLater(plugin, () -> restoreGameLocation(player), restoreDelayTicks);
        }
    }

    private void restoreGameLocation(Player player) {
        if (!player.isOnline() || isLimboWorld(player.getWorld().getName())) {
            return;
        }

        SavedLocation saved = savedGameLocations.get(player.getUniqueId());
        if (saved == null) {
            return;
        }

        World world = Bukkit.getWorld(saved.worldName());
        if (world == null) {
            plugin.getLogger().warning("Cannot restore last location for " + player.getName()
                    + ": world '" + saved.worldName() + "' is not loaded");
            return;
        }

        if (!player.teleport(saved.toLocation(world))) {
            plugin.getLogger().warning("Could not restore last location for " + player.getName());
            return;
        }
        plugin.getLogger().fine("Restored last game location for " + player.getName());
    }

    private void loadGameLocations() {
        if (!locationsFile.isFile()) {
            return;
        }

        YamlConfiguration data = YamlConfiguration.loadConfiguration(locationsFile);
        ConfigurationSection players = data.getConfigurationSection("players");
        if (players == null) {
            return;
        }

        for (String id : players.getKeys(false)) {
            try {
                UUID uuid = UUID.fromString(id);
                String path = "players." + id;
                String world = data.getString(path + ".world");
                if (world == null || !data.contains(path + ".x") || !data.contains(path + ".y")
                        || !data.contains(path + ".z")) {
                    plugin.getLogger().warning("Skipping incomplete saved location for player " + id);
                    continue;
                }

                savedGameLocations.put(uuid, new SavedLocation(
                        world,
                        data.getDouble(path + ".x"),
                        data.getDouble(path + ".y"),
                        data.getDouble(path + ".z"),
                        (float) data.getDouble(path + ".yaw"),
                        (float) data.getDouble(path + ".pitch")
                ));
            } catch (IllegalArgumentException exception) {
                plugin.getLogger().warning("Skipping saved location with invalid player UUID: " + id);
            }
        }
    }

    private void saveGameLocations() {
        YamlConfiguration data = new YamlConfiguration();
        for (Map.Entry<UUID, SavedLocation> entry : savedGameLocations.entrySet()) {
            String path = "players." + entry.getKey();
            SavedLocation location = entry.getValue();
            data.set(path + ".world", location.worldName());
            data.set(path + ".x", location.x());
            data.set(path + ".y", location.y());
            data.set(path + ".z", location.z());
            data.set(path + ".yaw", location.yaw());
            data.set(path + ".pitch", location.pitch());
        }

        try {
            data.save(locationsFile);
        } catch (IOException exception) {
            plugin.getLogger().severe("Could not save player locations: " + exception.getMessage());
        }
    }

    private record SavedLocation(String worldName, double x, double y, double z, float yaw, float pitch) {
        private static SavedLocation from(Location location) {
            return new SavedLocation(
                    location.getWorld().getName(),
                    location.getX(),
                    location.getY(),
                    location.getZ(),
                    location.getYaw(),
                    location.getPitch()
            );
        }

        private Location toLocation(World world) {
            return new Location(world, x, y, z, yaw, pitch);
        }
    }
}
