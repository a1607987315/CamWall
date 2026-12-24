package com.nolan.camwall;

import java.io.BufferedOutputStream;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.security.MessageDigest;
import java.util.Locale;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import javax.net.ssl.HttpsURLConnection;

/**
 * 3.10: online update via GitHub Releases update.json, same protocol as
 * NetTool: {"versionCode":31,"versionName":"3.10","apkUrl":"https://...",
 * "sha256":"<64 hex>"} at
 * https://github.com/a1607987315/CamWall/releases/latest/download/update.json
 *
 * Pure Java + TlsCompat only (no Android APIs), so it compiles and runs
 * in the offline desktop tests (test/UpdaterTest.java) and on API 19.
 * API-19 notes: getContentLength() (int), not getContentLengthLong()
 * (API 24); no java.util.function; no AndroidX.
 *
 * TLS: every https hop gets TlsCompat in VERIFYING mode (ignoreCert is
 * never honoured here -- that switch is for a self-signed EasyNVR on the
 * LAN, and the update channel must stay authenticated even if it is on).
 * Redirects are followed manually, like the 2.5 direct-link download,
 * because GitHub answers releases/download with a 302 to a signed asset
 * host and HttpURLConnection's built-in redirect handling does not
 * reliably carry our custom SSLSocketFactory (TLS 1.2 + bundled roots
 * on Android 4.4) to the next hop.
 */
final class Updater {

    static final String UPDATE_URL =
            "https://github.com/a1607987315/CamWall/releases/latest/download/update.json";

    /** Same cap as the QR-upload / direct-link paths in MainActivity. */
    static final long MAX_APK_BYTES = 50L * 1024 * 1024;
    private static final int MAX_JSON_BYTES = 64 * 1024;
    private static final int MAX_REDIRECTS = 5;

    private Updater() {}

    static final class Info {
        int versionCode;
        String versionName = "";
        String apkUrl = "";
        String sha256 = "";
        String changelog = "";
    }

    interface Progress {
        /** pct is -1 when the server sent no Content-Length. */
        void onProgress(int pct, long done, long total);
    }

    interface Cancel {
        boolean cancelled();
    }

    /** Thrown when the user cancels a download; message is user-facing. */
    static final class Cancelled extends IOException {
        Cancelled() { super("已取消下载"); }
    }

    /** Parse update.json fields: versionCode, versionName, apkUrl, sha256. */
    static Info parse(String json) throws IOException {
        if (json == null || json.trim().length() == 0) {
            throw new IOException("update.json 为空");
        }
        Info i = new Info();
        Matcher m = Pattern.compile("\"versionCode\"\\s*:\\s*(\\d+)")
                .matcher(json);
        if (!m.find()) throw new IOException("update.json 缺 versionCode");
        try {
            i.versionCode = Integer.parseInt(m.group(1));
        } catch (NumberFormatException e) {
            throw new IOException("update.json 的 versionCode 不对");
        }
        if (i.versionCode <= 0) {
            throw new IOException("update.json 的 versionCode 不对");
        }
        i.versionName = strField(json, "versionName");
        i.apkUrl = strField(json, "apkUrl");
        i.sha256 = strField(json, "sha256").toLowerCase(Locale.US);
        String cl = optStrField(json, "changelog");
        i.changelog = cl == null ? "" : cl.trim();
        if (!i.apkUrl.startsWith("https://")) {
            throw new IOException("update.json 的 apkUrl 不是 https，已拒绝");
        }
        if (!i.sha256.matches("[0-9a-f]{64}")) {
            throw new IOException("update.json 的 sha256 格式不对，已拒绝");
        }
        return i;
    }

private static String strField(String json, String key)
            throws IOException {
        String v = optStrField(json, key);
        if (v == null) throw new IOException("update.json 缺 " + key);
        return v;
    }

    /** Optional string field; null when absent. Handles JSON escapes. */
    private static String optStrField(String json, String key)
            throws IOException {
        Matcher m = Pattern.compile(
                "\"" + key + "\"\\s*:\\s*\"").matcher(json);
        if (!m.find()) return null;
        StringBuilder sb = new StringBuilder();
        int i = m.end();
        while (i < json.length()) {
            char c = json.charAt(i++);
            if (c == '"') return sb.toString();
            if (c == '\\' && i < json.length()) {
                char e = json.charAt(i++);
                switch (e) {
                    case 'n': sb.append('\n'); break;
                    case 't': sb.append('\t'); break;
                    case 'r': sb.append('\r'); break;
                    case 'b': sb.append('\b'); break;
                    case 'f': sb.append('\f'); break;
                    case 'u':
                        if (i + 4 <= json.length()) {
                            try {
                                sb.append((char) Integer.parseInt(
                                        json.substring(i, i + 4), 16));
                            } catch (NumberFormatException ex) {
                                throw new IOException("update.json 的 " + key + " 转义不对");
                            }
                            i += 4;
                        }
                        break;
                    default: sb.append(e); break;
                }
            } else {
                sb.append(c);
            }
        }
        throw new IOException("update.json 的 " + key + " 没结束");
    }

    static boolean isNewer(Info i, int curVersionCode) {
        return i != null && i.versionCode > curVersionCode;
    }

    /** GET update.json (following GitHub's redirect) and parse it. */
    static Info fetch(String url) throws IOException {
        HttpURLConnection conn = openFollowing(url);
        try {
            int code = conn.getResponseCode();
            if (code == 404) {
                throw new IOException("GitHub 上还没有发布版（HTTP 404）："
                        + "仓库和 Release 建好、Actions 跑完后再试");
            }
            if (code != 200) {
                throw new IOException("检查更新失败，服务器返回 HTTP " + code);
            }
            InputStream in = conn.getInputStream();
            try {
                ByteArrayOutputStream out = new ByteArrayOutputStream();
                byte[] buf = new byte[4096];
                int n;
                while ((n = in.read(buf)) != -1) {
                    out.write(buf, 0, n);
                    if (out.size() > MAX_JSON_BYTES) {
                        throw new IOException("update.json 太大，已拒绝");
                    }
                }
                return parse(new String(out.toByteArray(), "UTF-8"));
            } finally {
                try { in.close(); } catch (IOException ignored) {}
            }
        } finally {
            conn.disconnect();
        }
    }

    /**
     * Download the APK to dest, streaming sha256 as it lands; returns the
     * hex digest for the caller to compare with Info.sha256. Progress is
     * reported at most every ~300ms (and once at 100%).
     */
    static String download(String url, File dest, Progress prog,
                           Cancel cancel) throws IOException {
        HttpURLConnection conn = openFollowing(url);
        try {
            int code = conn.getResponseCode();
            if (code != 200) {
                throw new IOException("下载更新包失败，服务器返回 HTTP " + code);
            }
            long total = conn.getContentLength(); // int; -1 if unknown
            if (total > MAX_APK_BYTES) {
                throw new IOException("更新包太大（上限 50MB），已拒绝");
            }
            MessageDigest md;
            try {
                md = MessageDigest.getInstance("SHA-256");
            } catch (Exception e) {
                throw new IOException("本机不支持 SHA-256：" + e);
            }
            InputStream in = conn.getInputStream();
            BufferedOutputStream out = new BufferedOutputStream(
                    new FileOutputStream(dest), 65536);
            long done = 0;
            long lastUi = 0;
            try {
                byte[] buf = new byte[16384];
                int n;
                while ((n = in.read(buf)) != -1) {
                    if (cancel != null && cancel.cancelled()) {
                        throw new Cancelled();
                    }
                    out.write(buf, 0, n);
                    md.update(buf, 0, n);
                    done += n;
                    if (done > MAX_APK_BYTES) {
                        throw new IOException("更新包超过 50MB 上限，已停止");
                    }
                    long now = System.currentTimeMillis();
                    if (prog != null && now - lastUi >= 300) {
                        lastUi = now;
                        prog.onProgress(pct(done, total), done, total);
                    }
                }
            } finally {
                try { out.close(); } catch (IOException ignored) {}
                try { in.close(); } catch (IOException ignored) {}
            }
            if (total > 0 && done != total) {
                throw new IOException("下载不完整（应 " + total
                        + " 字节，实际 " + done + " 字节），请重试");
            }
            if (prog != null) {
                prog.onProgress(100, done, total > 0 ? total : done);
            }
            return hex(md.digest());
        } finally {
            conn.disconnect();
        }
    }

    private static int pct(long done, long total) {
        if (total <= 0) return -1;
        long p = done * 100 / total;
        return p > 100 ? 100 : (int) p;
    }

    /**
     * Open a connection, manually following redirects so TlsCompat is
     * re-applied (verifying mode) on every https hop. The returned
     * connection has its response code not yet read by us beyond the
     * redirect checks; the caller reads the body and disconnects.
     */
    private static HttpURLConnection openFollowing(String urlStr)
            throws IOException {
        String current = urlStr;
        for (int hop = 0; hop <= MAX_REDIRECTS; hop++) {
            URL url = new URL(current);
            HttpURLConnection conn =
                    (HttpURLConnection) url.openConnection();
            conn.setConnectTimeout(15000);
            conn.setReadTimeout(60000);
            conn.setInstanceFollowRedirects(false);
            conn.setRequestProperty("User-Agent", "CamWall-Android");
            conn.setRequestProperty("Accept", "application/json, */*");
            if (conn instanceof HttpsURLConnection) {
                // Verifying mode always: see class comment.
                TlsCompat.apply((HttpsURLConnection) conn, false);
            }
            int code = conn.getResponseCode();
            if (code == 301 || code == 302 || code == 303
                    || code == 307 || code == 308) {
                String loc = conn.getHeaderField("Location");
                conn.disconnect();
                if (loc == null || loc.length() == 0) {
                    throw new IOException("服务器重定向但没给新地址（HTTP "
                            + code + "）");
                }
                current = new URL(url, loc).toString();
                continue;
            }
            return conn;
        }
        throw new IOException("重定向次数太多，检查更新地址是否正确");
    }

    static String hex(byte[] b) {
        StringBuilder sb = new StringBuilder(b.length * 2);
        for (byte x : b) {
            sb.append(String.format(Locale.US, "%02x", x & 0xff));
        }
        return sb.toString();
    }

    static String sha256Hex(byte[] data) {
        try {
            return hex(MessageDigest.getInstance("SHA-256").digest(data));
        } catch (Exception e) {
            return "";
        }
    }
}
