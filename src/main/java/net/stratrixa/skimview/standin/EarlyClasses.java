package net.stratrixa.skimview.standin;

/**
 * Classes the server thread uses for the first time when a player takes off. On a busy PC reading one from its jar takes a
 * tenth of a second or more, and all of them together held the server up for 1 to 3 s at the first take-off of a
 * game (measured). So a worker loads them when the world starts.
 */
final class EarlyClasses {
    private static final String LONGS = "it.unimi.dsi.fastutil.longs.";
    private static final String OBJECTS = "it.unimi.dsi.fastutil.objects.";
    private static final String OURS = "net.stratrixa.skimview.";
    private static final String[] NAMES = {
            LONGS + "Long2ObjectLinkedOpenHashMap$MapEntrySet", LONGS + "Long2ObjectLinkedOpenHashMap$FastEntryIterator",
            LONGS + "Long2ObjectLinkedOpenHashMap$MapEntry", LONGS + "Long2ObjectLinkedOpenHashMap$ValueIterator",
            LONGS + "Long2ByteOpenHashMap$MapEntrySet", LONGS + "Long2ByteOpenHashMap$MapEntry", LONGS + "Long2ByteOpenHashMap$EntryIterator",
            LONGS + "Long2ByteOpenHashMap$FastEntryIterator", LONGS + "LongBytePair", LONGS + "Long2LongOpenHashMap$1",
            LONGS + "Long2DoubleOpenHashMap", LONGS + "Long2DoubleOpenHashMap$KeySet", LONGS + "Long2DoubleOpenHashMap$KeyIterator",
            LONGS + "Long2DoubleMap$FastEntrySet", LONGS + "Long2IntMap$Entry", LONGS + "LongArrays", LONGS + "LongSets$EmptySet",
            OBJECTS + "Reference2IntOpenHashMap$KeySet", OBJECTS + "Reference2IntOpenHashMap$KeyIterator",
            OBJECTS + "Reference2ObjectOpenHashMap$MapEntrySet", OBJECTS + "Reference2ObjectOpenHashMap$EntryIterator",
            OBJECTS + "Reference2ObjectOpenHashMap$MapEntry", "net.minecraft.world.level.levelgen.Beardifier",
            "net.minecraft.world.level.levelgen.Beardifier$Rigid", "net.minecraft.world.level.levelgen.SurfaceSystem",
            OURS + "standin.Lifter", OURS + "standin.Deferred", OURS + "standin.StandInChunk", OURS + "standin.StandInContent",
            OURS + "standin.StandInStore$Entry", OURS + "standin.StandInStore$Build", OURS + "standin.StandInStore$Prepare",
            OURS + "standin.StandInStore$Outcome", OURS + "standin.DiskContent", OURS + "standin.DiskContent$Parsed",
            OURS + "preview.PreviewTicket", OURS + "preview.PreviewTicket$Outcome", OURS + "preview.PreviewStore$Rest",
            OURS + "preview.PreviewStore$PacketJob", OURS + "preview.PreviewStructures$Ground", OURS + "preview.PreviewStructures$View",
            OURS + "preview.PreviewStructures$Found", OURS + "preview.PreviewStructures$References"};

    private EarlyClasses() {}

    static void load(BuildPool pool) {
        pool.submit(new BuildPool.Job(BuildPool.CLASS_TEST, Double.NEGATIVE_INFINITY, pool.nextSeq()) {
            @Override
            protected void compute() {
                for (String name : NAMES) {
                    try {
                        Class.forName(name, false, EarlyClasses.class.getClassLoader());
                    } catch (ClassNotFoundException | LinkageError e) {
                        // another version of the library: then it is loaded when it is needed
                    }
                }
            }

            @Override
            protected void onCancelled() {}
        });
    }
}
