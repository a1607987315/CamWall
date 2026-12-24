package com.nolan.camwall;

import java.io.ByteArrayOutputStream;

/**
 * Minimal FLV demux helpers (no Android deps, unit-testable on a JVM).
 * Handles the stream EasyNVR v7.7 serves on /live/{channelId}.flv:
 * script metadata tag, AAC sequence header (0xAF 0x00 + AudioSpecificConfig),
 * AVC sequence header (0x17 0x00 + AVCC), then length-prefixed NALUs.
 * HEVC (codec id 12, HVCC) is parsed the same way for boxes that can decode it.
 */
public final class FlvParser {

    public static final int TAG_AUDIO = 8;
    public static final int TAG_VIDEO = 9;
    public static final int TAG_SCRIPT = 18;

    public static final int CODEC_AVC = 7;
    public static final int CODEC_HEVC = 12;

    private FlvParser() {}

    public static class VideoConfig {
        public int codecId;
        public int nalLengthSize = 4;
        public byte[][] parameterSets; // SPS/PPS (AVC) or VPS/SPS/PPS (HEVC), raw NALUs
        public int width = 0;
        public int height = 0;
    }

    public static class AudioConfig {
        public int soundFormat;      // 10 = AAC
        public byte[] asc;           // AudioSpecificConfig
        public int sampleRate = 44100;
        public int channels = 2;
    }

    /** Parse AVC/HEVC sequence header tag body (starting at frame/codec byte). */
    public static VideoConfig parseVideoConfig(byte[] body) {
        if (body == null || body.length < 6) return null;
        int codecId = body[0] & 0x0f;
        int packetType = body[1] & 0xff;
        if (packetType != 0) return null;
        VideoConfig cfg = new VideoConfig();
        cfg.codecId = codecId;
        if (codecId == CODEC_AVC) {
            // AVCC: version, profile, compat, level, 6 bits reserved + nalLenSize-1,
            // 3 bits reserved + numSPS, SPS..., numPPS, PPS...
            int p = 5; // skip frame/codec, packet type, composition time(3)
            if (body.length < p + 6) return null;
            p += 4;
            cfg.nalLengthSize = (body[p++] & 0x03) + 1;
            int numSps = body[p++] & 0x1f;
            java.util.List<byte[]> sets = new java.util.ArrayList<byte[]>();
            for (int i = 0; i < numSps; i++) {
                byte[] sps = readLenPrefixed(body, p, 2);
                if (sps == null) return null;
                p += 2 + sps.length;
                sets.add(sps);
                int[] wh = parseSpsDimensions(sps);
                if (wh != null) { cfg.width = wh[0]; cfg.height = wh[1]; }
            }
            if (p >= body.length) return null;
            int numPps = body[p++] & 0xff;
            for (int i = 0; i < numPps; i++) {
                byte[] pps = readLenPrefixed(body, p, 2);
                if (pps == null) return null;
                p += 2 + pps.length;
                sets.add(pps);
            }
            cfg.parameterSets = sets.toArray(new byte[sets.size()][]);
            return cfg;
        }
        if (codecId == CODEC_HEVC) {
            // HVCC: 21 bytes fixed, byte21 low2 = nalLenSize-1, byte22 = numArrays,
            // each array: type(1), count(2), then len(2)+NALU entries.
            int p = 5;
            if (body.length < p + 23) return null;
            cfg.nalLengthSize = (body[p + 21] & 0x03) + 1;
            int numArrays = body[p + 22] & 0xff;
            p += 23;
            java.util.List<byte[]> sets = new java.util.ArrayList<byte[]>();
            for (int a = 0; a < numArrays; a++) {
                if (p + 3 > body.length) break;
                p++; // array header (completeness + NAL type)
                int count = ((body[p] & 0xff) << 8) | (body[p + 1] & 0xff);
                p += 2;
                for (int i = 0; i < count; i++) {
                    byte[] nalu = readLenPrefixed(body, p, 2);
                    if (nalu == null) return null;
                    p += 2 + nalu.length;
                    sets.add(nalu);
                }
            }
            cfg.parameterSets = sets.toArray(new byte[sets.size()][]);
            return cfg;
        }
        return null;
    }

    private static byte[] readLenPrefixed(byte[] body, int off, int lenBytes) {
        if (off + lenBytes > body.length) return null;
        int len = 0;
        for (int i = 0; i < lenBytes; i++) len = (len << 8) | (body[off + i] & 0xff);
        if (len < 0 || off + lenBytes + len > body.length) return null;
        byte[] out = new byte[len];
        System.arraycopy(body, off + lenBytes, out, 0, len);
        return out;
    }

    /**
     * Convert an AVC/HEVC video tag body (packet type 1) from length-prefixed
     * NALUs to Annex-B (00 00 00 01 start codes) for MediaCodec.
     * Returns null if the body is not a NALU packet.
     */
    public static byte[] videoToAnnexB(byte[] body, int nalLengthSize) {
        if (body == null || body.length < 5) return null;
        if ((body[1] & 0xff) != 1) return null;
        ByteArrayOutputStream out = new ByteArrayOutputStream(body.length + 16);
        int p = 5;
        while (p + nalLengthSize <= body.length) {
            int len = 0;
            for (int i = 0; i < nalLengthSize; i++) {
                len = (len << 8) | (body[p + i] & 0xff);
            }
            p += nalLengthSize;
            if (len <= 0 || p + len > body.length) break;
            out.write(0); out.write(0); out.write(0); out.write(1);
            out.write(body, p, len);
            p += len;
        }
        return out.size() > 0 ? out.toByteArray() : null;
    }

    /** Annex-B blob of the parameter sets, for csd / prepending to keyframes. */
    public static byte[] parameterSetsAnnexB(VideoConfig cfg) {
        if (cfg == null || cfg.parameterSets == null) return new byte[0];
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        for (byte[] set : cfg.parameterSets) {
            out.write(0); out.write(0); out.write(0); out.write(1);
            out.write(set, 0, set.length);
        }
        return out.toByteArray();
    }

    /** Parse AAC sequence header tag body (0xAF 0x00 + ASC). */
    public static AudioConfig parseAudioConfig(byte[] body) {
        if (body == null || body.length < 4) return null;
        AudioConfig cfg = new AudioConfig();
        cfg.soundFormat = (body[0] >> 4) & 0x0f;
        if (cfg.soundFormat != 10 || (body[1] & 0xff) != 0) return null;
        cfg.asc = new byte[body.length - 2];
        System.arraycopy(body, 2, cfg.asc, 0, cfg.asc.length);
        int[] rates = {96000, 88200, 64000, 48000, 44100, 32000, 24000,
                22050, 16000, 12000, 11025, 8000, 7350};
        int rateIdx = ((cfg.asc[0] & 0x07) << 1) | ((cfg.asc[1] >> 7) & 0x01);
        if (rateIdx < rates.length) cfg.sampleRate = rates[rateIdx];
        int ch = (cfg.asc[1] >> 3) & 0x0f;
        cfg.channels = ch == 7 ? 8 : Math.max(1, ch);
        return cfg;
    }

    public static String codecName(int codecId) {
        switch (codecId) {
            case CODEC_AVC: return "H.264";
            case CODEC_HEVC: return "H.265";
            case 2: return "Sorenson H.263";
            case 4: return "VP6";
            default: return "codec" + codecId;
        }
    }

    public static String audioFormatName(int format) {
        switch (format) {
            case 10: return "AAC";
            case 7: return "G.711A";
            case 8: return "G.711U";
            case 2: return "MP3";
            default: return "audio" + format;
        }
    }

    // ---- minimal H.264 SPS dimension parser ----

    private static class BitReader {
        private final byte[] data;
        private int pos;
        BitReader(byte[] data) { this.data = data; }
        int bit() {
            if (pos >= data.length * 8) return 0;
            int v = (data[pos >> 3] >> (7 - (pos & 7))) & 1;
            pos++;
            return v;
        }
        int bits(int n) {
            int v = 0;
            for (int i = 0; i < n; i++) v = (v << 1) | bit();
            return v;
        }
        int ue() {
            int zeros = 0;
            while (bit() == 0 && zeros < 32) zeros++;
            return (1 << zeros) - 1 + bits(zeros);
        }
        int se() {
            int v = ue();
            return (v % 2 == 0) ? -(v / 2) : (v + 1) / 2;
        }
    }

    /** Returns {width,height} or null. SPS NALU including NAL header byte. */
    public static int[] parseSpsDimensions(byte[] sps) {
        try {
            // Strip emulation prevention bytes.
            ByteArrayOutputStream clean = new ByteArrayOutputStream();
            for (int i = 1; i < sps.length; i++) {
                if (i + 2 < sps.length && sps[i] == 0 && sps[i + 1] == 0
                        && sps[i + 2] == 3) {
                    clean.write(0); clean.write(0);
                    i += 2;
                } else {
                    clean.write(sps[i]);
                }
            }
            BitReader r = new BitReader(clean.toByteArray());
            int profile = r.bits(8);
            r.bits(8); // constraint flags
            r.bits(8); // level
            r.ue();    // sps id
            int chroma = 1;
            if (profile == 100 || profile == 110 || profile == 122
                    || profile == 244 || profile == 44 || profile == 83
                    || profile == 86 || profile == 118 || profile == 128
                    || profile == 138 || profile == 139 || profile == 134
                    || profile == 135) {
                chroma = r.ue();
                if (chroma == 3) r.bit();
                r.ue(); // bit_depth_luma_minus8
                r.ue(); // bit_depth_chroma_minus8
                r.bit(); // qpprime_y_zero_transform_bypass
                if (r.bit() == 1) { // seq_scaling_matrix_present
                    int count = chroma != 3 ? 8 : 12;
                    for (int i = 0; i < count; i++) {
                        if (r.bit() == 1) skipScalingList(r, i < 6 ? 16 : 64);
                    }
                }
            }
            r.ue(); // log2_max_frame_num_minus4
            int pocType = r.ue();
            if (pocType == 0) {
                r.ue();
            } else if (pocType == 1) {
                r.bit(); r.se(); r.se();
                int cycle = r.ue();
                for (int i = 0; i < cycle; i++) r.se();
            }
            r.ue(); // max_num_ref_frames
            r.bit(); // gaps
            int widthMbs = r.ue() + 1;
            int heightMap = r.ue() + 1;
            int frameMbsOnly = r.bit();
            if (frameMbsOnly == 0) r.bit(); // mb_adaptive_frame_field
            r.bit(); // direct_8x8
            int cropLeft = 0, cropRight = 0, cropTop = 0, cropBottom = 0;
            if (r.bit() == 1) {
                cropLeft = r.ue(); cropRight = r.ue();
                cropTop = r.ue(); cropBottom = r.ue();
            }
            int subWidth = chroma == 1 || chroma == 2 ? 2 : 1;
            int subHeight = chroma == 1 ? 2 : 1;
            int cropUnitX = chroma == 0 ? 1 : subWidth;
            int cropUnitY = chroma == 0 ? 2 - frameMbsOnly
                    : subHeight * (2 - frameMbsOnly);
            int width = widthMbs * 16 - (cropLeft + cropRight) * cropUnitX;
            int height = (2 - frameMbsOnly) * heightMap * 16
                    - (cropTop + cropBottom) * cropUnitY;
            if (width <= 0 || height <= 0 || width > 8192 || height > 8192) {
                return null;
            }
            return new int[]{width, height};
        } catch (Exception e) {
            return null;
        }
    }

    private static void skipScalingList(BitReader r, int size) {
        int last = 8, next = 8;
        for (int i = 0; i < size; i++) {
            if (next != 0) {
                int delta = r.se();
                next = (last + delta + 256) % 256;
            }
            last = next == 0 ? last : next;
        }
    }
}
