package com.neurobridge.mcp;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

class MenuExchangeTest {
    private final MenuExchange exchange = new MenuExchange();
    private final Object menu = new Object();
    private final Object screen = new Object();

    private void begin(boolean managed) {
        assertTrue(exchange.use(11, 100, 4, managed));
        assertTrue(exchange.valid(101, 4, null, null));
    }

    private void bind(boolean managed) {
        begin(managed);
        exchange.open(menu, screen, true);
        exchange.content(menu, screen, true);
        exchange.acknowledge(10);
        assertFalse(exchange.ready());
        exchange.acknowledge(11);
        assertTrue(exchange.ready());
        assertFalse(exchange.confirmed()); // Integrated server check may still be pending.
        exchange.confirm();
    }

    @Test void delayedFullSyncNeedsTheNewScreenAndTheCorrespondingAck() {
        begin(true);
        assertTrue(exchange.valid(118, 4, null, null));
        exchange.open(menu, screen, true);
        assertTrue(exchange.valid(130, 4, menu, screen));
        assertFalse(exchange.ready());
        exchange.content(menu, screen, true);
        assertFalse(exchange.ready());
        exchange.acknowledge(15);
        assertTrue(exchange.ready());
        exchange.confirm();
        assertTrue(exchange.valid(200, 4, menu, screen));
    }

    @Test void lateOpenCannotBeReassignedToTheNextUse() {
        begin(true);
        assertFalse(exchange.valid(140, 4, null, null));
        assertTrue(exchange.busy());
        assertFalse(exchange.use(12, 141, 4, false));
        exchange.open(menu, screen, true);
        exchange.content(menu, screen, true);
        exchange.acknowledge(11);
        assertTrue(exchange.busy());
        exchange.acknowledge(12);
        assertFalse(exchange.ready());
        assertTrue(exchange.use(13, 144, 5, false));
    }

    @Test void distinguishBlockedChestFromAnIncompleteOrReplacedMenu() {
        begin(true);
        assertFalse(exchange.acknowledge(10));
        assertTrue(exchange.acknowledge(11));
        assertFalse(exchange.busy());
        begin(true);
        exchange.open(menu, screen, true);
        assertFalse(exchange.acknowledge(11));
        assertFalse(exchange.ready());
        begin(true);
        exchange.discard();
        assertFalse(exchange.acknowledge(11));
    }

    @Test void interveningInputInvalidatesEvenAMatchingResponse() {
        begin(false);
        exchange.open(menu, screen, true);
        assertFalse(exchange.valid(102, 5, menu, screen));
        exchange.content(menu, screen, true);
        exchange.acknowledge(11);
        assertFalse(exchange.ready());
    }

    @Test void overlappingClicksDisqualifyBothTargets() {
        begin(true);
        assertFalse(exchange.use(12, 102, 5, false));
        exchange.open(menu, screen, true);
        exchange.content(menu, screen, true);
        exchange.acknowledge(12);
        assertFalse(exchange.ready());
        assertFalse(exchange.confirmed());
    }

    @Test void cancelledOrReplacedMenuCannotBindOnAnotherSync() {
        begin(true);
        exchange.open(menu, screen, true);
        exchange.discard();
        exchange.content(menu, screen, true);
        exchange.acknowledge(11);
        assertFalse(exchange.ready());
        bind(true);
        exchange.open(new Object(), new Object(), true);
        assertFalse(exchange.confirmed());
        assertFalse(exchange.valid(103, 4, menu, screen));
    }

    @Test void wrongOrderTypeOrSizeIsTerminal() {
        begin(true);
        exchange.content(menu, screen, true);
        exchange.open(menu, screen, true);
        exchange.acknowledge(11);
        assertFalse(exchange.ready());
        begin(true);
        exchange.acknowledge(11);
        exchange.open(menu, screen, true);
        exchange.content(menu, screen, true);
        assertFalse(exchange.ready());
        begin(true);
        exchange.open(menu, screen, false);
        exchange.content(menu, screen, true);
        exchange.acknowledge(11);
        assertFalse(exchange.ready());
        begin(true);
        exchange.open(menu, screen, true);
        exchange.content(menu, screen, false);
        exchange.acknowledge(11);
        assertFalse(exchange.ready());
    }

    @Test void manualInspectionContinuesAcrossClicksOnlyOnTheBoundScreen() {
        bind(false);
        assertTrue(exchange.valid(200, 7, menu, screen));
        exchange.content(menu, screen, true);
        assertTrue(exchange.confirmed());
        assertFalse(exchange.valid(201, 7, menu, new Object()));
        assertFalse(exchange.confirmed());
    }

    @Test void revalidateEverySplitClickAndCleanup() {
        bind(true);
        assertTrue(exchange.valid(103, 4, menu, screen));
        assertFalse(exchange.valid(104, 5, menu, screen));
        assertFalse(exchange.confirmed());
        bind(true);
        assertFalse(exchange.valid(104, 4, new Object(), screen));
        assertFalse(exchange.confirmed());
    }

    @Test void rejectHalfOfADoubleChestAndNonstandardLayouts() {
        assertTrue(MenuExchange.chestShape(6, 90, true));
        assertTrue(MenuExchange.chestShape(3, 63, false));
        assertFalse(MenuExchange.chestShape(3, 63, true));
        assertFalse(MenuExchange.chestShape(6, 90, false));
        assertFalse(MenuExchange.chestShape(6, 89, true));
    }
}
