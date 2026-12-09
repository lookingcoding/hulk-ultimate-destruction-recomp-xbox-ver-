package org.hulkrecompiled;

import android.app.Activity;
import android.content.Intent;
import android.content.res.AssetManager;
import android.database.Cursor;
import android.graphics.Color;
import android.net.Uri;
import android.os.Bundle;
import android.provider.OpenableColumns;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.View;
import android.widget.Button;
import android.widget.LinearLayout;
import android.widget.ProgressBar;
import android.widget.ScrollView;
import android.widget.TextView;

import java.io.BufferedReader;
import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * PC-free Android launcher:
 * 1. Lets the user pick their Xbox .xiso / .iso via Android's file picker (ACTION_OPEN_DOCUMENT).
 * 2. Extracts default.xbe, detects EU vs USA by SHA-1.
 * 3. Runs bundled ARM64 libxbe_recomp.so -> libclang.so -> liblld.so on-device to compile
 *    libHulkRecompiled[USA].so.
 * 4. Repacks and signs the APK with the compiled library (same debug keystore) and prompts
 *    Android's installer to update in-place.
 * 5. Once both disc and compiled library are installed, launches straight into MainActivity (SDL3).
 */
public class LauncherActivity extends Activity {
    private static final int REQ_PICK_ISO = 1001;
    private static final String SHA1_EU = "8e4f5b90c59f10ffb8094862f7f6e6a7a7d76fd0";
    private static final String SHA1_USA = "d5e7da38af1c3acbf6babe2b11a3e4c849a33362";

    private TextView discStatus;
    private TextView libStatus;
    private TextView progressText;
    private ProgressBar progressBar;
    private Button pickButton;
    private Button buildButton;
    private Button launchButton;

    private volatile boolean busy = false;
    private String detectedRegion = ""; // "eu" or "usa"

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);

        detectedRegion = getSharedPreferences("hulk_launcher", MODE_PRIVATE).getString("region", "");
        File disc = findExistingDisc();
        String lib = findMatchingGameLibrary();
        if (disc != null && lib != null && !getIntent().getBooleanExtra("show_launcher", false)) {
            startGame();
            return;
        }

        buildUi();
        refreshStatus();
    }

    private void buildUi() {
        ScrollView scroll = new ScrollView(this);
        scroll.setFillViewport(true);
        scroll.setBackgroundColor(Color.parseColor("#111613"));

        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setGravity(Gravity.CENTER_VERTICAL);
        int pad = dp(28);
        root.setPadding(pad, dp(20), pad, dp(20));

        TextView title = new TextView(this);
        title.setText("Hulk Recompiled (Android)");
        title.setTextColor(Color.parseColor("#7CFF6B"));
        title.setTextSize(TypedValue.COMPLEX_UNIT_SP, 24);
        root.addView(title);

        TextView subtitle = new TextView(this);
        subtitle.setText("1. Select your Xbox .xiso / .iso   2. Compile on-device (one-time)   3. Tap Update & Play");
        subtitle.setTextColor(Color.parseColor("#C8D4CA"));
        subtitle.setTextSize(TypedValue.COMPLEX_UNIT_SP, 14);
        subtitle.setPadding(0, dp(6), 0, dp(16));
        root.addView(subtitle);

        discStatus = new TextView(this);
        discStatus.setTextSize(TypedValue.COMPLEX_UNIT_SP, 15);
        discStatus.setPadding(0, dp(4), 0, dp(4));
        root.addView(discStatus);

        libStatus = new TextView(this);
        libStatus.setTextSize(TypedValue.COMPLEX_UNIT_SP, 14);
        libStatus.setPadding(0, dp(4), 0, dp(14));
        root.addView(libStatus);

        progressBar = new ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal);
        progressBar.setMax(1000);
        progressBar.setVisibility(View.GONE);
        root.addView(progressBar);

        progressText = new TextView(this);
        progressText.setTextColor(Color.parseColor("#DCE6DE"));
        progressText.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13);
        progressText.setPadding(0, dp(4), 0, dp(12));
        progressText.setVisibility(View.GONE);
        root.addView(progressText);

        LinearLayout buttons = new LinearLayout(this);
        buttons.setOrientation(LinearLayout.HORIZONTAL);

        pickButton = new Button(this);
        pickButton.setText("1. Select ISO / XISO");
        pickButton.setOnClickListener(v -> openIsoPicker());
        buttons.addView(pickButton);

        buildButton = new Button(this);
        buildButton.setText("2. Build Game Code");
        LinearLayout.LayoutParams lp1 = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        lp1.leftMargin = dp(10);
        buildButton.setLayoutParams(lp1);
        buildButton.setOnClickListener(v -> startOnDeviceBuild());
        buttons.addView(buildButton);

        launchButton = new Button(this);
        launchButton.setText("Launch Game");
        LinearLayout.LayoutParams lp2 = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        lp2.leftMargin = dp(10);
        launchButton.setLayoutParams(lp2);
        launchButton.setOnClickListener(v -> startGame());
        buttons.addView(launchButton);

        root.addView(buttons);

        TextView pathInfo = new TextView(this);
        File ext = getExternalFilesDir(null);
        pathInfo.setText("App storage: " + (ext != null ? ext.getAbsolutePath() : getFilesDir().getAbsolutePath()));
        pathInfo.setTextColor(Color.parseColor("#809084"));
        pathInfo.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12);
        pathInfo.setPadding(0, dp(16), 0, 0);
        root.addView(pathInfo);

        scroll.addView(root);
        setContentView(scroll);
    }

    private int dp(int value) {
        return Math.round(TypedValue.applyDimension(
                TypedValue.COMPLEX_UNIT_DIP, value, getResources().getDisplayMetrics()));
    }

    private File assetsDir() {
        File base = getExternalFilesDir(null);
        if (base == null) base = getFilesDir();
        File dir = new File(base, "assets");
        if (!dir.exists()) dir.mkdirs();
        return dir;
    }

    private File findExistingDisc() {
        File dir = assetsDir();
        File[] files = dir.listFiles();
        if (files != null) {
            for (File f : files) {
                if (!f.isFile()) continue;
                String low = f.getName().toLowerCase(Locale.ROOT);
                if (low.endsWith(".xiso") || low.endsWith(".iso")) return f;
            }
        }
        File xbe = new File(dir, "default.xbe");
        return xbe.isFile() ? xbe : null;
    }

    private String findMatchingGameLibrary() {
        String dir = getApplicationInfo().nativeLibraryDir;
        if (dir == null) return null;
        if ("usa".equals(detectedRegion)) {
            return new File(dir, "libHulkRecompiledUSA.so").isFile() ? "libHulkRecompiledUSA.so" : null;
        }
        if ("eu".equals(detectedRegion)) {
            return new File(dir, "libHulkRecompiled.so").isFile() ? "libHulkRecompiled.so" : null;
        }
        if (new File(dir, "libHulkRecompiledUSA.so").isFile()) return "libHulkRecompiledUSA.so";
        if (new File(dir, "libHulkRecompiled.so").isFile()) return "libHulkRecompiled.so";
        return null;
    }

    private boolean hasBundledToolchain() {
        String dir = getApplicationInfo().nativeLibraryDir;
        if (dir == null) return false;
        return new File(dir, "libxbe_recomp.so").isFile()
                && new File(dir, "libclang.so").isFile()
                && new File(dir, "liblld.so").isFile();
    }

    private void refreshStatus() {
        File disc = findExistingDisc();
        if (disc != null) {
            double mb = disc.length() / (1024.0 * 1024.0);
            String reg = detectedRegion.isEmpty() ? "" : (" [" + detectedRegion.toUpperCase(Locale.ROOT) + "]");
            discStatus.setText(String.format(Locale.US, "Disc: Ready (%s%s, %.1f MB)", disc.getName(), reg, mb));
            discStatus.setTextColor(Color.parseColor("#9CFF8E"));
        } else {
            discStatus.setText("Disc: Not selected yet");
            discStatus.setTextColor(Color.parseColor("#FFD27D"));
        }

        String lib = findMatchingGameLibrary();
        if (lib != null) {
            libStatus.setText("Game code: Ready (" + lib + ")");
            libStatus.setTextColor(Color.parseColor("#9CFF8E"));
        } else if (hasBundledToolchain()) {
            libStatus.setText("Game code: Needs one-time on-device compile (takes a few minutes)");
            libStatus.setTextColor(Color.parseColor("#FFD27D"));
        } else {
            libStatus.setText("Game code: Missing (on-device toolchain not bundled in this build)");
            libStatus.setTextColor(Color.parseColor("#FF9E80"));
        }

        pickButton.setEnabled(!busy);
        buildButton.setEnabled(!busy && disc != null && hasBundledToolchain() && lib == null);
        launchButton.setEnabled(!busy && disc != null && lib != null);
    }

    private void setProgressUi(String text, int permille, boolean indeterminate) {
        runOnUiThread(() -> {
            progressBar.setVisibility(View.VISIBLE);
            progressBar.setIndeterminate(indeterminate);
            if (!indeterminate) progressBar.setProgress(Math.max(0, Math.min(1000, permille)));
            progressText.setVisibility(View.VISIBLE);
            progressText.setText(text);
        });
    }

    private void openIsoPicker() {
        if (busy) return;
        Intent intent = new Intent(Intent.ACTION_OPEN_DOCUMENT);
        intent.addCategory(Intent.CATEGORY_OPENABLE);
        intent.setType("*/*");
        startActivityForResult(intent, REQ_PICK_ISO);
    }

    @Override
    protected void onActivityResult(int requestCode, int resultCode, Intent data) {
        super.onActivityResult(requestCode, resultCode, data);
        if (requestCode != REQ_PICK_ISO || resultCode != RESULT_OK || data == null || data.getData() == null) {
            return;
        }
        copyIsoAsync(data.getData());
    }

    private void copyIsoAsync(Uri uri) {
        String displayName = "game.xiso";
        long totalBytes = -1;
        try (Cursor c = getContentResolver().query(uri, null, null, null, null)) {
            if (c != null && c.moveToFirst()) {
                int nameIdx = c.getColumnIndex(OpenableColumns.DISPLAY_NAME);
                if (nameIdx >= 0 && c.getString(nameIdx) != null) displayName = c.getString(nameIdx);
                int sizeIdx = c.getColumnIndex(OpenableColumns.SIZE);
                if (sizeIdx >= 0 && !c.isNull(sizeIdx)) totalBytes = c.getLong(sizeIdx);
            }
        } catch (Exception ignored) {
        }

        String safeName = displayName.replaceAll("[^A-Za-z0-9._-]", "_");
        String low = safeName.toLowerCase(Locale.ROOT);
        if (!low.endsWith(".xiso") && !low.endsWith(".iso")) safeName = safeName + ".xiso";
        final String targetName = safeName;
        final long expectedBytes = totalBytes;

        busy = true;
        refreshStatus();
        setProgressUi("Copying " + targetName + "...", 0, expectedBytes <= 0);

        new Thread(() -> {
            File dir = assetsDir();
            File tmp = new File(dir, targetName + ".tmp");
            File dest = new File(dir, targetName);
            try {
                File[] existing = dir.listFiles();
                if (existing != null) {
                    for (File f : existing) {
                        String n = f.getName().toLowerCase(Locale.ROOT);
                        if (n.endsWith(".xiso") || n.endsWith(".iso") || n.endsWith(".tmp") || n.equals("default.xbe")) {
                            f.delete();
                        }
                    }
                }

                try (InputStream in = getContentResolver().openInputStream(uri);
                     OutputStream out = new FileOutputStream(tmp)) {
                    if (in == null) throw new IllegalStateException("Could not open selected file");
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
                                setProgressUi(String.format(Locale.US, "Copying %s: %.1f / %.1f MB",
                                        targetName, mb, expectedBytes / (1024.0 * 1024.0)), perm, false);
                            } else {
                                setProgressUi(String.format(Locale.US, "Copying %s: %.1f MB", targetName, mb), 0, true);
                            }
                        }
                    }
                    out.flush();
                }

                if (!tmp.renameTo(dest)) throw new IllegalStateException("Could not finalize " + dest.getName());

                setProgressUi("Checking Xbox disc header & region...", 1000, true);
                File xbe = new File(dir, "default.xbe");
                String sha1 = XisoExtractor.extractDefaultXbeAndSha1(dest, xbe);
                String region = SHA1_USA.equalsIgnoreCase(sha1) ? "usa"
                        : SHA1_EU.equalsIgnoreCase(sha1) ? "eu" : "";
                if (region.isEmpty()) {
                    throw new IllegalStateException("Unrecognized default.xbe SHA-1: " + sha1
                            + " (expected EU or USA Hulk Ultimate Destruction)");
                }
                detectedRegion = region;
                getSharedPreferences("hulk_launcher", MODE_PRIVATE).edit().putString("region", region).apply();

                runOnUiThread(() -> {
                    busy = false;
                    progressBar.setVisibility(View.GONE);
                    progressText.setText("Imported " + dest.getName() + " (" + region.toUpperCase(Locale.ROOT)
                            + "). Tap '2. Build Game Code' to compile on-device.");
                    refreshStatus();
                });
            } catch (Exception e) {
                tmp.delete();
                final String msg = e.getMessage() != null ? e.getMessage() : e.toString();
                runOnUiThread(() -> {
                    busy = false;
                    progressBar.setVisibility(View.GONE);
                    progressText.setText("Import failed: " + msg);
                    refreshStatus();
                });
            }
        }, "IsoImport").start();
    }

    private void startOnDeviceBuild() {
        if (busy) return;
        busy = true;
        refreshStatus();
        setProgressUi("Preparing on-device compiler...", 0, true);

        new Thread(() -> {
            File work = new File(getFilesDir(), "recomp_work");
            try {
                File assets = assetsDir();
                File xbe = new File(assets, "default.xbe");
                if (!xbe.isFile()) {
                    File iso = findExistingDisc();
                    if (iso == null) throw new IllegalStateException("No Xbox ISO found");
                    setProgressUi("Extracting default.xbe from ISO...", 20, true);
                    String sha1 = XisoExtractor.extractDefaultXbeAndSha1(iso, xbe);
                    detectedRegion = SHA1_USA.equalsIgnoreCase(sha1) ? "usa" : "eu";
                    getSharedPreferences("hulk_launcher", MODE_PRIVATE).edit().putString("region", detectedRegion).apply();
                } else if (detectedRegion.isEmpty()) {
                    String sha1 = XisoExtractor.sha1File(xbe);
                    detectedRegion = SHA1_USA.equalsIgnoreCase(sha1) ? "usa" : "eu";
                    getSharedPreferences("hulk_launcher", MODE_PRIVATE).edit().putString("region", detectedRegion).apply();
                }

                boolean isUsa = "usa".equals(detectedRegion);
                String libName = isUsa ? "libHulkRecompiledUSA.so" : "libHulkRecompiled.so";

                // 1. Extract bundled headers, XDK sigs, configs, and debug keystore from APK assets/recomp/
                setProgressUi("Extracting recompiler configs & headers...", 40, true);
                File recompDir = new File(getFilesDir(), "recomp");
                deleteRecursive(recompDir);
                copyAssetDir("recomp", recompDir);

                // Prepare working tree expected by config/game*.toml (assets/default.xbe or assets/usa/default.xbe)
                deleteRecursive(work);
                work.mkdirs();
                File genDir = new File(work, "generated");
                File objDir = new File(work, "obj");
                genDir.mkdirs();
                objDir.mkdirs();

                // Rewrite config xbe path to point directly at our extracted default.xbe
                File srcConfig = new File(recompDir, isUsa ? "config/game_usa.toml" : "config/game.toml");
                File runConfig = new File(work, "game.toml");
                rewriteConfigXbePath(srcConfig, runConfig, xbe.getAbsolutePath());

                String nativeDir = getApplicationInfo().nativeLibraryDir;
                File xbeRecompBin = new File(nativeDir, "libxbe_recomp.so");
                File clangBin = new File(nativeDir, "libclang.so");
                File lldBin = new File(nativeDir, "liblld.so");

                // 2. Run xbe_recomp on-device
                setProgressUi("Step 1/4: Recompiling default.xbe to C++...", 80, true);
                runTool(work, nativeDir, Arrays.asList(
                        xbeRecompBin.getAbsolutePath(),
                        runConfig.getAbsolutePath(),
                        genDir.getAbsolutePath(),
                        "--xdk", new File(recompDir, "xdk").getAbsolutePath()));

                // 3. Compile all generated C++ files with libclang.so (2 parallel workers to keep RAM safe on phones)
                File[] genFiles = genDir.listFiles((d, name) -> name.endsWith(".cpp"));
                if (genFiles == null || genFiles.length == 0) {
                    throw new IllegalStateException("xbe_recomp produced no C++ files");
                }
                Arrays.sort(genFiles, Comparator.comparingLong(File::length).reversed());

                File incDir = new File(recompDir, "include");
                File freestandingDir = new File(recompDir, "include/cpu/freestanding");
                File tablesHeader = new File(recompDir, "hulk-android-tables.h");

                int totalUnits = genFiles.length;
                AtomicInteger completed = new AtomicInteger(0);
                int workers = Math.max(1, Math.min(2, Runtime.getRuntime().availableProcessors() / 2));
                ExecutorService pool = Executors.newFixedThreadPool(workers);
                List<Future<File>> futures = new ArrayList<>(totalUnits);

                for (File cpp : genFiles) {
                    futures.add(pool.submit(() -> {
                        File obj = new File(objDir, cpp.getName() + ".o");
                        List<String> cmd = new ArrayList<>();
                        cmd.add(clangBin.getAbsolutePath());
                        cmd.add("-target");
                        cmd.add("aarch64-linux-android29");
                        cmd.add("-O1");
                        cmd.add("-std=c++20");
                        cmd.add("-fsigned-char");
                        cmd.add("-fno-strict-aliasing");
                        cmd.add("-fPIC");
                        cmd.add("-fvisibility=default");
                        cmd.add("-nostdinc");
                        cmd.add("-nostdinc++");
                        cmd.add("-w");
                        cmd.add("-I");
                        cmd.add(incDir.getAbsolutePath());
                        cmd.add("-isystem");
                        cmd.add(freestandingDir.getAbsolutePath());
                        cmd.add("-I");
                        cmd.add(genDir.getAbsolutePath());
                        if (cpp.getName().equals("x86_func_mapping.cpp") || cpp.getName().equals("code_tables.cpp")) {
                            cmd.add("-include");
                            cmd.add(tablesHeader.getAbsolutePath());
                        }
                        cmd.add("-c");
                        cmd.add(cpp.getAbsolutePath());
                        cmd.add("-o");
                        cmd.add(obj.getAbsolutePath());
                        runTool(work, nativeDir, cmd);
                        int done = completed.incrementAndGet();
                        int perm = 100 + (done * 750) / totalUnits;
                        setProgressUi("Step 2/4: Compiling game code (" + done + " / " + totalUnits + ")...", perm, false);
                        return obj;
                    }));
                }

                List<File> objs = new ArrayList<>(totalUnits);
                try {
                    for (Future<File> f : futures) objs.add(f.get());
                } finally {
                    pool.shutdownNow();
                }

                // 4. Link libHulkRecompiled[USA].so with liblld.so
                setProgressUi("Step 3/4: Linking " + libName + "...", 880, true);
                File rsp = new File(work, "objects.rsp");
                StringBuilder rspText = new StringBuilder();
                for (File o : objs) rspText.append(o.getAbsolutePath()).append('\n');
                try (FileOutputStream fos = new FileOutputStream(rsp)) {
                    fos.write(rspText.toString().getBytes(StandardCharsets.UTF_8));
                }

                File outSo = new File(work, libName);
                runTool(work, nativeDir, Arrays.asList(
                        lldBin.getAbsolutePath(),
                        "-flavor", "gnu",
                        "-shared",
                        "-z", "max-page-size=16384",
                        "--allow-shlib-undefined",
                        "-o", outSo.getAbsolutePath(),
                        "@" + rsp.getAbsolutePath()));

                // Clean up intermediate .cpp/.o to reclaim space before repacking APK
                deleteRecursive(genDir);
                deleteRecursive(objDir);

                // 5. Repack & sign APK with official apksig v1+v2+v3
                setProgressUi("Step 4/4: Repacking & signing APK...", 940, true);
                File baseApk = new File(getApplicationInfo().sourceDir);
                File keystore = new File(recompDir, "hulk-debug.keystore");
                File signedApk = ApkFileProvider.apkFile(this);
                ApkRepacker.repackAndSign(baseApk, outSo, libName, keystore, signedApk);
                deleteRecursive(work);

                runOnUiThread(() -> {
                    busy = false;
                    progressBar.setVisibility(View.GONE);
                    progressText.setText("Done! Tap 'Update' in the Android installer prompt to finish setup.");
                    refreshStatus();
                    promptApkInstall();
                });
            } catch (Exception e) {
                deleteRecursive(work);
                final String msg = e.getMessage() != null ? e.getMessage() : e.toString();
                runOnUiThread(() -> {
                    busy = false;
                    progressBar.setVisibility(View.GONE);
                    progressText.setText("Build failed: " + msg);
                    refreshStatus();
                });
            }
        }, "OnDeviceBuild").start();
    }

    private void promptApkInstall() {
        Intent install = new Intent(Intent.ACTION_VIEW);
        install.setDataAndType(ApkFileProvider.apkUri(), "application/vnd.android.package-archive");
        install.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION | Intent.FLAG_ACTIVITY_NEW_TASK);
        startActivity(install);
    }

    private void runTool(File cwd, String nativeDir, List<String> cmd) throws Exception {
        ProcessBuilder pb = new ProcessBuilder(cmd);
        pb.directory(cwd);
        pb.redirectErrorStream(true);
        pb.environment().put("LD_LIBRARY_PATH", nativeDir);
        pb.environment().put("TMPDIR", getCacheDir().getAbsolutePath());
        Process proc = pb.start();
        StringBuilder tail = new StringBuilder();
        try (BufferedReader br = new BufferedReader(new InputStreamReader(proc.getInputStream(), StandardCharsets.UTF_8))) {
            String line;
            while ((line = br.readLine()) != null) {
                if (tail.length() > 4000) tail.delete(0, tail.length() - 2000);
                tail.append(line).append('\n');
            }
        }
        int code = proc.waitFor();
        if (code != 0) {
            throw new IOException(new File(cmd.get(0)).getName() + " exited " + code + ": " + tail.toString().trim());
        }
    }

    private void rewriteConfigXbePath(File src, File dst, String xbePath) throws IOException {
        StringBuilder out = new StringBuilder();
        try (BufferedReader br = new BufferedReader(new InputStreamReader(new java.io.FileInputStream(src), StandardCharsets.UTF_8))) {
            String line;
            boolean replaced = false;
            while ((line = br.readLine()) != null) {
                if (!replaced && line.trim().startsWith("path =")) {
                    out.append("path = \"").append(xbePath.replace("\\", "\\\\")).append("\"\n");
                    replaced = true;
                } else {
                    out.append(line).append('\n');
                }
            }
        }
        try (FileOutputStream fos = new FileOutputStream(dst)) {
            fos.write(out.toString().getBytes(StandardCharsets.UTF_8));
        }
    }

    private void copyAssetDir(String assetPath, File dstDir) throws IOException {
        AssetManager am = getAssets();
        String[] children = am.list(assetPath);
        if (children == null || children.length == 0) {
            dstDir.getParentFile().mkdirs();
            try (InputStream in = am.open(assetPath); OutputStream out = new FileOutputStream(dstDir)) {
                byte[] buf = new byte[64 * 1024];
                int n;
                while ((n = in.read(buf)) > 0) out.write(buf, 0, n);
            }
            return;
        }
        dstDir.mkdirs();
        for (String child : children) {
            copyAssetDir(assetPath + "/" + child, new File(dstDir, child));
        }
    }

    private void deleteRecursive(File f) {
        if (f == null || !f.exists()) return;
        File[] children = f.listFiles();
        if (children != null) {
            for (File c : children) deleteRecursive(c);
        }
        f.delete();
    }

    private void startGame() {
        Intent intent = new Intent(this, MainActivity.class);
        startActivity(intent);
        finish();
    }
}
