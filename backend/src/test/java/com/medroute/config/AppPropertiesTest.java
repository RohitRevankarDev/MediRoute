package com.medroute.config;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class AppPropertiesTest {
    @Test
    void extendedEtaTriggersAtConfiguredTimeOrDistanceThreshold() {
        AppProperties properties = new AppProperties();

        assertTrue(properties.isExtendedEta(900, 1.0));
        assertTrue(properties.isExtendedEta(100, 8.0));
        assertFalse(properties.isExtendedEta(899, 7.99));
    }
}
