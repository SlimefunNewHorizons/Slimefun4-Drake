package me.mrCookieSlime.Slimefun.api;

import io.github.thebusybiscuit.slimefun4.storage.backend.SfStores;
import java.io.BufferedWriter;
import java.io.File;
import java.io.FileWriter;
import java.io.IOException;
import java.io.PrintWriter;
import java.io.StringWriter;
import java.nio.file.Files;
import java.nio.file.StandardCopyOption;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.logging.Level;
import java.util.logging.Logger;

import javax.annotation.Nonnull;
import javax.annotation.Nullable;
import javax.annotation.ParametersAreNonnullByDefault;

import org.apache.commons.lang.Validate;
import org.bukkit.Bukkit;
import org.bukkit.Chunk;
import org.bukkit.Location;
import org.bukkit.World;
import org.bukkit.block.Block;
import org.bukkit.configuration.file.FileConfiguration;
import org.bukkit.configuration.file.YamlConfiguration;
import org.bukkit.entity.HumanEntity;
import org.bukkit.inventory.ItemStack;

import com.google.common.collect.ImmutableMap;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.google.gson.stream.JsonWriter;

import io.github.bakedlibs.dough.common.CommonPatterns;
import io.github.thebusybiscuit.slimefun4.api.items.SlimefunItem;
import io.github.thebusybiscuit.slimefun4.implementation.Slimefun;
import io.github.thebusybiscuit.slimefun4.utils.NumberUtils;

import me.mrCookieSlime.CSCoreLibPlugin.Configuration.Config;
import me.mrCookieSlime.Slimefun.api.inventory.BlockMenu;
import me.mrCookieSlime.Slimefun.api.inventory.BlockMenuPreset;
import me.mrCookieSlime.Slimefun.api.inventory.UniversalBlockMenu;

// This class really needs a VERY big overhaul
public class BlockStorage {

    private static final String PATH_BLOCKS = "data-storage/Slimefun/stored-blocks/";
    private static final String PATH_CHUNKS = "data-storage/Slimefun/stored-chunks/";
    private static final String PATH_INVENTORIES = "data-storage/Slimefun/stored-inventories/";

    private static final EmptyBlockData emptyBlockData = new EmptyBlockData();

    private final World world;
    private final Map<Location, Config> storage = new ConcurrentHashMap<>();
    private final ChunkLocationIndex locationsByChunk = new ChunkLocationIndex();
    private final Map<Location, BlockMenu> inventories = new ConcurrentHashMap<>();
    private final Map<String, Config> blocksCache = new ConcurrentHashMap<>();
    private final Object blocksCacheLock = new Object();
    private final Map<Location, LoadedBlockSource> blockSources = new HashMap<>();
    private final Set<LoadedBlockSource> compactedSources = new HashSet<>();

    private static int chunkChanges = 0;
    private static boolean universalInventoriesLoaded = false;

    private int changes = 0;
    private AtomicBoolean isMarkedForRemoval = new AtomicBoolean(false);

    @Nullable
    public static BlockStorage getStorage(@Nonnull World world) {
        return Slimefun.getRegistry().getWorlds().get(world.getName());
    }

    @Nonnull
    public static BlockStorage getOrCreate(@Nonnull World world) {
        BlockStorage storage = Slimefun.getRegistry().getWorlds().get(world.getName());

        if (storage == null) {
            return new BlockStorage(world);
        } else {
            return storage;
        }
    }

    private static String serializeLocation(Location l) {
        return l.getWorld().getName() + ';' + l.getBlockX() + ';' + l.getBlockY() + ';' + l.getBlockZ();
    }

    private static String serializeChunk(World world, int x, int z) {
        return world.getName() + ";Chunk;" + x + ';' + z;
    }

    private static Location deserializeLocation(String l) {
        try {
            String[] components = CommonPatterns.SEMICOLON.split(l);
            if (components.length != 4) {
                return null;
            }

            World w = Bukkit.getWorld(components[0]);

            if (w != null) {
                return new Location(w, Integer.parseInt(components[1]), Integer.parseInt(components[2]), Integer.parseInt(components[3]));
            }
        } catch (NumberFormatException x) {
            Slimefun.logger().log(Level.WARNING, "Could not parse Number", x);
        }
        return null;
    }

    public BlockStorage(World w) {
        this.world = w;

        if (world.getName().indexOf('.') != -1) {
            throw new IllegalArgumentException("Slimefun cannot deal with World names that contain a dot: " + w.getName());
        }

        if (Slimefun.getRegistry().getWorlds().containsKey(w.getName())) {
            // Cancel the loading process if the world was already loaded
            return;
        }

        Slimefun.logger().log(Level.INFO, "Loading Blocks for World \"{0}\"", w.getName());
        Slimefun.logger().log(Level.INFO, "This may take a long time...");

        File dir = new File(PATH_BLOCKS + w.getName());
        loadBlocks(dir);

        loadChunks();

        // TODO: properly support loading inventories within unit tests
        if (!Slimefun.instance().isUnitTest()) {
            loadInventories();
        }
        Slimefun.getRegistry().getWorlds().put(world.getName(), this);
    }

    private void loadBlocks(File directory) {
        java.util.List<Map.Entry<String, String>> found = new ArrayList<>();
        SfStores.get().forEach(directory.getPath().replace('\\', '/'), (name, content) -> found.add(Map.entry(name, content)));
        long total = found.size();
        long start = System.currentTimeMillis();
        long done = 0;
        long timestamp = System.currentTimeMillis();
        long totalBlocks = 0;
        int delay = Slimefun.getCfg().getInt("URID.info-delay");

        try {
            for (Map.Entry<String, String> entry : found) {
                File file = new File(directory, entry.getKey());
                if (file.getName().equals("null.sfb")) {
                    Slimefun.logger().log(Level.WARNING, "File with corrupted blocks detected!");
                    Slimefun.logger().log(Level.WARNING, "Slimefun will simply skip this File, you should look inside though!");
                    Slimefun.logger().log(Level.WARNING, file.getPath());
                } else if (file.getName().endsWith(".sfb")) {
                    if (timestamp + delay < System.currentTimeMillis()) {
                        int progress = Math.round((((done * 100.0F) / total) * 100.0F) / 100.0F);
                        Slimefun.logger().log(Level.INFO, "Loading Blocks... {0}% done (\"{1}\")", new Object[] { progress, world.getName() });
                        timestamp = System.currentTimeMillis();
                    }

                    YamlConfiguration cfg = new YamlConfiguration();
                    try {
                        cfg.loadFromString(entry.getValue());
                    } catch (org.bukkit.configuration.InvalidConfigurationException x) {
                        Slimefun.logger().log(Level.WARNING, "Fichero de bloques ilegible: " + file.getName());
                        continue;
                    }

                    for (String key : cfg.getKeys(false)) {
                        loadBlock(file, cfg, key);
                        totalBlocks++;
                    }

                    done++;
                }
            }
            compactDuplicateFiles();
        } finally {
            long time = (System.currentTimeMillis() - start);
            Slimefun.logger().log(Level.INFO, "Loading Blocks... 100% (FINISHED - {0}ms)", time);
            Slimefun.logger().log(Level.INFO, "Loaded a total of {0} Blocks for World \"{1}\"", new Object[] { totalBlocks, world.getName() });

            if (totalBlocks > 0) {
                Slimefun.logger().log(Level.INFO, "Avg: {0}ms/Block", NumberUtils.roundDecimalNumber((double) time / (double) totalBlocks));
            }
        }
    }

    private void loadBlock(File file, FileConfiguration cfg, String key) {
        Location l = deserializeLocation(key);

        if (l == null) {
            // That location was malformed, we will skip this one
            return;
        }

        try {
            String json = cfg.getString(key);
            Config blockInfo = parseBlockInfo(l, json);

            if (blockInfo != null && blockInfo.contains("id")) {
                Config existing = storage.putIfAbsent(l, blockInfo);

                if (existing != null) {
                    /*
                     * Two different .sfb files claim ownership of the same block location.
                     * Instead of silently discarding data, we apply a "richest-data-wins"
                     * strategy: the Config with more keys (i.e. more stored state) is kept.
                     * The loser is written to a recovery log so an admin can inspect it.
                     */
                    resolveDuplicateBlock(l, file, cfg, key, blockInfo, existing);
                    return;
                }

                indexLocation(l);

                blockSources.put(l, new LoadedBlockSource(file, cfg, key));

                String fileName = file.getName().replace(".sfb", "");

                if (Slimefun.getRegistry().getTickerBlocks().contains(fileName)) {
                    Slimefun.getTickerTask().enableTicker(l);
                }
            }
        } catch (Exception x) {
            Slimefun.logger().log(Level.WARNING, x, () -> "Failed to load " + file.getName() + '(' + key + ") for Slimefun " + Slimefun.getVersion());
        }
    }

    /**
     * Resolves a duplicate-block conflict by keeping whichever {@link Config} has more keys
     * ("richest-data-wins") and appending the losing entry to a human-readable recovery log.
     *
     * @param l         the conflicting {@link Location}
     * @param incoming  the newly-parsed block data that was NOT yet stored
     * @param resident  the block data already present in {@link #storage}
     */
    private void resolveDuplicateBlock(Location l, File incomingFile, FileConfiguration incomingFileConfig, String incomingKey, Config incoming, Config resident) {
        String incomingId = incoming.getString("id");
        String residentId = resident.getString("id");

        int incomingKeys = incoming.getKeys() != null ? incoming.getKeys().size() : 0;
        int residentKeys = resident.getKeys() != null ? resident.getKeys().size() : 0;

        // "Richest-data-wins": the block with more stored keys survives.
        // If equal, prefer the one already in storage (no change needed).
        boolean replaceResident = incomingKeys > residentKeys;

        Config winner = replaceResident ? incoming : resident;
        Config loser  = replaceResident ? resident : incoming;
        String winnerId = winner.getString("id");
        String loserId  = loser.getString("id");

        if (replaceResident) {
            storage.put(l, incoming);
            LoadedBlockSource previousSource = blockSources.put(l, new LoadedBlockSource(incomingFile, incomingFileConfig, incomingKey));
            if (previousSource != null) {
                previousSource.configuration().set(previousSource.key(), null);
                compactedSources.add(previousSource);
            }
        } else {
            incomingFileConfig.set(incomingKey, null);
            compactedSources.add(new LoadedBlockSource(incomingFile, incomingFileConfig, incomingKey));
        }

        // Always warn so it shows up in DrakesCraft Monitor's WARN summary
        if (Slimefun.getRegistry().logDuplicateBlockEntries()) {
            Slimefun.logger().log(Level.WARNING,
                "[DuplicateBlock] Conflict @ {0,number,#},{1,number,#},{2,number,#}: keeping {3} ({4} keys) over {5} ({6} keys)",
                new Object[] {
                    l.getBlockX(), l.getBlockY(), l.getBlockZ(),
                    winnerId, (replaceResident ? incomingKeys : residentKeys),
                    loserId,  (replaceResident ? residentKeys : incomingKeys)
                });
        }

        // Persist the losing entry to a recovery log for admin inspection
        writeDuplicateRecoveryLog(l, loserId, loser, winnerId);
    }

    private void compactDuplicateFiles() {
        Set<FileConfiguration> configurations = new HashSet<>();
        for (LoadedBlockSource source : compactedSources) {
            configurations.add(source.configuration());
        }

        for (FileConfiguration configuration : configurations) {
            if (!(configuration instanceof YamlConfiguration yaml)) {
                continue;
            }

            File file = compactedSources.stream()
                    .filter(source -> source.configuration() == configuration)
                    .findFirst()
                    .map(LoadedBlockSource::file)
                    .orElse(null);
            if (file == null) {
                continue;
            }

            try {
                SfStores.get().write(file.getPath().replace('\\', '/'), yaml.saveToString());
                Slimefun.logger().log(Level.INFO, "[DuplicateBlock] Compacted stale entries in {0}", file.getName());
            } catch (IOException ex) {
                Slimefun.logger().log(Level.SEVERE, ex, () -> "Could not compact duplicate BlockStorage file " + file.getName());
            }
        }
        compactedSources.clear();
    }

    private record LoadedBlockSource(File file, FileConfiguration configuration, String key) {
    }

    /**
     * Appends a lost duplicate-block entry to
     * {@code data-storage/Slimefun/duplicate-recovery/<world>.log} so that
     * server admins can manually inspect and recover data if needed.
     */
    private void writeDuplicateRecoveryLog(Location l, String loserId, Config loserData, String winnerId) {
        try {
            File recoveryDir = new File("data-storage/Slimefun/duplicate-recovery");
            if (!recoveryDir.exists()) {
                recoveryDir.mkdirs();
            }

            File logFile = new File(recoveryDir, world.getName() + ".log");
            String timestamp = LocalDateTime.now().format(DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss"));

            try (PrintWriter pw = new PrintWriter(new BufferedWriter(new FileWriter(logFile, true)))) {
                pw.println("[" + timestamp + "] DUPLICATE @ " + l.getBlockX() + "," + l.getBlockY() + "," + l.getBlockZ());
                pw.println("  KEPT    : " + winnerId);
                pw.println("  DISCARDED: " + loserId);

                // Dump all keys of the losing config so no data is truly gone
                if (loserData.getKeys() != null) {
                    for (String k : loserData.getKeys()) {
                        pw.println("    " + k + " = " + loserData.getString(k));
                    }
                }

                pw.println();
            }
        } catch (Exception ex) {
            Slimefun.logger().log(Level.WARNING, "Could not write duplicate-block recovery log for world '" + world.getName() + "'", ex);
        }
    }

    private void loadChunks() {
        File chunks = new File(PATH_CHUNKS + "chunks.sfc");
        String stored = SfStores.get().read(chunks.getPath().replace('\\', '/'));

        if (stored != null) {
            YamlConfiguration cfg = new YamlConfiguration();
            try {
                cfg.loadFromString(stored);
            } catch (org.bukkit.configuration.InvalidConfigurationException x) {
                Slimefun.logger().log(Level.WARNING, "chunks.sfc ilegible, se ignora");
            }

            for (String key : cfg.getKeys(false)) {
                try {
                    if (world.getName().equals(CommonPatterns.SEMICOLON.split(key)[0])) {
                        BlockInfoConfig data = new BlockInfoConfig(parseJSON(cfg.getString(key)));
                        Slimefun.getRegistry().getChunks().put(key, data);
                    }
                } catch (Exception x) {
                    Slimefun.logger().log(Level.WARNING, x, () -> "Failed to load " + chunks.getName() + " in World " + world.getName() + '(' + key + ") for Slimefun " + Slimefun.getVersion());
                }
            }
        }
    }

    private void loadInventories() {
        java.util.List<Map.Entry<String, String>> invFiles = new ArrayList<>();
        SfStores.get().forEach("data-storage/Slimefun/stored-inventories", (name, content) -> invFiles.add(Map.entry(name, content)));

        for (Map.Entry<String, String> invFile : invFiles) {
            File file = new File("data-storage/Slimefun/stored-inventories", invFile.getKey());
            if (file.getName().startsWith(world.getName()) && file.getName().endsWith(".sfi")) {
                try {
                    Location l = deserializeLocation(file.getName().replace(".sfi", ""));

                    // We only want to only load this world's menus
                    if (world != l.getWorld()) {
                        continue;
                    }

                    io.github.bakedlibs.dough.config.Config cfg = new io.github.bakedlibs.dough.config.Config(file, YamlConfiguration.loadConfiguration(new java.io.StringReader(invFile.getValue())));
                    BlockMenuPreset preset = BlockMenuPreset.getPreset(cfg.getString("preset"));

                    if (preset == null) {
                        preset = BlockMenuPreset.getPreset(checkID(l));
                    }

                    if (preset != null) {
                        inventories.put(l, new BlockMenu(preset, l, cfg));
                    }
                } catch (Exception x) {
                    Slimefun.logger().log(Level.SEVERE, x, () -> "An Error occurred while loading this Block Inventory: " + file.getName());
                }
            }
        }

        if (universalInventoriesLoaded) {
            return;
        }

        universalInventoriesLoaded = true;

        java.util.List<Map.Entry<String, String>> uniFiles = new ArrayList<>();
        SfStores.get().forEach("data-storage/Slimefun/universal-inventories", (name, content) -> uniFiles.add(Map.entry(name, content)));

        for (Map.Entry<String, String> uniFile : uniFiles) {
            File file = new File("data-storage/Slimefun/universal-inventories", uniFile.getKey());
            if (file.getName().endsWith(".sfi")) {
                try {
                    io.github.bakedlibs.dough.config.Config cfg = new io.github.bakedlibs.dough.config.Config(file, YamlConfiguration.loadConfiguration(new java.io.StringReader(uniFile.getValue())));
                    BlockMenuPreset preset = BlockMenuPreset.getPreset(cfg.getString("preset"));

                    if (preset != null) {
                        Slimefun.getRegistry().getUniversalInventories().put(preset.getID(), new UniversalBlockMenu(preset, cfg));
                    }
                } catch (Exception x) {
                    Slimefun.logger().log(Level.SEVERE, x, () -> "An Error occurred while loading this universal Inventory: " + file.getName());
                }
            }
        }
    }

    public synchronized void computeChanges() {
        changes = blocksCache.size();

        Map<Location, BlockMenu> inventories2 = new HashMap<>(inventories);
        for (Map.Entry<Location, BlockMenu> entry : inventories2.entrySet()) {
            changes += entry.getValue().getUnsavedChanges();
        }

        Map<String, UniversalBlockMenu> universalInventories2 = new HashMap<>(Slimefun.getRegistry().getUniversalInventories());
        for (Map.Entry<String, UniversalBlockMenu> entry : universalInventories2.entrySet()) {
            changes += entry.getValue().getUnsavedChanges();
        }
    }

    public synchronized int getChanges() {
        return changes;
    }

    /**
     * Flushes pending block and inventory data repeatedly, allowing transient
     * write failures or late dirty marks to be retried before shutdown.
     *
     * @param maxPasses maximum number of complete persistence passes
     * @return the number of passes attempted
     */
    public synchronized int flushUntilClean(int maxPasses) {
        int passes = io.github.thebusybiscuit.slimefun4.core.services.PersistenceDrain.drain(
            maxPasses,
            () -> {
                computeChanges();
                return getChanges();
            },
            this::save
        );
        SfStores.get().flush(); // el escritor asíncrono debe haber persistido antes de seguir (apagado)
        return passes;
    }

    public synchronized void save() {
        save(Integer.MAX_VALUE);
    }

    public synchronized void save(int maxChangesToSave) {
        computeChanges();

        if (changes == 0) {
            return;
        }

        int remaining = maxChangesToSave <= 0 ? Integer.MAX_VALUE : maxChangesToSave;

        // Lote: un solo writeAll (fsync en bloque en disco, una transacción en SQL).
        // Se usa blocksCacheLock (y NO el monitor de BlockStorage) para evitar deadlock
        // con refreshCache() en el hilo principal cuando BlockMenu.saveAll() espera CraftFuture.get().
        synchronized (blocksCacheLock) {
            Map<String, String> batch = new HashMap<>();
            List<String> batchKeys = new ArrayList<>();
            List<String> deletes = new ArrayList<>();
            Iterator<Map.Entry<String, Config>> blockIt = blocksCache.entrySet().iterator();
            while (blockIt.hasNext() && remaining > 0) {
                Map.Entry<String, Config> entry = blockIt.next();
                Config cfg = entry.getValue();
                String vpath = cfg.getFile().getPath().replace('\\', '/');

                if (cfg.getKeys().isEmpty()) {
                    deletes.add(vpath);
                } else {
                    batch.put(vpath, cfg.getConfiguration().saveToString());
                }
                batchKeys.add(entry.getKey());
                remaining--;
            }

            try {
                for (String vpath : deletes) {
                    SfStores.get().delete(vpath);
                }
                SfStores.get().writeAll(batch);
                // Solo si todo el lote se persistió se descartan; si no, quedan en cola para reintentar.
                for (String key : batchKeys) {
                    blocksCache.remove(key);
                }
            } catch (IOException x) {
                Slimefun.logger().log(Level.SEVERE, x, () -> "Could not persist BlockStorage batch (" + batch.size() + " files)");
            }
        }

        remaining = BlockMenu.saveAll(inventories, remaining);

        Iterator<Map.Entry<String, UniversalBlockMenu>> uniIt = Slimefun.getRegistry().getUniversalInventories().entrySet().iterator();
        while (uniIt.hasNext() && remaining > 0) {
            Map.Entry<String, UniversalBlockMenu> entry = uniIt.next();
            UniversalBlockMenu menu = entry.getValue();
            if (menu.isDirty()) {
                menu.save();
                remaining--;
            }
        }
        // computeChanges() redundante eliminado — el caller lo invoca antes de llamar save()
    }

    public void saveAndRemove() {
        save();
        saveChunks();
        isMarkedForRemoval.set(true);
    }

    public boolean isMarkedForRemoval() {
        return isMarkedForRemoval.get();
    }

    public static synchronized void saveChunks() {
        if (chunkChanges > 0) {
            YamlConfiguration cfg = new YamlConfiguration();

            for (Map.Entry<String, BlockInfoConfig> entry : Slimefun.getRegistry().getChunks().entrySet()) {
                // Saving empty chunk data is pointless
                if (!entry.getValue().getKeys().isEmpty()) {
                    cfg.set(entry.getKey(), entry.getValue().toJSON());
                }
            }

            try {
                SfStores.get().write((PATH_CHUNKS + "chunks.sfc").replace('\\', '/'), cfg.saveToString());
                chunkChanges = 0;
            } catch (IOException ex) {
                // Keep the dirty marker so the next persistence pass retries safely.
                Slimefun.logger().log(Level.SEVERE, ex, () -> "Could not persist BlockStorage chunk index");
            }
        }
    }

    /**
     * This will return an {@link ImmutableMap} of the underline {@code Map<String, Config>} of
     * this worlds {@link BlockStorage}.
     *
     * @return An {@link ImmutableMap} of the raw data.
     */
    @Nonnull
    public Map<Location, Config> getRawStorage() {
        return ImmutableMap.copyOf(this.storage);
    }

    /** Returns a stable snapshot of persisted Slimefun locations in one chunk. */
    @Nonnull
    public static Set<Location> getLocations(@Nonnull Chunk chunk) {
        Validate.notNull(chunk, "Chunk cannot be null!");

        BlockStorage storage = getStorage(chunk.getWorld());
        if (storage == null) {
            return Set.of();
        }

        return storage.locationsByChunk.get(chunk.getX(), chunk.getZ());
    }

    private void indexLocation(@Nonnull Location location) {
        locationsByChunk.add(location);
    }

    private void unindexLocation(@Nonnull Location location) {
        locationsByChunk.remove(location);
    }

    @Nonnull
    public World getWorld() {
        return this.world;
    }

    /**
     * This will return an {@link ImmutableMap} of the underline {@code Map<String, Config>} of
     * this worlds {@link BlockStorage}. If there is no registered world then this will return null.
     *
     * @param world
     *            The world of which to fetch the data from.
     * @return An {@link ImmutableMap} of the raw data or null if the world isn't registered.
     */
    @Nullable
    public static Map<Location, Config> getRawStorage(@Nonnull World world) {
        Validate.notNull(world, "World cannot be null!");

        BlockStorage storage = getStorage(world);
        if (storage != null) {
            return storage.getRawStorage();
        } else {
            return null;
        }
    }

    public static void store(Block block, ItemStack item) {
        SlimefunItem sfitem = SlimefunItem.getByItem(item);

        if (sfitem != null) {
            addBlockInfo(block, "id", sfitem.getId(), true);
        }
    }

    public static void store(Block block, String item) {
        addBlockInfo(block, "id", item, true);
    }

    /**
     * Retrieves the SlimefunItem's ItemStack from the specified Block.
     * If the specified Block is registered in BlockStorage,
     * its data will be erased from it, regardless of the returned value.
     *
     * @param block
     *            the block to retrieve the ItemStack from
     * 
     * @return the SlimefunItem's ItemStack corresponding to the block if it has one, otherwise null
     */
    @Nullable
    public static ItemStack retrieve(@Nonnull Block block) {
        SlimefunItem item = check(block);

        if (item == null) {
            return null;
        } else {
            clearBlockInfo(block);
            return item.getItem();
        }
    }

    @Nonnull
    public static Config getLocationInfo(Location l) {
        BlockStorage storage = getStorage(l.getWorld());

        if (storage == null) {
            return emptyBlockData;
        }

        Config cfg = storage.storage.get(l);
        return cfg == null ? emptyBlockData : cfg;
    }

    @Nonnull
    private static Map<String, String> parseJSON(String json) {
        Map<String, String> map = new ConcurrentHashMap<>();

        if (json != null && json.length() > 2) {
            JsonParser parser = new JsonParser();
            JsonObject obj = parser.parse(json).getAsJsonObject();

            for (Map.Entry<String, JsonElement> entry : obj.entrySet()) {
                if (entry.getKey() != null && entry.getValue() != null && !entry.getValue().isJsonNull()) {
                    map.put(entry.getKey(), entry.getValue().getAsString());
                }
            }
        }

        return map;
    }

    private static BlockInfoConfig parseBlockInfo(Location l, String json) {
        try {
            return new BlockInfoConfig(parseJSON(json));
        } catch (Exception x) {
            Logger logger = Slimefun.logger();
            logger.log(Level.WARNING, x.getClass().getName());
            logger.log(Level.WARNING, "Failed to parse BlockInfo for Block @ {0,number,#}, {1,number,#}, {2,number,#}", new Object[] { l.getBlockX(), l.getBlockY(), l.getBlockZ() });
            logger.log(Level.WARNING, json);
            logger.log(Level.WARNING, "");
            logger.log(Level.WARNING, "IGNORE THIS ERROR UNLESS IT IS SPAMMING");
            logger.log(Level.WARNING, "");
            logger.log(Level.SEVERE, x, () -> "An Error occurred while parsing Block Info for Slimefun " + Slimefun.getVersion());
            return null;
        }
    }

    static String serializeBlockInfo(Config cfg) {
        StringWriter string = new StringWriter();

        try (JsonWriter writer = new JsonWriter(string)) {
            writer.setLenient(true);
            writer.beginObject();

            for (String key : cfg.getKeys()) {
                String value = cfg.getString(key);
                if (value != null) {
                    writer.name(key).value(value);
                }
            }

            writer.endObject();
            return string.toString();
        } catch (IOException x) {
            Slimefun.logger().log(Level.SEVERE, "An error occurred while serializing BlockInfo", x);
            return null;
        }
    }

    public static String getLocationInfo(Location l, String key) {
        return getLocationInfo(l).getString(key);
    }

    public static void addBlockInfo(Location l, String key, String value) {
        addBlockInfo(l, key, value, false);
    }

    public static void addBlockInfo(Block block, String key, String value) {
        addBlockInfo(block.getLocation(), key, value);
    }

    public static void addBlockInfo(Block block, String key, String value, boolean updateTicker) {
        addBlockInfo(block.getLocation(), key, value, updateTicker);
    }

    public static void addBlockInfo(Location l, String key, String value, boolean updateTicker) {
        Config cfg = getLocationInfo(l);
        String previousId = null;

        if (cfg == emptyBlockData) {
            cfg = new BlockInfoConfig();
        } else {
            // Evita marcar dirty y serializar JSON si el valor no cambió (main-thread TPS)
            String current = cfg.getString(key);
            if (value == null ? current == null : value.equals(current)) {
                return;
            }
            // getLocationInfo devuelve el Config vivo del mapa y lo mutamos aqui mismo, asi que
            // setBlockInfo ya no podria averiguar cual era el id anterior. Lo capturamos antes.
            previousId = cfg.getString("id");
        }

        cfg.setValue(key, value);
        setBlockInfo(l, cfg, updateTicker, previousId);
    }

    public static boolean hasBlockInfo(Block block) {
        return hasBlockInfo(block.getLocation());
    }

    public static boolean hasBlockInfo(Location l) {
        BlockStorage storage = getStorage(l.getWorld());

        if (storage != null) {
            Config cfg = storage.storage.get(l);
            return cfg != null && cfg.getString("id") != null;
        } else {
            return false;
        }
    }

    private static void setBlockInfo(Location l, Config cfg, boolean updateTicker) {
        setBlockInfo(l, cfg, updateTicker, null);
    }

    private static void setBlockInfo(Location l, Config cfg, boolean updateTicker, @Nullable String knownPreviousId) {
        BlockStorage storage = getStorage(l.getWorld());

        if (storage == null) {
            Slimefun.logger().warning("Could not set Block info for non-registered World '" + l.getWorld().getName() + "'. Is some plugin trying to store data in a fake world?");
            return;
        }

        /*
         * Cada id vive en su propio fichero "<id>.sfb". Si el id de esta posicion cambia
         * --Cultivation reemplaza CROP_STICKS por la planta que nace del cruce-- solo se
         * escribia el fichero nuevo y la entrada del anterior quedaba huerfana en disco.
         * En el siguiente arranque las dos reclamaban la misma Location y el desempate
         * de resolveDuplicateBlock descartaba una: la planta que el jugador ve dejaba de
         * responder al clic derecho y no se podia retirar. Borramos la entrada vieja aqui,
         * igual que hace deleteLocationInfoUnsafely.
         */
        Config previous = storage.storage.get(l);
        String previousId = knownPreviousId != null || previous == null || previous == cfg
            ? knownPreviousId
            : previous.getString("id");

        storage.storage.put(l, cfg);
        String id = cfg.getString("id");

        if (previousId != null && !previousId.equals(id)) {
            if (id == null) {
                warnIdLost(l, previousId, "setBlockInfo sin 'id'");
            }
            refreshCache(storage, l, previousId, null, false);
        }

        if (id == null) {
            storage.unindexLocation(l);
        } else {
            storage.indexLocation(l);
        }
        BlockMenuPreset preset = BlockMenuPreset.getPreset(id);

        if (preset != null) {
            if (BlockMenuPreset.isUniversalInventory(id)) {
                Slimefun.getRegistry().getUniversalInventories().computeIfAbsent(id, key -> new UniversalBlockMenu(preset));
            } else if (!storage.hasInventory(l)) {
                File file = new File(PATH_INVENTORIES + serializeLocation(l) + ".sfi");
                String invContent = SfStores.get().read(file.getPath().replace('\\', '/'));

                if (invContent != null) {
                    BlockMenu inventory = new BlockMenu(preset, l, new io.github.bakedlibs.dough.config.Config(file, YamlConfiguration.loadConfiguration(new java.io.StringReader(invContent))));
                    storage.inventories.put(l, inventory);
                } else {
                    storage.loadInventory(l, preset);
                }
            }
        }

        refreshCache(storage, l, id, serializeBlockInfo(cfg), updateTicker);
    }

    public static void setBlockInfo(Block b, String json, boolean updateTicker) {
        setBlockInfo(b.getLocation(), json, updateTicker);
    }

    public static void setBlockInfo(Location l, String json, boolean updateTicker) {
        Config blockInfo = json == null ? new BlockInfoConfig() : parseBlockInfo(l, json);

        if (blockInfo == null) {
            return;
        }

        setBlockInfo(l, blockInfo, updateTicker);
    }

    public static void clearBlockInfo(Block block) {
        clearBlockInfo(block.getLocation());
    }

    public static void clearBlockInfo(Location l) {
        clearBlockInfo(l, true);
    }

    public static void clearBlockInfo(Block b, boolean destroy) {
        clearBlockInfo(b.getLocation(), destroy);
    }

    public static void clearBlockInfo(Location l, boolean destroy) {
        if (!destroy) {
            BlockStorage storage = getStorage(l.getWorld());

            if (storage != null && storage.hasInventory(l)) {
                warnIdLost(l, getLocationInfo(l, "id"), "clearBlockInfo(destroy=false) con inventario");
            }
        }

        Slimefun.getTickerTask().queueDelete(l, destroy);
    }

    /**
     * Ticket 111: maquinas que "se vuelven vanilla" = su entrada .sfb desaparece pero el bloque y
     * el .sfi siguen ahi. Los dos unicos caminos que hacen eso sin romper el bloque se registran
     * con el llamador para poder atribuir la proxima perdida.
     */
    static void warnIdLost(Location l, @Nullable String previousId, String path) {
        String caller = StackWalker.getInstance().walk(frames -> frames
            .map(StackWalker.StackFrame::toStackTraceElement)
            .filter(e -> !e.getClassName().equals(BlockStorage.class.getName()))
            .limit(3)
            .map(StackTraceElement::toString)
            .reduce((x, y) -> x + " <- " + y)
            .orElse("?"));
        Slimefun.logger().log(Level.WARNING, "[BlockStorage] {0} pierde su id {1} sin romperse ({2}); llamador: {3}",
            new Object[] { serializeLocation(l), previousId, path, caller });
    }

    public static void clearAllBlockInfoAtChunk(Chunk chunk, boolean destroy) {
        clearAllBlockInfoAtChunk(chunk.getWorld(), chunk.getX(), chunk.getZ(), destroy);
    }

    public static void clearAllBlockInfoAtChunk(World world, int chunkX, int chunkZ, boolean destroy) {
        BlockStorage blockStorage = getStorage(world);
        if (blockStorage == null) {
            return;
        }
        Map<Location, Boolean> toClear = new HashMap<>();
        for (Location location : blockStorage.locationsByChunk.get(chunkX, chunkZ)) {
            toClear.put(location, destroy);
        }
        Slimefun.getTickerTask().queueDelete(toClear);
    }

    /**
     * <strong>Do not call this method!</strong>.
     * This method is used for internal purposes only.
     * 
     * @param l
     *            The {@link Location}
     * @param destroy
     *            Whether to completely destroy the block data
     */
    public static void deleteLocationInfoUnsafely(Location l, boolean destroy) {
        BlockStorage storage = getStorage(l.getWorld());

        if (storage == null) {
            throw new IllegalStateException("World \"" + l.getWorld().getName() + "\" seems to have been deleted. Do not call unsafe methods directly!");
        }

        if (hasBlockInfo(l)) {
            refreshCache(storage, l, getLocationInfo(l).getString("id"), null, destroy);
            storage.storage.remove(l);
            storage.unindexLocation(l);
        }

        if (destroy) {
            if (storage.hasInventory(l)) {
                storage.clearInventory(l);
            }

            UniversalBlockMenu universalInventory = getUniversalInventory(l);

            if (universalInventory != null) {
                universalInventory.close();
                universalInventory.save();
            }

            Slimefun.getTickerTask().disableTicker(l);
        }
    }

    @ParametersAreNonnullByDefault
    public static void moveBlockInfo(Location from, Location to) {
        Slimefun.getTickerTask().queueMove(from, to);
    }

    /**
     * <strong>Do not call this method!</strong>.
     * This method is used for internal purposes only.
     * 
     * @param from
     *            The origin {@link Location}
     * @param to
     *            The destination {@link Location}
     */
    @ParametersAreNonnullByDefault
    public static void moveLocationInfoUnsafely(Location from, Location to) {
        if (!hasBlockInfo(from)) {
            return;
        }

        BlockStorage storage = getStorage(from.getWorld());
        Config previousData = getLocationInfo(from);
        setBlockInfo(to, previousData, true);

        if (storage.inventories.containsKey(from)) {
            BlockMenu menu = storage.inventories.get(from);
            storage.inventories.put(to, menu);
            storage.clearInventory(from);
            menu.move(to);
        }

        refreshCache(storage, from, previousData.getString("id"), null, true);
        storage.storage.remove(from);
        storage.unindexLocation(from);

        Slimefun.getTickerTask().disableTicker(from);
    }

    private static void refreshCache(BlockStorage storage, Location l, String key, String value, boolean updateTicker) {
        if (key == null) {
            /**
             * This Block is no longer valid...
             * Fixes #1577
             */
            return;
        }

        synchronized (storage.blocksCacheLock) {
            Config cfg = storage.blocksCache.computeIfAbsent(key, k -> loadBlockCacheConfig(storage, l.getWorld().getName(), k));
            cfg.setValue(serializeLocation(l), value);
        }

        if (updateTicker) {
            SlimefunItem item = SlimefunItem.getById(key);

            if (item != null
                && value != null
                && l.getWorld() != null
                && item.isTicking()
                && !item.isDisabledIn(l.getWorld())
            ) {
                Slimefun.getTickerTask().enableTicker(l);
            }
        }
    }

    /**
     * Loads the current {@code .sfb} block file from the active {@link SfStores} backend
     * (SQL/disk/cache) instead of reading legacy on-disk files directly, which would
     * overwrite all machines persisted since the storage backend migration.
     */
    @Nonnull
    static Config loadBlockCacheConfig(@Nonnull String worldName, @Nonnull String itemId) {
        return loadBlockCacheConfig(null, worldName, itemId);
    }

    /**
     * Loads the current {@code .sfb} block file from the active {@link SfStores} backend.
     * If the backend returns {@code null}/empty (e.g. transient SQL read failure) or invalid YAML,
     * reconstructs all live blocks of {@code itemId} from {@code storage.storage} in memory so
     * saving never wipes out existing machines of that ID.
     */
    @Nonnull
    static Config loadBlockCacheConfig(@Nullable BlockStorage storage, @Nonnull String worldName, @Nonnull String itemId) {
        File file = new File(PATH_BLOCKS + worldName + '/' + itemId + ".sfb");
        String vpath = file.getPath().replace('\\', '/');
        String stored = SfStores.get().read(vpath);
        YamlConfiguration yaml = new YamlConfiguration();
        boolean loaded = false;
        boolean parseFailed = false;

        if (stored != null && !stored.isEmpty()) {
            try {
                yaml.loadFromString(stored);
                loaded = true;
            } catch (org.bukkit.configuration.InvalidConfigurationException ex) {
                parseFailed = true;
                blockStorageLogger().log(Level.WARNING, ex, () -> "Failed to parse stored block file from SfStore: " + vpath);
            }
        }

        if (!loaded && storage != null) {
            int rebuilt = 0;
            for (Map.Entry<Location, Config> entry : storage.storage.entrySet()) {
                Location loc = entry.getKey();
                Config blockCfg = entry.getValue();
                if (loc != null && loc.getWorld() != null && blockCfg != null && itemId.equals(blockCfg.getString("id"))) {
                    String serialized = serializeBlockInfo(blockCfg);
                    if (serialized != null) {
                        yaml.set(serializeLocation(loc), serialized);
                        rebuilt++;
                    }
                }
            }
            if (rebuilt > 1 || (rebuilt > 0 && parseFailed)) {
                int count = rebuilt;
                blockStorageLogger().log(Level.WARNING, () -> "Reconstructed " + count + " live block(s) from memory for " + vpath + " after empty/failed SfStore read");
            }
        }

        return new Config(file, yaml);
    }

    private static Logger blockStorageLogger() {
        return Slimefun.instance() != null ? Slimefun.logger() : Logger.getLogger(BlockStorage.class.getName());
    }

    @Nullable
    public static SlimefunItem check(@Nonnull Block b) {
        String id = checkID(b);
        return id == null ? null : SlimefunItem.getById(id);
    }

    @Nullable
    public static SlimefunItem check(@Nonnull Location l) {
        String id = checkID(l);
        return id == null ? null : SlimefunItem.getById(id);
    }

    public static boolean check(Block block, String slimefunItem) {
        String id = checkID(block);
        return id != null && id.equals(slimefunItem);
    }

    @Nullable
    public static String checkID(@Nonnull Block b) {
        // Only access the BlockState when on the main thread
        if (Bukkit.isPrimaryThread() && Slimefun.getBlockDataService().isTileEntity(b.getType())) {
            Optional<String> blockData = Slimefun.getBlockDataService().getBlockData(b);

            if (blockData.isPresent()) {
                return blockData.get();
            }
        }

        return checkID(b.getLocation());
    }

    @Nullable
    public static String checkID(@Nonnull Location l) {
        return getLocationInfo(l, "id");
    }

    public static boolean check(@Nonnull Location l, @Nullable String slimefunItem) {
        if (slimefunItem == null) {
            return false;
        }

        String id = checkID(l);
        return id != null && id.equals(slimefunItem);
    }

    public static boolean isWorldLoaded(@Nonnull World world) {
        return Slimefun.getRegistry().getWorlds().containsKey(world.getName());
    }

    public BlockMenu loadInventory(Location l, BlockMenuPreset preset) {
        if (preset == null) {
            return null;
        }

        BlockMenu menu = new BlockMenu(preset, l);
        inventories.put(l, menu);
        return menu;
    }

    /**
     * Reload a BlockMenu based on the preset. This method is solely for if you wish to reload
     * based on data from the preset.
     *
     * @param l
     *            The location of the Block.
     */
    public void reloadInventory(Location l) {
        BlockMenu menu = this.inventories.get(l);

        if (menu != null) {
            menu.reload();
        }
    }

    public void clearInventory(Location l) {
        BlockMenu menu = getInventory(l);

        if (menu != null) {
            for (HumanEntity human : new ArrayList<>(menu.toInventory().getViewers())) {
                // Prevents "java.lang.IllegalStateException: Asynchronous entity add!"
                // when closing the inventory while holding an item
                Slimefun.runSync(human::closeInventory);
            }

            inventories.get(l).delete(l);
            inventories.remove(l);
        }
    }

    public boolean hasInventory(Location l) {
        return inventories.containsKey(l);
    }

    public static boolean hasUniversalInventory(String id) {
        return Slimefun.getRegistry().getUniversalInventories().containsKey(id);
    }

    public static UniversalBlockMenu getUniversalInventory(Block block) {
        return getUniversalInventory(block.getLocation());
    }

    public static UniversalBlockMenu getUniversalInventory(Location l) {
        String id = checkID(l);
        return id == null ? null : getUniversalInventory(id);
    }

    public static UniversalBlockMenu getUniversalInventory(String id) {
        return Slimefun.getRegistry().getUniversalInventories().get(id);
    }

    public static BlockMenu getInventory(Block b) {
        return getInventory(b.getLocation());
    }

    public static boolean hasInventory(Block b) {
        BlockStorage storage = getStorage(b.getWorld());

        if (storage == null) {
            return false;
        } else {
            return storage.hasInventory(b.getLocation());
        }
    }

    public static BlockMenu getInventory(Location l) {
        BlockStorage storage = getStorage(l.getWorld());

        if (storage == null) {
            return null;
        }

        BlockMenu menu = storage.inventories.get(l);

        if (menu != null) {
            return menu;
        } else {
            return storage.loadInventory(l, BlockMenuPreset.getPreset(checkID(l)));
        }
    }

    public static Config getChunkInfo(World world, int x, int z) {
        try {
            if (!isWorldLoaded(world)) {
                return emptyBlockData;
            }

            String key = serializeChunk(world, x, z);
            BlockInfoConfig cfg = Slimefun.getRegistry().getChunks().get(key);

            if (cfg == null) {
                cfg = new BlockInfoConfig();
                Slimefun.getRegistry().getChunks().put(key, cfg);
            }

            return cfg;
        } catch (Exception e) {
            Slimefun.logger().log(Level.SEVERE, e, () -> "Failed to parse ChunkInfo for Slimefun " + Slimefun.getVersion());
            return emptyBlockData;
        }
    }

    public static void setChunkInfo(World world, int x, int z, String key, String value) {
        String serializedChunk = serializeChunk(world, x, z);
        BlockInfoConfig cfg = Slimefun.getRegistry().getChunks().get(serializedChunk);

        if (cfg == null) {
            cfg = new BlockInfoConfig();
            Slimefun.getRegistry().getChunks().put(serializedChunk, cfg);
        }

        cfg.setValue(key, value);

        chunkChanges++;
    }

    public static boolean hasChunkInfo(World world, int x, int z) {
        String serializedChunk = serializeChunk(world, x, z);
        return Slimefun.getRegistry().getChunks().containsKey(serializedChunk);
    }

    public static String getChunkInfo(World world, int x, int z, String key) {
        return getChunkInfo(world, x, z).getString(key);
    }

    public static String getBlockInfoAsJson(Block block) {
        return getBlockInfoAsJson(block.getLocation());
    }

    public static String getBlockInfoAsJson(Location l) {
        return serializeBlockInfo(getLocationInfo(l));
    }

    public boolean hasUniversalInventory(Block block) {
        return hasUniversalInventory(block.getLocation());
    }

    public boolean hasUniversalInventory(Location l) {
        String id = checkID(l);
        return id != null && hasUniversalInventory(id);
    }
}
