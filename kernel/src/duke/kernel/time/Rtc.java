package duke.kernel.time;

import duke.rt.Magic;

/** Reads the wall clock from the CMOS real-time clock. */
public final class Rtc {

    private static final int INDEX_PORT = 0x70;
    private static final int DATA_PORT = 0x71;
    private static final int STATUS_A = 0x0A;
    private static final int STATUS_B = 0x0B;
    private static final int CENTURY = 0x32;

    private Rtc() {
    }

    public static int year() {
        return read().year;
    }

    public static String dateTime() {
        Snapshot time = read();
        StringBuilder out = new StringBuilder();
        appendTwo(out, time.year / 100);
        appendTwo(out, time.year % 100);
        out.append('-');
        appendTwo(out, time.month);
        out.append('-');
        appendTwo(out, time.day);
        out.append(' ');
        appendTwo(out, time.hour);
        out.append(':');
        appendTwo(out, time.minute);
        out.append(':');
        appendTwo(out, time.second);
        return out.toString();
    }

    private static synchronized Snapshot read() {
        while (true) {
            waitForUpdate();
            Snapshot first = readSnapshot();
            waitForUpdate();
            Snapshot second = readSnapshot();
            if (first.matches(second)) {
                second.decode();
                return second;
            }
        }
    }

    private static void waitForUpdate() {
        while ((readRegister(STATUS_A) & 0x80) != 0) {
        }
    }

    private static Snapshot readSnapshot() {
        return new Snapshot(readRegister(STATUS_B), readRegister(0x00), readRegister(0x02),
                readRegister(0x04), readRegister(0x07), readRegister(0x08), readRegister(0x09),
                readRegister(CENTURY));
    }

    private static int readRegister(int register) {
        Magic.outb(INDEX_PORT, register);
        return Magic.inb(DATA_PORT) & 0xFF;
    }

    private static int decode(int value, boolean binary) {
        return binary ? value : (value & 0x0F) + (value >> 4) * 10;
    }

    private static void appendTwo(StringBuilder out, int value) {
        if (value < 10) {
            out.append('0');
        }
        out.append(value);
    }

    private static final class Snapshot {
        private final int statusB;
        private final int rawSecond;
        private final int rawMinute;
        private final int rawHour;
        private final int rawDay;
        private final int rawMonth;
        private final int rawYear;
        private final int rawCentury;
        private int year;
        private int month;
        private int day;
        private int hour;
        private int minute;
        private int second;

        private Snapshot(int statusB, int second, int minute, int hour, int day, int month, int year, int century) {
            this.statusB = statusB;
            rawSecond = second;
            rawMinute = minute;
            rawHour = hour;
            rawDay = day;
            rawMonth = month;
            rawYear = year;
            rawCentury = century;
        }

        private boolean matches(Snapshot other) {
            return statusB == other.statusB && rawSecond == other.rawSecond && rawMinute == other.rawMinute
                    && rawHour == other.rawHour && rawDay == other.rawDay && rawMonth == other.rawMonth
                    && rawYear == other.rawYear && rawCentury == other.rawCentury;
        }

        private void decode() {
            boolean binary = (statusB & 0x04) != 0;
            boolean twentyFourHour = (statusB & 0x02) != 0;
            second = Rtc.decode(rawSecond, binary);
            minute = Rtc.decode(rawMinute, binary);
            boolean pm = (rawHour & 0x80) != 0;
            hour = Rtc.decode(rawHour & 0x7F, binary);
            if (!twentyFourHour) {
                hour = hour % 12 + (pm ? 12 : 0);
            }
            day = Rtc.decode(rawDay, binary);
            month = Rtc.decode(rawMonth, binary);
            int shortYear = Rtc.decode(rawYear, binary);
            int century = Rtc.decode(rawCentury, binary);
            year = century >= 19 && century <= 99
                    ? century * 100 + shortYear
                    : (shortYear >= 70 ? 1900 : 2000) + shortYear;
        }
    }
}