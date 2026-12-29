package net.stratrixa.skimview;

/** Why a packet could not be built from disk data. */
public enum BuildReason {
    OK,
    DATA_VERSION,
    POS_MISMATCH,
    STATUS_NOT_FULL,
    LIGHT_OFF,
    SECTION_CODEC,
    BAD_LIGHT,
    HEIGHTMAP_MISSING,
    NO_DATA,
    ERROR,
    /** Built from the preview terrain; only for packets that were made. */
    PREVIEW,
    /** The preview of a chunk that was sent already, made again with a structure found since. */
    PREVIEW_AGAIN,
    /** The preview request was withdrawn (the chunk left the view or the real one came). */
    CANCELLED
}
