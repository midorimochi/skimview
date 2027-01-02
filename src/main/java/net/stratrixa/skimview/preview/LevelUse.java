package net.stratrixa.skimview.preview;

import java.io.InputStream;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import javax.annotation.Nullable;
import org.objectweb.asm.ClassReader;
import org.objectweb.asm.Opcodes;
import org.objectweb.asm.tree.AbstractInsnNode;
import org.objectweb.asm.tree.ClassNode;
import org.objectweb.asm.tree.MethodInsnNode;
import org.objectweb.asm.tree.MethodNode;

/**
 * Many features of mods ask for the ServerLevel only to get a structure template, the seed or the dimension from it
 * (level.getLevel().getStructureManager()): the trees of Oh The Trees You'll Grow, for one. Those may have it. Anything
 * else (making a mob, reading or changing chunks of the real world) may not. What a caller does with it is read from its
 * class file, once per method: every getLevel() in it must be followed directly by one of the calls below. Classes that pass it
 * on, but are known to do no more than that with it, are named here.
 * The names are those of the running game (SRG), and the Mojang ones for the development environment.
 */
final class LevelUse {
    private static final StackWalker WALKER = StackWalker.getInstance(StackWalker.Option.RETAIN_CLASS_REFERENCE);
    private static final String LEVEL = "()Lnet/minecraft/server/level/ServerLevel;";
    private static final Set<String> GET_LEVEL = Set.of("m_6018_", "getLevel");
    /** Of ServerLevel: getStructureManager, getSeed, dimension, dimensionType, dimensionTypeId, registryAccess, getSeaLevel, height limits. */
    private static final Set<String> READS = Set.of("m_215082_", "getStructureManager", "m_7328_", "getSeed", "m_46472_", "dimension",
            "m_6042_", "dimensionType", "m_220362_", "dimensionTypeId", "m_9598_", "registryAccess", "m_5736_", "getSeaLevel",
            "m_141937_", "getMinBuildHeight", "m_141928_", "getHeight", "m_151558_", "getMaxBuildHeight");
    /** getServer and getChunkSource, if one of {@link #THEN} follows: registryAccess, getStructureManager, getResourceManager; getGenerator, randomState. */
    private static final Set<String> STEPS = Set.of("m_7654_", "getServer", "m_7726_", "getChunkSource");
    private static final Set<String> THEN = Set.of("m_206579_", "registryAccess", "m_236738_", "getStructureManager", "m_177941_", "getResourceManager",
            "m_8481_", "getGenerator", "m_214994_", "randomState");

    /**
     * Dynamic Trees passes the level on next to the region, and asks it for its dimension and for biomes only (old and new
     * package names).
     */
    private static final Set<String> TRUSTED = Set.of(
            "com.ferreusveritas.dynamictrees.util.LevelContext", "com.ferreusveritas.dynamictrees.worldgen.CaveRootedTreeFeature",
            "com.dtteam.dynamictrees.api.worldgen.LevelContext", "com.dtteam.dynamictrees.worldgen.feature.CaveRootedTreeFeature");

    private static final Map<String, Boolean> KNOWN = new ConcurrentHashMap<>();

    private LevelUse() {}

    /** Called by {@link FeatureRegion#getLevel()}: does its caller only read what any thread may read? */
    static boolean onlyReads() {
        return WALKER.walk(s -> s.dropWhile(f -> f.getDeclaringClass() == LevelUse.class || f.getDeclaringClass() == FeatureRegion.class).findFirst())
                .map(f -> KNOWN.computeIfAbsent(f.getClassName() + '.' + f.getMethodName() + f.getDescriptor(),
                        k -> look(f.getDeclaringClass(), f.getMethodName(), f.getDescriptor())))
                .orElse(false);
    }

    private static boolean look(Class<?> c, String name, String desc) {
        if (TRUSTED.contains(c.getName())) {
            return true;
        }
        try (InputStream in = c.getClassLoader().getResourceAsStream(c.getName().replace('.', '/') + ".class")) {
            if (in == null) {
                return false;
            }
            ClassNode node = new ClassNode();
            new ClassReader(in).accept(node, ClassReader.SKIP_DEBUG | ClassReader.SKIP_FRAMES);
            for (MethodNode m : node.methods) {
                if (m.name.equals(name) && m.desc.equals(desc)) {
                    return onlyReads(m);
                }
            }
        } catch (Exception | LinkageError e) {
            // unknown: as if it did more
        }
        return false; // not in the file: added by a mixin
    }

    private static boolean onlyReads(MethodNode m) {
        boolean found = false;
        for (AbstractInsnNode i : m.instructions) {
            if (i instanceof MethodInsnNode get && get.desc.equals(LEVEL) && GET_LEVEL.contains(get.name)) {
                MethodInsnNode use = nextCall(i);
                if (use == null) {
                    return false;
                }
                if (STEPS.contains(use.name) && use.desc.startsWith("()")) {
                    use = nextCall(use);
                    if (use == null || !THEN.contains(use.name)) {
                        return false;
                    }
                } else if (!READS.contains(use.name)) {
                    return false;
                }
                if (!use.desc.startsWith("()")) {
                    return false;
                }
                found = true;
            }
        }
        return found;
    }

    /** The call made directly on what this instruction returned, or null. */
    @Nullable
    private static MethodInsnNode nextCall(AbstractInsnNode i) {
        AbstractInsnNode n = i.getNext();
        while (n != null && (n.getOpcode() < 0 || n.getOpcode() == Opcodes.CHECKCAST)) {
            n = n.getNext();
        }
        return n instanceof MethodInsnNode m ? m : null;
    }
}
