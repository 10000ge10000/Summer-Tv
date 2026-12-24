package com.github.tvbox.osc.util;

import org.junit.Test;
import static org.junit.Assert.*;

public class BufferWindowTest {
    private final BufferWindow b = new BufferWindow();

    @Test public void oneLongStallOnlyOnce() {
        b.start(0);
        assertFalse(b.check(7999));
        b.start(7000);
        assertTrue(b.check(8000));
        assertFalse(b.check(9000));
    }

    @Test public void threeShortStalls() {
        b.start(0); b.end(2000);
        b.start(9000); b.end(11000);
        b.start(20000);
        assertFalse(b.check(21999));
        assertTrue(b.check(22000));
        assertFalse(b.check(28000));
    }

    @Test public void ignoreShortOrExpiredEventsAndResetOnEpisodeChange() {
        b.start(0); b.end(2000);
        b.start(3000); b.end(4999);
        b.start(5000); b.end(7000);
        b.start(61000);
        assertFalse(b.check(63000));
        b.reset();
        b.start(65000);
        assertFalse(b.check(67000));
    }

    @Test public void refusalCoolsDown() {
        b.start(0); assertTrue(b.check(8000)); b.dismiss(8000); b.end(8200);
        b.start(9000); assertFalse(b.check(17000)); b.end(20000);
        b.start(72000); assertTrue(b.check(80000));
    }
}
