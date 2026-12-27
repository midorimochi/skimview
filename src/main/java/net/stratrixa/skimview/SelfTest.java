package net.stratrixa.skimview;

import io.netty.buffer.ByteBuf;
import io.netty.buffer.Unpooled;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.BitSet;
import java.util.List;
import java.util.Objects;
import net.minecraft.core.Registry;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.network.FriendlyByteBuf;
import net.minecraft.network.protocol.game.ClientboundLevelChunkPacketData;
import net.minecraft.network.protocol.game.ClientboundLevelChunkWithLightPacket;
import net.minecraft.network.protocol.game.ClientboundLightUpdatePacketData;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.biome.Biome;
import net.minecraft.world.level.chunk.LevelChunk;
import net.minecraft.world.level.chunk.LevelChunkSection;
import net.minecraft.world.level.chunk.storage.ChunkSerializer;

/** Compares disk-built packets with vanilla packets for loaded chunks. Server thread only. */
final class SelfTest {
    static final String[] ITEMS = {
            "heightmaps", "sections", "blockEntities", "skyMask", "blockMask", "emptySkyMask", "emptyBlockMask", "skyArrays", "blockArrays"};

    private SelfTest() {}

    static List<String> run(ServerLevel level, int blockX, int blockZ, int radius) {
        int ccx = blockX >> 4;
        int ccz = blockZ >> 4;
        BuildContext ctx = BuildContext.of(level);
        int checked = 0;
        int notLoaded = 0;
        int built = 0;
        int[] ok = new int[ITEMS.length];
        int fastVsSlow = 0;
        List<String> diffs = new ArrayList<>();
        int diffChunks = 0;
        for (int x = ccx - radius; x <= ccx + radius; x++) {
            for (int z = ccz - radius; z <= ccz + radius; z++) {
                LevelChunk chunk = level.getChunkSource().getChunkNow(x, z);
                if (chunk == null) {
                    notLoaded++;
                    continue;
                }
                checked++;
                ChunkPos pos = chunk.getPos();
                List<String> bad = new ArrayList<>();
                try {
                    CompoundTag nbt = ChunkSerializer.write(level, chunk);
                    DiskChunkPacketBuilder.Result r = DiskChunkPacketBuilder.build(nbt, pos, ctx, true, false, true);
                    DiskChunkPacketBuilder.Result slow = DiskChunkPacketBuilder.build(nbt, pos, ctx, true, true, true);
                    if (r.reason() == slow.reason() && Arrays.equals(r.raw(), slow.raw())) {
                        fastVsSlow++;
                    } else {
                        bad.add("fastVsSlow(" + r.reason() + " " + (r.raw() == null ? 0 : r.raw().length) + " bytes vs "
                                + slow.reason() + " " + (slow.raw() == null ? 0 : slow.raw().length) + " bytes"
                                + firstDifference(r.raw(), slow.raw()) + ")");
                    }
                    ClientboundLevelChunkWithLightPacket vanilla = new ClientboundLevelChunkWithLightPacket(chunk, level.getLightEngine(), null, null);
                    if (r.packet() == null) {
                        bad.add("build=" + r.reason());
                    } else {
                        built++;
                        boolean[] same = compare(r.packet(), vanilla, pos);
                        for (int i = 0; i < ITEMS.length; i++) {
                            if (same[i]) {
                                ok[i]++;
                            } else {
                                bad.add(ITEMS[i] + describe(i, r.packet(), vanilla, ctx.biomes()));
                            }
                        }
                    }
                } catch (Throwable t) {
                    bad.add("error=" + t);
                    SkimView.LOGGER.error("skimview selftest failed at {}", pos, t);
                }
                if (!bad.isEmpty()) {
                    diffChunks++;
                    if (diffs.size() < 10) {
                        diffs.add("[" + pos.x + "," + pos.z + "] " + String.join(", ", bad));
                    }
                }
            }
        }
        List<String> out = new ArrayList<>();
        out.add("selftest " + level.dimension().location() + " around chunk [" + ccx + "," + ccz + "] r=" + radius
                + ": checked " + checked + ", not loaded " + notLoaded + ", built " + built + "/" + checked);
        StringBuilder sb = new StringBuilder("match:");
        for (int i = 0; i < ITEMS.length; i++) {
            sb.append(' ').append(ITEMS[i]).append('=').append(ok[i]).append('/').append(checked);
        }
        sb.append(" fastVsSlow=").append(fastVsSlow).append('/').append(checked);
        out.add(sb.toString());
        out.add("chunks with differences: " + diffChunks + (diffChunks > 10 ? " (first 10 shown)" : ""));
        out.addAll(diffs);
        return out;
    }

    private static boolean[] compare(ClientboundLevelChunkWithLightPacket a, ClientboundLevelChunkWithLightPacket b, ChunkPos pos) {
        ClientboundLevelChunkPacketData ca = a.getChunkData();
        ClientboundLevelChunkPacketData cb = b.getChunkData();
        ClientboundLightUpdatePacketData la = a.getLightData();
        ClientboundLightUpdatePacketData lb = b.getLightData();
        return new boolean[] {
                Objects.equals(ca.getHeightmaps(), cb.getHeightmaps()),
                Arrays.equals(sectionBytes(ca), sectionBytes(cb)),
                blockEntities(ca, pos).equals(blockEntities(cb, pos)),
                la.getSkyYMask().equals(lb.getSkyYMask()),
                la.getBlockYMask().equals(lb.getBlockYMask()),
                la.getEmptySkyYMask().equals(lb.getEmptySkyYMask()),
                la.getEmptyBlockYMask().equals(lb.getEmptyBlockYMask()),
                sameArrays(la.getSkyUpdates(), lb.getSkyUpdates()),
                sameArrays(la.getBlockUpdates(), lb.getBlockUpdates())};
    }

    /** Short "(ours vs vanilla)" detail for mask and count differences. */
    private static String describe(int item, ClientboundLevelChunkWithLightPacket a, ClientboundLevelChunkWithLightPacket b,
                                   Registry<Biome> biomes) {
        ClientboundLightUpdatePacketData la = a.getLightData();
        ClientboundLightUpdatePacketData lb = b.getLightData();
        return switch (item) {
            case 1 -> "(" + sectionDetail(a.getChunkData(), b.getChunkData(), biomes) + ")";
            case 2 -> "(" + blockEntities(a.getChunkData(), new ChunkPos(a.getX(), a.getZ())).size() + " vs "
                    + blockEntities(b.getChunkData(), new ChunkPos(b.getX(), b.getZ())).size() + ")";
            case 3 -> "(" + mask(la.getSkyYMask()) + " vs " + mask(lb.getSkyYMask()) + ")";
            case 4 -> "(" + mask(la.getBlockYMask()) + " vs " + mask(lb.getBlockYMask()) + ")";
            case 5 -> "(" + mask(la.getEmptySkyYMask()) + " vs " + mask(lb.getEmptySkyYMask()) + ")";
            case 6 -> "(" + mask(la.getEmptyBlockYMask()) + " vs " + mask(lb.getEmptyBlockYMask()) + ")";
            case 7 -> "(" + la.getSkyUpdates().size() + " vs " + lb.getSkyUpdates().size() + " arrays)";
            case 8 -> "(" + la.getBlockUpdates().size() + " vs " + lb.getBlockUpdates().size() + " arrays)";
            default -> "";
        };
    }

    /** Byte streams differ: decode both and say whether the blocks/biomes they describe differ too. */
    private static String sectionDetail(ClientboundLevelChunkPacketData a, ClientboundLevelChunkPacketData b, Registry<Biome> biomes) {
        byte[] ba = sectionBytes(a);
        byte[] bb = sectionBytes(b);
        String sizes = ba.length + " vs " + bb.length + " bytes";
        FriendlyByteBuf ra = new FriendlyByteBuf(Unpooled.wrappedBuffer(ba));
        FriendlyByteBuf rb = new FriendlyByteBuf(Unpooled.wrappedBuffer(bb));
        try {
            int index = 0;
            while (ra.isReadable() && rb.isReadable()) {
                LevelChunkSection sa = new LevelChunkSection(biomes);
                LevelChunkSection sb = new LevelChunkSection(biomes);
                sa.read(ra);
                sb.read(rb);
                for (int i = 0; i < 4096; i++) {
                    if (sa.getBlockState(i & 15, i >> 8, (i >> 4) & 15) != sb.getBlockState(i & 15, i >> 8, (i >> 4) & 15)) {
                        return sizes + ", blocks differ in section index " + index;
                    }
                }
                for (int i = 0; i < 64; i++) {
                    if (!sa.getNoiseBiome(i & 3, i >> 4, (i >> 2) & 3).equals(sb.getNoiseBiome(i & 3, i >> 4, (i >> 2) & 3))) {
                        return sizes + ", biomes differ in section index " + index;
                    }
                }
                index++;
            }
            return sizes + ", same blocks and biomes (palette encoding differs)";
        } catch (Throwable t) {
            return sizes + ", decode failed: " + t;
        } finally {
            ra.release();
            rb.release();
        }
    }

    /** ", first difference at byte N" for two encoded packets, or "" if they cannot be compared. */
    private static String firstDifference(byte[] a, byte[] b) {
        if (a == null || b == null) {
            return "";
        }
        int i = Arrays.mismatch(a, b);
        return i < 0 ? "" : ", first difference at byte " + i;
    }

    private static String mask(BitSet b) {
        return b.toString();
    }

    private static byte[] sectionBytes(ClientboundLevelChunkPacketData d) {
        FriendlyByteBuf buf = d.getReadBuffer();
        try {
            byte[] out = new byte[buf.readableBytes()];
            buf.readBytes(out);
            return out;
        } finally {
            ((ByteBuf) buf).release();
        }
    }

    /** Sorted "pos type" strings; the tag is not compared. */
    private static List<String> blockEntities(ClientboundLevelChunkPacketData d, ChunkPos pos) {
        List<String> list = new ArrayList<>();
        d.getBlockEntitiesTagsConsumer(pos.x, pos.z).accept((p, type, tag) ->
                list.add(p.getX() + "," + p.getY() + "," + p.getZ() + " " + BuiltInRegistries.BLOCK_ENTITY_TYPE.getKey(type)));
        list.sort(null);
        return list;
    }

    private static boolean sameArrays(List<byte[]> a, List<byte[]> b) {
        if (a.size() != b.size()) {
            return false;
        }
        for (int i = 0; i < a.size(); i++) {
            if (!Arrays.equals(a.get(i), b.get(i))) {
                return false;
            }
        }
        return true;
    }
}
