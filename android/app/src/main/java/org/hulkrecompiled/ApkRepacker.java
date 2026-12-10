package org.hulkrecompiled;

import com.android.apksig.ApkSigner;

import java.io.BufferedOutputStream;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.security.KeyFactory;
import java.security.PrivateKey;
import java.security.cert.CertificateFactory;
import java.security.cert.X509Certificate;
import java.security.spec.PKCS8EncodedKeySpec;
import java.util.Collections;
import java.util.Enumeration;
import java.util.zip.CRC32;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;
import java.util.zip.ZipOutputStream;

/**
 * Repacks the currently installed APK with a freshly compiled {@code lib/arm64-v8a/libHulkRecompiled[USA].so},
 * keeping {@code resources.arsc} and {@code lib/*.so} uncompressed and aligned, then signs with APK Signature
 * Scheme v1+v2+v3 using the bundled preview identity so Android allows an in-place update.
 */
final class ApkRepacker {
    private ApkRepacker() {}

    static void repackAndSign(File baseApk, File gameSo, String soEntryName, InputStream keyDer,
                              InputStream certDer, File signedOut) throws Exception {
        ByteArrayOutputStream keyBytes = new ByteArrayOutputStream();
        byte[] keyBuffer = new byte[4096];
        int count;
        while ((count = keyDer.read(keyBuffer)) != -1) {
            keyBytes.write(keyBuffer, 0, count);
        }
        PrivateKey key = KeyFactory.getInstance("RSA").generatePrivate(new PKCS8EncodedKeySpec(keyBytes.toByteArray()));
        X509Certificate cert = (X509Certificate) CertificateFactory.getInstance("X.509").generateCertificate(certDer);
        ApkSigner.SignerConfig signerConfig = new ApkSigner.SignerConfig.Builder("hulkdebug", key,
                Collections.singletonList(cert)).build();

        File unsignedApk = new File(signedOut.getParentFile(), "hulk-repacked-unsigned.apk");
        if (unsignedApk.exists()) unsignedApk.delete();

        String targetEntry = "lib/arm64-v8a/" + soEntryName;
        try (ZipFile inZip = new ZipFile(baseApk);
             CountingOutputStream cos = new CountingOutputStream(new BufferedOutputStream(new FileOutputStream(unsignedApk), 256 * 1024));
             ZipOutputStream zos = new ZipOutputStream(cos)) {
            zos.setLevel(6);

            Enumeration<? extends ZipEntry> entries = inZip.entries();
            byte[] buf = new byte[256 * 1024];
            while (entries.hasMoreElements()) {
                ZipEntry e = entries.nextElement();
                String name = e.getName();
                // Strip old signatures and any old copy of the game .so we are replacing
                if (name.startsWith("META-INF/") && (name.endsWith(".SF") || name.endsWith(".RSA")
                        || name.endsWith(".DSA") || name.endsWith(".EC") || name.equals("META-INF/MANIFEST.MF"))) {
                    continue;
                }
                if (name.equals(targetEntry)) continue;

                boolean keepStored = e.getMethod() == ZipEntry.STORED
                        || name.equals("resources.arsc")
                        || name.endsWith(".so");
                if (keepStored) {
                    int align = name.endsWith(".so") ? 16384 : 4;
                    writeStoredFromZip(inZip, e, cos, zos, align, buf);
                } else {
                    ZipEntry outE = new ZipEntry(name);
                    outE.setMethod(ZipEntry.DEFLATED);
                    zos.putNextEntry(outE);
                    try (InputStream is = inZip.getInputStream(e)) {
                        int n;
                        while ((n = is.read(buf)) > 0) zos.write(buf, 0, n);
                    }
                    zos.closeEntry();
                }
            }

            // Inject the newly compiled game library uncompressed and 16 KB aligned
            writeStoredFile(gameSo, targetEntry, cos, zos, 16384, buf);
        }

        if (signedOut.exists()) signedOut.delete();
        ApkSigner signer = new ApkSigner.Builder(Collections.singletonList(signerConfig))
                .setInputApk(unsignedApk)
                .setOutputApk(signedOut)
                .setV1SigningEnabled(true)
                .setV2SigningEnabled(true)
                .setV3SigningEnabled(true)
                .setMinSdkVersion(29)
                .build();
        signer.sign();
        unsignedApk.delete();
    }

    private static void writeStoredFromZip(ZipFile inZip, ZipEntry src, CountingOutputStream cos,
                                           ZipOutputStream zos, int align, byte[] buf) throws IOException {
        long size = src.getSize();
        long crcVal = src.getCrc();
        if (size < 0 || crcVal < 0) {
            CRC32 crc = new CRC32();
            size = 0;
            try (InputStream is = inZip.getInputStream(src)) {
                int n;
                while ((n = is.read(buf)) > 0) {
                    crc.update(buf, 0, n);
                    size += n;
                }
            }
            crcVal = crc.getValue();
        }
        zos.flush();
        ZipEntry outE = new ZipEntry(src.getName());
        outE.setMethod(ZipEntry.STORED);
        outE.setSize(size);
        outE.setCompressedSize(size);
        outE.setCrc(crcVal);
        setAlignmentPadding(outE, cos.count, align);
        zos.putNextEntry(outE);
        try (InputStream is = inZip.getInputStream(src)) {
            int n;
            while ((n = is.read(buf)) > 0) zos.write(buf, 0, n);
        }
        zos.closeEntry();
    }

    private static void writeStoredFile(File file, String entryName, CountingOutputStream cos,
                                        ZipOutputStream zos, int align, byte[] buf) throws IOException {
        CRC32 crc = new CRC32();
        long size = 0;
        try (InputStream is = new FileInputStream(file)) {
            int n;
            while ((n = is.read(buf)) > 0) {
                crc.update(buf, 0, n);
                size += n;
            }
        }
        zos.flush();
        ZipEntry outE = new ZipEntry(entryName);
        outE.setMethod(ZipEntry.STORED);
        outE.setSize(size);
        outE.setCompressedSize(size);
        outE.setCrc(crc.getValue());
        setAlignmentPadding(outE, cos.count, align);
        zos.putNextEntry(outE);
        try (InputStream is = new FileInputStream(file)) {
            int n;
            while ((n = is.read(buf)) > 0) zos.write(buf, 0, n);
        }
        zos.closeEntry();
    }

    private static void setAlignmentPadding(ZipEntry entry, long currentOffset, int align) {
        if (align <= 1) return;
        int nameBytes = entry.getName().getBytes(StandardCharsets.UTF_8).length;
        long dataOffset = currentOffset + 30L + nameBytes;
        int rem = (int) (dataOffset % align);
        if (rem != 0) {
            int pad = align - rem;
            entry.setExtra(new byte[pad]);
        }
    }

    private static final class CountingOutputStream extends OutputStream {
        private final OutputStream delegate;
        long count = 0;

        CountingOutputStream(OutputStream delegate) {
            this.delegate = delegate;
        }

        @Override
        public void write(int b) throws IOException {
            delegate.write(b);
            count++;
        }

        @Override
        public void write(byte[] b, int off, int len) throws IOException {
            delegate.write(b, off, len);
            count += len;
        }

        @Override
        public void flush() throws IOException {
            delegate.flush();
        }

        @Override
        public void close() throws IOException {
            delegate.close();
        }
    }
}
