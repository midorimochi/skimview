package net.stratrixa.skimview;

import com.google.common.hash.HashCode;
import com.google.common.hash.Hasher;
import com.google.common.hash.Hashing;
import java.util.BitSet;
import java.util.List;
import java.util.TreeSet;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.network.FriendlyByteBuf;
import net.minecraft.network.protocol.game.ClientboundLevelChunkWithLightPacket;
import net.minecraft.network.protocol.game.ClientboundLightUpdatePacketData;

/**
 * 128 bit prints of everything a chunk packet makes the client show. Two packets with the same prints leave the client with
 * the same chunk, so that the second one need not be sent: the client rebuilds the meshes of 3x3 chunks for every chunk
 * packet, also when nothing in it is new, and Embeddium does that before it builds new terrain.
 *
 * @param entityData the packet carries data of block entities, which a chunk made from the disk never has (not in the prints)
 */
record ChunkPrint(HashCode blocks, HashCode light, long entities, boolean entityData) {
    /** The same but for the data of the block entities. */
    boolean sameTerrain(ChunkPrint o) {
        return entities == o.entities && blocks.equals(o.blocks) && light.equals(o.light);
    }

    /** Any thread. */
    static ChunkPrint of(ClientboundLevelChunkWithLightPacket packet) {
        Hasher h = Hashing.murmur3_128().newHasher();
        FriendlyByteBuf sections = packet.getChunkData().getReadBuffer();
        h.putInt(sections.readableBytes());
        h.putBytes(sections.array(), sections.arrayOffset() + sections.readerIndex(), sections.readableBytes());

        CompoundTag heightmaps = packet.getChunkData().getHeightmaps();
        for (String name : new TreeSet<>(heightmaps.getAllKeys())) {
            h.putUnencodedChars(name);
            for (long l : heightmaps.getLongArray(name)) {
                h.putLong(l);
            }
        }

        // their order is not the same on both sides
        long[] entities = new long[1];
        boolean[] data = new boolean[1];
        packet.getChunkData().getBlockEntitiesTagsConsumer(packet.getX(), packet.getZ()).accept((pos, type, tag) -> {
            entities[0] += Hashing.murmur3_128().newHasher().putLong(pos.asLong())
                    .putInt(BuiltInRegistries.BLOCK_ENTITY_TYPE.getId(type)).hash().asLong();
            data[0] |= tag != null && !tag.isEmpty();
        });
        HashCode blocks = h.hash();
        h = Hashing.murmur3_128().newHasher();

        // The mask of empty block light is left out: it only says "dark", as does a section that is not mentioned, and it
        // cannot be worked out completely from a saved chunk.
        ClientboundLightUpdatePacketData light = packet.getLightData();
        mask(h, light.getSkyYMask());
        mask(h, light.getEmptySkyYMask());
        mask(h, light.getBlockYMask());
        arrays(h, light.getSkyUpdates());
        arrays(h, light.getBlockUpdates());
        return new ChunkPrint(blocks, h.hash(), entities[0], data[0]);
    }

    private static void mask(Hasher h, BitSet bits) {
        long[] words = bits.toLongArray();
        h.putInt(words.length);
        for (long w : words) {
            h.putLong(w);
        }
    }

    private static void arrays(Hasher h, List<byte[]> layers) {
        h.putInt(layers.size());
        for (byte[] b : layers) {
            h.putInt(b.length);
            h.putBytes(b);
        }
    }
}
