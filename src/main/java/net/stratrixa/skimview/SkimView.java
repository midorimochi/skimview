package net.stratrixa.skimview;

import com.mojang.brigadier.arguments.IntegerArgumentType;
import com.mojang.brigadier.context.CommandContext;
import com.mojang.logging.LogUtils;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import javax.annotation.Nullable;
import net.minecraft.commands.CommandSourceStack;
import net.minecraft.commands.Commands;
import net.minecraft.network.chat.Component;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.level.chunk.ChunkStatus;
import net.minecraftforge.api.distmarker.Dist;
import net.minecraftforge.common.MinecraftForge;
import net.minecraftforge.event.RegisterCommandsEvent;
import net.minecraftforge.event.TickEvent;
import net.minecraftforge.event.entity.player.PlayerEvent;
import net.minecraftforge.event.level.ChunkDataEvent;
import net.minecraftforge.event.level.ChunkEvent;
import net.minecraftforge.event.level.ChunkWatchEvent;
import net.minecraftforge.event.level.LevelEvent;
import net.minecraftforge.event.server.ServerStartedEvent;
import net.minecraftforge.event.server.ServerStoppedEvent;
import net.minecraftforge.event.server.ServerStoppingEvent;
import net.minecraftforge.fml.ModList;
import net.minecraftforge.fml.ModLoadingContext;
import net.minecraftforge.fml.common.Mod;
import net.minecraftforge.fml.config.ModConfig;
import net.minecraftforge.fml.loading.FMLEnvironment;
import net.stratrixa.skimview.preview.PreviewCommands;
import net.stratrixa.skimview.preview.Previews;
import net.stratrixa.skimview.standin.StandIns;
import org.slf4j.Logger;

@Mod(SkimView.MOD_ID)
public final class SkimView {
    public static final String MOD_ID = "skimview";
    public static final Logger LOGGER = LogUtils.getLogger();

    /** Set while a server is running. Server thread only. */
    private static ChunkFeeder feeder;
    /** The server the state belongs to; null while none runs. */
    @Nullable
    private static volatile MinecraftServer running;
    private static boolean distantHorizons;

    public SkimView() {
        ModLoadingContext.get().registerConfig(ModConfig.Type.COMMON, Config.SPEC);
        MinecraftForge.EVENT_BUS.addListener(SkimView::onServerStarted);
        MinecraftForge.EVENT_BUS.addListener(SkimView::onServerStopping);
        MinecraftForge.EVENT_BUS.addListener(SkimView::onServerStopped);
        MinecraftForge.EVENT_BUS.addListener(SkimView::onServerTick);
        MinecraftForge.EVENT_BUS.addListener(SkimView::onChunkSent);
        MinecraftForge.EVENT_BUS.addListener(SkimView::onChunkUnWatch);
        MinecraftForge.EVENT_BUS.addListener(SkimView::onLoggedOut);
        MinecraftForge.EVENT_BUS.addListener(SkimView::onChangedDimension);
        MinecraftForge.EVENT_BUS.addListener(SkimView::onRespawn);
        MinecraftForge.EVENT_BUS.addListener(SkimView::onRegisterCommands);
        MinecraftForge.EVENT_BUS.addListener(SkimView::onChunkLoad);
        MinecraftForge.EVENT_BUS.addListener(SkimView::onChunkUnload);
        MinecraftForge.EVENT_BUS.addListener(SkimView::onLevelUnload);
        if (ModList.get().isLoaded("dynamictrees")) {
            MinecraftForge.EVENT_BUS.addListener(SkimView::onChunkData);
        }
        distantHorizons = ModList.get().isLoaded("distanthorizons");
        if (distantHorizons && FMLEnvironment.dist == Dist.CLIENT) {
            net.stratrixa.skimview.client.DistantHorizonsView.register();
        }
        Previews.register();
    }

    private static void onServerStarted(ServerStartedEvent event) {
        MinecraftServer server = event.getServer();
        stop(null); // nothing is left over unless the last world failed to stop
        running = server;
        // Singleplayer starts many servers per game: everything below is made anew for each of them.
        Tuning.start(server);
        Features.resolve();
        ChunkSystemCheck.tick();
        DiskChunkPacketBuilder.clearCache();
        int threads = Tuning.workerThreads();
        feeder = new ChunkFeeder(server, threads);
        LOGGER.info("skimview: started ({}, {} worker thread(s), enabled={})", Tuning.integrated() ? "singleplayer" : "dedicated server",
                threads, Config.ENABLED.get());
        StandIns.start(server);
    }

    private static void onServerStopping(ServerStoppingEvent event) {
        stop(event.getServer());
    }

    /** After a crash of the server ServerStoppingEvent does not come, only this. */
    private static void onServerStopped(ServerStoppedEvent event) {
        stop(event.getServer());
    }

    /**
     * Ends everything that belongs to the running world. Called before the worlds are saved: from ServerStoppingEvent, and
     * from the start of MinecraftServer.stopServer, which is also reached after a crash. Later calls find nothing.
     *
     * @param server only if this one is running; null = whichever is
     */
    public static void stop(@Nullable MinecraftServer server) {
        if (running == null || (server != null && server != running)) {
            return;
        }
        running = null;
        ChunkFeeder f = feeder;
        feeder = null;
        if (f != null) {
            f.shutdown();
        }
        try {
            StandIns.stop();
        } catch (Throwable t) {
            LOGGER.error("skimview: stopping the stand-in chunks failed", t);
        }
        try {
            Previews.stop();
        } catch (Throwable t) {
            LOGGER.error("skimview: stopping the preview terrain failed", t);
        }
        try {
            FastTravel.reset();
        } catch (Throwable t) {
            LOGGER.error("skimview: resetting the fast travel state failed", t);
        }
        ChunkSystemCheck.stop();
        DistantHorizonsLoad.reset();
        DiskChunkPacketBuilder.clearCache();
    }

    /** A movement packet is about to be handled (ServerGamePacketListenerMixin). Server thread. */
    public static void onClientMove(ServerPlayer player, double x, double z) {
        ChunkFeeder f = feeder;
        if (f == null || !player.server.isSameThread()) {
            return;
        }
        try {
            f.onClientMove(player, x, z);
        } catch (Throwable t) {
            f.logOnce("handling a movement packet failed", t);
        }
    }

    private static void onServerTick(TickEvent.ServerTickEvent event) {
        ChunkFeeder f = feeder;
        if (f == null || event.phase != TickEvent.Phase.END) {
            return;
        }
        try {
            f.tick();
            if (distantHorizons) {
                DistantHorizonsLoad.tick();
            }
        } catch (Throwable t) {
            f.logOnce("tick failed", t);
        }
    }

    /** ServerPlayerMixin: vanilla is about to send this chunk; true if the client has exactly the same already. */
    public static boolean clientHasSame(ServerPlayer player, net.minecraft.world.level.ChunkPos pos,
                                        net.minecraft.network.protocol.game.ClientboundLevelChunkWithLightPacket packet) {
        ChunkFeeder f = feeder;
        if (f == null) {
            return false;
        }
        try {
            return !Boolean.getBoolean("skimview.debug.sendSame") && f.clientHasSame(player, pos, packet);
        } catch (Throwable t) {
            f.logOnce("comparing a real chunk with the one sent early failed", t);
            return false;
        }
    }

    /** 1.20.1: fired right after vanilla sent the chunk (there is no queue between the two). */
    private static void onChunkSent(ChunkWatchEvent.Watch event) {
        ChunkFeeder f = feeder;
        if (f == null) {
            return;
        }
        try {
            f.onSent(event.getPlayer(), event.getLevel(), event.getPos());
        } catch (Throwable t) {
            f.logOnce("handling ChunkWatchEvent.Watch failed", t);
        }
    }

    private static void onChunkUnWatch(ChunkWatchEvent.UnWatch event) {
        ChunkFeeder f = feeder;
        if (f == null) {
            return;
        }
        try {
            f.onUnWatch(event.getPlayer(), event.getLevel(), event.getPos());
        } catch (Throwable t) {
            f.logOnce("handling ChunkWatchEvent.UnWatch failed", t);
        }
    }

    private static void onChunkLoad(ChunkEvent.Load event) {
        // also before the server has started: the spawn chunks
        if (event.getLevel() instanceof ServerLevel loadedIn && event.getChunk() instanceof net.minecraft.world.level.chunk.LevelChunk chunk
                && Features.chunkSystemMod() != null) {
            ChunkSystemCheck.onLoad(chunk);
            StandIns.onAnyLoad(loadedIn, chunk.getPos().toLong());
        }
        if (feeder != null && event.getLevel() instanceof ServerLevel level) {
            try {
                StandIns.onRealLoad(level, event.getChunk().getPos());
                feeder.onRealChange(level, event.getChunk().getPos());
            } catch (Throwable t) {
                feeder.logOnce("handling ChunkEvent.Load failed", t);
            }
        }
    }

    private static void onChunkUnload(ChunkEvent.Unload event) {
        if (feeder != null && event.getLevel() instanceof ServerLevel level
                && event.getChunk() instanceof net.minecraft.world.level.chunk.LevelChunk chunk) {
            try {
                StandIns.onRealUnload(level, chunk);
                feeder.onRealChange(level, chunk.getPos());
            } catch (Throwable t) {
                feeder.logOnce("handling ChunkEvent.Unload failed", t);
            }
        }
    }

    /** Dynamic Trees only. Not on the server thread. */
    private static void onChunkData(ChunkDataEvent.Load event) {
        if (event.getStatus() == ChunkStatus.ChunkType.LEVELCHUNK && event.getLevel() instanceof ServerLevel level) {
            Previews.savedChunkRead(level, event.getChunk().getPos());
        }
    }

    private static void onLevelUnload(LevelEvent.Unload event) {
        if (feeder != null && event.getLevel() instanceof ServerLevel level) {
            try {
                StandIns.onLevelUnload(level);
            } catch (Throwable t) {
                feeder.logOnce("handling LevelEvent.Unload failed", t);
            }
        }
    }

    private static void onLoggedOut(PlayerEvent.PlayerLoggedOutEvent event) {
        ChunkFeeder f = feeder;
        if (f != null) {
            f.clear(event.getEntity().getUUID());
        }
    }

    private static void onChangedDimension(PlayerEvent.PlayerChangedDimensionEvent event) {
        ChunkFeeder f = feeder;
        if (f != null && event.getEntity() instanceof ServerPlayer player) {
            f.clearStale(player);
        }
    }

    private static void onRespawn(PlayerEvent.PlayerRespawnEvent event) {
        ChunkFeeder f = feeder;
        if (f != null && event.getEntity() instanceof ServerPlayer player) {
            f.clearStale(player);
        }
    }

    // ---------------------------------------------------------------- commands

    private static void onRegisterCommands(RegisterCommandsEvent event) {
        event.getDispatcher().register(Commands.literal("skimview")
                .requires(s -> s.hasPermission(2))
                .then(Commands.literal("status").executes(SkimView::status))
                .then(Commands.literal("reset").executes(SkimView::reset))
                .then(Commands.literal("disktest")
                        .then(Commands.argument("x", IntegerArgumentType.integer())
                                .then(Commands.argument("z", IntegerArgumentType.integer())
                                        .executes(c -> disktest(c, 8))
                                        .then(Commands.argument("radius", IntegerArgumentType.integer(0, 32))
                                                .executes(c -> disktest(c, IntegerArgumentType.getInteger(c, "radius")))))))
                .then(PreviewCommands.previewtest())
                .then(PreviewCommands.compare())
                .then(PreviewCommands.structures())
                .then(Commands.literal("selftest")
                        .then(Commands.argument("x", IntegerArgumentType.integer())
                                .then(Commands.argument("z", IntegerArgumentType.integer())
                                        .executes(c -> selftest(c, 2))
                                        .then(Commands.argument("radius", IntegerArgumentType.integer(0, 8))
                                                .executes(c -> selftest(c, IntegerArgumentType.getInteger(c, "radius"))))))));
    }

    private static void reply(CommandSourceStack src, List<String> lines) {
        for (String line : lines) {
            src.sendSuccess(() -> Component.literal(line), false);
        }
    }

    private static int status(CommandContext<CommandSourceStack> c) {
        ChunkFeeder f = feeder;
        if (f == null) {
            c.getSource().sendFailure(Component.literal("skimview is not running"));
            return 0;
        }
        List<String> lines = new ArrayList<>();
        long failedTotal = 0;
        StringBuilder reasons = new StringBuilder();
        for (Map.Entry<BuildReason, Long> e : f.failed.entrySet()) {
            failedTotal += e.getValue();
            reasons.append(reasons.isEmpty() ? "" : ", ").append(e.getKey()).append('=').append(e.getValue());
        }
        lines.add("skimview enabled=" + Config.ENABLED.get() + " sent=" + f.sent + " (from memory " + f.sentFromMemory + ") failed=" + failedTotal
                + (reasons.isEmpty() ? "" : " (" + reasons + ")")
                + " droppedRealFirst=" + f.droppedRealFirst + " droppedOutOfView=" + f.droppedOutOfView
                + " realSame(not sent again)=" + f.realSame + " realDiffers(unknown, blocks, blockEntities, light, noEntityPacket)=" + java.util.Arrays.toString(f.realDiffers));
        lines.add(String.format("avg read %.2f ms (%d), avg build %.2f ms (%d), avg packet %d bytes (%d)",
                f.readCount == 0 ? 0.0 : f.readNanos / 1e6 / f.readCount, f.readCount,
                f.buildCount == 0 ? 0.0 : f.buildNanos / 1e6 / f.buildCount, f.buildCount,
                f.bytesCount == 0 ? 0 : f.bytesSum / f.bytesCount, f.bytesCount));
        lines.add(String.format("disk packets shared between players: joined a read %d, reused a packet %d; requests put off for the read limit %d",
                f.sharedJoined, f.sharedReused, f.readCapDeferred));
        lines.addAll(StandIns.statusLines());
        lines.addAll(Previews.statusLines());
        DistantHorizonsLoad.addStatus(lines);
        for (PlayerState st : f.states().values()) {
            ServerPlayer p = st.player;
            int[] v = ChunkFeeder.viewCounts(st);
            double speed = Math.sqrt(st.vx * st.vx + st.vz * st.vz);
            String radius;
            try {
                radius = Integer.toString(FastTravel.loadRadius(p));
            } catch (Throwable t) {
                radius = "?";
            }
            lines.add(String.format("%s (%s): view=%d realSent=%d SENT=%d REQUESTED=%d none=%d vanillaQueued=%d inFlight=%d speed=%.2f chunks/s fast=%s loadRadius=%s active=%s ungenerated=%s restoring=%s",
                    p.getGameProfile().getName(), st.dimension.location(), v[0], v[1], v[2], v[3], v[4], v[5], st.inFlight, speed,
                    st.fast, radius, st.active, st.ungenerated, st.restoreRadius >= 0 ? Integer.toString(st.restoreRadius) : "no"));
        }
        if (f.states().isEmpty()) {
            lines.add("no tracked players");
        }
        reply(c.getSource(), lines);
        return 1;
    }

    private static int reset(CommandContext<CommandSourceStack> c) {
        ChunkFeeder f = feeder;
        if (f == null) {
            c.getSource().sendFailure(Component.literal("skimview is not running"));
            return 0;
        }
        f.resetStats();
        StandIns.resetStats();
        Previews.resetStats();
        c.getSource().sendSuccess(() -> Component.literal("skimview: counters reset"), true);
        return 1;
    }

    /** Block coordinates. Reads the chunks around them from disk and builds packets without sending them. */
    private static int disktest(CommandContext<CommandSourceStack> c, int radius) {
        ChunkFeeder f = feeder;
        if (f == null) {
            c.getSource().sendFailure(Component.literal("skimview is not running"));
            return 0;
        }
        int x = IntegerArgumentType.getInteger(c, "x");
        int z = IntegerArgumentType.getInteger(c, "z");
        CommandSourceStack src = c.getSource();
        f.diskTest(src.getLevel(), x >> 4, z >> 4, radius, lines -> {
            for (String line : lines) {
                SkimView.LOGGER.info(line);
            }
            reply(src, lines);
        });
        src.sendSuccess(() -> Component.literal("skimview disktest started; the result is also written to the log"), false);
        return 1;
    }

    private static int selftest(CommandContext<CommandSourceStack> c, int radius) {
        int x = IntegerArgumentType.getInteger(c, "x");
        int z = IntegerArgumentType.getInteger(c, "z");
        List<String> lines = SelfTest.run(c.getSource().getLevel(), x, z, radius);
        reply(c.getSource(), lines);
        return 1;
    }
}
