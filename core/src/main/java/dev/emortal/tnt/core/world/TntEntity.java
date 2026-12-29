package dev.emortal.tnt.core.world;

import dev.emortal.tnt.core.userdata.EntitySerializer;
import io.papermc.paper.registry.RegistryAccess;
import io.papermc.paper.registry.RegistryKey;
import net.minecraft.core.Direction;
import net.minecraft.core.Vec3i;
import net.minecraft.nbt.*;
import net.minecraft.world.entity.Entity;
import org.bukkit.Art;
import org.bukkit.Location;
import org.bukkit.NamespacedKey;
import org.bukkit.World;
import org.jetbrains.annotations.Nullable;

import java.util.Locale;

/**
 * @param x relative to the chunk
 * @param y in the world
 * @param z relative to the chunk
 * @param data everything but the position and rotation
 */
public record TntEntity(double x, double y, double z, float yaw, float pitch, CompoundTag data) {

    private static final Direction[] HORIZONTAL_DIRECTIONS = {Direction.SOUTH, Direction.WEST, Direction.NORTH, Direction.EAST};

    /**
     * Adds the position and rotation to the data, and turns entities that hang on a block to face the right way.
     * Changes the location for some paintings, as theirs depends on their size and rotation
     */
    public static void prepareData(Location spawnLocation, CompoundTag compound) {
        ListTag posTag = new ListTag();
        posTag.add(DoubleTag.valueOf(spawnLocation.x()));
        posTag.add(DoubleTag.valueOf(spawnLocation.y()));
        posTag.add(DoubleTag.valueOf(spawnLocation.z()));
        compound.put("Pos", posTag);
        ListTag rotationTag = new ListTag();
        rotationTag.add(FloatTag.valueOf(spawnLocation.getYaw()));
        rotationTag.add(FloatTag.valueOf(spawnLocation.getPitch()));
        compound.put("Rotation", rotationTag);

        String rawId = compound.getStringOr("id", "");
        String entityId = rawId.startsWith("minecraft:") ? rawId.substring(10) : rawId;

        // Rotate painting
        if (entityId.equals("painting")) {
            String paintingVariant = compound.getString("variant").orElse(null);
            if (paintingVariant != null) {
                int facingIndex = Math.floorMod((int) Math.floor(spawnLocation.getYaw() / 90), 4);
                compound.put("facing", IntTag.valueOf(facingIndex));

                Direction paintingDir = HORIZONTAL_DIRECTIONS[facingIndex];
                Direction counterClockWise = paintingDir.getCounterClockWise();
                Vec3i unitVec3i = counterClockWise.getUnitVec3i();

                Art art = RegistryAccess.registryAccess().getRegistry(RegistryKey.PAINTING_VARIANT)
                        .get(NamespacedKey.fromString(paintingVariant.toLowerCase(Locale.ROOT)));
                if (art != null && art.getBlockHeight() % 2 == 0) spawnLocation.subtract(0, 1, 0);
                if (art != null && art.getBlockWidth() % 2 == 0) {
                    spawnLocation.subtract(unitVec3i.getX() * 0.5, 0, unitVec3i.getZ() * 0.5);
                }

                IntArrayTag blockPosTag = new IntArrayTag(new int[]{spawnLocation.blockX(), spawnLocation.blockY(), spawnLocation.blockZ()});
                compound.put("block_pos", blockPosTag);
            }
        } else if (entityId.equals("item_frame") || entityId.equals("glow_item_frame")) {
            // Rotate item frame
            // 3-south, 4-west, 2-north, 5-east, 1-top, and 0-bottom
            Integer facingValue = compound.getInt("Facing").orElse(null);
            if (facingValue != null && facingValue != 1 && facingValue != 0) {
                int facingIndex = Math.floorMod((int) Math.floor(spawnLocation.getYaw() / 90), 4);
                int newFacingValue = HORIZONTAL_DIRECTIONS[facingIndex].get3DDataValue();
                compound.put("Facing", IntTag.valueOf(newFacingValue));

                IntArrayTag blockPosTag = new IntArrayTag(new int[]{spawnLocation.blockX(), spawnLocation.blockY(), spawnLocation.blockZ()});
                compound.put("block_pos", blockPosTag);
            }
        }

    }

    /** Creates the entity without adding it to the world. The data can be used again afterwards */
    public @Nullable Entity createEntity(EntitySerializer serializer, World world, Location spawnLocation) {
        CompoundTag compound = data.copy();
        prepareData(spawnLocation, compound);
        return serializer.fromCompound(world, compound);
    }

    public Location getLocation(@Nullable World world, int chunkX, int chunkZ) {
        return new Location(world, x + chunkX * 16, y, z + chunkZ * 16, yaw, pitch);
    }
}
