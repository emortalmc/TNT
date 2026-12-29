package dev.emortal.tnt.core.userdata;

import net.minecraft.nbt.CompoundTag;
import org.bukkit.World;
import org.bukkit.entity.Entity;
import org.jetbrains.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

public interface EntitySerializer {
    Logger LOGGER = LoggerFactory.getLogger(EntitySerializer.class);

    net.minecraft.world.entity.@Nullable Entity fromCompound(World world, CompoundTag compound);

    /**
     * Has to be called on the thread that ticks the entity, as saving some entities calls events
     *
     * @return null if the entity should not be saved
     */
    @Nullable CompoundTag toCompound(Entity entity);
}
