package dev.comfyfluffy.caustica.rt.terrain;

import it.unimi.dsi.fastutil.longs.Long2LongOpenHashMap;
import it.unimi.dsi.fastutil.longs.Long2ObjectOpenHashMap;
import it.unimi.dsi.fastutil.longs.LongArrayList;
import it.unimi.dsi.fastutil.longs.LongOpenHashSet;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;

import static dev.comfyfluffy.caustica.rt.terrain.RtTerrain.sectionKey;
import static org.junit.jupiter.api.Assertions.*;

final class RtTerrainInvalidationTest {
    private final RtTerrain terrain;
    private final LongOpenHashSet desired;
    private final LongOpenHashSet empty;
    private final RtSectionScheduler.Queue missing;

    RtTerrainInvalidationTest() throws ReflectiveOperationException {
        var ctor = RtTerrain.class.getDeclaredConstructor();
        ctor.setAccessible(true);
        terrain = ctor.newInstance();
        desired = field(terrain, "desired");
        empty = field(terrain, "empty");
        missing = field(terrain, "missing");
    }

    @Test
    void replacingAChunkCanExposeAnEnclosedNeighbor() throws ReflectiveOperationException {
        long neighbor = sectionKey(-1, -2, 0);
        long distant = sectionKey(-2, -2, 0);
        desired.add(neighbor);
        desired.add(distant);
        empty.addAll(desired);
        var replace = RtTerrain.class.getDeclaredMethod("handleChunkReplaced",
                int.class, int.class, int.class, int.class);
        replace.setAccessible(true);
        replace.invoke(terrain, 0, 0, -2, -2);
        assertFalse(empty.contains(neighbor));
        assertTrue(missing.contains(neighbor));
        assertTrue(empty.contains(distant));
        assertFalse(missing.contains(distant));
    }

    @Test
    void unloadingCompletedGroupMemberRequeuesOnlySurvivingSections() throws ReflectiveOperationException {
        long evicted = sectionKey(0, 0, 0);
        long sibling = sectionKey(1, 0, 0);
        long pending = sectionKey(1, 1, 0);
        LongArrayList keys = LongArrayList.of(evicted, sibling, pending);
        desired.addAll(keys);

        var groupType = Class.forName(RtTerrain.class.getName() + "$DirtyGroup");
        var ctor = groupType.getDeclaredConstructor(long.class, int.class, LongArrayList.class);
        ctor.setAccessible(true);
        Object group = ctor.newInstance(7L, 1, keys);
        Long2ObjectOpenHashMap<Object> groups = field(terrain, "dirtyGroups");
        groups.put(7L, group);
        Long2LongOpenHashMap completed = field(terrain, "completedDirtyGroup");
        LongArrayList completedKeys = field(group, "completedKeys");
        LongArrayList emptyKeys = field(group, "emptyKeys");
        for (long key : new long[]{evicted, sibling}) {
            completed.put(key, 7L);
            completedKeys.add(key);
            emptyKeys.add(key);
        }

        var unload = RtTerrain.class.getDeclaredMethod("removeDesiredColumnSections",
                int.class, int.class, int.class, int.class, List.class);
        unload.setAccessible(true);
        unload.invoke(terrain, 0, 0, 0, 0, new ArrayList<>());
        assertTrue(groups.isEmpty());
        assertTrue(completed.isEmpty());
        assertTrue(missing.contains(sibling));
        assertFalse(missing.contains(evicted));

        var reload = RtTerrain.class.getDeclaredMethod("addDesiredColumnSections",
                int.class, int.class, int.class, int.class);
        reload.setAccessible(true);
        reload.invoke(terrain, 0, 0, 0, 0);
        assertTrue(missing.contains(evicted));
        assertFalse(empty.contains(evicted));
    }

    @SuppressWarnings("unchecked")
    private static <T> T field(Object owner, String name) throws ReflectiveOperationException {
        var f = owner.getClass().getDeclaredField(name);
        f.setAccessible(true);
        return (T) f.get(owner);
    }
}
