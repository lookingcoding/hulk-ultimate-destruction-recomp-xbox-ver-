package org.hulkrecompiled;

import android.app.Activity;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.res.AssetManager;
import android.database.Cursor;
import android.graphics.Color;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.ParcelFileDescriptor;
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
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.nio.channels.FileChannel;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * PC-free Android launcher:
 * 1. Lets the user pick their Xbox .xiso / .iso via Android's file picker (ACTION_OPEN_DOCUMENT).
 * 2. Validates readability, extracts default.xbe into app-private cache, and strictly verifies EU vs USA SHA-1.
 * 3. Runs bundled ARM64 libxbe_recomp.so -> libclang.so -> liblld.so on-device to compile
 *    libHulkRecompiled[USA].so.
 * 4. Repacks and signs the APK with the compiled library (same debug certificate) and prompts
 *    Android's installer to update in-place.
 * 5. Writes a bounded, sanitized plain-text launcher.log that survives failures and can be explicitly
 *    saved or shared by the user.
 */
public class LauncherActivity extends Activity {
    private static final int REQ_PICK_ISO = 1001;
    private static final int REQ_EXPORT_LOG = 1002;
    private static final String PREFS_NAME = "hulk_launcher";

    private final DiscManager discManager = new DiscManager();
    private LauncherLog launcherLog;

    private TextView discStatus;
    private TextView libStatus;
    private TextView progressText;
    private ProgressBar progressBar;
    private Button pickButton;
    private Button buildButton;
    private Button launchButton;
    private Button saveLogButton;
    private Button shareLogButton;

    private volatile boolean busy = false;
    private volatile boolean inspecting = false;
    private boolean hasCompletedInitialInspect = false;
    private DiscManager.DiscState currentDisc = DiscManager.DiscState.none();

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);

        launcherLog = new LauncherLog(ApkFileProvider.logFile(this));
        String abi = (Build.SUPPORTED_ABIS != null && Build.SUPPORTED_ABIS.length > 0) ? Build.SUPPORTED_ABIS[0] : "unknown";
        long freeMb = assetsDir().getUsableSpace() / (1024L * 1024L);
        launcherLog.startSession(String.format(Locale.US,
                "Android %s (API %d), abi=%s, cpus=%d, freeStorage=%d MB, toolchain=%s",
                Build.VERSION.RELEASE, Build.VERSION.SDK_INT, abi,
                Runtime.getRuntime().availableProcessors(), freeMb, hasBundledToolchain()));

        buildUi();
        boolean allowAutoLaunch = !getIntent().getBooleanExtra("show_launcher", false);
        inspectDiscAsync(allowAutoLaunch);
    }

    @Override
    protected void onResume() {
        super.onResume();
        if (hasCompletedInitialInspect && !busy && !inspecting) {
            inspectDiscAsync(false);
        }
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

        LinearLayout logButtons = new LinearLayout(this);
        logButtons.setOrientation(LinearLayout.HORIZONTAL);
        logButtons.setPadding(0, dp(10), 0, 0);

        saveLogButton = new Button(this);
        saveLogButton.setText("Save Log (.log)");
        saveLogButton.setOnClickListener(v -> openSaveLogPicker());
        logButtons.addView(saveLogButton);

        shareLogButton = new Button(this);
        shareLogButton.setText("Share Log");
        LinearLayout.LayoutParams lp3 = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        lp3.leftMargin = dp(10);
        shareLogButton.setLayoutParams(lp3);
        shareLogButton.setOnClickListener(v -> shareLogFile());
        logButtons.addView(shareLogButton);

        root.addView(logButtons);

        TextView pathInfo = new TextView(this);
        File ext = getExternalFilesDir(null);
        pathInfo.setText("App storage: " + (ext != null ? ext.getAbsolutePath() : getFilesDir().getAbsolutePath())
                + "\nLog file: " + launcherLog.file().getAbsolutePath());
        pathInfo.setTextColor(Color.parseColor("#809084"));
        pathInfo.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12);
        pathInfo.setPadding(0, dp(14), 0, 0);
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

    private File xbeCacheDir() {
        File dir = new File(getFilesDir(), "xbe_cache");
        if (!dir.exists()) dir.mkdirs();
        return dir;
    }

    private DiscManager.StoredMetadata loadStoredMetadata() {
        SharedPreferences prefs = getSharedPreferences(PREFS_NAME, MODE_PRIVATE);
        return new DiscManager.StoredMetadata(
                prefs.getString("disc_name", ""),
                prefs.getLong("disc_size", 0L),
                prefs.getLong("disc_mtime", 0L),
                prefs.getString("xbe_sha1", ""),
                prefs.getString("region", ""));
    }

    private void saveStoredMetadata(DiscManager.StoredMetadata meta) {
        getSharedPreferences(PREFS_NAME, MODE_PRIVATE).edit()
                .putString("disc_name", meta.discName)
                .putLong("disc_size", meta.discSize)
                .putLong("disc_mtime", meta.discMtime)
                .putString("xbe_sha1", meta.xbeSha1)
                .putString("region", meta.region)
                .apply();
    }

    private void inspectDiscAsync(boolean allowAutoLaunch) {
        if (inspecting || busy) return;
        inspecting = true;
        refreshStatus();
        new Thread(() -> {
            DiscManager.DiscState state = discManager.inspect(assetsDir(), xbeCacheDir(), loadStoredMetadata());
            String ext = state.discFile != null ? LauncherLog.classifyDiscExtension(state.discFile.getName()) : "none";
            String reason = LauncherLog.classifyInspectDetail(state);
            launcherLog.log("inspect", "status=" + state.status
                    + " ext=" + ext
                    + (state.region.isEmpty() ? "" : " region=" + state.region)
                    + (state.sizeBytes > 0 ? " sizeBytes=" + state.sizeBytes : "")
                    + (reason.isEmpty() ? "" : " reason=" + reason));
            if (state.status == DiscManager.Status.READY) {
                saveStoredMetadata(state.toMetadata());
            }
            runOnUiThread(() -> {
                inspecting = false;
                hasCompletedInitialInspect = true;
                currentDisc = state;
                String lib = findMatchingGameLibrary(state);
                if (allowAutoLaunch && state.status == DiscManager.Status.READY && lib != null) {
                    startGame();
                    return;
                }
                refreshStatus();
            });
        }, "DiscInspect").start();
    }

    private String findMatchingGameLibrary(DiscManager.DiscState state) {
        String dir = getApplicationInfo().nativeLibraryDir;
        if (dir == null || state == null || state.status != DiscManager.Status.READY) return null;
        if ("usa".equals(state.region)) {
            return new File(dir, "libHulkRecompiledUSA.so").isFile() ? "libHulkRecompiledUSA.so" : null;
        }
        if ("eu".equals(state.region)) {
            return new File(dir, "libHulkRecompiled.so").isFile() ? "libHulkRecompiled.so" : null;
        }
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
        boolean ready = currentDisc != null && currentDisc.status == DiscManager.Status.READY;
        if (inspecting && !hasCompletedInitialInspect) {
            discStatus.setText("Disc: Checking storage...");
            discStatus.setTextColor(Color.parseColor("#C8D4CA"));
        } else if (ready) {
            double mb = currentDisc.sizeBytes / (1024.0 * 1024.0);
            String reg = currentDisc.region.toUpperCase(Locale.ROOT);
            discStatus.setText(String.format(Locale.US, "Disc: Ready (%s [%s], %.1f MB)",
                    currentDisc.discFile.getName(), reg, mb));
            discStatus.setTextColor(Color.parseColor("#9CFF8E"));
        } else if (currentDisc != null && currentDisc.status == DiscManager.Status.UNREADABLE) {
            discStatus.setText("Disc: Unreadable (" + currentDisc.discFile.getName() + ")");
            discStatus.setTextColor(Color.parseColor("#FF9E80"));
            if (!busy && !currentDisc.detail.isEmpty()) {
                progressText.setVisibility(View.VISIBLE);
                progressText.setText(currentDisc.detail);
            }
        } else if (currentDisc != null && currentDisc.status == DiscManager.Status.INVALID) {
            discStatus.setText("Disc: Invalid (" + currentDisc.discFile.getName() + ")");
            discStatus.setTextColor(Color.parseColor("#FF9E80"));
            if (!busy && !currentDisc.detail.isEmpty()) {
                progressText.setVisibility(View.VISIBLE);
                progressText.setText(currentDisc.detail);
            }
        } else {
            discStatus.setText("Disc: Not selected yet");
            discStatus.setTextColor(Color.parseColor("#FFD27D"));
        }

        String lib = findMatchingGameLibrary(currentDisc);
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

        boolean hasLog = launcherLog != null && launcherLog.hasLog();
        pickButton.setEnabled(!busy && !inspecting);
        buildButton.setEnabled(!busy && !inspecting && ready && hasBundledToolchain() && lib == null);
        launchButton.setEnabled(!busy && !inspecting && ready && lib != null);
        saveLogButton.setEnabled(!busy && hasLog);
        shareLogButton.setEnabled(!busy && hasLog);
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
        if (busy || inspecting) return;
        Intent intent = new Intent(Intent.ACTION_OPEN_DOCUMENT);
        intent.addCategory(Intent.CATEGORY_OPENABLE);
        intent.setType("*/*");
        startActivityForResult(intent, REQ_PICK_ISO);
    }

    private void openSaveLogPicker() {
        if (busy || launcherLog == null || !launcherLog.hasLog()) return;
        Intent intent = new Intent(Intent.ACTION_CREATE_DOCUMENT);
        intent.addCategory(Intent.CATEGORY_OPENABLE);
        intent.setType("text/plain");
        intent.putExtra(Intent.EXTRA_TITLE, ApkFileProvider.LOG_NAME);
        startActivityForResult(intent, REQ_EXPORT_LOG);
    }

    private void shareLogFile() {
        if (busy || launcherLog == null || !launcherLog.hasLog()) return;
        try {
            Intent share = new Intent(Intent.ACTION_SEND);
            share.setType("text/plain");
            share.putExtra(Intent.EXTRA_SUBJECT, ApkFileProvider.LOG_NAME);
            share.putExtra(Intent.EXTRA_STREAM, ApkFileProvider.logUri());
            share.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
            startActivity(Intent.createChooser(share, "Share launcher log"));
        } catch (Exception e) {
            progressText.setVisibility(View.VISIBLE);
            progressText.setText("Could not open share sheet: " + (e.getMessage() != null ? e.getMessage() : e));
        }
    }

    @Override
    protected void onActivityResult(int requestCode, int resultCode, Intent data) {
        super.onActivityResult(requestCode, resultCode, data);
        if (resultCode != RESULT_OK || data == null || data.getData() == null) {
            return;
        }
        if (requestCode == REQ_PICK_ISO) {
            copyIsoAsync(data.getData());
        } else if (requestCode == REQ_EXPORT_LOG) {
            exportLogAsync(data.getData());
        }
    }

    private void exportLogAsync(Uri destUri) {
        new Thread(() -> {
            try (OutputStream out = getContentResolver().openOutputStream(destUri)) {
                if (out == null) throw new IOException("Could not open destination file");
                launcherLog.exportTo(out);
                runOnUiThread(() -> {
                    progressText.setVisibility(View.VISIBLE);
                    progressText.setText("Saved launcher log (.log).");
                });
            } catch (Exception e) {
                final String msg = e.getMessage() != null ? e.getMessage() : e.toString();
                runOnUiThread(() -> {
                    progressText.setVisibility(View.VISIBLE);
                    progressText.setText("Failed to save log: " + msg);
                });
            }
        }, "ExportLog").start();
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

        final String pickedName = displayName;
        final long expectedBytes = totalBytes;
        launcherLog.log("import", "start ext=" + LauncherLog.classifyDiscExtension(pickedName)
                + " expectedBytes=" + expectedBytes);

        busy = true;
        refreshStatus();
        setProgressUi("Checking " + pickedName + "...", 0, true);

        DiscManager.ImportSource source = new DiscManager.ImportSource() {
            @Override
            public String displayName() {
                return pickedName;
            }

            @Override
            public long sizeBytes() {
                return expectedBytes;
            }

            @Override
            public DiscManager.SeekableHandle openSeekableChannel() throws IOException {
                ParcelFileDescriptor pfd = getContentResolver().openFileDescriptor(uri, "r");
                if (pfd == null) return null;
                FileInputStream fis = new FileInputStream(pfd.getFileDescriptor());
                FileChannel ch = fis.getChannel();
                return new DiscManager.SeekableHandle() {
                    @Override
                    public FileChannel channel() {
                        return ch;
                    }

                    @Override
                    public void close() throws IOException {
                        IOException first = null;
                        try {
                            fis.close();
                        } catch (IOException e) {
                            first = e;
                        }
                        try {
                            pfd.close();
                        } catch (IOException e) {
                            if (first == null) first = e;
                        }
                        if (first != null) throw first;
                    }
                };
            }

            @Override
            public InputStream openInputStream() throws IOException {
                return getContentResolver().openInputStream(uri);
            }
        };

        new Thread(() -> {
            try {
                DiscManager.ImportResult result = discManager.importDisc(
                        assetsDir(), xbeCacheDir(), loadStoredMetadata(), source,
                        (msg, permille, indeterminate) -> setProgressUi(msg, permille, indeterminate));
                saveStoredMetadata(result.state.toMetadata());
                launcherLog.log("import", "ok region=" + result.state.region
                        + " sizeBytes=" + result.state.sizeBytes + " sha1=" + result.state.xbeSha1);

                runOnUiThread(() -> {
                    busy = false;
                    currentDisc = result.state;
                    progressBar.setVisibility(View.GONE);
                    String regionUpper = result.state.region.toUpperCase(Locale.ROOT);
                    progressText.setText("Imported " + result.state.discFile.getName()
                            + " (" + regionUpper + "). Tap '2. Build Game Code' to compile on-device.");
                    refreshStatus();
                });
            } catch (Exception e) {
                final String msg = e.getMessage() != null ? e.getMessage() : e.toString();
                launcherLog.log("import", "failed reason=" + LauncherLog.classifyFailureReason(e));
                DiscManager.DiscState fallback = discManager.inspect(assetsDir(), xbeCacheDir(), loadStoredMetadata());
                runOnUiThread(() -> {
                    busy = false;
                    currentDisc = fallback;
                    progressBar.setVisibility(View.GONE);
                    progressText.setVisibility(View.VISIBLE);
                    progressText.setText("Import failed: " + msg);
                    refreshStatus();
                });
            }
        }, "IsoImport").start();
    }

    private void startOnDeviceBuild() {
        if (busy || inspecting) return;
        busy = true;
        refreshStatus();
        setProgressUi("Preparing on-device compiler...", 0, true);
        launcherLog.log("build", "start");

        new Thread(() -> {
            File work = new File(getFilesDir(), "recomp_work");
            try {
                DiscManager.DiscState readyState = discManager.prepareForBuild(
                        assetsDir(), xbeCacheDir(), loadStoredMetadata());
                saveStoredMetadata(readyState.toMetadata());

                File xbe = readyState.xbeFile;
                boolean isUsa = "usa".equals(readyState.region);
                String libName = isUsa ? "libHulkRecompiledUSA.so" : "libHulkRecompiled.so";
                launcherLog.log("build:prepare", "region=" + readyState.region
                        + " lib=" + libName + " xbeBytes=" + xbe.length());

                // 1. Extract bundled headers, XDK sigs, and configs from APK assets/recomp/
                setProgressUi("Extracting recompiler configs & headers...", 40, true);
                File recompDir = new File(getFilesDir(), "recomp");
                deleteRecursive(recompDir);
                copyAssetDir("recomp", recompDir);

                deleteRecursive(work);
                work.mkdirs();
                File genDir = new File(work, "generated");
                File objDir = new File(work, "obj");
                genDir.mkdirs();
                objDir.mkdirs();

                File srcConfig = new File(recompDir, isUsa ? "config/game_usa.toml" : "config/game.toml");
                File xdkDir = new File(recompDir, "xdk");

                String nativeDir = getApplicationInfo().nativeLibraryDir;
                File xbeRecompBin = new File(nativeDir, "libxbe_recomp.so");
                File clangBin = new File(nativeDir, "libclang.so");
                File lldBin = new File(nativeDir, "liblld.so");

                // 2. Run xbe_recomp on-device: xbe_recomp <config.toml> <xbe_path> <out_dir> --xdk <xdk_dir>
                setProgressUi("Step 1/4: Recompiling default.xbe to C++...", 80, true);
                List<String> recompCmd = DiscManager.buildRecompCommand(xbeRecompBin, srcConfig, xbe, genDir, xdkDir);
                runTool("build:recomp", work, nativeDir, recompCmd, true);

                // 3. Compile generated game-code translation units (x86_func_mapping.cpp + x86_recomp.*.cpp;
                //    excludes host-only code_stubs.cpp).
                List<File> genFiles = DiscManager.selectGeneratedSources(genDir);
                if (genFiles.isEmpty()) {
                    throw new IllegalStateException("xbe_recomp produced no game-code C++ files");
                }

                File incDir = new File(recompDir, "include");
                File freestandingDir = new File(recompDir, "include/cpu/freestanding");
                File tablesHeader = new File(recompDir, "hulk-android-tables.h");

                int totalUnits = genFiles.size();
                AtomicInteger completed = new AtomicInteger(0);
                int workers = Math.max(1, Math.min(2, Runtime.getRuntime().availableProcessors() / 2));
                launcherLog.log("build:compile", "units=" + totalUnits + " workers=" + workers);
                ExecutorService pool = Executors.newFixedThreadPool(workers);
                List<Future<File>> futures = new ArrayList<>(totalUnits);

                for (int idx = 0; idx < totalUnits; idx++) {
                    final File cpp = genFiles.get(idx);
                    final boolean logCmd = (idx == 0);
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
                        runTool("build:compile", work, nativeDir, cmd, logCmd);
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
                launcherLog.log("build:compile", "completed " + objs.size() + " object files");

                // 4. Link libHulkRecompiled[USA].so with liblld.so
                setProgressUi("Step 3/4: Linking " + libName + "...", 880, true);
                File rsp = new File(work, "objects.rsp");
                StringBuilder rspText = new StringBuilder();
                for (File o : objs) rspText.append(o.getAbsolutePath()).append('\n');
                try (FileOutputStream fos = new FileOutputStream(rsp)) {
                    fos.write(rspText.toString().getBytes(StandardCharsets.UTF_8));
                }

                File outSo = new File(work, libName);
                runTool("build:link", work, nativeDir, Arrays.asList(
                        lldBin.getAbsolutePath(),
                        "-flavor", "gnu",
                        "-shared",
                        "-z", "max-page-size=16384",
                        "--allow-shlib-undefined",
                        "-o", outSo.getAbsolutePath(),
                        "@" + rsp.getAbsolutePath()), true);
                launcherLog.log("build:link", "linked " + libName + " sizeBytes=" + outSo.length());

                // Clean up intermediate .cpp/.o to reclaim space before repacking APK
                deleteRecursive(genDir);
                deleteRecursive(objDir);

                // 5. Repack & sign APK with official apksig v1+v2+v3
                setProgressUi("Step 4/4: Repacking & signing APK...", 940, true);
                File baseApk = new File(getApplicationInfo().sourceDir);
                File signedApk = ApkFileProvider.apkFile(this);
                launcherLog.log("build:repack", "repacking and signing APK");
                try (InputStream key = getAssets().open("preview-signer/key.pk8");
                     InputStream cert = getAssets().open("preview-signer/cert.der")) {
                    ApkRepacker.repackAndSign(baseApk, outSo, libName, key, cert, signedApk);
                }
                launcherLog.log("build:repack", "signedApkBytes=" + signedApk.length());
                deleteRecursive(work);

                runOnUiThread(() -> {
                    busy = false;
                    currentDisc = readyState;
                    progressBar.setVisibility(View.GONE);
                    progressText.setText("Done! Tap 'Update' in the Android installer prompt to finish setup.");
                    refreshStatus();
                    promptApkInstall();
                });
            } catch (Exception e) {
                deleteRecursive(work);
                final String msg = e.getMessage() != null ? e.getMessage() : e.toString();
                launcherLog.log("build", "failed: " + msg);
                DiscManager.DiscState refreshed = discManager.inspect(assetsDir(), xbeCacheDir(), loadStoredMetadata());
                runOnUiThread(() -> {
                    busy = false;
                    currentDisc = refreshed;
                    progressBar.setVisibility(View.GONE);
                    progressText.setVisibility(View.VISIBLE);
                    progressText.setText("Build failed: " + msg);
                    refreshStatus();
                });
            }
        }, "OnDeviceBuild").start();
    }

    private void promptApkInstall() {
        launcherLog.log("install", "prompting PackageInstaller for in-place update");
        Intent install = new Intent(Intent.ACTION_VIEW);
        install.setDataAndType(ApkFileProvider.apkUri(), "application/vnd.android.package-archive");
        install.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION | Intent.FLAG_ACTIVITY_NEW_TASK);
        startActivity(install);
    }

    private void runTool(String stage, File cwd, String nativeDir, List<String> cmd, boolean logCmd) throws Exception {
        if (logCmd) {
            launcherLog.logCommand(stage, cmd);
        }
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
        String toolName = new File(cmd.get(0)).getName();
        if (code != 0) {
            if (!logCmd) {
                launcherLog.logCommand(stage, cmd);
            }
            launcherLog.logToolFailure(stage, toolName, code, tail.toString());
            throw new IOException(toolName + " exited " + code + ": " + tail.toString().trim());
        }
        if (logCmd && "build:recomp".equals(stage) && tail.length() > 0) {
            launcherLog.log(stage, toolName + " exited 0");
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
        launcherLog.log("launch", "starting MainActivity region=" + (currentDisc != null ? currentDisc.region : ""));
        Intent intent = new Intent(this, MainActivity.class);
        startActivity(intent);
        finish();
    }
}
