package net.stratrixa.skimview.preview;

import com.mojang.datafixers.DSL;
import com.mojang.datafixers.DataFixer;
import com.mojang.datafixers.schemas.Schema;
import com.mojang.serialization.Dynamic;
import net.minecraft.core.registries.Registries;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.ListTag;
import net.minecraft.nbt.Tag;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.packs.resources.ResourceManager;
import net.minecraft.world.level.levelgen.structure.templatesystem.StructureTemplateManager;

/**
 * Structure templates for previews. The game converts each template of an older version with the data fixer when it is read,
 * and for a pack of villages that took most of the time of laying them out. A preview needs only the blocks: what is in
 * the chests and the mobs are left out before the conversion, and since 1.18 the only change to blocks in templates is one
 * name, so those are not converted at all. Real generation keeps its own templates.
 */
final class PreviewTemplates implements DataFixer {
    /** 1.18: older templates go through the data fixer. */
    private static final int KNOWN = 2860;
    /** 1.20.3 renamed minecraft:grass. */
    private static final int SHORT_GRASS = 3692;

    private final DataFixer fixer;

    private PreviewTemplates(DataFixer fixer) {
        this.fixer = fixer;
    }

    static StructureTemplateManager create(MinecraftServer server, ResourceManager resources) {
        return new StructureTemplateManager(resources, server.storageSource, new PreviewTemplates(server.getFixerUpper()),
                server.registryAccess().registryOrThrow(Registries.BLOCK).asLookup().filterFeatures(server.getWorldData().enabledFeatures()));
    }

    @Override
    public <T> Dynamic<T> update(DSL.TypeReference type, Dynamic<T> input, int version, int newVersion) {
        if (!(input.getValue() instanceof CompoundTag tag)) {
            return fixer.update(type, input, version, newVersion);
        }
        blocksOnly(tag);
        if (version < KNOWN) {
            return fixer.update(type, input, version, newVersion);
        }
        if (version < SHORT_GRASS) {
            rename(tag.getList("palette", Tag.TAG_COMPOUND));
            ListTag palettes = tag.getList("palettes", Tag.TAG_LIST);
            for (int i = 0; i < palettes.size(); i++) {
                rename(palettes.getList(i));
            }
        }
        return input;
    }

    private static void rename(ListTag palette) {
        for (int i = 0; i < palette.size(); i++) {
            CompoundTag state = palette.getCompound(i);
            if ("minecraft:grass".equals(state.getString("Name"))) {
                state.putString("Name", "minecraft:short_grass");
            }
        }
    }

    /**
     * No mobs, and of block entities only what they are. They stay marked as such: placing one takes a random number. Jigsaw and
     * structure blocks (and what a mod may use like them: anything without an id of a container) keep their data.
     */
    private static void blocksOnly(CompoundTag tag) {
        tag.put("entities", new ListTag());
        ListTag blocks = tag.getList("blocks", Tag.TAG_COMPOUND);
        for (int i = 0; i < blocks.size(); i++) {
            CompoundTag block = blocks.getCompound(i);
            if (!block.contains("nbt", Tag.TAG_COMPOUND)) {
                continue;
            }
            CompoundTag data = block.getCompound("nbt");
            if (data.contains("Items") || data.contains("LootTable") || data.contains("item") || data.contains("RecordItem") || data.contains("Book")
                    || data.contains("SpawnData") || data.contains("spawn_data") || data.contains("sherds")) {
                CompoundTag bare = new CompoundTag();
                bare.putString("id", data.getString("id"));
                block.put("nbt", bare);
            }
        }
    }

    @Override
    public Schema getSchema(int key) {
        return fixer.getSchema(key);
    }
}
