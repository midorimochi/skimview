package net.stratrixa.skimview;

import java.util.List;
import net.minecraft.resources.ResourceLocation;
import net.neoforged.neoforge.common.ModConfigSpec;

/** COMMON config (config/skimview-common.toml). Values that may change at runtime are read with get() each time. */
public final class Config {
    public static final ModConfigSpec SPEC;
    public static final ModConfigSpec.BooleanValue ENABLED;
    public static final ModConfigSpec.ConfigValue<List<? extends String>> EXCLUDED_DIMENSIONS;
    public static final ModConfigSpec.ConfigValue<List<? extends String>> EXTRA_DIMENSIONS;
    public static final ModConfigSpec.IntValue WAIT_TICKS;
    public static final ModConfigSpec.IntValue SCAN_INTERVAL_TICKS;
    public static final ModConfigSpec.IntValue MAX_SENDS_PER_TICK;
    public static final ModConfigSpec.IntValue MAX_IN_FLIGHT;
    public static final ModConfigSpec.IntValue MAX_READS_IN_FLIGHT;
    public static final ModConfigSpec.IntValue WORKER_THREADS;
    public static final ModConfigSpec.DoubleValue LOOK_AHEAD_SECONDS;
    public static final ModConfigSpec.IntValue RETRY_TICKS;
    public static final ModConfigSpec.BooleanValue INCLUDE_BLOCK_ENTITIES;
    public static final ModConfigSpec.BooleanValue FAST_TRAVEL;
    public static final ModConfigSpec.DoubleValue FAST_SPEED;
    public static final ModConfigSpec.DoubleValue SLOW_SPEED;
    public static final ModConfigSpec.IntValue FAST_ENTER_TICKS;
    public static final ModConfigSpec.IntValue FAST_EXIT_TICKS;
    public static final ModConfigSpec.IntValue FAST_LOAD_RADIUS;
    public static final ModConfigSpec.IntValue FAST_LOAD_BUDGET;
    public static final ModConfigSpec.BooleanValue STAND_IN;
    public static final ModConfigSpec.IntValue STAND_IN_CACHE_CHUNKS;
    public static final ModConfigSpec.IntValue ZONE_RADIUS;
    public static final ModConfigSpec.IntValue RESTORE_STEP_TICKS;
    public static final ModConfigSpec.IntValue PREVIEW_THREADS;
    public static final ModConfigSpec.IntValue WORKER_NICE;
    public static final ModConfigSpec.BooleanValue PREVIEW_TERRAIN;
    public static final ModConfigSpec.BooleanValue PREVIEW_VEGETATION;
    public static final ModConfigSpec.IntValue PREVIEW_CACHE_CHUNKS;
    public static final ModConfigSpec.BooleanValue PREVIEW_STRUCTURES;
    public static final ModConfigSpec.BooleanValue DH_REAL_TERRAIN;
    public static final ModConfigSpec.BooleanValue DH_WAITS;
    public static final ModConfigSpec.BooleanValue DEBUG_NEAR_LOG;
    public static final ModConfigSpec.IntValue PREVIEW_WARMUP_CHUNKS;
    public static final ModConfigSpec.BooleanValue DEBUG_SYNC_BUILD_LOG;

    static {
        ModConfigSpec.Builder b = new ModConfigSpec.Builder();
        ENABLED = b.comment("false = the mod does nothing.").define("enabled", true);
        EXCLUDED_DIMENSIONS = b.comment("The mod works in every dimension whose terrain comes from the noise generator of the game (those of most mods too).",
                        "Dimensions (ids) in which it must do nothing.")
                .defineListAllowEmpty("excludedDimensions", List.of(), () -> "minecraft:the_nether",
                        o -> o instanceof String s && ResourceLocation.tryParse(s) != null);
        EXTRA_DIMENSIONS = b.comment("Dimensions (ids) in which it works although their generator is another one. Preview terrain cannot be made there, but",
                        "saved chunks are sent. excludedDimensions wins over this.")
                .defineListAllowEmpty("extraDimensions", List.of(), () -> "minecraft:overworld",
                        o -> o instanceof String s && ResourceLocation.tryParse(s) != null);
        WAIT_TICKS = b.comment("At normal speed: a chunk in view that the game has not sent for this many ticks is sent from the saved world.",
                        "(Players flying fast get it at once.)")
                .defineInRange("waitTicks", 10, 0, 200);
        SCAN_INTERVAL_TICKS = b.comment("How often (ticks) the view of each player is scanned.")
                .defineInRange("scanIntervalTicks", 2, 1, 20);
        MAX_SENDS_PER_TICK = b.comment("Max packets sent to one player per tick.",
                        "0 = automatic: 16, and more as far as the speed and the view distance need it: up to 64, and with more than 4",
                        "previewThreads up to 16 for each of them.")
                .defineInRange("maxSendsPerTick", 0, 0, 256);
        MAX_IN_FLIGHT = b.comment("Max requests per player that are being read/built (result not processed yet).",
                        "0 = automatic: four times what may be sent per tick, at least 64.")
                .defineInRange("maxInFlight", 0, 0, 1024);
        MAX_READS_IN_FLIGHT = b.comment("Max disk reads that skimview has waiting in the region file queue of a dimension (all players together;",
                        "only the reads for chunk packets are held back). Vanilla's own chunk loads wait behind every read in that",
                        "queue. 32 helps on a slow server; on a fast one it only costs view. 0 = no limit.")
                .defineInRange("maxReadsInFlight", 0, 0, 1024);
        WORKER_THREADS = b.comment("Threads that turn saved chunks into packets. Read when a world starts.",
                        "0 = automatic: 2 (1 in singleplayer with 4 or fewer CPU threads).")
                .defineInRange("workerThreads", 0, 0, 4);
        LOOK_AHEAD_SECONDS = b.comment("Chunks around the position this many seconds ahead (by current speed) are preferred.")
                .defineInRange("lookAheadSeconds", 2.0, 0.0, 10.0);
        RETRY_TICKS = b.comment("Ticks before a chunk that could not be built from disk is tried again.")
                .defineInRange("retryTicks", 200, 20, 12000);
        INCLUDE_BLOCK_ENTITIES = b.comment("Show block entities such as chests in the chunks sent ahead (only what they are, never their contents).")
                .define("includeBlockEntities", true);
        FAST_TRAVEL = b.comment("Load fewer real chunks around players that fly fast, and show the rest from the saved world or as preview",
                        "terrain. false = fast players are treated like everyone else (this also turns preview terrain off).")
                .define("fastTravel", true);
        FAST_SPEED = b.comment("A player at or above this smoothed speed for fastEnterTicks becomes fast. In chunks per second: 1 = 16 blocks/s.",
                        "Walking 0.3, creative flight 0.7, creative flight sprinting 1.35, elytra with rockets 2 to 3.5.")
                .defineInRange("fastSpeed", 1.25, 0.1, 100.0);
        SLOW_SPEED = b.comment("A fast player below this smoothed speed (chunks/s) for fastExitTicks is no longer fast.")
                .defineInRange("slowSpeed", 0.75, 0.0, 100.0);
        FAST_ENTER_TICKS = b.comment("Ticks at or above fastSpeed before a player counts as fast.").defineInRange("fastEnterTicks", 20, 1, 1200);
        FAST_EXIT_TICKS = b.comment("Ticks below slowSpeed before a player no longer counts as fast.").defineInRange("fastExitTicks", 60, 1, 1200);
        FAST_LOAD_RADIUS = b.comment("Largest radius (chunks) vanilla really loads around a fast player; fastLoadBudget makes it smaller the faster",
                        "the player is. Real chunks are where villages, animals and the like are, preview terrain has none.",
                        "32 = only the budget counts.",
                        "-1 = no PLAYER tickets at all while fast (only with standIn; otherwise taken as 0).")
                .defineInRange("fastLoadRadius", 32, -1, 32);
        FAST_LOAD_BUDGET = b.comment("Chunks per second the real loading (or generation) around one fast player may take. The faster the player,",
                        "the smaller the radius gets (down to 0) so that speed * (2 * radius + 5) stays under this.",
                        "(A ticket radius r makes vanilla fully load r + 2 chunks each way.) 0 = always use fastLoadRadius.")
                .defineInRange("fastLoadBudget", 60, 0, 10000);
        STAND_IN = b.comment("Around fast players (and until the real chunks around them are loaded again), hand out stand-in",
                        "chunks built from the saved chunk data instead of making the server thread wait for a chunk to load.",
                        "Also keeps the chunks around those players and their Sable ships entity-ticking, and widens the load",
                        "radius step by step after fast travel. false = the server thread waits for chunks as without the mod.")
                .define("standIn", true);
        STAND_IN_CACHE_CHUNKS = b.comment("Stand-in chunks kept per dimension (least recently used are dropped).")
                .defineInRange("standInCacheChunks", 512, 16, 65536);
        ZONE_RADIUS = b.comment("Radius (chunks) around an active player in which stand-in chunks may be used.")
                .defineInRange("zoneRadius", 8, 2, 16);
        RESTORE_STEP_TICKS = b.comment("After fast travel the load radius grows from 2 by one every this many ticks (or sooner, as soon",
                        "as everything inside it is loaded). 0 = restore it at once.")
                .defineInRange("restoreStepTicks", 40, 0, 1200);
        PREVIEW_THREADS = b.comment("Threads that build preview terrain and stand-in contents. Read when a world starts.",
                        "0 = automatic: in singleplayer 2 with up to 4 CPU threads, 3 with up to 6, 4 with up to 12; on a dedicated",
                        "server 4 with up to 12. With more than 12 CPU threads half of them, at most 16.")
                .defineInRange("previewThreads", 0, 0, 16);
        WORKER_NICE = b.comment("Linux only: raise the nice value of skimview's worker threads (previewThreads and workerThreads) by this much,",
                        "so they yield the CPU to the server thread and the physics threads (Linux ignores Java thread priorities).",
                        "Set through JNA when each thread starts; if that fails, nothing changes. 0 = off. Other systems: ignored.",
                        "Read when a world starts.")
                .defineInRange("workerNice", 0, 0, 19);
        PREVIEW_TERRAIN = b.comment("Where nothing is generated yet, compute the terrain shape from the seed (no caves)",
                        "and use it for stand-in chunks and, for fast players, for chunk packets. Only dimensions with a noise-based generator.")
                .define("previewTerrain", true);
        PREVIEW_VEGETATION = b.comment("Also place trees, plants and other surface features (icebergs, boulders, ice spikes) into the preview",
                        "terrain, where the real ones will be. Costs more CPU per preview chunk. Off = bare terrain.")
                .define("previewVegetation", true);
        PREVIEW_CACHE_CHUNKS = b.comment("Preview chunks kept per dimension (least recently used are dropped).")
                .defineInRange("previewCacheChunks", 1024, 16, 65536);
        PREVIEW_STRUCTURES = b.comment("Also show structures (villages, outposts, shipwrecks, End cities, those of other mods and data packs) in the",
                        "preview terrain, where the real ones will be: buildings only, no mobs, nothing in the chests. Underground",
                        "structures are left out. The ground comes first: a structure may show up a moment after it. Read when a world",
                        "starts.")
                .define("previewStructures", true);
        PREVIEW_WARMUP_CHUNKS = b.comment("Once per game, build this many preview chunks per dimension in the background (behind any real work) and",
                        "throw them away, so that Java has compiled the preview code before the first fast flight. A dedicated server",
                        "does it at its start for the Overworld and the End and for any other dimension when the first player enters it;",
                        "in singleplayer it begins 15 s after you entered the dimension. 0 = off.")
                .defineInRange("previewWarmupChunks", 512, 0, 4096);
        DH_REAL_TERRAIN = b.comment("Client, next to Distant Horizons: in fast flight it draws its own rough terrain from close to the camera on, and",
                        "from high up even right below you. true = the real terrain stays visible as far as it is there. Changes nothing in",
                        "the config of Distant Horizons. Does nothing if you have set its reduceOverdrawWithFastMovement to false.")
                .define("dhKeepRealTerrain", true);
        DH_WAITS = b.comment("Next to Distant Horizons (and Turbo for Distant Horizons): while someone flies fast and terrain near them is still to be",
                        "made, its threads get the CPU only after that, and Turbo makes one piece of distant terrain at a time.")
                .define("dhWaits", true);
        DEBUG_NEAR_LOG = b.comment("Diagnostics: once a second, log for each fast or active player why the chunks next to it that the",
                        "client lacks are missing, and how long the chunks sent next to it took.")
                .define("debugNearLog", false);
        DEBUG_SYNC_BUILD_LOG = b.comment("Diagnostics: log each stand-in chunk that the server thread made or waited for itself for 20 ms or more",
                        "(where it was asked for, what state it was in, by whom).")
                .define("debugSyncBuildLog", false);
        SPEC = b.build();
    }

    private Config() {}
}
