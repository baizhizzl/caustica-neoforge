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
    void dirtyGroupIncludesOnlyTrackedDesiredSectionsWithReadyNeighbors() throws ReflectiveOperationException {
        long loaded = sectionKey(-2, 1, 3);
        long enclosed = sectionKey(-1, 1, 3);
        long blocked = sectionKey(0, 1, 3);
        long untracked = sectionKey(1, 1, 3);
        long outside = sectionKey(2, 1, 3);
        desired.addAll(LongArrayList.of(loaded, enclosed, blocked, untracked));
        empty.addAll(LongArrayList.of(enclosed, blocked, outside));
        Long2ObjectOpenHashMap<RtSectionTable.SectionGeom> resident = field(terrain, "resident");
        resident.put(loaded, new RtSectionTable.SectionGeom(loaded, null, null, null,
                new int[4], -32, 16, 48, null));

        terrain.handleDirtyEvent((x, z) -> {
            assertEquals(3, z);
            assertTrue(x >= -2 && x <= 0, "only tracked desired columns need a neighbor probe");
            return x != 0;
        }, -2, 1, 3, 2, 1, 3);

        Long2LongOpenHashMap queued = field(terrain, "queuedDirtyGroup");
        RtSectionScheduler.Queue reextract = field(terrain, "reextract");
        assertEquals(2, queued.size());
        assertNotEquals(0L, queued.get(loaded));
        assertEquals(queued.get(loaded), queued.get(enclosed));
        assertTrue(reextract.contains(loaded));
        assertTrue(missing.contains(enclosed));
        assertTrue(missing.contains(blocked));
        assertTrue(missing.contains(untracked));
        assertFalse(missing.contains(outside));

        // A single-section edit supersedes the group but must preserve both queued builds.
        terrain.handleDirtyEvent((x, z) -> fail("single edit cannot form a group"), -1, 1, 3, -1, 1, 3);
        assertTrue(queued.isEmpty());
        assertTrue(reextract.contains(loaded));
        assertTrue(missing.contains(enclosed));
    }

    @Test
    void oneEligibleSectionDoesNotWaitForABlockedSibling() throws ReflectiveOperationException {
        long first = sectionKey(0, 0, 0);
        long second = sectionKey(0, 0, 1);
        desired.addAll(LongArrayList.of(first, second));
        empty.addAll(desired);
        terrain.handleDirtyEvent((x, z) -> z == 0, 0, 0, 0, 0, 0, 1);
        Long2LongOpenHashMap queued = field(terrain, "queuedDirtyGroup");
        assertTrue(queued.isEmpty());
        assertTrue(missing.contains(first));
        assertTrue(missing.contains(second));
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
