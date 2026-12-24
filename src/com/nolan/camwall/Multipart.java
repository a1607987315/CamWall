package com.nolan.camwall;

import java.io.BufferedInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.io.PushbackInputStream;
import java.util.Locale;

/**
 * Minimal streaming multipart/form-data extractor (2.5 APK upload).
 *
 * Pure Java, no Android imports, so it can be unit-tested on a desktop JVM.
 * Streams the part named "apk" (or the first part carrying a filename) to
 * the given OutputStream without holding the whole upload in memory, and
 * enforces a hard size cap. Other parts are drained and ignored.
 */
public final class Multipart {

    public interface Progress {
        void onProgress(long bytesWritten);
    }

    public static class Result {
        public String filename = "";
        public long bytes = 0;
    }

    private Multipart() {}

    /** Boundary from a Content-Type header value, or "" if absent. */
    public static String boundaryOf(String contentType) {
        if (contentType == null) return "";
        String low = contentType.toLowerCase(Locale.US);
        int i = low.indexOf("boundary=");
        if (i < 0) return "";
        String b = contentType.substring(i + "boundary=".length()).trim();
        int semi = b.indexOf(';');
        if (semi >= 0) b = b.substring(0, semi).trim();
        if (b.length() >= 2 && b.startsWith("\"") && b.endsWith("\"")) {
            b = b.substring(1, b.length() - 1);
        }
        return b;
    }

    /**
     * Extract the apk file part. contentLength may be -1 (unknown); the
     * stream is read exactly to the closing boundary or EOF.
     *
     * @throws IOException on malformed input, missing file part, or when
     *                     the file exceeds maxBytes.
     */
    public static Result extractApk(InputStream rawIn, String boundary,
                                    OutputStream out, long maxBytes,
                                    Progress progress) throws IOException {
        if (boundary == null || boundary.length() == 0) {
            throw new IOException("上传格式不对（没有 multipart boundary）");
        }
        PushbackInputStream in = new PushbackInputStream(
                rawIn instanceof BufferedInputStream
                        ? rawIn : new BufferedInputStream(rawIn, 16384),
                65536);
        byte[] dashBoundary = ("--" + boundary).getBytes("UTF-8");
        byte[] crlfDashBoundary = ("\r\n--" + boundary).getBytes("UTF-8");

        // Preamble: skip until the first --boundary line.
        if (!skipToBoundary(in, dashBoundary)) {
            throw new IOException("上传内容不完整（没找到起始分隔符）");
        }
        Result result = null;
        while (true) {
            int b1 = in.read();
            int b2 = in.read();
            if (b1 == '-' && b2 == '-') break;          // closing boundary
            if (b1 == '\r' && b2 == '\n') {
                // part headers follow
            } else if (b1 == '\n') {
                // tolerate bare LF; b2 is the first header byte.
                if (b2 >= 0) in.unread(b2);
            } else {
                throw new IOException("上传格式不对（分隔符后内容异常）");
            }
            String headers = readPartHeaders(in);
            String disposition = headerValue(headers, "content-disposition");
            String name = dispositionParam(disposition, "name");
            String filename = dispositionParam(disposition, "filename");
            boolean isFile = filename != null && filename.length() > 0;
            boolean want = result == null && isFile
                    && ("apk".equals(name) || name == null || name.length() == 0);
            long written = copyUntilBoundary(in, crlfDashBoundary,
                    want ? out : null, want ? maxBytes : Long.MAX_VALUE,
                    want ? progress : null);
            if (want) {
                result = new Result();
                result.filename = filename;
                result.bytes = written;
                out.flush();
            }
        }
        if (result == null) {
            throw new IOException("没收到 APK 文件（请在手机页选择 CamWall.apk 再点上传）");
        }
        if (result.bytes == 0) {
            throw new IOException("收到的 APK 是空文件");
        }
        return result;
    }

    /** Skip preamble lines until a line that is exactly --boundary. */
    private static boolean skipToBoundary(InputStream in, byte[] dashBoundary)
            throws IOException {
        // Read byte-by-byte matching the boundary at a line start. The
        // preamble is tiny in practice; cap the scan to avoid abuse.
        long scanned = 0;
        int matched = 0;
        boolean lineStart = true;
        int c;
        while ((c = in.read()) != -1) {
            if (++scanned > 65536) return false;
            if (lineStart || matched > 0) {
                if (matched < dashBoundary.length
                        && c == (dashBoundary[matched] & 0xFF)) {
                    matched++;
                    if (matched == dashBoundary.length) return true;
                    lineStart = false;
                    continue;
                }
                matched = 0;
            }
            lineStart = (c == '\n');
            if (lineStart && dashBoundary.length > 0
                    && dashBoundary[0] == '\r') {
                // not applicable; boundaries never start with CR
            }
        }
        return false;
    }

    private static String readPartHeaders(InputStream in) throws IOException {
        ByteArrayOutputStream head = new ByteArrayOutputStream();
        int matched = 0;
        int c;
        while ((c = in.read()) != -1 && head.size() < 16384) {
            head.write(c);
            if ((matched == 0 || matched == 2) && c == '\r') matched++;
            else if ((matched == 1 || matched == 3) && c == '\n') {
                matched++;
                if (matched == 4) break;
            } else if (matched == 0 && c == '\n' && head.size() >= 2) {
                // bare-LF header block ending with an empty line
                byte[] a = head.toByteArray();
                if (a[a.length - 2] == '\n') break;
                matched = 0;
            } else matched = 0;
        }
        return new String(head.toByteArray(), "UTF-8");
    }

    private static String headerValue(String headers, String name) {
        for (String line : headers.split("\r\n|\n")) {
            int colon = line.indexOf(':');
            if (colon > 0 && line.substring(0, colon).trim()
                    .equalsIgnoreCase(name)) {
                return line.substring(colon + 1).trim();
            }
        }
        return "";
    }

    private static String dispositionParam(String disposition, String key) {
        if (disposition == null) return null;
        String low = disposition.toLowerCase(Locale.US);
        int i = low.indexOf(key + "=");
        if (i < 0) return null;
        String rest = disposition.substring(i + key.length() + 1).trim();
        if (rest.startsWith("\"")) {
            int end = rest.indexOf('"', 1);
            return end > 0 ? rest.substring(1, end) : rest.substring(1);
        }
        int semi = rest.indexOf(';');
        return (semi >= 0 ? rest.substring(0, semi) : rest).trim();
    }

    /**
     * Copy bytes until CRLF--boundary (consumed, not written). Chunked
     * search with a carry tail of delim.length-1 bytes, so binary content
     * containing partial boundary prefixes is preserved exactly. Bytes
     * after the delimiter are pushed back for the next part.
     * Returns bytes written (or drained when out == null).
     */
    private static long copyUntilBoundary(PushbackInputStream in, byte[] delim,
                                          OutputStream out, long maxBytes,
                                          Progress progress) throws IOException {
        byte[] buf = new byte[16384];
        byte[] carry = new byte[0];
        long written = 0;
        long lastProgress = 0;
        int n;
        while ((n = in.read(buf)) != -1) {
            byte[] chunk = new byte[carry.length + n];
            System.arraycopy(carry, 0, chunk, 0, carry.length);
            System.arraycopy(buf, 0, chunk, carry.length, n);
            int idx = indexOf(chunk, delim);
            if (idx >= 0) {
                if (idx > 0) {
                    if (out != null) out.write(chunk, 0, idx);
                    written += idx;
                    if (out != null && written > maxBytes) {
                        throw new IOException("APK 太大（超过 "
                                + (maxBytes / 1024 / 1024) + "MB 上限）");
                    }
                }
                int rest = chunk.length - (idx + delim.length);
                if (rest > 0) in.unread(chunk, idx + delim.length, rest);
                if (progress != null) progress.onProgress(written);
                return written;
            }
            int keep = Math.min(delim.length - 1, chunk.length);
            int flush = chunk.length - keep;
            if (flush > 0) {
                if (out != null) out.write(chunk, 0, flush);
                written += flush;
                if (out != null && written > maxBytes) {
                    throw new IOException("APK 太大（超过 "
                            + (maxBytes / 1024 / 1024) + "MB 上限）");
                }
            }
            carry = new byte[keep];
            System.arraycopy(chunk, flush, carry, 0, keep);
            if (progress != null && written - lastProgress >= 65536) {
                lastProgress = written;
                progress.onProgress(written);
            }
        }
        throw new IOException("上传中断（没收到完整文件，手机可能断网或关了页面）");
    }

    private static int indexOf(byte[] hay, byte[] needle) {
        outer:
        for (int i = 0; i + needle.length <= hay.length; i++) {
            if (hay[i] != needle[0]) continue;
            for (int j = 1; j < needle.length; j++) {
                if (hay[i + j] != needle[j]) continue outer;
            }
            return i;
        }
        return -1;
    }
}
