package com.liskovsoft.sharedutils.helpers;

import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;

import static org.junit.Assert.assertEquals;

/**
 * Digits alone may still be out of a long's range (20 or more): the default, as parseInt gives, not a NumberFormatException. A live
 * segment's header parsed with it failed the fetch so (see MediaServiceCore's DashInfoContent, RFH1606Q #28).
 */
@RunWith(RobolectricTestRunner.class)
public class HelpersParseLongTest {
    @Test
    public void digitsOutOfRangeAreTheDefault() {
        assertEquals(-1, Helpers.parseLong("99999999999999999999"));
        assertEquals(7, Helpers.parseLong("99999999999999999999", 7));
        assertEquals(7, Helpers.parseLong("9223372036854775808", 7)); // Long.MAX_VALUE + 1
        assertEquals(7, Helpers.parseLong("-9223372036854775809", 7)); // Long.MIN_VALUE - 1
        assertEquals(7, Helpers.parseLong(new String[] {"1", "99999999999999999999"}, 1, 7));

        // The bounds themselves still parse
        assertEquals(Long.MAX_VALUE, Helpers.parseLong("9223372036854775807", 7));
        assertEquals(Long.MIN_VALUE, Helpers.parseLong("-9223372036854775808", 7));
    }
}
