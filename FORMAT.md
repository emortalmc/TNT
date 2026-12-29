# TNT world format (version 2)

Numbers are little endian, except magic bytes. A `varint` holds 7 bits per byte (lowest bits first, top bit set if another byte follows). A `signed varint` is zigzag-encoded. A `string` is a varint byte length followed by UTF-8.

TNT uses the same `.tnt` v2 binary format for both storage layouts:
- **Single-file** (`worlds/<name>.tnt`): one file per world.
- **Regional** (`worlds/<name>/`): a directory containing `world.tntmeta` and standalone `.tnt` region files (`r.<rx>.<rz>.tnt`), so saves only rewrite touched regions.

## File (`.tnt`, version 2)

| Name | Type | Notes |
| --- | --- | --- |
| Magic | bytes | `BOOM` |
| Version | byte | `2` |
| Header flags | byte | bits 0-2: compression (`0` = none, `1` = zstd, `2` = zstd + built-in 32 KiB dictionary)<br>bit 4: footer tables (default)<br>bit 5: `sectionY`-grouped streams (default)<br>bit 6: world seed present in tables<br>bit 7: survival sidecar data present in tables |
| Body | bytes | **Footer mode (bit 4 = 1, default):** `(groups..., tablesFrame, tablesOffset: int64, tablesSize: int32, compTablesSize: int32)`<br>**Header mode (bit 4 = 0):** `(tablesSize: varint, compTablesSize: varint, tablesFrame, groups...)` |

Each frame is compressed independently. Zstd frames include a content checksum and uncompressed size.

The tables and each group are capped at 256 MiB uncompressed. Readers reject unknown versions, unknown header flags, or trailing data.

## Regional world directory

When `regionSize > 0` (power-of-two chunk width from `16` to `256`, typically `32`), a world is stored as a directory:

```text
worlds/survival/
  world.tntmeta
  data.tnt        (optional, survival SavedData: raids, maps, idcounts)
  r.0.0.tnt
  r.-1.0.tnt
  ...
```

Each `r.<rx>.<rz>.tnt` is a standalone TNT v2 file containing chunks where `(chunkX >> regionShift) == rx` and `(chunkZ >> regionShift) == rz`.

### `world.tntmeta`

| Name | Type | Notes |
| --- | --- | --- |
| Magic | bytes | `TNTR` |
| Version | byte | `2` |
| Region shift | byte | `log2(regionSize)` (`4`..`8`, e.g. `5` = 32x32, `6` = 64x64) |
| Lowest section | byte | Signed, in sections |
| Highest section | byte | Inclusive |
| World seed | int64 | World generation seed |
| User data | int32, bytes | Byte length, then world user data |

## Tables

Shared data for all chunks in a `.tnt` file.

| Name | Type | Notes |
| --- | --- | --- |
| Data version | varint | Minecraft data version that saved the world |
| Lowest section | byte | Signed, in sections (lowest block Y is `16 * minSection`) |
| Highest section | byte | Inclusive |
| Biome resolution & flags | byte | Bits 0-3: bits per axis (`2` = 4x4x4 / 64 entries, `4` = 16x16x16 / 4096 entries).<br>Bit 4: numeric block IDs present.<br>Bit 5: compact group framing (`streamSizes` inside group body + compact coords). |
| World seed | int64 (optional) | Present when header flag bit 6 is set |
| User data | varint, bytes | Length, then data |
| Sidecar data | varint, bytes (optional) | Present when header flag bit 7 is set (ZSTD-compressed survival `SavedData`) |
| Groups | varint, [Group](#group-index)[] | |
| Block states | [Table](#block-and-biome-tables) | Strings like `minecraft:oak_stairs[facing=north,half=top]`. When table flag bit 4 is set, prefixed by `registryHash: int64` and delta-varint `Block.getId` values so matching servers skip string parsing. |
| Biomes | [Table](#block-and-biome-tables) | Names like `minecraft:plains` |
| Strings | varint, string[] | Used by NBT, block entities, structures, and ticks |
| NBT shapes | varint, Shape[] | See [NBT](#nbt) |

### Block and biome tables

| Name | Type | Notes |
| --- | --- | --- |
| Size | varint | Ids are lower than this |
| Count | varint | Number of names that follow |
| Names | string[] | Sorted so similar names stay adjacent |
| Ids | short[] | Unsigned id of each name |

Id `0` is always `minecraft:air` for blocks and `minecraft:plains` for biomes.

### Group index

A group holds spatially clustered chunks (2D Morton Z-order; default 64 chunks for eager single-file worlds, 16 for lazy or regional worlds) and can be decoded independently.

| Name | Type | Notes |
| --- | --- | --- |
| Coords | Compact coords | Mode byte + `(minX, minZ)`:<br>`0` = 4x4 bitmask (`short`)<br>`1` = 8x8 bitmask (`long`)<br>`2` = explicit `varint` count + `(dx, dz)` varints<br>`3` = `varint` count + packed `(dx \| dz << 4)` bytes |
| Frames | varint, (varint, varint)[] | Uncompressed and compressed size of each frame |

When compact group framing (table flag bit 5, default) is set, the uncompressed group body starts with a 4-byte non-empty stream bitmask and varint sizes for each present stream, followed by the stream data. Otherwise `streamSizes[26]` are stored in the group index.

## Streams

Each kind of value in a group is stored in its own stream so similar values stay adjacent and compress better.

| # | Name | Holds |
| --- | --- | --- |
| 0 | CHUNKS | Per-chunk flags byte and heightmap mask byte |
| 1 | SECTIONS | Section mode bytes (blocks+biomes, and block+sky light for lit chunks) |
| 2 | BLOCK_PALETTES | |
| 3 | BLOCK_RUN_VALUES | |
| 4 | BLOCK_RUN_LENGTHS | |
| 5 | BIOME_PALETTES | |
| 6 | BIOME_RUN_VALUES | |
| 7 | BIOME_RUN_LENGTHS | |
| 8 | HEIGHTMAPS | |
| 9 | OBJECTS | Block entities, entities, ticks, structures |
| 10 | NBT_SHAPES | Shape id of each compound |
| 11 | NBT_STRINGS | String values, as ids in the string table |
| 12 | NBT_LENGTHS | List element types, list sizes, and array sizes |
| 13 | NBT_BYTES | |
| 14 | NBT_SHORTS | |
| 15 | NBT_INTS | Signed varints |
| 16 | NBT_LONGS | |
| 17 | NBT_FLOATS | Also entity yaw and pitch |
| 18 | NBT_DOUBLES | Also entity x, y, z |
| 19 | NBT_ARRAYS | Byte, int, and long array contents |
| 20 | USER_DATA | Per-chunk user data |
| 21 | BLOCK_DATA | Packed block indices |
| 22 | BIOME_DATA | Packed biome indices |
| 23 | BLOCK_LIGHT | 4-bit block light, see [Block and sky light](#block-and-sky-light) |
| 24 | SKY_LIGHT | 4-bit sky light, see [Block and sky light](#block-and-sky-light) |
| 25 | SECTION_META | Group flags, dedup refs, Y-layer flags, constant light values, sparse POI/BE positions, structure masks |

## Group layout

1. `SECTION_META` starts with a 1-byte group flags field:
   - bit 0: 2D Paeth heightmap predictor
   - bit 1: chunk structures present
   - bit 3: identical/sparse heightmap diffs and cross-chunk `(0, 0)` delta
2. For each chunk, `CHUNKS` stores a flags byte and a heightmap mask byte:
   - `1` = light, `2` = block entities, `4` = entities, `8` = ticks, `16` = persistent data, `32` = user data, `64` = sparse POI positions (`<= 32` entries in `SECTION_META`), `128` = sparse default block entity positions (`<= 32` entries in `SECTION_META`).
   - When group flag bit 1 is set, `SECTION_META` appends a 1-byte structure mask per chunk (`bit 0` = starts, `bit 1` = references).
3. Block/biome sections and light sections are written in `sectionY`-major order across the group when header flag bit 5 is set (default), or chunk-major otherwise.
4. For each chunk: [heightmaps](#heightmaps), [objects](#objects), persistent data, user data, and (if structure mask != 0) structure starts (`OBJECTS` string id + NBT compound) and structure references (`OBJECTS` string id + count + chunk-relative signed varint `(dx, dz)` pairs).

Chunks containing only `minecraft:air`, plains, and light are omitted.

### Section

Each block+biome byte in `SECTIONS` holds a 3-bit block mode (`bits 0..2`) and a 3-bit biome mode (`bits 3..5`):

- **Blocks:**
  - `0` = all `minecraft:air`
  - `1` = single state (varint id in `BLOCK_PALETTES`)
  - `2` = packed indices (1, 2, 4, 8, or 16 bits per entry in `BLOCK_DATA`)
  - `3` = runs (`BLOCK_RUN_VALUES` + `BLOCK_RUN_LENGTHS`)
  - `4` = per-Y-layer (16 layers x 2-bit flags in `SECTION_META`: repeat layer below / constant / packed 256)
  - `6` = dedup reference to an earlier section in the same group (varint index in `SECTION_META`)
- **Biomes:**
  - `0` = repeat previous single biome in the group (starts as plains)
  - `1` = single biome
  - `2` = packed indices
  - `3` = runs
  - `4` = 2D packed column (16 or 256 entries, repeated across all Y)
  - `5` = 2D runs column
  - `6` = dedup reference to an earlier section in the same group (varint index in `SECTION_META`)

For lit chunks, each light byte in `SECTIONS` holds a 3-bit block light mode (`bits 0..2`, bottom-up `0..sectionCount+1`) and a 3-bit sky light mode (`bits 3..5`, top-down `sectionCount+1..0`):

- `0` = missing
- `1` = all 0
- `2` = all 15
- `3` = raw 2048 bytes (predicted for block light)
- `4` = constant value `1..14` (1 byte in `SECTION_META`)
- `5` = dedup reference to an earlier light section in the group (varint index in `SECTION_META`)
- `6` = per-Y-layer (32-bit header in `SECTION_META`, 2 bits per layer: `0` = all 0, `1` = all 15, `2` = same as adjacent layer, `3` = 128-byte delta-encoded layer)

Non-single palettes store a varint size (at least 2), followed by ascending table ids delta-coded as `id - previousId - 1` (starting from `-1`). Indices are ordered `y, z, x` with `x` changing fastest.

### Block and sky light

Light is 4 bits per block (lower nibble first). In layered mode (`6`, default), each Y-layer has a 2-bit header skipping all-0, all-15, and unchanged layers. Present block-light layers predict from `max(y - 1, z - 1) - 1` (carrying across `y = 15` from the section below), and present sky-light layers predict top-down from `y + 1` (carrying across `y = 0` from the section above). Stored values are `(actual - prediction) mod 16`.

### Heightmaps

Mask bits from lowest: `MOTION_BLOCKING`, `MOTION_BLOCKING_NO_LEAVES`, `OCEAN_FLOOR`, `OCEAN_FLOOR_WG`, `WORLD_SURFACE`, `WORLD_SURFACE_WG`.

Each heightmap has 256 heights above the bottom of the world (`x` changing fastest) as signed varints. When group flag bit 0 is set (default), the first heightmap uses a 2D Paeth predictor from `(left, up, up-left)`. When group flag bit 3 is set, `(0, 0)` is delta-coded from the previous chunk, and each remaining heightmap writes a 1-byte mode in `SECTION_META`: `0` = identical to first (0 bytes), `1` = sparse diffs (`<= 48` entries), `2` = full 256 diffs.

### Objects

A `position` inside a chunk is `(y - bottomY) << 8 | z << 4 | x`.

**Block entities:** varint count, then for each: signed varint delta from the previous position, varint `stringId << 1 | hasData`, and an NBT compound if `hasData` is set (omitting `id` and coordinates).

**Entities:** varint count, then for each: `x, y, z` (`NBT_DOUBLES`), `yaw, pitch` (`NBT_FLOATS`), and an NBT compound (`x, z` relative to the chunk corner; omits `Pos`, `Rotation`, and vanilla defaults while preserving `Paper.Origin` and `Paper.OriginWorld`).

**Ticks:** block ticks, then fluid ticks. Varint count, then for each: varint position, varint string id, signed varint delay, and priority byte.

### NBT

The tag types and names of a compound form a `shape`, stored once in the tables:

| Name | Type | Notes |
| --- | --- | --- |
| Size | varint | Number of tags |
| Types | byte[] | NBT tag type ids |
| Names | varint[] | String ids, sorted by name |

A compound is its varint shape id followed by each tag's value in the matching stream. Numbers are fixed-size except signed varint ints. Arrays write a varint length in `NBT_LENGTHS` and contents in `NBT_ARRAYS`. Lists write an element type byte and varint size in `NBT_LENGTHS`, then values (`0xFF` = heterogeneous list, where each element is prefixed by its own type byte).
