package net.stratrixa.skimview.preview;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import net.minecraft.core.BlockPos;
import net.minecraft.util.RandomSource;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.EntityBlock;
import net.minecraft.world.level.block.entity.RandomizableContainerBlockEntity;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.block.state.properties.BlockStateProperties;
import net.minecraft.world.level.levelgen.structure.BoundingBox;
import net.minecraft.world.level.levelgen.structure.templatesystem.StructurePlaceSettings;
import net.minecraft.world.level.levelgen.structure.templatesystem.StructureProcessor;
import net.minecraft.world.level.levelgen.structure.templatesystem.StructureTemplate;

/**
 * StructureTemplate.placeInWorld for a chunk of a preview: the same processors and blocks, but only for the part of the
 * template that lies in the chunk (the game goes through all of it for each chunk it reaches into), and nothing for block
 * entities and mobs. For templates that need no change of shapes afterwards, as those of jigsaw structures. The game's
 * method is also one of the largest there are, and Java compiled it again and again during a flight.
 */
public final class TemplatePlacer {
    /** Whether placing the block takes a random number for its loot. */
    private static final Map<Block, Boolean> LOOT = new ConcurrentHashMap<>();

    private TemplatePlacer() {}

    /** True if {@link #place} can stand in for the game's method. */
    public static boolean handles(Object level, StructurePlaceSettings settings) {
        return level instanceof FeatureRegion && settings.getKnownShape() && settings.getBoundingBox() != null;
    }

    public static boolean place(FeatureRegion region, StructureTemplate template, BlockPos offset, BlockPos pivot, StructurePlaceSettings settings,
                                RandomSource random) {
        if (template.palettes.isEmpty()) {
            return false;
        }
        List<StructureTemplate.StructureBlockInfo> all = settings.getRandomPalette(template.palettes, offset).blocks();
        if (all.isEmpty()) {
            return false;
        }
        BoundingBox box = settings.getBoundingBox();
        List<StructureProcessor> processors = settings.getProcessors();
        List<StructureTemplate.StructureBlockInfo> before = new ArrayList<>();
        List<StructureTemplate.StructureBlockInfo> after = new ArrayList<>();
        TemplateBlocks packed = all instanceof TemplateBlocks t ? t : null;
        // mirror and rotation as x' = xx * x + xz * z + x0, z' = zx * x + zz * z + z0
        BlockPos zero = StructureTemplate.calculateRelativePosition(settings, BlockPos.ZERO);
        BlockPos east = StructureTemplate.calculateRelativePosition(settings, new BlockPos(1, 0, 0)).subtract(zero);
        BlockPos south = StructureTemplate.calculateRelativePosition(settings, new BlockPos(0, 0, 1)).subtract(zero);
        int x0 = zero.getX() + offset.getX();
        int z0 = zero.getZ() + offset.getZ();
        for (int n = 0, size = all.size(); n < size; n++) {
            StructureTemplate.StructureBlockInfo info = null;
            int px;
            int pz;
            if (packed != null) {
                px = packed.x(n);
                pz = packed.z(n);
            } else {
                info = all.get(n);
                px = info.pos().getX();
                pz = info.pos().getZ();
            }
            int x = east.getX() * px + south.getX() * pz + x0;
            int z = east.getZ() * px + south.getZ() * pz + z0;
            if (x < box.minX() || x > box.maxX() || z < box.minZ() || z > box.maxZ()) {
                continue;
            }
            if (info == null) {
                info = packed.get(n);
            }
            BlockPos at = StructureTemplate.calculateRelativePosition(settings, info.pos());
            StructureTemplate.StructureBlockInfo now = new StructureTemplate.StructureBlockInfo(new BlockPos(x, at.getY() + offset.getY(), z),
                    info.state(), info.nbt() == null ? null : info.nbt().copy());
            for (int i = 0; i < processors.size() && now != null; i++) {
                now = processors.get(i).process(region, offset, pivot, info, now, settings, template);
            }
            if (now != null) {
                before.add(info);
                after.add(now);
            }
        }
        for (StructureProcessor p : processors) {
            after = p.finalizeProcessing(region, offset, pivot, before, after, settings);
        }
        boolean water = settings.shouldKeepLiquids();
        for (StructureTemplate.StructureBlockInfo info : after) {
            BlockPos at = info.pos();
            if (!box.isInside(at)) {
                continue;
            }
            BlockState state = info.state().mirror(settings.getMirror()).rotate(settings.getRotation());
            if (info.nbt() != null && loot(state)) {
                random.nextLong();
            }
            if (water && state.hasProperty(BlockStateProperties.WATERLOGGED) && !state.getValue(BlockStateProperties.WATERLOGGED)
                    && region.getFluidState(at).is(net.minecraft.world.level.material.Fluids.WATER)) {
                state = state.setValue(BlockStateProperties.WATERLOGGED, true);
            }
            region.setBlock(at, state, Block.UPDATE_CLIENTS);
        }
        return true;
    }

    private static boolean loot(BlockState state) {
        Boolean known = LOOT.get(state.getBlock());
        if (known == null) {
            known = state.getBlock() instanceof EntityBlock e && FeatureLock.isVanilla(state.getBlock().getClass())
                    && e.newBlockEntity(BlockPos.ZERO, state) instanceof RandomizableContainerBlockEntity;
            LOOT.put(state.getBlock(), known);
        }
        return known;
    }
}
