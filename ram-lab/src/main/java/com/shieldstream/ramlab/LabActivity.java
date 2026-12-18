package com.shieldstream.ramlab;

import android.app.Activity;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.os.StatFs;
import android.view.Gravity;
import android.view.WindowManager;
import android.widget.LinearLayout;
import android.widget.Button;
import android.widget.TextView;
import androidx.media3.common.MediaItem;
import androidx.media3.common.PlaybackException;
import androidx.media3.common.Player;
import androidx.media3.exoplayer.ExoPlayer;
import androidx.media3.datasource.DefaultHttpDataSource;
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory;
import androidx.media3.ui.PlayerView;
import java.io.*;
import java.util.Locale;

public final class LabActivity extends Activity {
    private final Handler main = new Handler(Looper.getMainLooper());
    private final Object processLock = new Object();
    private volatile int generation;
    private Process child;
    private ExoPlayer player;
    private PlayerView view;
    private TextView status;
    private String engineStatus = "Preparando vídeo de prueba...";
    private String error = "";
    private long position;
    private String selected = "sintel";
    private String movie = "Sintel";
    private String source = "";
    private long baseline;
    private final Runnable ticker = new Runnable() {
        @Override public void run() {
            long now = freeMiB();
            long seconds = player == null ? position / 1000 : player.getCurrentPosition() / 1000;
            status.setText(String.format(Locale.ROOT, "%s  |  %d s  |  Disco libre: %d MiB (inicio: %d)\n%s",
                    error.isEmpty() ? "Internet: " + movie : error, seconds, now, baseline, engineStatus + "\n" + source));
            main.postDelayed(this, 1000);
        }
    };

    @Override public void onCreate(Bundle b) {
        super.onCreate(b);
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        LinearLayout choices = new LinearLayout(this);
        Button sintel = new Button(this);
        sintel.setText("Sintel");
        sintel.setOnClickListener(v -> choose("sintel", "Sintel"));
        Button tears = new Button(this);
        tears.setText("Tears of Steel");
        tears.setOnClickListener(v -> choose("tears", "Tears of Steel"));
        choices.addView(sintel);
        choices.addView(tears);
        TextView credit = new TextView(this);
        credit.setText("© Blender Foundation · CC BY 3.0");
        credit.setGravity(Gravity.CENTER_VERTICAL);
        choices.addView(credit);
        root.addView(choices);
        view = new PlayerView(this);
        view.setUseController(true);
        view.setControllerShowTimeoutMs(3500);
        root.addView(view, new LinearLayout.LayoutParams(-1, 0, 1));
        status = new TextView(this);
        status.setTextSize(15);
        status.setGravity(Gravity.CENTER_HORIZONTAL);
        status.setPadding(16, 8, 16, 12);
        root.addView(status, new LinearLayout.LayoutParams(-1, -2));
        setContentView(root);
        view.requestFocus();
    }

    private long freeMiB() {
        return new StatFs(getFilesDir().getAbsolutePath()).getAvailableBytes() / (1024*1024);
    }

    @Override public void onStart() {
        super.onStart();
        begin();
    }

    private void choose(String id, String label) {
        stopEngine();
        selected = id;
        movie = label;
        position = 0;
        begin();
    }

    private void begin() {
        final int g = ++generation;
        final String id = selected;
        error = "";
        source = "";
        engineStatus = "Preparando motor RAM...";
        baseline = freeMiB();
        main.removeCallbacks(ticker);
        main.post(ticker);
        new Thread(() -> runEngine(g, id), "ram-lab-engine").start();
    }

    private void runEngine(int g, String id) {
        Process p = null;
        File tmp = new File(getFilesDir(), "sample-" + g + ".torrent");
        try {
            try (InputStream in = getAssets().open(id + ".torrent");
                 OutputStream out = new FileOutputStream(tmp)) {
                byte[] buf = new byte[8192];
                for (int n; (n = in.read(buf)) >= 0;) {
                    if (g != generation) return;
                    out.write(buf, 0, n);
                }
            }
            File work = new File(getCacheDir(), "lab");
            if (!work.isDirectory() && !work.mkdirs()) throw new IOException("Directorio de prueba");
            File executable = new File(getApplicationInfo().nativeLibraryDir, "libbambi_ram_lab.so");
            // Start the executable from the installed read-only native library directory.
            synchronized (processLock) {
                if (g != generation) return;
                p = new ProcessBuilder(executable.getAbsolutePath(), tmp.getAbsolutePath(), work.getAbsolutePath(), "remote")
                        .directory(work).redirectErrorStream(true).start();
                child = p;
            }
            final long initial = freeMiB();
            main.post(() -> { if (g == generation) baseline = initial; });
            try (BufferedReader reader = new BufferedReader(new InputStreamReader(p.getInputStream()))) {
                String line;
                while ((line = reader.readLine()) != null && g == generation) {
                    if (line.startsWith("READY http://127.0.0.1:")) {
                        final String url = line.substring(6);
                        main.post(() -> { if (g == generation) play(url); });
                    } else if (line.startsWith("SOURCE ")) {
                        final String info = line.substring(7);
                        main.post(() -> { if (g == generation) source = info; });
                    } else if (line.startsWith("METRICS ")) {
                        final String[] parts = line.split(" ");
                        if (parts.length == 5) {
                            final String text = "Caché RAM: "+mib(parts[1])+" MiB | Pico: "+mib(parts[2])
                                    +" MiB | Heap motor: "+mib(parts[3])+" MiB | Peers: "+parts[4].substring(6);
                            main.post(() -> { if (g == generation) engineStatus = text; });
                        }
                    } else if (line.startsWith("FAIL ")) {
                        final String fail = line.contains("no remote data") ? "Sin datos P2P en 100 s: prueba otra película" : "Motor detenido por protección de memoria";
                        main.post(() -> { if (g == generation) error = fail; });
                    }
                }
            }
            if (g == generation) main.post(() -> { if (g == generation && error.isEmpty()) error = "El motor se ha cerrado"; });
        } catch (Exception e) {
            final String message = e.getClass().getSimpleName() + ": " + e.getMessage();
            main.post(() -> { if (g == generation) error = message; });
        } finally {
            tmp.delete();
            if (p != null) p.destroy();
            synchronized (processLock) { if (child == p) child = null; }
        }
    }

    private static long mib(String field) {
        try { return Long.parseLong(field.substring(field.indexOf('=') + 1)) / (1024*1024); }
        catch (RuntimeException e) { return -1; }
    }

    private void play(String url) {
        if (player != null) return;
        player = new ExoPlayer.Builder(this)
                .setMediaSourceFactory(new DefaultMediaSourceFactory(this).setDataSourceFactory(
                    new DefaultHttpDataSource.Factory().setConnectTimeoutMs(10000).setReadTimeoutMs(30000)))
                .build();
        view.setPlayer(player);
        player.addListener(new Player.Listener() {
            @Override public void onPlayerError(PlaybackException e) { error = e.getErrorCodeName(); }
            @Override public void onPlaybackStateChanged(int s) {
                if (s == Player.STATE_ENDED) engineStatus = "Vídeo terminado";
            }
        });
        player.setMediaItem(MediaItem.fromUri(url), position);
        player.prepare();
        player.play();
    }

    @Override public void onStop() {
        stopEngine();
        super.onStop();
    }

    private void stopEngine() {
        ++generation;
        main.removeCallbacks(ticker);
        if (player != null) {
            position = player.getCurrentPosition();
            view.setPlayer(null);
            player.release();
            player = null;
        }
        synchronized (processLock) {
            if (child != null) {
                child.destroy();
                child = null;
            }
        }
    }
}
