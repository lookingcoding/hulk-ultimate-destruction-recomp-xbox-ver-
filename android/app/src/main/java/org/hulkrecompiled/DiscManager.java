package org.hulkrecompiled;

import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.io.RandomAccessFile;
import java.nio.channels.FileChannel;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;

/**
 * Pure-Java manager for Xbox disc staging, readability verification, and EU/USA region validation.
 *
 * <p>Kept independent of Android framework classes so every import, readability, replacement, and
 * region-validation path can be unit-tested directly on the JVM as well as used from
 * {@link LauncherActivity}.</p>
 */
final class DiscManager {
    static final String SHA1_EU = "8e4f5b90c59f10ffb8094862f7f6e6a7a7d76fd0";
    static final String SHA1_USA = "d5e7da38af1c3acbf6babe2b11a3e4c849a33362";

    private static final long MIN_FREE_HEADROOM_BYTES = 64L * 1024L * 1024L;

    enum Status {
        NONE,
        READY,
        UNREADABLE,
        INVALID
    }

    /** Probes whether a file can actually be opened and read by this process (catches Android FUSE EACCES). */
    interface ReadProbe {
        /** Returns {@code null} if readable, or the error reason if opening/reading fails. */
        String probe(File file);
    }

    /** Matches a default.xbe SHA-1 to "eu", "usa", or "" (unrecognized). */
    interface RegionMatcher {
        String match(String sha1);
    }

    /** Handle owning a seekable {@link FileChannel} plus any underlying OS descriptor (e.g. Android PFD). */
    interface SeekableHandle extends AutoCloseable {
        FileChannel channel();
        @Override
        void close() throws IOException;
    }

    /** Abstraction over an Android SAF document (or test fixture) being imported. */
    interface ImportSource {
        String displayName();
        long sizeBytes();
        /** Optional seekable channel for pre-validation before copying. Return null if non-seekable. */
        SeekableHandle openSeekableChannel() throws IOException;
        InputStream openInputStream() throws IOException;
    }

    interface ProgressListener {
        void onProgress(String message, int permille, boolean indeterminate);
    }

    static final class StoredMetadata {
        final String discName;
        final long discSize;
        final long discMtime;
        final String xbeSha1;
        final String region;

        StoredMetadata(String discName, long discSize, long discMtime, String xbeSha1, String region) {
            this.discName = discName != null ? discName : "";
            this.discSize = discSize;
            this.discMtime = discMtime;
            this.xbeSha1 = xbeSha1 != null ? xbeSha1 : "";
            this.region = region != null ? region : "";
        }

        boolean matches(File f) {
            return f != null
                    && !discName.isEmpty()
                    && discName.equals(f.getName())
                    && discSize > 0
                    && discSize == f.length()
                    && discMtime == f.lastModified();
        }
    }

    static final class DiscState {
        final Status status;
        final File discFile;
        final File xbeFile;
        final String region; // "eu", "usa", or ""
        final String xbeSha1;
        final long sizeBytes;
        final String detail;

        private DiscState(Status status, File discFile, File xbeFile, String region,
                          String xbeSha1, long sizeBytes, String detail) {
            this.status = status;
            this.discFile = discFile;
            this.xbeFile = xbeFile;
            this.region = region != null ? region : "";
            this.xbeSha1 = xbeSha1 != null ? xbeSha1 : "";
            this.sizeBytes = sizeBytes;
            this.detail = detail != null ? detail : "";
        }

        static DiscState none() {
            return new DiscState(Status.NONE, null, null, "", "", 0L, "No Xbox ISO selected yet.");
        }

        static DiscState ready(File discFile, File xbeFile, String region, String xbeSha1, long sizeBytes) {
            return new DiscState(Status.READY, discFile, xbeFile, region, xbeSha1, sizeBytes, "");
        }

        static DiscState unreadable(File discFile, String reason) {
            long len = discFile != null ? discFile.length() : 0L;
            String name = discFile != null ? discFile.getName() : "disc image";
            String msg = "Cannot read " + name + " (" + reason + "). "
                    + "Files copied externally into Android/data may be blocked by Android storage permissions. "
                    + "Tap '1. Select ISO / XISO' to import a readable app-owned copy.";
            return new DiscState(Status.UNREADABLE, discFile, null, "", "", len, msg);
        }

        static DiscState invalid(File discFile, String reason) {
            long len = discFile != null ? discFile.length() : 0L;
            return new DiscState(Status.INVALID, discFile, null, "", "", len, reason);
        }

        StoredMetadata toMetadata() {
            if (status != Status.READY || discFile == null) {
                return new StoredMetadata("", 0L, 0L, "", "");
            }
            return new StoredMetadata(
                    discFile.getName(), discFile.length(), discFile.lastModified(), xbeSha1, region);
        }
    }

    static final class ImportResult {
        final DiscState state;
        final boolean reusedExisting;

        ImportResult(DiscState state, boolean reusedExisting) {
            this.state = state;
            this.reusedExisting = reusedExisting;
        }
    }

    static final ReadProbe DEFAULT_READ_PROBE = file -> {
        if (file == null || !file.isFile()) return "file does not exist";
        try (RandomAccessFile raf = new RandomAccessFile(file, "r")) {
            if (raf.length() <= 0) return "file is empty";
            if (raf.read() < 0) return "unexpected end of file";
            return null;
        } catch (IOException | SecurityException e) {
            return e.getMessage() != null ? e.getMessage() : e.toString();
        }
    };

    static final RegionMatcher RETAIL_REGION_MATCHER = DiscManager::regionForSha1;

    private final ReadProbe readProbe;
    private final RegionMatcher regionMatcher;

    DiscManager() {
        this(DEFAULT_READ_PROBE, RETAIL_REGION_MATCHER);
    }

    DiscManager(ReadProbe readProbe, RegionMatcher regionMatcher) {
        this.readProbe = readProbe != null ? readProbe : DEFAULT_READ_PROBE;
        this.regionMatcher = regionMatcher != null ? regionMatcher : RETAIL_REGION_MATCHER;
    }

    static String regionForSha1(String sha1) {
        if (sha1 == null) return "";
        if (SHA1_USA.equalsIgnoreCase(sha1)) return "usa";
        if (SHA1_EU.equalsIgnoreCase(sha1)) return "eu";
        return "";
    }

    static String sanitizeDiscName(String displayName) {
        String name = (displayName == null || displayName.trim().isEmpty()) ? "game.xiso" : displayName.trim();
        String safe = name.replaceAll("[^A-Za-z0-9._-]", "_");
        while (safe.startsWith(".")) safe = safe.substring(1);
        if (safe.isEmpty()) safe = "game.xiso";
        String low = safe.toLowerCase(Locale.ROOT);
        if (!low.endsWith(".xiso") && !low.endsWith(".iso")) safe = safe + ".xiso";
        return safe;
    }

    static boolean isDiscImageName(String name) {
        if (name == null) return false;
        String low = name.toLowerCase(Locale.ROOT);
        return !low.startsWith(".") && (low.endsWith(".xiso") || low.endsWith(".iso"));
    }

    /**
     * Inspects {@code assetsDir} for a readable, validated EU/USA Hulk disc image (or loose extracted game).
     * Never reports {@link Status#READY} unless the file can actually be opened/read and its
     * {@code default.xbe} matches a supported EU or USA SHA-1.
     */
    DiscState inspect(File assetsDir, File xbeCacheDir, StoredMetadata stored) {
        if (assetsDir == null || !assetsDir.isDirectory()) return DiscState.none();
        if (xbeCacheDir != null && !xbeCacheDir.exists()) xbeCacheDir.mkdirs();

        List<File> isoCandidates = listIsoCandidates(assetsDir, stored);
        File cachedXbe = new File(xbeCacheDir, "default.xbe");

        File firstUnreadable = null;
        String unreadableReason = null;
        File firstInvalid = null;
        String invalidReason = null;

        for (File candidate : isoCandidates) {
            String readErr = readProbe.probe(candidate);
            if (readErr != null) {
                if (firstUnreadable == null) {
                    firstUnreadable = candidate;
                    unreadableReason = readErr;
                }
                continue;
            }

            // Fast path: unchanged file matching cached validated metadata and readable cached default.xbe.
            if (stored != null && stored.matches(candidate)) {
                String cachedRegion = regionMatcher.match(stored.xbeSha1);
                if (!cachedRegion.isEmpty() && cachedXbe.isFile() && readProbe.probe(cachedXbe) == null) {
                    cleanupStrayPreviewXbe(assetsDir);
                    return DiscState.ready(candidate, cachedXbe, cachedRegion, stored.xbeSha1, candidate.length());
                }
            }

            // Validate readable ISO and extract default.xbe into app-private xbeCacheDir (NOT assetsDir).
            File stagingXbe = new File(xbeCacheDir, "default.xbe.inspect.tmp");
            try {
                String sha1 = XisoExtractor.extractDefaultXbeAndSha1(candidate, stagingXbe);
                String region = regionMatcher.match(sha1);
                if (region.isEmpty()) {
                    stagingXbe.delete();
                    if (firstInvalid == null) {
                        firstInvalid = candidate;
                        invalidReason = unrecognizedShaMessage(sha1);
                    }
                    continue;
                }
                promoteFile(stagingXbe, cachedXbe);
                cleanupStrayPreviewXbe(assetsDir);
                return DiscState.ready(candidate, cachedXbe, region, sha1, candidate.length());
            } catch (Exception e) {
                stagingXbe.delete();
                if (firstInvalid == null) {
                    firstInvalid = candidate;
                    invalidReason = e.getMessage() != null ? e.getMessage() : e.toString();
                }
            }
        }

        // Support a genuine loose extracted game in assets/ (default.xbe + extracted game files).
        File looseXbe = new File(assetsDir, "default.xbe");
        if (looseXbe.isFile()) {
            String readErr = readProbe.probe(looseXbe);
            if (readErr != null) {
                if (firstUnreadable == null) {
                    firstUnreadable = looseXbe;
                    unreadableReason = readErr;
                }
            } else {
                try {
                    String sha1 = XisoExtractor.sha1File(looseXbe);
                    String region = regionMatcher.match(sha1);
                    if (!region.isEmpty()) {
                        return DiscState.ready(looseXbe, looseXbe, region, sha1, looseXbe.length());
                    }
                    if (firstInvalid == null) {
                        firstInvalid = looseXbe;
                        invalidReason = unrecognizedShaMessage(sha1);
                    }
                } catch (Exception e) {
                    if (firstInvalid == null) {
                        firstInvalid = looseXbe;
                        invalidReason = e.getMessage() != null ? e.getMessage() : e.toString();
                    }
                }
            }
        }

        if (firstUnreadable != null) {
            return DiscState.unreadable(firstUnreadable, unreadableReason);
        }
        if (firstInvalid != null) {
            return DiscState.invalid(firstInvalid, invalidReason);
        }
        return DiscState.none();
    }

    /**
     * Imports a user-selected disc safely:
     * <ul>
     *   <li>Pre-validates via seekable channel before copying 2.3 GB or touching any existing disc.</li>
     *   <li>Reuses an already-readable identical disc in {@code assetsDir} instead of duplicating 2.3 GB.</li>
     *   <li>Preserves the previous valid disc if validation or copying fails.</li>
     *   <li>Stores {@code default.xbe} in {@code xbeCacheDir} so {@code game_files.cpp} still mounts the ISO.</li>
     * </ul>
     */
    ImportResult importDisc(File assetsDir, File xbeCacheDir, StoredMetadata stored,
                            ImportSource source, ProgressListener progress) throws Exception {
        if (!assetsDir.exists()) assetsDir.mkdirs();
        if (!xbeCacheDir.exists()) xbeCacheDir.mkdirs();

        String safeName = sanitizeDiscName(source.displayName());
        long expectedBytes = source.sizeBytes();
        File stagingXbe = new File(xbeCacheDir, "default.xbe.staging");
        stagingXbe.delete();

        // 1. Pre-validate the selected source directly before deleting anything or copying 2.3 GB.
        String validatedSha1 = null;
        String validatedRegion = null;
        reportProgress(progress, "Checking Xbox disc header & region...", 0, true);
        try (SeekableHandle handle = source.openSeekableChannel()) {
            FileChannel ch = handle != null ? handle.channel() : null;
            if (ch != null) {
                if (expectedBytes <= 0) {
                    long chSize = ch.size();
                    if (chSize > 0) expectedBytes = chSize;
                }
                String sha1 = XisoExtractor.extractDefaultXbeAndSha1(ch, stagingXbe);
                String region = regionMatcher.match(sha1);
                if (region.isEmpty()) {
                    stagingXbe.delete();
                    throw new XisoExtractor.InvalidXisoException(unrecognizedShaMessage(sha1));
                }
                validatedSha1 = sha1;
                validatedRegion = region;
            }
        } catch (XisoExtractor.InvalidXisoException e) {
            stagingXbe.delete();
            throw e;
        } catch (IOException nonSeekable) {
            // Virtual/pipe provider: fall back to streaming into a temp file and validating before swap.
            stagingXbe.delete();
        }

        // 2. Check existing state: reuse identical readable disc to avoid an unnecessary 2.3 GB duplicate copy.
        DiscState existing = inspect(assetsDir, xbeCacheDir, stored);
        File existingIso = (existing.status == Status.READY && existing.discFile != null
                && isDiscImageName(existing.discFile.getName())) ? existing.discFile : null;

        if (validatedSha1 != null && existingIso != null
                && validatedSha1.equalsIgnoreCase(existing.xbeSha1)
                && (expectedBytes <= 0 || existingIso.length() == expectedBytes)) {
            File finalXbe = new File(xbeCacheDir, "default.xbe");
            promoteFile(stagingXbe, finalXbe);
            cleanupStrayPreviewXbe(assetsDir);
            DiscState reused = DiscState.ready(existingIso, finalXbe, validatedRegion, validatedSha1, existingIso.length());
            return new ImportResult(reused, true);
        }

        // 3. Check storage headroom before touching any existing valid disc.
        long usable = assetsDir.getUsableSpace();
        boolean deleteOldBeforeCopy = false;
        if (expectedBytes > 0 && usable > 0 && usable < expectedBytes + MIN_FREE_HEADROOM_BYTES) {
            long oldBytes = existingIso != null ? existingIso.length() : 0L;
            if (validatedSha1 != null && existingIso != null && usable + oldBytes >= expectedBytes + MIN_FREE_HEADROOM_BYTES) {
                // Only free old disc first when new source is already validated and space truly requires it.
                deleteOldBeforeCopy = true;
            } else {
                stagingXbe.delete();
                throw new IOException(String.format(Locale.US,
                        "Not enough free storage (need %.1f MB, have %.1f MB available)",
                        (expectedBytes + MIN_FREE_HEADROOM_BYTES) / (1024.0 * 1024.0),
                        usable / (1024.0 * 1024.0)));
            }
        }

        File tmp = new File(assetsDir, "." + safeName + ".importing.tmp");
        tmp.delete();

        try {
            if (deleteOldBeforeCopy && existingIso != null) {
                existingIso.delete();
            }

            // 4. Stream into a hidden temp file in assetsDir so an aborted/failed copy never leaves a fake "Ready" ISO.
            reportProgress(progress, "Copying " + safeName + "...", 0, expectedBytes <= 0);
            try (InputStream in = source.openInputStream();
                 OutputStream out = new FileOutputStream(tmp)) {
                if (in == null) throw new IOException("Could not open selected file");
                byte[] buf = new byte[256 * 1024];
                long copied = 0;
                long lastUi = 0;
                int n;
                while ((n = in.read(buf)) > 0) {
                    out.write(buf, 0, n);
                    copied += n;
                    long now = System.currentTimeMillis();
                    if (now - lastUi >= 150) {
                        lastUi = now;
                        double mb = copied / (1024.0 * 1024.0);
                        if (expectedBytes > 0) {
                            int perm = (int) Math.min(1000L, (copied * 1000L) / expectedBytes);
                            reportProgress(progress, String.format(Locale.US, "Copying %s: %.1f / %.1f MB",
                                    safeName, mb, expectedBytes / (1024.0 * 1024.0)), perm, false);
                        } else {
                            reportProgress(progress, String.format(Locale.US, "Copying %s: %.1f MB",
                                    safeName, mb), 0, true);
                        }
                    }
                }
                out.flush();
            }

            // Verify our own newly staged file is actually readable before finalizing.
            String readErr = readProbe.probe(tmp);
            if (readErr != null) {
                throw new IOException("Staged disc image is not readable: " + readErr);
            }

            // If source wasn't seekable, validate the staged temp file now BEFORE touching any existing valid disc.
            if (validatedSha1 == null) {
                reportProgress(progress, "Checking Xbox disc header & region...", 1000, true);
                String sha1 = XisoExtractor.extractDefaultXbeAndSha1(tmp, stagingXbe);
                String region = regionMatcher.match(sha1);
                if (region.isEmpty()) {
                    throw new XisoExtractor.InvalidXisoException(unrecognizedShaMessage(sha1));
                }
                validatedSha1 = sha1;
                validatedRegion = region;
            }

            // 5. Commit atomically: remove old disc images (preserving saves/settings/mods/other files),
            //    pick a non-colliding destination if a foreign-owned file refused deletion, and rename tmp -> dest.
            deleteOldDiscImages(assetsDir, tmp);
            File dest = chooseDestinationFile(assetsDir, safeName);
            if (!tmp.renameTo(dest)) {
                throw new IOException("Could not finalize " + dest.getName());
            }

            String finalReadErr = readProbe.probe(dest);
            if (finalReadErr != null) {
                dest.delete();
                throw new IOException("Finalized disc image is not readable: " + finalReadErr);
            }

            File finalXbe = new File(xbeCacheDir, "default.xbe");
            promoteFile(stagingXbe, finalXbe);
            cleanupStrayPreviewXbe(assetsDir);

            DiscState ready = DiscState.ready(dest, finalXbe, validatedRegion, validatedSha1, dest.length());
            return new ImportResult(ready, false);
        } catch (Exception e) {
            tmp.delete();
            stagingXbe.delete();
            throw e;
        }
    }

    /**
     * Validates disc readability and EU/USA region right before running the on-device compiler.
     * Never silently falls back to EU for unknown SHA-1 hashes.
     */
    DiscState prepareForBuild(File assetsDir, File xbeCacheDir, StoredMetadata stored) throws IOException {
        DiscState state = inspect(assetsDir, xbeCacheDir, stored);
        if (state.status != Status.READY) {
            throw new IOException(state.detail.isEmpty() ? "No valid readable Xbox ISO found." : state.detail);
        }
        if (state.xbeFile == null || !state.xbeFile.isFile()) {
            throw new IOException("Extracted default.xbe is missing; please re-select your Xbox ISO.");
        }
        String xbeReadErr = readProbe.probe(state.xbeFile);
        if (xbeReadErr != null) {
            throw new IOException("Cannot read extracted default.xbe (" + xbeReadErr + ").");
        }
        if (regionMatcher.match(state.xbeSha1).isEmpty()) {
            throw new IOException(unrecognizedShaMessage(state.xbeSha1));
        }
        return state;
    }

    private static List<File> listIsoCandidates(File assetsDir, StoredMetadata stored) {
        File[] files = assetsDir.listFiles();
        if (files == null || files.length == 0) return Collections.emptyList();
        List<File> list = new ArrayList<>();
        for (File f : files) {
            if (f.isFile() && isDiscImageName(f.getName())) {
                list.add(f);
            }
        }
        String preferred = stored != null ? stored.discName : "";
        list.sort(Comparator.<File, Integer>comparing(f -> f.getName().equals(preferred) ? 0 : 1)
                .thenComparing(File::getName));
        return list;
    }

    private static void deleteOldDiscImages(File assetsDir, File keepFile) {
        File[] existing = assetsDir.listFiles();
        if (existing == null) return;
        for (File f : existing) {
            if (f.equals(keepFile) || !f.isFile()) continue;
            String n = f.getName().toLowerCase(Locale.ROOT);
            if (n.endsWith(".xiso") || n.endsWith(".iso") || n.endsWith(".tmp")) {
                f.delete(); // best-effort: foreign-owned files may return false, handled by chooseDestinationFile
            }
        }
    }

    private static File chooseDestinationFile(File assetsDir, String safeName) {
        File dest = new File(assetsDir, safeName);
        if (!dest.exists()) return dest;
        int dot = safeName.lastIndexOf('.');
        String stem = dot > 0 ? safeName.substring(0, dot) : safeName;
        String ext = dot > 0 ? safeName.substring(dot) : ".xiso";
        for (int i = 1; i <= 100; i++) {
            File alt = new File(assetsDir, stem + "_imported" + (i == 1 ? "" : "_" + i) + ext);
            if (!alt.exists()) return alt;
        }
        return new File(assetsDir, stem + "_" + System.currentTimeMillis() + ext);
    }

    /**
     * Removes a stray {@code assets/default.xbe} left over from earlier preview builds when an ISO is
     * present and no loose {@code .rcf} game archives exist beside it. Without this, {@code game_files.cpp}
     * sees {@code assets/default.xbe} first and skips mounting the ISO.
     */
    private static void cleanupStrayPreviewXbe(File assetsDir) {
        File looseXbe = new File(assetsDir, "default.xbe");
        if (!looseXbe.isFile()) return;
        File[] files = assetsDir.listFiles();
        if (files == null) return;
        boolean hasIso = false;
        boolean hasLooseRcf = false;
        for (File f : files) {
            if (!f.isFile()) continue;
            String low = f.getName().toLowerCase(Locale.ROOT);
            if (isDiscImageName(f.getName())) hasIso = true;
            if (low.endsWith(".rcf")) hasLooseRcf = true;
        }
        if (hasIso && !hasLooseRcf) {
            looseXbe.delete();
        }
    }

    private static void promoteFile(File src, File dst) throws IOException {
        File parent = dst.getParentFile();
        if (parent != null && !parent.exists()) parent.mkdirs();
        if (dst.exists() && !dst.delete()) {
            throw new IOException("Could not replace " + dst.getAbsolutePath());
        }
        if (!src.renameTo(dst)) {
            throw new IOException("Could not move " + src.getName() + " to " + dst.getAbsolutePath());
        }
    }

    private static String unrecognizedShaMessage(String sha1) {
        return "Unrecognized default.xbe SHA-1: " + sha1
                + " (expected EU or USA Hulk Ultimate Destruction)";
    }

    private static void reportProgress(ProgressListener listener, String msg, int permille, boolean indeterminate) {
        if (listener != null) listener.onProgress(msg, permille, indeterminate);
    }
}
