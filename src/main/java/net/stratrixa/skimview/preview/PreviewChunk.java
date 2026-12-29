package net.stratrixa.skimview.preview;

import io.netty.buffer.ByteBuf;
import io.netty.buffer.Unpooled;
import java.util.BitSet;
import java.util.List;
import java.util.Map;
import net.minecraft.core.RegistryAccess;
import net.minecraft.core.SectionPos;
import net.minecraft.core.registries.Registries;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.LongArrayTag;
import net.minecraft.network.FriendlyByteBuf;
import net.minecraft.network.RegistryFriendlyByteBuf;
import net.minecraft.network.codec.ByteBufCodecs;
import net.minecraft.network.protocol.game.ClientboundLevelChunkWithLightPacket;
import net.minecraft.world.level.block.entity.BlockEntityType;
import net.minecraft.world.level.chunk.LevelChunkSection;
import net.minecraft.world.level.levelgen.Heightmap;
import net.stratrixa.skimview.standin.StandInContent;

/**
 * Preview terrain of one chunk. Never changed after it is made, so any thread may read it. The sections are
 * also handed to stand-in chunks.
 *
 * <p>Hundreds are kept for some seconds each, and all that is kept has to be copied by the garbage collector. So only what a packet
 * cannot be made without stays here, as small as is cheap: the sections are encoded when a packet is made (once per
 * chunk and player), and the light is packed.
 */
public final class PreviewChunk {
    /** To make packets in. Heap memory of the thread, so nothing has to be released. */
    private static final class Buffers {
        final ByteBuf sections = Unpooled.buffer(32 << 10);
        final ByteBuf packet = Unpooled.buffer(64 << 10);
        final byte[] light = new byte[PackedLight.SIZE];
    }

    private static final ThreadLocal<Buffers> BUFFERS = ThreadLocal.withInitial(Buffers::new);
    /** A thread does not keep larger buffers than this. */
    private static final int MAX_KEPT = 1 << 20;

    public final int x;
    public final int z;
    /** One per section of the dimension, none null. The same one may be in several places (see Terrain). */
    final LevelChunkSection[] sections;
    /** Raw heightmaps (packed for the dimension's full height) of every FULL-chunk type. */
    final Map<Heightmap.Types, long[]> heightmaps;
    /** {@link Terrain#writing} */
    private final Object writing;
    /** Light section index = section index + 1. Arrays in mask bit order, each {@link PackedLight}. */
    private final BitSet skyMask;
    private final BitSet emptySkyMask;
    private final List<byte[]> skyArrays;
    private final BitSet blockMask;
    private final BitSet emptyBlockMask;
    private final List<byte[]> blockArrays;
    /** Block entities placed by structures: packed xz (as BlockEntityInfo), y, type. */
    private final byte[] bePackedXZ;
    private final short[] beY;
    private final BlockEntityType<?>[] beTypes;

    // diagnostics
    /** Lowest and highest+1 block Y computed from noise. */
    public final int computedMinY;
    public final int computedTop;
    /** Times the slice had to be computed again (terrain reached the top or bottom of the slice). */
    public final int retries;
    /** The chunk was taken for open sea (only the slice around sea level). */
    public final boolean ocean;
    public final long buildNanos;

    PreviewChunk(int x, int z, LevelChunkSection[] sections, Map<Heightmap.Types, long[]> heightmaps, Object writing,
                 BitSet skyMask, BitSet emptySkyMask, List<byte[]> skyArrays, BitSet blockMask, BitSet emptyBlockMask,
                 List<byte[]> blockArrays, byte[] bePackedXZ, short[] beY, BlockEntityType<?>[] beTypes, int computedMinY, int computedTop, int retries, boolean ocean, long buildNanos) {
        this.x = x;
        this.z = z;
        this.sections = sections;
        this.heightmaps = heightmaps;
        this.writing = writing;
        this.skyMask = skyMask;
        this.emptySkyMask = emptySkyMask;
        this.skyArrays = skyArrays;
        this.blockMask = blockMask;
        this.emptyBlockMask = emptyBlockMask;
        this.blockArrays = blockArrays;
        this.bePackedXZ = bePackedXZ;
        this.beY = beY;
        this.beTypes = beTypes;
        this.computedMinY = computedMinY;
        this.computedTop = computedTop;
        this.retries = retries;
        this.ocean = ocean;
        this.buildNanos = buildNanos;
    }

    public StandInContent toStandIn() {
        // a chunk has a section object of its own in each place (other mods note things there)
        LevelChunkSection[] own = sections.clone();
        for (int i = 1; i < own.length; i++) {
            if (sections[i] == sections[i - 1]) {
                own[i] = new LevelChunkSection(sections[i].getStates(), sections[i].getBiomes());
            }
        }
        return new StandInContent(own, heightmaps, StandInContent.Origin.PREVIEW);
    }

    public int blockEntityCount() {
        return beTypes.length;
    }

    /** For compare: the sky light the client shows here, y counted from the bottom of the dimension. */
    int skyLight(int lx, int y, int lz) {
        int s = (y >> 4) + 1;
        if (skyMask.get(s)) {
            return nibble(PackedLight.unpack(skyArrays.get(skyMask.get(0, s).cardinality())), lx, y & 15, lz);
        }
        return s > skyMask.length() - 1 ? 15 : 0;
    }

    /** For compare: the block light the client shows here. */
    int blockLight(int lx, int y, int lz) {
        int s = (y >> 4) + 1;
        return blockMask.get(s) ? nibble(PackedLight.unpack(blockArrays.get(blockMask.get(0, s).cardinality())), lx, y & 15, lz) : 0;
    }

    static int nibble(byte[] data, int lx, int ly, int lz) {
        int i = ly << 8 | lz << 4 | lx;
        return data[i >> 1] >> (i & 1) * 4 & 15;
    }

    /** A packet and its encoded size. */
    public record Packet(ClientboundLevelChunkWithLightPacket packet, int bytes) {}

    /**
     * The chunk-with-light packet: same byte layout as ClientboundLevelChunkWithLightPacket#write, decoded with the
     * vanilla codec (which copies everything out of the buffer). Block entities are sent as type and position only (as for
     * disk chunks).
     */
    public Packet packet(RegistryAccess access, boolean includeBlockEntities) {
        Buffers buffers = BUFFERS.get();
        try {
            // LevelChunkSection#write, as ClientboundLevelChunkPacketData does
            FriendlyByteBuf blocks = new FriendlyByteBuf(buffers.sections.clear());
            synchronized (writing) {
                for (LevelChunkSection s : sections) {
                    s.write(blocks);
                }
            }
            RegistryFriendlyByteBuf out = new RegistryFriendlyByteBuf(buffers.packet.clear(), access);
            out.writeInt(x);
            out.writeInt(z);
            // ClientboundLevelChunkPacketData#write
            CompoundTag client = new CompoundTag();
            for (Map.Entry<Heightmap.Types, long[]> e : heightmaps.entrySet()) {
                if (e.getKey().sendToClient()) {
                    client.put(e.getKey().getSerializationKey(), new LongArrayTag(e.getValue()));
                }
            }
            out.writeNbt(client);
            out.writeVarInt(blocks.readableBytes());
            out.writeBytes(buffers.sections);
            int n = includeBlockEntities ? beTypes.length : 0;
            out.writeVarInt(n);
            for (int i = 0; i < n; i++) {
                out.writeByte(bePackedXZ[i]);
                out.writeShort(beY[i]);
                ByteBufCodecs.registry(Registries.BLOCK_ENTITY_TYPE).encode(out, beTypes[i]);
                out.writeNbt(null);
            }
            // ClientboundLightUpdatePacketData#write
            out.writeBitSet(skyMask);
            out.writeBitSet(blockMask);
            out.writeBitSet(emptySkyMask);
            out.writeBitSet(emptyBlockMask);
            writeLight(out, skyArrays, buffers.light);
            writeLight(out, blockArrays, buffers.light);
            int bytes = out.readableBytes();
            return new Packet(ClientboundLevelChunkWithLightPacket.STREAM_CODEC.decode(out), bytes);
        } finally {
            if (buffers.sections.capacity() + buffers.packet.capacity() > MAX_KEPT) {
                BUFFERS.remove();
            }
        }
    }

    /** As writeCollection with ClientboundLightUpdatePacketData.DATA_LAYER_STREAM_CODEC. */
    private static void writeLight(FriendlyByteBuf out, List<byte[]> packed, byte[] scratch) {
        out.writeVarInt(packed.size());
        for (byte[] p : packed) {
            out.writeByteArray(PackedLight.unpack(p, scratch));
        }
    }

    static byte packXZ(int blockX, int blockZ) {
        return (byte) (SectionPos.sectionRelative(blockX) << 4 | SectionPos.sectionRelative(blockZ));
    }
}
