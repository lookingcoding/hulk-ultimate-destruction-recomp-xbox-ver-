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
        run("sameXbeHashDifferentDiscStillStagesAndVerifies", () -> testSameXbeHashDifferentDiscStillStagesAndVerifies(new File(tmpRoot, "t2")));
        run("insufficientSpacePreservesWorkingDiscXbeAndSaves", () -> testInsufficientSpacePreservesWorkingDiscXbeAndSaves(new File(tmpRoot, "t3")));
        run("shortSecondReadAfterSuccessfulPreflightRejected", () -> testShortSecondReadAfterSuccessfulPreflightRejected(new File(tmpRoot, "t4")));
        run("changedSecondReadAfterSuccessfulPreflightRejected", () -> testChangedSecondReadAfterSuccessfulPreflightRejected(new File(tmpRoot, "t5")));
        run("failurePromotingDiscPreservesWorkingPairAndSaves", () -> testFailurePromotingDiscPreservesWorkingPairAndSaves(new File(tmpRoot, "t6")));
        run("failurePromotingExecutableRollsBackDiscAndPreservesWorkingPair", () -> testFailurePromotingExecutableRollsBackDiscAndPreservesWorkingPair(new File(tmpRoot, "t7")));
        run("unrelatedFilesInAssetsAreNotBroadlyDeleted", () -> testUnrelatedFilesInAssetsAreNotBroadlyDeleted(new File(tmpRoot, "t8")));
        run("unreadableLegacyFileEaccesAndRecovery", () -> testUnreadableLegacyFileEaccesAndRecovery(new File(tmpRoot, "t9")));
        run("failedReplacementPreservesValidDiscAndSaves", () -> testFailedReplacementPreservesValidDiscAndSaves(new File(tmpRoot, "t10")));
        run("unknownImageRejectedAcrossAllEntryPaths", () -> testUnknownImageRejectedAcrossAllEntryPaths(new File(tmpRoot, "t11")));
        run("strayPreviewXbeCleanedAndLooseGamePreserved", () -> testStrayPreviewXbeCleanedAndLooseGamePreserved(new File(tmpRoot, "t12")));
        run("buildRecompCommandContract", () -> testBuildRecompCommandContract(new File(tmpRoot, "t13")));
        run("selectGeneratedSourcesExcludesHostStubs", () -> testSelectGeneratedSourcesExcludesHostStubs(new File(tmpRoot, "t14")));
        run("launcherLogSanitizesBoundsAndExports", () -> testLauncherLogSanitizesBoundsAndExports(new File(tmpRoot, "t15")));
        run("launcherLogExcludesIdentifyingFilenamesAcrossImportAndInspect", () -> testLauncherLogExcludesIdentifyingFilenamesAcrossImportAndInspect(new File(tmpRoot, "t16")));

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
        writeSyntheticXiso(srcIso, usaXbe, 0);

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

        // A process kill can leave the new executable beside metadata for the old disc.
        Files.write(reopened.xbeFile.toPath(), "OTHER_REGION".getBytes(StandardCharsets.US_ASCII));

        // Build-prep succeeds with validated xbeFile.
        DiscManager.DiscState buildReady = mgr.prepareForBuild(assets, xbeCache, stored);
        assertEquals(DiscManager.Status.READY, buildReady.status, "Build prep READY");
        assertEquals("usa", buildReady.region, "Build prep region usa");
        assertEquals(usaSha1, XisoExtractor.sha1File(buildReady.xbeFile), "Cached default.xbe matches SHA-1");
    }

    private static void testSameXbeHashDifferentDiscStillStagesAndVerifies(File dir) throws Exception {
        deleteRecursive(dir);
        File assets = new File(dir, "assets");
        File xbeCache = new File(dir, "xbe_cache");
        File isoA = new File(dir, "Hulk_A.xiso");
        File isoB = new File(dir, "Hulk_B.xiso");

        // Same default.xbe SHA-1 and same file size, but different trailing disc payload bytes!
        byte[] euXbe = "SAME_EU_XBE_DIFFERENT_DISC_DATA".getBytes(StandardCharsets.US_ASCII);
        String euSha1 = sha1(euXbe);
        writeSyntheticXiso(isoA, euXbe, 0x11);
        writeSyntheticXiso(isoB, euXbe, 0x22);
        assertEquals(isoA.length(), isoB.length(), "Same file size");

        DiscManager mgr = new DiscManager(DiscManager.DEFAULT_READ_PROBE, sha -> euSha1.equalsIgnoreCase(sha) ? "eu" : "");
        DiscManager.ImportResult first = mgr.importDisc(assets, xbeCache, null, fileImportSource(isoA, true), null);
        DiscManager.ImportResult second = mgr.importDisc(assets, xbeCache, first.state.toMetadata(), fileImportSource(isoB, true), null);

        assertTrue(!second.reusedExisting, "Must not assume two discs match from default.xbe SHA-1 alone");
        assertEquals(DiscManager.Status.READY, second.state.status, "Replacement disc READY");
        byte[] stagedBytes = Files.readAllBytes(second.state.discFile.toPath());
        assertEquals((byte) 0x22, stagedBytes[stagedBytes.length - 1], "New disc payload must actually be staged");
        assertTrue(!first.state.discFile.exists(), "Previous active disc cleaned up after activation");
    }

    private static void testInsufficientSpacePreservesWorkingDiscXbeAndSaves(File dir) throws Exception {
        deleteRecursive(dir);
        File assets = new File(dir, "assets");
        File xbeCache = new File(dir, "xbe_cache");
        File saveFile = writeSaveFixture(dir);

        byte[] usaXbe = "WORKING_USA_DISC_LOW_SPACE".getBytes(StandardCharsets.US_ASCII);
        byte[] euXbe = "REPLACEMENT_EU_DISC_LOW_SPACE".getBytes(StandardCharsets.US_ASCII);
        String usaSha1 = sha1(usaXbe);
        String euSha1 = sha1(euXbe);
        File usaSrc = new File(dir, "hulk_usa.xiso");
        File euSrc = new File(dir, "hulk_eu.xiso");
        writeSyntheticXiso(usaSrc, usaXbe, 0x01);
        writeSyntheticXiso(euSrc, euXbe, 0x02);

        DiscManager.RegionMatcher matcher = sha -> usaSha1.equalsIgnoreCase(sha) ? "usa"
                : euSha1.equalsIgnoreCase(sha) ? "eu" : "";
        DiscManager initialMgr = new DiscManager(DiscManager.DEFAULT_READ_PROBE, matcher);
        DiscManager.ImportResult initial = initialMgr.importDisc(assets, xbeCache, null, fileImportSource(usaSrc, true), null);
        DiscManager.StoredMetadata savedMeta = initial.state.toMetadata();

        // Simulate low storage: only 10 MB free (less than disc size + 64 MB headroom).
        DiscManager lowSpaceMgr = new DiscManager(
                DiscManager.DEFAULT_READ_PROBE, matcher, d -> 10L * 1024L * 1024L, DiscManager.DEFAULT_FILE_MOVER);

        IOException thrown = null;
        try {
            lowSpaceMgr.importDisc(assets, xbeCache, savedMeta, fileImportSource(euSrc, true), null);
        } catch (IOException e) {
            thrown = e;
        }
        assertTrue(thrown != null, "Insufficient space must fail");
        assertTrue(thrown.getMessage().contains("Not enough free storage"), "Error should explain space needed");
        assertTrue(thrown.getMessage().contains("kept intact"), "Error should confirm working copy was kept");

        verifyWorkingPairAndSaveIntact(initialMgr, assets, xbeCache, savedMeta, initial.state.discFile, usaSha1, "usa", saveFile);
    }

    private static void testShortSecondReadAfterSuccessfulPreflightRejected(File dir) throws Exception {
        deleteRecursive(dir);
        File assets = new File(dir, "assets");
        File xbeCache = new File(dir, "xbe_cache");
        File saveFile = writeSaveFixture(dir);

        byte[] usaXbe = "WORKING_USA_BEFORE_SHORT_READ".getBytes(StandardCharsets.US_ASCII);
        byte[] euXbe = "PREFLIGHT_OK_TRUNCATED_COPY".getBytes(StandardCharsets.US_ASCII);
        String usaSha1 = sha1(usaXbe);
        String euSha1 = sha1(euXbe);
        File usaSrc = new File(dir, "hulk_usa.xiso");
        File euSrc = new File(dir, "hulk_eu.xiso");
        writeSyntheticXiso(usaSrc, usaXbe, 0x01);
        writeSyntheticXiso(euSrc, euXbe, 0x02);

        DiscManager.RegionMatcher matcher = sha -> usaSha1.equalsIgnoreCase(sha) ? "usa"
                : euSha1.equalsIgnoreCase(sha) ? "eu" : "";
        DiscManager mgr = new DiscManager(DiscManager.DEFAULT_READ_PROBE, matcher);
        DiscManager.ImportResult initial = mgr.importDisc(assets, xbeCache, null, fileImportSource(usaSrc, true), null);
        DiscManager.StoredMetadata savedMeta = initial.state.toMetadata();

        // Preflight channel serves full valid EU XISO, but openInputStream() returns only half the bytes (truncated).
        byte[] fullEuBytes = Files.readAllBytes(euSrc.toPath());
        byte[] truncated = new byte[fullEuBytes.length / 2];
        System.arraycopy(fullEuBytes, 0, truncated, 0, truncated.length);

        DiscManager.ImportSource shortSecondRead = new DiscManager.ImportSource() {
            @Override public String displayName() { return euSrc.getName(); }
            @Override public long sizeBytes() { return fullEuBytes.length; }
            @Override public DiscManager.SeekableHandle openSeekableChannel() throws IOException {
                RandomAccessFile raf = new RandomAccessFile(euSrc, "r");
                return new DiscManager.SeekableHandle() {
                    @Override public FileChannel channel() { return raf.getChannel(); }
                    @Override public void close() throws IOException { raf.close(); }
                };
            }
            @Override public InputStream openInputStream() {
                return new ByteArrayInputStream(truncated);
            }
        };

        IOException thrown = null;
        try {
            mgr.importDisc(assets, xbeCache, savedMeta, shortSecondRead, null);
        } catch (IOException e) {
            thrown = e;
        }
        assertTrue(thrown != null, "Short second read after successful preflight must be rejected");
        assertTrue(thrown.getMessage().contains("incomplete"), "Error should mention incomplete copy");
        assertNoTempFiles(assets);
        verifyWorkingPairAndSaveIntact(mgr, assets, xbeCache, savedMeta, initial.state.discFile, usaSha1, "usa", saveFile);
    }

    private static void testChangedSecondReadAfterSuccessfulPreflightRejected(File dir) throws Exception {
        deleteRecursive(dir);
        File assets = new File(dir, "assets");
        File xbeCache = new File(dir, "xbe_cache");
        File saveFile = writeSaveFixture(dir);

        byte[] usaXbe = "WORKING_USA_BEFORE_CHANGED_READ".getBytes(StandardCharsets.US_ASCII);
        byte[] euXbe = "PREFLIGHT_EU_EXPECTED".getBytes(StandardCharsets.US_ASCII);
        byte[] swappedXbe = "SWAPPED_DIFFERENT_XBE".getBytes(StandardCharsets.US_ASCII);
        String usaSha1 = sha1(usaXbe);
        String euSha1 = sha1(euXbe);
        File usaSrc = new File(dir, "hulk_usa.xiso");
        File euSrc = new File(dir, "hulk_eu.xiso");
        File swappedSrc = new File(dir, "hulk_swapped.xiso");
        writeSyntheticXiso(usaSrc, usaXbe, 0x01);
        writeSyntheticXiso(euSrc, euXbe, 0x02);
        writeSyntheticXiso(swappedSrc, swappedXbe, 0x03);
        assertEquals(euSrc.length(), swappedSrc.length(), "Same length to test content verification");

        DiscManager.RegionMatcher matcher = sha -> usaSha1.equalsIgnoreCase(sha) ? "usa"
                : euSha1.equalsIgnoreCase(sha) ? "eu" : "";
        DiscManager mgr = new DiscManager(DiscManager.DEFAULT_READ_PROBE, matcher);
        DiscManager.ImportResult initial = mgr.importDisc(assets, xbeCache, null, fileImportSource(usaSrc, true), null);
        DiscManager.StoredMetadata savedMeta = initial.state.toMetadata();

        // Preflight reads valid euSrc, but openInputStream() streams swappedSrc (unrecognized XBE of same size).
        DiscManager.ImportSource swappedSecondRead = new DiscManager.ImportSource() {
            @Override public String displayName() { return euSrc.getName(); }
            @Override public long sizeBytes() { return euSrc.length(); }
            @Override public DiscManager.SeekableHandle openSeekableChannel() throws IOException {
                RandomAccessFile raf = new RandomAccessFile(euSrc, "r");
                return new DiscManager.SeekableHandle() {
                    @Override public FileChannel channel() { return raf.getChannel(); }
                    @Override public void close() throws IOException { raf.close(); }
                };
            }
            @Override public InputStream openInputStream() throws IOException {
                return new FileInputStream(swappedSrc);
            }
        };

        assertThrows(() -> mgr.importDisc(assets, xbeCache, savedMeta, swappedSecondRead, null),
                "Changed second read after preflight must be rejected");
        assertNoTempFiles(assets);
        verifyWorkingPairAndSaveIntact(mgr, assets, xbeCache, savedMeta, initial.state.discFile, usaSha1, "usa", saveFile);
    }

    private static void testFailurePromotingDiscPreservesWorkingPairAndSaves(File dir) throws Exception {
        deleteRecursive(dir);
        File assets = new File(dir, "assets");
        File xbeCache = new File(dir, "xbe_cache");
        File saveFile = writeSaveFixture(dir);

        byte[] usaXbe = "WORKING_USA_DISC_PROMOTE_FAIL".getBytes(StandardCharsets.US_ASCII);
        byte[] euXbe = "REPLACEMENT_EU_DISC_PROMOTE_FAIL".getBytes(StandardCharsets.US_ASCII);
        String usaSha1 = sha1(usaXbe);
        String euSha1 = sha1(euXbe);
        File usaSrc = new File(dir, "hulk_usa.xiso");
        File euSrc = new File(dir, "hulk_eu.xiso");
        writeSyntheticXiso(usaSrc, usaXbe, 0x01);
        writeSyntheticXiso(euSrc, euXbe, 0x02);

        DiscManager.RegionMatcher matcher = sha -> usaSha1.equalsIgnoreCase(sha) ? "usa"
                : euSha1.equalsIgnoreCase(sha) ? "eu" : "";
        DiscManager normalMgr = new DiscManager(DiscManager.DEFAULT_READ_PROBE, matcher);
        DiscManager.ImportResult initial = normalMgr.importDisc(assets, xbeCache, null, fileImportSource(usaSrc, true), null);
        DiscManager.StoredMetadata savedMeta = initial.state.toMetadata();

        // Fail specifically when promoting tmpIso -> dest.
        DiscManager.FileMover failDiscPromote = (src, dst) -> {
            if (src.getName().endsWith(".importing.tmp")) return false;
            return src.renameTo(dst);
        };
        DiscManager failingMgr = new DiscManager(
                DiscManager.DEFAULT_READ_PROBE, matcher, DiscManager.DEFAULT_FREE_SPACE_PROBE, failDiscPromote);

        assertThrows(() -> failingMgr.importDisc(assets, xbeCache, savedMeta, fileImportSource(euSrc, true), null),
                "Failure promoting disc must throw");
        assertNoTempFiles(assets);
        verifyWorkingPairAndSaveIntact(normalMgr, assets, xbeCache, savedMeta, initial.state.discFile, usaSha1, "usa", saveFile);
    }

    private static void testFailurePromotingExecutableRollsBackDiscAndPreservesWorkingPair(File dir) throws Exception {
        deleteRecursive(dir);
        File assets = new File(dir, "assets");
        File xbeCache = new File(dir, "xbe_cache");
        File saveFile = writeSaveFixture(dir);

        byte[] usaXbe = "WORKING_USA_XBE_PROMOTE_FAIL".getBytes(StandardCharsets.US_ASCII);
        byte[] euXbe = "REPLACEMENT_EU_XBE_PROMOTE_FAIL".getBytes(StandardCharsets.US_ASCII);
        String usaSha1 = sha1(usaXbe);
        String euSha1 = sha1(euXbe);
        File usaSrc = new File(dir, "hulk_usa.xiso");
        File euSrc = new File(dir, "hulk_eu.xiso");
        writeSyntheticXiso(usaSrc, usaXbe, 0x01);
        writeSyntheticXiso(euSrc, euXbe, 0x02);

        DiscManager.RegionMatcher matcher = sha -> usaSha1.equalsIgnoreCase(sha) ? "usa"
                : euSha1.equalsIgnoreCase(sha) ? "eu" : "";
        DiscManager normalMgr = new DiscManager(DiscManager.DEFAULT_READ_PROBE, matcher);
        DiscManager.ImportResult initial = normalMgr.importDisc(assets, xbeCache, null, fileImportSource(usaSrc, true), null);
        DiscManager.StoredMetadata savedMeta = initial.state.toMetadata();

        // Let disc promote succeed AND backup succeed, then fail specifically on default.xbe.staging -> default.xbe.
        DiscManager.FileMover failXbePromote = (src, dst) -> {
            if (src.getName().equals("default.xbe.staging") && dst.getName().equals("default.xbe")) return false;
            return src.renameTo(dst);
        };
        DiscManager failingMgr = new DiscManager(
                DiscManager.DEFAULT_READ_PROBE, matcher, DiscManager.DEFAULT_FREE_SPACE_PROBE, failXbePromote);

        assertThrows(() -> failingMgr.importDisc(assets, xbeCache, savedMeta, fileImportSource(euSrc, true), null),
                "Failure promoting cached executable must throw");
        assertNoTempFiles(assets);
        assertTrue(!new File(assets, "hulk_eu.xiso").exists(), "Rolled-back replacement disc must be removed");
        assertTrue(!new File(xbeCache, "default.xbe.prev.bak").exists(), "Backup XBE must be restored, not left behind");
        verifyWorkingPairAndSaveIntact(normalMgr, assets, xbeCache, savedMeta, initial.state.discFile, usaSha1, "usa", saveFile);
    }

    private static void testUnrelatedFilesInAssetsAreNotBroadlyDeleted(File dir) throws Exception {
        deleteRecursive(dir);
        File assets = new File(dir, "assets");
        File xbeCache = new File(dir, "xbe_cache");
        assets.mkdirs();

        File unrelatedIso = new File(assets, "zzz_unrelated_backup.iso");
        File unrelatedTmp = new File(assets, "user_notes.tmp");
        Files.write(unrelatedIso.toPath(), "UNRELATED_ISO_CONTENT".getBytes(StandardCharsets.US_ASCII));
        Files.write(unrelatedTmp.toPath(), "UNRELATED_TMP_CONTENT".getBytes(StandardCharsets.US_ASCII));

        byte[] usaXbe = "USA_XBE_UNRELATED_TEST".getBytes(StandardCharsets.US_ASCII);
        byte[] euXbe = "EU_XBE_UNRELATED_TEST".getBytes(StandardCharsets.US_ASCII);
        String usaSha1 = sha1(usaXbe);
        String euSha1 = sha1(euXbe);
        File usaSrc = new File(dir, "hulk_usa.xiso");
        File euSrc = new File(dir, "hulk_eu.xiso");
        writeSyntheticXiso(usaSrc, usaXbe, 0x01);
        writeSyntheticXiso(euSrc, euXbe, 0x02);

        DiscManager.RegionMatcher matcher = sha -> usaSha1.equalsIgnoreCase(sha) ? "usa"
                : euSha1.equalsIgnoreCase(sha) ? "eu" : "";
        DiscManager mgr = new DiscManager(DiscManager.DEFAULT_READ_PROBE, matcher);

        DiscManager.ImportResult r1 = mgr.importDisc(assets, xbeCache, null, fileImportSource(usaSrc, true), null);
        DiscManager.ImportResult r2 = mgr.importDisc(assets, xbeCache, r1.state.toMetadata(), fileImportSource(euSrc, true), null);

        assertEquals(DiscManager.Status.READY, r2.state.status, "Replacement READY");
        assertTrue(!r1.state.discFile.exists(), "Previous active disc replaced");
        assertTrue(unrelatedIso.isFile(), "Unrelated .iso file must NOT be broadly deleted");
        assertTrue(unrelatedTmp.isFile(), "Unrelated .tmp file must NOT be broadly deleted");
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
        writeSyntheticXiso(legacyIso, usaXbe, 0x01);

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
        writeSyntheticXiso(externalSrc, usaXbe, 0x01);
        DiscManager.ImportResult imported = mgr.importDisc(assets, xbeCache, null, fileImportSource(externalSrc, true), null);
        assertEquals(DiscManager.Status.READY, imported.state.status, "Imported app-owned copy is READY");
        assertEquals("usa", imported.state.region, "Imported region is USA");

        // Even with the unreadable legacy file still present beside the new readable copy,
        // inspect() and prepareForBuild() must select the readable copy!
        assertTrue(legacyIso.isFile(), "Unreadable legacy file untouched");
        DiscManager.DiscState afterBoth = mgr.inspect(assets, xbeCache, imported.state.toMetadata());
        assertEquals(DiscManager.Status.READY, afterBoth.status, "Readable imported copy beats unreadable legacy file");
        assertEquals(imported.state.discFile.getName(), afterBoth.discFile.getName(), "Selected readable imported copy");
    }

    private static void testFailedReplacementPreservesValidDiscAndSaves(File dir) throws Exception {
        deleteRecursive(dir);
        File assets = new File(dir, "assets");
        File xbeCache = new File(dir, "xbe_cache");
        File saveFile = writeSaveFixture(dir);

        byte[] usaXbe = "VALID_USA_DISC_KEEP_ME".getBytes(StandardCharsets.US_ASCII);
        String usaSha1 = sha1(usaXbe);
        File validSrc = new File(dir, "hulk_usa.xiso");
        writeSyntheticXiso(validSrc, usaXbe, 0x01);

        DiscManager mgr = new DiscManager(DiscManager.DEFAULT_READ_PROBE, sha -> usaSha1.equalsIgnoreCase(sha) ? "usa" : "");
        DiscManager.ImportResult initial = mgr.importDisc(assets, xbeCache, null, fileImportSource(validSrc, true), null);
        DiscManager.StoredMetadata savedMeta = initial.state.toMetadata();

        // 1. Replacement with non-XISO garbage (seekable) -> fails before copy, preserves original.
        File badFile = new File(dir, "not_an_xbox_iso.iso");
        Files.write(badFile.toPath(), new byte[128 * 1024]);
        assertThrows(() -> mgr.importDisc(assets, xbeCache, savedMeta, fileImportSource(badFile, true), null),
                "Garbage ISO must fail");

        // 2. Replacement with valid XISO but unknown default.xbe SHA-1 (seekable) -> fails, preserves original.
        File unknownIso = new File(dir, "other_xbox_game.xiso");
        writeSyntheticXiso(unknownIso, "SOME_OTHER_GAME_XBE".getBytes(StandardCharsets.US_ASCII), 0x02);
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

        assertNoTempFiles(assets);
        verifyWorkingPairAndSaveIntact(mgr, assets, xbeCache, savedMeta, initial.state.discFile, usaSha1, "usa", saveFile);
    }

    private static void testUnknownImageRejectedAcrossAllEntryPaths(File dir) throws Exception {
        deleteRecursive(dir);
        File assets = new File(dir, "assets");
        File xbeCache = new File(dir, "xbe_cache");
        assets.mkdirs();

        File unknownIso = new File(assets, "unknown_game.xiso");
        writeSyntheticXiso(unknownIso, "NOT_HULK_AT_ALL".getBytes(StandardCharsets.US_ASCII), 0x00);

        DiscManager mgr = new DiscManager(); // uses real retail EU/USA SHA-1s
        DiscManager.DiscState isoState = mgr.inspect(assets, xbeCache, null);
        assertEquals(DiscManager.Status.INVALID, isoState.status, "Unknown XISO must be INVALID, not EU");
        assertTrue(isoState.detail.contains("Unrecognized default.xbe SHA-1"), "Should mention unrecognized SHA-1");
        assertThrows(() -> mgr.prepareForBuild(assets, xbeCache, null), "prepareForBuild must reject unknown XISO");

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

        File iso = new File(assets, "hulk_eu.xiso");
        writeSyntheticXiso(iso, euXbe, 0x00);
        File strayXbe = new File(assets, "default.xbe");
        Files.write(strayXbe.toPath(), euXbe);

        DiscManager.DiscState s1 = mgr.inspect(assets, xbeCache, null);
        assertEquals(DiscManager.Status.READY, s1.status, "ISO with stray preview XBE is READY");
        assertTrue(!strayXbe.exists(), "Stray preview assets/default.xbe removed so game_files.cpp mounts ISO");

        iso.delete();
        Files.write(strayXbe.toPath(), euXbe);
        File rcf = new File(assets, "misc.rcf");
        Files.write(rcf.toPath(), "RCF".getBytes(StandardCharsets.US_ASCII));

        DiscManager.DiscState s2 = mgr.inspect(assets, xbeCache, null);
        assertEquals(DiscManager.Status.READY, s2.status, "Genuine loose extracted game is READY");
        assertTrue(strayXbe.isFile() && rcf.isFile(), "Loose extracted game files preserved");
    }

    private static void testBuildRecompCommandContract(File dir) {
        File bin = new File(dir, "libxbe_recomp.so");
        File cfg = new File(dir, "recomp/config/game_usa.toml");
        File xbe = new File(dir, "xbe_cache/default.xbe");
        File gen = new File(dir, "recomp_work/generated");
        File xdk = new File(dir, "recomp/xdk");

        java.util.List<String> cmd = DiscManager.buildRecompCommand(bin, cfg, xbe, gen, xdk);
        assertEquals(6, cmd.size(), "xbe_recomp command arg count");
        assertEquals(bin.getAbsolutePath(), cmd.get(0), "argv[0] is binary");
        assertEquals(cfg.getAbsolutePath(), cmd.get(1), "args[0] is config.toml");
        assertEquals(xbe.getAbsolutePath(), cmd.get(2), "args[1] must be default.xbe (not generated dir)");
        assertEquals(gen.getAbsolutePath(), cmd.get(3), "args[2] must be generated output dir");
        assertEquals("--xdk", cmd.get(4), "xdk flag");
        assertEquals(xdk.getAbsolutePath(), cmd.get(5), "xdk dir");
    }

    private static void testSelectGeneratedSourcesExcludesHostStubs(File dir) throws Exception {
        deleteRecursive(dir);
        dir.mkdirs();
        Files.write(new File(dir, "x86_func_mapping.cpp").toPath(), "mapping".getBytes(StandardCharsets.US_ASCII));
        Files.write(new File(dir, "x86_recomp.0.cpp").toPath(), "part0".getBytes(StandardCharsets.US_ASCII));
        Files.write(new File(dir, "x86_recomp.1.cpp").toPath(), "part1_longer".getBytes(StandardCharsets.US_ASCII));
        Files.write(new File(dir, "code_stubs.cpp").toPath(), "host_only_stubs".getBytes(StandardCharsets.US_ASCII));
        Files.write(new File(dir, "x86_recomp_shared.h").toPath(), "header".getBytes(StandardCharsets.US_ASCII));

        java.util.List<File> selected = DiscManager.selectGeneratedSources(dir);
        assertEquals(3, selected.size(), "Only mapping + partition .cpp files should be selected");
        for (File f : selected) {
            assertTrue(!f.getName().equals("code_stubs.cpp"), "Host-only code_stubs.cpp must be excluded");
        }
    }

    private static void testLauncherLogSanitizesBoundsAndExports(File dir) throws Exception {
        deleteRecursive(dir);
        File logFile = new File(dir, "logs/launcher.log");
        LauncherLog log = new LauncherLog(logFile, 4096);
        log.startSession("Android 13 (API 33), abi=arm64-v8a");
        log.log("import", "picked content://com.android.externalstorage.documents/document/primary%3Ahulk.xiso by user@example.com");
        log.logCommand("build:recomp", java.util.Arrays.asList(
                "/data/app/~~abc/org.hulkrecompiled/lib/arm64/libxbe_recomp.so",
                "/data/user/0/org.hulkrecompiled/files/recomp/config/game_usa.toml",
                "/data/user/0/org.hulkrecompiled/files/xbe_cache/default.xbe",
                "/data/user/0/org.hulkrecompiled/files/recomp_work/generated"));
        log.logToolFailure("build:recomp", "libxbe_recomp.so", 1,
                "/storage/emulated/0/Android/data/org.hulkrecompiled/files/assets/test.iso: error");

        assertTrue(log.hasLog(), "Log file must exist after failure");
        java.io.ByteArrayOutputStream exported = new java.io.ByteArrayOutputStream();
        log.exportTo(exported);
        String text = new String(exported.toByteArray(), StandardCharsets.UTF_8);

        assertTrue(!text.contains("content://"), "content:// URI must be redacted");
        assertTrue(!text.contains("user@example.com"), "Email must be redacted");
        assertTrue(!text.contains("/data/user/0/"), "User ID path prefix must be sanitized");
        assertTrue(!text.contains("/storage/emulated/0/"), "External storage user prefix must be sanitized");
        assertTrue(text.contains("<redacted-uri>"), "URI placeholder present");
        assertTrue(text.contains("<redacted-email>"), "Email placeholder present");
        assertTrue(text.contains("libxbe_recomp.so exited with code 1"), "Tool failure exit code preserved");
        assertTrue(text.contains("game_usa.toml"), "Useful config filename preserved");

        // Verify size bounding when many lines are written.
        for (int i = 0; i < 120; i++) {
            log.log("build:compile", "unit " + i + " compiled cleanly with padding_0123456789_abcdef");
        }
        assertTrue(logFile.length() <= 4096, "Log file must stay bounded (was " + logFile.length() + ")");
        String bounded = new String(Files.readAllBytes(logFile.toPath()), StandardCharsets.UTF_8);
        assertTrue(bounded.contains("earlier launcher log trimmed"), "Trim marker present after rotation");
        assertTrue(bounded.contains("unit 119"), "Most recent diagnostic lines preserved");
    }

    private static void testLauncherLogExcludesIdentifyingFilenamesAcrossImportAndInspect(File dir) throws Exception {
        deleteRecursive(dir);
        File assets = new File(dir, "assets");
        File xbeCache = new File(dir, "xbe_cache");
        assets.mkdirs();

        String identifyingName = "Alice_Smith_alice@private-corp.com_SecretBackup.xiso.iso";
        assertEquals("xiso", LauncherLog.classifyDiscExtension(identifyingName), "Classify .xiso.iso");
        assertEquals("iso", LauncherLog.classifyDiscExtension("Bob_Private_Backup.iso"), "Classify .iso");
        assertEquals("unknown", LauncherLog.classifyDiscExtension("Charlie_Notes.bin"), "Classify unknown ext");

        File logFile = new File(dir, "logs/launcher.log");
        LauncherLog log = new LauncherLog(logFile);
        log.startSession("Android 13 (API 33), abi=arm64-v8a");

        // Simulate LauncherActivity import start + failure logging (no filename, only ext + expectedBytes + reason code).
        log.log("import", "start ext=" + LauncherLog.classifyDiscExtension(identifyingName) + " expectedBytes=2447180800");
        IOException eaccesEx = new IOException(
                "content://com.android.externalstorage.documents/document/primary%3A" + identifyingName + ": open failed: EACCES (Permission denied)");
        log.log("import", "failed reason=" + LauncherLog.classifyFailureReason(eaccesEx));
        XisoExtractor.InvalidXisoException badHdrEx = new XisoExtractor.InvalidXisoException(
                "Not a valid Xbox XISO image (MICROSOFT*XBOX*MEDIA header not found)");
        log.log("import", "failed reason=" + LauncherLog.classifyFailureReason(badHdrEx));

        // Simulate LauncherActivity inspect logging on an unreadable legacy file with an identifying filename.
        File legacyIso = new File(assets, identifyingName);
        Files.write(legacyIso.toPath(), "DUMMY".getBytes(StandardCharsets.US_ASCII));
        DiscManager mgr = new DiscManager(
                f -> f.getAbsolutePath() + ": open failed: EACCES (Permission denied)",
                DiscManager.RETAIL_REGION_MATCHER);
        DiscManager.DiscState st = mgr.inspect(assets, xbeCache, null);
        log.log("inspect", "status=" + st.status
                + " ext=" + LauncherLog.classifyDiscExtension(st.discFile.getName())
                + " sizeBytes=" + st.sizeBytes
                + " reason=" + LauncherLog.classifyInspectDetail(st));

        java.io.ByteArrayOutputStream exported = new java.io.ByteArrayOutputStream();
        log.exportTo(exported);
        String text = new String(exported.toByteArray(), StandardCharsets.UTF_8);

        assertTrue(!text.contains("Alice"), "Must not leak identifying first name");
        assertTrue(!text.contains("Smith"), "Must not leak identifying last name");
        assertTrue(!text.contains("private-corp"), "Must not leak identifying domain");
        assertTrue(!text.contains("SecretBackup"), "Must not leak identifying filename stem");
        assertTrue(!text.contains("content://"), "Must not leak content URI");
        assertTrue(text.contains("ext=xiso expectedBytes=2447180800"), "Should keep extension and byte count");
        assertTrue(text.contains("failed reason=permission_denied_eacces"), "Should keep EACCES failure code");
        assertTrue(text.contains("failed reason=invalid_xiso_header"), "Should keep invalid XISO header failure code");
        assertTrue(text.contains("status=UNREADABLE ext=xiso"), "Should keep inspect status and extension");
    }

    private static File writeSaveFixture(File dir) throws IOException {
        File saveFile = new File(dir, "hdd/E/UDATA/56550039/save.dat");
        saveFile.getParentFile().mkdirs();
        Files.write(saveFile.toPath(), "USER_SAVE_DATA".getBytes(StandardCharsets.US_ASCII));
        return saveFile;
    }

    private static void verifyWorkingPairAndSaveIntact(
            DiscManager mgr, File assets, File xbeCache, DiscManager.StoredMetadata savedMeta,
            File expectedDisc, String expectedSha1, String expectedRegion, File saveFile) throws Exception {
        assertTrue(expectedDisc.isFile(), "Original disc must still exist");
        assertTrue(saveFile.isFile(), "User save must be untouched");
        assertEquals("USER_SAVE_DATA", new String(Files.readAllBytes(saveFile.toPath()), StandardCharsets.US_ASCII), "Save content untouched");
        DiscManager.DiscState ready = mgr.prepareForBuild(assets, xbeCache, savedMeta);
        assertEquals(DiscManager.Status.READY, ready.status, "Original disc still READY");
        assertEquals(expectedDisc.getName(), ready.discFile.getName(), "Original disc still active");
        assertEquals(expectedRegion, ready.region, "Original region preserved");
        assertEquals(expectedSha1, XisoExtractor.sha1File(ready.xbeFile), "Original cached default.xbe intact");
    }

    private static void assertNoTempFiles(File assets) {
        File[] files = assets.listFiles();
        if (files == null) return;
        for (File f : files) {
            assertTrue(!f.getName().endsWith(".importing.tmp"), "No leftover .importing.tmp file: " + f.getName());
        }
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

    /** Builds a minimal valid Xbox XISO image containing {@code default.xbe} at a non-root BST offset. */
    private static void writeSyntheticXiso(File out, byte[] xbeBytes, int markerByte) throws IOException {
        int sectorSize = 2048;
        int rootSector = 33;
        int xbeSector = 34;
        int xbeSectors = Math.max(1, (xbeBytes.length + sectorSize - 1) / sectorSize);
        byte[] img = new byte[(xbeSector + xbeSectors + 1) * sectorSize];

        byte[] magic = "MICROSOFT*XBOX*MEDIA".getBytes(StandardCharsets.US_ASCII);
        System.arraycopy(magic, 0, img, 0x10000, magic.length);
        ByteBuffer hdr = ByteBuffer.wrap(img, 0x10000, 40).slice().order(ByteOrder.LITTLE_ENDIAN);
        hdr.putInt(20, rootSector);
        hdr.putInt(24, sectorSize);

        // Root directory BST at sector 33:
        //   node 0 (offset 0): "art.rcf" (invalid sector to catch offset bugs), right child at offset 32 (word 8)
        //   node 1 (offset 32): "default.xbe" (sector 34, size xbeBytes.length)
        int dirOff = rootSector * sectorSize;
        byte[] artName = "art.rcf".getBytes(StandardCharsets.US_ASCII);
        ByteBuffer rootEnt = ByteBuffer.wrap(img, dirOff, 14).slice().order(ByteOrder.LITTLE_ENDIAN);
        rootEnt.putShort(0, (short) 0);
        rootEnt.putShort(2, (short) 8);
        rootEnt.putInt(4, 999999);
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

        System.arraycopy(xbeBytes, 0, img, xbeSector * sectorSize, xbeBytes.length);
        img[img.length - 1] = (byte) markerByte;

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
