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
import net.minecraft.network.RegistryFriendlyByteBuf;
import net.minecraft.network.codec.ByteBufCodecs;
import net.minecraft.network.codec.StreamCodec;
import net.minecraft.network.protocol.game.ClientboundLevelChunkWithLightPacket;
import net.minecraft.world.level.block.entity.BlockEntityType;
import net.minecraft.world.level.chunk.LevelChunkSection;
import net.minecraft.world.level.levelgen.Heightmap;
import net.stratrixa.skimview.standin.StandInContent;

/**
 * Preview terrain of one chunk. Never changed after it is made, so any thread may read it. The sections are
 * also handed to stand-in chunks; the network form of the sections is encoded once by the builder thread, because
 * PalettedContainer.write takes a lock that throws when two threads write the same container at once.
 */
public final class PreviewChunk {
    /** Same as ClientboundLightUpdatePacketData.DATA_LAYER_STREAM_CODEC (private there). */
    private static final StreamCodec<ByteBuf, byte[]> DATA_LAYER_CODEC = ByteBufCodecs.byteArray(2048);

    public final int x;
    public final int z;
    /** One per section of the dimension, none null. */
    final LevelChunkSection[] sections;
    /** Raw heightmaps (packed for the dimension's full height) of every FULL-chunk type. */
    final Map<Heightmap.Types, long[]> heightmaps;
    /** The types sent to the client, as ClientboundLevelChunkPacketData writes them. */
    private final CompoundTag clientHeightmaps;
    private final byte[] sectionBytes;
    /** Light section index = section index + 1. Arrays in mask bit order. */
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

    PreviewChunk(int x, int z, LevelChunkSection[] sections, Map<Heightmap.Types, long[]> heightmaps, CompoundTag clientHeightmaps,
                 byte[] sectionBytes, BitSet skyMask, BitSet emptySkyMask, List<byte[]> skyArrays, BitSet blockMask, BitSet emptyBlockMask,
                 List<byte[]> blockArrays, byte[] bePackedXZ, short[] beY, BlockEntityType<?>[] beTypes, int computedMinY, int computedTop, int retries, boolean ocean, long buildNanos) {
        this.x = x;
        this.z = z;
        this.sections = sections;
        this.heightmaps = heightmaps;
        this.clientHeightmaps = clientHeightmaps;
        this.sectionBytes = sectionBytes;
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
        return new StandInContent(sections, heightmaps, StandInContent.Origin.PREVIEW);
    }

    public int blockEntityCount() {
        return beTypes.length;
    }

    /** For compare: the sky light the client shows here, y counted from the bottom of the dimension. */
    int skyLight(int lx, int y, int lz) {
        int s = (y >> 4) + 1;
        if (skyMask.get(s)) {
            return nibble(skyArrays.get(skyMask.get(0, s).cardinality()), lx, y & 15, lz);
        }
        return s > skyMask.length() - 1 ? 15 : 0;
    }

    /** For compare: the block light the client shows here. */
    int blockLight(int lx, int y, int lz) {
        int s = (y >> 4) + 1;
        return blockMask.get(s) ? nibble(blockArrays.get(blockMask.get(0, s).cardinality()), lx, y & 15, lz) : 0;
    }

    static int nibble(byte[] data, int lx, int ly, int lz) {
        int i = ly << 8 | lz << 4 | lx;
        return data[i >> 1] >> (i & 1) * 4 & 15;
    }

    /** A packet and its encoded size. */
    public record Packet(ClientboundLevelChunkWithLightPacket packet, int bytes) {}

    /**
     * The chunk-with-light packet: same byte layout as ClientboundLevelChunkWithLightPacket#write, decoded with the
     * vanilla codec. Block entities are sent as type and position only (as for disk chunks).
     */
    public Packet packet(RegistryAccess access, boolean includeBlockEntities) {
        RegistryFriendlyByteBuf out = new RegistryFriendlyByteBuf(Unpooled.buffer(sectionBytes.length + 2048 * (skyArrays.size() + blockArrays.size()) + 1024), access);
        try {
            out.writeInt(x);
            out.writeInt(z);
            // ClientboundLevelChunkPacketData#write
            out.writeNbt(clientHeightmaps);
            out.writeVarInt(sectionBytes.length);
            out.writeBytes(sectionBytes);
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
            out.writeCollection(skyArrays, DATA_LAYER_CODEC);
            out.writeCollection(blockArrays, DATA_LAYER_CODEC);
            int bytes = out.readableBytes();
            return new Packet(ClientboundLevelChunkWithLightPacket.STREAM_CODEC.decode(out), bytes);
        } finally {
            out.release();
        }
    }

    static byte packXZ(int blockX, int blockZ) {
        return (byte) (SectionPos.sectionRelative(blockX) << 4 | SectionPos.sectionRelative(blockZ));
    }
}
