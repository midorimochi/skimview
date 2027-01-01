package net.stratrixa.skimview.preview;

/** What the search for the slice of a preview asks the noise. */
interface GroundProbe {
    /** The final density at a point. */
    double density(int x, int y, int z);

    /**
     * NoiseChunk.preliminarySurfaceLevel. Not under that name: 1.20.1 runs with other names than the source, and in a class that
     * has both this one would be renamed with it.
     */
    int surfaceAt(int x, int z);
}
