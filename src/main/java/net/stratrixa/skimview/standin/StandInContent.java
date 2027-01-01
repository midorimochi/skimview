package net.stratrixa.skimview.standin;

import it.unimi.dsi.fastutil.longs.LongOpenHashSet;
import it.unimi.dsi.fastutil.longs.LongSet;
import java.util.EnumMap;
import java.util.HashMap;
import javax.annotation.Nullable;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.world.level.levelgen.structure.Structure;
import net.minecraft.world.level.levelgen.structure.StructureStart;
import java.util.Map;
import net.minecraft.world.level.chunk.LevelChunk;
import net.minecraft.world.level.chunk.ChunkStatus;
import net.minecraft.world.level.chunk.LevelChunkSection;
import net.minecraft.world.level.levelgen.Heightmap;

/**
 * Contents of a stand-in chunk, made on a worker thread. Never changed after it is made, so the sections may be shared.
 *
 * @param sections   one per section of the dimension; null entries become empty (air) sections
 * @param heightmaps raw heightmap data by type; missing types are computed from the blocks
 * @param capsTag    1.20.1: the saved capabilities other mods attached to the chunk (they are read from the stand-in too)
 * @param live       the chunk in memory these contents were taken from; it answers for its capabilities itself
 */
public record StandInContent(LevelChunkSection[] sections, Map<Heightmap.Types, long[]> heightmaps, Origin origin,
                             @Nullable CompoundTag structuresTag, @Nullable Map<Structure, StructureStart> starts,
                             @Nullable Map<Structure, LongSet> references, @Nullable CompoundTag capsTag, @Nullable LevelChunk live) {
    /** Without capabilities. */
    public StandInContent(LevelChunkSection[] sections, Map<Heightmap.Types, long[]> heightmaps, Origin origin, @Nullable CompoundTag structuresTag,
                          @Nullable Map<Structure, StructureStart> starts, @Nullable Map<Structure, LongSet> references) {
        this(sections, heightmaps, origin, structuresTag, starts, references, null, null);
    }

    /** Without structure data (no structure starts or references). */
    public StandInContent(LevelChunkSection[] sections, Map<Heightmap.Types, long[]> heightmaps, Origin origin) {
        this(sections, heightmaps, origin, null, null, null);
    }

    /** True if structure starts and references are known (as saved), so the chunk can answer structure lookups. */
    public boolean hasStructures() {
        return structuresTag != null || starts != null;
    }

    /**
     * The contents of a real chunk that is being unloaded, or is in memory below FULL (server thread). Its sections are
     * shared, not copied: an unloaded chunk is never written again, and one below FULL is not written before it becomes
     * FULL, when ChunkEvent.Load drops the stand-in.
     */
    static StandInContent fromLive(LevelChunk chunk) {
        Map<Heightmap.Types, long[]> hm = new EnumMap<>(Heightmap.Types.class);
        for (Map.Entry<Heightmap.Types, Heightmap> e : chunk.getHeightmaps()) {
            if (ChunkStatus.FULL.heightmapsAfter().contains(e.getKey())) {
                hm.put(e.getKey(), e.getValue().getRawData().clone());
            }
        }
        Map<Structure, LongSet> refs = new HashMap<>();
        chunk.getAllReferences().forEach((s, set) -> refs.put(s, new LongOpenHashSet(set)));
        return new StandInContent(chunk.getSections().clone(), hm, Origin.DISK, null, new HashMap<>(chunk.getAllStarts()), refs, null, chunk);
    }

    public enum Origin {
        /** The saved full chunk. */
        DISK,
        /** Terrain computed from the seed (not built yet: M2). */
        PREVIEW
    }
}
