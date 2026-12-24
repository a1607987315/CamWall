package com.nolan.camwall;

import java.io.UnsupportedEncodingException;
import java.util.ArrayList;
import java.util.List;

/**
 * Minimal QR Code encoder (byte mode, error-correction level M,
 * versions 1-6, fixed mask pattern 0), written from the QR
 * specification for CamWall so no third-party library is needed.
 * Capacity is 106 bytes at version 6-M, plenty for a LAN config URL.
 * Any single mask pattern yields a valid, scannable code; choosing a
 * fixed mask only skips the (optional) penalty-score optimisation.
 */
final class QrCode {
    final int size;
    private final boolean[][] modules; // [y][x], true = dark

    // version: {total codewords, EC codewords per block, block count,
    //           remainder bits}
    private static final int[][] TABLE = {
        {26, 10, 1, 0},    // V1-M, data 16 cw
        {44, 16, 1, 7},    // V2-M, data 28 cw
        {70, 26, 1, 7},    // V3-M, data 44 cw
        {100, 18, 2, 7},   // V4-M, data 64 cw
        {134, 24, 2, 7},   // V5-M, data 86 cw
        {172, 16, 4, 7},   // V6-M, data 108 cw
    };
    private static final int[][] ALIGN = {
        {}, {6, 18}, {6, 22}, {6, 26}, {6, 30}, {6, 34}
    };

    private QrCode(boolean[][] modules) {
        this.modules = modules;
        this.size = modules.length;
    }

    boolean get(int x, int y) { return modules[y][x]; }

    static QrCode encode(String text) {
        byte[] data;
        try { data = text.getBytes("UTF-8"); }
        catch (UnsupportedEncodingException e) { data = text.getBytes(); }
        int version = -1, dataCw = 0;
        for (int v = 1; v <= 6; v++) {
            int dcw = TABLE[v - 1][0] - TABLE[v - 1][1] * TABLE[v - 1][2];
            if (data.length <= dcw - 2) { version = v; dataCw = dcw; break; }
        }
        if (version < 0) throw new IllegalArgumentException("text too long for QR V6-M");

        // Bit stream: mode 0100 (byte), 8-bit length, data, terminator, pads.
        List<Boolean> bits = new ArrayList<Boolean>();
        appendBits(bits, 0x4, 4);
        appendBits(bits, data.length, 8);
        for (byte b : data) appendBits(bits, b & 0xFF, 8);
        int capBits = dataCw * 8;
        appendBits(bits, 0, Math.min(4, capBits - bits.size()));
        while (bits.size() % 8 != 0) bits.add(Boolean.FALSE);
        for (int pad = 0xEC; bits.size() < capBits; pad ^= 0xEC ^ 0x11) {
            appendBits(bits, pad, 8);
        }
        byte[] dataBytes = new byte[dataCw];
        for (int i = 0; i < bits.size(); i++) {
            if (bits.get(i)) dataBytes[i >>> 3] |= (byte) (1 << (7 - (i & 7)));
        }

        // Split into equal blocks, compute ECC, interleave.
        int ecPerBlock = TABLE[version - 1][1];
        int numBlocks = TABLE[version - 1][2];
        int perBlock = dataCw / numBlocks;
        byte[][] blocks = new byte[numBlocks][];
        byte[][] eccs = new byte[numBlocks][];
        for (int i = 0; i < numBlocks; i++) {
            blocks[i] = new byte[perBlock];
            System.arraycopy(dataBytes, i * perBlock, blocks[i], 0, perBlock);
            eccs[i] = reedSolomon(blocks[i], ecPerBlock);
        }
        List<Boolean> all = new ArrayList<Boolean>();
        for (int i = 0; i < perBlock; i++)
            for (int b = 0; b < numBlocks; b++) appendBits(all, blocks[b][i] & 0xFF, 8);
        for (int i = 0; i < ecPerBlock; i++)
            for (int b = 0; b < numBlocks; b++) appendBits(all, eccs[b][i] & 0xFF, 8);
        appendBits(all, 0, TABLE[version - 1][3]); // remainder bits

        int size = version * 4 + 17;
        boolean[][] mod = new boolean[size][size];
        boolean[][] fn = new boolean[size][size];
        drawFunctionPatterns(mod, fn, version);
        drawCodewords(mod, fn, all);
        drawFormatBits(mod, fn, 0); // mask pattern 0
        return new QrCode(mod);
    }

    private static void appendBits(List<Boolean> bits, int value, int len) {
        for (int i = len - 1; i >= 0; i--) bits.add(((value >>> i) & 1) != 0);
    }

    // ---- Reed-Solomon over GF(256), primitive polynomial 0x11D ----
    private static final int[] GF_EXP = new int[512];
    private static final int[] GF_LOG = new int[256];
    static {
        int x = 1;
        for (int i = 0; i < 255; i++) {
            GF_EXP[i] = x;
            GF_LOG[x] = i;
            x <<= 1;
            if ((x & 0x100) != 0) x ^= 0x11D;
        }
        for (int i = 255; i < 512; i++) GF_EXP[i] = GF_EXP[i - 255];
    }

    private static int gfMul(int a, int b) {
        return (a == 0 || b == 0) ? 0 : GF_EXP[GF_LOG[a] + GF_LOG[b]];
    }

    private static byte[] reedSolomon(byte[] data, int ecLen) {
        // Generator polynomial coefficients (highest degree first, leading 1 dropped).
        int[] gen = new int[ecLen];
        gen[ecLen - 1] = 1;
        int root = 1;
        for (int i = 0; i < ecLen; i++) {
            for (int j = 0; j < gen.length; j++) {
                gen[j] = gfMul(gen[j], root);
                if (j + 1 < gen.length) gen[j] ^= gen[j + 1];
            }
            root = gfMul(root, 0x02);
        }
        int[] rem = new int[ecLen];
        for (byte b : data) {
            int factor = (b & 0xFF) ^ rem[0];
            System.arraycopy(rem, 1, rem, 0, ecLen - 1);
            rem[ecLen - 1] = 0;
            for (int i = 0; i < ecLen; i++) rem[i] ^= gfMul(gen[i], factor);
        }
        byte[] out = new byte[ecLen];
        for (int i = 0; i < ecLen; i++) out[i] = (byte) rem[i];
        return out;
    }

    // ---- Matrix construction ----
    private static void setFn(boolean[][] mod, boolean[][] fn, int x, int y, boolean dark) {
        if (x >= 0 && x < mod.length && y >= 0 && y < mod.length) {
            mod[y][x] = dark;
            fn[y][x] = true;
        }
    }

    private static void drawFunctionPatterns(boolean[][] mod, boolean[][] fn, int version) {
        int size = mod.length;
        // Timing patterns.
        for (int i = 0; i < size; i++) {
            setFn(mod, fn, 6, i, i % 2 == 0);
            setFn(mod, fn, i, 6, i % 2 == 0);
        }
        // Finder patterns with separators.
        drawFinder(mod, fn, 3, 3);
        drawFinder(mod, fn, size - 4, 3);
        drawFinder(mod, fn, 3, size - 4);
        // Alignment patterns (skip the three overlapping finders).
        int[] centers = ALIGN[version - 1];
        for (int cy : centers) {
            for (int cx : centers) {
                boolean corner = (cx == centers[0] && cy == centers[0])
                        || (cx == centers[centers.length - 1] && cy == centers[0])
                        || (cx == centers[0] && cy == centers[centers.length - 1]);
                if (centers.length > 1 && corner) continue;
                for (int dy = -2; dy <= 2; dy++) {
                    for (int dx = -2; dx <= 2; dx++) {
                        int d = Math.max(Math.abs(dx), Math.abs(dy));
                        setFn(mod, fn, cx + dx, cy + dy, d != 1);
                    }
                }
            }
        }
        // Reserve format-information areas (filled by drawFormatBits).
        for (int i = 0; i <= 5; i++) { setFn(mod, fn, 8, i, false); setFn(mod, fn, i, 8, false); }
        setFn(mod, fn, 8, 7, false);
        setFn(mod, fn, 8, 8, false);
        setFn(mod, fn, 7, 8, false);
        for (int i = 0; i < 8; i++) setFn(mod, fn, size - 1 - i, 8, false);
        for (int i = 0; i < 7; i++) setFn(mod, fn, 8, size - 1 - i, false);
        setFn(mod, fn, 8, size - 8, true); // dark module
    }

    private static void drawFinder(boolean[][] mod, boolean[][] fn, int cx, int cy) {
        for (int dy = -4; dy <= 4; dy++) {
            for (int dx = -4; dx <= 4; dx++) {
                int d = Math.max(Math.abs(dx), Math.abs(dy));
                setFn(mod, fn, cx + dx, cy + dy, d != 2 && d != 4);
            }
        }
    }

    private static void drawCodewords(boolean[][] mod, boolean[][] fn, List<Boolean> bits) {
        int size = mod.length;
        int i = 0;
        // Zigzag in 2-column strips from the bottom right, skipping column 6.
        for (int right = size - 1; right >= 1; right -= 2) {
            if (right == 6) right = 5;
            for (int vert = 0; vert < size; vert++) {
                for (int j = 0; j < 2; j++) {
                    int x = right - j;
                    boolean upward = ((right + 1) & 2) == 0;
                    int y = upward ? size - 1 - vert : vert;
                    if (!fn[y][x]) {
                        boolean bit = i < bits.size() && bits.get(i);
                        if ((x + y) % 2 == 0) bit = !bit; // mask pattern 0
                        mod[y][x] = bit;
                        i++;
                    }
                }
            }
        }
    }

    private static void drawFormatBits(boolean[][] mod, boolean[][] fn, int mask) {
        int size = mod.length;
        int data = (0 << 3) | mask; // EC level M indicator = 00
        int rem = data;
        for (int i = 0; i < 10; i++) rem = (rem << 1) ^ ((rem >>> 9) * 0x537);
        int bits = ((data << 10) | rem) ^ 0x5412;
        for (int i = 0; i <= 5; i++) setFn(mod, fn, 8, i, getBit(bits, i));
        setFn(mod, fn, 8, 7, getBit(bits, 6));
        setFn(mod, fn, 8, 8, getBit(bits, 7));
        setFn(mod, fn, 7, 8, getBit(bits, 8));
        for (int i = 9; i < 15; i++) setFn(mod, fn, 14 - i, 8, getBit(bits, i));
        for (int i = 0; i < 8; i++) setFn(mod, fn, size - 1 - i, 8, getBit(bits, i));
        for (int i = 8; i < 15; i++) setFn(mod, fn, 8, size - 15 + i, getBit(bits, i));
        setFn(mod, fn, 8, size - 8, true); // dark module
    }

    private static boolean getBit(int x, int i) { return ((x >>> i) & 1) != 0; }
}
