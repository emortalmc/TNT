package dev.emortal.tnt.core.config;

import dev.emortal.tnt.core.format.CompressionType;
import dev.emortal.tnt.core.format.TntConstants;
import dev.hallock.zstd.Zstd;
import net.kyori.adventure.key.Key;
import org.bukkit.*;
import org.bukkit.configuration.file.FileConfiguration;
import org.jetbrains.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.nio.file.Path;
import java.util.*;
import java.util.function.BiConsumer;
import java.util.function.BiFunction;
import java.util.function.Function;
import java.util.stream.Collectors;

/**
 * @see Config#getDefaultConfig(FileConfiguration)
 * @see Builder#defaults()
 * @see Config#toBuilder()
 */
public record Config(
        int autoSaveIntervalTicks,
        boolean announceAutosave,
        long time,
        boolean saveOnStop,
        boolean loadOnStartup,
        Location spawn,
        Difficulty difficulty,
        boolean saveLight,
        boolean saveTicks,
        CompressionType compression,
        int compressionLevel,
        WorldType worldType,
        World.Environment environment,
        Map<String, Object> gamerules,
        boolean survival,
        long seed,
        boolean lazyLoad,
        int regionSize,
        boolean fsync,
        boolean copyOnWriteSections,
        boolean readOnlySharedLight
) {

    private static final Logger LOGGER = LoggerFactory.getLogger(Config.class);

    private static final Map<String, Object> DEFAULT_GAMERULES = new HashMap<>() {{
        put("spawn_mobs", false);
        put("fire_spread_radius_around_player", 0);
        put("random_tick_speed", 0);
        put("mob_griefing", false);
        put("spread_vines", false);
        put("tnt_explodes", false);
        put("blockFade", false); // custom gamerule
        put("blockPhysics", true); // custom gamerule
        put("blockGravity", true); // custom gamerule
        put("liquidPhysics", true); // custom gamerule

        // paper default gamerules, put here to remove clutter when saving other worlds
        put("max_command_sequence_length", 65536);
        put("max_block_modifications", 32768);
        put("max_command_forks", 65536);
    }};

    private static final List<Property<?>> PROPERTIES = List.of(
            Property.of("autosaveIntervalTicks", -1, Config::autoSaveIntervalTicks, Builder::autoSaveIntervalTicks, "-1 to disable"),
            Property.of("announceAutosave", true, Config::announceAutosave, Builder::announceAutosave),
            new Property<>("time", 1000L, Config::time, Builder::time, Codec.LONG),
            Property.of("saveOnStop", false, Config::saveOnStop, Builder::saveOnStop),
            Property.of("loadOnStartup", true, Config::loadOnStartup, Builder::loadOnStartup),
            new Property<>("spawn", new Location(null, 0, 64, 0), Config::spawn, Builder::spawn, Codec.LOCATION),
            Property.ofEnum("difficulty", Difficulty.NORMAL, Config::difficulty, Builder::difficulty),
            Property.of("saveLight", true, Config::saveLight, Builder::saveLight, "Whether chunks are saved with light data. Reduces load time and CPU usage while loading but increases world size"),
            Property.of("saveTicks", true, Config::saveTicks, Builder::saveTicks, "Whether chunks are saved with pending block and fluid ticks"),
            Property.ofEnum("compression", TntConstants.DEFAULT_COMPRESSION, Config::compression, Builder::compression),
            Property.of("compressionLevel", TntConstants.DEFAULT_COMPRESSION_LEVEL, Config::compressionLevel, Builder::compressionLevel, "ZSTD compression level (%s..%s, negative levels/1-3 for fastest saves, default %s)".formatted(Zstd.zstd().minCompressionLevel(), Zstd.zstd().maxCompressionLevel(), TntConstants.DEFAULT_COMPRESSION_LEVEL)),
            Property.ofEnum("worldType", WorldType.FLAT, Config::worldType, Builder::worldType),
            Property.ofEnum("environment", World.Environment.NORMAL, Config::environment, Builder::environment),
            Property.of("survival", false, Config::survival, Builder::survival, "Enable survival TNT mode: vanilla terrain generation for unvisited chunks, vanilla sidecar data (raids/maps), and survival defaults (lazyLoad, regionSize 32, NORMAL worldType)"),
            new Property<>("seed", 0L, Config::seed, Builder::seed, Codec.LONG, "World generation seed (auto-restored from saved world when present; used for survival worldgen)"),
            Property.of("lazyLoad", false, Config::lazyLoad, Builder::lazyLoad, "Keep chunks compressed on disk and decode them on demand when accessed, automatically unloading out-of-range chunks to keep RAM bounded"),
            Property.of("regionSize", 0, Config::regionSize, Builder::regionSize, "0 = single .tnt file; 32 (recommended for frequently saved worlds) or 64 = multi-file regional directory"),
            Property.of("fsync", false, Config::fsync, Builder::fsync, "Force hardware fsync on every file save for power-loss durability (slower on regional autosaves; atomic rename already protects against JVM crashes)"),
            Property.of("copyOnWriteSections", true, Config::copyOnWriteSections, Builder::copyOnWriteSections, "Share copy-on-write PalettedContainer data across cloned arenas (saves ~45% RAM on multi-arena worlds)"),
            Property.of("readOnlySharedLight", false, Config::readOnlySharedLight, Builder::readOnlySharedLight, "Share light arrays across chunks/arenas without cloning. ONLY safe on completely immutable static worlds (lobbies/hubs)"),
            new Property<>("gamerules", DEFAULT_GAMERULES, Config::gamerules, (b, m) -> {
                for (Map.Entry<String, Object> entry : m.entrySet()) { // add instead of replacing gamerules
                    b.gamerule(entry.getKey(), entry.getValue());
                }
            }, Codec.GAMERULES, "Custom rules: liquidPhysics, blockPhysics, blockGravity, blockFade")
    );

    public static Map<String, Object> getDefaultGamerules() {
        return DEFAULT_GAMERULES;
    }

    public static boolean isInConfig(FileConfiguration config, String worldName) {
        return config.isSet("worlds." + worldName);
    }

    public static Config getDefaultConfig(FileConfiguration config) {
        return readPrefix(config, "default.", Builder.defaults());
    }

    public String spawnString() {
        return locationToString(spawn());
    }

    public static Config readFromConfig(FileConfiguration config, World world) {
        Builder builder = getDefaultConfig(config).toBuilder().fromWorld(world);
        return readFromConfig(config, world.getKey().getKey(), builder);
    }

    public static Config readFromConfig(FileConfiguration config, String worldName) {
        return readFromConfig(config, worldName, getDefaultConfig(config).toBuilder());
    }

    public static Config readFromConfig(FileConfiguration config, String worldName, Builder builder) {
        return readPrefix(config, String.format("worlds.%s.", worldName), builder);
    }

    private static Config readPrefix(FileConfiguration config, String prefix, Builder builder) {
        if (config.getBoolean(prefix + "survival", false)) {
            if (!config.isSet(prefix + "worldType")) builder.worldType(WorldType.NORMAL);
            if (!config.isSet(prefix + "lazyLoad")) builder.lazyLoad(true);
            if (!config.isSet(prefix + "regionSize")) builder.regionSize(32);
            if (!config.isSet(prefix + "saveLight")) builder.saveLight(true);
        }
        for (Property<?> property : PROPERTIES) {
            property.apply(builder, config, prefix);
        }
        return builder.build();
    }

    public static void writeToConfig(Path configPath, FileConfiguration fileConfig, String worldName, Config config) {
        Config defaultConfig = getDefaultConfig(fileConfig);

        String prefix = String.format("worlds.%s.", worldName);

        for (Property<?> property : PROPERTIES) {
            property.write(fileConfig, prefix, config, defaultConfig);
        }

        try {
            fileConfig.save(configPath.toFile());
        } catch (IOException e) {
            LOGGER.error("Failed to save world to config file", e);
        }
    }

    public Builder toBuilder() {
        return new Builder(this);
    }

    /** Returns power-of-two shift for regional worlds (5 = 32x32, 6 = 64x64), or 0 for single-file worlds */
    public int regionShift() {
        if (regionSize <= 0) return 0;
        int clamped = Math.clamp(regionSize, 16, 256);
        return 31 - Integer.numberOfLeadingZeros(clamped);
    }

    /** Resolves chunks-per-group: 16 for lazy/regional worlds, 64 for eager single-file worlds */
    public int resolveGroupSize() {
        return (lazyLoad || regionSize > 0) ? TntConstants.LAZY_GROUP_CHUNKS : TntConstants.GROUP_CHUNKS;
    }

    @SuppressWarnings("unused")
    public static final class Builder {
        private int autoSaveIntervalTicks;
        private boolean announceAutosave;
        private long time;
        private boolean saveOnStop;
        private boolean loadOnStartup;
        private @Nullable Location spawn;
        private @Nullable Difficulty difficulty;
        private boolean saveLight;
        private boolean saveTicks;
        private @Nullable CompressionType compression;
        private int compressionLevel;
        private @Nullable WorldType worldType;
        private @Nullable World.Environment environment;
        private Map<String, Object> gamerules = new HashMap<>();
        private boolean survival;
        private long seed;
        private boolean lazyLoad;
        private int regionSize;
        private boolean fsync;
        private boolean copyOnWriteSections;
        private boolean readOnlySharedLight;

        private Builder() {
        }

        private Builder(Config record) {
            this.autoSaveIntervalTicks = record.autoSaveIntervalTicks;
            this.announceAutosave = record.announceAutosave;
            this.time = record.time;
            this.saveOnStop = record.saveOnStop;
            this.loadOnStartup = record.loadOnStartup;
            this.spawn = record.spawn;
            this.difficulty = record.difficulty;
            this.saveLight = record.saveLight;
            this.saveTicks = record.saveTicks;
            this.compression = record.compression;
            this.compressionLevel = record.compressionLevel;
            this.worldType = record.worldType;
            this.environment = record.environment;
            this.gamerules = new HashMap<>(record.gamerules);
            this.survival = record.survival;
            this.seed = record.seed;
            this.lazyLoad = record.lazyLoad;
            this.regionSize = record.regionSize;
            this.fsync = record.fsync;
            this.copyOnWriteSections = record.copyOnWriteSections;
            this.readOnlySharedLight = record.readOnlySharedLight;
        }

        public Builder fromWorld(World world) {
            this.time(world.getTime())
                    .spawn(world.getSpawnLocation())
                    .difficulty(world.getDifficulty())
                    .environment(world.getEnvironment())
                    .seed(world.getSeed());

            for (String name : world.getGameRules()) {
                GameRule<?> gamerule = Registry.GAME_RULE.get(Key.key("minecraft", name));
                if (gamerule == null) {
                    LOGGER.warn("Invalid gamerule: {}", name);
                    continue;
                }

                Object gameRuleValue = world.getGameRuleValue(gamerule);
                Object gameRuleDefault = world.getGameRuleDefault(gamerule); // 1.21.11 depends on this deprecated method
                if (!Objects.equals(gameRuleValue, gameRuleDefault)) {
                    gamerule(name, gameRuleValue);
                } else {
                    removeGamerule(name);
                }
            }

            return this;
        }

        public Builder autoSaveIntervalTicks(int autoSaveIntervalTicks) {
            this.autoSaveIntervalTicks = autoSaveIntervalTicks;
            return this;
        }

        public Builder announceAutosave(boolean announceAutosave) {
            this.announceAutosave = announceAutosave;
            return this;
        }

        public Builder time(long time) {
            this.time = time;
            return this;
        }

        public Builder saveOnStop(boolean saveOnStop) {
            this.saveOnStop = saveOnStop;
            return this;
        }

        public Builder loadOnStartup(boolean loadOnStartup) {
            this.loadOnStartup = loadOnStartup;
            return this;
        }

        public Builder spawn(Location spawn) {
            this.spawn = Objects.requireNonNull(spawn, "Null spawn");
            return this;
        }

        public Builder difficulty(Difficulty difficulty) {
            this.difficulty = Objects.requireNonNull(difficulty, "Null difficulty");
            return this;
        }

        public Builder saveLight(boolean saveLight) {
            this.saveLight = saveLight;
            return this;
        }

        public Builder saveTicks(boolean saveTicks) {
            this.saveTicks = saveTicks;
            return this;
        }

        public Builder compression(CompressionType compression) {
            this.compression = compression;
            return this;
        }

        public Builder compressionLevel(int compressionLevel) {
            this.compressionLevel = compressionLevel;
            return this;
        }

        public Builder worldType(WorldType worldType) {
            this.worldType = Objects.requireNonNull(worldType, "Null worldType");
            return this;
        }

        public Builder environment(World.Environment environment) {
            this.environment = Objects.requireNonNull(environment, "Null environment");
            return this;
        }

        public Builder survival(boolean survival) {
            this.survival = survival;
            return this;
        }

        public Builder seed(long seed) {
            this.seed = seed;
            return this;
        }

        public Builder lazyLoad(boolean lazyLoad) {
            this.lazyLoad = lazyLoad;
            return this;
        }

        public Builder regionSize(int regionSize) {
            this.regionSize = regionSize;
            return this;
        }

        public Builder fsync(boolean fsync) {
            this.fsync = fsync;
            return this;
        }

        public Builder copyOnWriteSections(boolean copyOnWriteSections) {
            this.copyOnWriteSections = copyOnWriteSections;
            return this;
        }

        public Builder readOnlySharedLight(boolean readOnlySharedLight) {
            this.readOnlySharedLight = readOnlySharedLight;
            return this;
        }

        public Builder gamerules(Map<String, Object> gamerules) {
            this.gamerules = new HashMap<>(gamerules);
            return this;
        }

        public Builder gamerule(String gameruleKey, @Nullable Object gameruleValue) {
            this.gamerules.put(gameruleKey, gameruleValue);
            return this;
        }

        public Builder removeGamerule(String gameruleKey) {
            this.gamerules.remove(gameruleKey);
            return this;
        }

        public Config build() {
            return new Config(this.autoSaveIntervalTicks, this.announceAutosave, this.time, this.saveOnStop, this.loadOnStartup,
                    Objects.requireNonNull(this.spawn, "spawn"), Objects.requireNonNull(this.difficulty, "difficulty"), this.saveLight, this.saveTicks, Objects.requireNonNull(this.compression, "compression"), this.compressionLevel,
                    Objects.requireNonNull(this.worldType, "worldType"), Objects.requireNonNull(this.environment, "environment"), this.gamerules,
                    this.survival, this.seed, this.lazyLoad, this.regionSize,
                    this.fsync, this.copyOnWriteSections, this.readOnlySharedLight);
        }

        public static Builder defaults() {
            Builder builder = new Builder();
            for (Property<?> property : PROPERTIES) {
                property.applyDefault(builder);
            }
            return builder;
        }

        /** Pre-configured builder for survival TNT worlds (regional 32x32, lazy with auto-eviction, vanilla worldgen, sidecar data) */
        public static Builder survivalDefaults() {
            return defaults()
                    .survival(true)
                    .worldType(WorldType.NORMAL)
                    .lazyLoad(true)
                    .regionSize(32)
                    .saveLight(true)
                    .gamerule("spawn_mobs", true)
                    .gamerule("random_tick_speed", 3)
                    .gamerule("mob_griefing", true)
                    .gamerule("spread_vines", true)
                    .gamerule("tnt_explodes", true)
                    .gamerule("blockFade", true);
        }
    }

    private record Property<T>(String path, T defaultValue, Function<Config, T> getter,
                               BiConsumer<Builder, T> setter, Codec<T> codec, List<String> comments) {

        Property(String path, T defaultValue, Function<Config, T> getter, BiConsumer<Builder, T> setter, Codec<T> codec, String... comments) {
            this(path, defaultValue, getter, setter, codec, List.of(comments));
        }

        static <T> Property<T> of(String path, T defaultValue, Function<Config, T> getter, BiConsumer<Builder, T> setter, String... comments) {
            return new Property<>(path, defaultValue, getter, setter, Codec.value(), comments);
        }

        static <T extends Enum<T>> Property<T> ofEnum(String path, T defaultValue, Function<Config, T> getter, BiConsumer<Builder, T> setter) {
            return new Property<>(path, defaultValue, getter, setter, Codec.ofEnum(defaultValue.getDeclaringClass()));
        }

        void applyDefault(Builder builder) {
            setter.accept(builder, defaultValue);
        }

        void apply(Builder builder, FileConfiguration config, String prefix) {
            T value = codec.read(config.get(prefix + path), defaultValue);
            if (value != null) setter.accept(builder, value);
        }

        void write(FileConfiguration fileConfig, String prefix, Config config, Config defaultConfig) {
            String fullPath = prefix + path;
            fileConfig.set(fullPath, codec.write(getter.apply(config), getter.apply(defaultConfig)));

            List<String> inlineComments = comments.isEmpty() ? codec.comments() : comments;
            if (!inlineComments.isEmpty()) fileConfig.setInlineComments(fullPath, inlineComments);
        }
    }

    private interface Codec<T> {
        Codec<Long> LONG = of((raw, _) -> {
            if (raw == null) return null;
            if (raw instanceof Number number) return number.longValue();
            LOGGER.warn("Failed to read number value: {}", raw);
            return null;
        }, value -> value);
        Codec<Location> LOCATION = of((raw, defaultValue) -> stringToLocation(raw == null ? null : raw.toString(), defaultValue), Config::locationToString);
        Codec<Map<String, Object>> GAMERULES = new Codec<>() {
            @SuppressWarnings("unchecked")
            @Override
            public Map<String, Object> read(@Nullable Object raw, Map<String, Object> defaultValue) {
                return convertYmlGamerules((List<Map<?, ?>>) raw);
            }

            @Override
            public @Nullable Object write(Map<String, Object> value, Map<String, Object> defaultValue) {
                List<Map<String, ?>> gamerulesToSave = gamerulesList(value);
                gamerulesToSave.removeAll(gamerulesList(defaultValue));
                return gamerulesToSave.isEmpty() ? null : gamerulesToSave;
            }
        };

        @Nullable T read(@Nullable Object raw, T defaultValue);

        @Nullable Object write(T value, T defaultValue);

        default List<String> comments() {
            return List.of();
        }

        static <T> Codec<T> of(BiFunction<@Nullable Object, T, @Nullable T> read, Function<T, Object> serialize, List<String> comments) {
            return new Codec<>() {
                @Override
                public @Nullable T read(@Nullable Object raw, T defaultValue) {
                    return read.apply(raw, defaultValue);
                }

                @Override
                public @Nullable Object write(T value, T defaultValue) {
                    return value.equals(defaultValue) ? null : serialize.apply(value);
                }

                @Override
                public List<String> comments() {
                    return comments;
                }
            };
        }

        static <T> Codec<T> of(BiFunction<@Nullable Object, T, @Nullable T> read, Function<T, Object> serialize) {
            return of(read, serialize, List.of());
        }

        @SuppressWarnings("unchecked")
        static <T> Codec<T> value() {
            return of((raw, _) -> (T) raw, value -> value);
        }

        static <T extends Enum<T>> Codec<T> ofEnum(Class<T> enumClass) {
            List<String> comments = List.of("One of: " + Arrays.stream(enumClass.getEnumConstants())
                    .map(Enum::name)
                    .collect(Collectors.joining(", ")));
            return of((raw, defaultValue) -> {
                if (raw == null) return null;
                try {
                    return Enum.valueOf(enumClass, raw.toString());
                } catch (IllegalArgumentException _) {
                    LOGGER.warn("Failed to read enum value: {}", raw);
                    return defaultValue;
                }
            }, Enum::name, comments);
        }
    }

    private static String locationToString(Location spawn) {
        return String.format("%s, %s, %s, %s, %s",
                spawn.x(),
                spawn.y(),
                spawn.z(),
                spawn.getYaw(),
                spawn.getPitch());
    }

    private static Location stringToLocation(@Nullable String string, Location defaultValue) {
        if (string == null) return defaultValue;

        String[] split = string.split(",");
        try {
            if (split.length == 3) {
                return new Location(null, Double.parseDouble(split[0]), Double.parseDouble(split[1]), Double.parseDouble(split[2]));
            } else if (split.length == 5) {
                return new Location(null, Double.parseDouble(split[0]), Double.parseDouble(split[1]), Double.parseDouble(split[2]),
                        Float.parseFloat(split[3]), Float.parseFloat(split[4]));
            }
        } catch (NumberFormatException _) {
        }
        LOGGER.warn("Failed to parse spawn pos: {}", string);
        return defaultValue;
    }

    private static Map<String, Object> convertYmlGamerules(@Nullable List<Map<?, ?>> ymlGamerules) {
        if (ymlGamerules == null) return Map.of();
        Map<String, Object> gamerules = new HashMap<>();

        for (Map<?, ?> ymlGamerule : ymlGamerules) {
            for (Map.Entry<?, ?> entry : ymlGamerule.entrySet()) {
                if (!(entry.getKey() instanceof String key)) continue;

                gamerules.put(key, entry.getValue());
            }
        }
        return gamerules;
    }

    private static List<Map<String, ?>> gamerulesList(Map<String, Object> gamerules) {
        List<Map<String, ?>> gamerulesList = new ArrayList<>(gamerules.size());
        for (Map.Entry<String, Object> entry : gamerules.entrySet()) {
            gamerulesList.add(Map.of(entry.getKey(), entry.getValue()));
        }
        return gamerulesList;
    }
}
