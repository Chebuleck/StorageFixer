package com.omersusin.storagefixer;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

public class DirPolicyTest {

    private static DirPolicy.State data(String stat) {
        return DirPolicy.evaluate("data", stat, 10347, 1078);
    }

    @Test
    public void healthyAndMissing() {
        assertEquals(DirPolicy.State.OK, data("10347 1078 2770"));
        assertEquals(DirPolicy.State.MISSING, data(null));
        assertEquals(DirPolicy.State.OK,
            DirPolicy.evaluate("media", "10347 1023 2775", 10347, 1023));
    }

    @Test
    public void brokenOwnerGroupOrMode() {
        assertEquals(DirPolicy.State.BROKEN, data("1023 1078 2770"));
        assertEquals(DirPolicy.State.BROKEN, data("10347 10347 777")); // left by the old fixer
        assertEquals(DirPolicy.State.BROKEN, data("10347 1078 2700"));
        assertEquals(DirPolicy.State.BROKEN, data("10347 1078 2777"));
    }

    @Test
    public void garbageIsNeverRepaired() {
        assertEquals(DirPolicy.State.UNKNOWN, data("stat: permission denied"));
        assertEquals(DirPolicy.State.UNKNOWN, data(""));
    }

    @Test
    public void packageNames() {
        assertTrue(DirPolicy.isValidPackage("org.telegram.messenger"));
        assertFalse(DirPolicy.isValidPackage("a.b'; reboot; '"));
        assertFalse(DirPolicy.isValidPackage("../data"));
        assertFalse(DirPolicy.isValidPackage(""));
    }
}
