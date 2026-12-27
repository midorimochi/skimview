package net.stratrixa.skimview.mixin;

import com.llamalad7.mixinextras.injector.wrapmethod.WrapMethod;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import java.util.List;
import net.minecraft.core.BlockPos;
import net.minecraft.util.RandomSource;
import net.minecraft.world.level.block.Rotation;
import net.minecraft.world.level.levelgen.structure.StructurePiece;
import net.minecraft.world.level.levelgen.structure.structures.EndCityPieces;
import net.minecraft.world.level.levelgen.structure.templatesystem.StructureTemplateManager;
import net.stratrixa.skimview.preview.PreviewStructures;
import org.spongepowered.asm.mixin.Mixin;

@Mixin(EndCityPieces.class)
public abstract class EndCityPiecesMixin {
    /**
     * The section generators are static and TOWER_BRIDGE_GENERATOR keeps "shipCreated" between calls, so two cities
     * laid out at the same time (preview and real generation) would change each other's ship. One at a time.
     */
    @WrapMethod(method = "startHouseTower")
    private static void skimview$oneAtATime(StructureTemplateManager templates, BlockPos pos, Rotation rotation,
                                           List<StructurePiece> pieces, RandomSource random, Operation<Void> original) {
        synchronized (PreviewStructures.END_CITY_LOCK) {
            original.call(templates, pos, rotation, pieces, random);
        }
    }
}
