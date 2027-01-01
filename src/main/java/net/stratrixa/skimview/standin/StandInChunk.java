package net.stratrixa.skimview.standin;

import java.util.EnumSet;
import java.util.Map;
import javax.annotation.Nullable;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.server.level.FullChunkStatus;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.block.entity.BlockEntity;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.material.FluidState;
import it.unimi.dsi.fastutil.longs.LongSet;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.world.level.chunk.LevelChunk;
import net.minecraft.world.level.levelgen.structure.Structure;
import net.minecraft.world.level.levelgen.structure.StructureStart;
import net.minecraft.world.level.chunk.storage.ChunkSerializer;
import net.minecraft.world.level.levelgen.structure.pieces.StructurePieceSerializationContext;
import net.minecraft.world.level.chunk.UpgradeData;
import net.minecraft.world.level.chunk.ChunkStatus;
import net.minecraft.world.level.gameevent.GameEventListenerRegistry;
import net.minecraft.world.level.levelgen.Heightmap;
import net.minecraft.world.ticks.LevelChunkTicks;
import net.minecraftforge.common.capabilities.Capability;
import net.minecraftforge.common.util.LazyOptional;

/**
 * A read-only chunk handed out on the server thread while the real chunk is not loaded (EmptyLevelChunk is the model).
 * Blocks, fluids, biomes and heightmaps come from its contents. Block and block entity writes, and reads of the block
 * entity of a block that has one, load the real chunk (waiting for it) and go to it; other writes (structure data,
 * saving) are dropped. It is never put into a ChunkHolder, so it is never ticked or saved.
 */
public final class StandInChunk extends LevelChunk {
    private final StandInContent.Origin origin;
    private final boolean protoOnDisk;
    @Nullable
    private final ChunkStatus protoStatus;

    /**
     * Server thread (other mods may hook the LevelChunk constructor).
     *
     * @param protoOnDisk a chunk that is not full is saved for this position
     * @param protoStatus the status of that saved chunk when the content carries its structure data, else null
     */
    StandInChunk(ServerLevel level, ChunkPos pos, StandInContent content, boolean protoOnDisk, @Nullable ChunkStatus protoStatus) {
        super(level, pos, UpgradeData.EMPTY, new LevelChunkTicks<>(), new LevelChunkTicks<>(), 0L, content.sections(), null, null);
        this.origin = content.origin();
        this.protoOnDisk = protoOnDisk;
        this.protoStatus = protoStatus;
        EnumSet<Heightmap.Types> missing = EnumSet.noneOf(Heightmap.Types.class);
        for (Heightmap.Types type : ChunkStatus.FULL.heightmapsAfter()) {
            long[] data = content.heightmaps().get(type);
            if (data != null) {
                this.setHeightmap(type, data);
            } else {
                missing.add(type);
            }
        }
        if (!missing.isEmpty()) {
            Heightmap.primeHeightmaps(this, missing);
        }
        this.hasStructures = content.hasStructures();
        this.structuresTag = content.structuresTag();
        this.capsTag = content.capsTag();
        this.live = content.live();
        if (content.starts() != null) {
            super.setAllStarts(content.starts());
        }
        if (content.references() != null) {
            super.setAllReferences(content.references());
        }
    }

    private final boolean hasStructures;
    /** Saved structure data not unpacked yet (it is only needed for structure lookups). */
    @Nullable
    private CompoundTag structuresTag;

    /** Saved capabilities not unpacked yet. */
    @Nullable
    private CompoundTag capsTag;
    @Nullable
    private final LevelChunk live;

    /** What other mods attached to the chunk, as saved. Changes to it are lost, unless the chunk is still in memory. */
    @Override
    public <T> LazyOptional<T> getCapability(Capability<T> cap, @Nullable Direction side) {
        if (live != null) {
            return live.getCapability(cap, side);
        }
        CompoundTag tag = capsTag;
        if (tag != null) {
            capsTag = null;
            readCapsFromNBT(tag);
        }
        return super.getCapability(cap, side);
    }

    private void unpackStructures() {
        CompoundTag tag = structuresTag;
        if (tag == null) {
            return;
        }
        structuresTag = null;
        ServerLevel level = (ServerLevel) this.getLevel();
        super.setAllStarts(ChunkSerializer.unpackStructureStart(StructurePieceSerializationContext.fromLevel(level), tag, level.getSeed()));
        super.setAllReferences(ChunkSerializer.unpackStructureReferences(level.registryAccess(), this.getPos(), tag));
    }

    @Nullable
    @Override
    public StructureStart getStartForStructure(Structure structure) {
        unpackStructures();
        return super.getStartForStructure(structure);
    }

    @Override
    public Map<Structure, StructureStart> getAllStarts() {
        unpackStructures();
        return super.getAllStarts();
    }

    @Override
    public LongSet getReferencesForStructure(Structure structure) {
        unpackStructures();
        return super.getReferencesForStructure(structure);
    }

    @Override
    public Map<Structure, LongSet> getAllReferences() {
        unpackStructures();
        return super.getAllReferences();
    }

    @Override
    public void setStartForStructure(Structure structure, StructureStart start) {
    }

    @Override
    public void setAllStarts(Map<Structure, StructureStart> starts) {
    }

    @Override
    public void addReferenceForStructure(Structure structure, long reference) {
    }

    @Override
    public void setAllReferences(Map<Structure, LongSet> references) {
    }

    /** True if the structure starts and references are the saved ones. */
    public boolean hasStructures() {
        return hasStructures;
    }

    public StandInContent.Origin origin() {
        return origin;
    }

    /** True if a chunk that is not full is saved here (its structure data is on disk; see {@link #protoAnswers}). */
    /**
     * True if this stand-in can answer a lookup at {@code status} with the structure data of the chunk saved part way:
     * the saved chunk had reached that status.
     */
    public boolean protoAnswers(ChunkStatus status) {
        return protoOnDisk && protoStatus != null && hasStructures && protoStatus.isOrAfter(status);
    }

    public boolean protoOnDisk() {
        return protoOnDisk;
    }

    @Nullable
    private LevelChunk real() {
        return StandIns.loadReal((ServerLevel) this.getLevel(), this.getPos());
    }

    @Nullable
    @Override
    public BlockState getBlockState(BlockPos pos) {
        if (origin == StandInContent.Origin.PREVIEW && StandIns.inReplayScope()) {
            StandIns.previewReadsInScope++;
        }
        return super.getBlockState(pos);
    }

    @Override
    public FluidState getFluidState(BlockPos pos) {
        if (origin == StandInContent.Origin.PREVIEW && StandIns.inReplayScope()) {
            StandIns.previewReadsInScope++;
        }
        return super.getFluidState(pos);
    }

    @Override
    public BlockState setBlockState(BlockPos pos, BlockState state, boolean isMoving) {
        // Someone holds this stand-in and writes to it directly (Level.setBlock loads the real chunk first, but e.g.
        // code that keeps the chunk it read does not). The change belongs in the real chunk, so load that (waiting
        // for it) and change it there; only if it cannot be loaded (off the server thread, or a failure) is the change
        // dropped.
        LevelChunk real = real();
        if (real != null) {
            return real.setBlockState(pos, state, isMoving);
        }
        StandIns.logWriteOnce("a block change in a stand-in chunk was dropped (" + pos + " -> " + state + ")");
        return null;
    }

    /**
     * Only where this stand-in has a block with a block entity: then the real chunk is loaded (waiting for it) and its
     * block entity returned, so that e.g. a ship assembly moves a chest with its contents. Elsewhere null, without
     * loading anything.
     */
    @Nullable
    @Override
    public BlockEntity getBlockEntity(BlockPos pos) {
        if (!this.getBlockState(pos).hasBlockEntity()) {
            return null;
        }
        LevelChunk real = real();
        return real == null ? null : real.getBlockEntity(pos);
    }

    /** As {@link #getBlockEntity(BlockPos)}. The default would create a missing block entity and register it here. */
    @Nullable
    @Override
    public BlockEntity getBlockEntity(BlockPos pos, LevelChunk.EntityCreationType type) {
        if (!this.getBlockState(pos).hasBlockEntity()) {
            return null;
        }
        LevelChunk real = real();
        return real == null ? null : real.getBlockEntity(pos, type);
    }

    @Override
    public void setBlockEntity(BlockEntity blockEntity) {
        LevelChunk real = real();
        if (real != null) {
            real.setBlockEntity(blockEntity);
        } else {
            StandIns.logWriteOnce("a block entity set in a stand-in chunk was dropped (" + blockEntity.getBlockPos() + ")");
        }
    }

    @Override
    public void addAndRegisterBlockEntity(BlockEntity blockEntity) {
        LevelChunk real = real();
        if (real != null) {
            real.addAndRegisterBlockEntity(blockEntity);
        } else {
            StandIns.logWriteOnce("a block entity added to a stand-in chunk was dropped (" + blockEntity.getBlockPos() + ")");
        }
    }

    @Override
    public void removeBlockEntity(BlockPos pos) {
        LevelChunk real = real();
        if (real != null) {
            real.removeBlockEntity(pos);
        } else {
            StandIns.logWriteOnce("a block entity removal in a stand-in chunk was dropped (" + pos + ")");
        }
    }

    @Override
    public Map<BlockPos, BlockEntity> getBlockEntities() {
        return Map.of();
    }

    @Override
    public GameEventListenerRegistry getListenerRegistry(int sectionY) {
        return GameEventListenerRegistry.NOOP;
    }

    @Override
    public FullChunkStatus getFullStatus() {
        return FullChunkStatus.FULL;
    }

    @Override
    public void setUnsaved(boolean unsaved) {
    }

    @Override
    public boolean isUnsaved() {
        return false;
    }
}
