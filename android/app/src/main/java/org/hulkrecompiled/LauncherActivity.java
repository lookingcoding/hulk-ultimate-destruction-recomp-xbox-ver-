package org.hulkrecompiled;

import android.app.Activity;
import android.content.Intent;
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

import java.io.File;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.util.Locale;

/**
 * First-run Android launcher that lets the player pick their Xbox .xiso/.iso via Android's
 * Storage Access Framework (ACTION_OPEN_DOCUMENT) and copies it into app external storage
 * ({@code getExternalFilesDir(null)/assets/}) before handing off to {@link MainActivity} (SDL3).
 *
 * <p>Once both a disc image and a bundled {@code libHulkRecompiled[USA].so} are present, the
 * launcher jumps straight into the game. All in-game menus and settings remain the port's native
 * Dolly frontend.
 */
public class LauncherActivity extends Activity {
    private static final int REQ_PICK_ISO = 1001;

    private TextView discStatus;
    private TextView libStatus;
    private TextView progressText;
    private ProgressBar progressBar;
    private Button pickButton;
    private Button launchButton;
    private volatile boolean copying = false;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);

        File disc = findExistingDisc();
        String lib = findGameLibrary();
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
        title.setText("Hulk Recompiled (Android Preview)");
        title.setTextColor(Color.parseColor("#7CFF6B"));
        title.setTextSize(TypedValue.COMPLEX_UNIT_SP, 24);
        root.addView(title);

        TextView subtitle = new TextView(this);
        subtitle.setText("Select your own Xbox .xiso / .iso disc image to copy it into app storage.");
        subtitle.setTextColor(Color.parseColor("#C8D4CA"));
        subtitle.setTextSize(TypedValue.COMPLEX_UNIT_SP, 14);
        subtitle.setPadding(0, dp(6), 0, dp(18));
        root.addView(subtitle);

        discStatus = new TextView(this);
        discStatus.setTextSize(TypedValue.COMPLEX_UNIT_SP, 15);
        discStatus.setPadding(0, dp(4), 0, dp(4));
        root.addView(discStatus);

        libStatus = new TextView(this);
        libStatus.setTextSize(TypedValue.COMPLEX_UNIT_SP, 14);
        libStatus.setPadding(0, dp(4), 0, dp(16));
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
        pickButton.setText("Select ISO / XISO");
        pickButton.setOnClickListener(v -> openIsoPicker());
        buttons.addView(pickButton);

        launchButton = new Button(this);
        launchButton.setText("Launch Game");
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        lp.leftMargin = dp(12);
        launchButton.setLayoutParams(lp);
        launchButton.setOnClickListener(v -> startGame());
        buttons.addView(launchButton);

        root.addView(buttons);

        TextView pathInfo = new TextView(this);
        File ext = getExternalFilesDir(null);
        pathInfo.setText("App storage: " + (ext != null ? ext.getAbsolutePath() : getFilesDir().getAbsolutePath()));
        pathInfo.setTextColor(Color.parseColor("#809084"));
        pathInfo.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12);
        pathInfo.setPadding(0, dp(18), 0, 0);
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
        File xbe = new File(dir, "default.xbe");
        if (xbe.isFile()) return xbe;
        File[] files = dir.listFiles();
        if (files == null) return null;
        for (File f : files) {
            if (!f.isFile()) continue;
            String low = f.getName().toLowerCase(Locale.ROOT);
            if (low.endsWith(".xiso") || low.endsWith(".iso")) return f;
        }
        return null;
    }

    private String findGameLibrary() {
        String dir = getApplicationInfo().nativeLibraryDir;
        if (dir == null) return null;
        String[] names = { "libHulkRecompiled.so", "libHulkRecompiledUSA.so" };
        for (String name : names) {
            if (new File(dir, name).isFile()) return name;
        }
        return null;
    }

    private void refreshStatus() {
        File disc = findExistingDisc();
        if (disc != null) {
            double mb = disc.length() / (1024.0 * 1024.0);
            discStatus.setText(String.format(Locale.US, "Disc: Ready (%s, %.1f MB)", disc.getName(), mb));
            discStatus.setTextColor(Color.parseColor("#9CFF8E"));
        } else {
            discStatus.setText("Disc: Not selected yet");
            discStatus.setTextColor(Color.parseColor("#FFD27D"));
        }

        String lib = findGameLibrary();
        if (lib != null) {
            libStatus.setText("Game code library: Ready (" + lib + ")");
            libStatus.setTextColor(Color.parseColor("#9CFF8E"));
        } else {
            libStatus.setText(
                    "Game code library: Missing (Android 10+ requires libHulkRecompiled.so to be built on PC "
                            + "with android/tools/build-game-so and packed into the APK)");
            libStatus.setTextColor(Color.parseColor("#FF9E80"));
        }

        pickButton.setEnabled(!copying);
        launchButton.setEnabled(!copying && disc != null);
    }

    private void openIsoPicker() {
        if (copying) return;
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
        if (!low.endsWith(".xiso") && !low.endsWith(".iso")) {
            safeName = safeName + ".xiso";
        }
        final String targetName = safeName;
        final long expectedBytes = totalBytes;

        copying = true;
        progressBar.setVisibility(View.VISIBLE);
        progressBar.setIndeterminate(expectedBytes <= 0);
        progressBar.setProgress(0);
        progressText.setVisibility(View.VISIBLE);
        progressText.setText("Copying " + targetName + "...");
        refreshStatus();

        new Thread(() -> {
            File dir = assetsDir();
            File tmp = new File(dir, targetName + ".tmp");
            File dest = new File(dir, targetName);
            try {
                // Remove previous disc images so the runtime does not see two ISOs at once.
                File[] existing = dir.listFiles();
                if (existing != null) {
                    for (File f : existing) {
                        String n = f.getName().toLowerCase(Locale.ROOT);
                        if (n.endsWith(".xiso") || n.endsWith(".iso") || n.endsWith(".tmp")) {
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
                            final long cBytes = copied;
                            runOnUiThread(() -> updateCopyProgress(targetName, cBytes, expectedBytes));
                        }
                    }
                    out.flush();
                }

                if (!tmp.renameTo(dest)) {
                    throw new IllegalStateException("Could not finalize " + dest.getName());
                }

                runOnUiThread(() -> {
                    copying = false;
                    progressBar.setVisibility(View.GONE);
                    progressText.setText("Imported " + dest.getName() + " successfully.");
                    refreshStatus();
                });
            } catch (Exception e) {
                tmp.delete();
                final String msg = e.getMessage() != null ? e.getMessage() : e.toString();
                runOnUiThread(() -> {
                    copying = false;
                    progressBar.setVisibility(View.GONE);
                    progressText.setText("Import failed: " + msg);
                    refreshStatus();
                });
            }
        }, "IsoImport").start();
    }

    private void updateCopyProgress(String name, long copied, long total) {
        double copiedMb = copied / (1024.0 * 1024.0);
        if (total > 0) {
            int permille = (int) Math.min(1000L, (copied * 1000L) / total);
            progressBar.setIndeterminate(false);
            progressBar.setProgress(permille);
            double totalMb = total / (1024.0 * 1024.0);
            progressText.setText(String.format(Locale.US, "Copying %s: %.1f / %.1f MB", name, copiedMb, totalMb));
        } else {
            progressText.setText(String.format(Locale.US, "Copying %s: %.1f MB", name, copiedMb));
        }
    }

    private void startGame() {
        Intent intent = new Intent(this, MainActivity.class);
        startActivity(intent);
        finish();
    }
}
