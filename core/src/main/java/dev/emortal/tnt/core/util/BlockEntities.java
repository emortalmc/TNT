package dev.emortal.tnt.core.util;

import dev.emortal.tnt.core.NmsCompats;
import dev.emortal.tnt.core.world.BlockEntityData;
import net.minecraft.core.BlockPos;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.resources.Identifier;
import net.minecraft.server.MinecraftServer;
import net.minecraft.util.ProblemReporter;
import net.minecraft.world.LockCode;
import net.minecraft.world.level.block.EntityBlock;
import net.minecraft.world.level.block.entity.*;
import net.minecraft.world.level.block.state.BlockState;
import org.jetbrains.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.lang.invoke.MethodHandles;
import java.lang.invoke.VarHandle;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;

public final class BlockEntities {
    private static final Logger LOGGER = LoggerFactory.getLogger(BlockEntities.class);

    /** What a newly placed block saves, empty for blocks that don't create a block entity on their own */
    private static final Map<BlockState, Optional<BlockEntityData>> DEFAULTS = new ConcurrentHashMap<>();

    private static final Map<BlockEntityType<?>, String> IDS = new ConcurrentHashMap<>();

    private static final @Nullable VarHandle SIGN_FRONT = findField(SignBlockEntity.class, "frontText", SignText.class);
    private static final @Nullable VarHandle SIGN_BACK = findField(SignBlockEntity.class, "backText", SignText.class);
    private static final @Nullable VarHandle SKULL_CUSTOM_NAME = findField(SkullBlockEntity.class, "customName", net.minecraft.network.chat.Component.class);
    private static final @Nullable SignText EMPTY_SIGN_TEXT = findEmptySignText();

    private BlockEntities() {
    }

    private static @Nullable SignText findEmptySignText() {
        try {
            return (SignText) SignText.class.getField("EMPTY").get(null);
        } catch (ReflectiveOperationException e) {
            return null;
        }
    }

    private static @Nullable VarHandle findField(Class<?> owner, String name, Class<?> type) {
        try {
            return MethodHandles.privateLookupIn(owner, MethodHandles.lookup()).findVarHandle(owner, name, type);
        } catch (ReflectiveOperationException e) {
            return null;
        }
    }

    /**
     * Has to run on the tick thread if the block entity can change
     *
     * @return null if the block entity has nothing in it that a newly placed block doesn't have, or can't be saved
     */
    public static @Nullable BlockEntityData save(BlockEntity blockEntity) {
        if (isDefinitelyDefault(blockEntity)) return null;
        BlockEntityData data = saveAll(blockEntity);
        if (data == null) return null;
        return filterDefault(blockEntity.getBlockState(), data);
    }

    /**
     * Tick-thread step: fast-rejects obviously default block entities without touching Mojang's NBT/Codec pipeline,
     * otherwise serializes raw data so {@link #filterDefault} can compare against defaults off-thread.
     */
    public static @Nullable BlockEntityData saveRawForOffThreadFilter(BlockEntity blockEntity) {
        if (isDefinitelyDefault(blockEntity)) return null;
        return saveAll(blockEntity);
    }

    /** Safe to call off the tick thread once {@link #saveRawForOffThreadFilter} returned a snapshot */
    public static @Nullable BlockEntityData filterDefault(BlockState state, BlockEntityData data) {
        BlockEntityData defaults = DEFAULTS.computeIfAbsent(state, BlockEntities::createDefault).orElse(null);
        boolean isDefault = defaults != null && defaults.id().equals(data.id()) && java.util.Objects.equals(defaults.data(), data.data());
        return isDefault ? null : data;
    }

    /** Zero-allocation fast check for common decorative/container block entities with no custom data */
    private static boolean isDefinitelyDefault(BlockEntity be) {
        if (!be.components().isEmpty()) return false;
        if (!be.persistentDataContainer.isEmpty()) return false;
        if (be.getClass().getSimpleName().equals("BedBlockEntity")) {
            return true;
        }
        if (be instanceof ChestBlockEntity || be instanceof BarrelBlockEntity || be instanceof DispenserBlockEntity
                || be instanceof ShulkerBoxBlockEntity || be instanceof HopperBlockEntity) {
            RandomizableContainerBlockEntity rc = (RandomizableContainerBlockEntity) be;
            if (rc.getLootTable() != null || rc.name != null || !LockCode.NO_LOCK.equals(rc.lockKey)) return false;
            if (be instanceof HopperBlockEntity hopper && hopper.cooldownTime != -1 && hopper.cooldownTime != 0) return false;
            return rc.isEmpty();
        }
        if (be instanceof SignBlockEntity sign) {
            if (sign.isWaxed() || EMPTY_SIGN_TEXT == null || SIGN_FRONT == null || SIGN_BACK == null) return false;
            SignText front = (SignText) SIGN_FRONT.get(sign);
            SignText back = (SignText) SIGN_BACK.get(sign);
            return EMPTY_SIGN_TEXT.equals(front) && EMPTY_SIGN_TEXT.equals(back);
        }
        if (be instanceof BannerBlockEntity banner) {
            return banner.getCustomName() == null && banner.getPatterns().layers().isEmpty();
        }
        if (be instanceof DecoratedPotBlockEntity pot) {
            return pot.getLootTable() == null && pot.getTheItem().isEmpty() && PotDecorations.EMPTY.equals(pot.getDecorations());
        }
        if (be instanceof SkullBlockEntity skull) {
            if (skull.getOwnerProfile() != null || skull.getNoteBlockSound() != null) return false;
            return SKULL_CUSTOM_NAME == null || SKULL_CUSTOM_NAME.get(skull) == null;
        }
        if (be instanceof CampfireBlockEntity campfire) {
            for (var item : campfire.getItems()) {
                if (!item.isEmpty()) return false;
            }
            for (int p : campfire.cookingProgress) if (p != 0) return false;
            for (int t : campfire.cookingTime) if (t != 0) return false;
            for (boolean s : campfire.stopCooking) if (s) return false;
            return true;
        }
        return false;
    }

    private static @Nullable BlockEntityData saveAll(BlockEntity blockEntity) {
        BlockPos pos = blockEntity.getBlockPos();
        String id = IDS.computeIfAbsent(blockEntity.getType(), type -> {
            Identifier key = BuiltInRegistries.BLOCK_ENTITY_TYPE.getKey(type);
            return key == null ? "" : key.toString();
        });
        if (id.isEmpty()) {
            LOGGER.warn("Can't save block entity of an unknown type at {}: {}", pos, blockEntity);
            return null;
        }
        CompoundTag data = NmsCompats.get().saveBlockEntity(blockEntity, MinecraftServer.getServer().registryAccess());
        // Components that are never saved leave an empty tag behind
        if (data.getCompound("components").map(CompoundTag::isEmpty).orElse(false)) data.remove("components");
        return new BlockEntityData(pos.getX() & 15, pos.getY(), pos.getZ() & 15, id, data.isEmpty() ? null : data);
    }

    private static Optional<BlockEntityData> createDefault(BlockState state) {
        try {
            BlockEntity blockEntity = createDefault(BlockPos.ZERO, state);
            return blockEntity == null ? Optional.empty() : Optional.ofNullable(saveAll(blockEntity));
        } catch (Exception e) {
            // Always stored then
            LOGGER.debug("Failed to create the default block entity of {}", state, e);
            return Optional.empty();
        }
    }

    public static @Nullable BlockEntity createDefault(BlockPos pos, BlockState state) {
        return state.getBlock() instanceof EntityBlock block ? block.newBlockEntity(pos, state) : null;
    }

    /**
     * Creates a block entity from its stored type when that is valid for the block, so ones that don't belong to it by
     * default (like the piston block entity of a moving piston) are kept
     */
    public static @Nullable BlockEntity create(BlockEntityData data, BlockPos pos, BlockState state) {
        BlockEntity blockEntity = null;
        Identifier key = Identifier.tryParse(data.id());
        BlockEntityType<?> type = key == null ? null : BuiltInRegistries.BLOCK_ENTITY_TYPE.getValue(key);
        if (type != null && type.isValid(state)) blockEntity = type.create(pos, state);
        if (blockEntity == null) blockEntity = createDefault(pos, state);
        if (blockEntity == null) {
            LOGGER.debug("Skipping block entity {} at {}, {} can't have one", data.id(), pos, state);
            return null;
        }
        if (data.data() != null) {
            try (var problemReporter = new ProblemReporter.ScopedCollector(() -> "block entity " + data.id() + " at " + pos, LOGGER)) {
                NmsCompats.get().loadBlockEntity(blockEntity, data.data(), MinecraftServer.getServer().registryAccess(), problemReporter);
            }
        }
        return blockEntity;
    }
}
