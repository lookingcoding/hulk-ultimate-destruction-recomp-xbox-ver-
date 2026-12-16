package org.hulkrecompiled;

import java.io.File;
import java.util.Arrays;
import java.util.List;

/** The on-device linker and the packaged-APK smoke test use this same command. */
final class GuestLink {
    private GuestLink() {}

    static List<String> command(File lld, File objects, File output, File nativeDir,
                                File recompDir, boolean usa) {
        File link = new File(recompDir, "link");
        return Arrays.asList(lld.getAbsolutePath(), "-flavor", "gnu", "-shared",
                "-z", "max-page-size=16384", "-z", "defs", "--exclude-libs=ALL",
                "-o", output.getAbsolutePath(), "@" + objects.getAbsolutePath(),
                new File(nativeDir, usa ? "libmain_usa.so" : "libmain.so").getAbsolutePath(),
                new File(link, "libunwind.a").getAbsolutePath(),
                new File(link, "builtins.a").getAbsolutePath(),
                new File(link, "libm.stub").getAbsolutePath(),
                new File(link, "libc.stub").getAbsolutePath(),
                new File(link, "libdl.stub").getAbsolutePath());
    }
}
