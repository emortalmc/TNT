# TNT Optimisations & Benchmarks

Also see [FORMAT.md](FORMAT.md).


## Format Optimisations
- Separate Data Streams (26 Types): Instead of mixing different kinds of world data together, (e.g. biomes, heightmaps, lighting, NBT) they are split into 26 separate streams. Grouping similar data together allows ZSTD to compress better by finding patterns easier.
- Elevation Sorting and 2D Morton: Instead of storing each chunk's sections together, we take a group of chunks and store their sections sorted by height. This keeps similar sections together (e.g. stone, air) allowing ZSTD to compress better by finding patterns easier.
- Delta Encoded Lighting: Store light values as a difference to its neighbour or delta like .PNG (e.g. instead of storing 14 and 15, store 14 and +1), and just copy the Y layer above it if it is the same.
- Y-Layered Blocks, 2D Biomes, and Section Deduplication: For blocks and biomes, copy the layer below it if it is the same instead of storing the whole layer again. Additionally identical sections within the same group just point back to the earlier one
- NBT Shapes and Default NBT Stripping: Similar to Separate Data Streams but for NBT, while also using a 'palette' for field names instead of repeating NBT field names on every block entity and entity, and removing default fields.
- Block IDs with String Fallback: Instead of parsing block-state strings like `minecraft:oak_stairs[...]` every time a world opens, the file stores a hash of the server's block registry alongside numeric block IDs. When the registry matches, opening a world skips string parsing completely (0.63 ms, 4.6x faster cold open), and on different Minecraft versions it falls back to the stored strings.
- Sparse POI and Default Block Entity Positions: Instead of scanning every section on load to find chests, signs, beds, or villager POIs, chunks with up to 32 of them store their exact coordinates.
- Heightmap Prediction and Diffs: Instead of storing every heightmap independently, the first heightmap is predicted from nearby columns and the previous chunk, and the rest store 0 bytes when identical or small sparse diffs when only a few columns differ.

## Benchmarks

Measured on **Paper 26.4**, **Java 27** (`-Xmx2G -Xms2G`), **Ryzen 7 3700X**, **Linux NVMe**, ZSTD level 7. All 65x65 numbers use the exact same 4,225 pre-generated Overworld chunks with zero worldgen during loads (Anvil "tuned" = 16 worker / 4 I/O threads vs default 4 / 1).

### 65x65 Overworld (4,225 chunks, full light & structures)

| Metric | Vanilla Anvil | Anvil (tuned) | PolarPaper 3.0.4 | TNT v2 Eager | TNT v2 Lazy |
| --- | ---: | ---: | ---: | ---: | ---: |
| Disk size | ~51.5 MB | ~51.5 MB | 30.83 MB | **25.05 MB** | **24.98 MB** |
| Open world | 43.70 ms | 37.67 ms | 1,418.39 ms (loads all) | 196.08 ms | **8.79 ms** |
| Load every chunk (wall) | 1,332.36 ms | 977.51 ms | 1,418.39 ms | 196.08 ms | **158.12 ms** |
| Load CPU (all threads) | 7,810 ms | 11,110 ms | 2,570 ms | 2,790 ms | **1,820 ms** |
| Load main thread | 241.50 ms | 329.62 ms | **28.25 ms** | 63.29 ms | 145.20 ms |
| Load allocations | 2,913.27 MB | 2,833 MB | 835.89 MB | 546.90 MB | **388.79 MB** |
| Teleport (576 ch) | 230.95 ms | 230.68 ms | 1,418.39 ms (loads all) | in RAM | **7.21 ms** |
| Full save (wall) | 1,161.53 ms | - | 3,077.28 ms | **889-1,180 ms** | - |
| Full save CPU | **4,590 ms** | - | 14,520 ms | 9,050-12,270 ms | - |
| Save allocations | 1,323.19 MB | - | 7,376.80 MB | **292.22 MB** | - |
| 1-block flush save | 1,385.31 ms | 770.80 ms | 3,077.28 ms (full save) | - | **32.12 ms** |
| Memory held (all loaded) | 446.1 MB | 445.5 MB | 316.0 MB | 334.0 MB | **243.3 MB** |

### Minigames & Lobbies (PolarPaper 3.0.4 vs TNT v2)

| Map | Format | Disk | Load Wall | Save Wall | Save Alloc | Heap Held |
| --- | --- | ---: | ---: | ---: | ---: | ---: |
| **Tiny Arena** | PolarPaper | 1.26 KB | 102.02 ms | 18.73 ms | 1.67 MB | 2.65 MB |
| **Tiny Arena** | **TNT v2** | **1.05 KB** (0.72 KB dict) | **3.75 ms** | **1.41 ms** | **0.43 MB** | **1.89 MB** |
| **Marshuni Lobby** | PolarPaper | 1,433.16 KB | 200.21 ms | 207.57 ms | 520.54 MB | 38.43 MB |
| **Marshuni Lobby** | **TNT v2** | **821.62 KB** (736.5 KB L19) | **21.06 ms** | **50.34 ms** | **29.41 MB** | **27.57 MB** |
| **Pirate Bay** | PolarPaper | 3,540.12 KB | 450.16 ms | 625.87 ms | 1,610.12 MB | 108.97 MB |
| **Pirate Bay** | **TNT v2** | **1,120.15 KB** (998.8 KB L19) | **48.37 ms** | **91.66 ms** | **123.72 MB** | **75.55 MB** |
| **Terrain 17x17** | PolarPaper | 2,216.31 KB | 150.19 ms | 265.16 ms | 475.58 MB | 22.10 MB |
| **Terrain 17x17** | **TNT v2** | **1,595.97 KB** | **12.32 ms** | **62.72 ms** | **16.86 MB** | **18.63 MB** |
| **90 real maps (total)** | PolarPaper / TNT L7 / L19 | **36.17 MB -> 19.84 MB / 17.30 MB** | - | - | - | - |

### 20k x 20k Survival World (+/-10,240 blocks, 2 GiB heap)

| Metric | Vanilla Anvil (1,600 `.mca`) | TNT 32x32 (`fsync: false`) | TNT 32x32 (`fsync: true`) | TNT 64x64 (`fsync: true`) |
| --- | ---: | ---: | ---: | ---: |
| Disk size | 21.15 GB | **8.55 GB** | **8.55 GB** | **8.28 GB** |
| Open world | 35.54 ms | **10.59 ms** | 12.67 ms | 20.55 ms |
| Far teleport (720-784 ch) | 301.31 ms | **13.56 ms** | 13.91 ms | 34.89 ms |
| 0-edit autosave | 15.19 ms | **1.29 ms** | **1.29 ms** | 1.30 ms |
| 1-edit autosave | 24.50 ms (3.05 ms main) | **3.76 ms** | 26.00 ms (0.17 ms main) | 46.09 ms |
| 4-region autosave | 85.88 ms | **5.13 ms** | 41.96 ms | 92.00 ms |
| Idle -> Peak -> Evicted RAM | 0 -> 597 MB (pinned) | **9.5 -> 237.8 -> 14.4 MB** | **9.7 -> 237.8 -> 14.4 MB** | 12.8 -> 240.1 -> 16.6 MB |

### Multi-Arena Cloning (8x live copies of a 1,024-chunk arena)

| Mode | Template RAM | Total Live Heap | RAM / Arena | Spawn 8 Arenas | Total CPU | Allocations |
| --- | ---: | ---: | ---: | ---: | ---: | ---: |
| Eager copy (`copyOnWriteSections: false`) | 48.0 MB | 591.3 MB | 67.9 MB | 295.0 ms | 3,330 ms | 847.8 MB |
| `BytesTntSource` (decode per spawn) | **4.5 MB** | 541.4 MB | 67.7 MB | 462.2 ms | 3,030 ms | 880.6 MB |
| **Default CoW (`copyOnWriteSections: true`)** | 48.0 MB | **334.0 MB** | **35.8 MB** | **217.2 ms** | **2,170 ms** | **588.6 MB** |
| Static CoW + `readOnlySharedLight: true` | 48.1 MB | **221.2 MB** | **21.6 MB** | **125.4 ms** | **990 ms** | **475.6 MB** |

### TNT Minestom vs `hollow-cube/polar` 1.17.1

Measured on **Minestom `2026.12.17a-26.4.1`**, **Java 25** (`-Xmx4G -Xms2G`), **16 CPUs**, **Linux NVMe**, identical world data in both formats (`./gradlew :minestom:benchmark`):

| World | Metric | `hollow-cube/polar` 1.17.1 | TNT Minestom | Speedup / Reduction |
| --- | --- | ---: | ---: | ---: |
| **Tiny Arena 4x4** (16 ch) | Disk size | 494 B | **475 B** (345 B dict) | **1.04x** (1.43x with dictionary) |
| **Tiny Arena 4x4** | Load (`streamLoad`) | 3.17 ms (0.6 MB alloc) | **1.18 ms** (0.2 MB alloc) | **2.69x faster** |
| **Tiny Arena 4x4** | Full save | 1.04 ms | **0.62 ms** (0.59 ms L1) | **1.68x faster** |
| **Pirate Bay** (773 ch) | Disk size | 1.45 MB | **1,003.2 KB** (898.1 KB L19) | **1.48x** (1.65x L19) |
| **Pirate Bay** | Load (`PolarLoader` vs Eager / Lazy) | 186.85 ms (147.0 MB) | **17.14 ms** / **11.97 ms** (23.6 MB) | **10.9x-15.6x faster** |
| **Pirate Bay** | Load (`streamLoad`) | 164.21 ms (133.2 MB, 162 ms CPU) | **17.15 ms** (22.0 MB, 55 ms CPU) | **9.57x faster, 6.1x less alloc** |
| **Pirate Bay** | Full save | 361.70 ms (123.8 MB) | **45.89 ms** (22.1 MB) / **30.83 ms** (L1) | **7.88x-11.73x faster** |
| **Pirate Bay** | 8x multi-arena clone | 587.16 ms (257.6 MB, 204.9 MB heap) | **39.55 ms** (188.3 MB, 196.8 MB heap) | **14.85x faster** |
| **Overworld 17x17** (289 ch) | Disk size | 2.38 MB | **1.53 MB** (1.35 MB L19) | **1.55x** (1.76x L19) |
| **Overworld 17x17** | Load (`streamLoad` / Lazy) | 121.79 ms (96.5 MB) | **10.65 ms** (15.4 MB) / **5.60 ms** | **11.4x-21.7x faster** |
| **Overworld 17x17** | Full save | 292.40 ms (101.0 MB) | **59.02 ms** (15.5 MB) / **34.83 ms** (L1) | **4.95x-8.40x faster** |
| **Overworld 33x33** (1,089 ch) | Disk size | 9.47 MB | **6.06 MB** (5.33 MB L19) | **1.56x** (1.78x L19) |
| **Overworld 33x33** | Load (`streamLoad` / Lazy) | 563.53 ms (428.2 MB) | **22.32 ms** (62.4 MB) / **15.15 ms** | **25.3x-37.2x faster** |
| **Overworld 33x33** | Full save | 1,211.82 ms (445.6 MB) | **157.95 ms** (55.5 MB) / **95.83 ms** (L1) | **7.67x-12.65x faster** |
| **Overworld 33x33** | Teleport 21x21 (441 ch) | 546.62 ms (451.8 MB) | **8.63 ms** (lazy) / **15.24 ms** (regional) | **63.3x / 35.9x faster** |
| **Overworld 33x33** | 1-block incremental save | 357.85 ms (149.0 MB) | **14.31 ms** (1.6 MB) / **13.53 ms** (1.3 MB reg) | **25.0x / 26.5x faster** |
| **Overworld 65x65** (4,225 ch) | Disk size | 37.73 MB | **24.22 MB** (21.30 MB L19) | **1.56x** (1.77x L19) |
| **Overworld 65x65** | Load (`PolarLoader` vs `streamLoad`) | OOM (>4 GB) / 2,543.60 ms (1,896 MB) | **165.28 ms** (min 96.1 ms, 258.8 MB) | **15.39x faster, 7.3x less alloc** |
| **Overworld 65x65** | Lazy open only | - (must load full file) | **0.46 ms** (0.2 MB alloc) | **instant** |
| **Overworld 65x65** | Full save | 6,271.75 ms (1,965 MB) | **587.63 ms** (219.1 MB) / **368.83 ms** (L1) | **10.67x-17.00x faster** |
| **Overworld 65x65** | Teleport 21x21 (441 ch) | 2,103.68 ms (1,887 MB) | **8.06 ms** (lazy) / **12.51 ms** (regional) | **261.0x / 168.1x faster** |
| **Overworld 65x65** | 1-block incremental save | 1,440.13 ms (609.2 MB) | **23.64 ms** (3.2 MB) / **13.97 ms** (1.4 MB reg) | **60.9x / 103.1x faster** |

Minestom-specific runtime optimisations in `:minestom`:
- Direct Palette Injection: Instead of feeding blocks through Minestom's generic loader and letting it re-scan all 4,096 blocks to count non-air blocks, sections decode directly into Minestom's packed bit layout with pre-computed counts (falling back to the standard API if needed).
- Direct Save Snapshots: Instead of calling a 4,096-iteration callback per section when saving, TNT reads Minestom's palette and chunk entries directly.
- Virtual-Thread Pooling and Burst Limits: Instead of letting Minestom's virtual-thread chunk loader leak native decode buffers or spike heap during big bursts, native scratch buffers are pooled and concurrent lazy group decodes are bounded.
- Lock-Free Lookups and Group Deduplication: Instead of contending on read locks during parallel loads, chunk lookups are lock-free and concurrent requests for chunks in the same 4x4 group share a single decode.
