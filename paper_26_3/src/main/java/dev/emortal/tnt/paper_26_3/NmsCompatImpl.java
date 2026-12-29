package dev.emortal.tnt.paper_26_3;

import com.mojang.brigadier.StringReader;
import com.mojang.brigadier.arguments.ArgumentType;
import com.mojang.brigadier.exceptions.CommandSyntaxException;
import dev.emortal.tnt.core.NmsCompat;
import net.minecraft.commands.arguments.IdentifierArgument;
import net.minecraft.commands.arguments.blocks.BlockStateParser;
import net.minecraft.core.BlockPos;
import net.minecraft.core.RegistryAccess;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.resources.Identifier;
import net.minecraft.util.ProblemReporter;
import net.minecraft.world.level.block.entity.BlockEntity;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.storage.TagValueInput;
import org.jetbrains.annotations.Nullable;

public class NmsCompatImpl implements NmsCompat {

    @Override
    public BlockState parseBlockState(StringReader reader) throws CommandSyntaxException {
        return BlockStateParser.parseForBlock(BuiltInRegistries.BLOCK, reader, false).blockState();
    }

    @Override
    public CompoundTag saveBlockEntity(BlockEntity blockEntity, RegistryAccess registryAccess) {
        // Encoding components takes a while even if there are none
        return blockEntity.components().isEmpty() ? blockEntity.saveCustomOnly(registryAccess) : blockEntity.saveWithoutMetadata(registryAccess);
    }

    @Override
    public void loadBlockEntity(BlockEntity blockEntity, CompoundTag data, RegistryAccess registryAccess, ProblemReporter problemReporter) {
        blockEntity.loadWithComponents(TagValueInput.create(problemReporter, registryAccess, data));
    }

    @Override
    public ArgumentType<Identifier> identifierArgument() {
        return IdentifierArgument.id();
    }
}
