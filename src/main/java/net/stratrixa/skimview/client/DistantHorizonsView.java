package net.stratrixa.skimview.client;

import java.lang.reflect.Method;
import net.minecraft.client.Minecraft;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.core.BlockPos;
import net.minecraft.util.Mth;
import net.minecraft.world.level.chunk.ChunkAccess;
import net.minecraft.world.level.chunk.ChunkStatus;
import net.minecraft.world.level.levelgen.Heightmap;
import net.minecraft.world.phys.Vec3;
import net.minecraftforge.common.MinecraftForge;
import net.minecraftforge.event.TickEvent;
import net.stratrixa.skimview.Config;
import net.stratrixa.skimview.SkimView;

/**
 * Client only, next to Distant Horizons. It draws its own terrain over the real one beyond some distance from the camera, and
 * brings that distance very close in fast flight (reduceOverdrawWithFastMovement), as vanilla's chunks would be missing there.
 * The distance counts the height too: from high up even the ground below is then drawn from afar. With SkimView the chunks are
 * there. So while the camera is fast, the distance is worked out here instead: as far as the terrain is really drawn, never
 * nearer than Distant Horizons would have it, and never farther than it has it for a camera that stands still.
 *
 * <p>Both of its options are only overridden in memory, in the way its own API does it: nothing is written to its config.
 * If the user has set reduceOverdrawWithFastMovement to false, or another mod has overridden one of the two, nothing is done. All
 * by name; if something is not as expected, nothing is done either.
 */
public final class DistantHorizonsView {
    private static final String CULLING = "com.seibel.distanthorizons.core.config.Config$Client$Advanced$Graphics$Culling";
    private static final String RENDER_UTIL = "com.seibel.distanthorizons.core.util.RenderUtil";
    /** From here on (blocks/s) Distant Horizons brings its terrain closer. */
    private static final double FAST = 10.0;
    /** How much the distance may change per tick (blocks): quickly nearer, slowly farther. */
    private static final float NEARER = 16.0F;
    private static final float FARTHER = 3.0F;

    private static DistantHorizonsView instance;
    private static boolean looked;

    private final Object fastOption;
    private final Object overdraw;
    private final Method trueValue;
    private final Method apiValue;
    private final Method apiUser;
    private final Method setApi;
    private final Method nearClip;
    private boolean overriding;
    private Vec3 last;
    private double speed;
    private float clip = Float.NaN;

    private DistantHorizonsView() throws ReflectiveOperationException {
        Class<?> culling = Class.forName(CULLING);
        fastOption = culling.getField("reduceOverdrawWithFastMovement").get(null);
        overdraw = culling.getField("overdrawPrevention").get(null);
        Class<?> entry = fastOption.getClass();
        trueValue = entry.getMethod("getTrueValue");
        apiValue = entry.getMethod("getApiValue");
        apiUser = entry.getMethod("getApiUser");
        setApi = entry.getMethod("setApiValueWithoutFiringEvents", Object.class, String.class);
        nearClip = Class.forName(RENDER_UTIL).getMethod("getNearClipPlaneInBlocks");
        if (!(trueValue.invoke(fastOption) instanceof Boolean) || nearClip.getReturnType() != float.class) {
            throw new NoSuchMethodException("unexpected types");
        }
    }

    public static void register() {
        MinecraftForge.EVENT_BUS.addListener(DistantHorizonsView::onTick);
    }

    /** Not before a world is open: its classes must not be loaded before it has set itself up. */
    private static void find() {
        looked = true;
        try {
            instance = new DistantHorizonsView();
        } catch (ReflectiveOperationException | LinkageError | RuntimeException e) {
            SkimView.LOGGER.info("skimview: this version of Distant Horizons is not known; it decides by itself where its terrain begins ({})", e.toString());
        }
    }

    private static void onTick(TickEvent.ClientTickEvent event) {
        if (event.phase != TickEvent.Phase.END) {
            return;
        }
        if (!looked && Minecraft.getInstance().level != null && Minecraft.getInstance().player != null) {
            find();
        }
        DistantHorizonsView v = instance;
        if (v == null) {
            return;
        }
        try {
            v.tick(Minecraft.getInstance());
        } catch (ReflectiveOperationException | LinkageError | RuntimeException e) {
            instance = null;
            SkimView.LOGGER.warn("skimview: telling Distant Horizons where its terrain begins failed; it decides by itself from now on", e);
            try {
                v.release();
            } catch (ReflectiveOperationException | RuntimeException ignored) {
                // then its values stay as they are until the game is closed
            }
        }
    }

    private void tick(Minecraft mc) throws ReflectiveOperationException {
        ClientLevel level = mc.level;
        if (level == null || mc.player == null || !Config.DH_REAL_TERRAIN.get() || !Boolean.TRUE.equals(trueValue.invoke(fastOption))
                || foreign(fastOption) || foreign(overdraw)) {
            last = null;
            speed = 0;
            release();
            return;
        }
        Vec3 camera = mc.gameRenderer.getMainCamera().getPosition();
        double moved = last == null ? 0 : camera.distanceTo(last) * 20;
        last = camera;
        // a teleport is not speed
        speed += ((moved > 1200 ? 0 : moved) - speed) * 0.1;
        if (speed < FAST) {
            release();
            return;
        }
        setApi.invoke(overdraw, null, null);
        setApi.invoke(fastOption, Boolean.FALSE, SkimView.MOD_ID);
        overriding = true;
        float still = (float) nearClip.invoke(null);
        float theirs = still * (float) Math.max(0.2, 1 - speed / 100);
        float want = Mth.clamp(drawn(mc, level, camera, still), theirs, still);
        clip = Float.isNaN(clip) ? theirs : Mth.clamp(want, clip - NEARER, clip + FARTHER);
        int range = mc.options.getEffectiveRenderDistance() * 16;
        // its formula from the share of the view distance to the near clip plane, the other way round
        double aspect = (double) mc.getWindow().getWidth() / Math.max(1, mc.getWindow().getHeight());
        double tan = Math.tan(Math.toRadians(35));
        float share = (float) (clip * Math.sqrt(1 + tan * tan * (aspect * aspect + 1)) / range);
        setApi.invoke(overdraw, Mth.clamp(share, 0.05F, 1.0F), SkimView.MOD_ID);
    }

    /** How far from the camera the nearest ground is that is not drawn yet; the limit if there is none so near. */
    private static float drawn(Minecraft mc, ClientLevel level, Vec3 camera, float limit) {
        int cx = Mth.floor(camera.x) >> 4;
        int cz = Mth.floor(camera.z) >> 4;
        int radius = Mth.ceil(limit / 16);
        float yaw = mc.gameRenderer.getMainCamera().getYRot() * Mth.DEG_TO_RAD;
        double lookX = -Mth.sin(yaw);
        double lookZ = Mth.cos(yaw);
        double nearest = (double) limit * limit;
        int highest = level.getMinBuildHeight();
        for (int x = cx - radius; x <= cx + radius; x++) {
            for (int z = cz - radius; z <= cz + radius; z++) {
                double dx = Math.max(0, Math.max(x * 16 - camera.x, camera.x - (x * 16 + 16)));
                double dz = Math.max(0, Math.max(z * 16 - camera.z, camera.z - (z * 16 + 16)));
                double d = dx * dx + dz * dz;
                if (d >= (double) limit * limit) {
                    continue;
                }
                ChunkAccess chunk = level.getChunkSource().getChunk(x, z, ChunkStatus.FULL, false);
                if (chunk != null) {
                    int y = chunk.getHeight(Heightmap.Types.WORLD_SURFACE, 8, 8);
                    highest = Math.max(highest, y);
                    // what is out of sight is not drawn at all
                    double ahead = (x * 16 + 8 - camera.x) * lookX + (z * 16 + 8 - camera.z) * lookZ;
                    if (d >= nearest || ahead * ahead < 0.25 * d || ahead <= 0
                            || mc.levelRenderer.isChunkCompiled(new BlockPos(x * 16 + 8, Math.max(level.getMinBuildHeight(), y), z * 16 + 8))) {
                        continue;
                    }
                }
                nearest = Math.min(nearest, d);
            }
        }
        // what is missing is at most as high as what is there
        double above = Math.max(0, camera.y - highest - 8);
        return (float) Math.sqrt(nearest + above * above);
    }

    private void release() throws ReflectiveOperationException {
        if (overriding) {
            overriding = false;
            clip = Float.NaN;
            for (Object option : new Object[] {fastOption, overdraw}) {
                if (!foreign(option)) {
                    setApi.invoke(option, null, null);
                }
            }
        }
    }

    /** Whether another mod has overridden this option. */
    private boolean foreign(Object option) throws ReflectiveOperationException {
        return apiValue.invoke(option) != null && !SkimView.MOD_ID.equals(apiUser.invoke(option));
    }
}
