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

    /** Reports usable storage space in bytes for a directory. */
    interface FreeSpaceProbe {
        long usableSpace(File dir);
    }

    /** Moves/renames a file during activation (injectable for atomic-rollback tests). */
    interface FileMover {
        boolean move(File src, File dst);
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
        /** Optional seekable channel for fast fail-early preflight before copying. Return null if non-seekable. */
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
    static final FreeSpaceProbe DEFAULT_FREE_SPACE_PROBE = File::getUsableSpace;
    static final FileMover DEFAULT_FILE_MOVER = File::renameTo;

    private final ReadProbe readProbe;
    private final RegionMatcher regionMatcher;
    private final FreeSpaceProbe freeSpaceProbe;
    private final FileMover fileMover;

    DiscManager() {
        this(DEFAULT_READ_PROBE, RETAIL_REGION_MATCHER, DEFAULT_FREE_SPACE_PROBE, DEFAULT_FILE_MOVER);
    }

    DiscManager(ReadProbe readProbe, RegionMatcher regionMatcher) {
        this(readProbe, regionMatcher, DEFAULT_FREE_SPACE_PROBE, DEFAULT_FILE_MOVER);
    }

    DiscManager(ReadProbe readProbe, RegionMatcher regionMatcher,
                FreeSpaceProbe freeSpaceProbe, FileMover fileMover) {
        this.readProbe = readProbe != null ? readProbe : DEFAULT_READ_PROBE;
        this.regionMatcher = regionMatcher != null ? regionMatcher : RETAIL_REGION_MATCHER;
        this.freeSpaceProbe = freeSpaceProbe != null ? freeSpaceProbe : DEFAULT_FREE_SPACE_PROBE;
        this.fileMover = fileMover != null ? fileMover : DEFAULT_FILE_MOVER;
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
     * Builds the exact CLI invocation for {@code xbe_recomp}:
     * {@code xbe_recomp <config.toml> <xbe_path> <out_dir> --xdk <xdk_dir>}.
     *
     * <p>Passing {@code xbeFile} explicitly as {@code args[1]} and {@code genDir} as {@code args[2]}
     * avoids accidentally passing {@code genDir} as the XBE override.</p>
     */
    static List<String> buildRecompCommand(File xbeRecompBin, File configToml, File xbeFile, File genDir, File xdkDir) {
        List<String> cmd = new ArrayList<>(6);
        cmd.add(xbeRecompBin.getAbsolutePath());
        cmd.add(configToml.getAbsolutePath());
        cmd.add(xbeFile.getAbsolutePath());
        cmd.add(genDir.getAbsolutePath());
        cmd.add("--xdk");
        cmd.add(xdkDir.getAbsolutePath());
        return cmd;
    }

    /**
     * Selects only the generated game-code translation units that belong in {@code libHulkRecompiled[USA].so}
     * ({@code x86_func_mapping.cpp} / {@code code_tables.cpp} plus {@code x86_recomp.*.cpp}), excluding
     * host-only {@code code_stubs.cpp}.
     */
    static List<File> selectGeneratedSources(File genDir) {
        if (genDir == null || !genDir.isDirectory()) return Collections.emptyList();
        File[] files = genDir.listFiles();
        if (files == null || files.length == 0) return Collections.emptyList();
        List<File> out = new ArrayList<>();
        for (File f : files) {
            if (!f.isFile()) continue;
            String name = f.getName();
            if (name.equals("x86_func_mapping.cpp")
                    || name.equals("code_tables.cpp")
                    || (name.startsWith("x86_recomp.") && name.endsWith(".cpp"))) {
                out.add(f);
            }
        }
        out.sort(Comparator.comparingLong(File::length).reversed().thenComparing(File::getName));
        return out;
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
                if (!cachedRegion.isEmpty() && cachedXbe.isFile() && readProbe.probe(cachedXbe) == null
                        && cacheMatches(cachedXbe, stored.xbeSha1)) {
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
                activateExecutableWithRollback(stagingXbe, cachedXbe);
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
     *   <li>Runs fast fail-early preflight via seekable channel when available before copying.</li>
     *   <li>Requires enough free space to hold the new copy alongside any existing working disc;
     *       never deletes the working copy before the replacement is fully staged, verified, and activated.</li>
     *   <li>Always verifies the final staged file on disk (size where known, readability, XISO structure,
     *       and EU/USA {@code default.xbe} SHA-1) — never trusts a separate preflight read as proof of what landed.</li>
     *   <li>Rolls back atomically if promoting either the disc or cached {@code default.xbe} fails, and
     *       never broad-deletes unrelated disc/temp files in {@code assetsDir}.</li>
     * </ul>
     */
    ImportResult importDisc(File assetsDir, File xbeCacheDir, StoredMetadata stored,
                            ImportSource source, ProgressListener progress) throws Exception {
        if (!assetsDir.exists()) assetsDir.mkdirs();
        if (!xbeCacheDir.exists()) xbeCacheDir.mkdirs();

        String safeName = sanitizeDiscName(source.displayName());
        long expectedBytes = source.sizeBytes();

        // 1. Optional fast fail-early preflight (never treated as proof of what lands on disk).
        String preflightSha1 = null;
        File preflightXbe = new File(xbeCacheDir, "default.xbe.preflight.tmp");
        preflightXbe.delete();
        reportProgress(progress, "Checking Xbox disc header & region...", 0, true);
        try (SeekableHandle handle = source.openSeekableChannel()) {
            FileChannel ch = handle != null ? handle.channel() : null;
            if (ch != null) {
                if (expectedBytes <= 0) {
                    long chSize = ch.size();
                    if (chSize > 0) expectedBytes = chSize;
                }
                String sha1 = XisoExtractor.extractDefaultXbeAndSha1(ch, preflightXbe);
                String region = regionMatcher.match(sha1);
                if (region.isEmpty()) {
                    throw new XisoExtractor.InvalidXisoException(unrecognizedShaMessage(sha1));
                }
                preflightSha1 = sha1;
            }
        } catch (XisoExtractor.InvalidXisoException e) {
            throw e;
        } catch (IOException nonSeekable) {
            // Virtual/pipe provider: fall back to streaming and validating the staged copy on disk.
        } finally {
            preflightXbe.delete();
        }

        // 2. Inspect currently active valid disc (kept completely intact until replacement succeeds).
        DiscState existing = inspect(assetsDir, xbeCacheDir, stored);
        File existingIso = (existing.status == Status.READY && existing.discFile != null
                && isDiscImageName(existing.discFile.getName())) ? existing.discFile : null;

        // 3. Require room for both the existing working disc and the replacement copy; never delete working copy early.
        if (expectedBytes > 0) {
            long usable = freeSpaceProbe.usableSpace(assetsDir);
            long needed = expectedBytes + MIN_FREE_HEADROOM_BYTES;
            if (usable >= 0 && usable < needed) {
                String keptNote = existingIso != null ? " Your existing disc was kept intact." : "";
                throw new IOException(String.format(Locale.US,
                        "Not enough free storage to stage replacement (need %.1f MB free, have %.1f MB available).%s",
                        needed / (1024.0 * 1024.0),
                        usable / (1024.0 * 1024.0),
                        keptNote));
            }
        }

        File tmpIso = new File(assetsDir, "." + safeName + ".importing.tmp");
        File stagingXbe = new File(xbeCacheDir, "default.xbe.staging");
        tmpIso.delete();
        stagingXbe.delete();

        File promotedDest = null;
        File finalXbe = new File(xbeCacheDir, "default.xbe");
        File backupXbe = new File(xbeCacheDir, "default.xbe.prev.bak");
        boolean xbeBackedUp = false;

        try {
            // 4. Stream into a hidden temp file in assetsDir.
            reportProgress(progress, "Copying " + safeName + "...", 0, expectedBytes <= 0);
            long copied = 0;
            try (InputStream in = source.openInputStream();
                 OutputStream out = new FileOutputStream(tmpIso)) {
                if (in == null) throw new IOException("Could not open selected file");
                byte[] buf = new byte[256 * 1024];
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

            // 5. Verify what actually landed on disk: exact size (where known), readability, XISO structure,
            //    default.xbe extraction, SHA-1, region, and consistency with preflight.
            if (expectedBytes > 0 && (copied != expectedBytes || tmpIso.length() != expectedBytes)) {
                throw new IOException(String.format(Locale.US,
                        "Copied disc image is incomplete (got %d bytes on disk, expected %d bytes)",
                        tmpIso.length(), expectedBytes));
            }
            String stagedReadErr = readProbe.probe(tmpIso);
            if (stagedReadErr != null) {
                throw new IOException("Staged disc image is not readable: " + stagedReadErr);
            }

            reportProgress(progress, "Verifying staged Xbox disc image...", 1000, true);
            String stagedSha1 = XisoExtractor.extractDefaultXbeAndSha1(tmpIso, stagingXbe);
            String stagedRegion = regionMatcher.match(stagedSha1);
            if (stagedRegion.isEmpty()) {
                throw new XisoExtractor.InvalidXisoException(unrecognizedShaMessage(stagedSha1));
            }
            if (preflightSha1 != null && !preflightSha1.equalsIgnoreCase(stagedSha1)) {
                throw new IOException("Staged disc image changed during copy (expected default.xbe SHA-1 "
                        + preflightSha1 + ", got " + stagedSha1 + ")");
            }
            String stagingXbeErr = readProbe.probe(stagingXbe);
            if (stagingXbeErr != null) {
                throw new IOException("Extracted default.xbe is not readable: " + stagingXbeErr);
            }

            // 6. Activate both files atomically without overwriting existingIso or losing finalXbe on error.
            File dest = chooseDestinationFile(assetsDir, safeName);
            if (!fileMover.move(tmpIso, dest)) {
                throw new IOException("Could not finalize " + dest.getName());
            }
            promotedDest = dest;

            String finalDiscErr = readProbe.probe(dest);
            if (finalDiscErr != null) {
                throw new IOException("Finalized disc image is not readable: " + finalDiscErr);
            }

            backupXbe.delete();
            if (finalXbe.exists()) {
                if (!fileMover.move(finalXbe, backupXbe)) {
                    throw new IOException("Could not back up previous cached default.xbe");
                }
                xbeBackedUp = true;
            }
            if (!fileMover.move(stagingXbe, finalXbe)) {
                throw new IOException("Could not activate cached default.xbe");
            }
            String finalXbeErr = readProbe.probe(finalXbe);
            if (finalXbeErr != null) {
                throw new IOException("Activated cached default.xbe is not readable: " + finalXbeErr);
            }

            // 7. Activation succeeded: remove only the backup XBE and the specific previous active disc
            //    (never broad-deleting unrelated files in assetsDir).
            if (xbeBackedUp) {
                backupXbe.delete();
                xbeBackedUp = false;
            }
            if (existingIso != null && !existingIso.equals(dest)) {
                existingIso.delete();
            }
            cleanupStrayPreviewXbe(assetsDir);

            DiscState ready = DiscState.ready(dest, finalXbe, stagedRegion, stagedSha1, dest.length());
            return new ImportResult(ready, false);
        } catch (Exception e) {
            // Roll back any partial activation so the previous working disc and cached default.xbe stay intact.
            if (xbeBackedUp) {
                if (finalXbe.exists()) finalXbe.delete();
                fileMover.move(backupXbe, finalXbe);
            }
            if (promotedDest != null) {
                promotedDest.delete();
            }
            tmpIso.delete();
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

    // A replacement may have been interrupted between promoting the XBE and saving
    // metadata. Re-extract just the executable if the cached pair is inconsistent.
    private static boolean cacheMatches(File cachedXbe, String expected) {
        try {
            return expected.equalsIgnoreCase(XisoExtractor.sha1File(cachedXbe));
        } catch (Exception unreadable) {
            return false;
        }
    }

    private void activateExecutableWithRollback(File stagingXbe, File finalXbe) throws IOException {
        File parent = finalXbe.getParentFile();
        if (parent != null && !parent.exists()) parent.mkdirs();
        File backup = new File(parent, finalXbe.getName() + ".prev.bak");
        backup.delete();
        boolean backedUp = false;
        try {
            if (finalXbe.exists()) {
                if (!fileMover.move(finalXbe, backup)) {
                    throw new IOException("Could not back up " + finalXbe.getAbsolutePath());
                }
                backedUp = true;
            }
            if (!fileMover.move(stagingXbe, finalXbe)) {
                throw new IOException("Could not move " + stagingXbe.getName() + " to " + finalXbe.getAbsolutePath());
            }
            if (backedUp) backup.delete();
        } catch (IOException e) {
            if (backedUp) {
                if (finalXbe.exists()) finalXbe.delete();
                fileMover.move(backup, finalXbe);
            }
            throw e;
        }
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

    private static String unrecognizedShaMessage(String sha1) {
        return "Unrecognized default.xbe SHA-1: " + sha1
                + " (expected EU or USA Hulk Ultimate Destruction)";
    }

    private static void reportProgress(ProgressListener listener, String msg, int permille, boolean indeterminate) {
        if (listener != null) listener.onProgress(msg, permille, indeterminate);
    }
}
