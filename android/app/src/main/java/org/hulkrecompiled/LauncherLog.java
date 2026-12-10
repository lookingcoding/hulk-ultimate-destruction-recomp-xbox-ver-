package org.hulkrecompiled;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.List;
import java.util.Locale;
import java.util.TimeZone;
import java.util.regex.Pattern;

/**
 * Bounded, plain-text, failure-safe diagnostic logger for the Android launcher.
 *
 * <p>Sanitizes external URIs, email addresses, and user-specific storage prefixes before writing,
 * flushes each line immediately so logs survive crashes/failures, and caps total file size.</p>
 */
final class LauncherLog {
    static final int DEFAULT_MAX_BYTES = 256 * 1024;
    private static final int MAX_OUTPUT_CHARS = 4000;

    private static final Pattern URI_PATTERN =
            Pattern.compile("(?:content|file)://[^\\s\"'<>]+", Pattern.CASE_INSENSITIVE);
    private static final Pattern EMAIL_PATTERN =
            Pattern.compile("[A-Za-z0-9._%+-]+@[A-Za-z0-9.-]+\\.[A-Za-z]{2,}");
    private static final Pattern EXT_APP_PATH =
            Pattern.compile("/storage/emulated/\\d+/Android/data/[^/\\s]+/files");
    private static final Pattern EXT_STORAGE_PATH =
            Pattern.compile("/storage/emulated/\\d+");
    private static final Pattern DATA_USER_APP_PATH =
            Pattern.compile("/data/user/\\d+/[^/\\s]+");
    private static final Pattern DATA_DATA_APP_PATH =
            Pattern.compile("/data/data/[^/\\s]+");
    private static final Pattern APP_LIB_PATH =
            Pattern.compile("/data/app/[^\\s]*/lib/arm64");
    private static final Pattern ASSETS_DISC_PATH =
            Pattern.compile("assets/[^\\s\"'<>:/\\\\]+\\.(?:xiso|iso)", Pattern.CASE_INSENSITIVE);

    private final File logFile;
    private final int maxBytes;

    LauncherLog(File logFile) {
        this(logFile, DEFAULT_MAX_BYTES);
    }

    LauncherLog(File logFile, int maxBytes) {
        this.logFile = logFile;
        this.maxBytes = Math.max(4096, maxBytes);
    }

    File file() {
        return logFile;
    }

    boolean hasLog() {
        return logFile != null && logFile.isFile() && logFile.length() > 0;
    }

    synchronized void startSession(String headerSummary) {
        log("session", "=== Hulk Recompiled Android Launcher ===");
        if (headerSummary != null && !headerSummary.isEmpty()) {
            log("env", headerSummary);
        }
    }

    synchronized void log(String stage, String message) {
        if (logFile == null) return;
        String line = "[" + utcNow() + "] [" + sanitize(stage) + "] " + sanitize(message) + "\n";
        appendBounded(line.getBytes(StandardCharsets.UTF_8));
    }

    synchronized void logCommand(String stage, List<String> cmd) {
        if (cmd == null || cmd.isEmpty()) return;
        StringBuilder sb = new StringBuilder("cmd:");
        for (String arg : cmd) {
            sb.append(' ').append(sanitize(arg));
        }
        log(stage, sb.toString());
    }

    synchronized void logToolFailure(String stage, String toolName, int exitCode, String outputTail) {
        log(stage, toolName + " exited with code " + exitCode);
        if (outputTail != null && !outputTail.trim().isEmpty()) {
            String trimmed = outputTail.trim();
            if (trimmed.length() > MAX_OUTPUT_CHARS) {
                trimmed = "...(truncated)...\n" + trimmed.substring(trimmed.length() - MAX_OUTPUT_CHARS);
            }
            for (String l : trimmed.split("\\r?\\n")) {
                log(stage + ":out", l);
            }
        }
    }

    synchronized void exportTo(OutputStream out) throws IOException {
        if (!hasLog()) throw new IOException("No launcher log available yet");
        try (FileInputStream in = new FileInputStream(logFile)) {
            byte[] buf = new byte[16 * 1024];
            int n;
            while ((n = in.read(buf)) > 0) {
                out.write(buf, 0, n);
            }
            out.flush();
        }
    }

    static String sanitize(String raw) {
        if (raw == null) return "";
        String s = raw;
        s = URI_PATTERN.matcher(s).replaceAll("<redacted-uri>");
        s = EMAIL_PATTERN.matcher(s).replaceAll("<redacted-email>");
        s = EXT_APP_PATH.matcher(s).replaceAll("<ext-app>");
        s = EXT_STORAGE_PATH.matcher(s).replaceAll("<storage>");
        s = DATA_USER_APP_PATH.matcher(s).replaceAll("<app>");
        s = DATA_DATA_APP_PATH.matcher(s).replaceAll("<app>");
        s = APP_LIB_PATH.matcher(s).replaceAll("<native-lib>");
        s = ASSETS_DISC_PATH.matcher(s).replaceAll("assets/<disc>");
        return s;
    }

    /** Returns only the disc extension category ("xiso", "iso", or "unknown"), never the filename. */
    static String classifyDiscExtension(String filename) {
        if (filename == null) return "unknown";
        String low = filename.trim().toLowerCase(Locale.ROOT);
        if (low.endsWith(".xiso") || low.endsWith(".xiso.iso")) return "xiso";
        if (low.endsWith(".iso")) return "iso";
        return "unknown";
    }

    /**
     * Maps an import/inspect failure to a known reason code without logging raw user filenames, URIs, or paths.
     */
    static String classifyFailureReason(Throwable e) {
        if (e == null) return "unknown_error";
        String msg = e.getMessage() != null ? e.getMessage() : "";
        String low = msg.toLowerCase(Locale.ROOT);
        if (e instanceof XisoExtractor.InvalidXisoException) {
            if (low.contains("unrecognized default.xbe sha-1")) return "unrecognized_xbe_sha1";
            if (low.contains("microsoft*xbox*media")) return "invalid_xiso_header";
            if (low.contains("default.xbe not found")) return "missing_default_xbe";
            if (low.contains("too small")) return "file_too_small";
            if (low.contains("root directory")) return "invalid_xiso_root";
            if (low.contains("extent")) return "invalid_xbe_extent";
            return "invalid_xiso";
        }
        if (e instanceof SecurityException || low.contains("eacces") || low.contains("permission denied")) {
            return "permission_denied_eacces";
        }
        if (low.contains("not enough free storage")) return "insufficient_storage";
        if (low.contains("enospc") || low.contains("no space left")) return "no_space_left_on_device";
        if (low.contains("incomplete")) return "incomplete_copy";
        if (low.contains("changed during copy")) return "source_changed_during_copy";
        if (low.contains("could not finalize")) return "finalize_disc_failed";
        if (low.contains("cached default.xbe")) return "activate_xbe_failed";
        if (low.contains("not readable")) return "staged_file_unreadable";
        if (e instanceof java.io.FileNotFoundException || low.contains("enoent")) return "file_not_found";
        return e.getClass().getSimpleName();
    }

    /** Classifies a {@link DiscManager.DiscState} failure detail to a safe reason code without filenames. */
    static String classifyInspectDetail(DiscManager.DiscState state) {
        if (state == null || state.status == DiscManager.Status.READY || state.status == DiscManager.Status.NONE) {
            return "";
        }
        String low = state.detail != null ? state.detail.toLowerCase(Locale.ROOT) : "";
        if (state.status == DiscManager.Status.UNREADABLE) {
            if (low.contains("eacces") || low.contains("permission denied")) return "permission_denied_eacces";
            return "disc_unreadable";
        }
        if (low.contains("unrecognized default.xbe sha-1")) return "unrecognized_xbe_sha1";
        if (low.contains("microsoft*xbox*media")) return "invalid_xiso_header";
        if (low.contains("default.xbe not found")) return "missing_default_xbe";
        if (low.contains("too small")) return "file_too_small";
        return "disc_invalid";
    }

    private void appendBounded(byte[] bytes) {
        try {
            File parent = logFile.getParentFile();
            if (parent != null && !parent.exists()) parent.mkdirs();

            if (logFile.isFile() && logFile.length() + bytes.length > maxBytes) {
                trimToFit(bytes.length);
            }

            try (FileOutputStream fos = new FileOutputStream(logFile, true)) {
                fos.write(bytes);
                fos.flush();
            }
        } catch (IOException ignored) {
            // Never let logging failures crash the launcher.
        }
    }

    private void trimToFit(int incomingBytes) throws IOException {
        byte[] all;
        try (FileInputStream in = new FileInputStream(logFile)) {
            long len = logFile.length();
            int cap = (int) Math.min(len, maxBytes * 2L);
            all = new byte[cap];
            int off = 0;
            while (off < cap) {
                int n = in.read(all, off, cap - off);
                if (n < 0) break;
                off += n;
            }
            if (off < cap) {
                byte[] shrunk = new byte[off];
                System.arraycopy(all, 0, shrunk, 0, off);
                all = shrunk;
            }
        }

        byte[] marker = "...[earlier launcher log trimmed to stay bounded]...\n".getBytes(StandardCharsets.UTF_8);
        int keep = Math.max(0, maxBytes - marker.length - incomingBytes);
        int start = Math.max(0, all.length - keep);
        // Align to next newline so we don't start mid-line.
        while (start < all.length && all[start] != '\n') start++;
        if (start < all.length) start++;

        try (FileOutputStream fos = new FileOutputStream(logFile, false)) {
            fos.write(marker);
            if (start < all.length) {
                fos.write(all, start, all.length - start);
            }
            fos.flush();
        }
    }

    private static String utcNow() {
        SimpleDateFormat fmt = new SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss'Z'", Locale.US);
        fmt.setTimeZone(TimeZone.getTimeZone("UTC"));
        return fmt.format(new Date());
    }
}
