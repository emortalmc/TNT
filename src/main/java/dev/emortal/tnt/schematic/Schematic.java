package dev.emortal.tnt.schematic;

import dev.emortal.tnt.TntPlugin;
import dev.emortal.tnt.core.userdata.WorldUserData;
import dev.emortal.tnt.core.world.BlockEntityData;
import dev.emortal.tnt.core.world.TntChunk;
import dev.emortal.tnt.core.world.TntEntity;
import dev.emortal.tnt.core.world.TntSection;
import dev.emortal.tnt.core.world.TntWorld;
import dev.emortal.tnt.util.BlockUtil;
import net.minecraft.world.level.block.state.BlockState;
import org.bukkit.Bukkit;
import org.bukkit.Location;
import org.bukkit.NamespacedKey;
import org.joml.Vector2i;
import org.joml.Vector3i;

import java.util.*;

public class Schematic {

    public static final NamespacedKey POS_1_KEY = new NamespacedKey("tnt", "pos1");
    public static final NamespacedKey POS_2_KEY = new NamespacedKey("tnt", "pos2");

    public static void paste(TntWorld tntWorld, Setter setter, Vector3i pasteOffset, Rotation rotation, IgnoreAir ignoreAir) {
        byte[] userData = tntWorld.userData();
        Vector3i offset = WorldUserData.readSchematicOffset(userData);
        if (offset == null) offset = new Vector3i();

        Map<Vector3i, BlockEntityData> blockEntityMap = new HashMap<>();

        for (TntChunk chunk : tntWorld.chunks()) {
            int i = 0;
            for (TntSection section : chunk.sections()) {
                Vector3i blockOffset = new Vector3i(chunk.x() * 16, (i + tntWorld.minSection()) * 16, chunk.z() * 16)
                        .sub(offset);
                boolean shouldPaste = setter.shouldPaste(chunk, section, i + tntWorld.minSection(), blockOffset);
                i++;
                if (!shouldPaste) continue;

                pasteSection(section, setter, blockOffset, pasteOffset, rotation, ignoreAir);
            }

            pasteEntities(setter, pasteOffset, rotation, chunk, offset);

            for (BlockEntityData blockEntity : chunk.blockEntities()) {
                Vector3i blockOffset = new Vector3i(chunk.x() * 16, 0, chunk.z() * 16).sub(offset).add(blockEntity.x(), blockEntity.y(), blockEntity.z());
                BlockUtil.rotatePos(blockOffset, rotation);
                blockOffset.add(pasteOffset);

                blockEntityMap.put(blockOffset, blockEntity);
            }
        }

        Vector3i finalOffset = offset;
        Bukkit.getGlobalRegionScheduler().execute(TntPlugin.getPlugin(), () -> {
            for (Map.Entry<Vector3i, BlockEntityData> entry : blockEntityMap.entrySet()) {
                Vector3i blockOffset = entry.getKey();
                BlockEntityData blockEntity = entry.getValue();
                setter.setBlockEntity(blockOffset.x, blockOffset.y, blockOffset.z, blockEntity);
            }

            Set<Vector2i> chunksToRefresh = new HashSet<>();
            for (TntChunk chunk : tntWorld.chunks()) {
                Vector3i chunkOffset = new Vector3i(chunk.x() * 16, 0, chunk.z() * 16)
                        .sub(finalOffset);
                BlockUtil.rotatePos(chunkOffset, rotation);
                chunkOffset.add(pasteOffset.x, 0, pasteOffset.z);

                int cX = (int)Math.floor(chunkOffset.x / 16.0);
                int cZ = (int)Math.floor(chunkOffset.z / 16.0);

                for (int x = -1; x <= 1; x++) {
                    for (int z = -1; z <= 1; z++) {
                        chunksToRefresh.add(new Vector2i(cX + x, cZ + z));
                    }
                }
            }

            if (setter instanceof Setter.World worldSetter) worldSetter.refreshChunks(chunksToRefresh);
        });
    }

    private static void pasteEntities(Setter setter, Vector3i pasteOffset, Rotation rotation, TntChunk chunk, Vector3i offset) {
        for (TntEntity tntEntity : chunk.entities()) {
            Location spawnLocation = tntEntity.getLocation(null, chunk.x(), chunk.z());
            spawnLocation.subtract(offset.x, offset.y, offset.z);
            BlockUtil.rotateLoc(spawnLocation, rotation);
            spawnLocation.add(pasteOffset.x, pasteOffset.y, pasteOffset.z);

            switch (rotation) {
                case CLOCKWISE_90 -> spawnLocation.add(1, 0, 0);
                case CLOCKWISE_180 -> spawnLocation.add(1, 0, 1);
                case CLOCKWISE_270 -> spawnLocation.add(0, 0, 1);
            }

            setter.spawnEntity(tntEntity, spawnLocation);
        }
    }

    private static void pasteSection(TntSection section, Setter setter, Vector3i offset, Vector3i pasteOffset, Rotation rotation, IgnoreAir ignoreAir) {
        if (section.onlyAir() && ignoreAir != IgnoreAir.NONE) return;
        for (int i = 0; i < 16 * 16 * 16; i++) {
            BlockState blockState = section.block(i);
            if (ignoreAir == IgnoreAir.ALL && blockState.isAir()) continue;

            Vector3i blockPos = new Vector3i(i & 15, i >> 8, i >> 4 & 15).add(offset);
            BlockUtil.rotatePos(blockPos, rotation);
            blockPos.add(pasteOffset);
            setter.setBlock(blockPos.x, blockPos.y, blockPos.z, blockState.rotate(rotation.getMcRot()));
        }
    }

    public enum IgnoreAir {
        /**
         * Ignore all air blocks
         */
        ALL,
        /**
         * Only ignore empty sections (default)
         */
        EMPTY_SECTION,
        /**
         * Do not ignore air
         */
        NONE
    }

}
