package net.stratrixa.skimview;

import com.mojang.serialization.Codec;
import com.mojang.serialization.DataResult;
import io.netty.buffer.Unpooled;
import it.unimi.dsi.fastutil.ints.Int2ObjectMap;
import it.unimi.dsi.fastutil.ints.Int2ObjectOpenHashMap;
import it.unimi.dsi.fastutil.objects.ReferenceOpenHashSet;
import java.util.ArrayList;
import java.util.BitSet;
import java.util.List;
import java.util.concurrent.ConcurrentHashMap;
import javax.annotation.Nullable;
import net.minecraft.core.Holder;
import net.minecraft.core.Registry;
import net.minecraft.core.SectionPos;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.ListTag;
import net.minecraft.nbt.LongArrayTag;
import net.minecraft.nbt.NbtOps;
import net.minecraft.nbt.StringTag;
import net.minecraft.nbt.Tag;
import net.minecraft.network.FriendlyByteBuf;
import net.minecraft.network.protocol.game.ClientboundLevelChunkWithLightPacket;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.util.Mth;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.biome.Biome;
import net.minecraft.world.level.biome.Biomes;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.entity.BlockEntityType;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.chunk.LevelChunkSection;
import net.minecraft.world.level.chunk.PalettedContainer;
import net.minecraft.world.level.chunk.PalettedContainerRO;
import net.minecraft.world.level.levelgen.Heightmap;

/**
 * Builds a chunk-with-light packet straight from a saved chunk NBT. Pure: it never touches a level,
 * so it can run on any thread. The byte layout follows ClientboundLevelChunkWithLightPacket#write,
 * ClientboundLevelChunkPacketData#write (+ BlockEntityInfo#write) and ClientboundLightUpdatePacketData#write.
 *
 * <p>Sections are written by a fast path that copies the saved palette and packed data straight into the network
 * form. It only handles the shapes for which the result is provably identical to decoding the section with the
 * vanilla codecs and writing a LevelChunkSection (the slow path); any other section goes through the slow path.
 */
public final class DiskChunkPacketBuilder {
    /** Same as ChunkSerializer.BLOCK_STATE_CODEC (private there). */
    private static final Codec<PalettedContainer<BlockState>> BLOCK_STATE_CODEC = PalettedContainer.codecRW(
            Block.BLOCK_STATE_REGISTRY, BlockState.CODEC, PalettedContainer.Strategy.SECTION_STATES, Blocks.AIR.defaultBlockState());

    private static final int SECTION_SIZE = 4096; // PalettedContainer.Strategy.SECTION_STATES.size()
    private static final int BIOME_SIZE = 64; // PalettedContainer.Strategy.SECTION_BIOMES.size()
    private static final long[] NO_DATA = new long[0]; // ZeroBitStorage.RAW

    /** Saved block-state palette entry -> decoded state. Global, cleared for each world (clearCache). */
    private static final ConcurrentHashMap<CompoundTag, BlockEntry> BLOCK_CACHE = new ConcurrentHashMap<>();

    private DiskChunkPacketBuilder() {}

    /** Per world: block state ids can change between worlds (joining a server with other mods remaps them for a while). */
    static void clearCache() {
        BLOCK_CACHE.clear();
    }

    /** Either a packet (reason OK) or a reason. {@code bytes} is the encoded packet size; {@code raw} only if asked for. */
    public record Result(@Nullable ClientboundLevelChunkWithLightPacket packet, BuildReason reason, int bytes, @Nullable byte[] raw) {
        static Result fail(BuildReason r) {
            return new Result(null, r, 0, null);
        }
    }

    /** Same as ChunkSerializer.makeBiomeCodec (private there). */
    static Codec<PalettedContainerRO<Holder<Biome>>> makeBiomeCodec(Registry<Biome> registry) {
        return PalettedContainer.codecRO(
                registry.asHolderIdMap(), registry.holderByNameCodec(), PalettedContainer.Strategy.SECTION_BIOMES,
                registry.getHolderOrThrow(Biomes.PLAINS));
    }

    /** May throw on unexpected data; callers must catch and treat it as {@link BuildReason#ERROR}. */
    public static Result build(CompoundTag tag, ChunkPos pos, BuildContext ctx, boolean includeBlockEntities) {
        return build(tag, pos, ctx, includeBlockEntities, false, false);
    }

    /**
     * @param slowOnly write every section through the codecs (the 1.0.0 way); used by selftest to compare
     * @param keepRaw  also return the encoded packet bytes
     */
    static Result build(CompoundTag tag, ChunkPos pos, BuildContext ctx, boolean includeBlockEntities, boolean slowOnly, boolean keepRaw) {
        // 1. checks
        if (!tag.contains("DataVersion", Tag.TAG_ANY_NUMERIC) || tag.getInt("DataVersion") != ctx.dataVersion()) {
            return Result.fail(BuildReason.DATA_VERSION);
        }
        if (tag.getInt("xPos") != pos.x || tag.getInt("zPos") != pos.z) {
            return Result.fail(BuildReason.POS_MISMATCH);
        }
        if (!"minecraft:full".equals(tag.getString("Status"))) {
            return Result.fail(BuildReason.STATUS_NOT_FULL);
        }
        if (!tag.getBoolean("isLightOn")) {
            return Result.fail(BuildReason.LIGHT_OFF);
        }

        // 2. block sections (same codecs and defaults as ChunkSerializer.read)
        ListTag sectionList = tag.getList("sections", Tag.TAG_COMPOUND);
        int count = ctx.sectionsCount();
        SectionOut[] sections = new SectionOut[count];
        Int2ObjectMap<CompoundTag> byY = new Int2ObjectOpenHashMap<>();
        for (int i = 0; i < sectionList.size(); i++) {
            CompoundTag st = sectionList.getCompound(i);
            int y = st.getByte("Y");
            byY.put(y, st);
            int idx = y - ctx.minSection();
            if (idx < 0 || idx >= count) {
                continue;
            }
            SectionOut fast = slowOnly ? null : fastSection(st, ctx);
            if (fast != null) {
                sections[idx] = fast;
                continue;
            }
            PalettedContainer<BlockState> states;
            if (st.contains("block_states", Tag.TAG_COMPOUND)) {
                DataResult<PalettedContainer<BlockState>> r = BLOCK_STATE_CODEC.parse(NbtOps.INSTANCE, st.getCompound("block_states"));
                if (r.error().isPresent() || r.result().isEmpty()) {
                    return Result.fail(BuildReason.SECTION_CODEC);
                }
                states = r.result().get();
            } else {
                states = new PalettedContainer<>(Block.BLOCK_STATE_REGISTRY, Blocks.AIR.defaultBlockState(),
                        PalettedContainer.Strategy.SECTION_STATES);
            }
            PalettedContainerRO<Holder<Biome>> biomes;
            if (st.contains("biomes", Tag.TAG_COMPOUND)) {
                DataResult<PalettedContainerRO<Holder<Biome>>> r = ctx.biomeCodec().parse(NbtOps.INSTANCE, st.getCompound("biomes"));
                if (r.error().isPresent() || r.result().isEmpty()) {
                    return Result.fail(BuildReason.SECTION_CODEC);
                }
                biomes = r.result().get();
            } else {
                biomes = new PalettedContainer<>(ctx.biomes().asHolderIdMap(), ctx.biomes().getHolderOrThrow(Biomes.PLAINS),
                        PalettedContainer.Strategy.SECTION_BIOMES);
            }
            sections[idx] = new SlowSection(new LevelChunkSection(states, biomes));
        }
        int sectionBytes = 0;
        for (int i = 0; i < count; i++) {
            if (sections[i] == null) {
                sections[i] = slowOnly ? new SlowSection(new LevelChunkSection(ctx.biomes())) : emptySection(ctx);
            }
            sectionBytes += sections[i].size();
        }

        // 3. light: light section index = Y - (minSection - 1); arrays are listed in mask bit order (ascending Y).
        int lightCount = count + 2;
        int minLight = ctx.minSection() - 1;
        BitSet skyMask = new BitSet();
        BitSet blockMask = new BitSet();
        List<byte[]> skyArrays = new ArrayList<>();
        List<byte[]> blockArrays = new ArrayList<>();
        for (int bit = 0; bit < lightCount; bit++) {
            CompoundTag st = byY.get(bit + minLight);
            if (st == null) {
                continue;
            }
            if (st.contains("BlockLight", Tag.TAG_BYTE_ARRAY)) {
                byte[] d = st.getByteArray("BlockLight");
                if (d.length != 2048) {
                    return Result.fail(BuildReason.BAD_LIGHT);
                }
                blockMask.set(bit);
                blockArrays.add(d);
            }
            if (ctx.hasSkyLight() && st.contains("SkyLight", Tag.TAG_BYTE_ARRAY)) {
                byte[] d = st.getByteArray("SkyLight");
                if (d.length != 2048) {
                    return Result.fail(BuildReason.BAD_LIGHT);
                }
                skyMask.set(bit);
                skyArrays.add(d);
            }
        }

        // A section without saved sky light that lies below one with sky light is completely dark. The live light
        // engine reports those in the "empty" mask; without it the client would copy the light of the section above
        // into them (caves under a flat surface would look sunlit).
        BitSet emptySkyMask = new BitSet();
        for (int bit = skyMask.length() - 2; bit >= 0; bit--) {
            if (!skyMask.get(bit)) {
                emptySkyMask.set(bit);
            }
        }

        // The light engine keeps a block light layer for each section within one of a section with blocks; what is not saved
        // of those is dark, and vanilla lists it in the "empty" mask. Said here for the blocks of this chunk. Vanilla also has
        // layers next to the blocks of the neighbour chunks, which cannot be seen from here: left out, the client makes them
        // dark by itself.
        BitSet emptyBlockMask = new BitSet();
        for (int i = 0; i < count; i++) {
            if (sections[i].hasBlocks()) {
                emptyBlockMask.set(i, i + 3); // section i is light section i + 1
            }
        }
        emptyBlockMask.andNot(blockMask);

        // 4. heightmaps sent to the client
        CompoundTag disk = tag.getCompound("Heightmaps");
        CompoundTag heightmaps = new CompoundTag();
        for (Heightmap.Types type : Heightmap.Types.values()) {
            if (!type.sendToClient()) {
                continue;
            }
            String key = type.getSerializationKey();
            if (!disk.contains(key, Tag.TAG_LONG_ARRAY)) {
                return Result.fail(BuildReason.HEIGHTMAP_MISSING);
            }
            heightmaps.put(key, new LongArrayTag(disk.getLongArray(key)));
        }

        // 5/6. write the packet bytes, then let the packet read them
        FriendlyByteBuf out = new FriendlyByteBuf(Unpooled.buffer(sectionBytes + 8192));
        try {
            // ClientboundLevelChunkWithLightPacket#write
            out.writeInt(pos.x);
            out.writeInt(pos.z);
            // ClientboundLevelChunkPacketData#write
            out.writeNbt(heightmaps);
            out.writeVarInt(sectionBytes);
            int start = out.writerIndex();
            for (SectionOut s : sections) {
                s.write(out);
            }
            // PalettedContainer.Data#getSerializedSize counts the VarInt of the number of values, not of the longs written:
            // one byte too many for each section of a single block. Vanilla leaves those bytes 0 at the end of its buffer.
            int slack = sectionBytes - (out.writerIndex() - start);
            if (slack < 0 || slack > count) {
                throw new IllegalStateException("section size mismatch: expected " + sectionBytes + ", wrote " + (out.writerIndex() - start));
            }
            out.writeZero(slack);
            writeBlockEntities(out, tag, includeBlockEntities);
            // ClientboundLightUpdatePacketData#write
            out.writeBitSet(skyMask);
            out.writeBitSet(blockMask);
            out.writeBitSet(emptySkyMask);
            out.writeBitSet(emptyBlockMask);
            out.writeCollection(skyArrays, FriendlyByteBuf::writeByteArray);
            out.writeCollection(blockArrays, FriendlyByteBuf::writeByteArray);
            int bytes = out.readableBytes();
            byte[] raw = null;
            if (keepRaw) {
                raw = new byte[bytes];
                out.getBytes(out.readerIndex(), raw);
            }
            ClientboundLevelChunkWithLightPacket packet = new ClientboundLevelChunkWithLightPacket(out);
            return new Result(packet, BuildReason.OK, bytes, raw);
        } finally {
            out.release();
        }
    }

    // ---------------------------------------------------------------- sections

    /** One chunk section in network form: LevelChunkSection#getSerializedSize and #write. */
    private interface SectionOut {
        int size();

        /** !LevelChunkSection#hasOnlyAir. */
        boolean hasBlocks();

        void write(FriendlyByteBuf out);
    }

    /** The 1.0.0 way: a LevelChunkSection decoded with the vanilla codecs. */
    private record SlowSection(LevelChunkSection section) implements SectionOut {
        @Override
        public int size() {
            return section.getSerializedSize();
        }

        @Override
        public boolean hasBlocks() {
            return !section.hasOnlyAir();
        }

        @Override
        public void write(FriendlyByteBuf out) {
            section.write(out);
        }
    }

    /** LevelChunkSection#write: short nonEmptyBlockCount, block states container, biomes container. */
    private record FastSection(short nonEmptyBlockCount, Container states, Container biomes) implements SectionOut {
        @Override
        public int size() {
            return 2 + states.size() + biomes.size();
        }

        @Override
        public boolean hasBlocks() {
            return nonEmptyBlockCount != 0;
        }

        @Override
        public void write(FriendlyByteBuf out) {
            out.writeShort(nonEmptyBlockCount);
            states.write(out);
            biomes.write(out);
        }
    }

    /**
     * PalettedContainer.Data in network form. bits 0 = SingleValuePalette (one id), otherwise a Linear/HashMap
     * palette (VarInt count + ids in palette index order). {@code data} is the SimpleBitStorage raw array, {@code values}
     * the number of values in it.
     */
    private record Container(int bits, int[] ids, long[] data, int values) {
        /** PalettedContainer.Data#getSerializedSize (up to one byte more than write() writes, see build). */
        int size() {
            int palette;
            if (bits == 0) {
                palette = FriendlyByteBuf.getVarIntSize(ids[0]);
            } else {
                palette = FriendlyByteBuf.getVarIntSize(ids.length);
                for (int id : ids) {
                    palette += FriendlyByteBuf.getVarIntSize(id);
                }
            }
            return 1 + palette + FriendlyByteBuf.getVarIntSize(values) + data.length * 8;
        }

        /** PalettedContainer.Data#write. */
        void write(FriendlyByteBuf out) {
            out.writeByte(bits);
            if (bits == 0) {
                out.writeVarInt(ids[0]);
            } else {
                out.writeVarInt(ids.length);
                for (int id : ids) {
                    out.writeVarInt(id);
                }
            }
            out.writeLongArray(data);
        }
    }

    /** A saved palette entry decoded once: the state, its network id and how much it adds to nonEmptyBlockCount. */
    private record BlockEntry(BlockState state, int id, int weight) {}

    /** Same as {@code new LevelChunkSection(biomeRegistry)}: all air, all plains, count 0. */
    private static SectionOut emptySection(BuildContext ctx) {
        return new FastSection((short) 0, new Container(0, new int[] {ctx.airId()}, NO_DATA, SECTION_SIZE),
                new Container(0, new int[] {ctx.plainsId()}, NO_DATA, BIOME_SIZE));
    }

    /** The section in network form, or null if it has to go through the codecs. */
    @Nullable
    private static SectionOut fastSection(CompoundTag st, BuildContext ctx) {
        Container states;
        short nonEmpty;
        if (st.contains("block_states", Tag.TAG_COMPOUND)) {
            CompoundTag bs = st.getCompound("block_states");
            if (!(bs.get("palette") instanceof ListTag list) || list.getElementType() != Tag.TAG_COMPOUND) {
                return null;
            }
            int n = list.size();
            // 0 entries: SingleValuePalette without a value; >256: GlobalPalette (data is re-packed by unpack)
            if (n < 1 || n > 256) {
                return null;
            }
            BlockEntry[] entries = new BlockEntry[n];
            for (int i = 0; i < n; i++) {
                BlockEntry e = blockEntry(list.getCompound(i));
                if (e == null) {
                    return null;
                }
                entries[i] = e;
            }
            int[] ids = new int[n];
            for (int i = 0; i < n; i++) {
                ids[i] = entries[i].id();
            }
            // Strategy.SECTION_STATES via calculateBitsForSerialization: ceillog2 0 -> single (0),
            // 1..4 -> linear (4), 5..8 -> hash map (5..8)
            int bits = n == 1 ? 0 : (n <= 16 ? 4 : Mth.ceillog2(n));
            if (bits == 0) {
                // unpack ignores "data" here (ZeroBitStorage); count() reports the single value 4096 times
                states = new Container(0, ids, NO_DATA, SECTION_SIZE);
                nonEmpty = (short) (SECTION_SIZE * entries[0].weight());
            } else {
                if (n > 16 && hasDuplicates(entries)) {
                    // HashMapPalette would not keep the saved index order for repeated states
                    return null;
                }
                long[] data = packedData(bs, bits, SECTION_SIZE);
                if (data == null) {
                    return null;
                }
                int[] counts = countIndices(data, bits, SECTION_SIZE);
                int sum = 0;
                for (int i = 0; i < counts.length; i++) {
                    if (counts[i] == 0) {
                        continue;
                    }
                    if (i >= n) {
                        // the codec path throws MissingPaletteEntryException in recalcBlockCounts
                        return null;
                    }
                    sum += counts[i] * entries[i].weight();
                }
                states = new Container(bits, ids, data, SECTION_SIZE);
                nonEmpty = (short) sum;
            }
        } else {
            states = new Container(0, new int[] {ctx.airId()}, NO_DATA, SECTION_SIZE);
            nonEmpty = 0;
        }

        Container biomes;
        if (st.contains("biomes", Tag.TAG_COMPOUND)) {
            CompoundTag bm = st.getCompound("biomes");
            if (!(bm.get("palette") instanceof ListTag list) || list.getElementType() != Tag.TAG_STRING) {
                return null;
            }
            int n = list.size();
            // Strategy.SECTION_BIOMES: ceillog2 0 -> single, 1..3 -> linear (1..3 bits), more -> global
            if (n < 1 || n > 8) {
                return null;
            }
            int[] ids = new int[n];
            for (int i = 0; i < n; i++) {
                Integer id = biomeId(ctx, list.getString(i));
                if (id == null) {
                    return null;
                }
                ids[i] = id;
            }
            int bits = Mth.ceillog2(n);
            if (bits == 0) {
                biomes = new Container(0, ids, NO_DATA, BIOME_SIZE);
            } else {
                // Biome indices are never looked up while building, so out-of-range ones are written as they are
                // (same as the codec path).
                long[] data = packedData(bm, bits, BIOME_SIZE);
                if (data == null) {
                    return null;
                }
                biomes = new Container(bits, ids, data, BIOME_SIZE);
            }
        } else {
            biomes = new Container(0, new int[] {ctx.plainsId()}, NO_DATA, BIOME_SIZE);
        }
        return new FastSection(nonEmpty, states, biomes);
    }

    /** The saved "data" long array if it has exactly the length SimpleBitStorage(bits, size, data) accepts. */
    @Nullable
    private static long[] packedData(CompoundTag container, int bits, int size) {
        if (!(container.get("data") instanceof LongArrayTag tag)) {
            return null;
        }
        long[] data = tag.getAsLongArray();
        int perLong = 64 / bits;
        if (data.length != (size + perLong - 1) / perLong) {
            return null;
        }
        return data;
    }

    /** How often each palette index occurs among the first {@code size} values (SimpleBitStorage#getAll order). */
    private static int[] countIndices(long[] data, int bits, int size) {
        int[] counts = new int[1 << bits];
        long mask = (1L << bits) - 1L;
        int perLong = 64 / bits;
        int i = 0;
        for (long word : data) {
            for (int k = 0; k < perLong && i < size; k++, i++) {
                counts[(int) (word & mask)]++;
                word >>>= bits;
            }
        }
        return counts;
    }

    private static boolean hasDuplicates(BlockEntry[] entries) {
        ReferenceOpenHashSet<BlockState> seen = new ReferenceOpenHashSet<>(entries.length);
        for (BlockEntry e : entries) {
            if (!seen.add(e.state())) {
                return true;
            }
        }
        return false;
    }

    /** Decodes a palette entry with the same codec as BLOCK_STATE_CODEC; null if it does not decode cleanly. */
    @Nullable
    private static BlockEntry blockEntry(CompoundTag t) {
        BlockEntry e = BLOCK_CACHE.get(t);
        if (e != null) {
            return e;
        }
        DataResult<BlockState> r = BlockState.CODEC.parse(NbtOps.INSTANCE, t);
        if (r.error().isPresent() || r.result().isEmpty()) {
            return null;
        }
        BlockState state = r.result().get();
        // LevelChunkSection.recalcBlockCounts adds a block once for !isAir() and once more for a non-empty fluid
        int weight = (state.isAir() ? 0 : 1) + (state.getFluidState().isEmpty() ? 0 : 1);
        e = new BlockEntry(state, Block.BLOCK_STATE_REGISTRY.getId(state), weight);
        BLOCK_CACHE.putIfAbsent(t.copy(), e);
        return e;
    }

    /** Network id of a saved biome name (same codec as the biome codec); null if it does not decode cleanly. */
    @Nullable
    private static Integer biomeId(BuildContext ctx, String name) {
        Integer id = ctx.biomeIds().get(name);
        if (id != null) {
            return id;
        }
        DataResult<Holder<Biome>> r = ctx.biomes().holderByNameCodec().parse(NbtOps.INSTANCE, StringTag.valueOf(name));
        if (r.error().isPresent() || r.result().isEmpty()) {
            return null;
        }
        id = ctx.biomes().asHolderIdMap().getId(r.result().get());
        ctx.biomeIds().putIfAbsent(name, id);
        return id;
    }

    // ---------------------------------------------------------------- block entities

    /** Same shape as ClientboundLevelChunkPacketData.BlockEntityInfo#write, but the tag is always null. */
    private static void writeBlockEntities(FriendlyByteBuf out, CompoundTag tag, boolean include) {
        if (!include) {
            out.writeVarInt(0);
            return;
        }
        ListTag list = tag.getList("block_entities", Tag.TAG_COMPOUND);
        List<CompoundTag> entries = new ArrayList<>();
        List<BlockEntityType<?>> types = new ArrayList<>();
        for (int i = 0; i < list.size(); i++) {
            CompoundTag be = list.getCompound(i);
            ResourceLocation id = ResourceLocation.tryParse(be.getString("id"));
            BlockEntityType<?> type = id == null ? null : BuiltInRegistries.BLOCK_ENTITY_TYPE.getOptional(id).orElse(null);
            if (type == null) {
                continue;
            }
            entries.add(be);
            types.add(type);
        }
        out.writeVarInt(entries.size());
        for (int i = 0; i < entries.size(); i++) {
            CompoundTag be = entries.get(i);
            out.writeByte(SectionPos.sectionRelative(be.getInt("x")) << 4 | SectionPos.sectionRelative(be.getInt("z")));
            out.writeShort(be.getInt("y"));
            out.writeId(BuiltInRegistries.BLOCK_ENTITY_TYPE, types.get(i));
            out.writeNbt(null);
        }
    }
}
