package org.hulkrecompiled;

import com.android.apksig.ApkVerifier;

import java.io.File;
import java.io.InputStream;
import java.nio.file.Files;
import java.util.Arrays;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;

/** Exercises the launcher's repack and sign code with the actual APK and its bundled assets. */
public final class ApkRepackerTest {
    public static void main(String[] args) throws Exception {
        File baseApk = new File(args[0]);
        File work = new File(args[1]);
        byte[] fixture = {1, 2, 3, 4};
        File gameSo = new File(work, "fixture.so");
        Files.write(gameSo.toPath(), fixture);
        File update = new File(work, "repacked-update.apk");
        String libName = "libHulkRecompiled.so";

        try (ZipFile zip = new ZipFile(baseApk);
             InputStream key = zip.getInputStream(zip.getEntry("assets/preview-signer/key.pk8"));
             InputStream cert = zip.getInputStream(zip.getEntry("assets/preview-signer/cert.der"))) {
            ApkRepacker.repackAndSign(baseApk, gameSo, libName, key, cert, update);
        }

        ApkVerifier.Result original = new ApkVerifier.Builder(baseApk).build().verify();
        // Exercise v2 as well as v3. The app's API 29 minimum normally makes the verifier select v3.
        ApkVerifier.Result repacked = new ApkVerifier.Builder(update)
                .setMinCheckedPlatformVersion(24).build().verify();
        if (!original.isVerified() || !repacked.isVerified() || !repacked.isVerifiedUsingV2Scheme()
                || !repacked.isVerifiedUsingV3Scheme() || original.getSignerCertificates().size() != 1
                || !original.getSignerCertificates().equals(repacked.getSignerCertificates())) {
            throw new AssertionError("Repacked APK must verify with the base APK's signing certificate: "
                    + repacked.getErrors());
        }

        try (ZipFile zip = new ZipFile(update)) {
            ZipEntry library = zip.getEntry("lib/arm64-v8a/" + libName);
            if (library == null || library.getMethod() != ZipEntry.STORED) {
                throw new AssertionError("Missing uncompressed game library");
            }
            try (InputStream data = zip.getInputStream(library)) {
                if (!Arrays.equals(fixture, data.readAllBytes())) {
                    throw new AssertionError("Repacked library bytes differ from the compiled input");
                }
            }
        }
        System.out.println("Repacked APK verifies with the installed APK's certificate and contains the new library.");
    }
}
