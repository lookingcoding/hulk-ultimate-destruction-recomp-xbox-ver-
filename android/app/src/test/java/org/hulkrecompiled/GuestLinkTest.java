package org.hulkrecompiled;

import java.io.File;
import java.nio.charset.StandardCharsets;

/** Run the launcher link step with a host NDK linker and the extracted APK inputs. */
public final class GuestLinkTest {
    public static void main(String[] args) throws Exception {
        File work = new File(args[0]);
        for (boolean usa : new boolean[]{false, true}) {
            File output = new File(work, usa ? "usa.so" : "eu.so");
            Process link = new ProcessBuilder(GuestLink.command(new File(args[1]),
                    new File(work, "objects.rsp"), output, new File(work, "lib/arm64-v8a"),
                    new File(work, "assets/recomp"), usa)).directory(work).inheritIO().start();
            if (link.waitFor() != 0) throw new AssertionError("Guest link failed for " + output);
            Process inspect = new ProcessBuilder(args[2], "-d", output.getAbsolutePath()).start();
            String tags = new String(inspect.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
            if (inspect.waitFor() != 0 || !tags.contains(usa ? "[libmain_usa.so]" : "[libmain.so]")
                    || tags.contains(usa ? "[libmain.so]" : "[libmain_usa.so]")
                    || tags.contains(".stub") || !tags.contains("[libm.so]") || !tags.contains("[libc.so]")) {
                throw new AssertionError("Unexpected guest dependencies for " + output + "\n" + tags);
            }
            System.out.println("Guest link passed for " + output.getName());
        }
    }
}
