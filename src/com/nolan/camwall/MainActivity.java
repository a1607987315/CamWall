package com.nolan.camwall;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.DialogInterface;
import android.app.AlarmManager;
import android.app.PendingIntent;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.SharedPreferences;
import android.content.pm.PackageInfo;
import android.content.pm.PackageManager;
import android.content.pm.Signature;
import android.provider.Settings;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.os.Build;
import android.text.SpannableString;
import android.text.Spanned;
import android.text.style.ForegroundColorSpan;
import android.media.MediaPlayer;
import android.net.ConnectivityManager;
import android.net.Uri;
import android.os.Bundle;
import android.os.Handler;
import android.util.Base64;
import android.text.InputType;
import android.view.Gravity;
import android.view.KeyEvent;
import android.view.MotionEvent;
import android.view.TextureView;
import android.view.View;
import android.view.ViewGroup;
import android.view.Window;
import android.view.WindowManager;
import android.widget.Button;
import android.widget.CheckBox;
import android.widget.EditText;
import android.widget.FrameLayout;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;
import android.widget.VideoView;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.BufferedOutputStream;
import java.io.BufferedReader;
import java.io.File;
import java.io.FileOutputStream;
import java.io.BufferedWriter;
import java.io.ByteArrayOutputStream;
import java.io.OutputStream;
import java.io.OutputStreamWriter;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.net.HttpURLConnection;
import java.net.InterfaceAddress;
import java.net.NetworkInterface;
import java.net.URLDecoder;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.URL;
import java.net.URLEncoder;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.text.SimpleDateFormat;
import javax.net.ssl.HttpsURLConnection;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.Date;
import java.util.Enumeration;
import java.util.Locale;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicInteger;

public class MainActivity extends Activity {

    private static final String PREFS = "camwall";
    private final Handler handler = new Handler();

    // settings
    private String base = "";
    private String mode = "auto"; // auto / manual / direct
    private int channelCount = 4;
    private int startChannel = 1;
    private String protocol = "FLV"; // preferred (1.7: FLV is the only
    // protocol carrying real pictures on the target install)
    private String username = "";
    private String password = "";
    private String directUrls = "";
    private boolean soundOn = false;
    // 3.2: FLV decoder mode auto/hw/sw (auto: API<=19 software,
    // Hantro hw stalls/crashes multi-channel; above: hardware).
    private String decoderMode = "auto";
    // 3.2: max simultaneously playing channels, 0 = all. Pref
    // absent -> 2 on API<=19, all above; explicit setting wins.
    private int maxPlay = 0;
    private int rotationOffset = 0;
    private long rotationAt = 0;
    private boolean stretch = false;
    private boolean showLabels = true;
    private boolean followServer = true;   // rewrite stream host to server address (reverse proxy)
    private boolean ignoreCert = false;    // trust self-signed certs for API requests
    private boolean autoHideOverlay = true; // 1.8: hide 设置/诊断 buttons when idle
    private boolean showClock = true;      // 2.6: optional wall clock
    private String apiType = "auto";       // auto / legacy / se
    private String deviceId = "";          // manual device ID for new SE
    private String updateUrl = "";         // 2.5: optional APK direct link (empty = off)
    // 2.8: Cloudflare Access service token (optional). When the box
    // reaches EasyNVR through a Cloudflare Tunnel hostname protected by
    // Access, the app cannot do the browser login, so every EasyNVR
    // request carries CF-Access-Client-Id/Secret headers instead. Both
    // must be non-empty or nothing is sent. Values are never logged,
    // never shown in diagnostics (only configured/not), never prefilled
    // into the phone QR page.
    private volatile String cfAccessClientId = "";
    private volatile String cfAccessClientSecret = "";
    private TextView updateStatusView;
    private TextView helpBar; // 3.7 bottom help bar (focus/long-press)
    private volatile boolean updateBusy = false;
    private static final String APP_VERSION_NAME = "3.11";
    private static final int APP_VERSION_CODE = 32;
    private static final long UPDATE_MAX_BYTES = 50L * 1024 * 1024;
    private volatile String detectedApi = ""; // legacy / se after auto-detection
    private volatile String seToken = "";
    private volatile long lastDetectAt = 0;
    private final StringBuilder detectLog = new StringBuilder();

    private boolean wallMode = false;
    private boolean active = false;
    private boolean diagMode = false;
    private int fullscreenIndex = -1;
    private FrameLayout root;
    private LinearLayout overlayBar;
    private Button settingsButton;
    private Button diagButton;
    private TextView overlayHint;
    private TextView clockView;
    private final Runnable clockTask = new Runnable() {
        @Override public void run() {
            updateClock();
            handler.postDelayed(this, 1000);
        }
    };
    private Button ptzButton;
    private Button muteButton;
    // 3.11: Flyme-style bottom floating nav (light capsule over the
    // dark wall): 监控墙 / 扫码 / 诊断 / 设置. diag/settings buttons
    // moved here from the top bar; top keeps 静音/云台 only.
    private LinearLayout bottomNav;
    private Button navWallButton;
    private Button navQrButton;
    // 3.0: grid cell count follows the selected channel count (auto
    // discovery used to show every discovered channel, e.g. 6 cells
    // for 3 cameras duplicated in EasyNVR, ignoring the 4 selected).
    private int gridCellCount = 4;
    private final Map<String, TextView> ptzDirButtons = new HashMap<String, TextView>();
    // 3.9: PTZ start/stop on a SINGLE thread, strictly FIFO. The old
    // 2-thread pool let a stop overtake / be overtaken by a start on
    // quick taps, so the camera could keep moving after release.
    // Queued starts are still cancelled by the gen bump in ptzMove;
    // a stop queued behind an in-flight start waits at most for that
    // request's short timeouts, then runs -- order is never violated.
    private final ExecutorService ptzExec = Executors.newSingleThreadExecutor();
    private final AtomicInteger ptzGen = new AtomicInteger(0);
    private volatile String ptzActiveDir = "";
    private volatile long ptzLastMs = -1;
    private volatile String uiDiag = "";
    private LinearLayout ptzPanel;
    // 3.9: remote-focus navigation inside the PTZ panel. Every panel
    // button registers its grid coords; DPAD moves focus to the
    // nearest neighbour in that direction (deterministic, unlike
    // geometric focus search over a fullscreen cell).
    private final List<TextView> ptzPanelButtons = new ArrayList<TextView>();
    private final Map<TextView, int[]> ptzPanelCoords =
            new HashMap<TextView, int[]>();
    private TextView ptzStopButton;
    private boolean ptzMode = false;
    private boolean ptzForceMode = false;
    private int ptzSpeed = 50; // web UI: slider 0-10 (default 5) x10
    private volatile String ptzLog = "";
    private boolean overlayShown = true;
    private final Runnable hideOverlayTask = new Runnable() {
        @Override public void run() {
            View f = getCurrentFocus();
            if (f != null && ((bottomNav != null && f.getParent() == bottomNav)
                    || (overlayBar != null && f.getParent() == overlayBar))) {
                handler.postDelayed(this, 5000);
                return;
            }
            setOverlayVisible(false);
        }
    };
    private boolean diagReturnToSettings = false;
    private volatile String lastHttpError = "";
    private final List<Channel> channels = new ArrayList<Channel>();
    private String cookie = "";
    private boolean labelShift = false;
    private BroadcastReceiver netReceiver;
    // 2.3: phone-fill config server (QR) + settings view refs
    private ServerSocket qrServer;
    private volatile String qrToken = "";
    private volatile long qrDeadline = 0;
    private View qrOverlay;
    private TextView qrStatusView;
    private volatile String qrDiagText = "未打开过扫码页";
    private volatile String qrIpError = "";
    private EditText setBaseInput, setUserInput, setPassInput;
    private EditText setCfIdInput, setCfSecretInput;
    private SegGroup setModeGroup, setProtoGroup;
    private LinearLayout setHistoryBox;
    private String qrPrefillBase = "", qrPrefillUser = "";
    private String qrPrefillMode = "auto", qrPrefillProto = "FLV";
    private final Runnable qrTimeoutTask = new Runnable() {
        @Override public void run() {
            stopQrConfig();
            if (qrStatusView != null) qrStatusView.setText("二维码已过期（5 分钟），请关闭后重新打开。");
        }
    };
    private ServerSocket hlsProxyServer;
    private volatile int hlsProxyPort = 0;
    private final Map<Integer, String> hlsUpstream =
            new HashMap<Integer, String>();

    public static class StretchVideoView extends VideoView {
        public static boolean stretchEnabled = false;
        public StretchVideoView(Context c) { super(c); }
        @Override
        protected void onMeasure(int wSpec, int hSpec) {
            if (stretchEnabled) {
                setMeasuredDimension(MeasureSpec.getSize(wSpec) & ~1,
                        MeasureSpec.getSize(hSpec) & ~1);
            } else {
                super.onMeasure(wSpec, hSpec);
                // 3.3: odd surface width -> stride skew on Allwinner
                setMeasuredDimension(getMeasuredWidth() & ~1,
                        getMeasuredHeight() & ~1);
            }
        }
    }

    private static class ChannelInfo {
        int channelNo;
        String name;
        boolean online = true;
        String directUrl = null;
        String deviceId = "";
        String channelId = "";
        String playingStatus = "";
        boolean onDemand = false;
        boolean serverPlaying = false;
        String chanProtocol = "";   // PULL / ONVIF / GB28181 ...
        boolean ptzSupported = false;
        int ptzType = -1;
        boolean ptzFlag = false;
    }

    private class Channel {
        int index;
        int channelNo;
        String displayName;
        boolean online = true;
        String directUrl = null;
        String deviceId = "";
        String channelId = "";
        FrameLayout cell;
        StretchVideoView video;
        TextureView flvSurface; // 3.4: GPU-composited (was SurfaceView)
        volatile FlvPlayer flvPlayer;
        volatile RtspPlayer rtspPlayer; // 3.3 built-in RTSP
        volatile MediaPlayer mediaPlayer; // for live mute toggle
        // 1.7 FLV diagnostics
        volatile long flvBytes = 0;
        volatile long flvVideoTags = 0;
        volatile long flvAudioTags = 0;
        volatile long flvFrames = 0;
        volatile String flvCodec = "";
        volatile int flvHttpStatus = -1;
        volatile long flvHeadersMs = -1;
        volatile long flvFirstByteMs = -1;
        volatile String playFlvAddr = "";
        volatile boolean flvMissing = false;
        TextView nameView;
        TextView status;
        volatile boolean playing = false;
        volatile long attemptAt = 0;
        volatile int generation = 0;
        String currentProtocol;
        int failCount = 0;
        int reconnects = 0;
        String lastError = "";
        String lastUrl = "";
        String lastRawUrl = "";
        String lastApi = "";
        String lastApiUrl = "";
        int lastPosition = -1;
        long lastPositionAt = 0;
        long bufferingSince = 0;
        Runnable retryTask;
        Runnable countdownTask;
        volatile boolean retryPending = false;
        volatile long retryAtMs = 0;
        String retryReason = "";
        // 1.4 diagnostics / local HLS proxy state
        volatile long preparedAt = 0;
        volatile long firstFrameAt = 0;
        volatile long bufferingTotalMs = 0;
        volatile int videoWidth = 0;
        volatile int videoHeight = 0;
        volatile String playerState = "未启动";
        volatile String upstreamHls = "";
        volatile String proxyFinalUrl = "";
        volatile int playlistFetches = 0;
        volatile int segmentFetches = 0;
        volatile int segmentErrors = 0;
        volatile String lastPlaylistInfo = "";
        volatile String codecInfo = "";
        volatile String proxyError = "";
        // 1.5: server-side channel state + HLS live-edge tracking.
        volatile String playingStatus = "";
        volatile boolean onDemand = false;
        volatile boolean serverPlaying = false;
        volatile long lastSeq = -1;
        volatile long lastSeqAt = 0;
        volatile long firstPlaylistAt = 0;
        volatile int lastSegCount = -1;
        volatile int emptyPlaylists = 0;
        volatile long lastSegHash = 0;
        volatile int sameSegCount = 0;
        volatile String staleInfo = "";
        // 1.6: protocol selection diagnostics. preferred = user setting,
        // currentProtocol = this attempt; switches must say why.
        volatile String protoReason = "";
        volatile String protoSwitchLog = "";
        volatile String chanProtocol = "";
        volatile boolean ptzSupported = false;
        volatile int ptzType = -1;
        volatile boolean ptzFlag = false;
        volatile boolean ptzForce = false;
        volatile String playRtspAddr = "";
        volatile String playHlsAddr = "";
        volatile boolean rtspMissing = false;
    }

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        requestWindowFeature(Window.FEATURE_NO_TITLE);
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_FULLSCREEN);
        installCrashRestart();

        SharedPreferences p = getSharedPreferences(PREFS, MODE_PRIVATE);
        base = p.getString("base", "");
        mode = p.getString("mode", "auto");
        channelCount = p.getInt("count", 4);
        startChannel = p.getInt("start", 1);
        protocol = p.getString("protocol", "FLV");
        username = p.getString("username", "");
        password = p.getString("password", "");
        directUrls = p.getString("directUrls", "");
        soundOn = p.getBoolean("sound", false);
        decoderMode = p.getString("decoderMode", "auto");
        maxPlay = p.contains("maxPlay") ? p.getInt("maxPlay", 0)
                : (Build.VERSION.SDK_INT <= 19 ? 2 : 0);
        stretch = p.getBoolean("stretch", false);
        showLabels = p.getBoolean("labels", true);
        followServer = p.getBoolean("followServer", true);
        ignoreCert = p.getBoolean("ignoreCert", false);
        autoHideOverlay = p.getBoolean("autoHideOverlay", true);
        showClock = p.getBoolean("showClock", true);
        apiType = p.getString("apiType", "auto");
        deviceId = p.getString("deviceId", "");
        updateUrl = p.getString("updateUrl", "");
        cfAccessClientId = trimOrEmpty(p.getString("cfAccessClientId", ""));
        cfAccessClientSecret = trimOrEmpty(
                p.getString("cfAccessClientSecret", ""));
        StretchVideoView.stretchEnabled = stretch;

        netReceiver = new BroadcastReceiver() {
            @Override
            public void onReceive(Context context, Intent intent) {
                if (wallMode && active) {
                    int i = 0;
                    for (final Channel c : channels) {
                        handler.postDelayed(new Runnable() {
                            @Override public void run() { connect(c); }
                        }, i * 1500L);
                        i++;
                    }
                }
            }
        };
        try {
            registerReceiver(netReceiver,
                    new IntentFilter(ConnectivityManager.CONNECTIVITY_ACTION));
        } catch (Exception ignored) {}

        boolean configured = "direct".equals(mode)
                ? directUrls.trim().length() > 0 : base.length() > 0;
        if (!configured) showSettings(); else showWall();

        handler.postDelayed(watchdog, 5000);
        handler.postDelayed(keepAlive, 30000);
        handler.postDelayed(discoveryRefresh, 60000);
        handler.postDelayed(labelMover, 60000);
        handler.postDelayed(clockTask, 500);
        handler.postDelayed(rotationTask, 5000);
    }

    // ---------- 3.2: simultaneous-play limit + rotation ----------
    // Old 4.4 hw decoder stalls (grey cells, dequeue err=-11) and
    // aborts on release with 3 concurrent H.264. Cap how many
    // channels decode at once; the rest wait and rotate in every
    // 20s (window advances by one: one stop + one start per step).
    private boolean inPlayWindow(Channel c) {
        if (maxPlay <= 0 || channels.size() <= maxPlay) return true;
        if (fullscreenIndex >= 0) return c.index == fullscreenIndex;
        int n = channels.size();
        int pos = ((c.index - rotationOffset) % n + n) % n;
        return pos < maxPlay;
    }

    private void pauseChannelForRotation(Channel c) {
        c.generation++;
        if (c.retryTask != null) handler.removeCallbacks(c.retryTask);
        if (c.countdownTask != null) handler.removeCallbacks(c.countdownTask);
        c.retryPending = false;
        c.playing = false;
        c.attemptAt = 0;
        c.mediaPlayer = null;
        try { c.video.stopPlayback(); } catch (Exception ignored) {}
        if (c.flvPlayer != null) { c.flvPlayer.stop(); c.flvPlayer = null; }
            if (c.rtspPlayer != null) { c.rtspPlayer.stop(); c.rtspPlayer = null; }
        c.playerState = "等待轮播";
        setStatus(c, "等待轮播（同时播放上限 " + maxPlay + " 路）");
    }

    /** Apply window: pause out-of-window, stagger-start in-window. */
    private void applyPlayWindow() {
        if (!wallMode || diagMode) return;
        int slot = 0;
        for (final Channel c : channels) {
            if (inPlayWindow(c)) {
                if (!c.playing && !c.retryPending
                        && c.flvPlayer == null && c.rtspPlayer == null) {
                    handler.postDelayed(new Runnable() {
                        @Override public void run() { connect(c); }
                    }, slot * 1500L);
                    slot++;
                }
            } else if (c.playing || c.flvPlayer != null
                    || c.rtspPlayer != null || c.retryPending) {
                pauseChannelForRotation(c);
            } else {
                setStatus(c, "等待轮播（同时播放上限 " + maxPlay + " 路）");
            }
        }
    }

    private final Runnable rotationTask = new Runnable() {
        @Override public void run() {
            handler.postDelayed(this, 5000);
            if (!wallMode || diagMode || !active) return;
            if (maxPlay <= 0 || channels.size() <= maxPlay) return;
            if (fullscreenIndex >= 0) return;
            long now = System.currentTimeMillis();
            if (rotationAt == 0) { rotationAt = now; return; }
            if (now - rotationAt >= 20000) {
                rotationAt = now;
                rotationOffset = (rotationOffset + 1) % channels.size();
                applyPlayWindow();
            }
        }
    };

    private void installCrashRestart() {
        final Thread.UncaughtExceptionHandler def =
                Thread.getDefaultUncaughtExceptionHandler();
        Thread.setDefaultUncaughtExceptionHandler(new Thread.UncaughtExceptionHandler() {
            @Override
            public void uncaughtException(Thread t, Throwable e) {
                try {
                    Intent i = new Intent(MainActivity.this, MainActivity.class);
                    PendingIntent pi = PendingIntent.getActivity(MainActivity.this, 0, i,
                            PendingIntent.FLAG_ONE_SHOT);
                    AlarmManager am = (AlarmManager) getSystemService(ALARM_SERVICE);
                    if (am != null) am.set(AlarmManager.RTC,
                            System.currentTimeMillis() + 3000, pi);
                } catch (Exception ignored) {}
                if (def != null) def.uncaughtException(t, e);
            }
        });
    }

    @Override
    protected void onResume() {
        super.onResume();
        active = true;
        if (wallMode && !diagMode) {
            for (Channel c : channels) if (!c.playing) connect(c);
        }
    }

    @Override
    protected void onPause() {
        active = false;
        // 3.6: never leave a PTZ move running when the app leaves foreground.
        if (ptzActiveDir.length() > 0) ptzStopAll();
        super.onPause();
    }

    @Override
    protected void onDestroy() {
        // 3.7 leak audit: release every long-lived resource here --
        // QR/HLS sockets, PTZ pool, handler queue, receiver, players.
        stopQrConfig();
        if (hlsProxyServer != null) {
            try { hlsProxyServer.close(); } catch (Exception ignored) {}
            hlsProxyServer = null;
        }
        try { ptzExec.shutdownNow(); } catch (Exception ignored) {}
        handler.removeCallbacksAndMessages(null);
        helpBar = null;
        qrOverlay = null;
        if (netReceiver != null) {
            try { unregisterReceiver(netReceiver); } catch (Exception ignored) {}
        }
        for (Channel c : channels) {
            c.mediaPlayer = null;
            try { c.video.stopPlayback(); } catch (Exception ignored) {}
            if (c.flvPlayer != null) { c.flvPlayer.stop(); c.flvPlayer = null; }
            if (c.rtspPlayer != null) { c.rtspPlayer.stop(); c.rtspPlayer = null; }
        }
        channels.clear();
        super.onDestroy();
    }

    // ---------- Settings ----------

    // ---------- UI palette / helpers ----------
    // 3.8: Flyme-style light refresh for settings/QR/diagnostics/PTZ:
    // pale grey-blue page, white rounded cards, thin hairline dividers,
    // generous whitespace, soft Flyme blue accent. Rounded corners are
    // solid-fill GradientDrawables only (no gradient, no stroke, no
    // alpha, no state lists) painted directly in event handlers, so
    // API 19 renders them as plain solid shapes. The video wall itself
    // stays near-black for picture contrast; labels over video stay
    // dark pills with white text.
    private static final int UI_BG = Color.rgb(242, 245, 248);
    private static final int UI_CARD = Color.WHITE;
    private static final int UI_TRACK = Color.rgb(237, 241, 245);
    private static final int UI_STROKE = Color.rgb(227, 233, 240);
    private static final int UI_TEXT = Color.rgb(38, 50, 61);
    private static final int UI_MUTED = Color.rgb(122, 138, 153);
    private static final int UI_FAINT = Color.rgb(105, 120, 135); // 3.9: darker, version/diag small text must read in screenshots
    private static final int UI_ACCENT = Color.rgb(25, 140, 255);
    private static final int UI_INPUT = Color.rgb(240, 243, 247);
    private static final int UI_INPUT_FOCUS = Color.rgb(255, 232, 179); // 3.9: amber tint, clearly deeper than UI_INPUT
    private static final int UI_BTN = Color.rgb(237, 241, 245);
    // 3.9: focus was the SAME blue as UI_ACCENT, so a focused primary
    // button showed zero change on the remote. Focus is now solid
    // amber with dark text -- distinct from normal (pale grey/blue),
    // selected (white pill / accent blue) and pressed (deep blue).
    private static final int UI_FOCUS = Color.rgb(255, 183, 0);
    private static final int UI_FOCUS_TEXT = Color.rgb(38, 50, 61);
    private static final int UI_PRESS = Color.rgb(0, 110, 220);
    private static final int UI_OK = Color.rgb(46, 176, 110);
    private static final int UI_WARN = Color.rgb(245, 166, 35);
    private static final int UI_ERR = Color.rgb(240, 82, 82);
    private static final int UI_IDLE = Color.rgb(148, 163, 184);
    private static final int UI_DANGER = Color.rgb(238, 76, 76);
    private static final int UI_WALL_BG = Color.rgb(3, 6, 10);
    private static final int UI_CELL = Color.rgb(18, 24, 32);
    private static final int UI_LABEL_BG = Color.rgb(20, 28, 36);

    /** Solid-fill rounded background (Flyme card/button shape). */
    private GradientDrawable roundedBg(int color, int radiusDp) {
        GradientDrawable d = new GradientDrawable();
        d.setShape(GradientDrawable.RECTANGLE);
        d.setColor(color);
        d.setCornerRadius(dp(radiusDp));
        return d;
    }
    private void setRoundedBg(View v, int color, int radiusDp) {
        // setBackgroundDrawable: the API 19 spelling (setBackground is 16+
        // too, but this keeps old-firmware behaviour identical).
        v.setBackgroundDrawable(roundedBg(color, radiusDp));
    }

    /** Force software rendering: some 4.4 TV GPUs garble HW-accelerated
     *  gradient/alpha layers (ghosting, blank controls in user video). */
    private void softwareLayer(View v) {
        try { v.setLayerType(View.LAYER_TYPE_SOFTWARE, null); }
        catch (Exception ignored) {}
    }

    /** Direct-paint focus/press feedback, no drawable state lists. */
    private void paintState(View v, boolean pressed, boolean focused,
                            int normalBg, int normalFg) {
        if (pressed) {
            setRoundedBg(v, UI_PRESS, 14);
            if (v instanceof TextView) ((TextView) v).setTextColor(Color.WHITE);
        } else if (focused) {
            setRoundedBg(v, UI_FOCUS, 14);
            if (v instanceof TextView) ((TextView) v).setTextColor(UI_FOCUS_TEXT);
        } else {
            setRoundedBg(v, normalBg, 14);
            if (v instanceof TextView) ((TextView) v).setTextColor(normalFg);
        }
        v.invalidate();
    }

    private LinearLayout card(LinearLayout parent, String title) {
        // Flyme card: white rounded rectangle on the pale page, title in
        // dark text, one hairline divider, no accent strip.
        LinearLayout outer = new LinearLayout(this);
        outer.setOrientation(LinearLayout.VERTICAL);
        setRoundedBg(outer, UI_CARD, 18);
        softwareLayer(outer);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT);
        lp.topMargin = dp(14);
        outer.setLayoutParams(lp);
        LinearLayout c = new LinearLayout(this);
        c.setOrientation(LinearLayout.VERTICAL);
        c.setPadding(dp(24), dp(20), dp(24), dp(22));
        outer.addView(c, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT));
        TextView t = new TextView(this);
        t.setText(title);
        t.setTextColor(UI_TEXT);
        t.setTextSize(18);
        t.setTypeface(Typeface.DEFAULT_BOLD);
        t.setPadding(0, 0, 0, dp(12));
        c.addView(t);
        View divider = new View(this);
        divider.setBackgroundColor(UI_STROKE);
        c.addView(divider, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, dp(1)));
        parent.addView(outer);
        return c;
    }

    // 3.7: secondary explanations live in a bottom help bar, shown when
    // a control gains remote focus or is long-pressed, instead of long
    // always-visible paragraphs crowding the settings page.
    private void showHelp(String text) {
        if (helpBar != null && text != null && text.length() > 0)
            helpBar.setText(text);
    }
    private void attachHelp(final View v, final String text) {
        if (v == null || text == null) return;
        v.setTag(text);
        v.setOnLongClickListener(new View.OnLongClickListener() {
            @Override public boolean onLongClick(View x) {
                showHelp(text);
                Toast.makeText(MainActivity.this, text, Toast.LENGTH_LONG).show();
                return true;
            }
        });
    }
    private void helpOnFocus(View v) {
        if (v != null && v.getTag() instanceof String)
            showHelp((String) v.getTag());
    }

    private Button styledButton(String text, boolean primary) {
        Button b = new Button(this);
        b.setText(text);
        b.setTextSize(primary ? 17 : 16);
        b.setTypeface(Typeface.DEFAULT_BOLD);
        b.setAllCaps(false);
        final int bg = primary ? UI_ACCENT : UI_BTN;
        final int fg = primary ? Color.WHITE : UI_TEXT;
        b.setTextColor(fg);
        setRoundedBg(b, bg, 14);
        b.setMinHeight(dp(56));
        b.setPadding(dp(20), dp(12), dp(20), dp(12));
        b.setFocusable(true);
        softwareLayer(b);
        b.setOnFocusChangeListener(new View.OnFocusChangeListener() {
            @Override public void onFocusChange(View v, boolean has) {
                paintState(v, v.isPressed(), has, bg, fg);
                if (has) helpOnFocus(v);
            }
        });
        return b;
    }

    private TextView label(String text) {
        TextView t = new TextView(this);
        t.setText(text);
        t.setTextColor(UI_MUTED);
        t.setTextSize(14);
        t.setLineSpacing(0, 1.15f);
        t.setPadding(dp(2), dp(18), 0, dp(8));
        // Long hints must wrap on TV boxes (4.4): never single-line/ellipsize.
        t.setSingleLine(false);
        t.setHorizontallyScrolling(false);
        t.setEllipsize(null);
        t.setLayoutParams(new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT));
        return t;
    }

    private EditText input(String value, boolean number) {
        EditText e = new EditText(this);
        e.setText(value);
        e.setTextColor(UI_TEXT);
        e.setHintTextColor(UI_FAINT);
        setRoundedBg(e, UI_INPUT, 12);
        e.setTextSize(16);
        e.setOnFocusChangeListener(new View.OnFocusChangeListener() {
            @Override public void onFocusChange(View v, boolean has) {
                setRoundedBg(v, has ? UI_INPUT_FOCUS : UI_INPUT, 12);
                v.invalidate();
                if (has) helpOnFocus(v);
            }
        });
        e.setSingleLine(true);
        e.setMinHeight(dp(54));
        e.setPadding(dp(16), dp(12), dp(16), dp(12));
        if (number) e.setInputType(InputType.TYPE_CLASS_NUMBER);
        return e;
    }

    /**
     * 2.1: single-choice segmented control built from plain Buttons.
     * The RadioGroup/RadioButton version rendered as a blank strip on the
     * user's Android 4.4 TV box even after the 2.0 LayoutParams fix, so
     * stop patching it: plain Buttons in a horizontal LinearLayout with
     * explicit height (52dp) and weight=1 widths render reliably on
     * API 19, are touchable and remote-focusable, and the selected item
     * gets an accent background + check mark so it is obvious on a TV.
     */
    private class SegGroup {
        final LinearLayout view;
        final TextView[] btns;
        final String[] labels;
        final String[] values;
        final String name;
        int selected;

        SegGroup(String name, String[] labels, String[] values, String current) {
            this.name = name;
            this.labels = labels;
            this.values = values;
            view = new LinearLayout(MainActivity.this);
            view.setOrientation(LinearLayout.HORIZONTAL);
            setRoundedBg(view, UI_TRACK, 14);
            view.setPadding(dp(4), dp(4), dp(4), dp(4));
            softwareLayer(view);
            view.setLayoutParams(new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, dp(66)));
            btns = new TextView[labels.length];
            selected = 0;
            for (int i = 0; i < values.length; i++) {
                if (values[i].equals(current)) selected = i;
            }
            for (int i = 0; i < labels.length; i++) {
                final int idx = i;
                // TextView, not Button: no theme background/all-caps/min-size
                // surprises on old TV firmware; we paint every state ourselves.
                TextView b = new TextView(MainActivity.this);
                b.setTextSize(16);
                b.setTypeface(Typeface.DEFAULT_BOLD);
                b.setGravity(Gravity.CENTER);
                b.setSingleLine(false);
                b.setFocusable(true);
                b.setClickable(true);
                b.setMinHeight(dp(58));
                b.setPadding(dp(8), dp(8), dp(8), dp(8));
                LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                        0, dp(58), 1f);
                if (i < labels.length - 1) lp.rightMargin = dp(6);
                b.setLayoutParams(lp);
                b.setOnClickListener(new View.OnClickListener() {
                    @Override public void onClick(View v) { select(idx); }
                });
                b.setOnFocusChangeListener(new View.OnFocusChangeListener() {
                    @Override public void onFocusChange(View v, boolean has) {
                        refresh();
                        if (has) helpOnFocus(v);
                    }
                });
                btns[i] = b;
                view.addView(b);
            }
            refresh();
        }

        void select(int idx) {
            selected = idx;
            refresh();
        }

        String value() { return values[selected]; }

        void setHelp(String text) {
            for (TextView b : btns) attachHelp(b, text);
        }
        void selectByValue(String v) {
            for (int i = 0; i < values.length; i++) {
                if (values[i].equals(v)) { select(i); return; }
            }
        }

        private void refresh() {
            for (int i = 0; i < btns.length; i++) {
                boolean sel = i == selected;
                boolean foc = btns[i].isFocused();
                btns[i].setText((sel ? "\u2713 " : "") + labels[i]);
                // Flyme segmented: selected = white pill + blue text on
                // the grey track; remote focus = solid amber + dark
                // text (3.9) so focus is never confused with selection
                // or with the accent-blue primary buttons on a TV.
                if (foc) {
                    setRoundedBg(btns[i], UI_FOCUS, 11);
                    btns[i].setTextColor(UI_FOCUS_TEXT);
                } else if (sel) {
                    setRoundedBg(btns[i], Color.WHITE, 11);
                    btns[i].setTextColor(UI_ACCENT);
                } else {
                    setRoundedBg(btns[i], UI_TRACK, 11);
                    btns[i].setTextColor(UI_MUTED);
                }
                btns[i].invalidate();
            }
        }

        String diag() {
            StringBuilder d = new StringBuilder();
            d.append(name).append(" row ").append(view.getWidth())
             .append("x").append(view.getHeight())
             .append(" vis=").append(view.getVisibility());
            for (int i = 0; i < btns.length; i++) {
                d.append(" | ").append(labels[i]).append(" ")
                 .append(btns[i].getWidth()).append("x")
                 .append(btns[i].getHeight())
                 .append(" vis=").append(btns[i].getVisibility())
                 .append(btns[i].isShown() ? " shown" : " NOT-shown");
            }
            return d.toString();
        }
    }

    private CheckBox check(String text, boolean value) {
        CheckBox c = new CheckBox(this);
        c.setText(text);
        c.setTextColor(UI_TEXT);
        c.setTextSize(16);
        c.setChecked(value);
        c.setSingleLine(false);
        c.setLineSpacing(0, 1.15f);
        c.setMinHeight(dp(52));
        c.setPadding(dp(14), dp(10), dp(14), dp(10));
        setRoundedBg(c, UI_BTN, 12);
        softwareLayer(c);
        LinearLayout.LayoutParams clp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT);
        clp.topMargin = dp(8);
        c.setLayoutParams(clp);
        c.setOnFocusChangeListener(new View.OnFocusChangeListener() {
            @Override public void onFocusChange(View v, boolean has) {
                paintState(v, false, has, UI_BTN, UI_TEXT);
                if (has) helpOnFocus(v);
            }
        });
        return c;
    }

    private void stopAll() {
        for (Channel c : channels) {
            c.generation++;
            if (c.retryTask != null) handler.removeCallbacks(c.retryTask);
            if (c.countdownTask != null) handler.removeCallbacks(c.countdownTask);
            c.retryPending = false;
            c.mediaPlayer = null;
            try { c.video.stopPlayback(); } catch (Exception ignored) {}
            if (c.flvPlayer != null) { c.flvPlayer.stop(); c.flvPlayer = null; }
            if (c.rtspPlayer != null) { c.rtspPlayer.stop(); c.rtspPlayer = null; }
        }
        channels.clear();
    }

    // ---------- 2.3: saved URL history (addresses only, no credentials) ----------

    private static class HistoryEntry {
        String url; long ts;
        HistoryEntry(String u, long t) { url = u; ts = t; }
    }

    /** Strip any user:password@ userinfo so history never stores credentials. */
    private String stripUserInfo(String url) {
        return url == null ? "" : url.replaceAll("://[^/@]+@", "://");
    }

    private List<HistoryEntry> loadHistory() {
        List<HistoryEntry> out = new ArrayList<HistoryEntry>();
        try {
            JSONArray arr = new JSONArray(getSharedPreferences(PREFS, MODE_PRIVATE)
                    .getString("urlHistory", "[]"));
            for (int i = 0; i < arr.length() && out.size() < 8; i++) {
                JSONObject o = arr.optJSONObject(i);
                if (o != null && o.optString("url").length() > 0) {
                    out.add(new HistoryEntry(o.optString("url"), o.optLong("ts")));
                }
            }
        } catch (Exception ignored) {}
        return out;
    }

    private void saveHistory(List<HistoryEntry> list) {
        try {
            JSONArray arr = new JSONArray();
            for (HistoryEntry e : list) {
                arr.put(new JSONObject().put("url", e.url).put("ts", e.ts));
            }
            getSharedPreferences(PREFS, MODE_PRIVATE).edit()
                    .putString("urlHistory", arr.toString()).commit();
        } catch (Exception ignored) {}
    }

    /** Record an address after a successful save/test. Dedup, newest first, max 8. */
    private void recordHistory(String rawUrl) {
        String url = stripUserInfo(normalizeBase(rawUrl == null ? "" : rawUrl.trim()));
        if (url.length() == 0) return;
        List<HistoryEntry> list = loadHistory();
        for (int i = list.size() - 1; i >= 0; i--) {
            if (list.get(i).url.equals(url)) list.remove(i);
        }
        list.add(0, new HistoryEntry(url, System.currentTimeMillis()));
        while (list.size() > 8) list.remove(list.size() - 1);
        saveHistory(list);
    }

    private void renderHistory(final LinearLayout box, final EditText baseInput) {
        box.removeAllViews();
        final List<HistoryEntry> list = loadHistory();
        if (list.isEmpty()) {
            TextView none = label("暂无保存记录，保存或测试连接成功后会自动记在这里。");
            box.addView(none);
            return;
        }
        SimpleDateFormat fmt = new SimpleDateFormat("MM-dd HH:mm", Locale.US);
        for (final HistoryEntry e : list) {
            LinearLayout row = new LinearLayout(this);
            row.setOrientation(LinearLayout.HORIZONTAL);
            row.setPadding(0, dp(4), 0, dp(4));
            final TextView item = new TextView(this);
            item.setText(e.url + "  ·  " + fmt.format(new Date(e.ts)));
            item.setTextColor(UI_TEXT);
            item.setTextSize(15);
            item.setGravity(Gravity.CENTER_VERTICAL);
            setRoundedBg(item, UI_BTN, 12);
            item.setPadding(dp(14), dp(8), dp(14), dp(8));
            item.setMinHeight(dp(52));
            item.setFocusable(true);
            item.setClickable(true);
            item.setLayoutParams(new LinearLayout.LayoutParams(0,
                    ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
            item.setOnFocusChangeListener(new View.OnFocusChangeListener() {
                @Override public void onFocusChange(View v, boolean has) {
                    paintState(v, false, has, UI_BTN, UI_TEXT);
                }
            });
            item.setOnClickListener(new View.OnClickListener() {
                @Override public void onClick(View v) {
                    baseInput.setText(e.url);
                    Toast.makeText(MainActivity.this,
                            "已填入历史地址，确认后点保存", Toast.LENGTH_SHORT).show();
                }
            });
            row.addView(item);
            final TextView del = new TextView(this);
            del.setText("删除");
            del.setTextColor(Color.WHITE);
            del.setTextSize(15);
            del.setGravity(Gravity.CENTER);
            setRoundedBg(del, UI_DANGER, 12);
            del.setPadding(dp(14), dp(8), dp(14), dp(8));
            del.setMinHeight(dp(52));
            del.setFocusable(true);
            del.setClickable(true);
            LinearLayout.LayoutParams dlp = new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT);
            dlp.leftMargin = dp(8);
            del.setLayoutParams(dlp);
            del.setOnFocusChangeListener(new View.OnFocusChangeListener() {
                @Override public void onFocusChange(View v, boolean has) {
                    paintState(v, false, has, UI_DANGER, Color.WHITE);
                }
            });
            del.setOnClickListener(new View.OnClickListener() {
                @Override public void onClick(View v) {
                    List<HistoryEntry> cur = loadHistory();
                    for (int i = cur.size() - 1; i >= 0; i--) {
                        if (cur.get(i).url.equals(e.url)) cur.remove(i);
                    }
                    saveHistory(cur);
                    renderHistory(box, baseInput);
                }
            });
            row.addView(del);
            box.addView(row);
        }
        Button clear = styledButton("清空历史记录", false);
        LinearLayout.LayoutParams clp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT);
        clp.topMargin = dp(8);
        clear.setLayoutParams(clp);
        clear.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) {
                saveHistory(new ArrayList<HistoryEntry>());
                renderHistory(box, baseInput);
            }
        });
        box.addView(clear);
    }

    // ---------- 2.3: phone-fill via QR + temporary LAN config page ----------
    // TV boxes have no camera, so scanning happens on the phone: the box
    // shows a QR code for a one-time LAN URL, the phone opens a form and
    // submits the EasyNVR settings back to the box. Token is single-use,
    // the server auto-closes after 5 minutes or on submit, and the
    // password is never written to any log.

    // 2.4: 2.3 lanIp() returned the FIRST 192.168/10 address enumerated,
    // so on boxes with several interfaces (ethernet + wifi + hotspot/VPN)
    // the QR could carry an address on a subnet the phone cannot reach
    // (user saw a *.189 address that did not work). Now enumerate every
    // IPv4, score candidates (default-route interface and gateway subnet
    // first, then eth/wlan, then same /24 as the configured EasyNVR host),
    // exclude virtual/link-local/loopback, and let the user pick another
    // candidate on the QR screen with the remote; QR refreshes in place.
    // The config server already binds the wildcard address, so switching
    // the displayed IP needs no server restart.
    private static class IpCand {
        String iface = "", ip = "", note = "";
        int prefix = 24, score = 0;
        boolean candidate = false;
        boolean ipv6 = false; // 3.7
        String urlHost() { return ipv6 ? "[" + ip + "]" : ip; }
    }

    private static long ipv4ToLong(String ip) {
        try {
            String[] p = ip.split("\\.");
            if (p.length != 4) return -1;
            long v = 0;
            for (String x : p) v = (v << 8) | (Long.parseLong(x) & 0xFF);
            return v;
        } catch (Exception e) { return -1; }
    }

    private static boolean sameSubnet(String a, String b, int prefix) {
        long x = ipv4ToLong(a), y = ipv4ToLong(b);
        if (x < 0 || y < 0) return false;
        int p = prefix < 0 || prefix > 32 ? 24 : prefix;
        long mask = p == 0 ? 0 : (0xFFFFFFFFL << (32 - p)) & 0xFFFFFFFFL;
        return (x & mask) == (y & mask);
    }

    private static boolean isPrivateIpv4(String ip) {
        long v = ipv4ToLong(ip);
        if (v < 0) return false;
        long a = (v >> 24) & 0xFF, b = (v >> 16) & 0xFF;
        return a == 10 || (a == 192 && b == 168) || (a == 172 && b >= 16 && b <= 31);
    }

    /** Default gateway + its interface from /proc/net/route (API 19 safe,
     *  works for ethernet too, unlike WifiManager DhcpInfo). */
    private String[] defaultGateway() {
        String[] out = new String[]{"", ""};
        BufferedReader br = null;
        try {
            br = new BufferedReader(new InputStreamReader(
                    new java.io.FileInputStream("/proc/net/route"), "UTF-8"));
            String line;
            int bestMetric = Integer.MAX_VALUE;
            while ((line = br.readLine()) != null) {
                String[] f = line.trim().split("\\s+");
                if (f.length < 8 || !"00000000".equals(f[1])) continue;
                long gw = Long.parseLong(f[2], 16);
                if (gw == 0) continue;
                int metric = 0;
                try { metric = Integer.parseInt(f[6]); } catch (Exception ignored) {}
                if (metric >= bestMetric) continue;
                bestMetric = metric;
                out[0] = (gw & 0xFF) + "." + ((gw >> 8) & 0xFF) + "."
                        + ((gw >> 16) & 0xFF) + "." + ((gw >> 24) & 0xFF);
                out[1] = f[0];
            }
        } catch (Exception ignored) {
        } finally {
            if (br != null) try { br.close(); } catch (Exception ignored) {}
        }
        return out;
    }

    private String configuredHostIp() {
        String b = qrPrefillBase != null && qrPrefillBase.length() > 0
                ? qrPrefillBase : base;
        if (b == null) return "";
        java.util.regex.Matcher m = java.util.regex.Pattern
                .compile("(\\d{1,3}\\.\\d{1,3}\\.\\d{1,3}\\.\\d{1,3})").matcher(b);
        return m.find() && isPrivateIpv4(m.group(1)) ? m.group(1) : "";
    }

    /** All IPv4 addresses with scoring; candidates sorted best-first. */
    private List<IpCand> collectIpCands() {
        List<IpCand> all = new ArrayList<IpCand>();
        String[] gw = defaultGateway();
        String serverIp = configuredHostIp();
        try {
            Enumeration<NetworkInterface> ifs = NetworkInterface.getNetworkInterfaces();
            for (NetworkInterface ni : Collections.list(ifs)) {
                String name = ni.getName() == null ? "" : ni.getName();
                String low = name.toLowerCase(Locale.US);
                for (InterfaceAddress ia : ni.getInterfaceAddresses()) {
                    InetAddress a = ia.getAddress();
                    if (a == null) continue;
                    String ip = a.getHostAddress();
                    if (ip == null) continue;
                    IpCand c = new IpCand();
                    c.iface = name;
                    c.ipv6 = ip.contains(":");
                    if (c.ipv6) {
                        int zone = ip.indexOf('%');
                        if (zone >= 0) ip = ip.substring(0, zone);
                    }
                    c.ip = ip;
                    c.prefix = ia.getNetworkPrefixLength();
                    boolean virtualName = low.startsWith("tun") || low.startsWith("ppp")
                            || low.startsWith("docker") || low.startsWith("veth")
                            || low.startsWith("rmnet") || low.startsWith("dummy")
                            || low.startsWith("sit") || low.startsWith("wg")
                            || low.startsWith("zt") || low.contains("tailscale")
                            || low.startsWith("rndis") || low.startsWith("usb");
                    if (!ni.isUp()) c.note = "接口未启用";
                    else if (ni.isLoopback() || a.isLoopbackAddress()) c.note = "回环";
                    else if (ip.startsWith("169.254.")) c.note = "链路本地(没拿到DHCP)";
                    else if (ip.startsWith("0.") || a.isMulticastAddress()) c.note = "不可用";
                    else if (virtualName || ni.isVirtual()) c.note = "虚拟接口";
                    else if (c.ipv6) {
                        // 3.7: global/ULA IPv6 are QR candidates too
                        // (bracketed in URL), scored below IPv4 so the
                        // same-LAN IPv4 stays the default. Link-local
                        // fe80:: needs a zone id phones cannot use.
                        String lowIp = ip.toLowerCase(Locale.US);
                        if (a.isLinkLocalAddress() || lowIp.startsWith("fe8")
                                || lowIp.startsWith("fe9")
                                || lowIp.startsWith("fea")
                                || lowIp.startsWith("feb")) {
                            c.note = "IPv6链路本地(扫码不可用)";
                        } else {
                            c.candidate = true;
                            c.score += 20;
                            if (low.startsWith("eth")) c.score += 15;
                            else if (low.startsWith("wlan")) c.score += 12;
                            if (gw[1].length() > 0 && gw[1].equals(name))
                                c.score += 30;
                            boolean ula = lowIp.startsWith("fc")
                                    || lowIp.startsWith("fd");
                            c.note = ula ? "IPv6候选(ULA)" : "IPv6候选(公网)";
                        }
                    }
                    else {
                        c.candidate = true;
                        if (isPrivateIpv4(ip)) c.score += 50;
                        if (ip.startsWith("192.168.")) c.score += 10;
                        if (low.startsWith("eth")) c.score += 40;
                        else if (low.startsWith("wlan")) c.score += 35;
                        else if (low.startsWith("en")) c.score += 30;
                        else if (low.startsWith("ap") || low.startsWith("swlan"))
                            c.score -= 30; // hotspot side, phone usually not here
                        if (gw[1].length() > 0 && gw[1].equals(name)) c.score += 100;
                        if (gw[0].length() > 0 && sameSubnet(ip, gw[0], c.prefix))
                            c.score += 80;
                        if (serverIp.length() > 0 && sameSubnet(ip, serverIp, 24))
                            c.score += 60;
                        if (c.prefix == 24) c.score += 5;
                        c.note = "候选";
                    }
                    all.add(c);
                }
            }
        } catch (Exception e) {
            qrIpError = String.valueOf(e);
        }
        Collections.sort(all, new Comparator<IpCand>() {
            @Override public int compare(IpCand x, IpCand y) {
                if (x.candidate != y.candidate) return x.candidate ? -1 : 1;
                if (x.score != y.score) return y.score - x.score;
                int n = x.iface.compareTo(y.iface);
                return n != 0 ? n : x.ip.compareTo(y.ip);
            }
        });
        return all;
    }

    private List<IpCand> ipCandidates() {
        List<IpCand> out = new ArrayList<IpCand>();
        for (IpCand c : collectIpCands()) if (c.candidate) out.add(c);
        return out;
    }

    private String networkDiagText() {
        String[] gw = defaultGateway();
        StringBuilder sb = new StringBuilder();
        sb.append("本机网络接口 (扫码IP候选, 含IPv6):\n");
        sb.append("  默认网关: ").append(gw[0].length() > 0 ? gw[0] : "未知")
          .append("  出口接口: ").append(gw[1].length() > 0 ? gw[1] : "未知")
          .append("\n");
        List<IpCand> all = collectIpCands();
        if (all.isEmpty()) sb.append("  (没枚举到 IPv4 地址)\n");
        boolean first = true;
        for (IpCand c : all) {
            sb.append("  ").append(c.candidate && first ? "★默认 " : "  ")
              .append(c.iface).append("  ").append(c.ip)
              .append("/").append(c.prefix)
              .append("  ").append(c.note);
            if (c.candidate) sb.append(" 分=").append(c.score);
            sb.append("\n");
            if (c.candidate) first = false;
        }
        sb.append("  本机IPv6: ").append(ipv6Summary()).append("\n");
        sb.append("  扫码打不开时在扫码页换一个与手机同网段的候选 IP。\n\n");
        return sb.toString();
    }

    /** 3.7: one-line IPv6 summary (global first, then ULA). */
    private String ipv6Summary() {
        StringBuilder sb = new StringBuilder();
        for (IpCand c : collectIpCands()) {
            if (!c.ipv6 || !c.candidate) continue;
            if (sb.length() > 0) sb.append("  ");
            sb.append(c.ip).append("/").append(c.prefix)
              .append(" (").append(c.iface).append(")");
        }
        return sb.length() > 0 ? sb.toString()
                : "无公网/ULA IPv6（网络或盒子不支持）";
    }

    /** 3.7: settings-page local network card text. */
    private String localNetworkText() {
        List<IpCand> cands = ipCandidates();
        String v4 = "无";
        for (IpCand c : cands) if (!c.ipv6) { v4 = c.ip + " (" + c.iface + ")"; break; }
        return "IPv4: " + v4 + "\nIPv6: " + ipv6Summary();
    }

    private String lanIp() {
        List<IpCand> cands = ipCandidates();
        return cands.isEmpty() ? "" : cands.get(0).ip;
    }

    private Bitmap qrBitmap(String text) {
        QrCode qr = QrCode.encode(text);
        int border = 4, scale = Math.max(4, 640 / (qr.size + border * 2));
        int dim = (qr.size + border * 2) * scale;
        Bitmap bmp = Bitmap.createBitmap(dim, dim, Bitmap.Config.RGB_565);
        Canvas canvas = new Canvas(bmp);
        canvas.drawColor(Color.WHITE);
        Paint paint = new Paint();
        paint.setColor(Color.BLACK);
        for (int y = 0; y < qr.size; y++) {
            for (int x = 0; x < qr.size; x++) {
                if (qr.get(x, y)) {
                    canvas.drawRect((x + border) * scale, (y + border) * scale,
                            (x + border + 1) * scale, (y + border + 1) * scale, paint);
                }
            }
        }
        return bmp;
    }

    private void stopQrConfig() {
        handler.removeCallbacks(qrTimeoutTask);
        qrToken = "";
        qrDeadline = 0;
        if (qrServer != null) {
            try { qrServer.close(); } catch (Exception ignored) {}
            qrServer = null;
        }
    }

    private void paintQrIpButtons(List<IpCand> cands, List<TextView> btns, int sel) {
        for (int i = 0; i < btns.size() && i < cands.size(); i++) {
            TextView b = btns.get(i);
            IpCand c = cands.get(i);
            b.setText((i == sel ? "✓ 当前 " : "      ") + c.ip + "  (" + c.iface
                    + "/" + c.prefix + (i == 0 ? "，推荐" : "") + ")");
            // 3.9: focus = amber + dark text whether selected or not
            // (was: selected+focused stayed accent blue, unselected+
            // focused was near-invisible pale blue).
            if (b.isFocused()) {
                setRoundedBg(b, UI_FOCUS, 12);
                b.setTextColor(UI_FOCUS_TEXT);
            } else if (i == sel) {
                setRoundedBg(b, UI_ACCENT, 12);
                b.setTextColor(Color.WHITE);
            } else {
                setRoundedBg(b, UI_BTN, 12);
                b.setTextColor(UI_TEXT);
            }
            b.invalidate();
        }
    }

    // 2.7: QR page is a full-screen overlay on top of settings, NOT an
    // AlertDialog with a ScrollView custom view. On the user's device
    // (2.6 screenshot) that dialog showed title/close but a completely
    // blank content area (background color only, white QR plate missing
    // too, scrollbar present) -- children were not drawn at all. Root
    // cause not proven on that device, so this build removes the whole
    // suspect stack: no AlertDialog, no outer ScrollView, no software
    // layer on the container, explicit LayoutParams on every child,
    // QR size derived from the actual screen height. Every failure
    // (no IP, server start, QR encode) is shown as text on the page
    // itself plus a diag footer with candidate count / port / QR
    // result / measured sizes -- never a blank page.
    private void closeQrPage() {
        stopQrConfig();
        if (qrOverlay != null) {
            ViewGroup parent = (ViewGroup) qrOverlay.getParent();
            if (parent != null) parent.removeView(qrOverlay);
            qrOverlay = null;
        }
        qrStatusView = null;
    }

    private TextView qrText(String text, int color, int sp, boolean bold,
                            int gravity) {
        TextView t = new TextView(this);
        t.setText(text);
        t.setTextColor(color);
        t.setTextSize(sp);
        if (bold) t.setTypeface(Typeface.DEFAULT_BOLD);
        t.setGravity(gravity);
        t.setBackgroundColor(UI_BG);
        return t;
    }

    private void showQrConfig() {
        try {
            showQrConfigInner();
        } catch (Exception e) {
            // Last resort: an error page with the exception, not blank.
            qrDiagText = "扫码页构建异常: " + e;
            try {
                closeQrPage();
                LinearLayout page = new LinearLayout(this);
                page.setOrientation(LinearLayout.VERTICAL);
                page.setBackgroundColor(UI_BG);
                page.setPadding(dp(28), dp(24), dp(28), dp(24));
                TextView err = qrText("扫码页打开失败\n\n" + e
                        + "\n\n请截图发回，或先用旧办法（adb/U盘）更新。",
                        UI_ERR, 18, true, Gravity.LEFT);
                page.addView(err, new LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f));
                Button close = styledButton("关闭", true);
                close.setOnClickListener(new View.OnClickListener() {
                    @Override public void onClick(View v) { closeQrPage(); }
                });
                page.addView(close, new LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT, dp(56)));
                FrameLayout content = (FrameLayout) findViewById(
                        android.R.id.content);
                content.addView(page, new FrameLayout.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT,
                        ViewGroup.LayoutParams.MATCH_PARENT));
                qrOverlay = page;
                close.requestFocus();
            } catch (Exception ignored) {
                Toast.makeText(this, "扫码页打开失败：" + e,
                        Toast.LENGTH_LONG).show();
            }
        }
    }

    private void showQrConfigInner() {
        closeQrPage();
        qrPrefillBase = setBaseInput != null ? setBaseInput.getText().toString() : base;
        qrPrefillUser = setUserInput != null ? setUserInput.getText().toString() : username;
        qrPrefillMode = setModeGroup != null ? setModeGroup.value() : mode;
        qrPrefillProto = setProtoGroup != null ? setProtoGroup.value() : protocol;
        qrIpError = "";
        final List<IpCand> cands = ipCandidates();
        String serverError = "";
        int port = 0;
        if (!cands.isEmpty()) {
            try {
                qrServer = new ServerSocket(0);
                byte[] raw = new byte[8];
                new SecureRandom().nextBytes(raw);
                StringBuilder tok = new StringBuilder();
                for (byte b : raw)
                    tok.append(String.format(Locale.US, "%02x", b & 0xFF));
                qrToken = tok.toString();
                qrDeadline = System.currentTimeMillis() + 5 * 60 * 1000L;
                port = qrServer.getLocalPort();
            } catch (Exception e) {
                serverError = String.valueOf(e);
                stopQrConfig();
            }
        }
        final int fPort = port;
        final boolean serving = port > 0;
        final int[] sel = new int[]{0};
        final String[] qrResult = new String[]{"未生成"};

        // QR size from real screen height so it fits landscape phones
        // (short height) and TV boxes alike.
        android.util.DisplayMetrics dm = getResources().getDisplayMetrics();
        int heightDp = (int) (dm.heightPixels / dm.density);
        int qrDp = Math.max(170, Math.min(320, heightDp - 120));

        LinearLayout page = new LinearLayout(this);
        page.setOrientation(LinearLayout.HORIZONTAL);
        page.setBackgroundColor(UI_BG);
        page.setPadding(dp(28), dp(20), dp(28), dp(20));

        // Left: white plate + QR image, explicit sizes.
        LinearLayout left = new LinearLayout(this);
        left.setOrientation(LinearLayout.VERTICAL);
        left.setBackgroundColor(UI_BG);
        left.setGravity(Gravity.CENTER);
        final ImageView img = new ImageView(this);
        img.setBackgroundColor(Color.WHITE);
        img.setScaleType(ImageView.ScaleType.FIT_XY);
        FrameLayout plate = new FrameLayout(this);
        setRoundedBg(plate, Color.WHITE, 18);
        plate.setPadding(dp(16), dp(16), dp(16), dp(16));
        plate.addView(img, new FrameLayout.LayoutParams(dp(qrDp), dp(qrDp)));
        LinearLayout.LayoutParams plateLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT);
        plateLp.gravity = Gravity.CENTER_HORIZONTAL;
        left.addView(plate, plateLp);
        final TextView urlView = qrText("", UI_ACCENT, 14, true,
                Gravity.CENTER);
        urlView.setPadding(dp(6), dp(10), dp(6), 0);
        left.addView(urlView, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT));
        page.addView(left, new LinearLayout.LayoutParams(
                dp(qrDp + 48), ViewGroup.LayoutParams.MATCH_PARENT));

        // Right: title, hint, IP candidates, status, diag, close.
        LinearLayout right = new LinearLayout(this);
        right.setOrientation(LinearLayout.VERTICAL);
        right.setBackgroundColor(UI_BG);
        right.setPadding(dp(20), 0, 0, 0);
        TextView title = qrText("手机扫码填入 / 上传更新", UI_TEXT, 24,
                true, Gravity.LEFT);
        right.addView(title, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT));
        final TextView hint = qrText("", UI_MUTED, 15, false, Gravity.LEFT);
        hint.setLineSpacing(0, 1.2f);
        hint.setPadding(0, dp(8), 0, 0);
        right.addView(hint, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT));
        TextView ipLabel = qrText(cands.size() > 1
                ? "盒子有多个 IP，遥控器上下选与手机同网段的那个（二维码随选择刷新）："
                : "盒子 IP（手机须与它同网段）：",
                UI_TEXT, 15, true, Gravity.LEFT);
        ipLabel.setPadding(0, dp(12), 0, dp(4));
        right.addView(ipLabel, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT));

        final List<TextView> ipBtns = new ArrayList<TextView>();
        LinearLayout ipBox = new LinearLayout(this);
        ipBox.setOrientation(LinearLayout.VERTICAL);
        ipBox.setBackgroundColor(UI_BG);
        for (int i = 0; i < cands.size(); i++) {
            final int idx = i;
            TextView b = new TextView(this);
            b.setTextSize(17);
            b.setTypeface(Typeface.DEFAULT_BOLD);
            b.setGravity(Gravity.CENTER);
            b.setPadding(dp(14), 0, dp(14), 0);
            b.setFocusable(true);
            b.setClickable(true);
            LinearLayout.LayoutParams blp = new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, dp(48));
            blp.topMargin = dp(6);
            b.setLayoutParams(blp);
            b.setOnClickListener(new View.OnClickListener() {
                @Override public void onClick(View v) {
                    sel[0] = idx;
                    refreshQr(cands, ipBtns, sel[0], fPort, img, hint,
                            urlView, qrResult);
                    if (qrStatusView != null)
                        qrStatusView.setText("已切换到 " + cands.get(idx).ip
                                + "，请用手机扫新二维码…");
                }
            });
            b.setOnFocusChangeListener(new View.OnFocusChangeListener() {
                @Override public void onFocusChange(View v, boolean has) {
                    paintQrIpButtons(cands, ipBtns, sel[0]);
                }
            });
            ipBtns.add(b);
            ipBox.addView(b);
        }
        if (cands.isEmpty()) {
            TextView none = qrText("没找到局域网 IP：请先把盒子连上 WiFi/网线，"
                    + "再到诊断页看「本机网络接口」。"
                    + (qrIpError.length() > 0 ? "\n枚举异常: " + qrIpError : ""),
                    UI_ERR, 16, true, Gravity.LEFT);
            ipBox.addView(none, new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT));
        }
        ScrollView ipScroll = new ScrollView(this);
        ipScroll.setBackgroundColor(UI_BG);
        ipScroll.addView(ipBox, new ScrollView.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT));
        right.addView(ipScroll, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f));

        qrStatusView = qrText(serving
                ? "等待手机扫码（填配置或上传 APK）…"
                : "配置服务未启动，扫码不可用（见上方说明）",
                serving ? UI_OK : UI_ERR, 16, true, Gravity.LEFT);
        qrStatusView.setPadding(0, dp(10), 0, 0);
        right.addView(qrStatusView, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT));
        final TextView diagView = qrText("", UI_FAINT, 12, false,
                Gravity.LEFT);
        diagView.setPadding(0, dp(6), 0, dp(8));
        right.addView(diagView, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT));
        Button close = styledButton("关闭", false);
        close.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) { closeQrPage(); }
        });
        right.addView(close, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, dp(54)));
        page.addView(right, new LinearLayout.LayoutParams(
                0, ViewGroup.LayoutParams.MATCH_PARENT, 1f));

        if (serving) {
            refreshQr(cands, ipBtns, 0, fPort, img, hint, urlView, qrResult);
        } else {
            hint.setText(cands.isEmpty()
                    ? "盒子没有局域网 IP，手机扫码填配置/上传更新都用不了。"
                    : "配置服务启动失败：" + serverError);
            urlView.setText("二维码不可用");
            qrResult[0] = "未生成(服务未启动)";
        }

        FrameLayout content = (FrameLayout) findViewById(android.R.id.content);
        content.addView(page, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT));
        qrOverlay = page;
        page.bringToFront();
        if (!ipBtns.isEmpty()) ipBtns.get(0).requestFocus();
        else close.requestFocus();

        final LinearLayout fPage = page;
        page.post(new Runnable() {
            @Override public void run() {
                qrDiagText = "候选IP=" + cands.size() + " 端口=" + fPort
                        + " 二维码=" + qrResult[0]
                        + (qrIpError.length() > 0
                                ? " IP枚举异常=" + qrIpError : "")
                        + " 页面=" + fPage.getWidth() + "x" + fPage.getHeight()
                        + " 二维码图=" + img.getWidth() + "x" + img.getHeight()
                        + " vis=" + img.getVisibility();
                diagView.setText("诊断: " + qrDiagText);
            }
        });

        if (serving) {
            handler.postDelayed(qrTimeoutTask, 5 * 60 * 1000L);
            final ServerSocket server = qrServer;
            new Thread(new Runnable() {
                @Override public void run() { qrServeLoop(server); }
            }).start();
        }
    }

    private void refreshQr(List<IpCand> cands, List<TextView> ipBtns,
                           int sel, int port, ImageView img, TextView hint,
                           TextView urlView, String[] qrResult) {
        if (cands.isEmpty()) return;
        if (sel < 0 || sel >= cands.size()) sel = 0;
        String url = "http://" + cands.get(sel).urlHost() + ":" + port
                + "/?t=" + qrToken;
        hint.setText("手机同局域网扫码：填配置 / 上传更新。5 分钟内有效、只能用一次；"
                + "扫不了手动输入下面地址。IPv6 候选需手机也有 IPv6。");
        urlView.setText(url);
        try {
            Bitmap bmp = qrBitmap(url);
            img.setImageBitmap(bmp);
            qrResult[0] = "成功(" + bmp.getWidth() + "px)";
        } catch (Exception e) {
            img.setImageBitmap(null);
            img.setBackgroundColor(Color.WHITE);
            qrResult[0] = "生成失败: " + e;
            hint.setText("二维码生成失败：" + e
                    + "\n请在手机浏览器手动输入下面地址（同局域网）：");
        }
        paintQrIpButtons(cands, ipBtns, sel);
    }

    private void qrServeLoop(ServerSocket server) {
        while (!server.isClosed() && System.currentTimeMillis() < qrDeadline) {
            Socket sock = null;
            try {
                server.setSoTimeout(5000);
                sock = server.accept();
                sock.setSoTimeout(5000);
                handleQrRequest(sock);
            } catch (Exception ignored) {
                // accept timeout loops to re-check deadline; other errors
                // just drop that connection.
            } finally {
                if (sock != null) try { sock.close(); } catch (Exception ignored) {}
            }
        }
    }

    private String htmlEscape(String s) {
        return s == null ? "" : s.replace("&", "&amp;").replace("<", "&lt;")
                .replace(">", "&gt;").replace("\"", "&quot;");
    }

    private void handleQrRequest(Socket sock) throws Exception {
        InputStream in = sock.getInputStream();
        ByteArrayOutputStream head = new ByteArrayOutputStream();
        int matched = 0;
        int c;
        while ((c = in.read()) != -1 && head.size() < 16384) {
            head.write(c);
            if ((matched == 0 || matched == 2) && c == '\r') matched++;
            else if ((matched == 1 || matched == 3) && c == '\n') {
                matched++;
                if (matched == 4) break;
            } else matched = 0;
        }
        String headers = new String(head.toByteArray(), "UTF-8");
        String[] lines = headers.split("\r\n");
        if (lines.length == 0) return;
        String[] req = lines[0].split(" ");
        if (req.length < 2) return;
        String method = req[0], path = req[1];
        int contentLength = 0;
        String contentType = "";
        for (String line : lines) {
            String lowLine = line.toLowerCase(Locale.US);
            if (lowLine.startsWith("content-length:")) {
                contentLength = parseInt(line.substring(15).trim(), 0);
            } else if (lowLine.startsWith("content-type:")) {
                contentType = line.substring(13).trim();
            }
        }
        Map<String, String> earlyQuery = parseForm(
                path.contains("?") ? path.substring(path.indexOf('?') + 1) : "");
        if ("POST".equals(method) && path.startsWith("/upload")) {
            if (qrToken.length() == 0 || !qrToken.equals(earlyQuery.get("t"))) {
                writeHttp(sock, 403, "text/plain; charset=utf-8", "链接无效或已过期");
                return;
            }
            handleApkUpload(sock, in, contentType, contentLength);
            return;
        }
        String body = "";
        if (contentLength > 0 && contentLength <= 16384) {
            byte[] buf = new byte[contentLength];
            int off = 0;
            while (off < contentLength) {
                int n = in.read(buf, off, contentLength - off);
                if (n < 0) break;
                off += n;
            }
            body = new String(buf, 0, off, "UTF-8");
        }
        Map<String, String> query = parseForm(
                path.contains("?") ? path.substring(path.indexOf('?') + 1) : "");
        if (qrToken.length() == 0 || !qrToken.equals(query.get("t"))) {
            writeHttp(sock, 403, "text/plain; charset=utf-8", "链接无效或已过期");
            return;
        }
        if ("GET".equals(method)) {
            String curBase = qrPrefillBase;
            String curUser = qrPrefillUser;
            String curProto = qrPrefillProto;
            String curMode = qrPrefillMode;
            String html = "<!doctype html><html><head><meta charset=utf-8>"
                    + "<meta name=viewport content='width=device-width,initial-scale=1'>"
                    + "<title>CamWall 配置</title><style>"
                    + "body{font-family:sans-serif;margin:20px;font-size:18px}"
                    + "label{display:block;margin:16px 0 6px}"
                    + "input,select{width:100%;padding:12px;font-size:18px;box-sizing:border-box}"
                    + "button{width:100%;padding:16px;font-size:20px;margin-top:24px;"
                    + "background:#00acc1;color:#fff;border:0;border-radius:8px}</style></head><body>"
                    + "<h2>CamWall 监控墙配置</h2>"
                    + "<form method=post action='/submit?t=" + qrToken + "'>"
                    + "<label>EasyNVR 地址</label>"
                    + "<input name=base value='" + htmlEscape(curBase)
                    + "' placeholder='如 192.168.100.90:10000' required>"
                    + "<label>用户名</label>"
                    + "<input name=username value='" + htmlEscape(curUser) + "'>"
                    + "<label>密码（留空则不修改盒子现有密码）</label>"
                    + "<input name=password type=password autocomplete=off>"
                    // 2.8: Access service token, same blank = keep rule
                    // as the password; existing values are never echoed
                    // back into this page.
                    + "<label>Cloudflare Access Client Id（可选，走 Tunnel+Access 时填；留空不修改盒子现有值）</label>"
                    + "<input name=cfClientId autocomplete=off>"
                    + "<label>Cloudflare Access Client Secret（可选，与上面成对填；留空不修改）</label>"
                    + "<input name=cfClientSecret type=password autocomplete=off>"
                    + "<p>填了 service token 后盒子请求 EasyNVR 会自动带 Access 请求头，日常不用再登录；"
                    + "局域网直连不用填。不要把 Id/Secret 发聊天或截图外传。</p>"
                    + "<label>模式</label><select name=mode>"
                    + optionHtml("auto", "自动发现通道", curMode)
                    + optionHtml("manual", "手动通道", curMode)
                    + optionHtml("direct", "直连地址", curMode) + "</select>"
                    + "<label>优先协议</label><select name=protocol>"
                    + optionHtml("FLV", "FLV（推荐）", curProto)
                    + optionHtml("HLS", "HLS", curProto)
                    + optionHtml("RTSP", "RTSP", curProto) + "</select>"
                    + "<button type=submit>提交到电视盒子</button></form>"
                    + "<p>提交后请在盒子设置页点「保存并开始播放」。</p>"
                    + "<hr style='margin:32px 0'>"
                    + "<h2>上传新版 APK 更新</h2>"
                    + "<p>盒子当前版本 " + APP_VERSION_NAME
                    + "。先把新版 CamWall.apk 存到手机，再在这里选择上传；"
                    + "盒子会校验包名和签名，通过后自动打开系统安装器，"
                    + "在电视上用遥控器确认安装。文件上限 50MB。</p>"
                    + "<form method=post enctype='multipart/form-data' action='/upload?t="
                    + qrToken + "'>"
                    + "<label>选择 CamWall.apk</label>"
                    + "<input name=apk type=file accept='.apk,application/vnd.android.package-archive' required>"
                    + "<button type=submit>上传到盒子并安装</button></form>"
                    + "<p>上传后不要关页面，等这里显示结果；电视上弹出安装确认时用遥控器点安装。</p>"
                    + "</body></html>";
            writeHttp(sock, 200, "text/html; charset=utf-8", html);
        } else if ("POST".equals(method) && path.startsWith("/submit")) {
            final Map<String, String> form = parseForm(body);
            writeHttp(sock, 200, "text/html; charset=utf-8",
                    "<!doctype html><html><head><meta charset=utf-8>"
                    + "<meta name=viewport content='width=device-width,initial-scale=1'></head>"
                    + "<body style='font-family:sans-serif;margin:20px;font-size:20px'>"
                    + "<h2>已提交</h2><p>请回到电视盒子，确认后点「保存并开始播放」。</p>"
                    + "</body></html>");
            // One-time token: close the server before applying on UI thread.
            stopQrConfig();
            runOnUiThread(new Runnable() {
                @Override public void run() {
                    if (setBaseInput != null && form.get("base") != null) {
                        setBaseInput.setText(normalizeBase(form.get("base").trim()));
                    }
                    if (setUserInput != null && form.get("username") != null) {
                        setUserInput.setText(form.get("username").trim());
                    }
                    if (setPassInput != null && form.get("password") != null
                            && form.get("password").length() > 0) {
                        setPassInput.setText(form.get("password"));
                    }
                    // 2.8: blank = keep existing, same rule as password.
                    if (setCfIdInput != null && form.get("cfClientId") != null
                            && form.get("cfClientId").trim().length() > 0) {
                        setCfIdInput.setText(form.get("cfClientId").trim());
                    }
                    if (setCfSecretInput != null
                            && form.get("cfClientSecret") != null
                            && form.get("cfClientSecret").trim().length() > 0) {
                        setCfSecretInput.setText(
                                form.get("cfClientSecret").trim());
                    }
                    if (setModeGroup != null && form.get("mode") != null) {
                        setModeGroup.selectByValue(form.get("mode"));
                    }
                    if (setProtoGroup != null && form.get("protocol") != null) {
                        setProtoGroup.selectByValue(form.get("protocol"));
                    }
                    closeQrPage();
                    Toast.makeText(MainActivity.this,
                            "手机提交的配置已填入，确认后点「保存并开始播放」",
                            Toast.LENGTH_LONG).show();
                }
            });
        } else {
            writeHttp(sock, 404, "text/plain; charset=utf-8", "not found");
        }
    }

    private String optionHtml(String value, String label, String current) {
        return "<option value='" + value + "'"
                + (value.equals(current) ? " selected" : "") + ">"
                + htmlEscape(label) + "</option>";
    }

    private Map<String, String> parseForm(String s) {
        Map<String, String> out = new HashMap<String, String>();
        if (s == null || s.length() == 0) return out;
        for (String pair : s.split("&")) {
            int eq = pair.indexOf('=');
            try {
                if (eq > 0) {
                    out.put(URLDecoder.decode(pair.substring(0, eq), "UTF-8"),
                            URLDecoder.decode(pair.substring(eq + 1), "UTF-8"));
                }
            } catch (Exception ignored) {}
        }
        return out;
    }

    private void writeHttp(Socket sock, int code, String type, String body)
            throws Exception {
        byte[] data = body.getBytes("UTF-8");
        OutputStream out = sock.getOutputStream();
        String head = "HTTP/1.1 " + code + " OK\r\nContent-Type: " + type
                + "\r\nContent-Length: " + data.length
                + "\r\nCache-Control: no-store\r\nConnection: close\r\n\r\n";
        out.write(head.getBytes("UTF-8"));
        out.write(data);
        out.flush();
    }

    // ---------- 2.5: built-in update (QR upload primary, direct link) ----------
    // adb to these boxes is flaky, so the normal update path is: phone
    // scans the QR, uploads CamWall.apk over the LAN to the same one-time
    // token server as config fill, the box verifies package name +
    // signature, then launches the system installer (remote confirms).
    // The optional direct-link download is deliberately minimal: a plain
    // .apk URL the user hosts themselves (NAS/server). Empty link = off.
    // 3.10 adds the GitHub update.json online check below; still manual
    // only, nothing phones home by itself.

    private void setUpdateStatus(final String text) {
        runOnUiThread(new Runnable() {
            @Override public void run() {
                if (updateStatusView != null) updateStatusView.setText(text);
                if (qrStatusView != null) qrStatusView.setText(text);
            }
        });
    }

    private static String mbText(long bytes) {
        return String.format(Locale.US, "%.1fMB", bytes / 1024.0 / 1024.0);
    }

    /** Phone POST /upload: stream multipart APK to cache, verify, install. */
    private void handleApkUpload(Socket sock, InputStream in,
                                 String contentType, int contentLength)
            throws Exception {
        if (updateBusy) {
            writeHttp(sock, 409, "text/html; charset=utf-8",
                    uploadResultHtml(false, "盒子正在处理另一个更新，请稍等再试。"));
            return;
        }
        if (contentLength > UPDATE_MAX_BYTES + 1024 * 1024) {
            writeHttp(sock, 413, "text/html; charset=utf-8",
                    uploadResultHtml(false, "文件太大（上限 50MB），这不像 CamWall.apk。"));
            setUpdateStatus("上传被拒：文件超过 50MB 上限。");
            return;
        }
        updateBusy = true;
        // Upload may outlast the QR 5-minute window once started; the
        // token was already checked. Re-arm on failure so the user can
        // retry from the same page, close for good on success.
        handler.removeCallbacks(qrTimeoutTask);
        try { sock.setSoTimeout(60000); } catch (Exception ignored) {}
        File part = new File(ApkProvider.updateDir(this), "CamWall.apk.part");
        File apk = ApkProvider.updateApk(this);
        String error = null;
        String info = "";
        try {
            setUpdateStatus("正在接收 APK 上传…");
            final long[] lastUi = new long[]{0};
            BufferedOutputStream out = new BufferedOutputStream(
                    new FileOutputStream(part), 65536);
            try {
                Multipart.extractApk(in, Multipart.boundaryOf(contentType),
                        out, UPDATE_MAX_BYTES, new Multipart.Progress() {
                            @Override public void onProgress(long bytes) {
                                long now = System.currentTimeMillis();
                                if (now - lastUi[0] < 300) return;
                                lastUi[0] = now;
                                setUpdateStatus("正在接收 APK…已收到 "
                                        + mbText(bytes));
                            }
                        });
            } finally {
                try { out.close(); } catch (Exception ignored) {}
            }
            info = verifyAndStageApk(part, apk);
        } catch (Exception e) {
            error = e.getMessage() != null ? e.getMessage() : String.valueOf(e);
            try { part.delete(); } catch (Exception ignored) {}
        } finally {
            updateBusy = false;
        }
        if (error != null) {
            writeHttp(sock, 400, "text/html; charset=utf-8",
                    uploadResultHtml(false, "更新失败：" + error
                            + "。可重新选择文件再上传一次。"));
            setUpdateStatus("上传更新失败：" + error);
            // Extend the serve window too, or qrServeLoop exits on the
            // original deadline and the retry page cannot reconnect.
            qrDeadline = System.currentTimeMillis() + 5 * 60 * 1000L;
            handler.postDelayed(qrTimeoutTask, 5 * 60 * 1000L);
            return;
        }
        writeHttp(sock, 200, "text/html; charset=utf-8",
                uploadResultHtml(true, "已收到并校验通过（" + info
                        + "）。请看电视，用遥控器确认安装。"));
        stopQrConfig();
        runOnUiThread(new Runnable() {
            @Override public void run() {
                closeQrPage();
                Toast.makeText(MainActivity.this,
                        "新版已校验通过，请在安装器里确认安装",
                        Toast.LENGTH_LONG).show();
                launchInstaller();
            }
        });
    }

    private String uploadResultHtml(boolean ok, String msg) {
        return "<!doctype html><html><head><meta charset=utf-8>"
                + "<meta name=viewport content='width=device-width,initial-scale=1'>"
                + "<title>CamWall 更新</title></head>"
                + "<body style='font-family:sans-serif;margin:20px;font-size:20px'>"
                + "<h2>" + (ok ? "上传成功" : "上传失败") + "</h2><p>"
                + htmlEscape(msg) + "</p>"
                + (ok ? "" : "<p><a href='javascript:history.back()'>返回重新上传</a></p>")
                + "</body></html>";
    }

    /**
     * Verify a staged .part file is really a newer-or-equal CamWall signed
     * with the same key as the installed app, then move it into place.
     * Returns a human description; throws with a user-facing reason.
     */
    private String verifyAndStageApk(File part, File apk) throws Exception {
        PackageManager pm = getPackageManager();
        PackageInfo info = pm.getPackageArchiveInfo(part.getAbsolutePath(),
                PackageManager.GET_SIGNATURES);
        if (info == null) {
            throw new Exception("不是有效的 APK 文件（可能选错文件或下载不完整）");
        }
        if (!getPackageName().equals(info.packageName)) {
            throw new Exception("包名不对（" + info.packageName
                    + "），不是 CamWall，已拒绝");
        }
        PackageInfo installed = pm.getPackageInfo(getPackageName(),
                PackageManager.GET_SIGNATURES);
        if (!sameSignatures(installed.signatures, info.signatures)) {
            throw new Exception("签名与已安装的 CamWall 不一致，已拒绝"
                    + "（只能装同签名的更新包）");
        }
        int curCode = installed.versionCode;
        if (info.versionCode < curCode) {
            throw new Exception("这是旧版（" + info.versionName
                    + " / versionCode " + info.versionCode
                    + "，当前 " + installed.versionName + " / " + curCode
                    + "），安卓不允许降级覆盖");
        }
        if (apk.exists()) apk.delete();
        if (!part.renameTo(apk)) {
            throw new Exception("保存更新包失败（存储空间不足？）");
        }
        return "版本 " + info.versionName + " / versionCode "
                + info.versionCode + "，签名一致"
                + (info.versionCode == curCode ? "，同版重装" : "");
    }

    private static boolean sameSignatures(Signature[] a, Signature[] b) {
        if (a == null || b == null || a.length == 0 || a.length != b.length) {
            return false;
        }
        for (Signature x : a) {
            boolean found = false;
            for (Signature y : b) {
                if (java.util.Arrays.equals(x.toByteArray(), y.toByteArray())) {
                    found = true;
                    break;
                }
            }
            if (!found) return false;
        }
        return true;
    }

    /** Launch the system installer for the staged update APK. UI thread. */
    private void launchInstaller() {
        File apk = ApkProvider.updateApk(this);
        if (!apk.isFile()) {
            setUpdateStatus("没有可安装的更新包，请重新上传/下载。");
            return;
        }
        if (Build.VERSION.SDK_INT >= 26
                && !getPackageManager().canRequestPackageInstalls()) {
            setUpdateStatus("系统还没允许 CamWall 安装应用：请在打开的设置页允许后，"
                    + "回来重新点更新。");
            try {
                Intent i = new Intent(
                        Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
                        Uri.parse("package:" + getPackageName()));
                startActivity(i);
            } catch (Exception e) {
                Toast.makeText(this, "请在系统设置里允许未知来源安装",
                        Toast.LENGTH_LONG).show();
            }
            return;
        }
        Uri uri = ApkProvider.updateUri();
        // Pre-grant to the known installer packages as well as the intent
        // flag, some TV firmwares drop the flag grant.
        for (String pkg : new String[]{"com.android.packageinstaller",
                "com.google.android.packageinstaller"}) {
            try {
                grantUriPermission(pkg, uri,
                        Intent.FLAG_GRANT_READ_URI_PERMISSION);
            } catch (Exception ignored) {}
        }
        Intent intent = new Intent(Intent.ACTION_VIEW);
        intent.setDataAndType(uri,
                "application/vnd.android.package-archive");
        intent.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
        try {
            startActivity(intent);
            setUpdateStatus("已打开系统安装器，请用遥控器确认安装。"
                    + "装完打开 CamWall，设置页底部应显示新版本号。");
            return;
        } catch (Exception e) {
            // Fall through to file:// for very old firmware without a
            // working content provider path (Android 4.4 era).
        }
        try {
            Intent legacy = new Intent(Intent.ACTION_VIEW);
            legacy.setDataAndType(Uri.fromFile(apk),
                    "application/vnd.android.package-archive");
            startActivity(legacy);
            setUpdateStatus("已打开系统安装器（兼容模式），请用遥控器确认安装。");
        } catch (Exception e) {
            setUpdateStatus("打不开系统安装器：" + e
                    + "。请确认盒子没禁用安装器，或改用 U 盘手动装。");
            Toast.makeText(this, "打不开系统安装器，请看更新状态说明",
                    Toast.LENGTH_LONG).show();
        }
    }

    /** Minimal direct-link update: download a plain .apk URL and install. */
    private void downloadUpdateApk(final String url, final Button btn) {
        if (url.length() == 0) {
            setUpdateStatus("直链是空的。日常更新请用上面的扫码上传；"
                    + "直链只适合自己有托管地址（如 NAS 上放 CamWall.apk）时填。");
            return;
        }
        if (!url.startsWith("http://") && !url.startsWith("https://")) {
            setUpdateStatus("直链要以 http:// 或 https:// 开头，并直接指向 .apk 文件。");
            return;
        }
        if (updateBusy) {
            setUpdateStatus("正在处理另一个更新，请稍等。");
            return;
        }
        updateBusy = true;
        updateUrl = url;
        getSharedPreferences(PREFS, MODE_PRIVATE).edit()
                .putString("updateUrl", updateUrl).commit();
        btn.setEnabled(false);
        btn.setText("下载中…");
        setUpdateStatus("正在下载更新包…");
        new Thread(new Runnable() {
            @Override public void run() {
                String error = null;
                String info = "";
                File part = new File(ApkProvider.updateDir(MainActivity.this),
                        "CamWall.apk.part");
                try {
                    downloadToFile(url, part);
                    info = verifyAndStageApk(part,
                            ApkProvider.updateApk(MainActivity.this));
                } catch (Exception e) {
                    error = e.getMessage() != null
                            ? e.getMessage() : String.valueOf(e);
                    try { part.delete(); } catch (Exception ignored) {}
                }
                updateBusy = false;
                final String err = error;
                final String okInfo = info;
                runOnUiThread(new Runnable() {
                    @Override public void run() {
                        btn.setEnabled(true);
                        btn.setText("下载直链 APK 并安装");
                        if (err != null) {
                            setUpdateStatus("直链更新失败：" + err);
                            Toast.makeText(MainActivity.this,
                                    "直链更新失败，原因见更新状态",
                                    Toast.LENGTH_LONG).show();
                        } else {
                            setUpdateStatus("下载并校验通过（" + okInfo
                                    + "），打开安装器…");
                            launchInstaller();
                        }
                    }
                });
            }
        }).start();
    }

    private void downloadToFile(String urlStr, File part) throws Exception {
        String current = urlStr;
        for (int hop = 0; hop <= 5; hop++) {
            HttpURLConnection conn = null;
            try {
                URL url = new URL(current);
                conn = (HttpURLConnection) url.openConnection();
                conn.setConnectTimeout(10000);
                conn.setReadTimeout(30000);
                conn.setInstanceFollowRedirects(false);
                conn.setRequestProperty("User-Agent", "CamWall/" + APP_VERSION_NAME);
                // 2.8: no CF-Access headers here on purpose -- the APK
                // direct link is an arbitrary host, not EasyNVR.
                // 2.9: always install TlsCompat (TLS 1.2 on 4.4 +
                // bundled roots); ignoreCert only switches trust mode.
                if (conn instanceof HttpsURLConnection) {
                    TlsCompat.apply((HttpsURLConnection) conn, ignoreCert);
                }
                int code = conn.getResponseCode();
                if (code == 301 || code == 302 || code == 303
                        || code == 307 || code == 308) {
                    String loc = conn.getHeaderField("Location");
                    if (loc == null || loc.length() == 0) {
                        throw new Exception("服务器重定向但没给新地址（HTTP "
                                + code + "）");
                    }
                    current = new URL(url, loc).toString();
                    continue;
                }
                if (code != 200) {
                    throw new Exception("下载失败，服务器返回 HTTP " + code
                            + "（确认直链能直接下到 .apk）");
                }
                long total = conn.getContentLength();
                if (total > UPDATE_MAX_BYTES) {
                    throw new Exception("文件太大（" + mbText(total)
                            + "，上限 50MB），不像 CamWall.apk");
                }
                InputStream in = conn.getInputStream();
                BufferedOutputStream out = new BufferedOutputStream(
                        new FileOutputStream(part), 65536);
                try {
                    byte[] buf = new byte[16384];
                    long done = 0;
                    long lastUi = 0;
                    int n;
                    while ((n = in.read(buf)) != -1) {
                        out.write(buf, 0, n);
                        done += n;
                        if (done > UPDATE_MAX_BYTES) {
                            throw new Exception("文件超过 50MB 上限，已停止");
                        }
                        long now = System.currentTimeMillis();
                        if (now - lastUi >= 300) {
                            lastUi = now;
                            setUpdateStatus("正在下载更新包…"
                                    + mbText(done)
                                    + (total > 0 ? " / " + mbText(total)
                                            + "（" + (done * 100 / total) + "%）"
                                            : ""));
                        }
                    }
                } finally {
                    try { out.close(); } catch (Exception ignored) {}
                    try { in.close(); } catch (Exception ignored) {}
                }
                if (total > 0 && part.length() != total) {
                    throw new Exception("下载不完整（应 " + mbText(total)
                            + "，实际 " + mbText(part.length()) + "）");
                }
                return;
            } finally {
                if (conn != null) conn.disconnect();
            }
        }
        throw new Exception("重定向次数太多，确认直链是否正确");
    }

    // ---------- 3.10: online update (GitHub Releases, manual check) ----------
    // Clicking the version at the bottom of settings (or the button in
    // the update card) fetches update.json from GitHub Releases, same
    // protocol as NetTool. Manual only: nothing checks on startup, so a
    // box with no GitHub route never stalls or nags. Download verifies
    // sha256 first, then package name + archive versionCode, then the
    // existing verifyAndStageApk signature check, then the installer.
    // TLS is always verifying (Updater/TlsCompat), even if the EasyNVR
    // ignore-cert switch is on. QR upload stays as the fallback for
    // boxes that cannot reach GitHub at all.

    private volatile boolean onlineUpdateCancel = false;
    private AlertDialog updateProgressDialog; // UI thread only
    private TextView updateProgressText;      // UI thread only

    private void checkOnlineUpdate() {
        if (updateBusy) {
            setUpdateStatus("正在处理另一个更新，请稍等。");
            Toast.makeText(this, "正在处理另一个更新，请稍等",
                    Toast.LENGTH_LONG).show();
            return;
        }
        updateBusy = true;
        onlineUpdateCancel = false;
        setUpdateStatus("正在检查更新（GitHub）…");
        new Thread(new Runnable() {
            @Override public void run() {
                Updater.Info found = null;
                String error = null;
                try {
                    found = Updater.fetch(Updater.UPDATE_URL);
                } catch (Exception e) {
                    error = friendlyUpdateError(e);
                }
                final Updater.Info info = found;
                final String err = error;
                runOnUiThread(new Runnable() {
                    @Override public void run() {
                        if (err != null) {
                            updateBusy = false;
                            setUpdateStatus("检查更新失败：" + err);
                            showUpdateErrorDialog("检查更新失败", err,
                                    new Runnable() {
                                        @Override public void run() {
                                            checkOnlineUpdate();
                                        }
                                    });
                            return;
                        }
                        if (!Updater.isNewer(info, APP_VERSION_CODE)) {
                            updateBusy = false;
                            String msg = "已是最新版本（当前 "
                                    + APP_VERSION_NAME + "，GitHub 最新 "
                                    + info.versionName + "）。";
                            setUpdateStatus(msg);
                            showUpdateInfoDialog("检查更新", msg);
                            return;
                        }
                        setUpdateStatus("发现新版本 " + info.versionName
                                + "（当前 " + APP_VERSION_NAME + "）。");
                        // updateBusy stays true while the dialog waits,
                        // so an upload/direct-link update cannot race it;
                        // every exit below either hands it to the
                        // download or clears it.
                        try {
                            new AlertDialog.Builder(MainActivity.this)
                                    .setTitle("有新版本 " + info.versionName)
                                    .setMessage("当前 " + APP_VERSION_NAME
                                            + "，新版 " + info.versionName
                                            + "。下载后先校验 sha256、包名和签名，"
                                            + "通过才打开安装器，遥控器确认安装。")
                                    .setPositiveButton("下载安装",
                                            new DialogInterface.OnClickListener() {
                                                @Override public void onClick(
                                                        DialogInterface d, int w) {
                                                    downloadOnlineUpdate(info);
                                                }
                                            })
                                    .setNegativeButton("稍后",
                                            new DialogInterface.OnClickListener() {
                                                @Override public void onClick(
                                                        DialogInterface d, int w) {
                                                    updateBusy = false;
                                                }
                                            })
                                    .setOnCancelListener(
                                            new DialogInterface.OnCancelListener() {
                                                @Override public void onCancel(
                                                        DialogInterface d) {
                                                    updateBusy = false;
                                                }
                                            })
                                    .show();
                        } catch (Exception e) {
                            updateBusy = false;
                            setUpdateStatus("发现新版本 " + info.versionName
                                    + "，但弹窗打不开，请再点一次版本号。");
                        }
                    }
                });
            }
        }).start();
    }

    /** Download + verify + install. Caller holds (or takes) updateBusy. */
    private void downloadOnlineUpdate(final Updater.Info info) {
        updateBusy = true;
        onlineUpdateCancel = false;
        setUpdateStatus("正在下载 CamWall " + info.versionName + "…");
        updateProgressText = new TextView(this);
        updateProgressText.setText("准备下载…");
        updateProgressText.setTextColor(UI_TEXT);
        updateProgressText.setTextSize(16);
        updateProgressText.setPadding(dp(24), dp(18), dp(24), dp(6));
        updateProgressText.setSingleLine(false);
        try {
            updateProgressDialog = new AlertDialog.Builder(this)
                    .setTitle("下载更新 " + info.versionName)
                    .setView(updateProgressText)
                    .setNegativeButton("取消下载",
                            new DialogInterface.OnClickListener() {
                                @Override public void onClick(
                                        DialogInterface d, int w) {
                                    onlineUpdateCancel = true;
                                    setUpdateStatus("正在取消下载…");
                                }
                            })
                    .setOnCancelListener(
                            new DialogInterface.OnCancelListener() {
                                @Override public void onCancel(
                                        DialogInterface d) {
                                    onlineUpdateCancel = true;
                                    setUpdateStatus("正在取消下载…");
                                }
                            })
                    .show();
        } catch (Exception e) {
            updateProgressDialog = null;
            updateProgressText = null;
        }
        new Thread(new Runnable() {
            @Override public void run() {
                String error = null;
                boolean cancelled = false;
                String staged = "";
                File part = new File(
                        ApkProvider.updateDir(MainActivity.this),
                        "CamWall.apk.part");
                try {
                    String sha = Updater.download(info.apkUrl, part,
                            new Updater.Progress() {
                                @Override public void onProgress(
                                        final int pct, final long done,
                                        final long total) {
                                    final String text = "正在下载 CamWall "
                                            + info.versionName + "…"
                                            + (pct >= 0 ? pct + "%（" : "（")
                                            + mbText(done)
                                            + (total > 0
                                                    ? " / " + mbText(total)
                                                    : "")
                                            + "）";
                                    runOnUiThread(new Runnable() {
                                        @Override public void run() {
                                            if (updateProgressText != null) {
                                                updateProgressText
                                                        .setText(text);
                                            }
                                            setUpdateStatus(text);
                                        }
                                    });
                                }
                            },
                            new Updater.Cancel() {
                                @Override public boolean cancelled() {
                                    return onlineUpdateCancel;
                                }
                            });
                    if (!sha.equals(info.sha256)) {
                        throw new Exception("sha256 校验不通过，已中止安装"
                                + "（下载损坏或文件被换过，请重试）");
                    }
                    // Package + version must match update.json before
                    // the signature check in verifyAndStageApk.
                    PackageInfo archive = getPackageManager()
                            .getPackageArchiveInfo(part.getAbsolutePath(),
                                    PackageManager.GET_SIGNATURES);
                    if (archive == null) {
                        throw new Exception("下载的不是有效的 APK，已中止安装");
                    }
                    if (!"com.nolan.camwall".equals(archive.packageName)) {
                        throw new Exception("包名不对（"
                                + archive.packageName
                                + "），不是 CamWall，已拒绝");
                    }
                    if (archive.versionCode != info.versionCode) {
                        throw new Exception("APK 版本（"
                                + archive.versionName + " / "
                                + archive.versionCode
                                + "）和 update.json（" + info.versionName
                                + " / " + info.versionCode
                                + "）对不上，已中止安装");
                    }
                    staged = verifyAndStageApk(part,
                            ApkProvider.updateApk(MainActivity.this));
                } catch (Updater.Cancelled e) {
                    cancelled = true;
                    try { part.delete(); } catch (Exception ignored) {}
                } catch (Exception e) {
                    error = friendlyUpdateError(e);
                    try { part.delete(); } catch (Exception ignored) {}
                }
                final String err = error;
                final boolean wasCancelled = cancelled;
                final String okInfo = staged;
                runOnUiThread(new Runnable() {
                    @Override public void run() {
                        if (updateProgressDialog != null) {
                            try { updateProgressDialog.dismiss(); }
                            catch (Exception ignored) {}
                            updateProgressDialog = null;
                            updateProgressText = null;
                        }
                        updateBusy = false;
                        if (wasCancelled) {
                            setUpdateStatus("已取消下载，当前仍是 "
                                    + APP_VERSION_NAME + "。");
                            return;
                        }
                        if (err != null) {
                            setUpdateStatus("在线更新失败：" + err);
                            showUpdateErrorDialog("在线更新失败", err,
                                    new Runnable() {
                                        @Override public void run() {
                                            downloadOnlineUpdate(info);
                                        }
                                    });
                            return;
                        }
                        setUpdateStatus("下载并校验通过（" + okInfo
                                + "），打开安装器…");
                        launchInstaller();
                    }
                });
            }
        }).start();
    }

    private void showUpdateInfoDialog(String title, String msg) {
        try {
            new AlertDialog.Builder(this)
                    .setTitle(title)
                    .setMessage(msg)
                    .setPositiveButton("知道了", null)
                    .show();
        } catch (Exception ignored) {
            Toast.makeText(this, msg, Toast.LENGTH_LONG).show();
        }
    }

    private void showUpdateErrorDialog(String title, String msg,
                                       final Runnable retry) {
        try {
            new AlertDialog.Builder(this)
                    .setTitle(title)
                    .setMessage(msg)
                    .setPositiveButton("重试",
                            new DialogInterface.OnClickListener() {
                                @Override public void onClick(
                                        DialogInterface d, int w) {
                                    retry.run();
                                }
                            })
                    .setNegativeButton("关闭", null)
                    .show();
        } catch (Exception ignored) {
            Toast.makeText(this, msg, Toast.LENGTH_LONG).show();
        }
    }

    /** User-facing reason, with the old-box hints that actually help. */
    private static String friendlyUpdateError(Exception e) {
        StringBuilder chain = new StringBuilder();
        for (Throwable t = e; t != null; t = t.getCause()) {
            chain.append(t.getClass().getSimpleName()).append(' ');
            if (t.getMessage() != null) chain.append(t.getMessage())
                    .append(' ');
        }
        String s = chain.toString();
        String msg = e.getMessage() != null ? e.getMessage()
                : e.getClass().getSimpleName();
        if (s.contains("SSL") || s.contains("Certificate")
                || s.contains("CertPath")) {
            return "连 GitHub 时证书校验失败（" + msg
                    + "）。先确认盒子日期时间正确；安卓 4.4 老盒子也可能"
                    + "连不上 GitHub，可改用手机扫码上传更新。";
        }
        if (s.contains("UnknownHost")) {
            return "连不上 GitHub（域名解析失败）：确认盒子能上外网，"
                    + "或改用手机扫码上传更新。";
        }
        if (s.contains("SocketTimeout") || s.contains("timed out")) {
            return "连 GitHub 超时：网络慢或 GitHub 不可达，稍后重试，"
                    + "或改用手机扫码上传更新。";
        }
        return msg;
    }

    private void showSettings() {
        // 3.9: holding a direction key and jumping to settings must
        // not leave the camera moving (stop before fullscreenIndex
        // is cleared, ptzChannel needs it).
        if (ptzActiveDir.length() > 0) ptzStopAll();
        ptzMode = false;
        wallMode = false;
        diagMode = false;
        fullscreenIndex = -1;
        stopAll();

        ScrollView scroll = new ScrollView(this);
        scroll.setBackgroundColor(UI_BG);
        softwareLayer(scroll);
        LinearLayout box = new LinearLayout(this);
        softwareLayer(box);
        box.setOrientation(LinearLayout.VERTICAL);
        box.setPadding(dp(28), dp(30), dp(28), dp(88));
        scroll.addView(box);

        TextView title = new TextView(this);
        title.setText("监控墙");
        title.setTextColor(UI_TEXT);
        title.setTextSize(28);
        title.setTypeface(Typeface.DEFAULT_BOLD);
        box.addView(title);
        TextView subtitle = new TextView(this);
        subtitle.setText("EasyNVR 通道 · 多路播放 · 云台控制（焦点移到选项，底部显示说明；长按也可看）");
        subtitle.setTextColor(UI_MUTED);
        subtitle.setTextSize(14);
        subtitle.setPadding(dp(2), dp(8), 0, dp(6));
        subtitle.setLineSpacing(0, 1.25f);
        box.addView(subtitle);

        LinearLayout cur = card(box, "服务器");

        cur.addView(label("模式"));
        final SegGroup modeGroup = new SegGroup("模式",
                new String[]{"自动发现通道", "手动通道", "直连地址"},
                new String[]{"auto", "manual", "direct"}, mode);
        cur.addView(modeGroup.view);
        setModeGroup = modeGroup;
        modeGroup.setHelp("自动发现：登录 EasyNVR 自动列通道（推荐）。手动通道：按起始号拼通道。直连地址：逐行粘贴播放地址。");

        cur.addView(label("EasyNVR 地址"));
        final EditText baseInput = input(base, false);
        baseInput.setHint("例如 http://192.168.100.90:10000（可不写 http://）");
        cur.addView(baseInput);
        setBaseInput = baseInput;
        attachHelp(baseInput, "局域网 IP 或反代/Tunnel 域名，可带路径前缀。不要写 Basic Auth 用户密码在地址里，会顶掉 EasyNVR 登录；走 Tunnel 在下方填 Access service token。");
        // 2.3: saved URL history + phone QR fill (remote typing is painful).
        cur.addView(label("保存的网址记录"));
        final LinearLayout historyBox = new LinearLayout(this);
        historyBox.setOrientation(LinearLayout.VERTICAL);
        cur.addView(historyBox);
        setHistoryBox = historyBox;
        renderHistory(historyBox, baseInput);
        Button qrBtn = styledButton("手机扫码填入（二维码）", true);
        LinearLayout.LayoutParams qlp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT);
        qlp.topMargin = dp(12);
        qrBtn.setLayoutParams(qlp);
        qrBtn.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) { showQrConfig(); }
        });
        cur.addView(qrBtn);
        attachHelp(qrBtn, "盒子显示二维码，手机同局域网扫码填配置或上传新版 APK，不用遥控器打字。只存地址不存密码。");

        cur.addView(label("接口类型"));
        final SegGroup apiGroup = new SegGroup("接口类型",
                new String[]{"自动检测", "旧版 EasyNVR", "新版 v7.7"},
                new String[]{"auto", "legacy", "se"}, apiType);
        cur.addView(apiGroup.view);
        apiGroup.setHelp("EasyNVR v7.7 选自动检测即可，Web 端口 10000。");

        cur.addView(label("手动通道 ID"));
        final EditText deviceInput = input(deviceId, false);
        deviceInput.setHint("一般留空");
        cur.addView(deviceInput);
        attachHelp(deviceInput, "一般留空自动发现；手动模式且知道通道 ID 时才填。");

        cur.addView(label("EasyNVR 用户名"));
        final EditText userInput = input(username, false);
        cur.addView(userInput);
        setUserInput = userInput;
        attachHelp(userInput, "v7.7 必填，就是 EasyNVR 网页登录的账号。");

        cur.addView(label("EasyNVR 密码"));
        final EditText passInput = input(password, false);
        passInput.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_PASSWORD);
        cur.addView(passInput);
        setPassInput = passInput;
        attachHelp(passInput, "只存在本机。密码错太多次会锁账号，别反复试错。");

        // 2.8: Cloudflare Access service token. Plain solid-color
        // EditTexts like every other field (remote-focusable, API 19).
        cur.addView(label("Cloudflare Access Client Id（可选）"));
        final EditText cfIdInput = input(cfAccessClientId, false);
        cfIdInput.setHint("可留空（局域网直连不用填）");
        cur.addView(cfIdInput);
        setCfIdInput = cfIdInput;
        attachHelp(cfIdInput, "走 Tunnel+Access 域名时填 service token，局域网直连留空。两个都填才发送，只填一个等于没填。不要截图外传。");

        cur.addView(label("Cloudflare Access Client Secret（可选）"));
        final EditText cfSecretInput = input(cfAccessClientSecret, false);
        cfSecretInput.setInputType(InputType.TYPE_CLASS_TEXT
                | InputType.TYPE_TEXT_VARIATION_PASSWORD);
        cfSecretInput.setHint("可留空（局域网直连不用填）");
        cur.addView(cfSecretInput);
        setCfSecretInput = cfSecretInput;
        attachHelp(cfSecretInput, "与 Client Id 成对填，只存在本机，不要发聊天、不要截图外传。EasyNVR 用户名密码仍要填，那是另一层登录。");

        cur.addView(label("通道数量 / 宫格数"));
        final EditText countInput = input(String.valueOf(channelCount), true);
        cur.addView(countInput);
        attachHelp(countInput, "1-9，自动发现也按此截取；选 4 就是 2x2，实际通道不足时空位占位。");

        cur.addView(label("起始通道号（手动模式）"));
        final EditText startInput = input(String.valueOf(startChannel), true);
        cur.addView(startInput);
        attachHelp(startInput, "手动模式一般填 1。");

        cur = card(box, "直连地址");
        cur.addView(label("每行一路播放地址，最多 9 行"));
        final EditText directInput = new EditText(this);
        directInput.setText(directUrls);
        directInput.setTextColor(UI_TEXT);
        directInput.setHintTextColor(UI_FAINT);
        setRoundedBg(directInput, UI_INPUT, 12);
        directInput.setTextSize(15);
        directInput.setPadding(dp(14), dp(10), dp(14), dp(10));
        directInput.setMinLines(3);
        directInput.setGravity(Gravity.TOP);
        // 3.9: same focus repaint as input() (was missing, so remote
        // focus on the direct-URL box was invisible).
        directInput.setOnFocusChangeListener(new View.OnFocusChangeListener() {
            @Override public void onFocusChange(View v, boolean has) {
                setRoundedBg(v, has ? UI_INPUT_FOCUS : UI_INPUT, 12);
                v.invalidate();
                if (has) helpOnFocus(v);
            }
        });
        cur.addView(directInput);
        attachHelp(directInput, "在 EasyNVR 网页复制播放地址（.m3u8 或 rtsp://）逐行粘贴；带 token 的地址会过期，过期重新复制。");

        cur = card(box, "播放协议");
        cur.addView(label("优先协议"));
        final SegGroup protoGroup = new SegGroup("播放协议",
                new String[]{"FLV（推荐）", "HLS", "RTSP"},
                new String[]{"FLV", "HLS", "RTSP"}, protocol);
        cur.addView(protoGroup.view);
        setProtoGroup = protoGroup;
        protoGroup.setHelp("FLV 推荐：走 Web 端口 10000 内置解码。HLS 可能只有占位图，RTSP 跨网段麻烦。选哪个严格先走哪个，失败才换并记录原因。");

        cur = card(box, "解码与同时播放");
        cur.addView(label("解码方式"));
        final SegGroup decoderGroup = new SegGroup("解码方式",
                new String[]{"自动（推荐）", "硬解", "软解"},
                new String[]{"auto", "hw", "sw"}, decoderMode);
        cur.addView(decoderGroup.view);
        decoderGroup.setHelp("自动=安卓4.4软解、安卓7硬解。4.4硬解多路会灰屏/闪退；软解吃 CPU，960:540/15fps 较稳。失败自动回退，诊断页看实际解码器。");
        cur.addView(label("同时播放上限"));
        final SegGroup maxPlayGroup = new SegGroup("同时播放",
                new String[]{"1 路", "2 路", "3 路", "全部"},
                new String[]{"1", "2", "3", "0"},
                String.valueOf(maxPlay));
        cur.addView(maxPlayGroup.view);
        maxPlayGroup.setHelp("超限格子暂停显示等待轮播，每 20 秒轮换一路。4.4 默认 2 路，安卓7 默认全部；全屏只播全屏那路。");

        cur = card(box, "显示与声音");
        final CheckBox soundBox = check("打开声音", soundOn);
        final CheckBox stretchBox = check("画面拉伸填满格子", stretch);
        final CheckBox labelBox = check("显示通道名和状态标签", showLabels);
        final CheckBox followBox = check("流地址跟随服务器地址（反代必开）", followServer);
        final CheckBox certBox = check("忽略 HTTPS 证书错误", ignoreCert);
        final CheckBox hideBox = check("播放时自动隐藏右上角按钮", autoHideOverlay);
        final CheckBox clockBox = check("监控墙左上角显示时钟", showClock);
        attachHelp(soundBox, "默认静音；监控墙右上角按钮和遥控器静音键也可随时切换。");
        attachHelp(stretchBox, "默认保持比例；打开后拉伸填满格子，可能变形。");
        attachHelp(labelBox, "显示每格通道名和播放状态。");
        attachHelp(hideBox, "几秒后自动隐藏，触摸屏幕或按遥控器任意键唤回。");
        attachHelp(clockBox, "监控墙左上角显示时钟。");
        attachHelp(followBox, "反代必开：把接口返回的内网流地址换成上面填的域名/前缀。");
        attachHelp(certBox, "自签名证书时才开，等于完全不验证证书。已内置常用根证书，Tunnel/正规证书不要开。");
        cur.addView(soundBox);
        cur.addView(stretchBox);
        cur.addView(labelBox);
        cur.addView(hideBox);
        cur.addView(clockBox);
        cur = card(box, "高级");
        cur.addView(followBox);
        cur.addView(certBox);

        // 2.5: built-in update (phone QR upload, adb on these boxes is
        // flaky) + direct-link box. 3.10 adds manual online check
        // against GitHub Releases (also on the version button at the
        // very bottom). Nothing checks by itself on startup.
        cur = card(box, "版本更新（当前 " + APP_VERSION_NAME + "）");
        Button onlineBtn = styledButton("在线检查更新（GitHub）", true);
        LinearLayout.LayoutParams olp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT);
        olp.topMargin = dp(8);
        onlineBtn.setLayoutParams(olp);
        onlineBtn.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) { checkOnlineUpdate(); }
        });
        cur.addView(onlineBtn);
        attachHelp(onlineBtn, "点才查，不会自动检查：连 GitHub 看有没有新版，下载后校验 sha256、包名和签名才安装。连不上 GitHub 就用下面的扫码上传。");
        Button uploadBtn = styledButton("手机扫码上传 APK 更新（二维码）", false);
        LinearLayout.LayoutParams ulp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT);
        ulp.topMargin = dp(8);
        uploadBtn.setLayoutParams(ulp);
        uploadBtn.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) { showQrConfig(); }
        });
        cur.addView(uploadBtn);
        attachHelp(uploadBtn, "不用 adb：手机扫码选择新版 CamWall.apk 上传，盒子校验包名和签名后打开安装器，遥控器确认。");
        cur.addView(label("APK 直链（可选）"));
        final EditText updateInput = input(updateUrl, false);
        updateInput.setHint("例如 http://192.168.100.90:8080/CamWall.apk（可留空）");
        cur.addView(updateInput);
        attachHelp(updateInput, "自己有托管地址时才有用；留空不影响在线检查和扫码上传。不会自动检查更新，点按钮或底部版本号才查。");
        Button dlBtn = styledButton("下载直链 APK 并安装", false);
        LinearLayout.LayoutParams dlp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT);
        dlp.topMargin = dp(8);
        dlp.bottomMargin = dp(8);
        dlBtn.setLayoutParams(dlp);
        final TextView updStatus = new TextView(this);
        updStatus.setTextColor(UI_ACCENT);
        updStatus.setTextSize(15);
        updStatus.setSingleLine(false);
        updStatus.setPadding(dp(4), dp(6), dp(4), dp(4));
        updateStatusView = updStatus;
        dlBtn.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) {
                downloadUpdateApk(updateInput.getText().toString().trim(), dlBtn);
            }
        });
        cur.addView(dlBtn);
        cur.addView(updStatus);

        Button save = styledButton("保存并开始播放", true);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        lp.topMargin = dp(20);
        save.setLayoutParams(lp);
        save.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                String b = baseInput.getText().toString().trim();
                String m = modeGroup.value();
                if (!"direct".equals(m) && b.length() == 0) {
                    Toast.makeText(MainActivity.this, "请填 EasyNVR 地址", Toast.LENGTH_LONG).show();
                    return;
                }
                if ("direct".equals(m) && directInput.getText().toString().trim().length() == 0) {
                    Toast.makeText(MainActivity.this, "请填直连地址", Toast.LENGTH_LONG).show();
                    return;
                }
                b = normalizeBase(b);
                baseInput.setText(b);
                int count = parseInt(countInput.getText().toString(), 4);
                if (count < 1) count = 1;
                if (count > 9) count = 9;
                int start = parseInt(startInput.getText().toString(), 1);
                if (start < 1) start = 1;

                base = b;
                mode = m;
                channelCount = count;
                startChannel = start;
                protocol = protoGroup.value();
                username = userInput.getText().toString().trim();
                password = passInput.getText().toString();
                directUrls = directInput.getText().toString().trim();
                soundOn = soundBox.isChecked();
                decoderMode = decoderGroup.value();
                maxPlay = parseInt(maxPlayGroup.value(), 0);
                rotationOffset = 0;
                rotationAt = 0;
                stretch = stretchBox.isChecked();
                showLabels = labelBox.isChecked();
                followServer = followBox.isChecked();
                ignoreCert = certBox.isChecked();
                autoHideOverlay = hideBox.isChecked();
                showClock = clockBox.isChecked();
                apiType = apiGroup.value();
                deviceId = deviceInput.getText().toString().trim();
                updateUrl = updateInput.getText().toString().trim();
                cfAccessClientId = cfIdInput.getText().toString().trim();
                cfAccessClientSecret = cfSecretInput.getText().toString().trim();
                detectedApi = "";
                seToken = "";
                lastDetectAt = 0;
                synchronized (detectLog) { detectLog.setLength(0); }
                StretchVideoView.stretchEnabled = stretch;
                cookie = "";
                // 1.6: changing (or re-saving) the preferred protocol clears
                // the old per-channel remembered protocol. It used to
                // override the user's choice: HLS placeholder prepared OK,
                // got remembered, and RTSP selection never took effect.
                SharedPreferences.Editor clearEd =
                        getSharedPreferences(PREFS, MODE_PRIVATE).edit();
                for (String k : getSharedPreferences(PREFS, MODE_PRIVATE)
                        .getAll().keySet()) {
                    if (k.startsWith("proto_ch_")) clearEd.remove(k);
                }
                clearEd.commit();
                getSharedPreferences(PREFS, MODE_PRIVATE).edit()
                        .putString("base", base)
                        .putString("mode", mode)
                        .putInt("count", channelCount)
                        .putInt("start", startChannel)
                        .putString("protocol", protocol)
                        .putString("username", username)
                        .putString("password", password)
                        .putString("directUrls", directUrls)
                        .putBoolean("sound", soundOn)
                        .putString("decoderMode", decoderMode)
                        .putInt("maxPlay", maxPlay)
                        .putBoolean("stretch", stretch)
                        .putBoolean("labels", showLabels)
                        .putBoolean("followServer", followServer)
                        .putBoolean("ignoreCert", ignoreCert)
                        .putBoolean("autoHideOverlay", autoHideOverlay)
                        .putBoolean("showClock", showClock)
                        .putString("apiType", apiType)
                        .putString("deviceId", deviceId)
                        .putString("updateUrl", updateUrl)
                        .putString("cfAccessClientId", cfAccessClientId)
                        .putString("cfAccessClientSecret", cfAccessClientSecret)
                        .commit();
                if (!"direct".equals(mode)) recordHistory(base);
                boolean cfHalf = (cfAccessClientId.length() > 0)
                        != (cfAccessClientSecret.length() > 0);
                Toast.makeText(MainActivity.this,
                        "已保存，服务器地址：" + mask(base)
                                + (cfAccessConfigured()
                                        ? "；Access service token 已配置"
                                        : cfHalf ? "；注意：Access 只填了一个，"
                                                + "等于未配置（两个都填才发送）"
                                                : ""),
                        Toast.LENGTH_LONG).show();
                showWall();
            }
        });
        box.addView(save);

        LinearLayout btnRow = new LinearLayout(this);
        btnRow.setOrientation(LinearLayout.HORIZONTAL);
        LinearLayout.LayoutParams rowLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        rowLp.topMargin = dp(12);
        btnRow.setLayoutParams(rowLp);

        final Button testBtn = styledButton("测试连接", false);
        testBtn.setLayoutParams(new LinearLayout.LayoutParams(0,
                ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        testBtn.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                testConnection(baseInput.getText().toString(),
                        userInput.getText().toString().trim(),
                        passInput.getText().toString(),
                        certBox.isChecked(),
                        apiGroup.value(),
                        deviceInput.getText().toString().trim(),
                        cfIdInput.getText().toString().trim(),
                        cfSecretInput.getText().toString().trim(), testBtn);
            }
        });
        btnRow.addView(testBtn);
        View gap1 = new View(this);
        btnRow.addView(gap1, new LinearLayout.LayoutParams(dp(10), 1));

        Button diagBtn = styledButton("诊断", false);
        diagBtn.setLayoutParams(new LinearLayout.LayoutParams(0,
                ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        diagBtn.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) { showDiagnostics(true); }
        });
        btnRow.addView(diagBtn);
        View gap2 = new View(this);
        btnRow.addView(gap2, new LinearLayout.LayoutParams(dp(10), 1));

        Button cancelBtn = styledButton("取消 / 返回", false);
        cancelBtn.setLayoutParams(new LinearLayout.LayoutParams(0,
                ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        cancelBtn.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                if (hasConfig()) {
                    showWall();
                } else {
                    Toast.makeText(MainActivity.this,
                            "还没有保存过配置，请先填地址并保存（或按返回键退出）",
                            Toast.LENGTH_LONG).show();
                }
            }
        });
        btnRow.addView(cancelBtn);
        box.addView(btnRow);

        LinearLayout netCard = card(box, "本机网络");
        TextView netText = new TextView(this);
        netText.setText(localNetworkText());
        netText.setTextColor(UI_MUTED);
        netText.setTextSize(15);
        netText.setLineSpacing(0, 1.25f);
        netText.setPadding(0, dp(10), 0, dp(4));
        netText.setSingleLine(false);
        netCard.addView(netText);

        TextView note = new TextView(this);
        note.setText("宫格方向键选格、OK 放大；全屏方向键控云台，返回回宫格。");
        note.setTextColor(UI_MUTED);
        note.setTextSize(13);
        note.setPadding(dp(4), dp(18), dp(4), 0);
        note.setLineSpacing(0, 1.2f);
        box.addView(note);

        // 2.1 self-check: visible version at the very bottom of settings,
        // so "did the new APK actually install?" is answerable at a glance
        // (the 2.0 fix may simply not have reached the 4.4 box).
        // 3.10: it is a real focusable button (solid fill, amber focus
        // via styledButton) -- clicking it checks GitHub for an update,
        // same as the button in the update card. Remote: direction keys
        // down to it, OK to check.
        Button version = styledButton("CamWall 版本 " + APP_VERSION_NAME
                + "（versionCode " + APP_VERSION_CODE + "）· 点此检查更新",
                false);
        LinearLayout.LayoutParams vlp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT);
        vlp.topMargin = dp(22);
        vlp.bottomMargin = dp(6);
        version.setLayoutParams(vlp);
        version.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) { checkOnlineUpdate(); }
        });
        box.addView(version);
        attachHelp(version, "当前版本。按 OK 检查 GitHub 有没有新版；下载后校验 sha256、包名和签名才安装。");

        FrameLayout frame = new FrameLayout(this);
        frame.setBackgroundColor(UI_BG);
        frame.addView(scroll, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT));
        helpBar = new TextView(this);
        helpBar.setText("焦点移到选项显示说明 · 长按也可看");
        helpBar.setTextColor(UI_TEXT);
        helpBar.setBackgroundColor(UI_INPUT_FOCUS);
        helpBar.setTextSize(14);
        helpBar.setPadding(dp(28), dp(12), dp(28), dp(12));
        helpBar.setSingleLine(false);
        FrameLayout.LayoutParams hlp = new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT);
        hlp.gravity = Gravity.BOTTOM;
        frame.addView(helpBar, hlp);
        setContentView(frame);
        baseInput.requestFocus();
        // 2.2 self-check: record real laid-out sizes for the diagnostics
        // page, so a screenshot can tell size-0 apart from paint failure.
        final SegGroup[] groups = new SegGroup[]{modeGroup, apiGroup, protoGroup};
        scroll.post(new Runnable() {
            @Override public void run() {
                StringBuilder d = new StringBuilder();
                for (SegGroup g : groups) d.append(g.diag()).append("\n");
                uiDiag = d.toString();
            }
        });
    }

    private boolean hasConfig() {
        return "direct".equals(mode) ? directUrls.trim().length() > 0 : base.length() > 0;
    }

    /** Add scheme if missing (IP -> http, domain -> https), strip trailing slashes. */
    private String normalizeBase(String b) {
        b = b == null ? "" : b.trim();
        if (b.length() == 0) return b;
        if (!b.startsWith("http://") && !b.startsWith("https://")) {
            String hostPart = b.split("/")[0].split(":")[0];
            boolean ipv4 = hostPart.matches("\\d+\\.\\d+\\.\\d+\\.\\d+");
            b = (hostPart.contains(".") && !ipv4 ? "https://" : "http://") + b;
        }
        int schemeEnd = b.indexOf("://");
        while (b.endsWith("/") && b.length() > schemeEnd + 3) {
            b = b.substring(0, b.length() - 1);
        }
        return b;
    }

    /** Test the address currently typed in settings (without saving). */
    private void testConnection(String rawBase, final String user, final String pass,
                                final boolean cert, final String testApiType,
                                final String testDeviceId,
                                final String testCfId, final String testCfSecret,
                                final Button btn) {
        final String testBase = normalizeBase(rawBase);
        if (testBase.length() == 0) {
            Toast.makeText(this, "请先填 EasyNVR 地址", Toast.LENGTH_LONG).show();
            return;
        }
        btn.setEnabled(false);
        btn.setText("测试中...");
        new Thread(new Runnable() {
            @Override
            public void run() {
                String oldBase = base, oldUser = username, oldPass = password;
                boolean oldCert = ignoreCert;
                String oldCookie = cookie, oldApiType = apiType, oldDeviceId = deviceId;
                String oldDetected = detectedApi, oldSeToken = seToken;
                String oldCfId = cfAccessClientId;
                String oldCfSecret = cfAccessClientSecret;
                long oldDetectAt = lastDetectAt;
                String title, msg;
                try {
                    base = testBase;
                    username = user;
                    password = pass;
                    ignoreCert = cert;
                    apiType = testApiType;
                    deviceId = testDeviceId;
                    // 2.8: test with the typed (unsaved) Access token,
                    // same as username/password; restored in finally.
                    cfAccessClientId = testCfId;
                    cfAccessClientSecret = testCfSecret;
                    cookie = "";
                    seToken = "";
                    detectedApi = "";
                    lastDetectAt = 0;
                    synchronized (detectLog) { detectLog.setLength(0); }
                    lastHttpError = "";
                    String effective = effectiveApi();
                    List<ChannelInfo> infos = fetchChannelInfos();
                    String log;
                    synchronized (detectLog) { log = detectLog.toString(); }
                    if (infos != null && infos.size() > 0) {
                        recordHistory(testBase);
                        StringBuilder names = new StringBuilder();
                        for (ChannelInfo ci : infos) {
                            if (names.length() > 0) names.append("、");
                            names.append(ci.name).append(ci.online ? "" : "(离线)");
                        }
                        String hlsNote = "";
                        if ("se".equals(effective)) {
                            String[] web = apiGetSe("/configs/info/web");
                            if (web != null && "200".equals(web[0])
                                    && web[1].contains("\"hls\":false")) {
                                hlsNote = "\n\nEasyNVR 的 HLS 服务未开启；"
                                        + "优先协议选 FLV 即可（走 Web 端口，App 内置解码），"
                                        + "或在基础配置开启 HLS/RTSP 后重启服务。";
                            }
                            // 1.6: probe one channel's play addresses so an
                            // empty rtsp (RTSP output off / not restarted)
                            // is visible before playback, not after.
                            try {
                                String cid = infos.isEmpty() ? "" : infos.get(0).channelId;
                                if (cid != null && cid.length() > 0
                                        && !cid.matches("\\d+")) {
                                    String[] pr = apiPostSe("/channels/"
                                            + URLEncoder.encode(cid, "UTF-8")
                                            + "/play", "{\"active_second\":0}");
                                    if (pr != null && "200".equals(pr[0])) {
                                        JSONObject addr = new JSONObject(pr[1])
                                                .optJSONObject("address");
                                        if (addr != null) {
                                            boolean hasRtsp = addr.optString(
                                                    "rtsp", "").length() > 0;
                                            boolean hasHls = addr.optString(
                                                    "hls", "").length() > 0;
                                            boolean hasFlv = addr.optString(
                                                    "http_flv", "").length() > 0;
                                            hlsNote += "\n\nplay 地址探测：FLV "
                                                    + (hasFlv ? "有（推荐）" : "空")
                                                    + "，RTSP "
                                                    + (hasRtsp ? "有" : "空")
                                                    + "，HLS "
                                                    + (hasHls ? "有" : "空") + "。";
                                            if (!hasRtsp) {
                                                hlsNote += "选 RTSP 前请在基础配置"
                                                        + "开启 RTSP 服务端口、保存并"
                                                        + "重启 EasyNVR 服务。";
                                            }
                                        }
                                    }
                                }
                            } catch (Exception ignored) {}
                        }
                        title = "连接成功";
                        msg = "地址：" + mask(testBase)
                                + "\nCloudflare Access service token："
                                + cfAccessStateText()
                                + "\n接口类型：" + ("se".equals(effective) ? "新版 v7.7" : "旧版 EasyNVR")
                                + "\n共 " + infos.size() + " 个通道：" + names.toString()
                                + hlsNote + "\n\n点「保存并开始播放」即可。"
                                + (log.length() > 0 ? "\n\n检测过程：\n" + log : "");
                    } else if (log.contains("连不上") || lastHttpError.length() > 0
                            && !log.contains("HTTP")) {
                        title = "连接失败（地址连不上）";
                        msg = "连不上 " + mask(testBase)
                                + "\n\n请检查：IP/端口是否正确、手机/盒子与 NAS 是否同一局域网、EasyNVR 是否在运行。"
                                + (lastHttpError.length() > 0 ? "\n\n错误：" + lastHttpError : "")
                                + "\n\n检测过程：\n" + log;
                    } else if (log.contains("HTTP 401") || log.contains("HTTP 403")) {
                        title = "需要登录（HTTP 401/403）";
                        msg = "地址能连上，但接口要求登录。"
                                + "\n请填上 EasyNVR 用户名/密码（网页登录的账号密码）再测；密码错太多次会锁账号，别反复试错密码。"
                                + "\nCloudflare Access service token："
                                + cfAccessStateText()
                                + (cfAccessConfigured()
                                        ? "。若地址走 Tunnel+Access 仍 401/403，"
                                                + "查 Access 策略是否允许这个 service token、"
                                                + "Id/Secret 是否填反或已过期。"
                                        : "。若地址走 Cloudflare Tunnel+Access，"
                                                + "必须在设置里填 service token 的 "
                                                + "Client Id 和 Client Secret（两个都填）。")
                                + "\n\n检测过程：\n" + log;
                    } else if (log.contains("HTTP 404")) {
                        title = "接口不存在（HTTP 404）";
                        msg = "地址能连上，但接口路径不存在。"
                                + "\n请确认地址带 Web 端口 10000（如 http://192.168.100.90:10000），接口类型选「自动检测」，并填用户名/密码。"
                                + "\n也可以用直连模式：从 EasyNVR 网页复制播放地址逐路粘贴。"
                                + "\n\n检测过程：\n" + log;
                    } else {
                        title = "连上了，但没拿到通道";
                        msg = "地址：" + mask(testBase)
                                + "\n接口类型：" + ("se".equals(effective) ? "新版 v7.7" : "旧版 EasyNVR")
                                + "\n\n先确认 EasyNVR 网页里已经添加了设备/通道；也可改用「手动通道」模式，"
                                + "或用直连模式粘贴网页复制的播放地址。"
                                + "\n\n检测过程：\n" + log;
                    }
                } catch (Exception e) {
                    title = "测试出错";
                    msg = String.valueOf(e);
                } finally {
                    base = oldBase;
                    username = oldUser;
                    password = oldPass;
                    ignoreCert = oldCert;
                    cookie = oldCookie;
                    apiType = oldApiType;
                    deviceId = oldDeviceId;
                    detectedApi = oldDetected;
                    seToken = oldSeToken;
                    cfAccessClientId = oldCfId;
                    cfAccessClientSecret = oldCfSecret;
                    lastDetectAt = oldDetectAt;
                }
                final String fTitle = title, fMsg = msg;
                runOnUiThread(new Runnable() {
                    @Override
                    public void run() {
                        btn.setEnabled(true);
                        btn.setText("测试连接");
                        if (setHistoryBox != null && setBaseInput != null) {
                            renderHistory(setHistoryBox, setBaseInput);
                        }
                        new AlertDialog.Builder(MainActivity.this)
                                .setTitle(fTitle)
                                .setMessage(fMsg)
                                .setPositiveButton("知道了", null)
                                .show();
                    }
                });
            }
        }).start();
    }

    private String snippet(String s, int max) {
        if (s == null) return "";
        return s.length() > max ? s.substring(0, max) + "..." : s;
    }

    private int parseInt(String s, int def) {
        try { return Integer.parseInt(s.trim()); } catch (Exception e) { return def; }
    }

    // ---------- Overlay buttons (always visible on the wall) ----------

    private int dp(int v) {
        return (int) (v * getResources().getDisplayMetrics().density + 0.5f);
    }

    private Button overlayButton(String text) {
        Button b = new Button(this);
        b.setText(text);
        b.setTextColor(Color.WHITE);
        b.setTextSize(16);
        b.setTypeface(Typeface.DEFAULT_BOLD);
        b.setAllCaps(false);
        setRoundedBg(b, UI_LABEL_BG, 16);
        softwareLayer(b);
        b.setPadding(dp(18), dp(10), dp(18), dp(10));
        b.setMinHeight(dp(48));
        b.setFocusable(true);
        b.setOnFocusChangeListener(new View.OnFocusChangeListener() {
            @Override public void onFocusChange(View v, boolean has) {
                paintState(v, v.isPressed(), has, UI_LABEL_BG, Color.WHITE);
            }
        });
        return b;
    }

    /** 3.11 nav item paint: solid fills only (4.4-safe), direct event
     *  painting. Selected = pale blue + accent text, focus = amber,
     *  pressed = deep blue. */
    private void paintNav(Button b, boolean selected) {
        if (b.isPressed()) {
            setRoundedBg(b, UI_PRESS, 24);
            b.setTextColor(Color.WHITE);
        } else if (b.isFocused()) {
            setRoundedBg(b, UI_FOCUS, 24);
            b.setTextColor(UI_FOCUS_TEXT);
        } else if (selected) {
            setRoundedBg(b, Color.rgb(224, 238, 255), 24);
            b.setTextColor(UI_ACCENT);
        } else {
            setRoundedBg(b, Color.WHITE, 24);
            b.setTextColor(UI_MUTED);
        }
        b.invalidate();
    }

    private Button navButton(String text, final boolean selected) {
        final Button b = new Button(this);
        b.setText(text);
        b.setTextSize(15);
        b.setTypeface(Typeface.DEFAULT_BOLD);
        b.setAllCaps(false);
        b.setMinHeight(dp(52));
        b.setMinWidth(dp(104));
        b.setPadding(dp(18), dp(8), dp(18), dp(8));
        b.setFocusable(true);
        softwareLayer(b);
        paintNav(b, selected);
        b.setOnFocusChangeListener(new View.OnFocusChangeListener() {
            @Override public void onFocusChange(View v, boolean has) {
                paintNav(b, selected);
            }
        });
        return b;
    }

    private void buildBottomNav() {
        if (bottomNav != null) return;
        bottomNav = new LinearLayout(this);
        bottomNav.setOrientation(LinearLayout.HORIZONTAL);
        bottomNav.setGravity(Gravity.CENTER);
        setRoundedBg(bottomNav, Color.WHITE, 30);
        softwareLayer(bottomNav);
        bottomNav.setPadding(dp(6), dp(6), dp(6), dp(6));
        navWallButton = navButton("监控墙", true);
        navWallButton.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) {
                if (fullscreenIndex >= 0) {
                    toggleFullscreen(fullscreenIndex);
                } else if (!channels.isEmpty()) {
                    channels.get(0).cell.requestFocus();
                }
                pokeOverlay();
            }
        });
        navQrButton = navButton("扫码", false);
        navQrButton.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) { showQrConfig(); }
        });
        diagButton = navButton("诊断", false);
        diagButton.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) { showDiagnostics(false); }
        });
        settingsButton = navButton("设置", false);
        settingsButton.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) { showSettings(); }
        });
        Button[] items = {navWallButton, navQrButton, diagButton, settingsButton};
        for (int i = 0; i < items.length; i++) {
            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT);
            if (i > 0) lp.leftMargin = dp(4);
            bottomNav.addView(items[i], lp);
        }
    }

    private void setOverlayVisible(boolean visible) {
        overlayShown = visible;
        if (overlayBar != null) {
            // 2.2: instant show/hide, no alpha animation (4.4 GPU ghosting).
            overlayBar.setAlpha(1f);
            overlayBar.setVisibility(visible ? View.VISIBLE : View.GONE);
        }
        if (bottomNav != null) {
            bottomNav.setAlpha(1f);
            bottomNav.setVisibility(visible && !ptzMode
                    ? View.VISIBLE : View.GONE);
        }
        if (ptzPanel != null) updatePtzVisibility();
    }

    private String muteButtonText() {
        return soundOn ? "声音开" : "静音";
    }

    /** 3.0: live mute toggle from wall button / remote mute key. */
    private void toggleMute() {
        soundOn = !soundOn;
        getSharedPreferences(PREFS, MODE_PRIVATE).edit()
                .putBoolean("sound", soundOn).commit();
        if (muteButton != null) muteButton.setText(muteButtonText());
        for (Channel c : channels) {
            if (c.flvPlayer != null) c.flvPlayer.setSoundOn(soundOn);
            MediaPlayer mp = c.mediaPlayer;
            if (mp != null) {
                try { mp.setVolume(soundOn ? 1f : 0f, soundOn ? 1f : 0f); }
                catch (Throwable ignored) {}
            }
        }
        Toast.makeText(this, soundOn ? "声音已打开" : "已静音",
                Toast.LENGTH_SHORT).show();
        pokeOverlay();
    }

    /** Wake the overlay (touch / any remote key) and restart the hide timer. */
    private void pokeOverlay() {
        if (!wallMode || diagMode) return;
        handler.removeCallbacks(hideOverlayTask);
        if (!overlayShown) setOverlayVisible(true);
        if (autoHideOverlay) handler.postDelayed(hideOverlayTask, 5000);
    }

    @Override
    public boolean dispatchTouchEvent(MotionEvent ev) {
        if (wallMode && !diagMode
                && ev.getAction() == MotionEvent.ACTION_DOWN) pokeOverlay();
        return super.dispatchTouchEvent(ev);
    }

    @Override
    public boolean dispatchKeyEvent(KeyEvent event) {
        if (wallMode && !diagMode
                && event.getAction() == KeyEvent.ACTION_DOWN) pokeOverlay();
        if (wallMode && !diagMode
                && event.getKeyCode() == KeyEvent.KEYCODE_MUTE
                && event.getAction() == KeyEvent.ACTION_DOWN
                && event.getRepeatCount() == 0) {
            toggleMute();
            return true;
        }
        // 3.6: in fullscreen with the panel CLOSED the DPAD directions
        // drive PTZ directly -- no need to open the panel first.
        // Press = start, release = stop, repeats deduplicated.
        // 3.9: with the panel OPEN, DPAD instead moves focus inside
        // the panel (speed/preset/stop were unreachable before: every
        // direction was swallowed as a PTZ move) and OK triggers the
        // focused panel button instead of closing the panel. Holding
        // OK on a direction/zoom pad moves until release. OK repeats
        // are consumed, never re-toggle. BACK still returns to the
        // grid in one press (onKeyDown). Page/channel zoom keys stay
        // direct PTZ in both states.
        if (wallMode && !diagMode && fullscreenIndex >= 0) {
            int kc = event.getKeyCode();
            boolean dpad = kc == KeyEvent.KEYCODE_DPAD_UP
                    || kc == KeyEvent.KEYCODE_DPAD_DOWN
                    || kc == KeyEvent.KEYCODE_DPAD_LEFT
                    || kc == KeyEvent.KEYCODE_DPAD_RIGHT;
            boolean okKey = kc == KeyEvent.KEYCODE_DPAD_CENTER
                    || kc == KeyEvent.KEYCODE_ENTER
                    || kc == KeyEvent.KEYCODE_NUMPAD_ENTER;
            if (ptzMode && dpad) {
                if (event.getAction() == KeyEvent.ACTION_DOWN
                        && event.getRepeatCount() == 0) {
                    movePtzPanelFocus(kc);
                }
                return true;
            }
            if (ptzMode && okKey) {
                View focused = getCurrentFocus();
                if (focused instanceof TextView
                        && ptzPanelButtons.contains(focused)) {
                    String padDir = ptzDirectionForButton((TextView) focused);
                    if (event.getAction() == KeyEvent.ACTION_DOWN
                            && event.getRepeatCount() == 0) {
                        if (padDir != null) {
                            paintPtzPad((TextView) focused, true);
                            ptzMove(padDir, true);
                        } else {
                            focused.performClick();
                        }
                    } else if (event.getAction() == KeyEvent.ACTION_UP
                            && padDir != null) {
                        paintPtzPad((TextView) focused, false);
                        ptzMove(padDir, false);
                    }
                    return true;
                }
                // Focus outside the panel: fall through, onKeyDown
                // toggles the panel closed (repeat-guarded there).
            }
            String dir = ptzDirectionForKey(event.getKeyCode());
            if (dir != null) {
                // Light up the matching pad button while held (panel may
                // be open or not; painting a hidden pad is harmless).
                TextView pad = ptzDirButtons.get(dir);
                if (event.getAction() == KeyEvent.ACTION_DOWN
                        && event.getRepeatCount() == 0) {
                    if (pad != null) paintPtzPad(pad, true);
                    ptzMove(dir, true);
                } else if (event.getAction() == KeyEvent.ACTION_UP) {
                    if (pad != null) paintPtzPad(pad, false);
                    ptzMove(dir, false);
                }
                return true;
            }
        }
        return super.dispatchKeyEvent(event);
    }

    private String ptzDirectionForKey(int keyCode) {
        switch (keyCode) {
            case KeyEvent.KEYCODE_DPAD_UP: return "TOP";
            case KeyEvent.KEYCODE_DPAD_DOWN: return "BOTTOM";
            case KeyEvent.KEYCODE_DPAD_LEFT: return "LEFT";
            case KeyEvent.KEYCODE_DPAD_RIGHT: return "RIGHT";
            case KeyEvent.KEYCODE_PAGE_UP:
            case KeyEvent.KEYCODE_CHANNEL_UP: return "ZOOM_IN";
            case KeyEvent.KEYCODE_PAGE_DOWN:
            case KeyEvent.KEYCODE_CHANNEL_DOWN: return "ZOOM_OUT";
            default: return null;
        }
    }

    /** 3.9: direction of a panel pad button, or null for speed/preset/stop. */
    private String ptzDirectionForButton(TextView b) {
        for (Map.Entry<String, TextView> e : ptzDirButtons.entrySet()) {
            if (e.getValue() == b) return e.getKey();
        }
        return null;
    }

    private void registerPtzButton(TextView b, int row, int col) {
        ptzPanelButtons.add(b);
        ptzPanelCoords.put(b, new int[]{row, col});
    }

    /** 3.9: DPAD focus move inside the open PTZ panel (nearest
     *  neighbour by registered grid coords; focus lost -> stop key). */
    private void movePtzPanelFocus(int keyCode) {
        View focused = getCurrentFocus();
        if (!(focused instanceof TextView)
                || !ptzPanelButtons.contains(focused)) {
            if (ptzStopButton != null) ptzStopButton.requestFocus();
            return;
        }
        int[] cur = ptzPanelCoords.get(focused);
        if (cur == null) return;
        TextView best = null;
        int bestScore = Integer.MAX_VALUE;
        for (TextView b : ptzPanelButtons) {
            if (b == focused) continue;
            int[] c = ptzPanelCoords.get(b);
            if (c == null) continue;
            int dr = c[0] - cur[0];
            int dc = c[1] - cur[1];
            int primary;
            int secondary;
            switch (keyCode) {
                case KeyEvent.KEYCODE_DPAD_UP:
                    if (dr >= 0) continue;
                    primary = -dr; secondary = Math.abs(dc); break;
                case KeyEvent.KEYCODE_DPAD_DOWN:
                    if (dr <= 0) continue;
                    primary = dr; secondary = Math.abs(dc); break;
                case KeyEvent.KEYCODE_DPAD_LEFT:
                    if (dc >= 0) continue;
                    primary = -dc; secondary = Math.abs(dr); break;
                case KeyEvent.KEYCODE_DPAD_RIGHT:
                    if (dc <= 0) continue;
                    primary = dc; secondary = Math.abs(dr); break;
                default:
                    return;
            }
            int score = primary * 10 + secondary;
            if (score < bestScore) {
                bestScore = score;
                best = b;
            }
        }
        if (best != null) best.requestFocus();
    }

    /** Keep the 设置/诊断 buttons on top of grid, fullscreen and loading states. */
    private void addOverlay() {
        if (root == null) return;
        if (overlayBar == null) {
            overlayBar = new LinearLayout(this);
            overlayBar.setOrientation(LinearLayout.HORIZONTAL);
            ptzButton = overlayButton("云台");
            ptzButton.setOnClickListener(new View.OnClickListener() {
                @Override public void onClick(View v) { togglePtzMode(); }
            });
            muteButton = overlayButton(muteButtonText());
            muteButton.setOnClickListener(new View.OnClickListener() {
                @Override public void onClick(View v) { toggleMute(); }
            });
            LinearLayout.LayoutParams blp = new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
            blp.leftMargin = dp(8);
            LinearLayout.LayoutParams blp2 = new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
            blp2.leftMargin = dp(8);
            LinearLayout.LayoutParams blp3 = new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
            blp3.leftMargin = dp(8);
            overlayBar.addView(muteButton);
            overlayBar.addView(ptzButton, blp3);
        }
        if (clockView == null) {
            clockView = new TextView(this);
            clockView.setTextColor(Color.WHITE);
            clockView.setTextSize(20);
            clockView.setTypeface(Typeface.DEFAULT_BOLD);
            setRoundedBg(clockView, UI_LABEL_BG, 14);
            clockView.setPadding(dp(16), dp(8), dp(16), dp(8));
            softwareLayer(clockView);
        }
        detach(clockView);
        if (showClock) {
            FrameLayout.LayoutParams clp = new FrameLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT);
            clp.gravity = Gravity.TOP | Gravity.LEFT;
            clp.topMargin = dp(10);
            clp.leftMargin = dp(10);
            root.addView(clockView, clp);
            clockView.bringToFront();
            updateClock();
        }
        detach(overlayBar);
        FrameLayout.LayoutParams lp = new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        lp.gravity = Gravity.TOP | Gravity.RIGHT;
        lp.topMargin = dp(10);
        lp.rightMargin = dp(10);
        root.addView(overlayBar, lp);
        overlayBar.bringToFront();
        buildBottomNav();
        detach(bottomNav);
        FrameLayout.LayoutParams nlp = new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT);
        nlp.gravity = Gravity.BOTTOM | Gravity.CENTER_HORIZONTAL;
        nlp.bottomMargin = dp(14);
        root.addView(bottomNav, nlp);
        bottomNav.bringToFront();
        overlayShown = true;
        overlayBar.setAlpha(1f);
        overlayBar.setVisibility(View.VISIBLE);
        bottomNav.setAlpha(1f);
        bottomNav.setVisibility(ptzMode ? View.GONE : View.VISIBLE);
        attachPtzPanel();
        pokeOverlay();
        maybeShowHint();
    }

    private void updateClock() {
        if (clockView == null || !showClock || !wallMode || diagMode) return;
        clockView.setText(new SimpleDateFormat("HH:mm:ss", Locale.US)
                .format(new Date()));
    }

    /** One-time hint so auto-hidden buttons are discoverable. */
    private void maybeShowHint() {
        SharedPreferences p = getSharedPreferences(PREFS, MODE_PRIVATE);
        if (p.getBoolean("uiHintSeen", false) || root == null) return;
        p.edit().putBoolean("uiHintSeen", true).commit();
        if (overlayHint == null) {
            overlayHint = new TextView(this);
            overlayHint.setText("触摸屏幕或按遥控器任意键，显示底部导航");
            overlayHint.setTextColor(Color.WHITE);
            overlayHint.setTextSize(14);
            setRoundedBg(overlayHint, UI_LABEL_BG, 14);
            overlayHint.setPadding(dp(18), dp(10), dp(18), dp(10));
        }
        detach(overlayHint);
        FrameLayout.LayoutParams lp = new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        lp.gravity = Gravity.BOTTOM | Gravity.CENTER_HORIZONTAL;
        lp.bottomMargin = dp(92);
        root.addView(overlayHint, lp);
        overlayHint.bringToFront();
        handler.postDelayed(new Runnable() {
            @Override public void run() {
                if (overlayHint != null) detach(overlayHint);
            }
        }, 4500);
    }


    // ---------- PTZ (1.8) ----------
    // EasyNVR v7.7 web UI (verified locally against 7.7.423):
    //   POST /devices/{deviceId}/ptz/start {speed,direction,channel_id}
    //   POST /devices/{deviceId}/ptz/stop  {speed:0,direction,channel_id}
    //   direction: TOP/BOTTOM/LEFT/RIGHT/TOP_LEFT/.../ZOOM_IN/ZOOM_OUT/
    //              FOCUS_IN/FOCUS_OUT/IRIS_IN/IRIS_OUT
    //   speed: web slider 0-10 (default 5) sent x10 -> 50.
    //   GET  /devices/preset?device_id=&channel_id=      preset list
    //   POST /devices/{deviceId}/preset/{index}?channel_id=  goto preset
    // Channels carry protocol + ptz flag; PULL channels answer
    // 400 "该协议不支持的功能". PTZ needs ONVIF (or GB28181)接入.

    private Channel ptzChannel() {
        if (fullscreenIndex < 0 || fullscreenIndex >= channels.size()) return null;
        return channels.get(fullscreenIndex);
    }

    private void togglePtzMode() {
        pokeOverlay();
        Channel c = ptzChannel();
        if (c == null) {
            Toast.makeText(this, "先点一路放大到全屏，再开云台",
                    Toast.LENGTH_LONG).show();
            return;
        }
        if (!c.ptzSupported && !ptzForceMode) {
            // 1.9: explain + offer force-try. ptz_type outside {0,1,2}
            // means the channel's 云台类型 is set to none in EasyNVR;
            // PULL/PUSH is rejected by the server (400) but the user
            // may still want to see the real response.
            ptzLog = "通道协议=" + c.chanProtocol + " ptz_type=" + c.ptzType
                    + " ptz=" + c.ptzFlag + "，按前端规则不支持云台";
            final Channel fc = c;
            new AlertDialog.Builder(this)
                    .setTitle("该通道云台不可用")
                    .setMessage("协议 " + (c.chanProtocol.length() > 0
                                    ? c.chanProtocol : "未知")
                            + "，云台类型 ptz_type=" + c.ptzType + "。\n"
                            + "请在 EasyNVR 通道列表的「云台类型」里选一个类型"
                            + "（不要选无云台），且通道需以 ONVIF/GB28181 接入；"
                            + "PULL/PUSH 接入服务器会直接拒绝。\n"
                            + "也可以强制尝试一次，看服务器返回。")
                    .setPositiveButton("强制尝试", new DialogInterface.OnClickListener() {
                        @Override public void onClick(DialogInterface d, int w) {
                            ptzForceMode = true;
                            fc.ptzForce = true;
                            ptzLog = "用户强制尝试云台 协议=" + fc.chanProtocol
                                    + " ptz_type=" + fc.ptzType;
                            togglePtzMode();
                        }
                    })
                    .setNegativeButton("取消", null)
                    .show();
            return;
        }
        ptzMode = !ptzMode;
        if (ptzMode && seToken.length() == 0 && username.length() > 0) {
            // Pre-warm login so the first key press does not pay for it.
            ptzExec.execute(new Runnable() {
                @Override public void run() { loginSe(); }
            });
        }
        if (!ptzMode) ptzStopAll();
        updatePtzVisibility();
        // 3.9: hand remote focus to the panel (stop key) on open so
        // DPAD/OK work there immediately; back to the cell on close.
        if (ptzMode) {
            if (ptzStopButton != null) ptzStopButton.requestFocus();
        } else if (fullscreenIndex >= 0
                && fullscreenIndex < channels.size()) {
            channels.get(fullscreenIndex).cell.requestFocus();
        }
        Toast.makeText(this, ptzMode
                        ? "云台面板：方向键选按钮，OK 触发（方向键按钮按住移动），返回回宫格"
                        : "云台面板已关（方向键仍可直接控云台）",
                Toast.LENGTH_SHORT).show();
    }

    private void updatePtzVisibility() {
        if (ptzPanel == null) return;
        boolean show = ptzMode && overlayShown && fullscreenIndex >= 0
                && wallMode && !diagMode;
        ptzPanel.setVisibility(show ? View.VISIBLE : View.GONE);
        if (show) ptzPanel.bringToFront();
        if (bottomNav != null) {
            bottomNav.setVisibility(overlayShown && !ptzMode
                    ? View.VISIBLE : View.GONE);
        }
    }

    private void attachPtzPanel() {
        if (root == null) return;
        if (ptzPanel == null) ptzPanel = buildPtzPanel();
        detach(ptzPanel);
        FrameLayout.LayoutParams lp = new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT);
        lp.gravity = Gravity.BOTTOM | Gravity.RIGHT;
        lp.rightMargin = dp(14);
        lp.bottomMargin = dp(14);
        root.addView(ptzPanel, lp);
        updatePtzVisibility();
    }

    /** Direct-paint PTZ pad state: pressed = deep blue + white,
     *  focused = amber + dark text (3.9), normal = pale grey + dark
     *  text, all solid rounded fills. */
    private void paintPtzPad(TextView b, boolean pressed) {
        if (pressed) {
            setRoundedBg(b, UI_PRESS, 14);
            b.setTextColor(Color.WHITE);
        } else if (b.isFocused()) {
            setRoundedBg(b, UI_FOCUS, 14);
            b.setTextColor(UI_FOCUS_TEXT);
        } else {
            setRoundedBg(b, UI_BTN, 14);
            b.setTextColor(UI_TEXT);
        }
        b.invalidate();
    }

    private TextView ptzPadButton(String text, final String direction) {
        final TextView b = new TextView(this);
        b.setText(text);
        b.setTextColor(UI_TEXT);
        b.setTextSize(21);
        b.setTypeface(Typeface.DEFAULT_BOLD);
        b.setGravity(Gravity.CENTER);
        setRoundedBg(b, UI_BTN, 14);
        b.setMinWidth(dp(68));
        b.setMinHeight(dp(62));
        b.setPadding(dp(10), dp(10), dp(10), dp(10));
        b.setFocusable(true);
        b.setClickable(true);
        softwareLayer(b);
        b.setOnFocusChangeListener(new View.OnFocusChangeListener() {
            @Override public void onFocusChange(View v, boolean has) {
                if (!direction0Pressed(direction)) paintPtzPad(b, false);
            }
        });
        if (direction != null) {
            ptzDirButtons.put(direction, b);
            b.setOnTouchListener(new View.OnTouchListener() {
                @Override
                public boolean onTouch(View v, MotionEvent ev) {
                    if (ev.getAction() == MotionEvent.ACTION_DOWN) {
                        paintPtzPad(b, true);
                        pokeOverlay();
                        ptzMove(direction, true);
                    } else if (ev.getAction() == MotionEvent.ACTION_UP
                            || ev.getAction() == MotionEvent.ACTION_CANCEL) {
                        paintPtzPad(b, false);
                        ptzMove(direction, false);
                    }
                    return true;
                }
            });
        }
        return b;
    }

    private boolean direction0Pressed(String direction) {
        return direction != null && direction.equals(ptzActiveDir);
    }

    private LinearLayout buildPtzPanel() {
        ptzPanelButtons.clear();
        ptzPanelCoords.clear();
        LinearLayout panel = new LinearLayout(this);
        panel.setOrientation(LinearLayout.VERTICAL);
        setRoundedBg(panel, UI_CARD, 18);
        softwareLayer(panel);
        panel.setPadding(dp(16), dp(14), dp(16), dp(16));
        TextView ptzTitle = new TextView(this);
        ptzTitle.setText("云台控制");
        ptzTitle.setTextColor(UI_TEXT);
        ptzTitle.setTextSize(16);
        ptzTitle.setTypeface(Typeface.DEFAULT_BOLD);
        ptzTitle.setGravity(Gravity.CENTER);
        ptzTitle.setPadding(0, 0, 0, dp(10));
        panel.addView(ptzTitle);

        // row 1: up
        panel.addView(ptzRow(new String[]{null, "▲", null},
                new String[]{null, "TOP", null}, 0));
        // row 2: left / stop / right
        LinearLayout mid = new LinearLayout(this);
        mid.setOrientation(LinearLayout.HORIZONTAL);
        TextView leftBtn = ptzPadButton("◀", "LEFT");
        registerPtzButton(leftBtn, 1, 0);
        mid.addView(leftBtn);
        final TextView stop = ptzPadButton("■", null);
        ptzStopButton = stop;
        registerPtzButton(stop, 1, 1);
        setRoundedBg(stop, UI_DANGER, 14);
        stop.setTextColor(Color.WHITE);
        // Keep the stop key red on focus change (paintPtzPad would
        // repaint it pale grey); focus shows as amber + dark (3.9).
        stop.setOnFocusChangeListener(new View.OnFocusChangeListener() {
            @Override public void onFocusChange(View v, boolean has) {
                setRoundedBg(stop, has ? UI_FOCUS : UI_DANGER, 14);
                stop.setTextColor(has ? UI_FOCUS_TEXT : Color.WHITE);
                stop.invalidate();
            }
        });
        stop.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) { pokeOverlay(); ptzStopAll(); }
        });
        LinearLayout.LayoutParams mlp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        mlp.leftMargin = dp(6); mlp.rightMargin = dp(6);
        mid.addView(stop, mlp);
        TextView rightBtn = ptzPadButton("▶", "RIGHT");
        registerPtzButton(rightBtn, 1, 2);
        mid.addView(rightBtn);
        panel.addView(mid);
        panel.addView(ptzRow(new String[]{null, "▼", null},
                new String[]{null, "BOTTOM", null}, 2));

        LinearLayout zoomRow = new LinearLayout(this);
        zoomRow.setOrientation(LinearLayout.HORIZONTAL);
        zoomRow.setPadding(0, dp(8), 0, 0);
        TextView zoomOut = ptzPadButton("－", "ZOOM_OUT");
        registerPtzButton(zoomOut, 3, 0);
        TextView zoomIn = ptzPadButton("＋", "ZOOM_IN");
        registerPtzButton(zoomIn, 3, 2);
        TextView zoomLabel = new TextView(this);
        zoomLabel.setText("变焦");
        zoomLabel.setTextColor(UI_MUTED);
        zoomLabel.setTextSize(15);
        zoomLabel.setGravity(Gravity.CENTER);
        zoomRow.addView(zoomOut);
        zoomRow.addView(zoomLabel, new LinearLayout.LayoutParams(
                0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        zoomRow.addView(zoomIn);
        panel.addView(zoomRow);

        LinearLayout optRow = new LinearLayout(this);
        optRow.setOrientation(LinearLayout.HORIZONTAL);
        optRow.setPadding(0, dp(8), 0, 0);
        final TextView speedBtn = ptzPadButton("速度 中", null);
        registerPtzButton(speedBtn, 4, 0);
        speedBtn.setTextSize(15);
        speedBtn.setMinHeight(dp(52));
        speedBtn.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) {
                pokeOverlay();
                ptzSpeed = ptzSpeed <= 20 ? 50 : ptzSpeed <= 50 ? 80 : 20;
                speedBtn.setText(ptzSpeed <= 20 ? "速度 慢"
                        : ptzSpeed <= 50 ? "速度 中" : "速度 快");
            }
        });
        TextView presetBtn = ptzPadButton("预置位", null);
        registerPtzButton(presetBtn, 4, 2);
        presetBtn.setTextSize(15);
        presetBtn.setMinHeight(dp(52));
        presetBtn.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) { pokeOverlay(); showPresets(); }
        });
        optRow.addView(speedBtn, new LinearLayout.LayoutParams(
                0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        LinearLayout.LayoutParams plp = new LinearLayout.LayoutParams(
                0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
        plp.leftMargin = dp(6);
        optRow.addView(presetBtn, plp);
        panel.addView(optRow);
        return panel;
    }

    private LinearLayout ptzRow(String[] texts, String[] directions,
                                int rowIdx) {
        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.HORIZONTAL);
        LinearLayout.LayoutParams rlp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT);
        rlp.topMargin = dp(6);
        row.setLayoutParams(rlp);
        for (int i = 0; i < texts.length; i++) {
            if (texts[i] == null) {
                View spacer = new View(this);
                row.addView(spacer, new LinearLayout.LayoutParams(dp(68), dp(62)));
            } else {
                TextView b = ptzPadButton(texts[i], directions[i]);
                registerPtzButton(b, rowIdx, i);
                row.addView(b);
            }
            if (i < texts.length - 1) {
                View gap = new View(this);
                row.addView(gap, new LinearLayout.LayoutParams(dp(6), 1));
            }
        }
        return row;
    }

    private void ptzMove(final String direction, final boolean start) {
        final Channel c = ptzChannel();
        if (c == null) return;
        if (!c.ptzSupported && !ptzForceMode && !c.ptzForce) {
            // Toast on press only; the release must stay silent or every
            // direction tap would stack two toasts (3.6 direct keys).
            if (start) {
                Toast.makeText(this,
                        "该通道不支持云台（需 ONVIF 接入并设置云台类型）",
                        Toast.LENGTH_SHORT).show();
            }
            return;
        }
        // First press zero-delay; long-press repeats / duplicate downs and
        // stray ups never reach the network.
        if (start) {
            if (direction.equals(ptzActiveDir)) return;
            ptzActiveDir = direction;
        } else {
            if (!direction.equals(ptzActiveDir) && ptzActiveDir.length() > 0) {
                // stopping a direction that is not the active one: still
                // send stop (safety), but clear active state
            }
            ptzActiveDir = "";
            ptzGen.incrementAndGet(); // cancel any queued start
        }
        final int gen = ptzGen.get();
        final int speed = ptzSpeed;
        final long queuedAt = System.currentTimeMillis();
        ptzExec.execute(new Runnable() {
            @Override public void run() {
                if (start && gen != ptzGen.get()) return; // superseded by stop
                long t0 = System.currentTimeMillis();
                try {
                    JSONObject body = new JSONObject();
                    body.put("speed", start ? speed : 0);
                    body.put("direction", direction);
                    body.put("channel_id", c.channelId);
                    String path = "/devices/" + c.deviceId
                            + (start ? "/ptz/start" : "/ptz/stop");
                    // Short timeouts: PTZ must feel instant; a hung request
                    // must not stall the next command for 6-10s.
                    String[] res = apiPostSe(path, body.toString(), 1500, 2500);
                    long ms = System.currentTimeMillis() - t0;
                    ptzLastMs = ms;
                    final String result = res == null
                            ? "连不上" : "HTTP " + res[0] + " " + snippet(res[1], 120);
                    ptzLog = (start ? "start " : "stop ") + direction
                            + " speed=" + (start ? speed : 0) + " -> " + result
                            + " 耗时" + ms + "ms 排队" + (t0 - queuedAt) + "ms";
                    if (res == null || !"200".equals(res[0])) {
                        runOnUiThread(new Runnable() {
                            @Override public void run() {
                                Toast.makeText(MainActivity.this,
                                        "云台控制失败：" + result,
                                        Toast.LENGTH_SHORT).show();
                            }
                        });
                    }
                } catch (Exception e) {
                    ptzLastMs = System.currentTimeMillis() - t0;
                    ptzLog = "云台请求异常: " + e + " 耗时" + ptzLastMs + "ms";
                }
            }
        });
    }

    private void ptzStopAll() {
        Channel c = ptzChannel();
        if (c != null && (c.ptzSupported || ptzForceMode || c.ptzForce)) ptzMove("TOP", false);
    }

    private void showPresets() {
        final Channel c = ptzChannel();
        if (c == null) return;
        new Thread(new Runnable() {
            @Override public void run() {
                String[] res = apiGetSe("/devices/preset?device_id=" + c.deviceId
                        + "&channel_id=" + c.channelId);
                final List<String> names = new ArrayList<String>();
                final List<Integer> indexes = new ArrayList<Integer>();
                String err = null;
                try {
                    if (res != null && "200".equals(res[0])) {
                        JSONArray items = new JSONObject(res[1])
                                .optJSONArray("items");
                        if (items != null) {
                            for (int i = 0; i < items.length(); i++) {
                                JSONObject it = items.optJSONObject(i);
                                if (it == null) continue;
                                int idx = it.optInt("index", i + 1);
                                String name = it.optString("name", "");
                                indexes.add(idx);
                                names.add(idx + ". " + (name.length() > 0
                                        ? name : "预置位 " + idx));
                            }
                        }
                    } else {
                        err = res == null ? "连不上" : "HTTP " + res[0]
                                + " " + snippet(res[1], 120);
                    }
                } catch (Exception e) {
                    err = String.valueOf(e);
                }
                ptzLog = "预置位列表 -> " + (err != null ? err
                        : names.size() + " 个");
                final String ferr = err;
                runOnUiThread(new Runnable() {
                    @Override public void run() {
                        if (ferr != null) {
                            Toast.makeText(MainActivity.this,
                                    "读预置位失败：" + ferr, Toast.LENGTH_LONG).show();
                            return;
                        }
                        if (names.isEmpty()) {
                            Toast.makeText(MainActivity.this,
                                    "没有预置位（可在 EasyNVR 网页云台面板添加）",
                                    Toast.LENGTH_LONG).show();
                            return;
                        }
                        new AlertDialog.Builder(MainActivity.this)
                                .setTitle("跳转预置位")
                                .setItems(names.toArray(new CharSequence[0]),
                                        new DialogInterface.OnClickListener() {
                                            @Override
                                            public void onClick(DialogInterface d, int which) {
                                                gotoPreset(c, indexes.get(which));
                                            }
                                        })
                                .show();
                    }
                });
            }
        }).start();
    }

    private void gotoPreset(final Channel c, final int index) {
        new Thread(new Runnable() {
            @Override public void run() {
                String[] res = apiPostSe("/devices/" + c.deviceId
                        + "/preset/" + index + "?channel_id=" + c.channelId, "{}");
                final String result = res == null ? "连不上"
                        : "HTTP " + res[0] + " " + snippet(res[1], 120);
                ptzLog = "跳转预置位 " + index + " -> " + result;
                if (res == null || !"200".equals(res[0])) {
                    runOnUiThread(new Runnable() {
                        @Override public void run() {
                            Toast.makeText(MainActivity.this,
                                    "跳转预置位失败：" + result,
                                    Toast.LENGTH_SHORT).show();
                        }
                    });
                }
            }
        }).start();
    }

    // ---------- Wall ----------

    private void showWall() {
        helpBar = null; // settings view tree is discarded
        if (ptzActiveDir.length() > 0) ptzStopAll(); // 3.9
        ptzMode = false;
        wallMode = true;
        diagMode = false;
        fullscreenIndex = -1;
        root = new FrameLayout(this);
        root.setBackgroundColor(UI_WALL_BG);
        setContentView(root);

        if ("direct".equals(mode)) {
            List<ChannelInfo> infos = new ArrayList<ChannelInfo>();
            String[] lines = directUrls.split("\n");
            for (String line : lines) {
                String u = line.trim();
                if (u.length() == 0) continue;
                ChannelInfo ci = new ChannelInfo();
                ci.channelNo = infos.size() + 1;
                ci.name = "直连 " + ci.channelNo;
                ci.directUrl = u;
                infos.add(ci);
                if (infos.size() >= 9) break;
            }
            buildChannels(infos);
        } else if ("manual".equals(mode)) {
            buildChannels(manualInfos());
        } else {
            TextView loading = new TextView(this);
            loading.setText("正在从 EasyNVR 获取通道列表…");
            loading.setTextColor(UI_IDLE);
            loading.setTextSize(19);
            loading.setTypeface(Typeface.DEFAULT_BOLD);
            loading.setGravity(Gravity.CENTER);
            root.addView(loading, new FrameLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
            discoverChannels(true);
        }
        addOverlay();
    }

    private List<ChannelInfo> manualInfos() {
        List<ChannelInfo> infos = new ArrayList<ChannelInfo>();
        for (int i = 0; i < channelCount; i++) {
            ChannelInfo ci = new ChannelInfo();
            ci.channelNo = startChannel + i;
            ci.name = "通道 " + ci.channelNo;
            ci.deviceId = "";
            ci.channelId = deviceId; // optional manual channel ID, usually empty
            infos.add(ci);
        }
        return infos;
    }

    private void buildChannels(List<ChannelInfo> infos) {
        stopAll();
        fullscreenIndex = -1;
        // 3.0: selected channel count caps auto/manual channels and
        // fixes the grid size; fewer real channels leave empty cells
        // instead of shrinking/expanding the grid. Direct mode keeps
        // one cell per pasted line.
        if ("direct".equals(mode)) {
            gridCellCount = Math.max(1, infos.size());
        } else {
            int cap = Math.max(1, Math.min(9, channelCount));
            if (infos.size() > cap) {
                infos = new ArrayList<ChannelInfo>(infos.subList(0, cap));
            }
            gridCellCount = cap;
        }
        for (int i = 0; i < infos.size(); i++) {
            channels.add(makeChannel(i, infos.get(i)));
        }
        layoutGrid();
        rotationOffset = 0;
        rotationAt = System.currentTimeMillis();
        // 3.2: 1.5s stagger (was 800ms) + only in-window channels
        // start; out-of-window cells wait for rotation.
        int i = 0;
        for (final Channel c : channels) {
            if (inPlayWindow(c)) {
                handler.postDelayed(new Runnable() {
                    @Override public void run() { connect(c); }
                }, i * 1500L);
                i++;
            } else {
                setStatus(c, "等待轮播（同时播放上限 " + maxPlay + " 路）");
            }
        }
        if (channels.size() > 0) channels.get(0).cell.requestFocus();
    }

    private TextView capsuleLabel(String text, int sizeSp, boolean bold) {
        TextView t = new TextView(this);
        t.setText(text);
        t.setTextColor(Color.WHITE);
        t.setTextSize(sizeSp);
        if (bold) t.setTypeface(Typeface.DEFAULT_BOLD);
        t.setSingleLine(true);
        setRoundedBg(t, UI_LABEL_BG, 14);
        softwareLayer(t);
        t.setPadding(dp(12), dp(6), dp(12), dp(7));
        t.setVisibility(showLabels ? View.VISIBLE : View.GONE);
        return t;
    }

    /** Status capsule: solid label block, text tint by state.
     *  2.6: the dot is a text glyph, not a GradientDrawable (4.4 box
     *  renders gradient/oval drawables unreliably). */
    private void styleStatus(Channel c, String text) {
        int color;
        if (text.contains("播放中")) color = UI_OK;
        else if (text.contains("错误") || text.contains("失败")
                || text.contains("未返回") || text.contains("占位")) {
            color = UI_ERR;
        } else if (text.contains("等待") || text.contains("离线")) {
            color = UI_IDLE;
        } else color = UI_WARN;
        c.status.setTextColor(color);
    }

    private Channel makeChannel(final int index, ChannelInfo info) {
        final Channel c = new Channel();
        c.index = index;
        c.channelNo = info.channelNo;
        c.displayName = info.name;
        c.online = info.online;
        c.directUrl = info.directUrl;
        c.deviceId = info.deviceId == null ? "" : info.deviceId;
        c.channelId = info.channelId == null ? "" : info.channelId;
        c.playingStatus = info.playingStatus == null ? "" : info.playingStatus;
        c.onDemand = info.onDemand;
        c.serverPlaying = info.serverPlaying;
        c.chanProtocol = info.chanProtocol == null ? "" : info.chanProtocol;
        c.ptzSupported = info.ptzSupported;
        c.ptzType = info.ptzType;
        c.ptzFlag = info.ptzFlag;
        // 1.6: the user's preferred protocol is strict. No per-channel
        // remembered protocol and no reverse-proxy pre-emption: if RTSP
        // cannot pass a proxy, that failure is recorded when it happens
        // and only then falls back to HLS.
        c.currentProtocol = protocol;
        c.protoReason = "用户优先协议=" + protocol + "，严格先走 " + protocol;

        c.cell = new FrameLayout(this);
        c.cell.setBackgroundColor(UI_WALL_BG);
        // 2.6: 2dp solid frame painted by focus state (accent when the
        // remote focus is on this cell, wall-black otherwise).
        c.cell.setPadding(dp(3), dp(3), dp(3), dp(3));
        c.cell.setFocusable(true);
        c.cell.setFocusableInTouchMode(true);
        c.cell.setOnFocusChangeListener(new View.OnFocusChangeListener() {
            @Override public void onFocusChange(View v, boolean has) {
                v.setBackgroundColor(has ? UI_FOCUS : UI_WALL_BG); // 3.9 amber frame
                v.invalidate();
            }
        });

        c.video = new StretchVideoView(this);
        FrameLayout.LayoutParams vlp = new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT);
        vlp.gravity = Gravity.CENTER;
        c.cell.addView(c.video, vlp);

        // 1.7: FLV renders to its own view (MediaCodec), shown only
        // while the channel attempt protocol is FLV/RTSP内置.
        // 3.4: TextureView instead of SurfaceView. On the Allwinner
        // H3 box the HWC video overlay plane skewed grid-cell video
        // diagonally (UI/clock/labels and screenshots normal, so not
        // display scaling); TextureView forces GPU composition and
        // bypasses that plane. Click/long-click listeners below are
        // attached to the TextureView the same way.
        c.flvSurface = new TextureView(this);
        c.flvSurface.setOpaque(true);
        c.flvSurface.setVisibility(View.GONE);
        FrameLayout.LayoutParams flp = new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT);
        flp.gravity = Gravity.CENTER;
        c.cell.addView(c.flvSurface, flp);


        c.nameView = capsuleLabel(c.displayName, 15, true);
        FrameLayout.LayoutParams nlp = new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        nlp.gravity = Gravity.TOP | Gravity.LEFT;
        nlp.topMargin = dp(10);
        nlp.leftMargin = dp(10);
        c.cell.addView(c.nameView, nlp);

        c.status = capsuleLabel(c.online ? "\u25CF 连接中…" : "\u25CF 等待推流…", 13, false);
        FrameLayout.LayoutParams slp = new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        slp.gravity = Gravity.BOTTOM | Gravity.LEFT;
        slp.bottomMargin = dp(10);
        slp.leftMargin = dp(10);
        c.cell.addView(c.status, slp);
        styleStatus(c, c.online ? "连接中" : "等待推流");

        View.OnClickListener click = new View.OnClickListener() {
            @Override public void onClick(View v) { toggleFullscreen(index); }
        };
        c.cell.setOnClickListener(click);
        c.video.setOnClickListener(click);
        View.OnLongClickListener longClick = new View.OnLongClickListener() {
            @Override public boolean onLongClick(View v) { showDiagnostics(); return true; }
        };
        c.cell.setOnLongClickListener(longClick);
        c.video.setOnLongClickListener(longClick);
        c.flvSurface.setOnClickListener(click);
        c.flvSurface.setOnLongClickListener(longClick);

        c.video.setOnPreparedListener(new MediaPlayer.OnPreparedListener() {
            @Override
            public void onPrepared(MediaPlayer mp) {
                c.mediaPlayer = mp;
                c.playing = true;
                c.preparedAt = System.currentTimeMillis();
                c.playerState = "已准备(prepared)";
                try {
                    c.videoWidth = mp.getVideoWidth();
                    c.videoHeight = mp.getVideoHeight();
                    if (c.videoWidth > 0 && c.videoHeight > 0) {
                        c.video.getHolder().setFixedSize(
                                c.videoWidth & ~1, c.videoHeight & ~1);
                    }
                } catch (Exception ignored) {}
                c.failCount = 0;
                c.bufferingSince = 0;
                c.lastPosition = -1;
                c.lastPositionAt = System.currentTimeMillis();
                setStatus(c, "播放中 (" + c.currentProtocol + ")");
                try { mp.setVolume(soundOn ? 1f : 0f, soundOn ? 1f : 0f); }
                catch (Exception ignored) {}
                // 1.6: do not remember the working protocol per channel;
                // a placeholder HLS stream "prepares" fine and would pin
                // the channel to HLS against the user's RTSP choice.
                c.video.start();
            }
        });
        c.video.setOnErrorListener(new MediaPlayer.OnErrorListener() {
            @Override
            public boolean onError(MediaPlayer mp, int what, int extra) {
                c.mediaPlayer = null;
                c.playing = false;
                c.playerState = "播放器错误 " + what + "/" + extra;
                c.lastError = "MediaPlayer error what=" + what + " extra=" + extra
                        + " protocol=" + c.currentProtocol;
                flipProtocol(c, "播放器错误 " + what + "/" + extra);
                scheduleRetry(c, "播放器错误 " + what + "/" + extra
                        + "，换" + c.currentProtocol);
                return true;
            }
        });
        c.video.setOnCompletionListener(new MediaPlayer.OnCompletionListener() {
            @Override
            public void onCompletion(MediaPlayer mp) {
                c.mediaPlayer = null;
                c.playing = false;
                c.lastError = "stream completed protocol=" + c.currentProtocol;
                flipProtocol(c, "流结束/断开");
                if (c.online) scheduleRetry(c, "流已断开，换" + c.currentProtocol);
                else { setStatus(c, "等待推流..."); scheduleRetry(c, null); }
            }
        });
        c.video.setOnInfoListener(new MediaPlayer.OnInfoListener() {
            @Override
            public boolean onInfo(MediaPlayer mp, int what, int extra) {
                if (what == MediaPlayer.MEDIA_INFO_BUFFERING_START) {
                    c.bufferingSince = System.currentTimeMillis();
                    c.playerState = "缓冲中";
                    setStatus(c, "缓冲中...");
                }
                if (what == MediaPlayer.MEDIA_INFO_BUFFERING_END) {
                    if (c.bufferingSince > 0) {
                        c.bufferingTotalMs += System.currentTimeMillis() - c.bufferingSince;
                    }
                    c.bufferingSince = 0;
                    c.playerState = "播放中";
                    setStatus(c, "播放中 (" + c.currentProtocol + ")");
                }
                if (what == MediaPlayer.MEDIA_INFO_VIDEO_RENDERING_START) {
                    c.firstFrameAt = System.currentTimeMillis();
                    c.playerState = "首帧已渲染";
                    try {
                        c.videoWidth = mp.getVideoWidth();
                        c.videoHeight = mp.getVideoHeight();
                    } catch (Exception ignored) {}
                }
                if (what == MediaPlayer.MEDIA_INFO_VIDEO_TRACK_LAGGING) {
                    c.playerState = "视频轨滞后(lagging)";
                }
                return false;
            }
        });
        return c;
    }

    /** Web-UI PTZ rule: not PULL/PUSH, and ptz_type in {0,1,2} (or absent). */
    private static boolean ptzSupportedFor(String proto, int ptzType) {
        if (proto == null) return false;
        String p = proto.trim().toUpperCase();
        if (p.length() == 0 || "PULL".equals(p) || "PUSH".equals(p)) return false;
        return ptzType < 0 || ptzType == 0 || ptzType == 1 || ptzType == 2;
    }

    private String waitingSourceText(Channel c) {
        String ps = c.playingStatus == null ? "" : c.playingStatus.trim();
        if (ps.length() > 0) {
            if (ps.length() > 60) ps = ps.substring(0, 60) + "...";
            return "等待源头出流: " + ps;
        }
        return "等待源头出流";
    }

    private void flipProtocol(Channel c) {
        flipProtocol(c, "失败自动切换");
    }

    /** Switch attempt protocol, recording why (shown in diagnostics). */
    private void flipProtocol(Channel c, String why) {
        if (c.directUrl != null) return;
        String from = c.currentProtocol;
        c.currentProtocol = "FLV".equals(from) ? "HLS" : "FLV";
        c.protoReason = from + " " + why + "，切 " + c.currentProtocol
                + "（用户优先=" + protocol + "）";
        String line = from + "->" + c.currentProtocol + " " + why;
        c.protoSwitchLog = c.protoSwitchLog.length() == 0 ? line
                : (c.protoSwitchLog + " | " + line);
        if (c.protoSwitchLog.length() > 400) {
            c.protoSwitchLog = c.protoSwitchLog.substring(
                    c.protoSwitchLog.length() - 400);
        }
    }

    private void layoutGrid() {
        if (root == null) return;
        for (Channel ch : channels) {
            ch.nameView.setTextSize(14);
            ch.status.setTextSize(13);
        }
        root.removeAllViews();
        int n = Math.max(channels.size(), gridCellCount);
        int cols;
        if (n <= 1) cols = 1;
        else if (n == 2) cols = 2;
        else if (n <= 4) cols = 2;
        else cols = 3;
        int rows = Math.max(1, (n + cols - 1) / cols);

        LinearLayout grid = new LinearLayout(this);
        grid.setOrientation(LinearLayout.VERTICAL);
        grid.setBackgroundColor(UI_WALL_BG);
        grid.setPadding(dp(4), dp(4), dp(4), dp(4));
        root.addView(grid, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));

        int idx = 0;
        for (int r = 0; r < rows; r++) {
            LinearLayout row = new LinearLayout(this);
            row.setOrientation(LinearLayout.HORIZONTAL);
            grid.addView(row, new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f));
            for (int col = 0; col < cols; col++) {
                // 3.1: n is grid cells (selected count), channels may be
                // fewer (3 real + 1 empty). Never index past channels.
                if (idx < n && idx < channels.size()) {
                    Channel c = channels.get(idx++);
                    detach(c.cell);
                    LinearLayout.LayoutParams clp = new LinearLayout.LayoutParams(0,
                            ViewGroup.LayoutParams.MATCH_PARENT, 1f);
                    clp.setMargins(dp(3), dp(3), dp(3), dp(3));
                    row.addView(c.cell, clp);
                } else {
                    idx++;
                    TextView empty = new TextView(this);
                    empty.setText("空位");
                    empty.setTextColor(UI_IDLE);
                    empty.setTextSize(20);
                    empty.setGravity(Gravity.CENTER);
                    empty.setBackgroundColor(UI_CELL);
                    LinearLayout.LayoutParams elp = new LinearLayout.LayoutParams(0,
                            ViewGroup.LayoutParams.MATCH_PARENT, 1f);
                    elp.setMargins(dp(3), dp(3), dp(3), dp(3));
                    row.addView(empty, elp);
                }
            }
        }
        addOverlay();
        resumeVideos();
    }

    private void detach(View v) {
        ViewGroup parent = (ViewGroup) v.getParent();
        if (parent != null) parent.removeView(v);
    }

    private void resumeVideos() {
        handler.postDelayed(new Runnable() {
            @Override
            public void run() {
                for (Channel c : channels) {
                    if (c.playing) {
                        try { c.video.start(); } catch (Exception ignored) {}
                    }
                }
            }
        }, 300);
    }

    private void toggleFullscreen(int index) {
        if (!wallMode || diagMode) return;
        if (index < 0 || index >= channels.size()) return;
        pokeOverlay();
        if (fullscreenIndex == index) {
            // 3.6: stop any direct-key PTZ move even if panel never opened.
            ptzMode = false;
            ptzStopAll();
            updatePtzVisibility();
            fullscreenIndex = -1;
            layoutGrid();
            channels.get(index).cell.requestFocus();
            rotationAt = System.currentTimeMillis();
            applyPlayWindow();
        } else {
            fullscreenIndex = index;
            // 3.2: with a play limit, fullscreen decodes alone.
            if (maxPlay > 0) {
                for (Channel other : channels) {
                    if (other.index != index
                            && (other.playing || (other.flvPlayer != null || other.rtspPlayer != null)
                                || other.retryPending)) {
                        pauseChannelForRotation(other);
                    }
                }
                Channel self = channels.get(index);
                if (!self.playing && self.flvPlayer == null && self.rtspPlayer == null
                        && !self.retryPending) {
                    handler.postDelayed(new Runnable() {
                        @Override public void run() { connect(self); }
                    }, 300);
                }
            }
            Channel c = channels.get(index);
            // Fullscreen info bar: larger, still two solid capsules.
            c.nameView.setTextSize(18);
            c.status.setTextSize(15);
            root.removeAllViews();
            detach(c.cell);
            root.addView(c.cell, new FrameLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
            c.cell.requestFocus();
            addOverlay();
            resumeVideos();
            // 3.6: pre-warm login so the first direction press is instant,
            // and tell the user the fullscreen key map once per entry.
            if (c.ptzSupported || ptzForceMode || c.ptzForce) {
                if (seToken.length() == 0 && username.length() > 0) {
                    ptzExec.execute(new Runnable() {
                        @Override public void run() { loginSe(); }
                    });
                }
                Toast.makeText(this,
                        "方向键控云台，OK 云台面板，返回回宫格",
                        Toast.LENGTH_SHORT).show();
            }
        }
    }

    // ---------- Discovery ----------

    private void discoverChannels(final boolean initial) {
        new Thread(new Runnable() {
            @Override
            public void run() {
                final List<ChannelInfo> infos = fetchChannelInfos();
                runOnUiThread(new Runnable() {
                    @Override
                    public void run() {
                        if (!wallMode || !"auto".equals(mode)) return;
                        if (infos == null || infos.size() == 0) {
                            if (initial && channels.size() == 0) {
                                Toast.makeText(MainActivity.this,
                                        "自动发现失败，先按手动通道播放，可在设置里改",
                                        Toast.LENGTH_LONG).show();
                                buildChannels(manualInfos());
                            }
                            return;
                        }
                        int cap = Math.max(1, Math.min(9, channelCount));
                        List<ChannelInfo> capped = infos.size() > cap
                                ? new ArrayList<ChannelInfo>(
                                        infos.subList(0, cap)) : infos;
                        if (sameChannelSet(capped)) {
                            for (Channel c : channels) {
                                for (ChannelInfo ci : capped) {
                                    if (ci.channelNo == c.channelNo) {
                                        c.online = ci.online;
                                        c.playingStatus = ci.playingStatus == null
                                                ? "" : ci.playingStatus;
                                        c.onDemand = ci.onDemand;
                                        c.serverPlaying = ci.serverPlaying;
                                        c.chanProtocol = ci.chanProtocol;
                                        c.ptzSupported = ci.ptzSupported;
                                        c.ptzType = ci.ptzType;
                                        c.ptzFlag = ci.ptzFlag;
                                        if (c.playingStatus.length() > 0 && !c.playing) {
                                            setStatus(c, waitingSourceText(c) + "...");
                                        }
                                        if (ci.name != null && ci.name.length() > 0) {
                                            c.displayName = ci.name;
                                            c.nameView.setText(ci.name);
                                        }
                                        if (!c.online && !c.playing) {
                                            setStatus(c, "等待推流...");
                                        }
                                    }
                                }
                            }
                        } else if (!diagMode) {
                            buildChannels(capped);
                        }
                    }
                });
            }
        }).start();
    }

    private boolean sameChannelSet(List<ChannelInfo> infos) {
        if (infos.size() != channels.size()) return false;
        for (int i = 0; i < infos.size(); i++) {
            if (infos.get(i).channelNo != channels.get(i).channelNo) return false;
            String d1 = infos.get(i).deviceId == null ? "" : infos.get(i).deviceId;
            if (!d1.equals(channels.get(i).deviceId)) return false;
            String c1 = infos.get(i).channelId == null ? "" : infos.get(i).channelId;
            if (!c1.equals(channels.get(i).channelId)) return false;
        }
        return true;
    }

    private List<ChannelInfo> fetchChannelInfos() {
        if ("se".equals(effectiveApi())) return fetchSeChannelInfos();
        String[] res = apiGet(apiUrl("/api/v1/getchannels?start=0&limit=64"));
        if (res == null) return null;
        return parseChannelInfos(res[1]);
    }

    private void dlog(String line) {
        synchronized (detectLog) {
            detectLog.append(line).append("\n");
            if (detectLog.length() > 4000) {
                detectLog.delete(0, detectLog.length() - 4000);
            }
        }
    }

    /**
     * Resolve legacy vs new SE API. Auto: try legacy getchannels first,
     * on 404/unparseable try SE login + device list candidates.
     * Must be called from a background thread.
     */
    private synchronized String effectiveApi() {
        // v1.3: real EasyNVR v7.7 API verified against a local v7.7.423
        // instance. "auto"/"se" both mean the v7.7 API; the legacy
        // EasyDarwin-style API is only used when explicitly selected.
        if ("legacy".equals(apiType)) return "legacy";
        detectedApi = "se";
        return "se";
    }

    // ---------- EasyNVR v7.7 API (verified on local v7.7.423) ----------

    private synchronized boolean loginSe() {
        if (username.length() == 0) {
            dlog("EasyNVR 登录 -> 未填用户名，v7.7 必须登录");
            return false;
        }
        try {
            JSONObject req = new JSONObject();
            req.put("username", username);
            req.put("password", sha256(password));
            String[] res = httpPost(apiUrl("/login"), req.toString());
            if (res == null) {
                dlog("EasyNVR 登录 POST /login -> 连不上"
                        + (lastHttpError.length() > 0 ? " (" + lastHttpError + ")" : ""));
                return false;
            }
            dlog("EasyNVR 登录 POST /login -> HTTP " + res[0]);
            if (!"200".equals(res[0])) {
                dlog("登录失败返回: " + snippet(res[1], 200));
                return false;
            }
            String token = extractToken(res[1]);
            if (token.length() > 0) seToken = token;
            dlog(seToken.length() > 0 ? "已拿到 JWT token" : "登录返回里没找到 token");
            return seToken.length() > 0;
        } catch (Exception e) {
            dlog("EasyNVR 登录异常: " + e.getMessage());
            return false;
        }
    }

    private String sha256(String s) {
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            byte[] digest = md.digest(s.getBytes("UTF-8"));
            StringBuilder sb = new StringBuilder();
            for (byte b : digest) sb.append(String.format("%02x", b & 0xff));
            return sb.toString();
        } catch (Exception e) {
            return s;
        }
    }

    private String extractToken(String body) {
        try {
            JSONObject root = new JSONObject(body);
            String t = findStringField(root,
                    new String[]{"token", "Token", "access_token", "AccessToken"});
            if (t.length() > 0) return t;
        } catch (Exception ignored) {}
        return "";
    }

    private String findStringField(Object node, String[] keys) {
        if (node instanceof JSONObject) {
            JSONObject o = (JSONObject) node;
            for (String k : keys) {
                String v = o.optString(k, "");
                if (v.length() > 0 && !"null".equals(v)) return v;
            }
            java.util.Iterator<String> it = o.keys();
            while (it.hasNext()) {
                String v = findStringField(o.opt(it.next()), keys);
                if (v.length() > 0) return v;
            }
        } else if (node instanceof JSONArray) {
            JSONArray a = (JSONArray) node;
            for (int i = 0; i < a.length(); i++) {
                String v = findStringField(a.opt(i), keys);
                if (v.length() > 0) return v;
            }
        }
        return "";
    }

    /** GET a v7.7 API path with JWT Bearer auth; re-login on 401. */
    private String[] apiGetSe(String pathAndQuery) {
        if (seToken.length() == 0 && username.length() > 0) loginSe();
        String[] res = httpGet(apiUrl(pathAndQuery));
        if (res != null && ("401".equals(res[0]) || "403".equals(res[0]))
                && username.length() > 0) {
            seToken = "";
            if (loginSe()) res = httpGet(apiUrl(pathAndQuery));
        }
        return res;
    }

    /** POST a v7.7 API path (JSON) with JWT Bearer auth; re-login on 401. */
    private String[] apiPostSe(String path, String jsonBody) {
        return apiPostSe(path, jsonBody, 6000, 10000);
    }

    private String[] apiPostSe(String path, String jsonBody,
                               int connectMs, int readMs) {
        if (seToken.length() == 0 && username.length() > 0) loginSe();
        String[] res = httpPost(apiUrl(path), jsonBody, connectMs, readMs);
        if (res != null && ("401".equals(res[0]) || "403".equals(res[0]))
                && username.length() > 0) {
            seToken = "";
            if (loginSe()) res = httpPost(apiUrl(path), jsonBody,
                    connectMs, readMs);
        }
        return res;
    }

    private String seUrl(String pathAndQuery) {
        return apiUrl(pathAndQuery);
    }

    private List<ChannelInfo> fetchSeChannelInfos() {
        String[] res = apiGetSe("/channels?page=1&size=100");
        if (res == null) {
            dlog("GET /channels -> 连不上"
                    + (lastHttpError.length() > 0 ? " (" + lastHttpError + ")" : ""));
            return null;
        }
        dlog("GET /channels -> HTTP " + res[0]);
        if (!"200".equals(res[0])) {
            dlog("/channels 返回: " + snippet(res[1], 200));
            return null;
        }
        List<ChannelInfo> infos = parseV77Channels(res[1]);
        if (infos != null) {
            dlog("从 /channels 解析到 " + infos.size() + " 个通道");
            return infos;
        }
        dlog("/channels 返回 200 但没解析出通道，返回片段: " + snippet(res[1], 200));
        return null;
    }

    /** Parse GET /channels {"items":[{id,name,device_id,status,enabled,is_dir}]}. */
    private List<ChannelInfo> parseV77Channels(String body) {
        try {
            JSONObject root = new JSONObject(body);
            JSONArray items = root.optJSONArray("items");
            if (items == null) return null;
            List<ChannelInfo> infos = new ArrayList<ChannelInfo>();
            for (int i = 0; i < items.length(); i++) {
                JSONObject ch = items.optJSONObject(i);
                if (ch == null) continue;
                if (ch.optBoolean("is_dir", false)) continue;
                if (ch.has("enabled") && !ch.optBoolean("enabled", true)) continue;
                ChannelInfo ci = new ChannelInfo();
                ci.channelId = ch.optString("id", "");
                if (ci.channelId.length() == 0) continue;
                ci.deviceId = ch.optString("device_id", "");
                ci.channelNo = infos.size() + 1;
                ci.name = ch.optString("name", "");
                if (ci.name.length() == 0) ci.name = ch.optString("device_name", "");
                if (ci.name.length() == 0) ci.name = "通道 " + ci.channelNo;
                ci.online = ch.optBoolean("status", true);
                ci.playingStatus = ch.optString("playing_status", "");
                ci.onDemand = ch.optBoolean("on_demand", false);
                ci.serverPlaying = ch.optBoolean("playing", false);
                ci.chanProtocol = ch.optString("protocol", "");
                // 1.9: match the EasyNVR web UI. It does NOT use the
                // channel "ptz" boolean (false until the device ability
                // probe succeeds); supportPTZ = protocol is not
                // PULL/PUSH, disablePTZ = ptz_type not in {0,1,2}.
                ci.ptzFlag = ch.optBoolean("ptz", false);
                ci.ptzType = ch.optInt("ptz_type", -1);
                ci.ptzSupported = ptzSupportedFor(ci.chanProtocol, ci.ptzType);
                infos.add(ci);
            }
            return infos;
        } catch (Exception e) {
            return null;
        }
    }

    /** Parse SE device list; devices may embed channels or need /api/v1/channel. */
    private List<ChannelInfo> parseSeDevices(String body) {
        try {
            Object root = body.trim().startsWith("[")
                    ? (Object) new JSONArray(body) : new JSONObject(body);
            JSONArray devices = findArray(root, new String[]{
                    "devices", "Devices", "list", "List", "data", "Data",
                    "items", "rows", "result", "Result"});
            if (devices == null && root instanceof JSONArray) devices = (JSONArray) root;
            if (devices == null) return null;
            List<ChannelInfo> infos = new ArrayList<ChannelInfo>();
            for (int i = 0; i < devices.length(); i++) {
                JSONObject dev = devices.optJSONObject(i);
                if (dev == null) continue;
                String devId = firstString(dev, new String[]{
                        "deviceId", "DeviceID", "DeviceId", "device_id", "ID", "Id", "id"});
                String devName = firstString(dev, new String[]{
                        "name", "Name", "deviceName", "DeviceName"});
                JSONArray chans = findArray(dev, new String[]{
                        "channels", "Channels", "channelList", "ChannelList"});
                if (chans == null && devId.length() > 0) {
                    chans = fetchSeChannels(devId);
                }
                if (chans != null && chans.length() > 0) {
                    for (int j = 0; j < chans.length(); j++) {
                        JSONObject ch = chans.optJSONObject(j);
                        if (ch == null) continue;
                        ChannelInfo ci = new ChannelInfo();
                        ci.deviceId = devId;
                        ci.channelId = firstString(ch, new String[]{
                                "channelId", "ChannelID", "ChannelId", "channel_id",
                                "ID", "Id", "id", "channel", "Channel",
                                "ChannelNum", "channelNum"});
                        ci.channelNo = parseInt(ci.channelId, infos.size() + 1);
                        if (ci.channelId.length() == 0) {
                            ci.channelId = String.valueOf(ci.channelNo);
                        }
                        ci.name = firstString(ch, new String[]{
                                "name", "Name", "channelName", "ChannelName"});
                        if (ci.name.length() == 0) {
                            ci.name = (devName.length() > 0 ? devName + " " : "")
                                    + "通道 " + ci.channelId;
                        }
                        ci.online = parseOnline(ch);
                        infos.add(ci);
                    }
                } else if (devId.length() > 0) {
                    // Device without channel info: assume channel 1..count.
                    for (int j = 0; j < channelCount; j++) {
                        ChannelInfo ci = new ChannelInfo();
                        ci.deviceId = devId;
                        ci.channelNo = startChannel + j;
                        ci.channelId = String.valueOf(ci.channelNo);
                        ci.name = (devName.length() > 0 ? devName + " " : "")
                                + "通道 " + ci.channelNo;
                        ci.online = parseOnline(dev);
                        infos.add(ci);
                    }
                }
            }
            return infos.size() > 0 ? infos : null;
        } catch (Exception e) {
            return null;
        }
    }

    private JSONArray fetchSeChannels(String devId) {
        String enc;
        try { enc = URLEncoder.encode(devId, "UTF-8"); }
        catch (Exception e) { enc = devId; }
        String[] candidates = {
                "/api/v1/channel?device=" + enc,
                "/api/v1/channel?deviceId=" + enc,
                "/api/v1/channel?parentDeviceID=" + enc,
                "/api/v1/devices/" + enc + "/channels"
        };
        for (String path : candidates) {
            String[] res = apiGetSe(path);
            if (res == null) {
                dlog("新版 SE " + path + " -> 连不上");
                continue;
            }
            dlog("新版 SE " + path + " -> HTTP " + res[0]);
            if (!"200".equals(res[0])) continue;
            try {
                Object root = res[1].trim().startsWith("[")
                        ? (Object) new JSONArray(res[1]) : new JSONObject(res[1]);
                JSONArray arr = findArray(root, new String[]{
                        "channels", "Channels", "list", "List", "data", "Data",
                        "items", "rows", "result", "Result"});
                if (arr == null && root instanceof JSONArray) arr = (JSONArray) root;
                if (arr != null && arr.length() > 0) return arr;
            } catch (Exception ignored) {}
        }
        return null;
    }

    private JSONArray findArray(Object node, String[] keys) {
        if (node instanceof JSONObject) {
            JSONObject o = (JSONObject) node;
            for (String k : keys) {
                JSONArray a = o.optJSONArray(k);
                if (a != null) return a;
            }
            java.util.Iterator<String> it = o.keys();
            while (it.hasNext()) {
                JSONArray a = findArray(o.opt(it.next()), keys);
                if (a != null) return a;
            }
        }
        return null;
    }

    private List<ChannelInfo> parseChannelInfos(String body) {
        try {
            JSONObject root = new JSONObject(body);
            JSONObject darwin = root.optJSONObject("EasyDarwin");
            JSONObject b = darwin != null ? darwin.optJSONObject("Body") : null;
            JSONArray arr = b != null ? b.optJSONArray("Channels") : null;
            if (arr == null) arr = root.optJSONArray("Channels");
            if (arr == null) return null;
            List<ChannelInfo> infos = new ArrayList<ChannelInfo>();
            for (int i = 0; i < arr.length(); i++) {
                JSONObject o = arr.optJSONObject(i);
                if (o == null) continue;
                ChannelInfo ci = new ChannelInfo();
                ci.channelNo = firstInt(o, new String[]{"Channel", "channel", "ID", "Id", "id"}, i + 1);
                ci.name = firstString(o, new String[]{"Name", "name", "ChannelName"});
                if (ci.name.length() == 0) ci.name = "通道 " + ci.channelNo;
                ci.online = parseOnline(o);
                infos.add(ci);
            }
            return infos;
        } catch (Exception e) {
            return null;
        }
    }

    private int firstInt(JSONObject o, String[] keys, int def) {
        for (String k : keys) {
            if (o.has(k)) {
                int v = o.optInt(k, -1);
                if (v > 0) return v;
                try {
                    int parsed = Integer.parseInt(o.optString(k, ""));
                    if (parsed > 0) return parsed;
                } catch (Exception ignored) {}
            }
        }
        return def;
    }

    private String firstString(JSONObject o, String[] keys) {
        for (String k : keys) {
            String v = o.optString(k, "");
            if (v.length() > 0) return v;
        }
        return "";
    }

    private boolean parseOnline(JSONObject o) {
        String[] keys = {"Online", "online", "Status", "status", "State", "state"};
        for (String k : keys) {
            if (!o.has(k)) continue;
            Object v = o.opt(k);
            if (v instanceof Boolean) return (Boolean) v;
            String s = String.valueOf(v).toLowerCase();
            if (s.contains("online") || s.equals("1") || s.equals("true")
                    || s.contains("playing") || s.contains("push")) return true;
            if (s.contains("offline") || s.equals("0") || s.equals("false")
                    || s.contains("stop")) return false;
        }
        return true;
    }

    // ---------- Streaming ----------

    private void setStatus(final Channel c, final String text) {
        runOnUiThread(new Runnable() {
            @Override public void run() {
                c.status.setText("\u25CF " + text);
                styleStatus(c, text);
            }
        });
    }

    private void connect(final Channel c) {
        if (!wallMode) return;
        if (!inPlayWindow(c)) {
            setStatus(c, "等待轮播（同时播放上限 " + maxPlay + " 路）");
            return;
        }
        c.retryPending = false;
        if (c.countdownTask != null) handler.removeCallbacks(c.countdownTask);
        final int gen = ++c.generation;
        c.playing = false;
        c.attemptAt = System.currentTimeMillis();
        c.reconnects++;
        if (c.directUrl != null) {
            playUrl(c, gen, c.directUrl);
            return;
        }
        setStatus(c, c.online ? "连接中 (" + c.currentProtocol + ")..." : "等待推流...");
        new Thread(new Runnable() {
            @Override
            public void run() {
                boolean se = "se".equals(effectiveApi());
                String api;
                String[] res;
                if (se) {
                    String chanId = c.channelId;
                    if (chanId == null || chanId.length() == 0
                            || chanId.matches("\\d+")) {
                        // Manual mode: resolve the Nth channel from /channels.
                        List<ChannelInfo> infos = fetchSeChannelInfos();
                        int idx = c.channelNo - startChannel;
                        if (infos != null && idx >= 0 && idx < infos.size()) {
                            chanId = infos.get(idx).channelId;
                            c.channelId = chanId;
                            c.deviceId = infos.get(idx).deviceId;
                        } else {
                            chanId = "";
                        }
                    }
                    if (chanId.length() == 0) {
                        c.lastError = "没拿到通道 ID（先确认 EasyNVR 里有通道、账号密码正确）";
                        scheduleRetry(c, "没拿到通道，检查账号/通道");
                        return;
                    }
                    try {
                        api = "/channels/" + URLEncoder.encode(chanId, "UTF-8") + "/play";
                    } catch (Exception e) {
                        api = "/channels/" + chanId + "/play";
                    }
                    c.lastApiUrl = apiUrl(api);
                    res = apiPostSe(api, "{\"active_second\":0}");
                } else {
                    api = apiUrl("/api/v1/getchannelstream?channel=" + c.channelNo
                            + "&protocol=" + c.currentProtocol);
                    c.lastApiUrl = api;
                    res = apiGet(api);
                }
                if (gen != c.generation || !wallMode) return;
                if (res == null) {
                    c.lastError = "接口请求失败 " + api
                            + (lastHttpError.length() > 0 ? " (" + lastHttpError + ")" : "");
                    scheduleRetry(c, "接口连不上（检查地址/端口）");
                    return;
                }
                String body = res[1];
                c.lastApi = mask(body.length() > 300 ? body.substring(0, 300) : body);
                String url = se ? extractPlayUrl(c, body) : extractUrl(body);
                if (c.rtspMissing) {
                    // 1.6: user chose RTSP but play returned no rtsp
                    // address (RTSP output off, or enabled but service not
                    // restarted). Say so in the cell; do NOT silently fall
                    // back to HLS, which may be placeholder segments.
                    c.lastError = "EasyNVR 未返回 RTSP 地址（address.rtsp 为空）："
                            + "请在 EasyNVR 基础配置开启 RTSP 服务端口，保存后"
                            + "重启 EasyNVR 服务再试";
                    scheduleRetry(c, "未返回RTSP地址：开启RTSP输出并重启服务");
                    return;
                }
                if (c.flvMissing) {
                    c.lastError = "EasyNVR 未返回 FLV 地址（address.http_flv 为空）";
                    scheduleRetry(c, "未返回FLV地址，检查EasyNVR流媒体配置");
                    return;
                }
                if (url == null || url.length() == 0) {
                    c.lastError = "接口无流地址 HTTP " + res[0];
                    flipProtocol(c, "接口无流地址 HTTP " + res[0]);
                    if (!c.online) {
                        setStatus(c, "等待推流...");
                        scheduleRetry(c, null);
                    } else {
                        scheduleRetry(c, "404".equals(res[0])
                                ? "接口不存在 HTTP 404（确认地址端口 10000）"
                                : "401".equals(res[0]) || "403".equals(res[0])
                                ? "接口需登录 HTTP " + res[0] + "（填用户名/密码）"
                                : "接口无返回流地址 (HTTP " + res[0] + ")");
                    }
                    return;
                }
                c.lastRawUrl = url;
                String streamUrl = rewriteStreamUrl(url);
                if (streamUrl == null) {
                    // RTSP behind https/domain reverse proxy: cannot pass, go HLS.
                    c.lastError = "RTSP 无法通过反代，改用 HLS: " + mask(url);
                    flipProtocol(c, "RTSP 无法通过反代/域名");
                    setStatus(c, "RTSP 过不了反代，改 HLS 重连...");
                    handler.postDelayed(new Runnable() {
                        @Override public void run() {
                            if (wallMode && active && !diagMode) connect(c);
                        }
                    }, 500);
                    return;
                }
                if (streamUrl.startsWith("rtmp://")) {
                    c.lastError = "EasyNVR 只给了 RTMP 地址，不支持: " + mask(streamUrl);
                    flipProtocol(c, "只有RTMP地址");
                    scheduleRetry(c, "只有RTMP地址，换" + c.currentProtocol);
                    return;
                }
                if (streamUrl.contains(".flv")) {
                    c.currentProtocol = "FLV";
                }
                playUrl(c, gen, streamUrl);
            }
        }).start();
    }

    private void playUrl(final Channel c, final int gen, String streamUrl) {
        c.lastUrl = streamUrl;
        c.preparedAt = 0;
        c.firstFrameAt = 0;
        c.lastSeq = -1;
        c.lastSeqAt = 0;
        c.firstPlaylistAt = 0;
        c.lastSegCount = -1;
        c.emptyPlaylists = 0;
        c.sameSegCount = 0;
        c.staleInfo = "";
        c.playerState = "打开流";
        // 1.4: route HLS through the in-app local proxy. EasyNVR answers the
        // playlist with a 302 that adds session_id, and segments 404 without
        // that session_id; old MediaPlayer builds handle the redirect /
        // relative segment resolution unreliably and can sit on the first
        // (placeholder) segments. The proxy follows redirects itself, keeps
        // the session, rewrites segments to absolute proxy URLs and always
        // serves a fresh live-edge playlist.
        if ((streamUrl.startsWith("http://") || streamUrl.startsWith("https://"))
                && streamUrl.contains(".m3u8")) {
            String proxied = hlsProxyUrl(c, streamUrl, gen);
            if (proxied != null) streamUrl = proxied;
        }
        final String playUri = streamUrl;
        final boolean isFlv = playUri.contains(".flv");
        final boolean isRtsp = playUri.toLowerCase().startsWith("rtsp://");
        runOnUiThread(new Runnable() {
            @Override
            public void run() {
                if (gen != c.generation || !wallMode) return;
                setStatus(c, c.directUrl != null ? "打开流..." : "打开流 (" + c.currentProtocol + ")...");
                if (c.flvPlayer != null) { c.flvPlayer.stop(); c.flvPlayer = null; }
            if (c.rtspPlayer != null) { c.rtspPlayer.stop(); c.rtspPlayer = null; }
                c.mediaPlayer = null;
            try { c.video.stopPlayback(); } catch (Exception ignored) {}
                if (isFlv) {
                    c.currentProtocol = "FLV";
                    c.video.setVisibility(View.GONE);
                    c.flvSurface.setVisibility(View.VISIBLE);
                    c.flvBytes = 0; c.flvVideoTags = 0;
                    c.flvAudioTags = 0; c.flvFrames = 0; c.flvCodec = "";
                    c.flvHttpStatus = -1; c.flvHeadersMs = -1;
                    c.flvFirstByteMs = -1;
                    c.playerState = "FLV拉流中";
                    Map<String, String> headers = new HashMap<String, String>();
                    if (seToken.length() > 0) {
                        headers.put("Authorization", "Bearer " + seToken);
                    }
                    if (cookie.length() > 0) headers.put("Cookie", cookie);
                    // 2.8: FlvPlayer applies this map on every redirect
                    // hop, so FLV pull carries Access headers too.
                    putCfAccessHeaders(headers);
                    c.flvPlayer = new FlvPlayer(c.flvSurface, playUri, headers,
                            ignoreCert, soundOn, decoderMode,
                            new FlvPlayer.Listener() {
                        @Override public void onFirstFrame(int w, int h) {
                            if (gen != c.generation) return;
                            c.playing = true;
                            c.preparedAt = System.currentTimeMillis();
                            c.firstFrameAt = c.preparedAt;
                            c.videoWidth = w; c.videoHeight = h;
                            c.failCount = 0;
                            c.playerState = "FLV首帧已渲染";
                            setStatus(c, "播放中 (FLV)");
                        }
                        @Override public void onError(String message) {
                            if (gen != c.generation || !wallMode) return;
                            c.playing = false;
                            c.playerState = "FLV错误";
                            c.lastError = message;
                            // 1.9: user chose FLV and the failure is
                            // source-side (timeout / no bytes / HTTP):
                            // retry FLV with a fresh play() instead of
                            // flipping to HLS, which on this server
                            // serves placeholder segments and fakes
                            // "playing". Only codec-unsupported flips.
                            boolean codecIssue = message.contains("编码不支持")
                                    || message.contains("流头不正确");
                            if ("FLV".equals(protocol) && !codecIssue
                                    && c.directUrl == null) {
                                c.currentProtocol = "FLV";
                                c.protoReason = "FLV失败(" + message
                                        + ")，用户优先FLV，重新点播重试FLV不切HLS";
                                scheduleRetry(c, waitingSourceText(c)
                                        + "，重试FLV");
                            } else {
                                flipProtocol(c, message);
                                scheduleRetry(c, "FLV失败，换" + c.currentProtocol);
                            }
                        }
                        @Override public void onStats(long bytes, long vt,
                                long at, long frames, String codec,
                                int httpStatus, long headersMs,
                                long firstByteMs) {
                            c.flvBytes = bytes; c.flvVideoTags = vt;
                            c.flvAudioTags = at; c.flvFrames = frames;
                            c.flvHttpStatus = httpStatus;
                            c.flvHeadersMs = headersMs;
                            c.flvFirstByteMs = firstByteMs;
                            if (codec != null && codec.length() > 0) {
                                c.flvCodec = codec;
                                c.codecInfo = codec;
                            }
                        }
                    });
                    c.flvPlayer.start();
                } else if (isRtsp) {
                    // 3.3: never system MediaPlayer for RTSP (Allwinner
                    // Android 7 renders ~1fps, grid skew). Built-in
                    // RTSP/RTP/MediaCodec on the FLV TextureView (3.4).
                    c.currentProtocol = "RTSP";
                    c.video.setVisibility(View.GONE);
                    c.flvSurface.setVisibility(View.VISIBLE);
                    c.playerState = "RTSP内置拉流中";
                    c.rtspPlayer = new RtspPlayer(c.flvSurface, playUri,
                            decoderMode, new RtspPlayer.Listener() {
                        @Override public void onFirstFrame(int w, int h) {
                            if (gen != c.generation) return;
                            c.playing = true;
                            c.preparedAt = System.currentTimeMillis();
                            c.firstFrameAt = c.preparedAt;
                            c.videoWidth = w; c.videoHeight = h;
                            c.failCount = 0;
                            c.playerState = "RTSP首帧已渲染";
                            setStatus(c, "播放中 (RTSP内置)");
                        }
                        @Override public void onError(String message) {
                            if (gen != c.generation || !wallMode) return;
                            c.playing = false;
                            c.playerState = "RTSP错误";
                            c.lastError = message
                                    + "（可改选FLV协议）";
                            if (c.directUrl == null
                                    && !"RTSP".equals(protocol)) {
                                flipProtocol(c, message);
                                scheduleRetry(c, "RTSP失败，换"
                                        + c.currentProtocol);
                            } else {
                                scheduleRetry(c, message + "，重试RTSP");
                            }
                        }
                        @Override public void onStats(long bytes,
                                long frames, String codec) {
                            c.flvBytes = bytes; c.flvFrames = frames;
                            if (codec != null && codec.length() > 0) {
                                c.flvCodec = codec; c.codecInfo = codec;
                            }
                        }
                    });
                    c.rtspPlayer.start();
                } else {
                    c.flvSurface.setVisibility(View.GONE);
                    c.video.setVisibility(View.VISIBLE);
                    c.video.setVideoURI(Uri.parse(playUri));
                    c.video.start();
                }
            }
        });
    }

    private void scheduleRetry(final Channel c) {
        scheduleRetry(c, null);
    }

    /**
     * Schedule a reconnect. When reason is non-null the cell status shows
     * "reason，N秒后重试" with a live countdown instead of sitting on 连接中.
     */
    private void scheduleRetry(final Channel c, final String reason) {
        if (!inPlayWindow(c)) return; // 3.2 rotation-paused
        handler.post(new Runnable() {
            @Override
            public void run() {
                if (c.retryTask != null) handler.removeCallbacks(c.retryTask);
                if (c.countdownTask != null) handler.removeCallbacks(c.countdownTask);
                long[] delays = {3000, 5000, 10000, 30000};
                long delay = delays[Math.min(c.failCount, delays.length - 1)];
                c.failCount++;
                c.retryPending = true;
                c.retryAtMs = System.currentTimeMillis() + delay;
                c.retryReason = reason;
                if (reason != null) updateRetryStatus(c);
                c.countdownTask = new Runnable() {
                    @Override
                    public void run() {
                        if (!c.retryPending || !wallMode) return;
                        if (c.retryReason != null) updateRetryStatus(c);
                        if (System.currentTimeMillis() < c.retryAtMs) {
                            handler.postDelayed(this, 1000);
                        }
                    }
                };
                if (reason != null) handler.postDelayed(c.countdownTask, 1000);
                c.retryTask = new Runnable() {
                    @Override
                    public void run() {
                        c.retryPending = false;
                        if (wallMode && active && !diagMode) connect(c);
                        else if (wallMode) scheduleRetry(c, c.retryReason);
                    }
                };
                handler.postDelayed(c.retryTask, delay);
            }
        });
    }

    private void updateRetryStatus(Channel c) {
        long remain = Math.max(0,
                (c.retryAtMs - System.currentTimeMillis() + 999) / 1000);
        c.status.setText(c.retryReason + "，" + remain + "秒后重试");
    }

    private String extractUrl(String body) {
        try {
            JSONObject root = new JSONObject(body);
            JSONObject darwin = root.optJSONObject("EasyDarwin");
            if (darwin != null) {
                JSONObject b = darwin.optJSONObject("Body");
                if (b != null) {
                    String u = b.optString("URL", "");
                    if (u.length() > 0) return u;
                }
            }
        } catch (Exception ignored) {}
        String deep = findStreamUrl(body);
        if (deep != null) return deep;
        int i = body.indexOf("\"URL\"");
        if (i >= 0) {
            int colon = body.indexOf(':', i);
            int q1 = body.indexOf('"', colon);
            int q2 = body.indexOf('"', q1 + 1);
            if (q1 >= 0 && q2 > q1) return body.substring(q1 + 1, q2).replace("\\/", "/");
        }
        return null;
    }

    /**
     * v7.7 POST /channels/{id}/play returns
     * {"address":{"hls":"/hls/ts/{id}/ts-playlist.m3u8?...","rtsp":"rtsp://host:25544/live/{id}?...",
     *  "http_flv":"/live/{id}.flv?...","rtmp":...,"ws_flv":...}}.
     * HLS/RTSP are empty unless enabled in EasyNVR stream config;
     * FLV is returned as-is so caller can show the enable-HLS hint.
     */
    private String extractPlayUrl(Channel c, String body) {
        c.rtspMissing = false;
        c.flvMissing = false;
        try {
            JSONObject root = new JSONObject(body);
            JSONObject addr = root.optJSONObject("address");
            if (addr == null) return extractUrl(body);
            String hls = addr.optString("hls", "");
            String rtsp = addr.optString("rtsp", "");
            String flv = addr.optString("http_flv", "");
            c.playHlsAddr = hls;
            c.playRtspAddr = rtsp;
            c.playFlvAddr = flv;
            if ("FLV".equals(c.currentProtocol)) {
                if (flv.length() > 0) {
                    if (c.protoReason.length() == 0
                            || c.protoReason.startsWith("用户优先")) {
                        c.protoReason = "用户选 FLV，play 返回 http_flv 地址，"
                                + "严格走 FLV（App 内置解码）";
                    }
                    return flv;
                }
                if ("FLV".equals(protocol)) {
                    c.flvMissing = true;
                    c.protoReason = "用户选 FLV，但 play 返回 address.http_flv 为空";
                    return null;
                }
                flipProtocol(c, "play 未返回 http_flv 地址");
            }
            boolean remote = isRemoteServer();
            if ("RTSP".equals(c.currentProtocol)) {
                if (rtsp.length() > 0) {
                    // Even behind a domain, try the returned RTSP first;
                    // rewriteStreamUrl decides if it can pass and the
                    // fallback to HLS is then recorded with its reason.
                    if (c.protoReason.length() == 0
                            || c.protoReason.startsWith("用户优先")) {
                        c.protoReason = "用户选 RTSP，play 返回 rtsp 地址，"
                                + "严格走 RTSP";
                    }
                    return rtsp;
                }
                if ("RTSP".equals(protocol)) {
                    // Strict: no silent HLS. Caller shows the hint.
                    c.rtspMissing = true;
                    c.protoReason = "用户选 RTSP，但 play 返回 address.rtsp "
                            + "为空，不切 HLS";
                    return null;
                }
                // RTSP was only a fallback attempt and has no address:
                // fall through to HLS below, with the reason recorded.
                if (hls.length() > 0) {
                    flipProtocol(c, "play 未返回 rtsp 地址");
                    return hls;
                }
            }
            if (hls.length() > 0) {
                if (!"HLS".equals(c.currentProtocol)) {
                    flipProtocol(c, "play 只返回 hls 地址");
                } else if (c.protoReason.length() == 0
                        || c.protoReason.startsWith("用户优先")) {
                    c.protoReason = "用户选 HLS，play 返回 hls 地址，走 HLS";
                }
                return hls;
            }
            if (rtsp.length() > 0 && !remote) {
                flipProtocol(c, "play 未返回 hls 地址");
                return rtsp;
            }
            if (flv.length() > 0) {
                flipProtocol(c, "play 只返回 http_flv 地址");
                return flv;
            }
            return addr.optString("rtmp", "");
        } catch (Exception e) {
            return extractUrl(body);
        }
    }

    /** Deep-search JSON for a playable URL (SE returns varied field names). */
    private String findStreamUrl(String body) {
        try {
            Object root = body.trim().startsWith("[")
                    ? (Object) new JSONArray(body) : new JSONObject(body);
            String v = findStringField(root, new String[]{
                    "URL", "url", "Url", "playUrl", "PlayURL", "playURL",
                    "hls", "HLS", "rtsp", "RTSP", "streamUrl", "StreamURL"});
            if (v.length() > 0 && (v.contains("://") || v.startsWith("/")
                    || v.contains(".m3u8"))) {
                return v;
            }
        } catch (Exception ignored) {}
        return null;
    }

    // ---------- Reverse-proxy aware URL handling ----------

    private URL parseBase() {
        try { return new URL(base); } catch (Exception e) { return null; }
    }

    private String prefixOf(URL u) {
        if (u == null) return "";
        String path = u.getPath();
        if (path == null) return "";
        while (path.endsWith("/")) path = path.substring(0, path.length() - 1);
        return path;
    }

    private String authorityOf(URL u) {
        String host = u.getHost();
        if (host.contains(":")) host = "[" + host + "]"; // IPv6
        return u.getPort() >= 0 ? host + ":" + u.getPort() : host;
    }

    /** Build an API URL honoring scheme/host/port/path-prefix; strips Basic Auth userinfo. */
    private String apiUrl(String pathAndQuery) {
        URL u = parseBase();
        if (u == null) return base + pathAndQuery;
        return u.getProtocol() + "://" + authorityOf(u) + prefixOf(u) + pathAndQuery;
    }

    private boolean isPrivateHost(String host) {
        if (host == null || host.length() == 0) return true;
        String h = host.toLowerCase();
        if (h.equals("localhost") || h.equals("::1")) return true;
        if (h.startsWith("127.") || h.startsWith("10.") || h.startsWith("192.168.")
                || h.startsWith("169.254.")) return true;
        if (h.startsWith("172.")) {
            String[] parts = h.split("\\.");
            if (parts.length == 4) {
                int second = parseInt(parts[1], -1);
                if (second >= 16 && second <= 31) return true;
            }
        }
        return false;
    }

    private boolean isLoopbackHost(String host) {
        if (host == null) return false;
        String h = host.toLowerCase();
        return h.equals("localhost") || h.equals("::1") || h.startsWith("127.");
    }

    /** True when the server address looks like a reverse proxy / public domain. */
    private boolean isRemoteServer() {
        URL u = parseBase();
        if (u == null) return false;
        return "https".equalsIgnoreCase(u.getProtocol()) || !isPrivateHost(u.getHost());
    }

    /**
     * Rewrite a stream URL returned by EasyNVR so it works through the
     * reverse proxy the user configured. Returns null when the stream
     * cannot pass the proxy (RTSP behind https/domain) and caller should
     * fall back to HLS.
     */
    private String rewriteStreamUrl(String url) {
        url = url.trim();
        URL server = parseBase();
        if (server == null) return url;
        String prefix = prefixOf(server);
        String userInfo = server.getUserInfo();

        // Relative URL (v7.7 HLS /hls/ts/... is served on the web port):
        // join onto server address incl. path prefix.
        if (!url.contains("://")) {
            String path = url.startsWith("/") ? url : "/" + url;
            if (prefix.length() > 0 && !path.equals(prefix)
                    && !path.startsWith(prefix + "/")) {
                path = prefix + path;
            }
            return server.getProtocol() + "://"
                    + (userInfo != null ? userInfo + "@" : "")
                    + authorityOf(server) + path;
        }

        URL stream;
        try { stream = new URL(url); } catch (Exception e) { return url; }
        String scheme = stream.getProtocol().toLowerCase();
        boolean sameHost = stream.getHost().equalsIgnoreCase(server.getHost());

        if ("rtsp".equals(scheme)) {
            // EasyNVR returns rtsp://127.0.0.1:25544/...; a loopback host
            // is never reachable from the box, so always rewrite it to
            // the server host (keeping the RTSP port), even when
            // followServer is off. Otherwise RTSP always fails on the
            // box and the app flips back to HLS.
            boolean loopback = isLoopbackHost(stream.getHost());
            if (sameHost) return url;
            if (!followServer && !loopback) return url;
            if (isRemoteServer()) return null; // cannot pass http(s) reverse proxy
            // LAN: keep rtsp scheme and its own port, only fix the host
            // (covers 127.0.0.1/localhost and stale internal IPs).
            StringBuilder sb = new StringBuilder("rtsp://");
            if (stream.getUserInfo() != null) sb.append(stream.getUserInfo()).append("@");
            String host = server.getHost();
            if (host.contains(":")) host = "[" + host + "]";
            sb.append(host);
            if (stream.getPort() >= 0) sb.append(":").append(stream.getPort());
            sb.append(stream.getFile());
            return sb.toString();
        }

        if (("http".equals(scheme) || "https".equals(scheme)) && followServer && !sameHost) {
            String path = stream.getPath();
            if (path == null || path.length() == 0) path = "/";
            if (prefix.length() > 0 && !path.equals(prefix)
                    && !path.startsWith(prefix + "/")) {
                path = prefix + path;
            }
            StringBuilder sb = new StringBuilder();
            sb.append(server.getProtocol()).append("://");
            String ui = userInfo != null ? userInfo : stream.getUserInfo();
            if (ui != null) sb.append(ui).append("@");
            sb.append(authorityOf(server)).append(path);
            if (stream.getQuery() != null) sb.append("?").append(stream.getQuery());
            return sb.toString();
        }
        return url;
    }

    private String mask(String url) {
        if (url == null) return "";
        String s = url.replaceAll("://[^/@]+@", "://***@");
        s = s.replaceAll("(?i)(token|sig|password|pwd|key|secret"
                + "|cf-access-client-id|cf-access-client-secret"
                + "|client_id|client_secret)=[^&]*", "$1=***");
        // Header-style echoes (defense in depth: the Access values are
        // never put into URLs/logs, but mask them if anything prints one).
        s = s.replaceAll("(?i)(cf-access-client-id|cf-access-client-secret)"
                + "\\s*:\\s*\\S+", "$1: ***");
        return s;
    }

    private static String trimOrEmpty(String s) {
        return s == null ? "" : s.trim();
    }

    /** 2.8: Access headers are sent only when BOTH halves are filled. */
    private boolean cfAccessConfigured() {
        return trimOrEmpty(cfAccessClientId).length() > 0
                && trimOrEmpty(cfAccessClientSecret).length() > 0;
    }

    /** Diagnostics/settings wording; never includes the values. */
    private String cfAccessStateText() {
        boolean hasId = trimOrEmpty(cfAccessClientId).length() > 0;
        boolean hasSecret = trimOrEmpty(cfAccessClientSecret).length() > 0;
        if (hasId && hasSecret) return "已配置（值不显示）";
        if (hasId || hasSecret) return "只填了一个，等于未配置（不发送）";
        return "未配置";
    }

    /**
     * 2.8: attach the Cloudflare Access service-token headers to one
     * EasyNVR-bound connection. Callers: httpGet, httpPost (login,
     * channels, play, PTZ all funnel through them) and the HLS local
     * proxy's upstream fetch (playlist + segments, every redirect hop).
     * FLV goes through putCfAccessHeaders into FlvPlayer's header map.
     * Deliberately NOT used by the APK direct-link download: that URL is
     * an arbitrary user-hosted address, not EasyNVR, and must not receive
     * the Access secret.
     */
    private void applyCfAccessHeaders(HttpURLConnection conn) {
        if (!cfAccessConfigured()) return;
        conn.setRequestProperty("CF-Access-Client-Id",
                trimOrEmpty(cfAccessClientId));
        conn.setRequestProperty("CF-Access-Client-Secret",
                trimOrEmpty(cfAccessClientSecret));
    }

    /** 2.8: same headers for FlvPlayer, which applies its map per hop. */
    private void putCfAccessHeaders(Map<String, String> headers) {
        if (!cfAccessConfigured()) return;
        headers.put("CF-Access-Client-Id", trimOrEmpty(cfAccessClientId));
        headers.put("CF-Access-Client-Secret",
                trimOrEmpty(cfAccessClientSecret));
    }

    // ---------- HTTP + auth ----------

    /** Returns {httpCode, body} or null on network failure. Handles login/401. */
    private String[] apiGet(String urlStr) {
        if (username.length() > 0 && cookie.length() == 0) login();
        String[] res = httpGet(urlStr);
        if (res != null && "401".equals(res[0]) && username.length() > 0) {
            cookie = "";
            if (login()) res = httpGet(urlStr);
        }
        return res;
    }

    private synchronized boolean login() {
        try {
            String url = apiUrl("/api/v1/login?username="
                    + URLEncoder.encode(username, "UTF-8")
                    + "&password=" + md5(password));
            String[] res = httpGet(url);
            return res != null && "200".equals(res[0]);
        } catch (Exception e) {
            return false;
        }
    }

    private String md5(String s) {
        try {
            MessageDigest md = MessageDigest.getInstance("MD5");
            byte[] digest = md.digest(s.getBytes("UTF-8"));
            StringBuilder sb = new StringBuilder();
            for (byte b : digest) sb.append(String.format("%02x", b & 0xff));
            return sb.toString();
        } catch (Exception e) {
            return s;
        }
    }

    private String[] httpGet(String urlStr) {
        HttpURLConnection conn = null;
        try {
            URL url = new URL(urlStr);
            conn = (HttpURLConnection) url.openConnection();
            conn.setConnectTimeout(6000);
            conn.setReadTimeout(6000);
            conn.setRequestMethod("GET");
            // 2.9: see TlsCompat (TLS 1.2 on 4.4 + bundled roots).
            if (conn instanceof HttpsURLConnection) {
                TlsCompat.apply((HttpsURLConnection) conn, ignoreCert);
            }
            // Basic Auth from https://user:pass@host (reverse proxy) or the URL itself.
            String userInfo = url.getUserInfo();
            if (userInfo == null) {
                URL server = parseBase();
                if (server != null && url.getHost().equalsIgnoreCase(server.getHost())) {
                    userInfo = server.getUserInfo();
                }
            }
            if (userInfo != null && userInfo.length() > 0) {
                String cred = java.net.URLDecoder.decode(userInfo, "UTF-8");
                conn.setRequestProperty("Authorization", "Basic "
                        + Base64.encodeToString(cred.getBytes("UTF-8"), Base64.NO_WRAP));
            } else if (seToken.length() > 0) {
                conn.setRequestProperty("Authorization", "Bearer " + seToken);
            }
            // Manual cookie handling: ignore path/domain scoping so login
            // cookies survive a reverse-proxy path prefix.
            if (cookie.length() > 0) conn.setRequestProperty("Cookie", cookie);
            applyCfAccessHeaders(conn); // 2.8: Cloudflare Access (if set)
            int code = conn.getResponseCode();
            java.util.List<String> setCookies = null;
            for (java.util.Map.Entry<String, java.util.List<String>> e
                    : conn.getHeaderFields().entrySet()) {
                if (e.getKey() != null && e.getKey().equalsIgnoreCase("Set-Cookie")) {
                    setCookies = e.getValue();
                    break;
                }
            }
            if (setCookies != null && setCookies.size() > 0) {
                // Merge by cookie name so a later Set-Cookie does not drop
                // the login token cookie.
                java.util.LinkedHashMap<String, String> jar =
                        new java.util.LinkedHashMap<String, String>();
                for (String pair : cookie.split(";")) {
                    String t = pair.trim();
                    int eq = t.indexOf('=');
                    if (eq > 0) jar.put(t.substring(0, eq), t);
                }
                for (String sc : setCookies) {
                    if (sc == null) continue;
                    String pair = sc.split(";")[0].trim();
                    int eq = pair.indexOf('=');
                    if (eq > 0) jar.put(pair.substring(0, eq), pair);
                }
                StringBuilder cb = new StringBuilder();
                for (String pair : jar.values()) {
                    if (cb.length() > 0) cb.append("; ");
                    cb.append(pair);
                }
                if (cb.length() > 0) cookie = cb.toString();
            }
            InputStream in = code >= 200 && code < 300
                    ? conn.getInputStream() : conn.getErrorStream();
            String body = "";
            if (in != null) {
                BufferedReader reader = new BufferedReader(new InputStreamReader(in, "UTF-8"));
                StringBuilder sb = new StringBuilder();
                String line;
                while ((line = reader.readLine()) != null) sb.append(line);
                reader.close();
                body = sb.toString();
            }
            lastHttpError = "";
            return new String[]{String.valueOf(code), body};
        } catch (Exception e) {
            lastHttpError = e.getClass().getSimpleName()
                    + (e.getMessage() != null ? ": " + e.getMessage() : "");
            return null;
        } finally {
            if (conn != null) conn.disconnect();
        }
    }

    /** POST JSON; returns {httpCode, body} or null. Bearer/Basic/cookie as in httpGet. */
    private String[] httpPost(String urlStr, String jsonBody) {
        return httpPost(urlStr, jsonBody, 6000, 10000);
    }

    private String[] httpPost(String urlStr, String jsonBody,
                              int connectMs, int readMs) {
        HttpURLConnection conn = null;
        try {
            URL url = new URL(urlStr);
            conn = (HttpURLConnection) url.openConnection();
            conn.setConnectTimeout(connectMs);
            conn.setReadTimeout(readMs);
            conn.setRequestMethod("POST");
            conn.setDoOutput(true);
            conn.setRequestProperty("Content-Type", "application/json");
            // 2.9: see TlsCompat (TLS 1.2 on 4.4 + bundled roots).
            if (conn instanceof HttpsURLConnection) {
                TlsCompat.apply((HttpsURLConnection) conn, ignoreCert);
            }
            String userInfo = url.getUserInfo();
            if (userInfo == null) {
                URL server = parseBase();
                if (server != null && url.getHost().equalsIgnoreCase(server.getHost())) {
                    userInfo = server.getUserInfo();
                }
            }
            if (userInfo != null && userInfo.length() > 0) {
                String cred = java.net.URLDecoder.decode(userInfo, "UTF-8");
                conn.setRequestProperty("Authorization", "Basic "
                        + Base64.encodeToString(cred.getBytes("UTF-8"), Base64.NO_WRAP));
            } else if (seToken.length() > 0) {
                conn.setRequestProperty("Authorization", "Bearer " + seToken);
            }
            if (cookie.length() > 0) conn.setRequestProperty("Cookie", cookie);
            applyCfAccessHeaders(conn); // 2.8: Cloudflare Access (if set)
            java.io.OutputStream out = conn.getOutputStream();
            out.write(jsonBody.getBytes("UTF-8"));
            out.close();
            int code = conn.getResponseCode();
            InputStream in = code >= 200 && code < 300
                    ? conn.getInputStream() : conn.getErrorStream();
            String body = "";
            if (in != null) {
                BufferedReader reader = new BufferedReader(new InputStreamReader(in, "UTF-8"));
                StringBuilder sb = new StringBuilder();
                String line;
                while ((line = reader.readLine()) != null) sb.append(line);
                reader.close();
                body = sb.toString();
            }
            lastHttpError = "";
            return new String[]{String.valueOf(code), body};
        } catch (Exception e) {
            lastHttpError = e.getClass().getSimpleName()
                    + (e.getMessage() != null ? ": " + e.getMessage() : "");
            return null;
        } finally {
            if (conn != null) conn.disconnect();
        }
    }

    // ---------- Periodic tasks ----------

    private final Runnable watchdog = new Runnable() {
        @Override
        public void run() {
            if (wallMode && active && !diagMode) {
                long now = System.currentTimeMillis();
                for (Channel c : channels) {
                    if (!inPlayWindow(c)) continue; // 3.2 rotation-paused
                    // 1.9: FLV cold start may need the full 30s first-byte
                    // window; do not flip to placeholder HLS at 20s.
                    long connectTimeoutMs = ("FLV".equals(c.currentProtocol)
                            && "FLV".equals(protocol)) ? 45000 : 20000;
                    if (!c.playing && !c.retryPending && c.attemptAt > 0
                            && now - c.attemptAt > connectTimeoutMs) {
                        c.lastError = "连接超时 protocol=" + c.currentProtocol;
                        if ("FLV".equals(c.currentProtocol)
                                && "FLV".equals(protocol)
                                && c.directUrl == null) {
                            if (c.online) {
                                scheduleRetry(c, waitingSourceText(c)
                                        + "，重试FLV");
                            } else {
                                setStatus(c, "等待推流...");
                                scheduleRetry(c, null);
                            }
                        } else if (c.online) {
                            flipProtocol(c, "连接超时无响应");
                            scheduleRetry(c, "连接超时（流无响应），换" + c.currentProtocol);
                        } else {
                            setStatus(c, "等待推流...");
                            scheduleRetry(c, null);
                        }
                    } else if (c.playing) {
                        // 1.7: FLV stall = no bytes for 15s.
                        // 3.9: also bytes flowing but no rendered frame
                        // for ~12s after the first frame = decoder died
                        // mid-stream; restart this channel's player
                        // instead of freezing forever. Before the first
                        // frame this never fires (connect/no-byte
                        // watchdogs own that phase).
                        if ("FLV".equals(c.currentProtocol)
                                && c.flvPlayer != null) {
                            long lastByte = c.flvPlayer.lastByteAt();
                            long lastFrame = c.flvPlayer.lastFrameAt();
                            if (c.firstFrameAt > 0 && lastFrame > 0
                                    && now - lastFrame > 12000
                                    && lastByte > 0
                                    && now - lastByte <= 8000) {
                                c.playing = false;
                                c.lastError = "FLV 字节在流但"
                                        + ((now - lastFrame) / 1000)
                                        + "秒无新帧(解码停滞)，重启播放器";
                                if ("FLV".equals(protocol)
                                        && c.directUrl == null) {
                                    scheduleRetry(c,
                                            "画面停滞无新帧，重启FLV");
                                } else {
                                    flipProtocol(c, "FLV帧停滞12秒");
                                    scheduleRetry(c, "画面停滞，换"
                                            + c.currentProtocol);
                                }
                                continue;
                            }
                            if (lastByte > 0 && now - lastByte > 15000) {
                                c.playing = false;
                                c.lastError = "FLV 15秒无数据";
                                if ("FLV".equals(protocol)
                                        && c.directUrl == null) {
                                    scheduleRetry(c, waitingSourceText(c)
                                            + "，重试FLV");
                                } else {
                                    flipProtocol(c, "FLV无数据15秒");
                                    scheduleRetry(c, "FLV无数据，换"
                                            + c.currentProtocol);
                                }
                                continue;
                            }
                        }
                        // 1.5: HLS live edge not advancing = source is sending
                        // placeholder/frozen segments or stopped. Local test:
                        // real stream advances MEDIA-SEQUENCE every ~6s once
                        // 3 segments exist; no stream = empty playlist.
                        if ("HLS".equals(c.currentProtocol)
                                && c.firstPlaylistAt > 0
                                && now - c.firstPlaylistAt > 35000
                                && c.lastSeqAt > 0
                                && now - c.lastSeqAt > 30000) {
                            // (placeholder/stale handled below)
                            c.playing = false;
                            c.staleInfo = "序号停在" + c.lastSeq + "已"
                                    + ((now - c.lastSeqAt) / 1000) + "秒";
                            c.lastError = "HLS序号不推进(" + c.staleInfo
                                    + ")，源头可能未出流/占位图"
                                    + (c.playingStatus.length() > 0
                                       ? " playing_status=" + c.playingStatus : "");
                            if (!protocol.equals(c.currentProtocol)) {
                                // HLS was a fallback and is serving
                                // placeholder/stale segments: return to
                                // the user's preferred protocol instead
                                // of re-dialling HLS forever.
                                flipProtocol(c, "HLS序号不推进(占位/停滞)");
                                setStatus(c, waitingSourceText(c) + "，回"
                                        + c.currentProtocol + "重新点播...");
                                scheduleRetry(c, waitingSourceText(c) + "，回"
                                        + c.currentProtocol);
                            } else {
                                setStatus(c, waitingSourceText(c) + "，重新点播...");
                                scheduleRetry(c, waitingSourceText(c) + "，重新点播");
                            }
                            continue;
                        }
                        if (c.firstFrameAt == 0 && c.preparedAt > 0
                                && now - c.preparedAt > 25000) {
                            c.playing = false;
                            c.lastError = "已prepared但25秒无首帧 protocol="
                                    + c.currentProtocol + " codec=" + c.codecInfo;
                            flipProtocol(c, "25秒无首帧");
                            scheduleRetry(c, "无首帧，换" + c.currentProtocol);
                            continue;
                        }
                        if (c.bufferingSince > 0 && now - c.bufferingSince > 20000) {
                            c.playing = false;
                            c.bufferingSince = 0;
                            c.lastError = "缓冲超时 protocol=" + c.currentProtocol;
                            flipProtocol(c, "缓冲超时20秒");
                            scheduleRetry(c, "缓冲超时，换" + c.currentProtocol);
                            continue;
                        }
                        if ("RTSP".equals(c.currentProtocol)
                                && c.rtspPlayer != null) {
                            long lb = c.rtspPlayer.lastByteAt();
                            long lf = c.rtspPlayer.lastFrameAt();
                            // 3.9: same frame-stall restart as FLV.
                            if (c.firstFrameAt > 0 && lf > 0
                                    && now - lf > 12000
                                    && lb > 0 && now - lb <= 8000) {
                                c.playing = false;
                                c.lastError = "RTSP 字节在流但"
                                        + ((now - lf) / 1000)
                                        + "秒无新帧(解码停滞)，重启播放器";
                                scheduleRetry(c,
                                        "画面停滞无新帧，重启RTSP");
                            } else if (lb > 0 && now - lb > 15000) {
                                c.playing = false;
                                c.lastError = "RTSP 15秒无数据";
                                scheduleRetry(c, "RTSP无数据，重试RTSP");
                            }
                            continue;
                        }
                        if ("FLV".equals(c.currentProtocol)) continue;
                        try {
                            int pos = c.video.getCurrentPosition();
                            if (pos > 0) {
                                if (pos != c.lastPosition) {
                                    c.lastPosition = pos;
                                    c.lastPositionAt = now;
                                } else if (now - c.lastPositionAt > 25000) {
                                    c.playing = false;
                                    c.lastError = "画面卡死 protocol=" + c.currentProtocol;
                                    flipProtocol(c, "画面卡死25秒");
                                    scheduleRetry(c, "画面卡住，换"
                                            + c.currentProtocol);
                                }
                            }
                        } catch (Exception ignored) {}
                    }
                }
            }
            handler.postDelayed(this, 5000);
        }
    };

    private final Runnable keepAlive = new Runnable() {
        @Override
        public void run() {
            if (wallMode && !"direct".equals(mode)) {
                final List<Channel> snapshot = new ArrayList<Channel>(channels);
                new Thread(new Runnable() {
                    @Override
                    public void run() {
                        boolean se = "se".equals(effectiveApi());
                        for (Channel c : snapshot) {
                            if (c.directUrl != null) continue;
                            if (se) {
                                if (c.channelId != null && c.channelId.length() > 0
                                        && !c.channelId.matches("\\d+")) {
                                    try {
                                        apiPostSe("/channels/"
                                                + URLEncoder.encode(c.channelId, "UTF-8")
                                                + "/play", "{\"active_second\":0}");
                                    } catch (Exception ignored) {}
                                }
                            } else {
                                apiGet(apiUrl("/api/v1/touchchannelstream?channel=" + c.channelNo
                                        + "&protocol=" + c.currentProtocol));
                            }
                        }
                    }
                }).start();
            }
            handler.postDelayed(this, 30000);
        }
    };

    private final Runnable discoveryRefresh = new Runnable() {
        @Override
        public void run() {
            if (wallMode && "auto".equals(mode) && !diagMode) discoverChannels(false);
            handler.postDelayed(this, 60000);
        }
    };

    private final Runnable labelMover = new Runnable() {
        @Override
        public void run() {
            labelShift = !labelShift;
            int pad = dp(labelShift ? 14 : 11);
            for (Channel c : channels) {
                c.nameView.setPadding(pad, dp(4), dp(11), dp(5));
                c.status.setPadding(pad, dp(4), dp(11), dp(5));
            }
            handler.postDelayed(this, 60000);
        }
    };


    private int safePosition(Channel c) {
        try { return c.video == null ? -1 : c.video.getCurrentPosition(); }
        catch (Exception e) { return -1; }
    }

    // ---------- Local HLS proxy (1.4) ----------

    private synchronized String hlsProxyUrl(Channel c, String upstream, int gen) {
        try {
            if (hlsProxyServer == null || hlsProxyServer.isClosed()) {
                hlsProxyServer = new ServerSocket(0, 50,
                        InetAddress.getByName("127.0.0.1"));
                hlsProxyPort = hlsProxyServer.getLocalPort();
                Thread t = new Thread(new Runnable() {
                    @Override public void run() { hlsProxyLoop(); }
                });
                t.setDaemon(true);
                t.start();
            }
            synchronized (hlsUpstream) { hlsUpstream.put(c.index, upstream); }
            c.upstreamHls = upstream;
            c.proxyError = "";
            return "http://127.0.0.1:" + hlsProxyPort + "/ch/" + c.index
                    + "/playlist.m3u8?gen=" + gen;
        } catch (Exception e) {
            c.proxyError = "本地代理启动失败: " + e;
            return null;
        }
    }

    private void hlsProxyLoop() {
        while (hlsProxyServer != null && !hlsProxyServer.isClosed()) {
            Socket sock = null;
            try {
                sock = hlsProxyServer.accept();
                final Socket s = sock;
                Thread t = new Thread(new Runnable() {
                    @Override public void run() { handleProxy(s); }
                });
                t.setDaemon(true);
                t.start();
            } catch (Exception e) {
                if (sock != null) try { sock.close(); } catch (Exception ignored) {}
            }
        }
    }

    private Channel channelByIndex(int idx) {
        for (Channel c : channels) if (c.index == idx) return c;
        return null;
    }

    private void handleProxy(Socket sock) {
        try {
            sock.setSoTimeout(15000);
            BufferedReader reader = new BufferedReader(
                    new InputStreamReader(sock.getInputStream(), "UTF-8"));
            String line = reader.readLine();
            if (line == null) return;
            String[] parts = line.split(" ");
            if (parts.length < 2) return;
            String path = parts[1];
            String header;
            while ((header = reader.readLine()) != null && header.length() > 0) {
                // drain request headers
            }
            OutputStream out = sock.getOutputStream();
            // /ch/{idx}/playlist.m3u8  or  /ch/{idx}/seg?u=<urlencoded upstream>
            String[] seg = path.split("/");
            int idx = -1;
            try { idx = Integer.parseInt(seg[2]); } catch (Exception ignored) {}
            Channel c = idx >= 0 ? channelByIndex(idx) : null;
            if (c == null) { writeProxyError(out, 404, "no channel"); return; }
            if (path.contains("/playlist.m3u8")) {
                servePlaylist(c, out);
            } else if (path.contains("/seg")) {
                String u = "";
                int q = path.indexOf("u=");
                if (q >= 0) {
                    u = java.net.URLDecoder.decode(path.substring(q + 2), "UTF-8");
                }
                serveSegment(c, u, out);
            } else {
                writeProxyError(out, 404, "not found");
            }
            out.flush();
        } catch (Exception ignored) {
        } finally {
            try { sock.close(); } catch (Exception ignored) {}
        }
    }

    private void writeProxyError(OutputStream out, int code, String msg) {
        try {
            byte[] body = msg.getBytes("UTF-8");
            String head = "HTTP/1.1 " + code + " Error\r\nContent-Type: text/plain\r\n"
                    + "Content-Length: " + body.length + "\r\nConnection: close\r\n\r\n";
            out.write(head.getBytes("UTF-8"));
            out.write(body);
        } catch (Exception ignored) {}
    }

    /** Fetch upstream following redirects manually; returns {finalUrl, bytes} or null. */
    private Object[] fetchUpstream(Channel c, String urlStr, boolean isPlaylist) {
        String current = urlStr;
        for (int hop = 0; hop < 6; hop++) {
            HttpURLConnection conn = null;
            try {
                URL url = new URL(current);
                conn = (HttpURLConnection) url.openConnection();
                conn.setConnectTimeout(6000);
                conn.setReadTimeout(isPlaylist ? 8000 : 15000);
                conn.setInstanceFollowRedirects(false);
                conn.setRequestProperty("User-Agent",
                        "Mozilla/5.0 (Linux; Android) CamWall");
                conn.setRequestProperty("Accept", "*/*");
                String userInfo = url.getUserInfo();
                if (userInfo != null && userInfo.length() > 0) {
                    String cred = java.net.URLDecoder.decode(userInfo, "UTF-8");
                    conn.setRequestProperty("Authorization", "Basic "
                            + Base64.encodeToString(cred.getBytes("UTF-8"),
                            Base64.NO_WRAP));
                } else if (seToken.length() > 0) {
                    conn.setRequestProperty("Authorization", "Bearer " + seToken);
                }
                if (cookie.length() > 0) conn.setRequestProperty("Cookie", cookie);
                // 2.8: HLS proxy upstream (playlist + segments); inside
                // the redirect loop, so every hop carries Access headers.
                applyCfAccessHeaders(conn);
                // 2.9: see TlsCompat (TLS 1.2 on 4.4 + bundled roots);
                // inside the redirect loop so every hop gets it.
                if (conn instanceof HttpsURLConnection) {
                    TlsCompat.apply((HttpsURLConnection) conn, ignoreCert);
                }
                int code = conn.getResponseCode();
                if (code >= 300 && code < 400) {
                    String loc = conn.getHeaderField("Location");
                    if (loc == null || loc.length() == 0) {
                        c.proxyError = "上游重定向无Location HTTP " + code;
                        return null;
                    }
                    current = new URL(url, loc).toString();
                    continue;
                }
                if (code < 200 || code >= 300) {
                    c.proxyError = "上游HTTP " + code + " " + mask(current);
                    return null;
                }
                InputStream in = conn.getInputStream();
                ByteArrayOutputStream buf = new ByteArrayOutputStream();
                byte[] tmp = new byte[16384];
                int n;
                while ((n = in.read(tmp)) > 0) buf.write(tmp, 0, n);
                in.close();
                return new Object[]{current, buf.toByteArray()};
            } catch (Exception e) {
                c.proxyError = "上游拉取失败: " + e.getClass().getSimpleName()
                        + " " + e.getMessage();
                return null;
            } finally {
                if (conn != null) conn.disconnect();
            }
        }
        c.proxyError = "上游重定向过多";
        return null;
    }

    private void servePlaylist(Channel c, OutputStream out) throws Exception {
        String upstream;
        synchronized (hlsUpstream) { upstream = hlsUpstream.get(c.index); }
        if (upstream == null) { writeProxyError(out, 404, "no upstream"); return; }
        c.playlistFetches++;
        Object[] res = fetchUpstream(c, upstream, true);
        if (res == null) { writeProxyError(out, 502, "upstream playlist failed"); return; }
        String finalUrl = (String) res[0];
        c.proxyFinalUrl = finalUrl;
        String text = new String((byte[]) res[1], "UTF-8");
        if (!text.contains("#EXTM3U")) {
            c.proxyError = "上游返回的不是m3u8: "
                    + text.substring(0, Math.min(120, text.length()));
            writeProxyError(out, 502, "not m3u8");
            return;
        }
        URL baseUrl = new URL(finalUrl);
        StringBuilder sb = new StringBuilder();
        int segCount = 0;
        String seq = "";
        for (String rawLine : text.split("\n")) {
            String line = rawLine.trim();
            if (line.length() == 0) continue;
            if (line.startsWith("#EXT-X-MEDIA-SEQUENCE")) seq = line;
            if (line.startsWith("#")) {
                sb.append(line).append("\n");
            } else {
                segCount++;
                String abs = new URL(baseUrl, line).toString();
                sb.append("http://127.0.0.1:").append(hlsProxyPort)
                  .append("/ch/").append(c.index).append("/seg?u=")
                  .append(URLEncoder.encode(abs, "UTF-8")).append("\n");
            }
        }
        c.lastPlaylistInfo = seq + " 分片数=" + segCount;
        long nowMs = System.currentTimeMillis();
        if (c.firstPlaylistAt == 0) c.firstPlaylistAt = nowMs;
        c.lastSegCount = segCount;
        if (segCount == 0) c.emptyPlaylists++;
        try {
            long seqNo = Long.parseLong(seq.substring(seq.indexOf(':') + 1).trim());
            if (seqNo != c.lastSeq) {
                c.lastSeq = seqNo;
                c.lastSeqAt = nowMs;
            }
        } catch (Exception ignored) {}
        byte[] body = sb.toString().getBytes("UTF-8");
        String head = "HTTP/1.1 200 OK\r\n"
                + "Content-Type: application/vnd.apple.mpegurl\r\n"
                + "Cache-Control: no-cache\r\n"
                + "Content-Length: " + body.length + "\r\nConnection: close\r\n\r\n";
        out.write(head.getBytes("UTF-8"));
        out.write(body);
    }

    private void serveSegment(Channel c, String upstream, OutputStream out)
            throws Exception {
        if (upstream == null || upstream.length() == 0) {
            writeProxyError(out, 404, "no segment url");
            return;
        }
        c.segmentFetches++;
        Object[] res = fetchUpstream(c, upstream, false);
        if (res == null) {
            c.segmentErrors++;
            writeProxyError(out, 502, "upstream segment failed");
            return;
        }
        byte[] body = (byte[]) res[1];
        long h = body.length * 31L;
        for (int i = 0; i < body.length; i += 4096) h = h * 31 + (body[i] & 0xff);
        if (h == c.lastSegHash) c.sameSegCount++; else c.sameSegCount = 0;
        c.lastSegHash = h;
        if (c.codecInfo.length() == 0) c.codecInfo = probeTsCodecs(body);
        String head = "HTTP/1.1 200 OK\r\nContent-Type: video/mp2t\r\n"
                + "Cache-Control: no-cache\r\n"
                + "Content-Length: " + body.length + "\r\nConnection: close\r\n\r\n";
        out.write(head.getBytes("UTF-8"));
        out.write(body);
    }

    /** Minimal MPEG-TS PMT scan: report stream types (0x1b=H.264, 0x24=H.265,
     *  0x0f=AAC, 0x90/0x91 often G.711 private). */
    private String probeTsCodecs(byte[] data) {
        try {
            java.util.Set<Integer> types = new java.util.HashSet<Integer>();
            int pmtPid = -1;
            for (int off = 0; off + 188 <= data.length; off += 188) {
                if (data[off] != 0x47) break;
                int pid = ((data[off + 1] & 0x1f) << 8) | (data[off + 2] & 0xff);
                int afc = (data[off + 3] >> 4) & 0x3;
                int pos = off + 4;
                if (afc == 2 || afc == 3) pos += 1 + (data[pos] & 0xff);
                if (pos >= off + 188) continue;
                boolean pusi = (data[off + 1] & 0x40) != 0;
                if (!pusi) continue;
                int pointer = data[pos] & 0xff;
                pos += 1 + pointer;
                if (pos + 12 > off + 188) continue;
                int tableId = data[pos] & 0xff;
                int sectionLen = ((data[pos + 1] & 0x0f) << 8) | (data[pos + 2] & 0xff);
                int sectionEnd = Math.min(pos + 3 + sectionLen - 4, off + 188);
                if (pid == 0 && tableId == 0) {
                    // PAT: find PMT pid
                    for (int i = pos + 8; i + 4 <= sectionEnd; i += 4) {
                        int prog = ((data[i] & 0xff) << 8) | (data[i + 1] & 0xff);
                        int ppid = ((data[i + 2] & 0x1f) << 8) | (data[i + 3] & 0xff);
                        if (prog != 0) pmtPid = ppid;
                    }
                } else if (pid == pmtPid && tableId == 2) {
                    int progInfoLen = ((data[pos + 10] & 0x0f) << 8)
                            | (data[pos + 11] & 0xff);
                    int i = pos + 12 + progInfoLen;
                    while (i + 5 <= sectionEnd) {
                        int type = data[i] & 0xff;
                        int esInfoLen = ((data[i + 3] & 0x0f) << 8)
                                | (data[i + 4] & 0xff);
                        types.add(type);
                        i += 5 + esInfoLen;
                    }
                    if (!types.isEmpty()) break;
                }
            }
            if (types.isEmpty()) return "TS中未解析到PMT";
            StringBuilder sb = new StringBuilder();
            for (Integer t : types) {
                if (sb.length() > 0) sb.append(" + ");
                sb.append(tsTypeName(t));
            }
            return sb.toString();
        } catch (Exception e) {
            return "编码解析失败";
        }
    }

    private String tsTypeName(int t) {
        switch (t) {
            case 0x1b: return "H.264";
            case 0x24: return "H.265(老盒子可能播不了)";
            case 0x42: return "AVS";
            case 0xd2: return "AVS2";
            case 0x0f: return "AAC";
            case 0x11: return "AAC-LATM";
            case 0x03: case 0x04: return "MP3";
            case 0x06: return "私有流(常为G.711)";
            case 0x90: case 0x91: return "私有流0x"
                    + Integer.toHexString(t) + "(常为G.711)";
            default: return "类型0x" + Integer.toHexString(t);
        }
    }

    // ---------- Diagnostics ----------

    /** Tint key diagnostic states: playing green, errors red, waiting amber. */
    private CharSequence colorizeDiag(String text) {
        SpannableString sp = new SpannableString(text);
        String[][] rules = {
                {"播放中", "#1E9E5A"}, {"在线", "#1E9E5A"},
                {"未播放", "#D98A00"}, {"离线/等待推流", "#D98A00"},
                {"Warning", "#D98A00"}, {"failed", "#E03E3E"},
                {"404", "#E03E3E"}, {"错误", "#E03E3E"},
        };
        for (String[] rule : rules) {
            int color = Color.parseColor(rule[1]);
            int idx = 0;
            while ((idx = text.indexOf(rule[0], idx)) >= 0) {
                // "最近错误: 无" is good news, not an error.
                if (!("错误".equals(rule[0])
                        && text.startsWith("错误: 无", idx))) {
                    sp.setSpan(new ForegroundColorSpan(color), idx,
                            idx + rule[0].length(),
                            Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
                }
                idx += rule[0].length();
            }
        }
        return sp;
    }

    /** 3.4: which render path a channel is on, for screenshot triage
     *  of the grid-skew issue (TextureView vs HWC overlay plane). */
    private String renderDiag(Channel c) {
        if (c.flvPlayer != null || c.rtspPlayer != null
                || "FLV".equals(c.currentProtocol)
                || "RTSP".equals(c.currentProtocol)) {
            return "TextureView(GPU合成) 视图=" + c.flvSurface.getWidth()
                    + "x" + c.flvSurface.getHeight()
                    + " 纹理可用=" + (c.flvSurface.isAvailable() ? "是" : "否");
        }
        return "VideoView(SurfaceView/HWC叠加层)";
    }

    /** 3.9: seconds since the last rendered frame (frame-stall diag). */
    private String lastFrameAgeText(Channel c) {
        long lf = 0;
        if (c.flvPlayer != null) lf = c.flvPlayer.lastFrameAt();
        else if (c.rtspPlayer != null) lf = c.rtspPlayer.lastFrameAt();
        if (lf <= 0) return "无";
        return Math.max(0, (System.currentTimeMillis() - lf) / 1000) + "秒前";
    }

    private void showDiagnostics() {
        showDiagnostics(false);
    }

    private void showDiagnostics(boolean fromSettings) {
        if (!wallMode && !fromSettings) return;
        // 3.9: same stop-on-leave as showSettings.
        if (ptzActiveDir.length() > 0) ptzStopAll();
        diagMode = true;
        diagReturnToSettings = fromSettings;
        ScrollView scroll = new ScrollView(this);
        scroll.setBackgroundColor(UI_BG);
        softwareLayer(scroll);
        LinearLayout box = new LinearLayout(this);
        softwareLayer(box);
        box.setOrientation(LinearLayout.VERTICAL);
        box.setPadding(dp(28), dp(26), dp(28), dp(28));
        scroll.addView(box);

        TextView title = new TextView(this);
        title.setText("诊断");
        title.setTextColor(UI_TEXT);
        title.setTextSize(26);
        title.setTypeface(Typeface.DEFAULT_BOLD);
        box.addView(title);

        LinearLayout buttons = new LinearLayout(this);
        buttons.setOrientation(LinearLayout.HORIZONTAL);
        Button back = styledButton(diagReturnToSettings ? "返回设置" : "返回播放", false);
        back.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                if (diagReturnToSettings) showSettings(); else backToWall();
            }
        });
        Button settings = styledButton("打开设置", false);
        settings.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) { showSettings(); }
        });
        buttons.setPadding(0, dp(12), 0, dp(4));
        buttons.addView(back);
        View bgap = new View(this);
        buttons.addView(bgap, new LinearLayout.LayoutParams(dp(10), 1));
        buttons.addView(settings);
        box.addView(buttons);

        StringBuilder sb = new StringBuilder();
        sb.append("CamWall ").append(APP_VERSION_NAME)
          .append(" (versionCode ").append(APP_VERSION_CODE).append(")")
          .append("  更新直链: ")
          .append(updateUrl.length() > 0 ? mask(updateUrl) : "未填(扫码上传更新)")
          .append("\n模式: ").append(mode)
          .append("  EasyNVR: ").append(mask(base))
          .append("  优先协议: ").append(protocol)
          .append("  鉴权: ").append(username.length() > 0 ? "已填用户名" : "未填")
          .append("\n  Cloudflare Access service token: ")
          .append(cfAccessStateText())
          .append("（以已保存设置为准，两个都填才发送请求头）")
          .append("\n  流地址跟随服务器: ").append(followServer ? "开" : "关")
          .append("  反代/域名模式: ").append(isRemoteServer() ? "是(优先HLS)" : "否")
          .append("\n  TLS: API=").append(Build.VERSION.SDK_INT)
          .append(" ").append(TlsCompat.diagProtocols(ignoreCert))
          .append(" 内置根=").append(TlsCompat.bundledRootCount()).append("个")
          .append(" 忽略证书错误=").append(ignoreCert ? "开" : "关")
          .append(TlsCompat.lastError().length() > 0
                  ? " TLS错误=" + TlsCompat.lastError() : "")
          .append("\n  声音: ").append(soundOn ? "开" : "静音")
          .append("  宫格: ").append(gridCellCount).append("格/实际通道")
          .append(channels.size()).append("路(选").append(channelCount).append(")")
          .append("\n  解码方式: ").append(decoderMode)
          .append("  同时播放上限: ")
          .append(maxPlay <= 0 ? "全部" : maxPlay + "路(轮播20秒)")
          .append("  轮播偏移: ").append(rotationOffset)
          .append("\n  接口类型设置: ").append(apiType)
          .append("  检测结果: ").append(detectedApi.length() > 0 ? detectedApi : "未检测")
                    .append("  手动通道ID: ").append(deviceId.length() > 0 ? deviceId : "未填")
          .append("\n");
        synchronized (detectLog) {
            if (detectLog.length() > 0) {
                sb.append("  接口检测过程:\n").append(detectLog.toString());
            }
        }
        sb.append("\n");
        sb.append(networkDiagText());
        sb.append("扫码页 (2.7): ").append(qrDiagText).append("\n\n");
        for (Channel c : channels) {
            sb.append(c.displayName)
              .append(" (通道").append(c.channelNo)
              .append(c.deviceId.length() > 0 ? " 设备" + c.deviceId : "")
              .append(c.channelId.length() > 0 ? " 通道ID" + c.channelId : "")
              .append(")")
              .append("\n  通道协议: ")
              .append(c.chanProtocol.length() > 0 ? c.chanProtocol : "未知")
              .append("  云台: ").append(c.ptzSupported ? "支持" : "不支持")
              .append(" ptz_type=").append(c.ptzType)
              .append(" ptz=").append(c.ptzFlag)
              .append(c.online ? " 在线" : " 离线/等待推流")
              .append(c.playing ? " 播放中" : " 未播放")
              .append("\n  协议: 用户优先=").append(protocol)
              .append(" 本次选用=")
              .append(c.directUrl != null ? "直连" : c.currentProtocol)
              .append("  重连次数: ").append(c.reconnects)
              .append("\n  协议选择原因: ")
              .append(c.protoReason.length() > 0 ? c.protoReason : "无")
              .append("\n  协议切换记录: ")
              .append(c.protoSwitchLog.length() > 0 ? c.protoSwitchLog : "无切换")
              .append("\n  play返回rtsp: ")
              .append(c.playRtspAddr.length() > 0
                      ? mask(c.playRtspAddr) : "空(未开启RTSP输出或未重启服务)")
              .append("\n  play返回hls: ")
              .append(c.playHlsAddr.length() > 0
                      ? mask(c.playHlsAddr) : "空")
              .append("\n  play返回flv: ")
              .append(c.playFlvAddr.length() > 0
                      ? mask(c.playFlvAddr) : "空")
              .append("\n  FLV: HTTP=").append(c.flvHttpStatus >= 0
                      ? String.valueOf(c.flvHttpStatus) : "未响应")
              .append(" 响应头耗时=").append(c.flvHeadersMs >= 0
                      ? c.flvHeadersMs + "ms" : "未到")
              .append(" 首字节耗时=").append(c.flvFirstByteMs >= 0
                      ? c.flvFirstByteMs + "ms"
                      : (c.flvHttpStatus >= 0 && c.attemptAt > 0
                         ? "未到(已等" + Math.max(0,
                               (System.currentTimeMillis() - c.attemptAt) / 1000)
                               + "s,服务器已响应但源头无数据)"
                         : "未到"))
              .append("\n  FLV: 拉取字节=").append(c.flvBytes)
              .append(" 视频tag=").append(c.flvVideoTags)
              .append(" 音频tag=").append(c.flvAudioTags)
              .append(" 已渲染帧=").append(c.flvFrames)
              .append(" 最后帧=").append(lastFrameAgeText(c))
              .append(" 编码=").append(c.flvCodec.length() > 0
                      ? c.flvCodec : "未知")
              .append("\n  渲染: ").append(renderDiag(c))
              .append("\n  接口请求: ").append(mask(c.lastApiUrl))
              .append("\n  原始流地址: ").append(mask(c.lastRawUrl))
              .append("\n  实际流地址: ").append(mask(c.lastUrl))
              .append("\n  最近错误: ").append(c.lastError.length() > 0 ? c.lastError : "无")
              .append("\n  接口返回: ").append(c.lastApi.length() > 0 ? c.lastApi : "无")
              .append("\n  播放器状态: ").append(c.playerState)
              .append("  分辨率: ").append(c.videoWidth).append("x").append(c.videoHeight)
              .append("  位置ms: ").append(safePosition(c))
              .append("\n  prepared: ").append(c.preparedAt > 0 ? "是" : "否")
              .append("  首帧: ").append(c.firstFrameAt > 0 ? "是" : "否")
              .append("  累计缓冲ms: ").append(c.bufferingTotalMs)
              .append("\n  HLS代理: playlist拉取").append(c.playlistFetches)
              .append(" 分片拉取").append(c.segmentFetches)
              .append(" 分片错误").append(c.segmentErrors)
              .append("\n  上游m3u8: ").append(mask(c.upstreamHls))
              .append("\n  重定向后: ").append(mask(c.proxyFinalUrl))
              .append("\n  通道状态: 按需拉流=").append(c.onDemand ? "是" : "否")
              .append(" 服务器playing=").append(c.serverPlaying ? "是" : "否")
              .append(" playing_status=")
              .append(c.playingStatus.length() > 0 ? c.playingStatus : "无")
              .append("\n  点播参数: POST /channels/{id}/play {\"active_second\":0}"
                      + " (与网页预览一致) 保活30秒")
              .append("\n  播放列表: ").append(c.lastPlaylistInfo)
              .append(" 序号=").append(c.lastSeq)
              .append(" 序号停滞秒=").append(c.lastSeqAt > 0
                      ? (System.currentTimeMillis() - c.lastSeqAt) / 1000 : -1)
              .append(" 空播放列表次数=").append(c.emptyPlaylists)
              .append(" 相同分片连续=").append(c.sameSegCount)
              .append(c.staleInfo.length() > 0 ? " 停滞:" + c.staleInfo : "")
              .append("\n  分片编码: ").append(c.codecInfo.length() > 0 ? c.codecInfo : "未知")
              .append("\n  代理错误: ").append(c.proxyError.length() > 0 ? c.proxyError : "无")
              .append("\n\n");
        }
        sb.append("云台最近操作: ")
          .append(ptzLog.length() > 0 ? ptzLog : "无")
          .append(ptzLastMs >= 0 ? " (最近请求" + ptzLastMs + "ms)" : "")
          .append("\n\n");
        sb.append("界面自检 (2.2 设置页控件尺寸):\n")
          .append(uiDiag.length() > 0 ? uiDiag
                  : "未记录（先打开一次设置页再看诊断）\n")
          .append("云台面板: ").append(ptzPanel == null ? "未创建"
                  : ptzPanel.getWidth() + "x" + ptzPanel.getHeight()
                    + " vis=" + ptzPanel.getVisibility())
          .append("\n\n");
        if (channels.isEmpty()) {
            sb.append("（当前还没有通道对象：请先在设置里点测试连接，"
                    + "再保存并开始播放，然后回这里看每通道诊断）\n");
        }
        TextView body = new TextView(this);
        body.setText(colorizeDiag(sb.toString()));
        body.setTextColor(UI_TEXT);
        body.setTextSize(14);
        body.setTypeface(Typeface.MONOSPACE);
        body.setLineSpacing(0, 1.25f);
        setRoundedBg(body, UI_CARD, 16);
        body.setPadding(dp(20), dp(18), dp(20), dp(18));
        LinearLayout.LayoutParams blp2 = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT);
        blp2.topMargin = dp(10);
        body.setLayoutParams(blp2);
        box.addView(body);

        setContentView(scroll);
        back.requestFocus();
    }

    private void backToWall() {
        diagMode = false;
        if (root != null) {
            setContentView(root);
            if (fullscreenIndex >= 0 && fullscreenIndex < channels.size()) {
                Channel c = channels.get(fullscreenIndex);
                root.removeAllViews();
                detach(c.cell);
                root.addView(c.cell, new FrameLayout.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT,
                        ViewGroup.LayoutParams.MATCH_PARENT));
                addOverlay();
            } else {
                layoutGrid();
            }
            resumeVideos();
            for (Channel c : channels) if (!c.playing) connect(c);
        } else {
            showWall();
        }
    }

    // ---------- Keys ----------

    @Override
    public boolean onKeyDown(int keyCode, KeyEvent event) {
        if (qrOverlay != null && keyCode == KeyEvent.KEYCODE_BACK) {
            closeQrPage();
            return true;
        }
        if (diagMode && keyCode == KeyEvent.KEYCODE_BACK) {
            if (diagReturnToSettings) showSettings(); else backToWall();
            return true;
        }
        if (!wallMode && !diagMode && keyCode == KeyEvent.KEYCODE_BACK) {
            // In settings: back returns to the wall if a config exists.
            if (hasConfig()) {
                showWall();
                return true;
            }
            return super.onKeyDown(keyCode, event);
        }
        if (wallMode && !diagMode) {
            if (keyCode == KeyEvent.KEYCODE_MENU) {
                showDiagnostics();
                return true;
            }
            if (keyCode == KeyEvent.KEYCODE_BACK) {
                // 3.6: BACK in fullscreen goes straight back to the grid
                // (toggleFullscreen stops PTZ and closes the panel).
                if (fullscreenIndex >= 0) {
                    toggleFullscreen(fullscreenIndex);
                } else {
                    new AlertDialog.Builder(this)
                            .setTitle("EasyNVR 监控墙")
                            .setItems(new CharSequence[]{"⚙ 设置", "诊断", "退出应用", "取消"},
                                    new DialogInterface.OnClickListener() {
                                        @Override
                                        public void onClick(DialogInterface d, int which) {
                                            if (which == 0) showSettings();
                                            else if (which == 1) showDiagnostics(false);
                                            else if (which == 2) finish();
                                        }
                                    })
                            .show();
                }
                return true;
            }
            if (keyCode == KeyEvent.KEYCODE_DPAD_CENTER
                    || keyCode == KeyEvent.KEYCODE_ENTER
                    || keyCode == KeyEvent.KEYCODE_NUMPAD_ENTER) {
                // 3.9: holding OK must not repeatedly toggle the PTZ
                // panel / fullscreen via key repeats.
                if (event.getRepeatCount() > 0) return true;
                View focused = getCurrentFocus();
                if (focused == settingsButton || focused == diagButton
                        || focused == ptzButton || focused == muteButton
                        || focused == navWallButton || focused == navQrButton) {
                    return super.onKeyDown(keyCode, event);
                }
                // 3.6: OK in fullscreen toggles the PTZ panel; OK in the
                // grid enlarges the focused cell. BACK returns to grid.
                if (fullscreenIndex >= 0) {
                    togglePtzMode();
                    return true;
                }
                for (Channel c : channels) {
                    if (focused == c.cell || focused == c.video) {
                        toggleFullscreen(c.index);
                        return true;
                    }
                }
            }
        }
        return super.onKeyDown(keyCode, event);
    }
}
