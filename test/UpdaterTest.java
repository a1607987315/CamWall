package com.nolan.camwall;

import java.io.ByteArrayInputStream;
import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.net.URLConnection;
import java.net.URLStreamHandler;
import java.net.URLStreamHandlerFactory;
import java.util.HashMap;
import java.util.Map;
import java.nio.file.Files;
import java.util.Arrays;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Offline tests for Updater + TlsCompat bundled roots. Desktop only
 * (fake URL handler, java.nio.file); never compiled into the APK
 * (build.sh only compiles src/). Run:
 *   javac -d /tmp/cwtest src/com/nolan/camwall/Updater.java \
 *       src/com/nolan/camwall/TlsCompat.java test/UpdaterTest.java
 *   java -cp /tmp/cwtest com.nolan.camwall.UpdaterTest
 */
public class UpdaterTest {
    private static int passed = 0;

    private static void check(boolean cond, String name) {
        if (!cond) throw new AssertionError("FAIL: " + name);
        passed++;
        System.out.println("ok - " + name);
    }

    private static void expectReject(String json, String name) {
        try {
            Updater.parse(json);
            throw new AssertionError("FAIL (accepted): " + name);
        } catch (IOException e) {
            passed++;
            System.out.println("ok - reject " + name + " (" + e.getMessage() + ")");
        }
    }

    public static void main(String[] args) throws Exception {
        String sha = "0123456789abcdef0123456789abcdef"
                + "0123456789abcdef0123456789abcdef";
        String good = "{\"versionCode\": 31, \"versionName\": \"3.10\", "
                + "\"apkUrl\": \"https://github.com/a1607987315/CamWall/"
                + "releases/latest/download/CamWall.apk\", \"sha256\": \""
                + sha.toUpperCase() + "\"}";
        Updater.Info info = Updater.parse(good);
        check(info.versionCode == 31, "parse versionCode");
        check("3.10".equals(info.versionName), "parse versionName");
        check(info.apkUrl.startsWith("https://github.com/a1607987315/CamWall/"),
                "parse apkUrl");
        check(sha.equals(info.sha256), "sha256 normalised to lowercase");
        check(Updater.isNewer(info, 30), "31 newer than 30");
        check(!Updater.isNewer(info, 31), "31 not newer than 31");
        check(!Updater.isNewer(info, 32), "31 not newer than 32");
        check(!Updater.isNewer(null, 30), "null not newer");

        expectReject(null, "null json");
        expectReject("", "empty json");
        expectReject("{\"versionName\":\"3.10\"}", "missing fields");
        expectReject(good.replace("31", "0"), "versionCode 0");
        expectReject(good.replace("https://", "http://"), "http apkUrl");
        expectReject(good.replace(sha.toUpperCase(), "abcd"), "short sha256");
        expectReject(good.replace(sha.toUpperCase(),
                sha.replace('a', 'g')), "non-hex sha256");

        // Known SHA-256 vector for "abc".
        check("ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad"
                .equals(Updater.sha256Hex("abc".getBytes("UTF-8"))),
                "sha256Hex known vector");

        // Bundled roots all parse (5 original + 4 added in 3.10).
        check(TlsCompat.bundledRootCount() == 9,
                "bundled roots parse: " + TlsCompat.bundledRootCount());
        check(TlsCompat.factory(false) != null, "verifying factory builds");

        // Fake HTTP layer (no sockets: build sandboxes may block direct
        // TCP, and this must stay a true offline test). Mimics GitHub:
        // 302 from the download URL to a signed asset host path.
        final byte[] apkBytes = new byte[200000];
        for (int i = 0; i < apkBytes.length; i++) apkBytes[i] = (byte) (i % 251);
        final String apkSha = Updater.sha256Hex(apkBytes);
        final String json = "{\"versionCode\":32,\"versionName\":\"3.11\","
                + "\"apkUrl\":\"https://example.invalid/CamWall.apk\","
                + "\"sha256\":\"" + apkSha + "\"}";
        FakeHttp.install();
        FakeHttp.put("https://example.invalid/update.json",
                FakeHttp.redirect("https://assets.example.invalid/update.json"));
        FakeHttp.put("https://assets.example.invalid/update.json",
                FakeHttp.ok(json.getBytes("UTF-8")));
        FakeHttp.put("https://example.invalid/CamWall.apk",
                FakeHttp.redirect("/assets/CamWall.apk"));
        FakeHttp.put("https://example.invalid/assets/CamWall.apk",
                FakeHttp.ok(apkBytes));
        FakeHttp.put("https://example.invalid/missing",
                FakeHttp.status(404));

        Updater.Info fetched =
                Updater.fetch("https://example.invalid/update.json");
        check(fetched.versionCode == 32 && apkSha.equals(fetched.sha256),
                "fetch follows redirect and parses");

        try {
            Updater.fetch("https://example.invalid/missing");
            throw new AssertionError("FAIL: 404 accepted");
        } catch (IOException e) {
            check(e.getMessage().contains("404"), "fetch 404 friendly error");
        }

        File dest = File.createTempFile("camwall-test", ".apk");
        final AtomicInteger lastPct = new AtomicInteger(-2);
        String gotSha = Updater.download(
                "https://example.invalid/CamWall.apk", dest,
                new Updater.Progress() {
                    public void onProgress(int pct, long done, long total) {
                        lastPct.set(pct);
                    }
                }, null);
        check(apkSha.equals(gotSha), "download sha256 matches");
        check(Arrays.equals(apkBytes, Files.readAllBytes(dest.toPath())),
                "download bytes identical");
        check(lastPct.get() == 100, "progress reaches 100%");

        final AtomicBoolean cancel = new AtomicBoolean(true);
        try {
            Updater.download("https://example.invalid/CamWall.apk", dest,
                    null, new Updater.Cancel() {
                        public boolean cancelled() { return cancel.get(); }
                    });
            throw new AssertionError("FAIL: cancel ignored");
        } catch (Updater.Cancelled e) {
            check(true, "download honours cancel");
        }
        dest.delete();
        System.out.println("ALL " + passed + " TESTS PASSED");
    }

    /** In-memory HttpURLConnection so redirect/progress/cancel logic is
     *  tested with no sockets at all. */
    static final class FakeHttp {
        static final Map<String, Response> ROUTES =
                new HashMap<String, Response>();

        static final class Response {
            final int code;
            final String location;
            final byte[] body;
            Response(int code, String location, byte[] body) {
                this.code = code;
                this.location = location;
                this.body = body;
            }
        }

        static Response ok(byte[] body) { return new Response(200, null, body); }
        static Response status(int code) { return new Response(code, null, new byte[0]); }
        static Response redirect(String loc) { return new Response(302, loc, new byte[0]); }
        static void put(String url, Response r) { ROUTES.put(url, r); }

        static void install() {
            URL.setURLStreamHandlerFactory(new URLStreamHandlerFactory() {
                public URLStreamHandler createURLStreamHandler(String proto) {
                    if (!"https".equals(proto) && !"http".equals(proto)) {
                        return null;
                    }
                    return new URLStreamHandler() {
                        protected URLConnection openConnection(URL u) {
                            return new FakeConn(u);
                        }
                    };
                }
            });
        }

        static final class FakeConn extends HttpURLConnection {
            private final Response resp;
            FakeConn(URL u) {
                super(u);
                Response r = ROUTES.get(u.toString());
                resp = r != null ? r : status(404);
            }
            public void connect() {}
            public void disconnect() {}
            public boolean usingProxy() { return false; }
            public int getResponseCode() { return resp.code; }
            public String getHeaderField(String name) {
                return "Location".equalsIgnoreCase(name) ? resp.location : null;
            }
            public int getContentLength() { return resp.body.length; }
            public InputStream getInputStream() {
                return new ByteArrayInputStream(resp.body);
            }
        }
    }
}
