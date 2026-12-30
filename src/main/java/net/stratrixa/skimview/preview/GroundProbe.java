package net.stratrixa.skimview.preview;

/** What the search for the slice of a preview asks the noise. */
interface GroundProbe {
    /** The final density at a point. */
    double density(int x, int y, int z);

    int preliminarySurfaceLevel(int x, int z);
}
