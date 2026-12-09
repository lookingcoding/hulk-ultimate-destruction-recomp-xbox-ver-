package org.hulkrecompiled;

import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.RandomAccessFile;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.Locale;

/**
 * Extracts {@code default.xbe} from an original Xbox XISO (or Redump-offset ISO) and computes its SHA-1.
 */
final class XisoExtractor {
    private static final byte[] MAGIC = "MICROSOFT*XBOX*MEDIA".getBytes(StandardCharsets.US_ASCII);
    private static final long[] BASE_OFFSETS = { 0L, 0x18300000L, 0xFD90000L, 0x2080000L };

    private XisoExtractor() {}

    static String extractDefaultXbeAndSha1(File isoFile, File outXbe) throws Exception {
        try (RandomAccessFile raf = new RandomAccessFile(isoFile, "r")) {
            long fileLen = raf.length();
            long base = -1;
            byte[] hdr = new byte[40];
            for (long candidate : BASE_OFFSETS) {
                if (candidate + 0x10028L > fileLen) continue;
                raf.seek(candidate + 0x10000L);
                raf.readFully(hdr);
                if (matchesMagic(hdr)) {
                    base = candidate;
                    break;
                }
            }
            if (base < 0) {
                throw new IOException("Not a valid Xbox XISO image (MICROSOFT*XBOX*MEDIA header not found)");
            }

            ByteBuffer bb = ByteBuffer.wrap(hdr).order(ByteOrder.LITTLE_ENDIAN);
            long rootSector = bb.getInt(20) & 0xFFFFFFFFL;
            int rootSize = bb.getInt(24);
            if (rootSector == 0 || rootSize <= 0 || rootSize > 16 * 1024 * 1024) {
                throw new IOException("Invalid XISO root directory (sector=" + rootSector + ", size=" + rootSize + ")");
            }

            byte[] rootDir = new byte[rootSize];
            raf.seek(base + rootSector * 2048L);
            raf.readFully(rootDir);

            long[] found = findEntry(rootDir, 0, "default.xbe");
            if (found == null) {
                throw new IOException("default.xbe not found in XISO root directory");
            }
            long xbeSector = found[0];
            long xbeSize = found[1];
            if (xbeSize <= 0 || base + xbeSector * 2048L + xbeSize > fileLen) {
                throw new IOException("Invalid default.xbe extent in XISO");
            }

            File tmp = new File(outXbe.getParentFile(), outXbe.getName() + ".tmp");
            MessageDigest md = MessageDigest.getInstance("SHA-1");
            raf.seek(base + xbeSector * 2048L);
            try (FileOutputStream out = new FileOutputStream(tmp)) {
                byte[] buf = new byte[128 * 1024];
                long remaining = xbeSize;
                while (remaining > 0) {
                    int want = (int) Math.min(buf.length, remaining);
                    int n = raf.read(buf, 0, want);
                    if (n <= 0) throw new IOException("Unexpected EOF while reading default.xbe from XISO");
                    out.write(buf, 0, n);
                    md.update(buf, 0, n);
                    remaining -= n;
                }
            }
            if (outXbe.exists()) outXbe.delete();
            if (!tmp.renameTo(outXbe)) {
                throw new IOException("Failed to write " + outXbe.getAbsolutePath());
            }
            return toHex(md.digest());
        }
    }

    static String sha1File(File file) throws Exception {
        MessageDigest md = MessageDigest.getInstance("SHA-1");
        try (RandomAccessFile raf = new RandomAccessFile(file, "r")) {
            byte[] buf = new byte[128 * 1024];
            int n;
            while ((n = raf.read(buf)) > 0) {
                md.update(buf, 0, n);
            }
        }
        return toHex(md.digest());
    }

    private static boolean matchesMagic(byte[] hdr) {
        for (int i = 0; i < MAGIC.length; i++) {
            if (hdr[i] != MAGIC[i]) return false;
        }
        return true;
    }

    private static long[] findEntry(byte[] dir, int offset, String targetLower) {
        int steps = 0;
        while (offset >= 0 && offset + 14 <= dir.length && steps++ < 65536) {
            int left = ((dir[offset] & 0xFF) | ((dir[offset + 1] & 0xFF) << 8)) * 4;
            int right = ((dir[offset + 2] & 0xFF) | ((dir[offset + 3] & 0xFF) << 8)) * 4;
            int nameLen = dir[offset + 13] & 0xFF;
            if (offset + 14 + nameLen > dir.length) return null;
            String name = new String(dir, offset + 14, nameLen, StandardCharsets.US_ASCII).toLowerCase(Locale.ROOT);
            int cmp = targetLower.compareTo(name);
            if (cmp == 0) {
                ByteBuffer bb = ByteBuffer.wrap(dir, offset, 14).order(ByteOrder.LITTLE_ENDIAN);
                long sector = bb.getInt(4) & 0xFFFFFFFFL;
                long size = bb.getInt(8) & 0xFFFFFFFFL;
                return new long[] { sector, size };
            }
            if (cmp < 0) {
                if (left == 0) return null;
                offset = left;
            } else {
                if (right == 0) return null;
                offset = right;
            }
        }
        return null;
    }

    private static String toHex(byte[] bytes) {
        StringBuilder sb = new StringBuilder(bytes.length * 2);
        for (byte b : bytes) {
            sb.append(Character.forDigit((b >> 4) & 0xF, 16));
            sb.append(Character.forDigit(b & 0xF, 16));
        }
        return sb.toString();
    }
}
