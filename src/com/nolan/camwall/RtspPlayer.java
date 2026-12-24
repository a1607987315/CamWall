package com.nolan.camwall;

import android.media.MediaCodec;
import android.media.MediaFormat;
import android.os.Build;
import android.util.Base64;
import android.graphics.SurfaceTexture;
import android.view.Surface;
import android.view.TextureView;

import java.io.BufferedInputStream;
import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.net.URI;
import java.net.URLDecoder;
import java.nio.ByteBuffer;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.List;

/**
 * 3.3: built-in RTSP player. Allwinner Android 7 system MediaPlayer
 * (awplayer/cedarc) renders 15fps RTSP at ~1fps, and VideoView grid
 * cells showed skewed pictures (odd surface width / stride). This
 * player bypasses MediaPlayer entirely: RTSP over TCP interleaved,
 * RTP H.264 depacketize (single NAL / STAP-A / FU-A), MediaCodec to
 * the same TextureView FLV uses. 3.4: TextureView (GPU composition)
 * replaces SurfaceView -- on the H3 box the HWC video overlay plane
 * skewed grid cells diagonally while UI/screenshots stayed normal,
 * and the 3.3 even-aligned setFixedSize did not cure it.
 * No audio (monitor wall defaults muted; FLV path carries audio).
 */
public class RtspPlayer {
    public interface Listener {
        void onFirstFrame(int w, int h);
        void onError(String message);
        void onStats(long bytes, long frames, String codecInfo);
    }

    private final TextureView textureView;
    private final String url;
    private final String decoderMode;
    private final Listener listener;
    private volatile boolean stopped = false;
    private volatile boolean runStopping = false;
    private volatile boolean surfaceGone = false;
    private volatile Thread thread;
    private volatile Socket socket;
    // 3.4: we own the Surface wrapper around the view's
    // SurfaceTexture; release it only after the decode thread (and
    // its codec) has exited.
    private SurfaceTexture surfaceTexture;
    private Surface surface;
    private boolean listenerInstalled = false;
    private boolean surfaceReady = false;
    private boolean started = false;
    private volatile int runGen = 0;
    private final ThreadLocal<Integer> myGen = new ThreadLocal<Integer>();
    private volatile long bytesRead = 0;
    private volatile long framesRendered = 0;
    private volatile long lastByteAt = 0;
    // 3.9: last rendered-frame time for the frame-stall watchdog.
    private volatile long lastFrameAt = 0;
    private volatile String codecInfo = "";
    private static final Object CODEC_LOCK = new Object();

    private final TextureView.SurfaceTextureListener textureListener =
            new TextureView.SurfaceTextureListener() {
        @Override public void onSurfaceTextureAvailable(
                SurfaceTexture st, int w, int h) {
            synchronized (RtspPlayer.this) {
                if (stopped) return;
                if (surfaceTexture == st && surface != null
                        && surface.isValid()) {
                    surfaceReady = true; surfaceGone = false;
                    maybeStartLocked();
                    return;
                }
                if (started && thread != null && thread.isAlive()
                        && surfaceTexture != null) {
                    Thread t = thread;
                    Surface oldS = surface;
                    surface = null;
                    surfaceTexture = null;
                    surfaceReady = false;
                    surfaceGone = true;
                    runStopping = true;
                    runGen++;
                    started = false;
                    if (thread == t) thread = null;
                    closeSocket();
                    t.interrupt();
                    releaseSurfaceAfter(oldS, null, t);
                }
                Surface old = surface;
                surfaceTexture = st;
                surface = new Surface(st);
                surfaceReady = true; surfaceGone = false;
                maybeStartLocked();
                if (old != null) {
                    try { old.release(); } catch (Throwable ignored) {}
                }
            }
        }
        @Override public void onSurfaceTextureSizeChanged(
                SurfaceTexture st, int w, int h) {
            // View resize needs no codec restart (GPU scales texture).
            synchronized (RtspPlayer.this) {
                if (!stopped && surface == null) {
                    onSurfaceTextureAvailable(st, w, h);
                }
            }
        }
        @Override public boolean onSurfaceTextureDestroyed(
                SurfaceTexture st) {
            Thread t;
            Surface s;
            synchronized (RtspPlayer.this) {
                if (st != surfaceTexture) return true; // not ours
                surfaceReady = false; surfaceGone = true;
                s = surface; surface = null; surfaceTexture = null;
                runStopping = true; runGen++; t = thread;
            }
            closeSocket();
            if (t != null) t.interrupt();
            boolean done = joinThread(t, 1500);
            synchronized (RtspPlayer.this) {
                if (thread == t) { thread = null; started = false; }
                if (!stopped) runStopping = false;
            }
            if (done) {
                if (s != null) {
                    try { s.release(); } catch (Throwable ignored) {}
                }
                return true; // view releases the SurfaceTexture
            }
            // Codec thread still exiting: keep texture alive until
            // it is gone, then release texture+wrapper ourselves.
            releaseSurfaceAfter(s, st, t);
            return false;
        }
        @Override public void onSurfaceTextureUpdated(SurfaceTexture st) {}
    };

    public RtspPlayer(TextureView tv, String url, String decoderMode,
                      Listener listener) {
        this.textureView = tv; this.url = url;
        this.decoderMode = decoderMode == null ? "auto" : decoderMode;
        this.listener = listener;
    }

    public long lastByteAt() { return lastByteAt; }
    public long lastFrameAt() { return lastFrameAt; }

    public void start() {
        synchronized (this) { if (stopped) return; }
        textureView.setSurfaceTextureListener(textureListener);
        listenerInstalled = true;
        if (textureView.isAvailable()) {
            SurfaceTexture st = textureView.getSurfaceTexture();
            if (st != null) {
                textureListener.onSurfaceTextureAvailable(st,
                        textureView.getWidth(), textureView.getHeight());
            }
        }
    }

    private void maybeStartLocked() {
        if (started || stopped || !surfaceReady || surface == null) return;
        if (!surface.isValid()) return;
        started = true; runStopping = false;
        final Surface surf = surface;
        final int gen = ++runGen;
        thread = new Thread(new Runnable() {
            @Override public void run() { runLoop(surf, gen); }
        }, "rtsp-player");
        thread.setDaemon(true); thread.start();
    }

    public void stop() {
        Thread t;
        Surface s;
        boolean clearListener;
        synchronized (this) {
            if (stopped && thread == null && surface == null) return;
            stopped = true; runStopping = true;
            surfaceReady = false; surfaceGone = true;
            runGen++; t = thread;
            s = surface; surface = null; surfaceTexture = null;
            clearListener = listenerInstalled;
            listenerInstalled = false;
        }
        if (clearListener) {
            try { textureView.setSurfaceTextureListener(null); }
            catch (Throwable ignored) {}
        }
        closeSocket();
        if (t != null) t.interrupt();
        joinThread(t, 1500);
        synchronized (this) {
            if (thread == t) { thread = null; started = false; }
        }
        releaseSurfaceAfter(s, null, t);
    }

    private void releaseSurfaceAfter(final Surface s,
                                     final SurfaceTexture st,
                                     final Thread t) {
        if (s == null && st == null) return;
        if (t == null || !t.isAlive()) {
            if (s != null) {
                try { s.release(); } catch (Throwable ignored) {}
            }
            if (st != null) {
                try { st.release(); } catch (Throwable ignored) {}
            }
            return;
        }
        Thread cleanup = new Thread(new Runnable() {
            @Override public void run() {
                joinThread(t, 10000);
                if (s != null) {
                    try { s.release(); } catch (Throwable ignored) {}
                }
                if (st != null) {
                    try { st.release(); } catch (Throwable ignored) {}
                }
            }
        }, "rtsp-surface-cleanup");
        cleanup.setDaemon(true);
        cleanup.start();
    }

    private void closeSocket() {
        Socket s = socket;
        if (s != null) try { s.close(); } catch (Throwable ignored) {}
    }
    private boolean joinThread(Thread t, long ms) {
        if (t == null || t == Thread.currentThread()) return true;
        try { t.join(ms); } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        } catch (Throwable ignored) {}
        return !t.isAlive();
    }
    private boolean stopping() {
        Integer g = myGen.get();
        return stopped || runStopping || (g != null && g.intValue() != runGen);
    }
    private void fail(String m) { if (!stopping()) listener.onError(m); }

    // ---------- RTSP ----------
    private static class Resp {
        int code; String head = ""; byte[] body = new byte[0];
        String header(String name) {
            for (String line : head.split("\r\n")) {
                int i = line.indexOf(':');
                if (i > 0 && line.substring(0, i).trim()
                        .equalsIgnoreCase(name)) return line.substring(i + 1).trim();
            }
            return "";
        }
    }

    private void runLoop(Surface surf, int gen) {
        myGen.set(Integer.valueOf(gen));
        MediaCodec codec = null;
        try {
            URI uri = new URI(url);
            String host = uri.getHost();
            int port = uri.getPort() > 0 ? uri.getPort() : 554;
            String path = uri.getRawPath() == null || uri.getRawPath().length() == 0
                    ? "/" : uri.getRawPath();
            if (uri.getRawQuery() != null) path += "?" + uri.getRawQuery();
            String user = "", pass = "";
            if (uri.getRawUserInfo() != null) {
                String ui = URLDecoder.decode(uri.getRawUserInfo(), "UTF-8");
                int c = ui.indexOf(':');
                if (c >= 0) { user = ui.substring(0, c); pass = ui.substring(c + 1); }
                else user = ui;
            }
            String base = "rtsp://" + host + ":" + port + path;
            Socket sock = new Socket();
            socket = sock;
            sock.connect(new InetSocketAddress(host, port), 8000);
            sock.setSoTimeout(15000);
            sock.setTcpNoDelay(true);
            BufferedInputStream in = new BufferedInputStream(
                    sock.getInputStream(), 65536);
            OutputStream out = sock.getOutputStream();
            int[] cseq = {1};
            String auth = "";
            Resp r = request(in, out, cseq, "DESCRIBE", base,
                    "Accept: application/sdp\r\n", auth);
            if (r.code == 401 && user.length() > 0) {
                auth = authHeader(r.header("WWW-Authenticate"),
                        user, pass, "DESCRIBE", base);
                r = request(in, out, cseq, "DESCRIBE", base,
                        "Accept: application/sdp\r\n", auth);
            }
            if (r.code != 200) { fail("RTSP DESCRIBE HTTP " + r.code); return; }
            String sdp = new String(r.body, "UTF-8");
            String control = parseControl(sdp);
            byte[][] spsPps = parseSprop(sdp);
            String trackUrl = control.startsWith("rtsp://") ? control
                    : (control.startsWith("/") ? "rtsp://" + host + ":" + port + control
                    : base + (base.endsWith("/") ? "" : "/") + control);
            String a2 = user.length() > 0 && auth.length() > 0
                    ? authHeader(r.header("WWW-Authenticate"), user, pass,
                            "SETUP", trackUrl) : auth;
            Resp r2 = request(in, out, cseq, "SETUP", trackUrl,
                    "Transport: RTP/AVP/TCP;unicast;interleaved=0-1\r\n", a2);
            if (r2.code != 200) { fail("RTSP SETUP HTTP " + r2.code); return; }
            String session = r2.header("Session");
            int semi = session.indexOf(';');
            if (semi > 0) session = session.substring(0, semi).trim();
            String a3 = user.length() > 0 && auth.length() > 0
                    ? authHeader(r.header("WWW-Authenticate"), user, pass,
                            "PLAY", base) : auth;
            Resp r3 = request(in, out, cseq, "PLAY", base,
                    "Session: " + session + "\r\nRange: npt=0.000-\r\n", a3);
            if (r3.code != 200) { fail("RTSP PLAY HTTP " + r3.code); return; }
            lastByteAt = System.currentTimeMillis();

            byte[] sps = spsPps != null ? spsPps[0] : null;
            byte[] pps = spsPps != null ? spsPps[1] : null;
            int[] wh = sps != null ? parseSpsSize(sps) : null;
            int vw = wh != null ? wh[0] : 960;
            int vh = wh != null ? wh[1] : 540;
            ByteArrayOutputStream au = new ByteArrayOutputStream();
            long curTs = -1; boolean auKey = false; boolean first = false;
            byte[] fuBuf = null; ByteArrayOutputStream fu = null;
            long lastKeep = System.currentTimeMillis();
            long lastStats = 0;
            sock.setSoTimeout(5000);
            while (!stopping()) {
                int b0;
                try { b0 = in.read(); }
                catch (java.net.SocketTimeoutException e) {
                    if (System.currentTimeMillis() - lastByteAt > 20000) {
                        fail("RTSP 20秒无数据"); return;
                    }
                    continue;
                }
                if (b0 < 0) { fail("RTSP 流结束/断开"); return; }
                bytesRead++; lastByteAt = System.currentTimeMillis();
                if (b0 != '$') {
                    // RTSP response to keepalive etc: read line, discard
                    readLineRest(in);
                    continue;
                }
                int chan = in.read();
                int hi = in.read(), lo = in.read();
                if (chan < 0 || hi < 0 || lo < 0) { fail("RTSP 流中断"); return; }
                int len = (hi << 8) | lo;
                byte[] pkt = readFully(in, len);
                if (pkt == null) { fail("RTSP 流中断"); return; }
                bytesRead += len + 3;
                if (chan != 0 || len < 12) continue;
                int cc = pkt[0] & 0x0f;
                boolean ext = (pkt[0] & 0x10) != 0;
                boolean marker = (pkt[1] & 0x80) != 0;
                long ts = ((pkt[4] & 0xffL) << 24) | ((pkt[5] & 0xffL) << 16)
                        | ((pkt[6] & 0xffL) << 8) | (pkt[7] & 0xffL);
                int off = 12 + cc * 4;
                if (ext && off + 4 <= len) {
                    int elen = ((pkt[off + 2] & 0xff) << 8) | (pkt[off + 3] & 0xff);
                    off += 4 + elen * 4;
                }
                if (off >= len) continue;
                if (curTs >= 0 && ts != curTs && au.size() > 0) {
                    codec = feed(surf, codec, au.toByteArray(), auKey,
                            sps, pps, vw, vh);
                    if (codec == null && stopping()) return;
                    int rendered = codec != null ? drain(codec) : 0;
                    if (rendered > 0) {
                        framesRendered += rendered;
                        lastFrameAt = System.currentTimeMillis();
                        if (!first) {
                            first = true;
                            listener.onFirstFrame(vw, vh);
                        }
                    }
                    au.reset(); auKey = false;
                }
                curTs = ts;
                int nalType = pkt[off] & 0x1f;
                if (nalType >= 1 && nalType <= 23) {
                    writeAnnexB(au, pkt, off, len - off);
                    if (nalType == 5) auKey = true;
                    if (nalType == 7) sps = copy(pkt, off, len - off);
                    if (nalType == 8) pps = copy(pkt, off, len - off);
                } else if (nalType == 24) { // STAP-A
                    int p = off + 1;
                    while (p + 2 <= len) {
                        int n = ((pkt[p] & 0xff) << 8) | (pkt[p + 1] & 0xff);
                        p += 2;
                        if (p + n > len) break;
                        int t = pkt[p] & 0x1f;
                        writeAnnexB(au, pkt, p, n);
                        if (t == 5) auKey = true;
                        if (t == 7) sps = copy(pkt, p, n);
                        if (t == 8) pps = copy(pkt, p, n);
                        p += n;
                    }
                } else if (nalType == 28 && len - off >= 2) { // FU-A
                    int fuHeader = pkt[off + 1] & 0xff;
                    boolean start = (fuHeader & 0x80) != 0;
                    boolean end = (fuHeader & 0x40) != 0;
                    int type = fuHeader & 0x1f;
                    if (start) {
                        fu = new ByteArrayOutputStream();
                        fu.write((pkt[off] & 0xe0) | type);
                    }
                    if (fu != null) {
                        fu.write(pkt, off + 2, len - off - 2);
                        if (end) {
                            byte[] nal = fu.toByteArray(); fu = null;
                            writeAnnexB(au, nal, 0, nal.length);
                            if (type == 5) auKey = true;
                            if (type == 7) sps = nal;
                            if (type == 8) pps = nal;
                        }
                    }
                }
                if (marker && au.size() > 0) {
                    codec = feed(surf, codec, au.toByteArray(), auKey,
                            sps, pps, vw, vh);
                    if (codec == null && stopping()) return;
                    int rendered = codec != null ? drain(codec) : 0;
                    if (rendered > 0) {
                        framesRendered += rendered;
                        lastFrameAt = System.currentTimeMillis();
                        if (!first) {
                            first = true;
                            listener.onFirstFrame(vw, vh);
                        }
                    }
                    au.reset(); auKey = false; curTs = -1;
                }
                long now = System.currentTimeMillis();
                if (now - lastKeep > 25000) {
                    lastKeep = now;
                    try {
                        String req = "GET_PARAMETER " + base + " RTSP/1.0\r\n"
                                + "CSeq: " + (cseq[0]++) + "\r\n"
                                + "Session: " + session + "\r\n\r\n";
                        out.write(req.getBytes("UTF-8")); out.flush();
                    } catch (Exception ignored) {}
                }
                if (now - lastStats > 2000) {
                    lastStats = now;
                    listener.onStats(bytesRead, framesRendered, codecInfo);
                }
            }
        } catch (Exception e) {
            if (!stopping()) fail("RTSP 播放异常: "
                    + e.getClass().getSimpleName()
                    + (e.getMessage() != null ? " " + e.getMessage() : ""));
        } finally {
            MediaCodec c = codec; codec = null;
            releaseQuietly(c);
            closeSocket();
            listener.onStats(bytesRead, framesRendered, codecInfo);
        }
    }

    private MediaCodec feed(Surface surf, MediaCodec codec, byte[] au,
                            boolean key, byte[] sps, byte[] pps,
                            int vw, int vh) {
        if (codec == null) {
            if (!key || sps == null || pps == null) return null;
            codec = createCodec(surf, sps, pps, vw, vh);
            if (codec == null) return null;
        }
        byte[] data = au;
        if (key && sps != null && pps != null) {
            ByteArrayOutputStream m = new ByteArrayOutputStream();
            writeAnnexB(m, sps, 0, sps.length);
            writeAnnexB(m, pps, 0, pps.length);
            m.write(au, 0, au.length);
            data = m.toByteArray();
        }
        queueInput(codec, data);
        return codec;
    }

    private MediaCodec createCodec(Surface surf, byte[] sps, byte[] pps,
                                   int vw, int vh) {
        int w = Math.max(16, vw & ~1), h = Math.max(16, vh & ~1);
        // 3.4: no setFixedSize/setSurfaceTextureSize. The decoder
        // sets the SurfaceTexture buffer size from the format and
        // the GPU scales the texture to the cell; forcing a buffer
        // size was the 3.3 stride workaround and did not cure the
        // HWC-overlay skew.
        boolean wantSw = "sw".equals(decoderMode)
                || ("auto".equals(decoderMode)
                    && Build.VERSION.SDK_INT <= 19);
        // 3.9 flip guard (same as FlvPlayer): flip to the other
        // decoder kind on creation failure only in auto mode on
        // non-4.4 (API>=21). 4.4 never auto-builds the Hantro hw
        // decoder; explicit sw/hw fails loudly with kind + mode.
        boolean allowFlip = "auto".equals(decoderMode)
                && Build.VERSION.SDK_INT >= 21;
        String[] order = !allowFlip
                ? new String[]{wantSw ? "OMX.google.h264.decoder" : null}
                : wantSw
                ? new String[]{"OMX.google.h264.decoder", null}
                : new String[]{null, "OMX.google.h264.decoder"};
        for (String name : order) {
            MediaCodec c = null;
            try {
                synchronized (CODEC_LOCK) {
                    c = name == null
                            ? MediaCodec.createDecoderByType("video/avc")
                            : MediaCodec.createByCodecName(name);
                    MediaFormat f = MediaFormat.createVideoFormat(
                            "video/avc", w, h);
                    ByteBuffer csd0 = ByteBuffer.allocate(sps.length + 4);
                    csd0.put(new byte[]{0, 0, 0, 1}); csd0.put(sps); csd0.flip();
                    ByteBuffer csd1 = ByteBuffer.allocate(pps.length + 4);
                    csd1.put(new byte[]{0, 0, 0, 1}); csd1.put(pps); csd1.flip();
                    f.setByteBuffer("csd-0", csd0);
                    f.setByteBuffer("csd-1", csd1);
                    // 3.5: same Allwinner OMX compat keys as FLV.
                    f.setInteger("color-format", 2130708361);
                    f.setInteger("max-input-size",
                            Math.max(1024 * 1024, w * h * 3 / 2));
                    f.setInteger("stride", w);
                    f.setInteger("slice-height", h);
                    f.setInteger("frame-rate", 30);
                    c.configure(f, surf, null, 0);
                    c.start();
                }
                codecInfo = "H.264 " + w + "x" + h + " RTSP内置 "
                        + (name == null ? "硬解" : "软解")
                        + " TextureView";
                return c;
            } catch (Throwable e) {
                releaseQuietly(c);
            }
        }
        codecInfo = codecInfo + " 解码器创建失败("
                + (wantSw ? "软解" : "硬解") + " 模式=" + decoderMode + ")";
        listener.onStats(bytesRead, framesRendered, codecInfo);
        fail("RTSP 解码器创建失败（编码不支持，"
                + (wantSw ? "软解" : "硬解") + " 模式=" + decoderMode + "）");
        return null;
    }

    private boolean queueInput(MediaCodec codec, byte[] data) {
        try {
            ByteBuffer[] ins = codec.getInputBuffers();
            int idx = codec.dequeueInputBuffer(10000);
            if (idx < 0) return false;
            ByteBuffer buf = ins[idx];
            buf.clear();
            if (data.length > buf.capacity()) {
                codec.queueInputBuffer(idx, 0, 0, 0, 0);
                return false;
            }
            buf.put(data);
            codec.queueInputBuffer(idx, 0, data.length,
                    System.nanoTime() / 1000, 0);
            return true;
        } catch (Throwable e) { return false; }
    }

    private int drain(MediaCodec codec) {
        int rendered = 0;
        try {
            MediaCodec.BufferInfo info = new MediaCodec.BufferInfo();
            int idx;
            int guard = 0;
            while (guard++ < 32
                    && (idx = codec.dequeueOutputBuffer(info, 0)) >= 0) {
                boolean render = !surfaceGone && !stopping()
                        && info.size > 0;
                try { codec.releaseOutputBuffer(idx, render); }
                catch (Throwable e) { break; }
                if (render) rendered++;
            }
        } catch (Throwable ignored) {}
        return rendered;
    }

    private void releaseQuietly(MediaCodec codec) {
        if (codec == null) return;
        synchronized (CODEC_LOCK) {
            try { codec.flush(); } catch (Throwable ignored) {}
            try {
                MediaCodec.BufferInfo info = new MediaCodec.BufferInfo();
                int idx, guard = 0;
                while (guard++ < 64
                        && (idx = codec.dequeueOutputBuffer(info, 0)) >= 0) {
                    try { codec.releaseOutputBuffer(idx, false); }
                    catch (Throwable e) { break; }
                }
            } catch (Throwable ignored) {}
            try { codec.stop(); } catch (Throwable ignored) {}
            try { codec.release(); } catch (Throwable ignored) {}
        }
    }

    // ---------- helpers ----------
    private Resp request(InputStream in, OutputStream out, int[] cseq,
                         String method, String uri, String extra,
                         String auth) throws Exception {
        String req = method + " " + uri + " RTSP/1.0\r\n"
                + "CSeq: " + (cseq[0]++) + "\r\n"
                + "User-Agent: CamWall\r\n"
                + (auth != null && auth.length() > 0
                        ? "Authorization: " + auth + "\r\n" : "")
                + extra + "\r\n";
        out.write(req.getBytes("UTF-8")); out.flush();
        Resp r = new Resp();
        StringBuilder head = new StringBuilder();
        String line;
        // skip interleaved packets that may arrive before response
        while (true) {
            int b = in.read();
            if (b < 0) throw new java.io.IOException("RTSP 连接关闭");
            if (b == '$') {
                int ch = in.read(), hi = in.read(), lo = in.read();
                int len = (hi << 8) | lo;
                readFully(in, len);
                continue;
            }
            line = (char) b + readLineRest(in);
            break;
        }
        head.append(line).append("\r\n");
        String[] parts = line.split(" ");
        r.code = parts.length > 1 ? parseInt(parts[1], 0) : 0;
        while ((line = readLine(in)) != null && line.length() > 0) {
            head.append(line).append("\r\n");
        }
        r.head = head.toString();
        int clen = parseInt(r.header("Content-Length"), 0);
        if (clen > 0) r.body = readFully(in, clen);
        if (r.body == null) r.body = new byte[0];
        return r;
    }

    private String authHeader(String www, String user, String pass,
                              String method, String uri) {
        try {
            if (www == null) return "";
            if (www.toLowerCase().startsWith("basic")) {
                return "Basic " + Base64.encodeToString(
                        (user + ":" + pass).getBytes("UTF-8"),
                        Base64.NO_WRAP);
            }
            String realm = quoted(www, "realm");
            String nonce = quoted(www, "nonce");
            String ha1 = md5(user + ":" + realm + ":" + pass);
            String ha2 = md5(method + ":" + uri);
            String resp = md5(ha1 + ":" + nonce + ":" + ha2);
            return "Digest username=\"" + user + "\", realm=\"" + realm
                    + "\", nonce=\"" + nonce + "\", uri=\"" + uri
                    + "\", response=\"" + resp + "\"";
        } catch (Exception e) { return ""; }
    }
    private static String quoted(String s, String key) {
        int i = s.indexOf(key + "=\"");
        if (i < 0) return "";
        int j = s.indexOf('"', i + key.length() + 2);
        return j > i ? s.substring(i + key.length() + 2, j) : "";
    }
    private static String md5(String s) throws Exception {
        MessageDigest md = MessageDigest.getInstance("MD5");
        byte[] d = md.digest(s.getBytes("UTF-8"));
        StringBuilder sb = new StringBuilder();
        for (byte b : d) sb.append(String.format("%02x", b & 0xff));
        return sb.toString();
    }
    private static String parseControl(String sdp) {
        String control = "trackID=0";
        boolean inVideo = false;
        for (String line : sdp.split("\r?\n")) {
            if (line.startsWith("m=")) inVideo = line.startsWith("m=video");
            if (inVideo && line.startsWith("a=control:")) {
                control = line.substring(10).trim();
            }
        }
        return control;
    }
    private static byte[][] parseSprop(String sdp) {
        int i = sdp.indexOf("sprop-parameter-sets=");
        if (i < 0) return null;
        String rest = sdp.substring(i + 21);
        int end = rest.length();
        for (char c : new char[]{';', '\r', '\n', ' '}) {
            int j = rest.indexOf(c);
            if (j >= 0 && j < end) end = j;
        }
        String[] parts = rest.substring(0, end).split(",");
        if (parts.length < 2) return null;
        try {
            return new byte[][]{
                Base64.decode(parts[0], Base64.DEFAULT),
                Base64.decode(parts[1], Base64.DEFAULT)};
        } catch (Exception e) { return null; }
    }
    /** Minimal SPS size parse; null on failure (caller defaults). */
    private static int[] parseSpsSize(byte[] sps) {
        try {
            // strip emulation prevention
            ByteArrayOutputStream o = new ByteArrayOutputStream();
            for (int i = 1; i < sps.length; i++) {
                if (i + 2 < sps.length && sps[i] == 0 && sps[i + 1] == 0
                        && sps[i + 2] == 3) {
                    o.write(0); o.write(0); i += 2;
                } else o.write(sps[i]);
            }
            byte[] b = o.toByteArray();
            BitReader br = new BitReader(b);
            int profile = br.u(8); br.u(8); br.u(8);
            br.ue(); // sps id
            int chroma = 1;
            if (profile == 100 || profile == 110 || profile == 122
                    || profile == 244 || profile == 44 || profile == 83
                    || profile == 86 || profile == 118 || profile == 128
                    || profile == 138 || profile == 139 || profile == 134
                    || profile == 135) {
                chroma = br.ue();
                if (chroma == 3) br.u(1);
                br.ue(); br.ue(); br.u(1);
                if (br.u(1) == 1) return null; // scaling lists: bail
            }
            br.ue(); // log2_max_frame_num-4
            int poc = br.ue();
            if (poc == 0) br.ue();
            else if (poc == 1) {
                br.u(1); br.se(); br.se();
                int n = br.ue();
                for (int i = 0; i < n; i++) br.se();
            }
            br.ue(); // max_num_ref_frames
            br.u(1); // gaps
            int wMbs = br.ue() + 1;
            int hMap = br.ue() + 1;
            int frameMbsOnly = br.u(1);
            int w = wMbs * 16;
            int h = (2 - frameMbsOnly) * hMap * 16;
            if (br.u(1) == 1) { // frame_cropping
                int cl = br.ue(), cr = br.ue(), ct = br.ue(), cb = br.ue();
                int subW = chroma == 1 ? 2 : 1;
                int subH = chroma == 1 ? 2 - frameMbsOnly : 1;
                w -= (cl + cr) * subW;
                h -= (ct + cb) * subH;
            }
            if (w <= 0 || h <= 0 || w > 8192 || h > 8192) return null;
            return new int[]{w, h};
        } catch (Exception e) { return null; }
    }
    private static class BitReader {
        private final byte[] b; private int pos = 0;
        BitReader(byte[] b) { this.b = b; }
        int u(int n) {
            int v = 0;
            for (int i = 0; i < n; i++) {
                int byteIdx = pos / 8;
                if (byteIdx >= b.length) throw new RuntimeException("eof");
                v = (v << 1) | ((b[byteIdx] >> (7 - (pos % 8))) & 1);
                pos++;
            }
            return v;
        }
        int ue() {
            int zeros = 0;
            while (u(1) == 0) { zeros++; if (zeros > 31) throw new RuntimeException("ue"); }
            return (1 << zeros) - 1 + (zeros > 0 ? u(zeros) : 0);
        }
        int se() {
            int v = ue();
            return (v % 2 == 1) ? (v + 1) / 2 : -(v / 2);
        }
    }
    private static void writeAnnexB(ByteArrayOutputStream o, byte[] d,
                                    int off, int len) {
        o.write(0); o.write(0); o.write(0); o.write(1);
        o.write(d, off, len);
    }
    private static byte[] copy(byte[] d, int off, int len) {
        byte[] r = new byte[len];
        System.arraycopy(d, off, r, 0, len);
        return r;
    }
    private static byte[] readFully(InputStream in, int len) throws Exception {
        byte[] buf = new byte[len];
        int got = 0;
        while (got < len) {
            int n = in.read(buf, got, len - got);
            if (n < 0) return null;
            got += n;
        }
        return buf;
    }
    private static String readLine(InputStream in) throws Exception {
        ByteArrayOutputStream o = new ByteArrayOutputStream();
        int b;
        while ((b = in.read()) >= 0) {
            if (b == '\n') break;
            if (b != '\r') o.write(b);
        }
        if (b < 0 && o.size() == 0) return null;
        return new String(o.toByteArray(), "UTF-8");
    }
    private static String readLineRest(InputStream in) throws Exception {
        String s = readLine(in);
        return s == null ? "" : s;
    }
    private static int parseInt(String s, int def) {
        try { return Integer.parseInt(s.trim()); }
        catch (Exception e) { return def; }
    }
}
