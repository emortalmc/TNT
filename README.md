<p align="center">
  <picture>
    <source media="(prefers-color-scheme: dark)" srcset=".github/tntlogo-dark.png">
    <source media="(prefers-color-scheme: light)" srcset=".github/tntlogo-light.png">
    <img src=".github/tntlogo-light.png" alt="TNT" width="300">
  </picture>
</p>

A fast, small world format that supports everything from lobbies to minigame arenas to multi-million-chunk survival worlds.

Supports Paper/Folia 1.21.11-26.4.1 (**no Paper fork**, just a plugin) and Minestom 26.4.1. Requires atleast Java 25

- 2.5x-3x smaller than Anvil and 1.5x-3x smaller than PolarPaper
- 5-8x faster than Anvil and up to 30x faster on teleports. 7-27x faster than PolarPaper. 3-6x less CPU and 5-7x less GC pressure than Anvil.
- Sharding and survival support. Keep small arenas in a single `.tnt` file like PolarPaper/Slime, or split large survival worlds into regions like Anvil. Supports everything survival needs, such as structures and raids.
- Flexible storage options. You can load from disk as a file, or from a byte array, or from anything else with `TntSource`
- Memory-efficient arena cloning. Load a map once and copy it as many times as you want with minimal memory impact (assuming most chunks stay unmodified).

---

## Quick Start

1. Drop `tnt-2.0.0.jar` into your server's `plugins/` folder and restart.
2. Convert any loaded world with `/tnt convert <world> <name>`, or create a blank world with `/tnt createblank <name>`.
3. Worlds are stored in `plugins/TNT/worlds/` and configured in `plugins/TNT/config.yml`.

### Example Configurations

**Minigame Arena** *(defaults: single file, kept in RAM for zero runtime load delay)*:
```yaml
worlds:
  bedwars_map:
    compression: ZSTD
    compressionLevel: 19 # save once, load many times
```

**Static Hub (read-only)** *(minimal RAM when hosting multiple copies or static hubs)*:
```yaml
worlds:
  hub:
    readOnlySharedLight: true # ONLY enable if blocks/light in this world never change
```

**Survival World** *(regional multi-file, lazy load + auto-unloading, vanilla worldgen)*:
```yaml
worlds:
  survival:
    survival: true
    autosaveIntervalTicks: 6000 # every 5 minutes
```

---

## Benchmarks

Measured on Paper 26.4 (Ryzen 7 3700X, NVMe on Linux, Java 27, 2 GB heap, ZSTD level 7)

| Workload | Vanilla Anvil | Anvil (tuned) | PolarPaper 3.0.4 | TNT v2 |
| --- | ---: | ---: | ---: | ---: |
| Pirate Bay, disk size | 20.4 MB | 20.4 MB | 3.54 MB | **1.11 MB** (18x smaller than Anvil, 3.2x vs Polar) |
| Pirate Bay, load | 363 ms | 320 ms | 450 ms | **76 ms** (4.2-4.8x faster than Anvil, 5.9x vs Polar) |
| Overworld, disk size | ~51.5 MB | ~51.5 MB | 30.8 MB | **25.0 MB** (2.1x smaller than Anvil, 1.2x vs Polar) |
| Overworld, load all 4,225 chunks | 1,332 ms | 978 ms | 1,418 ms | **196 ms** eager / **158 ms** lazy (5-8x faster than Anvil, 7-9x vs Polar) |
| Overworld, teleport (576 chunks) | 231 ms | 231 ms | 1,418 ms (loads all) | **7.2 ms** lazy (32x faster than Anvil) |
| Overworld, full save | 1,162 ms | - | 3,077 ms | **889-1,180 ms** (2.6-3.5x faster than Polar, 25x less GC) |
| Overworld, 1-block flush save | 1,385 ms | 771 ms | 3,077 ms (full rewrite) | **32 ms** (24-43x faster than Anvil, 96x vs Polar) |
| Very large, disk size | 21.15 GB | 21.15 GB | ~12 GB (hits 2 GB cap) | **8.55 GB** (32x32 regions, 2.5x smaller than Anvil) |
| Very large, far teleport (~750 ch) | 301 ms | - | Out of memory | **13.6 ms** (22x faster than Anvil) |
| Very large, 4-region autosave | 85.9 ms | - | Out of memory | **5.1 ms** (17x faster than Anvil, 42 ms with fsync) |
| 8 cloned 1,024-chunk arenas, live heap | 591 MB (eager copy) | 591 MB (eager copy) | 591 MB (eager copy) | **334 MB** CoW (-43%) / **221 MB** immutable (-63%) |

Pirate Bay is 80x55 chunks, Overworld is 65x65 chunks, Very large is a survival world, 20k x 20k blocks or 1250x1250 chunks

PolarPaper is single-threaded when decompressing and is not designed for large worlds at all

Anvil "tuned" = raised from default 4 worker, 1 io thread to 16 worker / 4 io thread)

See [OPTIMISATIONS.md](OPTIMISATIONS.md)

---

### Lazy Loading tradeoff
- `lazyLoad: false` (default): Immediately decodes the whole world on load and keeps it in RAM. Best for arenas, lobbies, and small to medium sized worlds (~2,000 chunks) where you want zero chunk loading delay, or expect most chunks to be loaded anyway.
- `lazyLoad: true`: Opens instantly (~10 ms), decodes chunks on demand, and unloads chunks when players go out of range. Best for survival and large-massive worlds where only a fraction of chunks will be loaded at a time.

### Single-File vs Regional Worlds
- **Single-file (`regionSize: 0`, default):** One `worlds/<name>.tnt` file, easy to copy, and easily stored in a database.
- **Regional (`regionSize: 32`):** Stores the world in a folder (`worlds/<name>/`) with sharded region files (`r.x.z.tnt`) like Anvil `.mca`.
- **Survival (`survival: true`):** Turns on `lazyLoad: true`, `regionSize: 32`, `worldType: NORMAL`, vanilla worldgen for unvisited chunks, and vanilla sidecar data (raids, weather, world border, clocks, tickets) in one toggle.

---

## Commands and Permissions

All commands live under `/tnt`. Permission nodes are `tnt.<subcommand>` (e.g. `tnt.info`), and `tnt.use` for `/tnt`.

- `/tnt convert <world> <name>`: convert a loaded world into a TNT world
- `/tnt createblank <name>` / `/tnt createfromregion <name>`: create an empty world or save a WorldEdit/wand selection
- `/tnt load <name>` / `/tnt unload <name>` / `/tnt reload <name>`: manage loaded worlds
- `/tnt save <name>` / `/tnt savezstd <name>`: save a world (or recompress at high ZSTD level)
- `/tnt goto <name>` / `/tnt list` / `/tnt info [name]` / `/tnt browse`: inspect and teleport to worlds
- `/tnt copy` / `/tnt rename` / `/tnt delete` / `/tnt paste` / `/tnt relight` / `/tnt setspawn`

---

## Configuration

Every world inherits `default` from [config.yml](src/main/resources/config.yml) and can override any option under `worlds.<name>`.

| Option | Default | Note |
| --- | --- | --- |
| `survival` | `false` | Enables survival mode (vanilla terrain for unvisited chunks, sidecar data, `lazyLoad: true`, `regionSize: 32`, `worldType: NORMAL`) |
| `lazyLoad` | `false` | Decode chunks on demand and automatically unload out-of-range chunks |
| `saveLight` | `true` | Save block & sky light. Turning off shrinks files slightly, but relights chunks on load |
| `saveTicks` | `true` | Save pending block and fluid ticks |
| `seed` | `0` | World seed (auto-restored from saved files when present) |
| `autosaveIntervalTicks` | `-1` | Ticks between autosaves (`-1` to disable) |
| `announceAutosave` | `true` | Announce autosaves in chat to players with `tnt.notifications` |
| `saveOnStop` | `false` | Save the world when the server stops |
| `loadOnStartup` | `true` | Load the world when the server starts |
| `time` | `1000` | World time |
| `spawn` | `0.0, 64.0, 0.0, 0.0, 0.0` | Spawn location (`x, y, z, yaw, pitch`) |
| `difficulty` | `NORMAL` | World difficulty |
| `worldType` | `FLAT` | `NORMAL`, `FLAT`, `AMPLIFIED`, or `LARGE_BIOMES` |
| `environment` | `NORMAL` | `NORMAL`, `NETHER`, `THE_END`, or `CUSTOM` |
| `gamerules` | See [config.yml](src/main/resources/config.yml) | List of gamerules, including the [custom ones](#custom-gamerules) |

### Advanced Options

| Option | Default | Note |
| --- | --- | --- |
| `regionSize` | `0` | In chunks, `0` = single `.tnt` file, `32` for Anvil .mca style regions, any higher is generally worse |
| `compression` | `ZSTD` | `ZSTD` (best overall), `ZSTD_DICT` (smallest for tiny arenas), or `NONE` (not recommended) |
| `compressionLevel` | `7` | ZSTD level (`-5` to `22`). Use `-1` or `1`-`3` for fast autosaves, `7` for balanced, `19` for write-once arenas |
| `fsync` | `false` (like vanilla's `sync-chunk-writes=false`) | Set `true` for strict power-loss durability (slower on regional saves, atomic rename already protects against JVM crashes) |
| `copyOnWriteSections` | `true` | Shares untouched block data across cloned worlds. Set `false` only if a plugin using NMS (such as FAWE) edits cloned worlds simultaneously |
| `readOnlySharedLight` | `false` | Shares light arrays without copying. Only safe on completely immutable worlds (where blocks and light never change) |

Global top-level options: `sharePaperWorldConfig: true` (shares one Paper world config across TNT worlds for faster creation) and `prewarmOnStartup: true` (warms ZSTD and registry caches asynchronously on boot).

### Custom Gamerules

| Name | Type | Description |
| --- | --- | --- |
| `blockPhysics` | Boolean | Block placement and neighbor updates |
| `blockGravity` | Boolean | Falling blocks (`sand`, `gravel`, etc.) |
| `liquidPhysics` | Boolean | Water and lava flow |
| `blockFade` | Boolean | Melting, decay, and fire burnout (snow, ice, coral, turtle eggs) |

---

## Developer API

```kotlin
repositories {
    mavenCentral()
}

dependencies {
    compileOnly("dev.emortal:tnt-paper:2.0.0") // Paper, the TNT plugin must be installed on the server
    implementation("dev.emortal:tnt-minestom:2.0.0") // Minestom
}
```

### Paper

```java
// Load plugins/TNT/worlds/lobby.tnt, using its settings from config.yml
Tnt.createWorld(Tnt.getDefaultFolderSource("lobby"), "lobby");

// Load a single-file or in-memory world
Tnt.createWorld(new BytesTntSource(bytes), "arena_1").thenAccept(world -> {
    if (world == null) return; // failed to load, check console
});

// Multi-arena cloning: decode once, spawn many copies sharing CoW block data
TntWorld template = TntReader.read(new FileTntSource(Path.of("arena.tnt")));
Tnt.createWorld(template, "arena_1");
Tnt.createWorld(template, "arena_2");

// Regional survival world (32x32 regions, lazy load, auto-eviction, vanilla worldgen)
Config survival = Config.Builder.survivalDefaults().seed(123456789L).build();
DirectoryTntSource dir = new DirectoryTntSource(Path.of("worlds/survival"), 5);
Tnt.createWorld(dir, "survival", survival);

// Override settings in code instead of config.yml
Config config = Config.Builder.defaults().lazyLoad(true).compressionLevel(3).build();
Tnt.createWorld(new FileTntSource(Path.of("maps/hub.tnt")), "hub", config);

// Save (automatically incremental for existing single-file and regional worlds)
Tnt.saveWorld(world);

// Save to a byte array, e.g. to store in a database
BytesTntSource output = new BytesTntSource();
Tnt.saveWorld(world, output).thenRun(() -> store(output.bytes()));
```

- `TntSource` / `RegionalTntSource`: storage backends (`FileTntSource`, `BytesTntSource`, `DirectoryTntSource`, or custom)
- `TntWorldAccess`: store custom world-level and per-chunk data alongside chunks
- `TntDataConverter`: upgrades worlds saved on older Minecraft versions
- `Config`: per-world configuration via `Config.Builder.defaults()` or `Config.Builder.survivalDefaults()`

### Minestom

`TntLoader` is a regular Minestom `ChunkLoader`. Create it after `MinecraftServer.init()`.

```java
InstanceManager manager = MinecraftServer.getInstanceManager();

// Load a world (detects a single .tnt file or a regional directory)
InstanceContainer lobby = manager.createInstanceContainer(TntLoader.of(Path.of("worlds/lobby.tnt")));

// Decode chunks on demand, for large single-file worlds
InstanceContainer large = manager.createInstanceContainer(TntLoader.lazy(Path.of("worlds/large.tnt")));

// Load every chunk upfront (no loader is attached, so saving won't write back to the file)
InstanceContainer preloaded = manager.createInstanceContainer();
TntLoader.streamLoad(preloaded, Path.of("worlds/lobby.tnt")).join();

// Multi-arena cloning: decode once, spawn many independent copies
TntWorld template = MinestomTntReader.read(Path.of("worlds/arena.tnt"));
InstanceContainer arena1 = manager.createInstanceContainer();
InstanceContainer arena2 = manager.createInstanceContainer();
new TntLoader(template).loadAll(arena1).join();
new TntLoader(template).loadAll(arena2).join();

// Regional world (5 = 32x32 chunk regions, 6 = 64x64)
TntLoader regional = TntLoader.regional(Path.of("worlds/survival"), 5);
InstanceContainer survival = manager.createInstanceContainer(regional);

// Save world data, then chunks
survival.saveInstance().join();
survival.saveChunksToStorage().join();
regional.close(); // when finished with a lazy or regional world

// Load from a byte array, e.g. from a database. After saving, source.bytes() has the updated world
BytesTntSource source = new BytesTntSource(bytes);
InstanceContainer fromBytes = manager.createInstanceContainer(new TntLoader(source));
```

Convert an Anvil world. Only loaded chunks are converted, so load the area you want first:

```java
InstanceContainer anvil = manager.createInstanceContainer(
        new AnvilLoader(Path.of("worlds/old"), Key.key("overworld"))); // new AnvilLoader(path) for worlds from before 26.1

List<CompletableFuture<Chunk>> chunks = new ArrayList<>();
for (int x = -8; x < 8; x++) {
    for (int z = -8; z < 8; z++) chunks.add(anvil.loadChunk(x, z));
}
CompletableFuture.allOf(chunks.toArray(CompletableFuture[]::new)).join();

try (TntLoader saver = new TntLoader(Path.of("worlds/new.tnt")).setCompressionLevel(19)) {
    saver.saveChunks(anvil.getChunks());
}
```

Unlike on Paper, cloned arenas on Minestom copy their block and light data instead of sharing it. If blocks never change, use Minestom's `SharedInstance` instead.

---

## Building and Testing

- `./gradlew build`: builds the shaded plugin JAR to `build/libs/`
- `./gradlew runServer`: starts a Paper test server with TNT loaded
- `./gradlew publishToMavenLocal`: installs `tnt-common`, `tnt-minestom` and `tnt-paper` to your local Maven repository

### Publishing to Maven Central

Put a [Central Portal user token](https://central.sonatype.com/usertoken) in `~/.gradle/gradle.properties` (never in this repo):

```properties
mavenCentralUsername=...
mavenCentralPassword=...
```

Then run `./gradlew publishToMavenCentral`, which signs with your default GPG key and uploads. Review and release the deployment at [central.sonatype.com](https://central.sonatype.com/publishing/deployments).
