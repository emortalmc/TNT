package dev.emortal.tnt.core.userdata;

import dev.emortal.tnt.core.world.TntEntity;
import net.minecraft.nbt.ByteTag;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.DoubleTag;
import net.minecraft.nbt.FloatTag;
import net.minecraft.nbt.IntTag;
import net.minecraft.nbt.ListTag;
import net.minecraft.nbt.ShortTag;
import net.minecraft.nbt.Tag;
import net.minecraft.server.level.ServerLevel;
import org.bukkit.Location;
import org.bukkit.World;
import org.bukkit.craftbukkit.CraftWorld;
import org.bukkit.craftbukkit.entity.CraftEntity;
import org.bukkit.entity.Entity;
import org.jetbrains.annotations.Nullable;
import org.bukkit.event.entity.CreatureSpawnEvent;


public class EntityUtil {
    private EntityUtil() {

    }

    /**
     * Spawn an entity without reapplying Pos and Rot and causing issues with hanging entities
     */
    public static boolean spawnEntity(Entity entity, World world) {
        // entity.spawnAt will setPos again unnecessarily,
        // so we rewrite the function here just without setPos and setRot
        ServerLevel level = ((CraftWorld) world).getHandle();
        net.minecraft.world.entity.Entity nmsEntity = ((CraftEntity) entity).getHandleRaw();

        nmsEntity.setLevel(level);

        boolean spawned = !nmsEntity.valid && nmsEntity.level().addFreshEntity(nmsEntity, CreatureSpawnEvent.SpawnReason.DEFAULT);
        if (spawned) {
            nmsEntity.getIndirectPassengers().forEach(e -> e.level().addFreshEntity(e, CreatureSpawnEvent.SpawnReason.DEFAULT));
        }
        return spawned;
    }

    /** @return null if the entity should not be saved */
    public static @Nullable TntEntity toTntEntity(Entity entity, int chunkX, int chunkZ, EntitySerializer serializer) {
        CompoundTag data = serializer.toCompound(entity);
        if (data == null) return null;
        data.remove("Pos");
        data.remove("Rotation");
        stripDefaults(data);
        Location location = entity.getLocation();
        return new TntEntity(chunkRelative(location.x(), chunkX), location.y(), chunkRelative(location.z(), chunkZ), location.getYaw(), location.getPitch(), data);
    }

    /**
     * Removes redundant default entity tags that Minecraft restores identically on load, while preserving
     * Paper.Origin and Paper.OriginWorld.
     */
    private static void stripDefaults(CompoundTag data) {
        Tag fire = data.get("Fire");
        if (fire instanceof ShortTag s && s.shortValue() == -1) data.remove("Fire");
        Tag air = data.get("Air");
        if (air instanceof ShortTag s && s.shortValue() == 300) data.remove("Air");
        Tag fall = data.get("FallDistance");
        if ((fall instanceof FloatTag f && f.floatValue() == 0f) || (fall instanceof DoubleTag d && d.doubleValue() == 0.0)) {
            data.remove("FallDistance");
        }
        Tag portal = data.get("PortalCooldown");
        if (portal instanceof IntTag i && i.intValue() == 0) data.remove("PortalCooldown");
        Tag invuln = data.get("Invulnerable");
        if (invuln instanceof ByteTag b && b.byteValue() == 0) data.remove("Invulnerable");
        Tag onGround = data.get("OnGround");
        if (onGround instanceof ByteTag b && b.byteValue() == 0) data.remove("OnGround");
        data.remove("WorldUUIDLeast");
        data.remove("WorldUUIDMost");
        Tag motion = data.get("Motion");
        if (motion instanceof ListTag list && list.size() == 3
                && list.get(0) instanceof DoubleTag d0 && d0.doubleValue() == 0.0
                && list.get(1) instanceof DoubleTag d1 && d1.doubleValue() == 0.0
                && list.get(2) instanceof DoubleTag d2 && d2.doubleValue() == 0.0) {
            data.remove("Motion");
        }
        Tag deathTime = data.get("DeathTime");
        if (deathTime instanceof ShortTag s && s.shortValue() == 0) data.remove("DeathTime");
        Tag hurtTime = data.get("HurtTime");
        if (hurtTime instanceof ShortTag s && s.shortValue() == 0) data.remove("HurtTime");
        Tag hurtBy = data.get("HurtByTimestamp");
        if (hurtBy instanceof IntTag i && i.intValue() == 0) data.remove("HurtByTimestamp");
        Tag absorption = data.get("AbsorptionAmount");
        if (absorption instanceof FloatTag f && f.floatValue() == 0f) data.remove("AbsorptionAmount");
        Tag leftHanded = data.get("LeftHanded");
        if (leftHanded instanceof ByteTag b && b.byteValue() == 0) data.remove("LeftHanded");
        Tag pickUp = data.get("CanPickUpLoot");
        if (pickUp instanceof ByteTag b && b.byteValue() == 0) data.remove("CanPickUpLoot");
        Tag fallFlying = data.get("FallFlying");
        if (fallFlying instanceof ByteTag b && b.byteValue() == 0) data.remove("FallFlying");
    }

    private static double chunkRelative(double coordinate, int chunk) {
        double relative = coordinate - chunk * 16;
        // Right next to 0 it's rounded up to the next chunk, where the server would ignore the entity
        return relative == 16 && coordinate < (chunk + 1) * 16 ? Math.nextDown(16.0) : relative;
    }
}
