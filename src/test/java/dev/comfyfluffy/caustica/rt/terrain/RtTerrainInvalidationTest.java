package dev.comfyfluffy.caustica.rt.terrain;

import dev.comfyfluffy.caustica.rt.RtContext;
import dev.comfyfluffy.caustica.rt.material.RtMaterialRegistry;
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
        RtTerrainWindow window = field(terrain, "window");
        window.sync((x, z) -> false, 0, 3, 2, 1, 1);
        RtEditBatch edits = field(terrain, "dirtyEventDrain");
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

        // Block centers span sections -2 through 2 along X and stay clear of Y/Z boundaries.
        edits.add(-24, 24, 56, 40, 24, 56);
        terrain.advanceEdits((x, z) -> {
            assertEquals(3, z);
            assertTrue(x >= -2 && x <= 0, "only tracked desired columns need a neighbor probe");
            return x != 0;
        });
        assertFalse(edits.pending());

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
        edits.add(-8, 24, 56, -8, 24, 56);
        terrain.advanceEdits((x, z) -> fail("single edit cannot form a group"));
        assertTrue(queued.isEmpty());
        assertTrue(reextract.contains(loaded));
        assertTrue(missing.contains(enclosed));
    }

    @Test
    void oneEligibleSectionDoesNotWaitForABlockedSibling() throws ReflectiveOperationException {
        RtTerrainWindow window = field(terrain, "window");
        window.sync((x, z) -> false, 0, 0, 1, 0, 0);
        RtEditBatch edits = field(terrain, "dirtyEventDrain");
        long first = sectionKey(0, 0, 0);
        long second = sectionKey(0, 0, 1);
        desired.addAll(LongArrayList.of(first, second));
        empty.addAll(desired);
        edits.add(8, 8, 15, 8, 8, 15);
        terrain.advanceEdits((x, z) -> z == 0);
        Long2LongOpenHashMap queued = field(terrain, "queuedDirtyGroup");
        assertTrue(queued.isEmpty());
        assertTrue(missing.contains(first));
        assertTrue(missing.contains(second));
    }

    @Test
    void groupRemainsOpenUntilTheLastSliceOfAnEdit() throws ReflectiveOperationException {
        RtTerrainWindow window = field(terrain, "window");
        window.sync((x, z) -> false, 0, 0, 32, 0, 0);
        RtEditBatch edits = field(terrain, "dirtyEventDrain");
        long first = sectionKey(-32, 0, -32);
        long last = sectionKey(32, 0, 32);
        desired.addAll(LongArrayList.of(first, last));
        empty.addAll(desired);
        edits.add(-504, 8, -504, 520, 8, 520);
        terrain.advanceEdits((x, z) -> true);
        assertTrue(edits.pending());
        Long2LongOpenHashMap queued = field(terrain, "queuedDirtyGroup");
        long group = queued.get(first);
        assertNotEquals(0L, group);
        assertFalse(queued.containsKey(last));
        terrain.advanceEdits((x, z) -> true);
        assertFalse(edits.pending());
        assertEquals(group, queued.get(first));
        assertEquals(group, queued.get(last));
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

    @Test
    void atomicGroupLargerThanCapTransfersEachPermitBeforePublishingTogether() throws ReflectiveOperationException {
        var keys = LongArrayList.of(sectionKey(0, 0, 0), sectionKey(1, 0, 0), sectionKey(2, 0, 0));
        desired.addAll(keys);
        var ctor = Class.forName(RtTerrain.class.getName() + "$DirtyGroup")
                .getDeclaredConstructor(long.class, int.class, LongArrayList.class);
        ctor.setAccessible(true);
        Long2ObjectOpenHashMap<Object> groups = field(terrain, "dirtyGroups");
        groups.put(17L, ctor.newInstance(17L, keys.size(), keys));
        RtBuildQueue<Object> builds = field(terrain, "builds");
        for (int i = 0; i < keys.size(); i++) {
            enqueueResult(keys.getLong(i), 17L, 1, null);
            assertEquals(0, builds.available(1));
            drainOne();
            assertEquals(1, builds.available(1));
            if (i < keys.size() - 1) assertTrue(empty.isEmpty());
        }
        assertEquals(desired, empty);
        assertTrue(groups.isEmpty());
    }

    @Test
    void replacedKeyCannotOverwriteCurrentTaskOrSkipTheDrainBudget() throws ReflectiveOperationException {
        long key = sectionKey(0, 0, 0);
        desired.add(key);
        var stale = enqueueResult(key, 0, 2, null);
        var invalidate = RtTerrain.class.getDeclaredMethod("invalidateInFlight", long.class);
        invalidate.setAccessible(true);
        invalidate.invoke(terrain, key);
        assertFalse(stale.current());
        var current = enqueueResult(key, 0, 2, null);
        RtBuildQueue<Object> builds = field(terrain, "builds");
        drainOne();
        assertEquals(1, builds.available(2));
        assertTrue(empty.isEmpty());
        assertTrue(current.current());
        drainOne();
        assertEquals(2, builds.available(2));
        assertTrue(empty.contains(key));
    }

    @Test
    void workerFailureReturnsItsPermitBeforePropagation() throws ReflectiveOperationException {
        var failure = new IllegalStateException("simulated worker failure");
        enqueueResult(sectionKey(0, 0, 0), 0, 1, failure);
        var thrown = assertThrows(java.lang.reflect.InvocationTargetException.class, this::drainOne);
        assertSame(failure, thrown.getCause().getCause());
        RtBuildQueue<Object> builds = field(terrain, "builds");
        assertEquals(1, builds.available(1));
    }

    // Air sections exercise the real completion and grouping path without staging a Vulkan BLAS.
    private RtBuildQueue.Ticket enqueueResult(long key, long group, int cap, Throwable failure)
            throws ReflectiveOperationException {
        RtBuildQueue<Object> builds = field(terrain, "builds");
        var ticket = builds.acquire(cap);
        assertNotNull(ticket);
        var taskCtor = Class.forName(RtTerrain.class.getName() + "$SectionTask").getDeclaredConstructors()[0];
        taskCtor.setAccessible(true);
        Object task = taskCtor.newInstance(key, 0, 0, 0, ticket, RtMaterialRegistry.INSTANCE.epoch());
        Long2ObjectOpenHashMap<Object> active = field(terrain, "inFlight");
        active.put(key, task);
        Long2LongOpenHashMap groupByKey = field(terrain, "inFlightDirtyGroup");
        if (group != 0) groupByKey.put(key, group);
        var resultCtor = Class.forName(RtTerrain.class.getName() + "$SectionResult").getDeclaredConstructors()[0];
        resultCtor.setAccessible(true);
        assertTrue(builds.complete(ticket, resultCtor.newInstance(task, null, null, failure)));
        return ticket;
    }

    private void drainOne() throws ReflectiveOperationException {
        var drain = RtTerrain.class.getDeclaredMethod("drainCompletedBuilds",
                RtContext.class, List.class, List.class, int.class);
        drain.setAccessible(true);
        drain.invoke(terrain, null, new ArrayList<>(), new ArrayList<>(), 1);
    }

    @SuppressWarnings("unchecked")
    private static <T> T field(Object owner, String name) throws ReflectiveOperationException {
        var f = owner.getClass().getDeclaredField(name);
        f.setAccessible(true);
        return (T) f.get(owner);
    }
}
