package com.btremote.tv;

import java.nio.charset.StandardCharsets;

/** Just enough QR code for our link: version 3 (29x29), error correction L, up to 53 bytes, mask 0. */
final class Qr {
    static final int SIZE = 29;
    private static final int DATA = 55, EC = 15;

    private final boolean[][] dark = new boolean[SIZE][SIZE], fixed = new boolean[SIZE][SIZE]; // [y][x]

    static boolean[][] encode(String text) { return new Qr(text.getBytes(StandardCharsets.ISO_8859_1)).dark; }

    private Qr(byte[] text) {
        if (text.length > 53) throw new IllegalArgumentException("too long");
        finder(0, 0);
        finder(SIZE - 7, 0);
        finder(0, SIZE - 7);
        for (int y = -2; y <= 2; y++) // alignment pattern
            for (int x = -2; x <= 2; x++) set(22 + x, 22 + y, Math.max(Math.abs(x), Math.abs(y)) != 1);
        for (int i = 8; i < SIZE - 8; i++) { // timing
            set(i, 6, i % 2 == 0);
            set(6, i, i % 2 == 0);
        }
        format();
        place(codewords(text));
    }

    private void set(int x, int y, boolean on) {
        dark[y][x] = on;
        fixed[y][x] = true;
    }

    /** 7x7 finder pattern with its light border. */
    private void finder(int left, int top) {
        for (int y = -1; y <= 7; y++)
            for (int x = -1; x <= 7; x++) {
                int px = left + x, py = top + y;
                if (px < 0 || py < 0 || px >= SIZE || py >= SIZE) continue;
                int ring = Math.max(Math.abs(x - 3), Math.abs(y - 3));
                set(px, py, ring != 2 && ring != 4);
            }
    }

    private void format() {
        int bits = 0x77C4; // level L, mask 0, with its error correction
        for (int i = 0; i < 15; i++) {
            boolean on = (bits >> i & 1) != 0;
            if (i < 6) set(8, i, on);
            else if (i < 8) set(8, i + 1, on);
            else if (i == 8) set(7, 8, on);
            else set(14 - i, 8, on);
            if (i < 8) set(SIZE - 1 - i, 8, on);
            else set(8, SIZE - 15 + i, on);
        }
        set(8, SIZE - 8, true);
    }

    private static int[] codewords(byte[] text) {
        int[] out = new int[DATA + EC];
        // 4 bits "byte mode", 8 bits length, then the text: everything is shifted by half a byte.
        out[0] = 0x40 | text.length >> 4;
        out[1] = (text.length & 15) << 4;
        for (int i = 0; i < text.length; i++) {
            out[i + 1] |= (text[i] & 0xFF) >> 4;
            out[i + 2] = (text[i] & 15) << 4;
        }
        for (int i = text.length + 2, pad = 0xEC; i < DATA; i++, pad ^= 0xEC ^ 0x11) out[i] = pad;

        int[] generator = new int[EC]; // Reed-Solomon
        generator[EC - 1] = 1;
        for (int i = 0, root = 1; i < EC; i++, root = multiply(root, 2))
            for (int j = 0; j < EC; j++)
                generator[j] = multiply(generator[j], root) ^ (j + 1 < EC ? generator[j + 1] : 0);
        int[] rest = new int[EC];
        for (int i = 0; i < DATA; i++) {
            int factor = out[i] ^ rest[0];
            System.arraycopy(rest, 1, rest, 0, EC - 1);
            rest[EC - 1] = 0;
            for (int j = 0; j < EC; j++) rest[j] ^= multiply(generator[j], factor);
        }
        System.arraycopy(rest, 0, out, DATA, EC);
        return out;
    }

    private static int multiply(int a, int b) {
        int r = 0;
        for (int i = 7; i >= 0; i--) {
            r = r << 1 ^ (r >> 7) * 0x11D;
            r ^= (b >> i & 1) * a;
        }
        return r;
    }

    /** Fills the free cells in two-column zigzags from the bottom right. */
    private void place(int[] words) {
        int bit = 0;
        for (int right = SIZE - 1; right >= 1; right -= 2) {
            if (right == 6) right = 5;
            boolean up = (right + 1 & 2) == 0;
            for (int i = 0; i < SIZE; i++)
                for (int x = right; x > right - 2; x--) {
                    int y = up ? SIZE - 1 - i : i;
                    if (fixed[y][x]) continue;
                    boolean on = bit < words.length * 8 && (words[bit / 8] >> 7 - bit % 8 & 1) != 0;
                    bit++;
                    dark[y][x] = on ^ (x + y) % 2 == 0;
                }
        }
    }
}
