package org.hulkrecompiled;

import java.io.ByteArrayInputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.RandomAccessFile;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.channels.FileChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.security.MessageDigest;
import java.util.Locale;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Standalone JVM test suite for {@link DiscManager} and {@link XisoExtractor}.
 * Runs directly with JDK 17 ({@code javac} + {@code java}) with zero external dependencies.
 */
public final class DiscManagerTest {
    private static int passed = 0;

    public static void main(String[] args) throws Exception {
        File tmpRoot = args.length > 0 ? new File(args[0]) : Files.createTempDirectory("hulk-disc-test").toFile();
        if (!tmpRoot.exists()) tmpRoot.mkdirs();

        run("retailSha1StrictMatching", () -> testRetailSha1StrictMatching());
        run("normalPickerImportAndBuildPrep", () -> testNormalPickerImportAndBuildPrep(new File(tmpRoot, "t1")));
        run("reuseIdenticalDiscNoDuplicateCopy", () -> testReuseIdenticalDiscNoDuplicateCopy(new File(tmpRoot, "t2")));
        run("unreadableLegacyFileEaccesAndRecovery", () -> testUnreadableLegacyFileEaccesAndRecovery(new File(tmpRoot, "t3")));
        run("failedReplacementPreservesValidDiscAndSaves", () -> testFailedReplacementPreservesValidDiscAndSaves(new File(tmpRoot, "t4")));
        run("unknownImageRejectedAcrossAllEntryPaths", () -> testUnknownImageRejectedAcrossAllEntryPaths(new File(tmpRoot, "t5")));
        run("strayPreviewXbeCleanedAndLooseGamePreserved", () -> testStrayPreviewXbeCleanedAndLooseGamePreserved(new File(tmpRoot, "t6")));

        System.out.println("ALL " + passed + " TESTS PASSED");
    }

    @FunctionalInterface
    private interface TestCase {
        void run() throws Exception;
    }

    private static void run(String name, TestCase tc) throws Exception {
        tc.run();
        passed++;
        System.out.println("PASS: " + name);
    }

    private static void testRetailSha1StrictMatching() {
        assertEquals("eu", DiscManager.regionForSha1(DiscManager.SHA1_EU), "EU SHA-1");
        assertEquals("eu", DiscManager.regionForSha1(DiscManager.SHA1_EU.toUpperCase(Locale.ROOT)), "EU SHA-1 uppercase");
        assertEquals("usa", DiscManager.regionForSha1(DiscManager.SHA1_USA), "USA SHA-1");
        assertEquals("usa", DiscManager.regionForSha1(DiscManager.SHA1_USA.toUpperCase(Locale.ROOT)), "USA SHA-1 uppercase");
        assertEquals("", DiscManager.regionForSha1("0123456789abcdef0123456789abcdef01234567"), "Unknown SHA-1 must not default to EU");
        assertEquals("", DiscManager.regionForSha1(""), "Empty SHA-1");
        assertEquals("", DiscManager.regionForSha1(null), "Null SHA-1");
    }

    private static void testNormalPickerImportAndBuildPrep(File dir) throws Exception {
        deleteRecursive(dir);
        File assets = new File(dir, "assets");
        File xbeCache = new File(dir, "xbe_cache");
        File srcIso = new File(dir, "The Incredible Hulk - Ultimate Destruction (USA, Asia).xiso.iso");

        byte[] usaXbe = "FAKE_USA_XBE_PAYLOAD_V1".getBytes(StandardCharsets.US_ASCII);
        String usaSha1 = sha1(usaXbe);
        writeSyntheticXiso(srcIso, usaXbe);

        DiscManager mgr = new DiscManager(DiscManager.DEFAULT_READ_PROBE, sha -> usaSha1.equalsIgnoreCase(sha) ? "usa" : "");

        DiscManager.ImportResult res = mgr.importDisc(assets, xbeCache, null, fileImportSource(srcIso, true), null);
        assertTrue(!res.reusedExisting, "First import should copy");
        assertEquals(DiscManager.Status.READY, res.state.status, "Imported state READY");
        assertEquals("usa", res.state.region, "Imported region usa");
        assertEquals(usaSha1, res.state.xbeSha1, "Imported SHA-1");
        assertEquals("The_Incredible_Hulk_-_Ultimate_Destruction__USA__Asia_.xiso.iso", res.state.discFile.getName(), "Sanitized filename");
        assertTrue(!new File(assets, "default.xbe").exists(), "Must not leave loose default.xbe inside assets/");
        assertTrue(new File(xbeCache, "default.xbe").isFile(), "Must store extracted default.xbe in xbe_cache/");

        // Re-open (inspect) with stored metadata uses fast path and stays READY.
        DiscManager.StoredMetadata stored = res.state.toMetadata();
        DiscManager.DiscState reopened = mgr.inspect(assets, xbeCache, stored);
        assertEquals(DiscManager.Status.READY, reopened.status, "Reopen READY");
        assertEquals("usa", reopened.region, "Reopen region usa");

        // Build-prep succeeds with validated xbeFile.
        DiscManager.DiscState buildReady = mgr.prepareForBuild(assets, xbeCache, stored);
        assertEquals(DiscManager.Status.READY, buildReady.status, "Build prep READY");
        assertEquals("usa", buildReady.region, "Build prep region usa");
        assertEquals(usaSha1, XisoExtractor.sha1File(buildReady.xbeFile), "Cached default.xbe matches SHA-1");
    }

    private static void testReuseIdenticalDiscNoDuplicateCopy(File dir) throws Exception {
        deleteRecursive(dir);
        File assets = new File(dir, "assets");
        File xbeCache = new File(dir, "xbe_cache");
        File srcIso = new File(dir, "Hulk (EU).xiso");

        byte[] euXbe = "FAKE_EU_XBE_PAYLOAD_V1".getBytes(StandardCharsets.US_ASCII);
        String euSha1 = sha1(euXbe);
        writeSyntheticXiso(srcIso, euXbe);

        DiscManager mgr = new DiscManager(DiscManager.DEFAULT_READ_PROBE, sha -> euSha1.equalsIgnoreCase(sha) ? "eu" : "");
        DiscManager.ImportResult first = mgr.importDisc(assets, xbeCache, null, fileImportSource(srcIso, true), null);
        assertTrue(!first.reusedExisting, "First import copies");

        // Re-picking the exact same disc must NOT openInputStream() or duplicate the file.
        AtomicBoolean streamOpened = new AtomicBoolean(false);
        DiscManager.ImportSource sameSource = new DiscManager.ImportSource() {
            @Override public String displayName() { return srcIso.getName(); }
            @Override public long sizeBytes() { return srcIso.length(); }
            @Override public DiscManager.SeekableHandle openSeekableChannel() throws IOException {
                RandomAccessFile raf = new RandomAccessFile(srcIso, "r");
                return new DiscManager.SeekableHandle() {
                    @Override public FileChannel channel() { return raf.getChannel(); }
                    @Override public void close() throws IOException { raf.close(); }
                };
            }
            @Override public InputStream openInputStream() throws IOException {
                streamOpened.set(true);
                return new FileInputStream(srcIso);
            }
        };

        DiscManager.ImportResult second = mgr.importDisc(assets, xbeCache, first.state.toMetadata(), sameSource, null);
        assertTrue(second.reusedExisting, "Identical disc should be reused without copying");
        assertTrue(!streamOpened.get(), "Must not stream-copy an already-present identical disc");
        assertEquals(first.state.discFile.getAbsolutePath(), second.state.discFile.getAbsolutePath(), "Same staged file path");
    }

    private static void testUnreadableLegacyFileEaccesAndRecovery(File dir) throws Exception {
        deleteRecursive(dir);
        File assets = new File(dir, "assets");
        File xbeCache = new File(dir, "xbe_cache");
        assets.mkdirs();

        // Reproduce the exact tester scenario: manually staged filename with spaces/parens/comma in assets/,
        // where stat/isFile/length succeed, but open() fails with EACCES (Permission denied).
        File legacyIso = new File(assets, "The Incredible Hulk - Ultimate Destruction (USA, Asia).xiso.iso");
        byte[] usaXbe = "FAKE_USA_XBE_EACCES_TEST".getBytes(StandardCharsets.US_ASCII);
        String usaSha1 = sha1(usaXbe);
        writeSyntheticXiso(legacyIso, usaXbe);

        DiscManager.ReadProbe eaccesForLegacy = f -> {
            if (f != null && f.getName().equals(legacyIso.getName())) {
                return f.getAbsolutePath() + ": open failed: EACCES (Permission denied)";
            }
            return DiscManager.DEFAULT_READ_PROBE.probe(f);
        };
        DiscManager mgr = new DiscManager(eaccesForLegacy, sha -> usaSha1.equalsIgnoreCase(sha) ? "usa" : "");

        DiscManager.DiscState state = mgr.inspect(assets, xbeCache, null);
        assertEquals(DiscManager.Status.UNREADABLE, state.status, "Unreadable legacy ISO must NOT be READY");
        assertTrue(state.detail.contains("EACCES"), "Detail should explain EACCES");

        boolean buildThrew = false;
        try {
            mgr.prepareForBuild(assets, xbeCache, null);
        } catch (IOException expected) {
            buildThrew = true;
            assertTrue(expected.getMessage().contains("EACCES"), "Build prep must surface EACCES clearly");
        }
        assertTrue(buildThrew, "prepareForBuild must fail on unreadable legacy file");

        // Now user picks the ISO via SAF picker; app imports a readable app-owned copy.
        File externalSrc = new File(dir, "The Incredible Hulk - Ultimate Destruction (USA, Asia).xiso.iso");
        writeSyntheticXiso(externalSrc, usaXbe);
        DiscManager.ImportResult imported = mgr.importDisc(assets, xbeCache, null, fileImportSource(externalSrc, true), null);
        assertEquals(DiscManager.Status.READY, imported.state.status, "Imported app-owned copy is READY");
        assertEquals("usa", imported.state.region, "Imported region is USA");

        // Even if the unreadable legacy file is still sitting beside the new readable copy (e.g. undeletable),
        // inspect() and prepareForBuild() must select the readable copy!
        writeSyntheticXiso(legacyIso, usaXbe);
        DiscManager.DiscState afterBoth = mgr.inspect(assets, xbeCache, imported.state.toMetadata());
        assertEquals(DiscManager.Status.READY, afterBoth.status, "Readable imported copy beats unreadable legacy file");
        assertEquals(imported.state.discFile.getName(), afterBoth.discFile.getName(), "Selected readable imported copy");
    }

    private static void testFailedReplacementPreservesValidDiscAndSaves(File dir) throws Exception {
        deleteRecursive(dir);
        File assets = new File(dir, "assets");
        File xbeCache = new File(dir, "xbe_cache");
        File saveFile = new File(dir, "hdd/E/UDATA/56550039/save.dat");
        saveFile.getParentFile().mkdirs();
        Files.write(saveFile.toPath(), "USER_SAVE_DATA".getBytes(StandardCharsets.US_ASCII));

        byte[] usaXbe = "VALID_USA_DISC_KEEP_ME".getBytes(StandardCharsets.US_ASCII);
        String usaSha1 = sha1(usaXbe);
        File validSrc = new File(dir, "hulk_usa.xiso");
        writeSyntheticXiso(validSrc, usaXbe);

        DiscManager mgr = new DiscManager(DiscManager.DEFAULT_READ_PROBE, sha -> usaSha1.equalsIgnoreCase(sha) ? "usa" : "");
        DiscManager.ImportResult initial = mgr.importDisc(assets, xbeCache, null, fileImportSource(validSrc, true), null);
        DiscManager.StoredMetadata savedMeta = initial.state.toMetadata();
        long originalLen = initial.state.discFile.length();

        // 1. Replacement with non-XISO garbage (seekable) -> fails before copy, preserves original.
        File badFile = new File(dir, "not_an_xbox_iso.iso");
        Files.write(badFile.toPath(), new byte[128 * 1024]);
        assertThrows(() -> mgr.importDisc(assets, xbeCache, savedMeta, fileImportSource(badFile, true), null),
                "Garbage ISO must fail");

        // 2. Replacement with valid XISO but unknown default.xbe SHA-1 (seekable) -> fails, preserves original.
        File unknownIso = new File(dir, "other_xbox_game.xiso");
        writeSyntheticXiso(unknownIso, "SOME_OTHER_GAME_XBE".getBytes(StandardCharsets.US_ASCII));
        assertThrows(() -> mgr.importDisc(assets, xbeCache, savedMeta, fileImportSource(unknownIso, true), null),
                "Unknown SHA-1 ISO must fail");

        // 3. Replacement with non-seekable stream that fails mid-copy -> fails, preserves original, cleans .tmp.
        DiscManager.ImportSource failingStream = new DiscManager.ImportSource() {
            @Override public String displayName() { return "broken_stream.xiso"; }
            @Override public long sizeBytes() { return -1; }
            @Override public DiscManager.SeekableHandle openSeekableChannel() { return null; }
            @Override public InputStream openInputStream() {
                return new InputStream() {
                    int sent = 0;
                    @Override public int read() throws IOException {
                        if (sent++ > 4096) throw new IOException("Simulated stream disconnect");
                        return 0;
                    }
                };
            }
        };
        assertThrows(() -> mgr.importDisc(assets, xbeCache, savedMeta, failingStream, null),
                "Mid-copy stream failure must throw");

        // 4. Replacement with non-seekable unknown SHA-1 ISO -> copied to .tmp, rejected, .tmp deleted, original kept.
        assertThrows(() -> mgr.importDisc(assets, xbeCache, savedMeta, fileImportSource(unknownIso, false), null),
                "Non-seekable unknown SHA-1 ISO must fail");

        // Verify original valid disc, cached xbe, and user save are 100% preserved and no .tmp remains!
        assertTrue(initial.state.discFile.isFile(), "Original disc must still exist");
        assertEquals(originalLen, initial.state.discFile.length(), "Original disc length unchanged");
        assertTrue(saveFile.isFile(), "User save must be untouched");
        assertEquals("USER_SAVE_DATA", new String(Files.readAllBytes(saveFile.toPath()), StandardCharsets.US_ASCII), "Save content untouched");
        for (File f : assets.listFiles()) {
            assertTrue(!f.getName().endsWith(".tmp"), "No leftover .tmp file: " + f.getName());
        }
        DiscManager.DiscState stillReady = mgr.prepareForBuild(assets, xbeCache, savedMeta);
        assertEquals(DiscManager.Status.READY, stillReady.status, "Original disc still READY after failed replacements");
        assertEquals("usa", stillReady.region, "Original region preserved");
    }

    private static void testUnknownImageRejectedAcrossAllEntryPaths(File dir) throws Exception {
        deleteRecursive(dir);
        File assets = new File(dir, "assets");
        File xbeCache = new File(dir, "xbe_cache");
        assets.mkdirs();

        // Manually placed readable XISO with an unknown default.xbe SHA-1.
        File unknownIso = new File(assets, "unknown_game.xiso");
        writeSyntheticXiso(unknownIso, "NOT_HULK_AT_ALL".getBytes(StandardCharsets.US_ASCII));

        DiscManager mgr = new DiscManager(); // uses real retail EU/USA SHA-1s
        DiscManager.DiscState isoState = mgr.inspect(assets, xbeCache, null);
        assertEquals(DiscManager.Status.INVALID, isoState.status, "Unknown XISO must be INVALID, not EU");
        assertTrue(isoState.detail.contains("Unrecognized default.xbe SHA-1"), "Should mention unrecognized SHA-1");
        assertThrows(() -> mgr.prepareForBuild(assets, xbeCache, null), "prepareForBuild must reject unknown XISO");

        // Loose default.xbe with unknown SHA-1.
        unknownIso.delete();
        Files.write(new File(assets, "default.xbe").toPath(), "NOT_HULK_LOOSE_XBE".getBytes(StandardCharsets.US_ASCII));
        DiscManager.DiscState xbeState = mgr.inspect(assets, xbeCache, null);
        assertEquals(DiscManager.Status.INVALID, xbeState.status, "Unknown loose default.xbe must be INVALID, not EU");
        assertThrows(() -> mgr.prepareForBuild(assets, xbeCache, null), "prepareForBuild must reject unknown loose default.xbe");
    }

    private static void testStrayPreviewXbeCleanedAndLooseGamePreserved(File dir) throws Exception {
        deleteRecursive(dir);
        File assets = new File(dir, "assets");
        File xbeCache = new File(dir, "xbe_cache");
        assets.mkdirs();

        byte[] euXbe = "LOOSE_OR_ISO_EU_XBE".getBytes(StandardCharsets.US_ASCII);
        String euSha1 = sha1(euXbe);
        DiscManager mgr = new DiscManager(DiscManager.DEFAULT_READ_PROBE, sha -> euSha1.equalsIgnoreCase(sha) ? "eu" : "");

        // Case A: ISO + stray preview assets/default.xbe (no .rcf files) -> stray assets/default.xbe cleaned.
        File iso = new File(assets, "hulk_eu.xiso");
        writeSyntheticXiso(iso, euXbe);
        File strayXbe = new File(assets, "default.xbe");
        Files.write(strayXbe.toPath(), euXbe);

        DiscManager.DiscState s1 = mgr.inspect(assets, xbeCache, null);
        assertEquals(DiscManager.Status.READY, s1.status, "ISO with stray preview XBE is READY");
        assertTrue(!strayXbe.exists(), "Stray preview assets/default.xbe removed so game_files.cpp mounts ISO");

        // Case B: Genuine loose extracted game (assets/default.xbe + assets/misc.rcf, no ISO) -> preserved.
        iso.delete();
        Files.write(strayXbe.toPath(), euXbe);
        File rcf = new File(assets, "misc.rcf");
        Files.write(rcf.toPath(), "RCF".getBytes(StandardCharsets.US_ASCII));

        DiscManager.DiscState s2 = mgr.inspect(assets, xbeCache, null);
        assertEquals(DiscManager.Status.READY, s2.status, "Genuine loose extracted game is READY");
        assertTrue(strayXbe.isFile() && rcf.isFile(), "Loose extracted game files preserved");
    }

    private static DiscManager.ImportSource fileImportSource(File file, boolean seekable) {
        return new DiscManager.ImportSource() {
            @Override public String displayName() { return file.getName(); }
            @Override public long sizeBytes() { return file.length(); }
            @Override public DiscManager.SeekableHandle openSeekableChannel() throws IOException {
                if (!seekable) return null;
                RandomAccessFile raf = new RandomAccessFile(file, "r");
                return new DiscManager.SeekableHandle() {
                    @Override public FileChannel channel() { return raf.getChannel(); }
                    @Override public void close() throws IOException { raf.close(); }
                };
            }
            @Override public InputStream openInputStream() throws IOException {
                return new FileInputStream(file);
            }
        };
    }

    /** Builds a minimal valid Xbox XISO image containing {@code default.xbe} at sector 34. */
    private static void writeSyntheticXiso(File out, byte[] xbeBytes) throws IOException {
        int sectorSize = 2048;
        int rootSector = 33;
        int xbeSector = 34;
        int xbeSectors = Math.max(1, (xbeBytes.length + sectorSize - 1) / sectorSize);
        byte[] img = new byte[(xbeSector + xbeSectors) * sectorSize];

        // Header at 0x10000 (sector 32): "MICROSOFT*XBOX*MEDIA" + rootSector (le32) + rootSize (le32)
        byte[] magic = "MICROSOFT*XBOX*MEDIA".getBytes(StandardCharsets.US_ASCII);
        System.arraycopy(magic, 0, img, 0x10000, magic.length);
        ByteBuffer hdr = ByteBuffer.wrap(img, 0x10000, 40).slice().order(ByteOrder.LITTLE_ENDIAN);
        hdr.putInt(20, rootSector);
        hdr.putInt(24, sectorSize);

        // Root directory BST at sector 33:
        //   node 0 (offset 0): "art.rcf" (sector 33, size 0), right child at offset 32 (word 8)
        //   node 1 (offset 32): "default.xbe" (sector 34, size xbeBytes.length)
        // Placing default.xbe at a non-zero BST offset also exercises XisoExtractor.findEntry() offset slicing.
        int dirOff = rootSector * sectorSize;
        byte[] artName = "art.rcf".getBytes(StandardCharsets.US_ASCII);
        ByteBuffer rootEnt = ByteBuffer.wrap(img, dirOff, 14).slice().order(ByteOrder.LITTLE_ENDIAN);
        rootEnt.putShort(0, (short) 0);
        rootEnt.putShort(2, (short) 8); // 8 * 4 = byte offset 32
        rootEnt.putInt(4, 999999);      // deliberately invalid sector on root node to catch offset bugs
        rootEnt.putInt(8, 12345678);
        rootEnt.put(12, (byte) 0x20);
        rootEnt.put(13, (byte) artName.length);
        System.arraycopy(artName, 0, img, dirOff + 14, artName.length);

        byte[] name = "default.xbe".getBytes(StandardCharsets.US_ASCII);
        ByteBuffer ent = ByteBuffer.wrap(img, dirOff + 32, 14).slice().order(ByteOrder.LITTLE_ENDIAN);
        ent.putShort(0, (short) 0);
        ent.putShort(2, (short) 0);
        ent.putInt(4, xbeSector);
        ent.putInt(8, xbeBytes.length);
        ent.put(12, (byte) 0x20);
        ent.put(13, (byte) name.length);
        System.arraycopy(name, 0, img, dirOff + 32 + 14, name.length);

        // default.xbe payload at sector 34
        System.arraycopy(xbeBytes, 0, img, xbeSector * sectorSize, xbeBytes.length);

        File parent = out.getParentFile();
        if (parent != null && !parent.exists()) parent.mkdirs();
        try (FileOutputStream fos = new FileOutputStream(out)) {
            fos.write(img);
        }
    }

    private static String sha1(byte[] data) throws Exception {
        MessageDigest md = MessageDigest.getInstance("SHA-1");
        byte[] d = md.digest(data);
        StringBuilder sb = new StringBuilder(40);
        for (byte b : d) {
            sb.append(Character.forDigit((b >> 4) & 0xF, 16));
            sb.append(Character.forDigit(b & 0xF, 16));
        }
        return sb.toString();
    }

    private static void assertTrue(boolean cond, String msg) {
        if (!cond) throw new AssertionError("Assertion failed: " + msg);
    }

    private static void assertEquals(Object expected, Object actual, String msg) {
        if (expected == null ? actual != null : !expected.equals(actual)) {
            throw new AssertionError("Assertion failed (" + msg + "): expected=" + expected + ", actual=" + actual);
        }
    }

    private static void assertThrows(TestCase action, String msg) {
        try {
            action.run();
        } catch (Exception expected) {
            return;
        }
        throw new AssertionError("Expected exception was not thrown: " + msg);
    }

    private static void deleteRecursive(File f) {
        if (f == null || !f.exists()) return;
        File[] children = f.listFiles();
        if (children != null) {
            for (File c : children) deleteRecursive(c);
        }
        f.delete();
    }
}
