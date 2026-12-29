package dev.emortal.tnt.schematic;

import dev.emortal.tnt.TntPlugin;
import dev.emortal.tnt.core.event.TntEntitySpawnEvent;
import dev.emortal.tnt.core.userdata.EntitySerializer;
import dev.emortal.tnt.core.userdata.EntityUtil;
import dev.emortal.tnt.core.world.BlockEntityData;
import dev.emortal.tnt.core.world.BlockSelector;
import dev.emortal.tnt.core.world.TntChunk;
import dev.emortal.tnt.core.world.TntEntity;
import dev.emortal.tnt.core.world.TntSection;
import dev.emortal.tnt.core.NmsCompats;
import dev.emortal.tnt.util.BlockUtil;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.block.state.BlockState;
import org.bukkit.Bukkit;
import org.bukkit.Location;
import org.bukkit.craftbukkit.CraftWorld;
import org.bukkit.craftbukkit.entity.CraftEntity;
import org.joml.Vector2i;
import org.joml.Vector3i;

import java.util.ArrayList;
import java.util.List;
import java.util.Set;

public interface Setter {
    void setBlock(int x, int y, int z, BlockState newBlockState);

    void setBlockEntity(int x, int y, int z, BlockEntityData blockEntity);

    void spawnEntity(TntEntity tntEntity, Location spawnLocation);

    default boolean shouldPaste(TntChunk tntChunk, TntSection section, int sectionY, Vector3i cornerPos) {
        return true;
    }

    class World implements Setter {
        private final org.bukkit.World world;
        private final BlockSelector selector;

        public World(org.bukkit.World world) {
            this.world = world;
            this.selector = BlockSelector.ALL;
        }

        public World(org.bukkit.World world, BlockSelector selector) {
            this.world = world;
            this.selector = selector;
        }

        public org.bukkit.World getWorld() {
            return world;
        }

        public BlockSelector getBlockSelector() {
            return selector;
        }

        @Override
        public void setBlock(int x, int y, int z, BlockState newBlockState) {
            if (!selector.test(x, y, z)) return;

            BlockUtil.setBlockFast(world, x, y, z, newBlockState);
        }

        @Override
        public void setBlockEntity(int x, int y, int z, BlockEntityData blockEntity) {
            if (!selector.test(x, y, z)) return;

            BlockUtil.setBlockEntity(world, x, y, z, blockEntity);
        }

        @Override
        public void spawnEntity(TntEntity tntEntity, Location spawnLocation) {
            if (!selector.test(spawnLocation.blockX(), spawnLocation.blockY(), spawnLocation.blockZ())) return;

            spawnLocation.setWorld(world);

            EntitySerializer entitySerializer = NmsCompats.entities();
            net.minecraft.world.entity.Entity nmsEntity = tntEntity.createEntity(entitySerializer, world, spawnLocation);
            if (nmsEntity == null) return;

            CraftEntity entity = nmsEntity.getBukkitEntity();

            Bukkit.getRegionScheduler().run(TntPlugin.getPlugin(), spawnLocation, _ -> {
                TntEntitySpawnEvent event = new TntEntitySpawnEvent(tntEntity, entity, spawnLocation, true);
                event.callEvent();
                if (!event.isCancelled()) {
                    EntityUtil.spawnEntity(entity, world);
                }
            });
        }

        public void refreshChunks(Set<Vector2i> chunksToRefresh) {
            CraftWorld craftWorld = (CraftWorld) world;
            ServerLevel serverLevel = craftWorld.getHandle();

            // relight chunks and resend blocks to client
            serverLevel.getChunkSource().getLightEngine().starlight$serverRelightChunks(vecsToChunkPos(chunksToRefresh), _ -> {}, _ -> {});
            for (Vector2i c : chunksToRefresh) {
                Bukkit.getRegionScheduler().execute(TntPlugin.getPlugin(), world, c.x(), c.y(), () -> {
                    world.refreshChunk(c.x(), c.y());
                });
            }
        }

        private List<ChunkPos> vecsToChunkPos(Set<Vector2i> vecs) {
            List<ChunkPos> chunkPos = new ArrayList<>(vecs.size());
            for (Vector2i vec : vecs) {
                chunkPos.add(new ChunkPos(vec.x(), vec.y()));
            }
            return chunkPos;
        }
    }

}
