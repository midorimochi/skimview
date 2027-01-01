package net.stratrixa.skimview.preview;

import java.lang.invoke.MethodHandle;
import java.lang.invoke.MethodHandles;
import java.lang.invoke.MethodType;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.Iterator;
import java.util.List;
import java.util.Set;
import java.util.function.Function;
import javax.annotation.Nullable;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Holder;
import net.minecraft.core.HolderSet;
import net.minecraft.core.Registry;
import net.minecraft.resources.ResourceKey;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.util.RandomSource;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.StructureManager;
import net.minecraft.world.level.biome.Biome;
import net.minecraft.world.level.biome.BiomeManager;
import net.minecraft.world.level.chunk.ChunkAccess;
import net.minecraft.world.level.chunk.LevelChunkSection;
import net.minecraft.world.level.chunk.ProtoChunk;
import net.minecraft.world.level.levelgen.DensityFunction;
import net.minecraft.world.level.levelgen.PositionalRandomFactory;
import net.minecraftforge.fml.ModList;
import net.stratrixa.skimview.SkimView;

/**
 * Two things Twilight Forest hooks into terrain generation, run on previews by calling its own code, for whatever its
 * registries hold:
 * <ul>
 * <li>"chunk blanketing", a step between the surface and the carvers: the ice of its glaciers, the canopy of its dark forest;
 * <li>the shape some structures give the ground: hollow hills, the hollows of mazes and lairs.
 * </ul>
 * That code works on what it is given (a chunk, a biome lookup, our structure starts), never on the level. Each of the two
 * goes off by itself if the classes are not as expected or the code fails; previews are then made without it.
 */
final class TwilightForest {
    private static final String MOD = "twilightforest";
    private static final String BLANKETS = MOD + ".world.components.chunkblanketing.ChunkBlanketProcessor";
    private static final ResourceLocation RANDOM_NAME = new ResourceLocation("worldgen_region_random");

    /** Off from the first failure on, until the game ends. */
    private static volatile boolean blanketsOff;
    private static volatile boolean shapesOff;

    record Blanket(Object processor, HolderSet<Biome> biomes) {}

    /** In the order of the registry, as each takes the next random source. */
    private final List<Blanket> blankets;
    private final MethodHandle blanket;
    private final PositionalRandomFactory random;
    /** Structures of this type shape the ground. */
    private final Class<?> shaping;
    private final MethodHandle shapes;

    private TwilightForest(ServerLevel level, Set<Holder<Biome>> possibleBiomes) {
        ClassLoader loader = TwilightForest.class.getClassLoader();
        MethodHandles.Lookup lookup = MethodHandles.publicLookup();
        List<Blanket> list = new ArrayList<>();
        MethodHandle process = null;
        if (!blanketsOff) {
            try {
                Class<?> type = Class.forName(BLANKETS, true, loader);
                MethodHandle biomes = lookup.findVirtual(type, "biomesForApplication", MethodType.methodType(HolderSet.class));
                process = lookup.findVirtual(type, "processChunk", MethodType.methodType(void.class, RandomSource.class, Function.class, ChunkAccess.class));
                process = process.asType(process.type().changeParameterType(0, Object.class));
                Object key = Class.forName(MOD + ".TFRegistries$Keys", true, loader).getField("CHUNK_BLANKET_PROCESSORS").get(null);
                for (Object p : level.registryAccess().registryOrThrow(TwilightForest.<ResourceKey<Registry<Object>>>cast(key))) {
                    HolderSet<Biome> set = cast(biomes.invoke(p));
                    if (set.stream().anyMatch(possibleBiomes::contains)) {
                        list.add(new Blanket(p, set));
                    }
                }
            } catch (Throwable t) {
                list.clear();
                blanketsFailed(t);
            }
        }
        this.blankets = List.copyOf(list);
        this.blanket = process;
        this.random = level.getChunkSource().randomState().getOrCreateRandomFactory(RANDOM_NAME);
        Class<?> type = null;
        MethodHandle gather = null;
        if (!shapesOff) {
            try {
                type = Class.forName(MOD + ".world.components.structures.CustomDensitySource", true, loader);
                Class<?> hooks = Class.forName(MOD + ".asmhooks.WorldgenHooks", true, loader);
                gather = lookup.unreflect(hooks.getMethod("gatherCustomTerrain", StructureManager.class, ChunkPos.class));
                gather = gather.asType(MethodType.methodType(Iterator.class, StructureManager.class, ChunkPos.class));
            } catch (Throwable t) {
                shapesFailed(t);
            }
        }
        this.shaping = type;
        this.shapes = gather;
    }

    /**
     * Null without that mod, and with its versions for 1.20.1 (4.3): those have a chunk generator of their own, which is not
     * noise based, so SkimView leaves that dimension alone, and none of the hooks that this class calls.
     */
    @Nullable
    static TwilightForest create(ServerLevel level, Set<Holder<Biome>> possibleBiomes) {
        if (!ModList.get().isLoaded(MOD)) {
            return null;
        }
        try {
            Class.forName(BLANKETS, false, TwilightForest.class.getClassLoader());
        } catch (ClassNotFoundException | LinkageError e) {
            return null;
        }
        return new TwilightForest(level, possibleBiomes);
    }

    @SuppressWarnings("unchecked")
    private static <T> T cast(Object o) {
        return (T) o;
    }

    // ---------------------------------------------------------------- blankets

    /** Those that the biomes of the chunk ask for. */
    List<Blanket> blankets(ChunkAccess chunk) {
        if (blankets.isEmpty() || blanketsOff) {
            return List.of();
        }
        Set<Holder<Biome>> here = new HashSet<>();
        for (LevelChunkSection s : chunk.getSections()) {
            s.getBiomes().getAll(here::add);
        }
        return blankets.stream().filter(b -> b.biomes.stream().anyMatch(here::contains)).toList();
    }

    /**
     * On any thread.
     *
     * @param here from {@link #blankets(ChunkAccess)}
     * @return false if it failed: the chunk may be changed in part, and this step is off from now on
     */
    boolean apply(List<Blanket> here, ProtoChunk chunk, BiomeManager biomes) {
        // the random source of the WorldGenRegion of this chunk, which nothing has used before this step
        RandomSource r = random.at(chunk.getPos().getWorldPosition());
        Function<BlockPos, Holder<Biome>> biomeAt = biomes::getBiome;
        FeatureLock.enter();
        try {
            for (Blanket b : here) {
                blanket.invokeExact(b.processor, r.fork(), biomeAt, (ChunkAccess) chunk);
            }
            return true;
        } catch (Throwable t) {
            blanketsFailed(t);
            return false;
        } finally {
            FeatureLock.exit();
        }
    }

    // ---------------------------------------------------------------- shapes

    /** One of these structures shapes the ground. */
    boolean shapes(List<PreviewStructures.Start> starts) {
        if (shapesOff) {
            return false;
        }
        for (PreviewStructures.Start s : starts) {
            if (shaping.isInstance(s.info().structure())) {
                return true;
            }
        }
        return false;
    }

    /** What the structures of the chunk add to the density of the ground. On any thread. Empty if it failed. */
    List<DensityFunction> shapes(StructureManager structures, ChunkPos pos) {
        List<DensityFunction> list = new ArrayList<>();
        FeatureLock.enter();
        try {
            Iterator<?> it = (Iterator<?>) shapes.invokeExact(structures, pos);
            while (it.hasNext()) {
                list.add((DensityFunction) it.next());
            }
            return list;
        } catch (Throwable t) {
            shapesFailed(t);
            return List.of();
        } finally {
            FeatureLock.exit();
        }
    }

    // ----------------------------------------------------------------

    private static synchronized void blanketsFailed(Throwable t) {
        if (!blanketsOff) {
            blanketsOff = true;
            warn("glaciers and forest canopy", t);
        }
    }

    private static synchronized void shapesFailed(Throwable t) {
        if (!shapesOff) {
            shapesOff = true;
            warn("hollow hills", t);
        }
    }

    private static void warn(String what, Throwable t) {
        SkimView.LOGGER.warn("skimview: the {} of Twilight Forest are left out of preview terrain (real terrain is not affected): {}", what, t.toString());
    }
}
