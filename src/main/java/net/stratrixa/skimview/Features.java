package net.stratrixa.skimview;

import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import net.minecraftforge.fml.loading.LoadingModList;
import org.objectweb.asm.tree.AbstractInsnNode;
import org.objectweb.asm.tree.ClassNode;
import org.objectweb.asm.tree.MethodInsnNode;
import org.objectweb.asm.tree.MethodNode;

/**
 * Which parts of the mod can run in this game. No mixin of ours is required: another mod may have rewritten the method
 * it goes into. The mixin plugin keeps the finished classes, and at the first server start {@link #resolve()} looks
 * whether each of our handlers is really called there. A part with a missing hook is switched off as a whole, with a
 * log line; the game never stops because of it.
 */
public final class Features {
    /** Mods that replace the vanilla chunk system: loading, tickets and unloading are theirs. */
    private static final List<String> CHUNK_SYSTEM_MODS = List.of("c2me", "c2me_rewrites_chunk_system");

    private static final String CHUNK_CACHE = "net.minecraft.server.level.ServerChunkCache";
    private static final String DISTANCE = "net.minecraft.server.level.DistanceManager";
    private static final String LEVEL = "net.minecraft.world.level.Level";
    private static final String CHUNK_MAP = "net.minecraft.server.level.ChunkMap";
    private static final String LEVEL_CHUNK = "net.minecraft.world.level.chunk.LevelChunk";
    private static final String STATE = "net.minecraft.world.level.block.state.BlockBehaviour$BlockStateBase";
    private static final String UPDATER = "net.minecraft.world.level.redstone.CollectingNeighborUpdater";

    /** Classes our mixins changed, as they were written (kept until resolve()). */
    private static final Map<String, ClassNode> NODES = new ConcurrentHashMap<>();
    private static boolean resolved;

    // Safe defaults before resolve(): nothing is on.
    private static volatile boolean loadRadius;
    private static volatile boolean standIns;
    private static volatile boolean endCityLock;
    private static volatile boolean structureLock;
    /** ChunkOpt remembers "nothing saved at this chunk position" for all dimensions together when ChunkStorage.read finds nothing. */
    private static volatile boolean readAroundChunkStorage;
    /** Another mod's chunk system is in place (chunkSystemMod() at the first server start). */
    private static volatile boolean foreignChunkSystem;

    /** getChunk has none of the injection points we know: look at each call from its start (a little slower). */
    public static volatile boolean chunkHookAtHead;
    /**
     * getChunk has none of the injection points of the check that keeps preview features away from real chunks
     * (PreviewChunkGuardMixin): look at each call from its start (a little slower).
     */
    public static volatile boolean guardAtHead;

    private Features() {}

    // ---------------------------------------------------------------- mixin plugin

    public static boolean modLoaded(String id) {
        LoadingModList list = LoadingModList.get();
        return list != null && list.getModFileById(id) != null;
    }

    /** Lithium's Forge ports for 1.20.1. */
    public static boolean lithium() {
        return modLoaded("canary") || modLoaded("radium");
    }

    /** The mod that replaces the chunk system, or null. */
    public static String chunkSystemMod() {
        for (String id : CHUNK_SYSTEM_MODS) {
            if (modLoaded(id)) {
                return id;
            }
        }
        return null;
    }

    static void record(String className, ClassNode node) {
        if (!resolved) {
            NODES.put(className, node);
        }
    }

    // ---------------------------------------------------------------- queries

    /** The radius vanilla loads around a fast player can be narrowed. */
    public static boolean loadRadius() {
        return loadRadius;
    }

    /** Stand-in chunks are on: their hooks are all in place and the config says so. */
    public static boolean standIn() {
        return standIns && Config.STAND_IN.get() && (!foreignChunkSystem || ChunkSystemCheck.passed());
    }

    /** Another mod's chunk system is in place: chunks change their status on other threads, and unloading is not vanilla's. */
    public static boolean foreignChunkSystem() {
        return foreignChunkSystem;
    }

    public static boolean standInAvailable() {
        return standIns;
    }

    /** End cities can be laid out next to real generation (EndCityPieces is locked). */
    public static boolean endCityLock() {
        return endCityLock;
    }

    /** A mod's structures can be made and placed for previews apart from real generation (see FeatureLock). */
    public static boolean structureLock() {
        return structureLock;
    }

    public static boolean readAroundChunkStorage() {
        return readAroundChunkStorage;
    }

    // ---------------------------------------------------------------- server start

    /** Once per game: looks at the finished classes and decides. Server thread, after the levels exist. */
    static synchronized void resolve() {
        if (resolved) {
            return;
        }
        List<String> missRadius = missing(new String[][] {
                {DISTANCE, "addPlayerLevel"},
                {DISTANCE, "afterRemovePlayer"},
                {DISTANCE + "$FixedPlayerDistanceChunkTracker", "sourceLevel"}});
        loadRadius = missRadius.isEmpty();
        List<String> missStandIn = missing(new String[][] {
                {LEVEL, "collisionStandIn"},
                {LEVEL, "realBeforeSetBlock"},
                {CHUNK_MAP, "lifted"},
                {CHUNK_MAP, "onSave"},
                {STATE, "deferNeighbor"},
                {STATE, "deferShape"},
                {STATE, "neighborOrLater"},
                {STATE, "shapeOrLater"},
                {"net.minecraft.world.ticks.LevelTicks", "deferTick"},
                {LEVEL_CHUNK, "postProcessScope"},
                {LEVEL_CHUNK, "upgradeOutsideScope"},
                {LEVEL_CHUNK, "postFluid"},
                {LEVEL_CHUNK, "postShape"},
                {UPDATER + "$MultiNeighborUpdate", "readOrLater"},
                {UPDATER + "$MultiNeighborUpdate", "changedOrLater"},
                {UPDATER + "$SimpleNeighborUpdate", "readOrLater"},
                {UPDATER + "$SimpleNeighborUpdate", "updateOrLater"},
                {UPDATER + "$ShapeUpdate", "shapeOrLater"}});
        boolean vanillaPoint = called(CHUNK_CACHE, "standInVanilla");
        boolean lithiumPoint = called(CHUNK_CACHE, "standInLithium");
        if (!vanillaPoint && !lithiumPoint) {
            if (called(CHUNK_CACHE, "standInHead")) {
                chunkHookAtHead = true;
            } else {
                missStandIn.add("ServerChunkCache.getChunk");
            }
        }
        if (lithium()) {
            // its collisions take a chunk that is not loaded for empty space: without these hooks players fall through stand-ins
            String[][] a = {{"com.abdelaziz.canary.common.entity.movement.ChunkAwareBlockCollisionSweeper", "sweptChunk"},
                    {"com.abdelaziz.canary.common.entity.CanaryEntityCollisions", "supportChunk"}};
            String[][] b = {{"me.jellysquid.mods.lithium.common.entity.movement.ChunkAwareBlockCollisionSweeper", "sweptChunk"},
                    {"me.jellysquid.mods.lithium.common.entity.LithiumEntityCollisions", "supportChunk"}};
            missStandIn.addAll(missing(modLoaded("canary") ? a : b));
        }
        if (!called("net.minecraft.server.network.ServerGamePacketListenerImpl", "move")) {
            SkimView.LOGGER.warn("skimview: movement packets cannot be seen; the speed of players is taken once per server tick.");
        }
        standIns = missStandIn.isEmpty();
        guardAtHead = !called(CHUNK_CACHE, "noRealChunks") && !called(CHUNK_CACHE, "noRealChunksLithium");
        endCityLock = called("net.minecraft.world.level.levelgen.structure.structures.EndCityPieces", "oneAtATime");
        List<String> missStructures = missing(new String[][] {
                {"net.minecraft.world.level.levelgen.structure.Structure", "layoutApart"},
                {"net.minecraft.world.level.levelgen.structure.StructureStart", "placeApart"}});
        structureLock = missStructures.isEmpty();
        resolved = true;
        NODES.clear();

        String system = chunkSystemMod();
        foreignChunkSystem = system != null;
        if (system != null) {
            if (standIns) {
                SkimView.LOGGER.info("skimview: {} replaces the vanilla chunk system. The load radius is left to it; stand-in chunks are used once"
                        + " its chunks have been seen to load as expected.", system);
            } else {
                SkimView.LOGGER.warn("skimview: {} replaces the vanilla chunk system, and code the stand-in chunks need was changed (missing: {})."
                        + " SkimView only sends saved and preview terrain ahead.", system, missStandIn);
            }
        } else {
            if (!loadRadius) {
                SkimView.LOGGER.warn("skimview: another mod changed the player ticket code (missing: {}). The narrower load radius while flying is off.",
                        missRadius);
            }
            if (!standIns) {
                SkimView.LOGGER.warn("skimview: another mod changed code the stand-in chunks need (missing: {}). They are off; the server may wait for chunks.",
                        missStandIn);
            }
        }
        if (!endCityLock) {
            SkimView.LOGGER.warn("skimview: EndCityPieces could not be locked; end cities are left out of the preview terrain.");
        }
        if (!structureLock) {
            SkimView.LOGGER.warn("skimview: another mod changed the structure code (missing: {}). Structures with code of other mods and jungle temples are left out of"
                    + " the preview terrain.", missStructures);
        }
        if (modLoaded("chunkopt")) {
            readAroundChunkStorage = true;
            SkimView.LOGGER.info("skimview: ChunkOpt found; saved chunks are read past its cache of empty chunk positions.");
        }
        SkimView.LOGGER.info("skimview: load radius {}, stand-in chunks {} (getChunk hook: {})", loadRadius ? "ok" : "off", standIns ? "ok" : "off",
                vanillaPoint ? "vanilla" : lithiumPoint ? "Lithium" : chunkHookAtHead ? "start of the method" : "none");
    }

    private static List<String> missing(String[][] hooks) {
        Set<String> out = new LinkedHashSet<>();
        for (String[] h : hooks) {
            if (!called(h[0], h[1])) {
                out.add(h[0].substring(h[0].lastIndexOf('.') + 1) + "#" + h[1]);
            }
        }
        return new ArrayList<>(out);
    }

    /** True if some method of the finished class calls our handler {@code skimview$<name>}. */
    private static boolean called(String className, String name) {
        try {
            // makes sure the class went through the mixins
            Class.forName(className, false, Features.class.getClassLoader());
        } catch (Throwable t) {
            return false;
        }
        ClassNode node = NODES.get(className);
        if (node == null) {
            return false;
        }
        String handler = "skimview$" + name;
        for (MethodNode m : node.methods) {
            if (isHandler(m.name, handler)) {
                continue;
            }
            for (AbstractInsnNode i = m.instructions.getFirst(); i != null; i = i.getNext()) {
                if (i instanceof MethodInsnNode c && c.owner.equals(node.name) && isHandler(c.name, handler)) {
                    return true;
                }
            }
        }
        return false;
    }

    private static boolean isHandler(String method, String handler) {
        int at = method.indexOf(handler);
        // "standIn" must not match "standInVanilla"
        return at >= 0 && (at + handler.length() == method.length() || method.charAt(at + handler.length()) == '$');
    }
}
