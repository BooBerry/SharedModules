package com.liskovsoft.sharedutils.cronet;

import org.junit.Before;
import org.junit.Test;

import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

/**
 * A server's name is warmed up on Cronet's engine once in a while, not at each asking: a video's formats fetched ahead and its start
 * a moment later ask for the same one
 */
public class CronetHostWarmUpTest {
    private static final String HOST = "rr1---sn-a.googlevideo.com";

    @Before
    public void setUp() {
        CronetHostWarmUp.resetForTesting();
    }

    @Test
    public void aNameWarmedUpIsntAgainForAWhile() {
        assertTrue(CronetHostWarmUp.isDue(HOST, 1_000));
        assertFalse(CronetHostWarmUp.isDue(HOST, 1_000 + CronetHostWarmUp.AGAIN_MS - 1));
        // Another name is its own
        assertTrue(CronetHostWarmUp.isDue("rr2---sn-b.googlevideo.com", 2_000));
        assertTrue(CronetHostWarmUp.isDue(HOST, 1_000 + CronetHostWarmUp.AGAIN_MS));
    }

    @Test
    public void nothingIsWarmedUpWithNoEngineOrName() {
        // No engine made in a test: never throws
        CronetHostWarmUp.warmUp(HOST);
        CronetHostWarmUp.warmUp(null);
        assertTrue(CronetHostWarmUp.isDue(HOST, 1_000));
    }
}
