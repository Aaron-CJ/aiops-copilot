package com.aiops.aiopscopilot.config;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertThrows;

class NetworkExposureGuardTest {

    @Test
    void loopbackWithoutTokenIsAllowed() {
        assertDoesNotThrow(() -> new NetworkExposureGuard("127.0.0.1", "", false).check());
    }

    @Test
    void nonLoopbackWithoutTokenIsRejected() {
        assertThrows(IllegalStateException.class,
                () -> new NetworkExposureGuard("0.0.0.0", "", false).check());
    }

    @Test
    void nonLoopbackWithTokenIsAllowed() {
        assertDoesNotThrow(() -> new NetworkExposureGuard("0.0.0.0", "strong-token", false).check());
    }

    @Test
    void explicitLanDebugOptInIsAllowed() {
        assertDoesNotThrow(() -> new NetworkExposureGuard("0.0.0.0", "", true).check());
    }
}
