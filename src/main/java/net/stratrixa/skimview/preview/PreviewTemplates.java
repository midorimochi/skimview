package net.stratrixa.skimview.preview;

import com.google.common.cache.CacheBuilder;
import java.io.FileNotFoundException;
import java.io.InputStream;
import java.nio.file.Files;
import java.util.Optional;
import java.util.concurrent.ConcurrentMap;
import net.minecraft.core.HolderGetter;
import net.minecraft.core.registries.Registries;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.ListTag;
import net.minecraft.nbt.NbtAccounter;
import net.minecraft.nbt.NbtIo;
import net.minecraft.nbt.NbtUtils;
import net.minecraft.nbt.Tag;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.packs.resources.ResourceManager;
import net.minecraft.util.datafix.DataFixTypes;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.levelgen.structure.templatesystem.StructureTemplate;
import net.minecraft.world.level.levelgen.structure.templatesystem.StructureTemplateManager;

/**
 * Structure templates for previews. The game converts each template of an older version with the data fixer when it is read,
 * and for a pack of villages that took most of the time of laying them out. A preview needs only the blocks: what is in
 * the chests and the mobs are left out first, and since 1.17 the only change to blocks in templates is one name, so those
 * are not converted at all.
 *
 * <p>Real generation keeps its own templates, and never gets one of these: they are read here and not by the game's
 * code, into which other mods may have put a cache that both would share.
 */
final class PreviewTemplates extends StructureTemplateManager {
    /** 1.17: older templates go through the data fixer. */
    private static final int KNOWN = 2724;
    /** 1.20.3 renamed minecraft:grass. */
    private static final int SHORT_GRASS = 3692;

    private final MinecraftServer server;
    private final ResourceManager resources;
    private final HolderGetter<Block> blocks;
    /** Dropped when memory gets short: a big pack has hundreds of MB of them. */
    private final ConcurrentMap<ResourceLocation, Optional<StructureTemplate>> templates =
            CacheBuilder.newBuilder().softValues().<ResourceLocation, Optional<StructureTemplate>>build().asMap();

    private PreviewTemplates(MinecraftServer server, ResourceManager resources, HolderGetter<Block> blocks) {
        super(resources, server.storageSource, server.getFixerUpper(), blocks);
        this.server = server;
        this.resources = resources;
        this.blocks = blocks;
    }

    static PreviewTemplates create(MinecraftServer server, ResourceManager resources) {
        return new PreviewTemplates(server, resources,
                server.registryAccess().registryOrThrow(Registries.BLOCK).asLookup().filterFeatures(server.getWorldData().enabledFeatures()));
    }

    /** False after /reload. */
    boolean isFrom(ResourceManager now) {
        return resources == now;
    }

    @Override
    public StructureTemplate getOrCreate(ResourceLocation id) {
        return get(id).orElseGet(StructureTemplate::new);
    }

    @Override
    public Optional<StructureTemplate> get(ResourceLocation id) {
        Optional<StructureTemplate> t = templates.get(id);
        if (t == null) {
            t = read(id);
            Optional<StructureTemplate> other = templates.putIfAbsent(id, t);
            t = other != null ? other : t;
        }
        return t;
    }

    private Optional<StructureTemplate> read(ResourceLocation id) {
        try {
            if (Files.exists(createAndValidatePathToGeneratedStructure(id, ".nbt"))) {
                return server.getStructureManager().get(id); // saved in this world with a structure block: goes before the packs
            }
            CompoundTag tag;
            try (InputStream in = resources.open(ResourceLocation.fromNamespaceAndPath(id.getNamespace(), "structure/" + id.getPath() + ".nbt"))) {
                tag = NbtIo.readCompressed(in, NbtAccounter.unlimitedHeap());
            }
            StructureTemplate t = new StructureTemplate();
            t.load(blocks, convert(tag));
            t.palettes.replaceAll(p -> new StructureTemplate.Palette(TemplateBlocks.pack(p.blocks())));
            return Optional.of(t);
        } catch (FileNotFoundException e) {
            return Optional.empty();
        } catch (Exception e) {
            // as the game reads it, if it can
            return server.getStructureManager().get(id);
        }
    }

    private CompoundTag convert(CompoundTag tag) {
        int version = NbtUtils.getDataVersion(tag, 500);
        blocksOnly(tag);
        if (version < KNOWN) {
            return DataFixTypes.STRUCTURE.updateToCurrentVersion(server.getFixerUpper(), tag, version);
        }
        if (version < SHORT_GRASS) {
            rename(tag.getList("palette", Tag.TAG_COMPOUND));
            ListTag palettes = tag.getList("palettes", Tag.TAG_LIST);
            for (int i = 0; i < palettes.size(); i++) {
                rename(palettes.getList(i));
            }
        }
        return tag;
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
     * No mobs, and of the block entities that hold something only what they are. They stay marked as such: placing one takes a
     * random number. The others keep their data (jigsaw and structure blocks need it, and what a mod may use like them).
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
}
