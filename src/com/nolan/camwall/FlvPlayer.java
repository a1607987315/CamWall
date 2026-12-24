package com.nolan.camwall;

import android.media.AudioFormat;
import android.media.AudioManager;
import android.media.AudioTrack;
import android.media.MediaCodec;
import android.media.MediaFormat;
import android.os.Build;
import android.util.Base64;
import android.graphics.SurfaceTexture;
import android.view.Surface;
import android.view.TextureView;

import java.io.BufferedInputStream;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.ByteBuffer;
import java.util.Map;
import javax.net.ssl.HttpsURLConnection;

/**
 * HTTP-FLV player for old boxes: system MediaPlayer cannot play FLV, and on
 * the target EasyNVR install HLS serves placeholder segments while RTSP
 * output does not answer, so FLV (served on the web port) is the only
 * protocol carrying real pictures. Demuxes FLV in-process and hard-decodes
 * H.264 (HEVC if the box supports it) via MediaCodec to a TextureView.
 * 3.4: TextureView (GPU composition) instead of SurfaceView: on the
 * Allwinner H3 box the HWC video overlay plane skewed grid-cell
 * pictures diagonally (UI and screenshots normal), so decoding into
 * a SurfaceTexture bypasses that plane entirely.
 * 3.5: Allwinner OMX (OMX.allwinner.video.decoder.avc) FLV path
 * rendered 0 frames with the codec rebuilt every ~1.5s and
 * storeMetaDataInBuffers failed err=-1010, while the built-in RTSP
 * player on the same box/decoder rendered. Differences closed here:
 * RTSP creates its codec once, FLV recreated on EVERY AVC sequence
 * header (EasyNVR may repeat it per GOP; the 1.5s rebuild cadence
 * matches the creation-spacing gate, so frames were torn down
 * before rendering) -- identical sequence headers are now ignored.
 * Format now declares COLOR_FormatSurface + max-input-size +
 * stride/slice-height, the SurfaceTexture default buffer size is
 * set to the video size before configure, SPS/PPS are prepended
 * only to the first keyframe after creation (csd-0/csd-1 already
 * carry them), composition-time pts are applied and clamped
 * monotonic, output is drained before and after queueing with
 * format-change events handled, and a codec that renders 0 frames
 * after ~45 fed frames falls back once to the other decoder kind
 * (hw->sw on Allwinner) instead of sitting black forever.
 * AAC audio is decoded only when sound is enabled; default is muted.
 * minSdk 19: uses the pre-Lollipop MediaCodec buffer API.
 */
public class FlvPlayer {

    public interface Listener {
        void onFirstFrame(int width, int height);
        void onError(String message);
        void onStats(long bytes, long videoTags, long audioTags,
                     long framesRendered, String codecInfo,
                     int httpStatus, long headersMs, long firstByteMs);
    }

    private final TextureView textureView;
    private final String url;
    private final Map<String, String> headers;
    private final boolean ignoreCert;
    private volatile boolean soundOn;
    // 3.2: decoderMode auto/hw/sw. auto = software on API<=19
    // (Hantro G1 hw stalls/crashes with 3 concurrent H.264), hw above.
    private final String decoderMode;
    private volatile String actualDecoder = "";
    // 3.5: kind of the most recently created video codec, for the
    // zero-frame fallback decision in the decode loop.
    private volatile boolean lastCreatedSw = false;
    private volatile int seqHeadersIgnored = 0;
    private final Listener listener;

    // 3.0: stopped = owner terminal stop. runStopping = this decode run
    // must exit (surface destroyed / layout churn) but the player may
    // restart on the next surfaceCreated. Android 4.4 libstagefright
    // CHECK_EQ-aborts in CodecLooper when a codec is released while
    // buffers/surface are still in flight, so every shutdown path now
    // stops feeding, disconnects, and JOINS the decode thread (which
    // alone owns codec release) before returning.
    private volatile boolean stopped = false;
    private volatile boolean runStopping = false;
    private volatile boolean surfaceGone = false;
    private volatile Thread thread;
    // Run generation: a decode thread whose join timed out is stale
    // the moment a new run/surface cycle starts; it must exit instead
    // of feeding a codec alongside its replacement.
    private volatile int runGen = 0;
    private final ThreadLocal<Integer> myGen = new ThreadLocal<Integer>();
    // Serialize codec create/release across all channels: a new codec
    // must never configure a surface while the previous channel's codec
    // is still releasing on old stagefright builds.
    private static final Object CODEC_LOCK = new Object();
    // 3.2: creation gate: serialize video codec creation across
    // channels AND space creations >=1.5s apart / >=0.8s after any
    // release, without holding CODEC_LOCK while sleeping (releases
    // must never queue behind a sleeping creator).
    private static final Object CREATE_GATE = new Object();
    private static long lastCreateAt = 0;
    private static long lastReleaseAt = 0;
    private volatile HttpURLConnection conn;
    // 3.4: we own the Surface wrapper around the view's
    // SurfaceTexture; release it only after the decode thread (and
    // its codec) has exited. The SurfaceTexture itself belongs to
    // the TextureView unless onSurfaceTextureDestroyed returns false.
    private SurfaceTexture surfaceTexture;
    private Surface surface;
    private boolean listenerInstalled = false;
    private boolean surfaceReady = false;
    private boolean started = false;

    // stats
    private volatile long bytesRead = 0;
    private volatile long videoTags = 0;
    private volatile long audioTags = 0;
    private volatile long framesRendered = 0;
    private volatile long lastByteAt = 0;
    // 3.9: last rendered-frame time for the frame-stall watchdog
    // (decoder dead mid-stream while bytes keep flowing).
    private volatile long lastFrameAt = 0;
    private volatile String codecInfo = "";
    // 2.0 diagnostics: distinguish "server accepted but source sends
    // nothing" (HTTP 200, no first byte -> upstream/bridge problem)
    // from "app cannot pull" (connect error / HTTP error code).
    private volatile int httpStatus = -1;
    private volatile long requestStartAt = 0;
    private volatile long headersMs = -1;
    private volatile long firstByteMs = -1;

    private final TextureView.SurfaceTextureListener textureListener =
            new TextureView.SurfaceTextureListener() {
        @Override public void onSurfaceTextureAvailable(
                SurfaceTexture st, int w, int h) {
            synchronized (FlvPlayer.this) {
                if (stopped) return;
                if (surfaceTexture == st && surface != null
                        && surface.isValid()) {
                    surfaceReady = true;
                    surfaceGone = false;
                    maybeStartLocked();
                    return;
                }
                // New texture (reattach after fullscreen/grid relayout;
                // the old run was stopped in onSurfaceTextureDestroyed).
                if (started && thread != null && thread.isAlive()
                        && surfaceTexture != null) {
                    // Defensive: texture swapped without a destroyed
                    // callback. Stop the old run first (gen bump makes
                    // it exit; its surface is released by the cleanup
                    // path, never under the live codec).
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
                    disconnectQuietly();
                    t.interrupt();
                    releaseSurfaceAfter(oldS, null, t);
                }
                Surface old = surface;
                surfaceTexture = st;
                surface = new Surface(st);
                surfaceReady = true;
                surfaceGone = false;
                maybeStartLocked();
                if (old != null) {
                    try { old.release(); } catch (Throwable ignored) {}
                }
            }
        }
        @Override public void onSurfaceTextureSizeChanged(
                SurfaceTexture st, int w, int h) {
            // 3.4: view resize (fullscreen toggle) needs no codec
            // restart: the GPU scales the texture to the new bounds.
            // Only recover if availability was somehow missed.
            synchronized (FlvPlayer.this) {
                if (!stopped && surface == null) {
                    onSurfaceTextureAvailable(st, w, h);
                }
            }
        }
        @Override public boolean onSurfaceTextureDestroyed(
                SurfaceTexture st) {
            // Stop rendering/feeding first, then wait for the decode
            // thread to flush/stop/release its codec BEFORE returning.
            // Layout changes (fullscreen toggle, grid relayout) detach
            // the view and destroy the texture; the player restarts on
            // the next onSurfaceTextureAvailable instead of decoding
            // into a dead surface. Returning true lets the view
            // release the SurfaceTexture; if the codec thread is
            // still exiting after the join timeout, return false and
            // release texture+wrapper from a cleanup thread once it
            // is really gone (never release under a live codec).
            Thread t;
            Surface s;
            synchronized (FlvPlayer.this) {
                if (st != surfaceTexture) return true; // not ours
                surfaceReady = false;
                surfaceGone = true;
                s = surface;
                surface = null;
                surfaceTexture = null;
                runStopping = true;
                runGen++;
                t = thread;
            }
            disconnectQuietly();
            if (t != null) t.interrupt();
            boolean done = joinThread(t, 1500);
            synchronized (FlvPlayer.this) {
                if (thread == t) { thread = null; started = false; }
                if (!stopped) runStopping = false;
            }
            if (done) {
                if (s != null) {
                    try { s.release(); } catch (Throwable ignored) {}
                }
                return true;
            }
            releaseSurfaceAfter(s, st, t);
            return false;
        }
        @Override public void onSurfaceTextureUpdated(SurfaceTexture st) {}
    };

    public FlvPlayer(TextureView textureView, String url,
                     Map<String, String> headers, boolean ignoreCert,
                     boolean soundOn, Listener listener) {
        this(textureView, url, headers, ignoreCert, soundOn, "auto", listener);
    }

    public FlvPlayer(TextureView textureView, String url,
                     Map<String, String> headers, boolean ignoreCert,
                     boolean soundOn, String decoderMode, Listener listener) {
        this.textureView = textureView;
        this.url = url;
        this.headers = headers;
        this.ignoreCert = ignoreCert;
        this.soundOn = soundOn;
        this.decoderMode = decoderMode == null ? "auto" : decoderMode;
        this.listener = listener;
    }

    public String actualDecoder() { return actualDecoder; }

    public void start() {
        synchronized (this) { if (stopped) return; }
        textureView.setSurfaceTextureListener(textureListener);
        listenerInstalled = true;
        // Texture may already be available (view was visible for the
        // previous attempt); the listener only fires on transitions.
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
        started = true;
        runStopping = false;
        final Surface surf = surface;
        final int gen = ++runGen;
        thread = new Thread(new Runnable() {
            @Override public void run() { runLoop(surf, gen); }
        }, "flv-player");
        thread.setDaemon(true);
        thread.start();
    }

    /** Terminal stop: idempotent, waits (bounded) for codec release. */
    public void stop() {
        Thread t;
        Surface s;
        boolean clearListener;
        synchronized (this) {
            if (stopped && thread == null && surface == null) return;
            stopped = true;
            runStopping = true;
            surfaceReady = false;
            surfaceGone = true;
            runGen++;
            t = thread;
            s = surface;
            surface = null;
            surfaceTexture = null; // view keeps/releases its texture
            clearListener = listenerInstalled;
            listenerInstalled = false;
        }
        // Only clear if we installed it: a successor player on the
        // same TextureView must keep its own listener.
        if (clearListener) {
            try { textureView.setSurfaceTextureListener(null); }
            catch (Throwable ignored) {}
        }
        disconnectQuietly();
        if (t != null) t.interrupt();
        joinThread(t, 1500);
        synchronized (this) {
            if (thread == t) { thread = null; started = false; }
        }
        releaseSurfaceAfter(s, null, t);
    }

    /** Release our Surface wrapper (and the SurfaceTexture too when
     *  onSurfaceTextureDestroyed returned false and ownership passed
     *  to us), but never while the decode thread may still render. */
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
        }, "flv-surface-cleanup");
        cleanup.setDaemon(true);
        cleanup.start();
    }

    /** 3.0 mute toggle, applied live by the decode thread. */
    public void setSoundOn(boolean on) { soundOn = on; }
    public boolean isSoundOn() { return soundOn; }

    private void disconnectQuietly() {
        HttpURLConnection c = conn;
        if (c != null) {
            try { c.disconnect(); } catch (Throwable ignored) {}
        }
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

    /**
     * Single safe codec teardown, decode thread only, exactly once
     * (callers null their reference first): stop feeding (stopping flag
     * already set by owner/surface path, or config change), flush,
     * return queued output buffers WITHOUT rendering, stop, release.
     * Each step isolated so one failure cannot skip release.
     */
    private void releaseCodecQuietly(MediaCodec codec) {
        if (codec == null) return;
        synchronized (CODEC_LOCK) {
            try { codec.flush(); } catch (Throwable ignored) {}
            try {
                MediaCodec.BufferInfo info = new MediaCodec.BufferInfo();
                int idx;
                int guard = 0;
                while (guard++ < 64
                        && (idx = codec.dequeueOutputBuffer(info, 0)) >= 0) {
                    try { codec.releaseOutputBuffer(idx, false); }
                    catch (Throwable ignored) { break; }
                }
            } catch (Throwable ignored) {}
            try { codec.stop(); } catch (Throwable ignored) {}
            try { codec.release(); } catch (Throwable ignored) {}
            lastReleaseAt = System.currentTimeMillis();
        }
    }

    private void releaseTrackQuietly(AudioTrack track) {
        if (track == null) return;
        try { track.pause(); } catch (Throwable ignored) {}
        try { track.flush(); } catch (Throwable ignored) {}
        try { track.stop(); } catch (Throwable ignored) {}
        try { track.release(); } catch (Throwable ignored) {}
    }

    public long lastByteAt() { return lastByteAt; }
    public long lastFrameAt() { return lastFrameAt; }
    public long framesRendered() { return framesRendered; }

    // ---------- streaming loop ----------

    private void runLoop(Surface surf, int gen) {
        myGen.set(Integer.valueOf(gen));
        MediaCodec videoCodec = null;
        MediaCodec audioCodec = null;
        AudioTrack audioTrack = null;
        try {
            InputStream in = openStream(url);
            if (in == null) return; // onError already reported
            BufferedInputStream bin = new BufferedInputStream(in, 65536);

            byte[] header = readFully(bin, 13); // FLV header + PreviousTagSize0
            if (header == null || header[0] != 'F' || header[1] != 'L'
                    || header[2] != 'V') {
                fail("FLV 流头不正确（不是 FLV 数据，HTTP " + httpStatus
                        + " 首字节" + (firstByteMs >= 0
                           ? firstByteMs + "ms" : "未到")
                        + " 已读" + bytesRead + "字节）");
                return;
            }
            lastByteAt = System.currentTimeMillis();
            emitStats();
            try { if (conn != null) conn.setReadTimeout(15000); }
            catch (Exception ignored) {}

            FlvParser.VideoConfig vcfg = null;
            FlvParser.VideoConfig activeCfg = null;
            FlvParser.AudioConfig acfg = null;
            boolean firstFrameReported = false;
            boolean dropUntilKey = false;
            // 3.5 zero-frame fallback bookkeeping.
            boolean needParamSets = true;
            boolean currentSw = false;
            boolean fallbackTried = false;
            long codecCreatedAt = 0;
            long fedSinceCreate = 0;
            long renderedAtCreate = 0;
            long lastVideoPtsUs = -1;
            long baseTs = -1;
            long lastStatsAt = 0;

            byte[] tagHeader = new byte[11];
            while (!stopping()) {
                if (readFully(bin, tagHeader, 11) < 11) {
                    if (!stopping()) fail("FLV 流结束/断开");
                    return;
                }
                int type = tagHeader[0] & 0xff;
                int size = ((tagHeader[1] & 0xff) << 16)
                        | ((tagHeader[2] & 0xff) << 8) | (tagHeader[3] & 0xff);
                long ts = ((tagHeader[4] & 0xff) << 16)
                        | ((tagHeader[5] & 0xff) << 8) | (tagHeader[6] & 0xff)
                        | ((long) (tagHeader[7] & 0xff) << 24);
                if (size < 0 || size > 8 * 1024 * 1024) {
                    fail("FLV tag 尺寸异常 " + size);
                    return;
                }
                byte[] body = readFully(bin, size);
                if (body == null) {
                    if (!stopping()) fail("FLV 流中断（读 tag 体失败）");
                    return;
                }
                byte[] prev = readFully(bin, 4);
                if (prev == null) {
                    if (!stopping()) fail("FLV 流中断");
                    return;
                }
                lastByteAt = System.currentTimeMillis();
                if (baseTs < 0) baseTs = ts;
                long ptsUs = Math.max(0, ts - baseTs) * 1000L;

                if (type == FlvParser.TAG_VIDEO && size >= 2) {
                    videoTags++;
                    int packetType = body[1] & 0xff;
                    if (packetType == 0) {
                        FlvParser.VideoConfig newCfg =
                                FlvParser.parseVideoConfig(body);
                        if (newCfg == null) {
                            fail("FLV 视频编码不支持: "
                                    + FlvParser.codecName(body[0] & 0x0f));
                            return;
                        }
                        // 3.5: repeated identical sequence header
                        // (some FLV muxers emit one per GOP): keep
                        // the running codec. Recreating here tore
                        // the decoder down every GOP -- on the
                        // Allwinner box that was a rebuild every
                        // ~1.5s (creation-spacing gate) and 0 frames
                        // ever rendered.
                        if (videoCodec != null
                                && sameVideoConfig(activeCfg, newCfg)) {
                            vcfg = newCfg;
                            seqHeadersIgnored++;
                            if (seqHeadersIgnored == 1
                                    || seqHeadersIgnored % 20 == 0) {
                                codecInfo = codecInfo
                                        + " 重复序列头已忽略x"
                                        + seqHeadersIgnored;
                                emitStats();
                            }
                        } else {
                            vcfg = newCfg;
                            codecInfo = FlvParser.codecName(vcfg.codecId)
                                    + (vcfg.width > 0
                                       ? " " + vcfg.width + "x"
                                         + vcfg.height : "");
                            if (videoCodec != null) {
                                MediaCodec old = videoCodec;
                                videoCodec = null;
                                releaseCodecQuietly(old);
                            }
                            if (stopping() || surfaceGone) return;
                            videoCodec = createVideoCodec(vcfg, surf);
                            if (videoCodec == null) return; // fail() reported
                            activeCfg = newCfg;
                            currentSw = lastCreatedSw;
                            fallbackTried = false;
                            codecCreatedAt = System.currentTimeMillis();
                            fedSinceCreate = 0;
                            renderedAtCreate = framesRendered;
                            needParamSets = true;
                            lastVideoPtsUs = -1;
                            dropUntilKey = true;
                        }
                    } else if (packetType == 1 && videoCodec != null) {
                        boolean key = ((body[0] >> 4) & 0x0f) == 1;
                        if (dropUntilKey && !key) continue;
                        byte[] annexB = FlvParser.videoToAnnexB(
                                body, vcfg.nalLengthSize);
                        if (annexB == null) continue;
                        // 3.5: presentation pts = decode ts +
                        // composition offset (signed 24-bit), clamped
                        // monotonic; some vendor OMX builds drop
                        // frames whose pts goes backwards.
                        int cts = ((body[2] & 0xff) << 16)
                                | ((body[3] & 0xff) << 8)
                                | (body[4] & 0xff);
                        if ((cts & 0x800000) != 0) cts -= 0x1000000;
                        long vPtsUs = Math.max(0, ts - baseTs + cts)
                                * 1000L;
                        if (vPtsUs <= lastVideoPtsUs) {
                            vPtsUs = lastVideoPtsUs + 1000L;
                        }
                        // 3.5: SPS/PPS already in csd-0/csd-1; only
                        // prepend in-band to the first keyframe after
                        // creation (repeating them every GOP makes
                        // some OMX builds emit format changes/resets).
                        boolean prepend = key && needParamSets;
                        if (prepend) {
                            byte[] sets = FlvParser.parameterSetsAnnexB(vcfg);
                            byte[] merged = new byte[sets.length + annexB.length];
                            System.arraycopy(sets, 0, merged, 0, sets.length);
                            System.arraycopy(annexB, 0, merged,
                                    sets.length, annexB.length);
                            annexB = merged;
                        }
                        // Drain before queueing too: frees output
                        // buffers so the decoder can return input
                        // buffers on slow vendor OMX builds.
                        int rendered = drainVideo(videoCodec);
                        boolean queued = queueInput(videoCodec, annexB, vPtsUs);
                        if (!queued) {
                            rendered += drainVideo(videoCodec);
                            queued = queueInput(videoCodec, annexB, vPtsUs);
                        }
                        if (queued) {
                            fedSinceCreate++;
                            lastVideoPtsUs = vPtsUs;
                            if (key) {
                                dropUntilKey = false;
                                if (prepend) needParamSets = false;
                            }
                        } else if (!key) {
                            // Decoder behind: drop until next keyframe
                            // instead of building up latency.
                            dropUntilKey = true;
                        }
                        rendered += drainVideo(videoCodec);
                        if (rendered > 0) {
                            framesRendered += rendered;
                            lastFrameAt = System.currentTimeMillis();
                            if (!firstFrameReported) {
                                firstFrameReported = true;
                                listener.onFirstFrame(vcfg.width, vcfg.height);
                            }
                        }
                        // 3.5: codec alive but renders nothing (the
                        // Allwinner metadata-mode failure mode): fall
                        // back once to the other decoder kind in the
                        // same stream instead of black-screening
                        // until the connect watchdog. Never fall back
                        // sw->hw on API<=19 (Hantro hw crash history).
                        if (videoCodec != null && !fallbackTried
                                && framesRendered == renderedAtCreate
                                && fedSinceCreate >= 45
                                && System.currentTimeMillis()
                                        - codecCreatedAt > 3500
                                && !(currentSw
                                     && Build.VERSION.SDK_INT <= 19)
                                && !stopping() && !surfaceGone) {
                            fallbackTried = true;
                            boolean toSw = !currentSw;
                            codecInfo = codecInfo + " 0帧回退"
                                    + (toSw ? "软解" : "硬解");
                            emitStats();
                            MediaCodec old = videoCodec;
                            videoCodec = null;
                            releaseCodecQuietly(old);
                            if (stopping() || surfaceGone) return;
                            videoCodec = createVideoCodec(vcfg, surf,
                                    Boolean.valueOf(toSw));
                            if (videoCodec == null) return;
                            currentSw = lastCreatedSw;
                            codecCreatedAt = System.currentTimeMillis();
                            fedSinceCreate = 0;
                            renderedAtCreate = framesRendered;
                            needParamSets = true;
                            lastVideoPtsUs = -1;
                            dropUntilKey = true;
                        }
                    }
                } else if (type == FlvParser.TAG_AUDIO && size >= 2) {
                    audioTags++;
                    int format = (body[0] >> 4) & 0x0f;
                    if ((body[1] & 0xff) == 0) {
                        acfg = FlvParser.parseAudioConfig(body);
                        if (acfg != null) {
                            codecInfo = (codecInfo.length() > 0
                                    ? codecInfo + " + " : "")
                                    + FlvParser.audioFormatName(acfg.soundFormat)
                                    + " " + acfg.sampleRate + "Hz";
                            if (soundOn && audioCodec == null) {
                                Object[] made = createAudioCodec(acfg);
                                if (made != null) {
                                    audioCodec = (MediaCodec) made[0];
                                    audioTrack = (AudioTrack) made[1];
                                }
                            }
                        } else if (format != 10) {
                            codecInfo = (codecInfo.length() > 0
                                    ? codecInfo + " + " : "")
                                    + FlvParser.audioFormatName(format)
                                    + "(静音跳过)";
                        }
                    } else if (size > 2) {
                        // 3.0 live mute: unmuting after a muted start
                        // creates the audio codec from the stored
                        // config; muting zeroes track volume and stops
                        // feeding (codec stays for instant unmute).
                        if (soundOn && audioCodec == null && acfg != null) {
                            Object[] made = createAudioCodec(acfg);
                            if (made != null) {
                                audioCodec = (MediaCodec) made[0];
                                audioTrack = (AudioTrack) made[1];
                            }
                        }
                        if (audioTrack != null) {
                            try {
                                audioTrack.setStereoVolume(
                                        soundOn ? 1f : 0f,
                                        soundOn ? 1f : 0f);
                            } catch (Throwable ignored) {}
                        }
                        if (soundOn && audioCodec != null) {
                            byte[] raw = new byte[size - 2];
                            System.arraycopy(body, 2, raw, 0, raw.length);
                            if (queueInput(audioCodec, raw, ptsUs)) {
                                drainAudio(audioCodec, audioTrack);
                            }
                        }
                    }
                }

                long now = System.currentTimeMillis();
                if (now - lastStatsAt > 2000) {
                    lastStatsAt = now;
                    emitStats();
                }
            }
        } catch (Exception e) {
            if (!stopping()) {
                fail("FLV 播放异常: " + e.getClass().getSimpleName()
                        + (e.getMessage() != null ? " " + e.getMessage() : ""));
            }
        } finally {
            // Exactly-once teardown on the decode thread: null refs
            // first so no path can double-release, video before audio.
            MediaCodec vc = videoCodec; videoCodec = null;
            MediaCodec ac = audioCodec; audioCodec = null;
            AudioTrack at = audioTrack; audioTrack = null;
            releaseCodecQuietly(vc);
            releaseCodecQuietly(ac);
            releaseTrackQuietly(at);
            disconnectQuietly();
            emitStats();
        }
    }

    private void emitStats() {
        listener.onStats(bytesRead, videoTags, audioTags, framesRendered,
                codecInfo, httpStatus, headersMs, firstByteMs);
    }

    private void fail(String msg) {
        if (!stopping()) listener.onError(msg);
    }

    private InputStream openStream(String startUrl) {
        requestStartAt = System.currentTimeMillis();
        String current = startUrl;
        for (int hop = 0; hop < 6 && !stopping(); hop++) {
            try {
                URL url = new URL(current);
                HttpURLConnection c = (HttpURLConnection) url.openConnection();
                conn = c;
                c.setConnectTimeout(10000);
                // 1.9: on-demand channels cold-start slowly; the
                // server may hold the FLV response with no bytes
                // while it pulls the source. 10s was too short and
                // surfaced as SocketTimeout with 0 bytes. Allow
                // 30s for first bytes, tightened after the header.
                c.setReadTimeout(30000);
                c.setInstanceFollowRedirects(false);
                c.setRequestProperty("User-Agent",
                        "Mozilla/5.0 (Linux; Android) CamWall");
                c.setRequestProperty("Accept", "*/*");
                if (headers != null) {
                    for (Map.Entry<String, String> e : headers.entrySet()) {
                        c.setRequestProperty(e.getKey(), e.getValue());
                    }
                }
                String userInfo = url.getUserInfo();
                if (userInfo != null && userInfo.length() > 0
                        && (headers == null
                            || !headers.containsKey("Authorization"))) {
                    String cred = java.net.URLDecoder.decode(userInfo, "UTF-8");
                    c.setRequestProperty("Authorization", "Basic "
                            + Base64.encodeToString(cred.getBytes("UTF-8"),
                            Base64.NO_WRAP));
                }
                // 2.9: always install TlsCompat (TLS 1.2 on 4.4 +
                // bundled roots); ignoreCert only switches trust mode.
                // Inside the redirect loop so every hop gets it.
                if (c instanceof HttpsURLConnection) {
                    TlsCompat.apply((HttpsURLConnection) c, ignoreCert);
                }
                int code = c.getResponseCode();
                httpStatus = code;
                headersMs = System.currentTimeMillis() - requestStartAt;
                emitStats();
                if (code >= 300 && code < 400) {
                    String loc = c.getHeaderField("Location");
                    c.disconnect();
                    if (loc == null || loc.length() == 0) {
                        fail("FLV 重定向无 Location HTTP " + code);
                        return null;
                    }
                    current = new URL(url, loc).toString();
                    continue;
                }
                if (code < 200 || code >= 300) {
                    fail("FLV 拉流 HTTP " + code + "（响应头耗时 "
                            + headersMs + "ms）");
                    c.disconnect();
                    return null;
                }
                return c.getInputStream();
            } catch (Exception e) {
                if (!stopped) {
                    fail("FLV 拉流失败: " + e.getClass().getSimpleName()
                            + (e.getMessage() != null
                               ? " " + e.getMessage() : ""));
                }
                return null;
            }
        }
        fail("FLV 重定向过多");
        return null;
    }

    // ---------- codecs ----------

    private static boolean sameVideoConfig(FlvParser.VideoConfig a,
                                           FlvParser.VideoConfig b) {
        if (a == null || b == null) return false;
        if (a.codecId != b.codecId || a.width != b.width
                || a.height != b.height
                || a.nalLengthSize != b.nalLengthSize) return false;
        byte[][] x = a.parameterSets, y = b.parameterSets;
        if (x == null || y == null) return x == y;
        if (x.length != y.length) return false;
        for (int i = 0; i < x.length; i++) {
            if (!java.util.Arrays.equals(x[i], y[i])) return false;
        }
        return true;
    }

    private MediaCodec createVideoCodec(FlvParser.VideoConfig cfg,
                                        Surface surf) {
        return createVideoCodec(cfg, surf, null);
    }

    private MediaCodec createVideoCodec(FlvParser.VideoConfig cfg,
                                        Surface surf, Boolean forceSw) {
        String mime = cfg.codecId == FlvParser.CODEC_HEVC
                ? "video/hevc" : "video/avc";
        int w = Math.max(16, (cfg.width > 0 ? cfg.width : 1280) & ~1);
        int h = Math.max(16, (cfg.height > 0 ? cfg.height : 720) & ~1);
        try {
            MediaFormat format = MediaFormat.createVideoFormat(mime, w, h);
            // 3.5 Allwinner OMX compat: declare surface output
            // explicitly (COLOR_FormatSurface). Without it some
            // vendor OMX builds try metadata mode, log
            // storeMetaDataInBuffers failed err=-1010 and never
            // produce output buffers for a SurfaceTexture. Also
            // size input buffers for a full keyframe and declare
            // stride/slice-height so the component does not guess.
            format.setInteger("color-format", 2130708361);
            format.setInteger("max-input-size",
                    Math.max(1024 * 1024, w * h * 3 / 2));
            format.setInteger("stride", w);
            format.setInteger("slice-height", h);
            format.setInteger("frame-rate", 30);
            if (cfg.parameterSets != null && cfg.parameterSets.length > 0) {
                if (cfg.codecId == FlvParser.CODEC_HEVC) {
                    format.setByteBuffer("csd-0", ByteBuffer.wrap(
                            FlvParser.parameterSetsAnnexB(cfg)));
                } else {
                    // csd-0 = SPS, csd-1 = PPS (Annex-B), per MediaCodec AVC spec.
                    byte[] sps = annexB(cfg.parameterSets[0]);
                    format.setByteBuffer("csd-0", ByteBuffer.wrap(sps));
                    if (cfg.parameterSets.length > 1) {
                        format.setByteBuffer("csd-1", ByteBuffer.wrap(
                                annexB(cfg.parameterSets[1])));
                    }
                }
            }
            if (stopping() || surfaceGone || surf == null || !surf.isValid()) {
                return null;
            }
            // 3.2: pick software/hardware. 3.9 flip guard: creation
            // failure may flip to the other kind ONCE only in auto
            // mode on non-4.4 (API>=21). On 4.4 auto prefers sw and
            // flipping would build the Hantro hw decoder this app
            // exists to avoid; an explicit sw/hw choice and the
            // 3.5 zero-frame forced fallback (forceSw) never flip --
            // they fail loudly instead (diag shows kind + mode).
            boolean preferSw = forceSw != null
                    ? forceSw.booleanValue()
                    : ("sw".equals(decoderMode)
                       || ("auto".equals(decoderMode)
                           && Build.VERSION.SDK_INT <= 19));
            boolean allowFlip = forceSw == null
                    && "auto".equals(decoderMode)
                    && Build.VERSION.SDK_INT >= 21;
            String swName = cfg.codecId == FlvParser.CODEC_HEVC
                    ? "OMX.google.hevc.decoder" : "OMX.google.h264.decoder";
            Exception lastErr = null;
            synchronized (CREATE_GATE) {
                for (int attempt = 0; attempt < (allowFlip ? 2 : 1);
                        attempt++) {
                    boolean useSw = attempt == 0 ? preferSw : !preferSw;
                    if (stopping() || surfaceGone || !surf.isValid()) {
                        return null;
                    }
                    waitCreateSpacing();
                    if (stopping() || surfaceGone || !surf.isValid()) {
                        return null;
                    }
                    MediaCodec codec = null;
                    try {
                        // 3.5: size the SurfaceTexture buffers to the
                        // video before configure; leaving the view
                        // size in place makes some OMX builds
                        // allocate mismatched output buffers.
                        synchronized (FlvPlayer.this) {
                            if (surfaceTexture != null) {
                                try {
                                    surfaceTexture.setDefaultBufferSize(w, h);
                                } catch (Throwable ignored) {}
                            }
                        }
                        synchronized (CODEC_LOCK) {
                            codec = useSw
                                    ? MediaCodec.createByCodecName(swName)
                                    : MediaCodec.createDecoderByType(mime);
                            codec.configure(format, surf, null, 0);
                            codec.start();
                            lastCreateAt = System.currentTimeMillis();
                        }
                        String name = useSw ? swName : "hw(" + mime + ")";
                        try {
                            String n = codec.getName();
                            if (n != null && n.length() > 0) name = n;
                        } catch (Throwable ignored) {}
                        lastCreatedSw = useSw;
                        actualDecoder = (useSw ? "软解 " : "硬解 ") + name
                                + (attempt > 0 ? "(回退)" : "");
                        codecInfo = codecInfo + " " + actualDecoder
                                + " TextureView";
                        emitStats();
                        return codec;
                    } catch (Exception e) {
                        lastErr = e;
                        if (codec != null) {
                            synchronized (CODEC_LOCK) {
                                try { codec.release(); }
                                catch (Throwable ignored) {}
                                lastReleaseAt = System.currentTimeMillis();
                            }
                        }
                    }
                }
            }
            throw lastErr != null ? lastErr
                    : new Exception("no decoder available");
        } catch (Exception e) {
            // 3.9: name the decoder kind/mode that failed so the
            // diagnostics encoding line + last error say exactly
            // what was tried (no silent flip to hide it).
            String kind = (forceSw == null && "auto".equals(decoderMode)
                    && Build.VERSION.SDK_INT >= 21)
                    ? "硬解/软解均失败"
                    : ("sw".equals(decoderMode)
                    || (forceSw != null && forceSw.booleanValue())
                    || ("auto".equals(decoderMode)
                        && Build.VERSION.SDK_INT <= 19))
                    ? "软解" : "硬解";
            codecInfo = codecInfo + " 解码器创建失败(" + kind
                    + " 模式=" + decoderMode
                    + (forceSw != null ? " 0帧回退" : "") + ")";
            emitStats();
            fail("FLV 解码器创建失败 (" + FlvParser.codecName(cfg.codecId)
                    + " " + kind + " 模式=" + decoderMode
                    + (forceSw != null ? " 0帧回退" : "")
                    + "): " + e.getClass().getSimpleName()
                    + (e.getMessage() != null ? " " + e.getMessage() : "")
                    + (cfg.codecId == FlvParser.CODEC_HEVC
                       ? "，老盒子可能不支持 H.265，请改 H.264 子码流" : ""));
            return null;
        }
    }

    /** Caller holds CREATE_GATE. Spaces codec creation out so old
     *  stagefright never creates/destroys several decoders at once. */
    private void waitCreateSpacing() {
        while (!stopping()) {
            long now = System.currentTimeMillis();
            long wait = Math.max(lastCreateAt + 1500 - now,
                    lastReleaseAt + 800 - now);
            if (wait <= 0) return;
            try { Thread.sleep(Math.min(wait, 200)); }
            catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return;
            }
        }
    }

    private byte[] annexB(byte[] nalu) {
        byte[] out = new byte[nalu.length + 4];
        out[3] = 1;
        System.arraycopy(nalu, 0, out, 4, nalu.length);
        return out;
    }

    private Object[] createAudioCodec(FlvParser.AudioConfig cfg) {
        MediaCodec codec = null;
        AudioTrack track = null;
        try {
            MediaFormat format = MediaFormat.createAudioFormat(
                    "audio/mp4a-latm", cfg.sampleRate, cfg.channels);
            format.setByteBuffer("csd-0", ByteBuffer.wrap(cfg.asc));
            synchronized (CODEC_LOCK) {
                codec = MediaCodec.createDecoderByType("audio/mp4a-latm");
                codec.configure(format, null, null, 0);
                codec.start();
            }
            int channelConfig = cfg.channels >= 2
                    ? AudioFormat.CHANNEL_OUT_STEREO
                    : AudioFormat.CHANNEL_OUT_MONO;
            int minBuf = AudioTrack.getMinBufferSize(cfg.sampleRate,
                    channelConfig, AudioFormat.ENCODING_PCM_16BIT);
            track = new AudioTrack(AudioManager.STREAM_MUSIC,
                    cfg.sampleRate, channelConfig,
                    AudioFormat.ENCODING_PCM_16BIT,
                    Math.max(minBuf, 8192), AudioTrack.MODE_STREAM);
            track.play();
            return new Object[]{codec, track};
        } catch (Exception e) {
            releaseTrackQuietly(track);
            releaseCodecQuietly(codec);
            return null; // audio is optional; video continues muted
        }
    }

    private boolean queueInput(MediaCodec codec, byte[] data, long ptsUs) {
        try {
            int idx = codec.dequeueInputBuffer(10000);
            if (idx < 0) return false;
            ByteBuffer buf = codec.getInputBuffers()[idx];
            buf.clear();
            if (data.length > buf.capacity()) {
                // Return the dequeued buffer or the pool drains.
                try { codec.queueInputBuffer(idx, 0, 0, ptsUs, 0); }
                catch (Throwable ignored) {}
                return false;
            }
            buf.put(data);
            codec.queueInputBuffer(idx, 0, data.length, ptsUs, 0);
            return true;
        } catch (Throwable e) {
            return false;
        }
    }

    private int drainVideo(MediaCodec codec) {
        int rendered = 0;
        try {
            MediaCodec.BufferInfo info = new MediaCodec.BufferInfo();
            int guard = 0;
            while (guard++ < 64) {
                int idx = codec.dequeueOutputBuffer(info, 0);
                if (idx >= 0) {
                    boolean render = !surfaceGone && !stopping()
                            && info.size > 0;
                    try { codec.releaseOutputBuffer(idx, render); }
                    catch (Throwable e) { break; }
                    if (render) rendered++;
                } else if (idx == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED
                        || idx == MediaCodec.INFO_OUTPUT_BUFFERS_CHANGED) {
                    // 3.5: vendor OMX emits these around the first
                    // frame; keep draining instead of treating the
                    // negative code as "no output yet" for this tag.
                    continue;
                } else {
                    break;
                }
            }
        } catch (Throwable ignored) {}
        return rendered;
    }

    private void drainAudio(MediaCodec codec, AudioTrack track) {
        if (track == null) return;
        try {
            MediaCodec.BufferInfo info = new MediaCodec.BufferInfo();
            int idx;
            while ((idx = codec.dequeueOutputBuffer(info, 0)) >= 0) {
                ByteBuffer buf = codec.getOutputBuffers()[idx];
                if (info.size > 0) {
                    byte[] pcm = new byte[info.size];
                    buf.position(info.offset);
                    buf.limit(info.offset + info.size);
                    buf.get(pcm);
                    track.write(pcm, 0, pcm.length);
                }
                codec.releaseOutputBuffer(idx, false);
            }
        } catch (Throwable ignored) {}
    }

    // ---------- io helpers ----------

    private byte[] readFully(InputStream in, int len) throws Exception {
        byte[] buf = new byte[len];
        int got = readFully(in, buf, len);
        return got == len ? buf : null;
    }

    private int readFully(InputStream in, byte[] buf, int len) throws Exception {
        int off = 0;
        while (off < len && !stopping()) {
            int n = in.read(buf, off, len - off);
            if (n < 0) break;
            if (n > 0) {
                // Count raw bytes as they arrive (not per completed
                // tag) so diagnostics can tell partial/no data apart.
                bytesRead += n;
                lastByteAt = System.currentTimeMillis();
                if (firstByteMs < 0 && requestStartAt > 0) {
                    firstByteMs = lastByteAt - requestStartAt;
                    emitStats();
                }
            }
            off += n;
        }
        return off;
    }
}
