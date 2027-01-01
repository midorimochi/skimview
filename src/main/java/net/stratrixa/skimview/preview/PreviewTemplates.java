package net.stratrixa.skimview.preview;

import com.google.common.cache.CacheBuilder;
import java.io.FileNotFoundException;
import java.io.InputStream;
import java.nio.file.Files;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentMap;
import net.minecraft.core.HolderGetter;
import net.minecraft.core.registries.Registries;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.ListTag;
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
 * the chests and the mobs are left out first, and since 1.17 nothing about blocks in templates has changed, so those are not
 * converted at all.
 *
 * <p>Real generation keeps its own templates, and never gets one of these: they are read here and not by the game's
 * code, into which other mods may have put a cache that both would share.
 */
final class PreviewTemplates extends StructureTemplateManager {
    /** 1.17: older templates go through the data fixer. */
    private static final int KNOWN = 2724;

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
            if (Files.exists(getPathToGeneratedStructure(id, ".nbt"))) {
                return copyOfReal(id); // saved in this world with a structure block: goes before the packs
            }
            CompoundTag tag;
            try (InputStream in = resources.open(new ResourceLocation(id.getNamespace(), "structures/" + id.getPath() + ".nbt"))) {
                tag = NbtIo.readCompressed(in);
            }
            StructureTemplate t = new StructureTemplate();
            t.load(blocks, convert(tag));
            return Optional.of(pack(t));
        } catch (FileNotFoundException e) {
            return Optional.empty();
        } catch (Exception e) {
            // as the game reads it, if it can
            return copyOfReal(id);
        }
    }

    /** What the game made of it. A copy: see {@link #pack}. */
    private Optional<StructureTemplate> copyOfReal(ResourceLocation id) {
        return server.getStructureManager().get(id).map(real -> {
            StructureTemplate t = new StructureTemplate();
            t.load(blocks, real.save(new CompoundTag()));
            return pack(t);
        });
    }

    /**
     * Also gives the palettes a cache that several threads may use. (The game's own is a plain HashMap in 1.20.1, filled while
     * a template is placed, and several workers place the same one.)
     */
    private static StructureTemplate pack(StructureTemplate t) {
        t.palettes.replaceAll(p -> {
            StructureTemplate.Palette own = new StructureTemplate.Palette(TemplateBlocks.pack(p.blocks()));
            own.cache = new ConcurrentHashMap<>();
            return own;
        });
        return t;
    }

    private CompoundTag convert(CompoundTag tag) {
        int version = NbtUtils.getDataVersion(tag, 500);
        blocksOnly(tag);
        if (version < KNOWN) {
            return DataFixTypes.STRUCTURE.updateToCurrentVersion(server.getFixerUpper(), tag, version);
        }
        return tag;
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
