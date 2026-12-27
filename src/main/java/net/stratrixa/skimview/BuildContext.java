package net.stratrixa.skimview;

import com.mojang.serialization.Codec;
import java.util.concurrent.ConcurrentHashMap;
import net.minecraft.SharedConstants;
import net.minecraft.core.Holder;
import net.minecraft.core.Registry;
import net.minecraft.core.RegistryAccess;
import net.minecraft.core.registries.Registries;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.biome.Biome;
import net.minecraft.world.level.biome.Biomes;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.chunk.PalettedContainerRO;

/**
 * Per-dimension data captured on the main thread so the packet builder never touches the level.
 * {@code biomeIds} caches saved biome name -> network id (filled by worker threads).
 */
public record BuildContext(
        RegistryAccess registryAccess,
        Registry<Biome> biomes,
        Codec<PalettedContainerRO<Holder<Biome>>> biomeCodec,
        int minSection,
        int sectionsCount,
        boolean hasSkyLight,
        int dataVersion,
        int airId,
        int plainsId,
        ConcurrentHashMap<String, Integer> biomeIds) {

    public static BuildContext of(ServerLevel level) {
        RegistryAccess access = level.registryAccess();
        Registry<Biome> biomes = access.registryOrThrow(Registries.BIOME);
        return new BuildContext(
                access,
                biomes,
                DiskChunkPacketBuilder.makeBiomeCodec(biomes),
                level.getMinSection(),
                level.getSectionsCount(),
                level.dimensionType().hasSkyLight(),
                SharedConstants.getCurrentVersion().getDataVersion().getVersion(),
                // the ids the default containers of LevelChunkSection(Registry) write
                Block.BLOCK_STATE_REGISTRY.getId(Blocks.AIR.defaultBlockState()),
                biomes.asHolderIdMap().getId(biomes.getHolderOrThrow(Biomes.PLAINS)),
                new ConcurrentHashMap<>());
    }
}
