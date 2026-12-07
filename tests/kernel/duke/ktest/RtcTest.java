package duke.ktest;

import static duke.ktest.Assert.assertTrue;

import duke.kernel.time.Rtc;

final class RtcTest {

    static void testYearIsAtLeast2026() {
        int year = Rtc.year();
        assertTrue(year >= 2026, "RTC year " + year);
    }
}