package com.neurobridge.combat;

import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.assertEquals;

class WeaponChoiceTest {
    @Test
    void choosesHighestDamageAndKeepsCurrentOnTies() {
        assertEquals(2, WeaponChoice.best(new double[]{1, 3, 7, 4}, 0));
        assertEquals(2, WeaponChoice.best(new double[]{1, 7, 7}, 2));
    }
}
