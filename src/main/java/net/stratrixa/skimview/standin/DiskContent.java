package net.stratrixa.skimview.standin;

import com.mojang.serialization.Codec;
import java.util.EnumMap;
import java.util.Map;
import java.util.Optional;
import javax.annotation.Nullable;
import net.minecraft.core.Holder;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.ListTag;
import net.minecraft.nbt.NbtOps;
import net.minecraft.nbt.Tag;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.biome.Biome;
import net.minecraft.world.level.biome.Biomes;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.chunk.LevelChunkSection;
import net.minecraft.world.level.chunk.PalettedContainer;
import net.minecraft.world.level.chunk.PalettedContainerRO;
import net.minecraft.world.level.chunk.ChunkStatus;
import net.minecraft.world.level.levelgen.Heightmap;
import net.stratrixa.skimview.BuildContext;

/** Stand-in contents from a saved chunk, read the way ChunkSerializer.read reads sections and heightmaps. Pure. */
final class DiskContent {
    /** Same as ChunkSerializer.BLOCK_STATE_CODEC (private there). */
    private static final Codec<PalettedContainer<BlockState>> BLOCK_STATE_CODEC = PalettedContainer.codecRW(
            Block.BLOCK_STATE_REGISTRY, BlockState.CODEC, PalettedContainer.Strategy.SECTION_STATES, Blocks.AIR.defaultBlockState());

    enum Kind {
        OK,
        /** No saved chunk: the chunk has not been generated. */
        UNGENERATED,
        /** A saved chunk that is not full (generation stopped part way): not generated, but its proto chunk is on disk. */
        PARTIAL,
        /** Saved, but not usable (other data version, wrong position, unreadable section). */
        UNUSABLE
    }

    /**
     * @param protoStatus     PARTIAL: the status the saved chunk had reached
     * @param protoStructures PARTIAL: its saved structure starts and references (null if none were saved)
     */
    record Parsed(Kind kind, @Nullable StandInContent content, @Nullable ChunkStatus protoStatus, @Nullable CompoundTag protoStructures) {
        Parsed(Kind kind, @Nullable StandInContent content) {
            this(kind, content, null, null);
        }
    }

    private static final Parsed UNGENERATED = new Parsed(Kind.UNGENERATED, null);
    private static final Parsed PARTIAL = new Parsed(Kind.PARTIAL, null);
    private static final Parsed UNUSABLE = new Parsed(Kind.UNUSABLE, null);

    private DiskContent() {}

    static Parsed parse(Optional<CompoundTag> opt, ChunkPos pos, BuildContext ctx) {
        if (opt == null || opt.isEmpty()) {
            return UNGENERATED;
        }
        CompoundTag tag = opt.get();
        // No data fixing: an old chunk is left to vanilla.
        if (!tag.contains("DataVersion", Tag.TAG_ANY_NUMERIC) || tag.getInt("DataVersion") != ctx.dataVersion()) {
            return UNUSABLE;
        }
        if (!"minecraft:full".equals(tag.getString("Status"))) {
            // Its structure data is kept, so that structure lookups (which only need a chunk that far along) are answered
            // without loading it. Read as ChunkSerializer.read reads it.
            if (tag.getInt("xPos") != pos.x || tag.getInt("zPos") != pos.z || !tag.contains("structures", Tag.TAG_COMPOUND)) {
                return PARTIAL;
            }
            return new Parsed(Kind.PARTIAL, null, ChunkStatus.byName(tag.getString("Status")), tag.getCompound("structures"));
        }
        if (tag.getInt("xPos") != pos.x || tag.getInt("zPos") != pos.z) {
            return UNUSABLE;
        }

        ListTag list = tag.getList("sections", Tag.TAG_COMPOUND);
        LevelChunkSection[] sections = new LevelChunkSection[ctx.sectionsCount()];
        Codec<PalettedContainerRO<Holder<Biome>>> biomeCodec = ctx.biomeCodec();
        for (int i = 0; i < list.size(); i++) {
            CompoundTag st = list.getCompound(i);
            int idx = st.getByte("Y") - ctx.minSection();
            if (idx < 0 || idx >= sections.length) {
                continue;
            }
            PalettedContainer<BlockState> states;
            if (st.contains("block_states", Tag.TAG_COMPOUND)) {
                Optional<PalettedContainer<BlockState>> r =
                        BLOCK_STATE_CODEC.parse(NbtOps.INSTANCE, st.getCompound("block_states")).resultOrPartial(e -> {});
                if (r.isEmpty()) {
                    return UNUSABLE;
                }
                states = r.get();
            } else {
                states = new PalettedContainer<>(Block.BLOCK_STATE_REGISTRY, Blocks.AIR.defaultBlockState(),
                        PalettedContainer.Strategy.SECTION_STATES);
            }
            PalettedContainerRO<Holder<Biome>> biomes;
            if (st.contains("biomes", Tag.TAG_COMPOUND)) {
                Optional<PalettedContainerRO<Holder<Biome>>> r =
                        biomeCodec.parse(NbtOps.INSTANCE, st.getCompound("biomes")).resultOrPartial(e -> {});
                if (r.isEmpty()) {
                    return UNUSABLE;
                }
                biomes = r.get();
            } else {
                biomes = new PalettedContainer<>(ctx.biomes().asHolderIdMap(), ctx.biomes().getHolderOrThrow(Biomes.PLAINS),
                        PalettedContainer.Strategy.SECTION_BIOMES);
            }
            sections[idx] = new LevelChunkSection(states, biomes);
        }
        for (int i = 0; i < sections.length; i++) {
            if (sections[i] == null) {
                sections[i] = new LevelChunkSection(ctx.biomes());
            }
        }

        Map<Heightmap.Types, long[]> heightmaps = new EnumMap<>(Heightmap.Types.class);
        CompoundTag hm = tag.getCompound("Heightmaps");
        for (Heightmap.Types type : ChunkStatus.FULL.heightmapsAfter()) {
            String key = type.getSerializationKey();
            if (hm.contains(key, Tag.TAG_LONG_ARRAY)) {
                heightmaps.put(type, hm.getLongArray(key));
            }
        }
        // structures are unpacked on the server thread, like vanilla does when it loads a chunk
        return new Parsed(Kind.OK, new StandInContent(sections, heightmaps, StandInContent.Origin.DISK,
                tag.getCompound("structures"), null, null,
                tag.contains("ForgeCaps", Tag.TAG_COMPOUND) ? tag.getCompound("ForgeCaps") : null, null));
    }
}
