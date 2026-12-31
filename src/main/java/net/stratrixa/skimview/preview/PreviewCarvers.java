package net.stratrixa.skimview.preview;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Function;
import javax.annotation.Nullable;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Holder;
import net.minecraft.core.QuartPos;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.biome.Biome;
import net.minecraft.world.level.chunk.CarvingMask;
import net.minecraft.world.level.chunk.ProtoChunk;
import net.minecraft.world.level.levelgen.Aquifer;
import net.minecraft.world.level.levelgen.GenerationStep;
import net.minecraft.world.level.levelgen.LegacyRandomSource;
import net.minecraft.world.level.levelgen.NoiseBasedChunkGenerator;
import net.minecraft.world.level.levelgen.RandomState;
import net.minecraft.world.level.levelgen.WorldgenRandom;
import net.minecraft.world.level.levelgen.carver.CanyonCarverConfiguration;
import net.minecraft.world.level.levelgen.carver.CarvingContext;
import net.minecraft.world.level.levelgen.carver.CaveCarverConfiguration;
import net.minecraft.world.level.levelgen.carver.ConfiguredWorldCarver;
import net.stratrixa.skimview.SkimView;

/**
 * The carvers that mods brought with a type of their own: craters and rilles of moons, which are the look of the place.
 * Caves and ravines, vanilla's or a mod's (those of Twilight Forest), are not in previews.
 *
 * <p>Such a carver may keep what it finds out (the height of the ground under a crater) for real generation too. So it must
 * be given the dimension as it is: a chunk of the full height and the generator's own random state, never a slice.
 */
final class PreviewCarvers {
    /** Chunks around a chunk whose carvers may reach it, as in NoiseBasedChunkGenerator.applyCarvers. */
    private static final int REACH = 8;
    private static final int MAX_KNOWN = 1 << 16;

    private static final class Carver {
        final ConfiguredWorldCarver<?> carver;
        /** Its place among all carvers of the biome: part of its seed. */
        final int number;
        final String id;

        Carver(Holder<ConfiguredWorldCarver<?>> holder, int number) {
            this.carver = holder.value();
            this.number = number;
            this.id = holder.unwrapKey().map(k -> k.location().toString()).orElseGet(() -> carver.worldCarver().toString());
        }
    }

    private static final Carver[] NONE = new Carver[0];
    /** By id: they failed, and are left out until the world is closed. */
    private final Set<String> off = ConcurrentHashMap.newKeySet();
    private final Map<Holder<Biome>, Carver[]> byBiome;
    private final NoiseBasedChunkGenerator gen;
    private final RandomState random;
    private final long seed;
    /** The carvers that start in a chunk. */
    private final Map<Long, Carver[]> starting = new ConcurrentHashMap<>();

    private PreviewCarvers(ServerLevel level, NoiseBasedChunkGenerator gen, Map<Holder<Biome>, Carver[]> byBiome) {
        this.byBiome = byBiome;
        this.gen = gen;
        this.random = level.getChunkSource().randomState();
        this.seed = level.getSeed();
    }

    /** Null if no biome of the dimension has such a carver. */
    @Nullable
    static PreviewCarvers create(ServerLevel level, NoiseBasedChunkGenerator gen) {
        Map<Holder<Biome>, Carver[]> byBiome = new HashMap<>();
        for (Holder<Biome> biome : gen.getBiomeSource().possibleBiomes()) {
            List<Carver> list = new ArrayList<>();
            int number = 0;
            for (Holder<ConfiguredWorldCarver<?>> c : gen.generationSettingsGetter.apply(biome).getCarvers(GenerationStep.Carving.AIR)) {
                if (!FeatureLock.isVanilla(c.value().worldCarver().getClass()) && !(c.value().config() instanceof CaveCarverConfiguration)
                        && !(c.value().config() instanceof CanyonCarverConfiguration)) {
                    list.add(new Carver(c, number));
                }
                number++;
            }
            if (!list.isEmpty()) {
                byBiome.put(biome, list.toArray(NONE));
            }
        }
        if (byBiome.isEmpty()) {
            return null;
        }
        FeatureLock.useForCarvers();
        return new PreviewCarvers(level, gen, byBiome);
    }

    private Carver[] starting(int x, int z) {
        long key = ChunkPos.asLong(x, z);
        Carver[] known = starting.get(key);
        if (known == null) {
            Holder<Biome> biome = gen.getBiomeSource().getNoiseBiome(QuartPos.fromSection(x), 0, QuartPos.fromSection(z), random.sampler());
            List<Carver> list = new ArrayList<>();
            WorldgenRandom r = new WorldgenRandom(new LegacyRandomSource(0L));
            for (Carver c : byBiome.getOrDefault(biome, NONE)) {
                r.setLargeFeatureSeed(seed + c.number, x, z);
                if (c.carver.isStartChunk(r)) {
                    list.add(c);
                }
            }
            known = list.isEmpty() ? NONE : list.toArray(NONE);
            if (starting.size() >= MAX_KNOWN) {
                starting.clear();
            }
            starting.put(key, known);
        }
        return known;
    }

    /** One of them may reach this chunk. */
    boolean near(ChunkPos pos) {
        for (int x = pos.x - REACH; x <= pos.x + REACH; x++) {
            for (int z = pos.z - REACH; z <= pos.z + REACH; z++) {
                if (starting(x, z).length > 0) {
                    return true;
                }
            }
        }
        return false;
    }

    /** As NoiseBasedChunkGenerator.applyCarvers. On any thread. @param chunk of the full height of the dimension, with its surface */
    void carve(ProtoChunk chunk, CarvingContext context, Function<BlockPos, Holder<Biome>> biomeAt, Aquifer aquifer) {
        ChunkPos pos = chunk.getPos();
        CarvingMask mask = chunk.getOrCreateCarvingMask(GenerationStep.Carving.AIR);
        WorldgenRandom r = new WorldgenRandom(new LegacyRandomSource(0L));
        for (int x = pos.x - REACH; x <= pos.x + REACH; x++) {
            for (int z = pos.z - REACH; z <= pos.z + REACH; z++) {
                for (Carver c : starting(x, z)) {
                    if (off.contains(c.id)) {
                        continue;
                    }
                    r.setLargeFeatureSeed(seed + c.number, x, z);
                    FeatureLock.CARVER_LOCK.writeLock().lock();
                    FeatureLock.enter();
                    try {
                        if (c.carver.isStartChunk(r)) { // takes its numbers from the random source again
                            c.carver.carve(context, chunk, biomeAt, r, aquifer, new ChunkPos(x, z), mask);
                        }
                    } catch (RuntimeException | LinkageError e) {
                        if (off.add(c.id)) {
                            SkimView.LOGGER.warn("skimview: the carver {} does not work in preview terrain and is left out of it from now on"
                                    + " (real terrain is not affected)", c.id, e);
                        }
                    } finally {
                        FeatureLock.exit();
                        FeatureLock.CARVER_LOCK.writeLock().unlock();
                    }
                }
            }
        }
    }
}
