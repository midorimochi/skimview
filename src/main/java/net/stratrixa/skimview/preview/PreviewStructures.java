package net.stratrixa.skimview.preview;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import javax.annotation.Nullable;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Holder;
import net.minecraft.core.RegistryAccess;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.core.registries.Registries;
import net.minecraft.resources.ResourceKey;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.LevelHeightAccessor;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.entity.BlockEntityType;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.chunk.ChunkGeneratorStructureState;
import net.minecraft.world.level.chunk.LevelChunkSection;
import net.minecraft.world.level.levelgen.NoiseBasedChunkGenerator;
import net.minecraft.world.level.levelgen.RandomState;
import net.minecraft.world.level.levelgen.structure.BoundingBox;
import net.minecraft.world.level.levelgen.structure.Structure;
import net.minecraft.world.level.levelgen.structure.StructurePiece;
import net.minecraft.world.level.levelgen.structure.StructureSet;
import net.minecraft.world.level.levelgen.structure.StructureStart;
import net.minecraft.world.level.levelgen.structure.TemplateStructurePiece;
import net.minecraft.world.level.levelgen.structure.placement.StructurePlacement;
import net.minecraft.world.level.levelgen.structure.templatesystem.BlockIgnoreProcessor;
import net.minecraft.world.level.levelgen.structure.templatesystem.StructurePlaceSettings;
import net.minecraft.world.level.levelgen.structure.templatesystem.StructureTemplate;
import net.minecraft.world.level.levelgen.structure.templatesystem.StructureTemplateManager;
import net.stratrixa.skimview.SkimView;

/**
 * Structures placed into the preview terrain: the structure starts are made with the same arguments as
 * ChunkGenerator.tryGenerateStructure (references 0) and cached per start chunk; their template pieces are copied into
 * the preview sections block by block. Entities, data markers, block entity data and processors other than the
 * ignore-processors are left out.
 */
public final class PreviewStructures {
    /** Held around EndCityPieces.startHouseTower (see EndCityPiecesMixin). */
    public static final Object END_CITY_LOCK = new Object();
    /** Same reach as ChunkGenerator.createReferences. */
    private static final int REACH = 8;
    private static final int CACHE_LIMIT = 4096;
    private static final Map<Block, Optional<BlockEntityType<?>>> BE_TYPES = new ConcurrentHashMap<>();

    private record Target(ResourceLocation id, Structure structure, StructurePlacement placement,
                          ConcurrentHashMap<Long, CompletableFuture<StructureStart>> starts) {}

    private final ServerLevel level;
    private final NoiseBasedChunkGenerator gen;
    private final ChunkGeneratorStructureState state;
    private final RandomState random;
    private final StructureTemplateManager templates;
    private final RegistryAccess access;
    private final long seed;
    private final LevelHeightAccessor height;
    private final List<Target> targets;
    @Nullable
    private final StructureTemplate endCityShip;

    private PreviewStructures(ServerLevel level, NoiseBasedChunkGenerator gen, List<Target> targets) {
        this.level = level;
        this.gen = gen;
        this.state = level.getChunkSource().getGeneratorState();
        this.random = level.getChunkSource().randomState();
        this.templates = level.getStructureManager();
        this.access = level.registryAccess();
        this.seed = level.getSeed();
        this.height = LevelHeightAccessor.create(level.getMinBuildHeight(), level.getHeight());
        this.targets = targets;
        this.endCityShip = templates.get(ResourceLocation.withDefaultNamespace("end_city/ship")).orElse(null);
    }

    /** Server thread. null when none of the structures is placed in this dimension. */
    @Nullable
    static PreviewStructures create(ServerLevel level, NoiseBasedChunkGenerator gen, List<? extends String> ids) {
        if (ids.isEmpty()) {
            return null;
        }
        ChunkGeneratorStructureState st = level.getChunkSource().getGeneratorState();
        st.ensureStructuresGenerated();
        var registry = level.registryAccess().registryOrThrow(Registries.STRUCTURE);
        List<Target> targets = new ArrayList<>();
        for (String s : ids) {
            ResourceLocation id = ResourceLocation.tryParse(s);
            if (id == null) {
                continue;
            }
            Optional<Holder.Reference<Structure>> holder = registry.getHolder(ResourceKey.create(Registries.STRUCTURE, id));
            if (holder.isEmpty()) {
                continue;
            }
            for (Holder<StructureSet> set : st.possibleStructureSets()) {
                List<StructureSet.StructureSelectionEntry> entries = set.value().structures();
                boolean contains = false;
                for (StructureSet.StructureSelectionEntry e : entries) {
                    contains |= e.structure().value() == holder.get().value();
                }
                if (!contains) {
                    continue;
                }
                if (entries.size() != 1) {
                    // The pick among several structures would need the others generated too.
                    SkimView.LOGGER.warn("skimview: preview structure {} shares its structure set with others; not placed", id);
                    continue;
                }
                targets.add(new Target(id, holder.get().value(), set.value().placement(), new ConcurrentHashMap<>()));
            }
        }
        return targets.isEmpty() ? null : new PreviewStructures(level, gen, targets);
    }

    /** Copies every piece of the targets that reaches into the chunk. Any thread. */
    void place(ChunkPos pos, LevelChunkSection[] sections, int minY, List<PreviewBuilder.BlockEntityAt> out) {
        BoundingBox box = new BoundingBox(pos.getMinBlockX(), minY, pos.getMinBlockZ(), pos.getMaxBlockX(),
                minY + sections.length * 16 - 1, pos.getMaxBlockZ());
        for (Target t : targets) {
            for (int cx = pos.x - REACH; cx <= pos.x + REACH; cx++) {
                for (int cz = pos.z - REACH; cz <= pos.z + REACH; cz++) {
                    if (!t.placement().isStructureChunk(state, cx, cz)) {
                        continue;
                    }
                    StructureStart start = startAt(t, cx, cz);
                    if (!start.isValid() || !start.getBoundingBox().intersects(box)) {
                        continue;
                    }
                    for (StructurePiece piece : start.getPieces()) {
                        if (piece instanceof TemplateStructurePiece tp && piece.getBoundingBox().intersects(box)) {
                            placeTemplate(tp, box, sections, minY, out);
                        }
                    }
                }
            }
        }
    }

    /** The cached start of a structure at a start chunk (INVALID if none). Waits if another thread is making it. */
    private StructureStart startAt(Target t, int cx, int cz) {
        long key = ChunkPos.asLong(cx, cz);
        CompletableFuture<StructureStart> f = t.starts().get(key);
        if (f != null) {
            return f.join();
        }
        if (t.starts().size() > CACHE_LIMIT) {
            t.starts().clear();
        }
        CompletableFuture<StructureStart> mine = new CompletableFuture<>();
        f = t.starts().putIfAbsent(key, mine);
        if (f != null) {
            return f.join();
        }
        StructureStart s;
        try {
            Structure structure = t.structure();
            s = structure.generate(access, gen, gen.getBiomeSource(), random, templates, seed, new ChunkPos(cx, cz), 0, height,
                    structure.biomes()::contains);
        } catch (Throwable e) {
            Previews.logOnce("making a preview structure (" + t.id() + ") failed", e);
            s = StructureStart.INVALID_START;
        }
        mine.complete(s);
        return s;
    }

    /** StructureTemplate.placeInWorld for the blocks only, clipped to the chunk. */
    private static void placeTemplate(TemplateStructurePiece tp, BoundingBox box, LevelChunkSection[] sections, int minY,
                                      List<PreviewBuilder.BlockEntityAt> out) {
        StructureTemplate template = tp.template();
        StructurePlaceSettings ps = tp.placeSettings();
        BlockPos origin = tp.templatePosition();
        if (template.palettes.isEmpty()) {
            return;
        }
        boolean skipAir = ps.getProcessors().contains(BlockIgnoreProcessor.STRUCTURE_AND_AIR)
                || ps.getProcessors().contains(BlockIgnoreProcessor.AIR);
        List<StructureTemplate.StructureBlockInfo> blocks = ps.getRandomPalette(template.palettes, origin).blocks();
        for (StructureTemplate.StructureBlockInfo info : blocks) {
            BlockState state = info.state();
            if (state.is(Blocks.STRUCTURE_BLOCK) || state.is(Blocks.STRUCTURE_VOID) || state.is(Blocks.JIGSAW)
                    || (skipAir && state.isAir())) {
                continue;
            }
            BlockPos p = StructureTemplate.calculateRelativePosition(ps, info.pos()).offset(origin);
            if (!box.isInside(p)) {
                continue;
            }
            BlockState placed = state.mirror(ps.getMirror()).rotate(ps.getRotation());
            int si = (p.getY() - minY) >> 4;
            sections[si].setBlockState(p.getX() & 15, p.getY() & 15, p.getZ() & 15, placed, false);
            if (placed.hasBlockEntity()) {
                BlockEntityType<?> type = blockEntityType(placed);
                if (type != null) {
                    out.add(new PreviewBuilder.BlockEntityAt(p.getX(), p.getY(), p.getZ(), type));
                }
            }
        }
    }

    @Nullable
    static BlockEntityType<?> blockEntityType(BlockState state) {
        return BE_TYPES.computeIfAbsent(state.getBlock(), b -> {
            for (BlockEntityType<?> t : BuiltInRegistries.BLOCK_ENTITY_TYPE) {
                if (t.isValid(state)) {
                    return Optional.of(t);
                }
            }
            return Optional.empty();
        }).orElse(null);
    }

    // ---------------------------------------------------------------- for compare

    /** A structure start found by placement: start chunk, pieces, bounding box, and whether it has an end city ship. */
    public record Found(ResourceLocation id, int chunkX, int chunkZ, int pieces, BoundingBox box, boolean ship) {}

    /** Every valid start whose bounding box reaches into the chunk rectangle. */
    List<Found> startsIn(int x0, int z0, int x1, int z1) {
        List<Found> list = new ArrayList<>();
        BoundingBox area = new BoundingBox(x0 << 4, height.getMinBuildHeight(), z0 << 4, (x1 << 4) + 15, height.getMaxBuildHeight() - 1,
                (z1 << 4) + 15);
        for (Target t : targets) {
            for (int cx = x0 - REACH; cx <= x1 + REACH; cx++) {
                for (int cz = z0 - REACH; cz <= z1 + REACH; cz++) {
                    if (!t.placement().isStructureChunk(state, cx, cz)) {
                        continue;
                    }
                    StructureStart s = startAt(t, cx, cz);
                    if (!s.isValid() || !s.getBoundingBox().intersects(area)) {
                        continue;
                    }
                    boolean ship = false;
                    for (StructurePiece p : s.getPieces()) {
                        ship |= p instanceof TemplateStructurePiece tp && endCityShip != null && tp.template() == endCityShip;
                    }
                    list.add(new Found(t.id(), cx, cz, s.getPieces().size(), s.getBoundingBox(), ship));
                }
            }
        }
        return list;
    }
}
