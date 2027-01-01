package net.stratrixa.skimview.standin;

import it.unimi.dsi.fastutil.longs.LongList;
import it.unimi.dsi.fastutil.longs.LongSet;
import java.util.Set;
import javax.annotation.Nullable;
import net.minecraft.server.level.ServerLevel;
import net.minecraftforge.fml.ModList;

/**
 * What the stand-ins need to know about a mod that moves ships made of blocks: which chunks are its ship yard, which ones its
 * ships are over, and how its physics engine gets the terrain of a stand-in and lets go of it. On 1.20.1 that is Valkyrien
 * Skies 2 ({@link VsShips}; 1.21.1 has it for Sable). An implementation goes into its own class, which only {@link #find()}
 * touches, so that the ship mod stays optional. Server thread.
 *
 * <p>An engine gets its terrain in one of two ways. One that reads the chunks itself (getChunk) gets stand-ins from the hook:
 * it needs {@link #swapSections}, and if it reads blocks at the rim of the loaded area, those calls belong between
 * {@link StandIns#enterPhysicsRead()} and {@link StandIns#exitPhysicsRead()}. One that is handed the loaded chunks never
 * sees a stand-in by itself: it needs {@link #giveTerrain}.
 *
 * <p>The names here must not be those of a Minecraft method with the same parameters: in the finished jar such a call would be
 * renamed to the SRG name, and this interface not.
 */
interface ShipSupport {
    /** The support for the ship mod that is installed, or null. Once per server start. */
    @Nullable
    static ShipSupport find() {
        if (!ModList.get().isLoaded("valkyrienskies")) {
            return null;
        }
        try {
            return new VsShips();
        } catch (Throwable t) {
            StandIns.logOnce("this version of Valkyrien Skies is not supported: its ships do not collide with stand-in terrain", t);
            return null;
        }
    }

    /** Which mod, for the log. */
    String shipMod();

    /** The chunk holds the blocks of a ship (far away from the terrain): it never gets a stand-in. */
    boolean inPlot(ServerLevel level, int x, int z);

    /**
     * Adds the chunks under every ship that touches a zone of the level ({@link StandIns#zoneIntersects}) to {@code out}: they
     * are told to be entity ticking whatever their real state is, so that the ship and what is on it go on.
     */
    void addShipChunks(ServerLevel level, LongSet out);

    /**
     * The real chunks of {@code keys} have loaded: the terrain sections that went into the physics engine from their
     * stand-ins are taken out or replaced.
     *
     * @param neighboursToo keys whose stand-in was preview terrain: the sections next to them were worked out against it
     * @return the number of sections
     */
    default int swapSections(ServerLevel level, LongList keys, LongSet neighboursToo) {
        return 0;
    }

    /**
     * Once per tick, after the levels have ticked: hands the physics engine the terrain under the ships that it does not get
     * from its own mod ({@link StandIns#shipTerrain}), and takes back what is no longer needed.
     *
     * @param zoneLevels the levels that have a zone
     */
    default void giveTerrain(Set<ServerLevel> zoneLevels) {}

    /** The stand-in of the chunk is wanted by {@link #giveTerrain}: its build is not withdrawn. */
    default boolean wantsTerrain(ServerLevel level, long key) {
        return false;
    }

    /** The level is gone. */
    default void forgetLevel(ServerLevel level) {}

    /** One line for the status command, or null. */
    @Nullable
    default String statusLine() {
        return null;
    }
}
