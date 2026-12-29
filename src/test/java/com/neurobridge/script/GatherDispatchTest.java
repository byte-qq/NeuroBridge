package com.neurobridge.script;

import org.junit.jupiter.api.Test;
import java.util.List;
import java.util.concurrent.*;
import static org.junit.jupiter.api.Assertions.*;

class GatherDispatchTest {
    @Test void workerWaitsForClientQueueInsteadOfReadingAnEmptyBox() throws Exception {
        var queue = new LinkedBlockingQueue<Runnable>();
        var report = new BaritoneBridge.RestoreReport(true,List.of(),List.of());
        var result = CompletableFuture.supplyAsync(() -> BaritoneBridge.awaitRestore(() -> report,queue::add));
        Runnable task = queue.poll(3,TimeUnit.SECONDS);
        assertNotNull(task);
        assertFalse(result.isDone());
        task.run();
        assertSame(report,result.get(3,TimeUnit.SECONDS));
    }

    @Test void queuedCleanupSurvivesInterrupt() {
        var queue = new LinkedBlockingQueue<Runnable>();
        var restored = new java.util.concurrent.atomic.AtomicBoolean();
        Thread.currentThread().interrupt();
        try {
            var result=BaritoneBridge.awaitRestore(() -> {
                restored.set(true);
                return new BaritoneBridge.RestoreReport(true,List.of(),List.of());
            },queue::add);
            assertTrue(Thread.currentThread().isInterrupted());
            assertEquals(List.of("restore_pending"),result.failed());
        } finally {
            Thread.interrupted();
        }
        queue.remove().run();
        assertTrue(restored.get());
    }

    @Test void synchronousConflictIsPreserved() {
        var conflict = new BaritoneBridge.RestoreReport(false,List.of("allowBreak"),List.of());
        assertSame(conflict,BaritoneBridge.awaitRestore(() -> conflict,Runnable::run));
    }

    interface Handle extends Runnable, java.util.function.Supplier<String> {}
    interface UnboundedPeer {
        Handle mineItems(List<?> blocks, net.minecraft.world.item.Item item, int target,
                         java.util.function.BiFunction<?,?,?> pages, java.util.function.Supplier<String> stop);
    }

    @Test void rejectsPeerWithoutDropBounds() {
        UnboundedPeer old = (blocks,item,target,pages,stop) -> null;
        var failure = assertThrows(com.neurobridge.api.ApiFailure.class,()->ItemMine.entry(old));
        assertEquals("item_mine_unavailable",failure.reason());
    }

    @Test void absentOrOldPeerStopsOnlyItemMining() {
        var absent = assertThrows(com.neurobridge.api.ApiFailure.class,
                () -> ItemMine.start(List.of(),null,1,null,()->null));
        assertEquals("item_mine_unavailable",absent.reason());
        for (Object peer : new Object[]{null,new Object()}) {
            var failure = assertThrows(com.neurobridge.api.ApiFailure.class,()->ItemMine.entry(peer));
            assertEquals("item_mine_unavailable",failure.reason());
        }
    }


    @Test void boundedLegacyHandleHasNoPickupMeasurements() {
        var order = new ItemMine(()->"satisfied",()->{},Handle.class);
        assertTrue(order.observations().isEmpty());
        assertEquals("satisfied",order.reason());
    }

    interface ItemsOnly {
        Handle mineItems(List<?> blocks, net.minecraft.world.item.Item item, int target,
                         java.util.function.BiFunction<?,?,?> pages, java.util.function.Predicate<?> bounds,
                         java.util.function.Supplier<String> stop);
    }

    @Test void existingItemPeerIsInsufficientForBlocks() {
        ItemsOnly old=(b,i,t,p,a,s)->null;
        assertNotNull(ItemMine.entry(old));
        assertEquals("block_mine_unavailable",assertThrows(com.neurobridge.api.ApiFailure.class,
                ()->ItemMine.entry(old,true)).reason());
    }
}
