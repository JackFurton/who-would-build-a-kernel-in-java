package duke.kernel;

import duke.boot.Limine;
import duke.rt.Magic;

/**
 * Text on Limine's framebuffer: 8x16 Spleen glyphs, light gray on black, scrolling by moving the
 * pixels up a row. Assumes 32 bits per pixel, which is what UEFI GOP hands out in practice.
 */
public final class FramebufferConsole {

    public static final int FOREGROUND = 0x00C8C8C8;

    private static long base;
    private static long pitch;
    private static long cursorAddress;
    private static int cursorRow;
    private static int cursorColumn;
    private static int columns;
    private static int rows;
    private static int column;
    private static int row;
    private static boolean cursorDrawn;
    // Mirror of what's drawn on screen so scrolling and cursor updates never read from VRAM.
    private static byte[] cells;

    private FramebufferConsole() {
    }

    public static boolean init() {
        if (Limine.framebufferAddress() == 0 || Limine.framebufferBitsPerPixel() != 32) {
            return false;
        }
        pitch = Limine.framebufferPitch();
        columns = (int) (Limine.framebufferWidth() / Font.WIDTH);
        rows = (int) (Limine.framebufferHeight() / Font.HEIGHT);
        base = Limine.framebufferAddress();
        cells = new byte[rows * columns];
        clear();
        return true;
    }

    public static int columns() {
        return columns;
    }

    public static int rows() {
        return rows;
    }

    public static void clear() {
        if (base == 0) {
            return;
        }
        for (int i = 0; i < cells.length; i++) {
            cells[i] = 0;
        }
        Magic.fillMemory(base, 0, rows * Font.HEIGHT * pitch);
        column = 0;
        row = 0;
        cursorDrawn = false;
        drawCursor();
    }

    public static void write(int c) {
        if (base == 0) {
            return;
        }
        eraseCursor();
        put(c);
        drawCursor();
    }

    public static void write(String s, boolean trailingNewline) {
        if (base == 0) {
            return;
        }
        eraseCursor();
        for (int i = 0; i < s.length(); i++) {
            put(s.charAt(i));
        }
        if (trailingNewline) {
            put('\n');
        }
        drawCursor();
    }

    private static void put(int c) {
        switch (c) {
            case '\n' -> newline();
            case '\r' -> column = 0;
            case '\b' -> {
                if (column > 0) {
                    column--;
                }
            }
            case '\t' -> {
                for (int spaces = 8 - (column & 7); spaces > 0; spaces--) {
                    if (++column >= columns) {
                        newline();
                    }
                }
            }
            default -> {
                int code = c & 0xFF;
                byte stored = code == ' ' ? 0 : (byte) code;
                int index = row * columns + column;
                if (cells[index] != stored) {
                    cells[index] = stored;
                    draw(stored & 0xFF, column, row);
                }
                if (++column >= columns) {
                    newline();
                }
            }
        }
    }

    private static void drawCursor() {
        cursorRow = row;
        cursorColumn = column;
        cursorAddress = base + (long) row * Font.HEIGHT * pitch + (long) column * Font.WIDTH * 4
                + (long) (Font.HEIGHT - 1) * pitch;
        for (int x = 0; x < Font.WIDTH; x++) {
            Magic.pokeInt(cursorAddress + 4L * x, FOREGROUND);
        }
        cursorDrawn = true;
    }

    private static void eraseCursor() {
        if (!cursorDrawn) {
            return;
        }
        int c = cells[cursorRow * columns + cursorColumn] & 0xFF;
        int bits = Font.GLYPHS.charAt(c * Font.HEIGHT + (Font.HEIGHT - 1));
        for (int x = 0; x < Font.WIDTH; x++) {
            Magic.pokeInt(cursorAddress + 4L * x, (bits & (0x80 >> x)) != 0 ? FOREGROUND : 0);
        }
        cursorDrawn = false;
    }

    private static void newline() {
        column = 0;
        if (++row == rows) {
            for (int y = 0; y < rows; y++) {
                int rowStart = y * columns;
                boolean last = y == rows - 1;
                for (int x = 0; x < columns; x++) {
                    byte next = last ? 0 : cells[rowStart + columns + x];
                    if (cells[rowStart + x] != next) {
                        cells[rowStart + x] = next;
                        draw(next & 0xFF, x, y);
                    }
                }
            }
            row = rows - 1;
        }
    }

    private static void draw(int c, int x, int y) {
        long topLeft = base + (long) y * Font.HEIGHT * pitch + (long) x * Font.WIDTH * 4;
        for (int line = 0; line < Font.HEIGHT; line++) {
            int bits = Font.GLYPHS.charAt(c * Font.HEIGHT + line);
            long pixel = topLeft + line * pitch;
            for (int dx = 0; dx < Font.WIDTH; dx++) {
                Magic.pokeInt(pixel + 4L * dx, (bits & (0x80 >> dx)) != 0 ? FOREGROUND : 0);
            }
        }
    }
}
