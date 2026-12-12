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
