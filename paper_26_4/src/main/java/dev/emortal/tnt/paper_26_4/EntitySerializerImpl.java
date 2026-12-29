package dev.emortal.tnt.paper_26_4;

import dev.emortal.tnt.core.userdata.EntitySerializer;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.util.ProblemReporter;
import net.minecraft.world.entity.EntitySpawnReason;
import net.minecraft.world.entity.EntitySpawnRequest;
import net.minecraft.world.level.storage.TagValueInput;
import net.minecraft.world.level.storage.TagValueOutput;
import net.minecraft.world.level.storage.ValueInput;
import org.bukkit.World;
import org.bukkit.craftbukkit.CraftWorld;
import org.bukkit.craftbukkit.entity.CraftEntity;
import org.bukkit.entity.Entity;
import org.jetbrains.annotations.Nullable;

import java.util.Optional;
import java.util.UUID;

public class EntitySerializerImpl implements EntitySerializer {

    @Override
    public net.minecraft.world.entity.@Nullable Entity fromCompound(World world, CompoundTag compound) {
        var level = ((CraftWorld) world).getHandle();
        ProblemReporter.ScopedCollector problemReporter = new ProblemReporter.ScopedCollector(() -> "deserialiseEntity", LOGGER);
        ValueInput tagValueInput = TagValueInput.create(problemReporter, level.registryAccess(), compound);

        return net.minecraft.world.entity.EntityType
                .loadEntityRecursive(tagValueInput, level, new EntitySpawnRequest(EntitySpawnReason.LOAD, false), entity -> {
                    if (level.moonrise$getEntityLookup().hasEntity(entity.getUUID())) {
                        LOGGER.warn("Entity already exists with UUID {}, using random UUID", entity.getUUID());
                        entity.setUUID(UUID.randomUUID());
                    }
                    return entity;
                });
    }

    @Override
    public @Nullable CompoundTag toCompound(Entity entity) {
        net.minecraft.world.entity.Entity nmsEntity = ((CraftEntity) entity).getHandle();
        ProblemReporter.ScopedCollector problemReporter = new ProblemReporter.ScopedCollector(() -> "serialiseEntity@" + entity.getUniqueId(), LOGGER);
        TagValueOutput tagValueOutput = TagValueOutput.createWithContext(problemReporter, nmsEntity.registryAccess());

        boolean successful = nmsEntity.save(tagValueOutput);
        CompoundTag compound = tagValueOutput.buildResult();

        Optional<String> id = compound.getString("id");
        if (id.isEmpty() || id.get().isBlank() || !successful) return null;
        return compound;
    }
}
