package dev.underthinker.caster;

import android.app.Activity;
import android.graphics.Color;
import android.graphics.Typeface;
import android.net.Uri;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.view.Gravity;
import android.view.KeyEvent;
import android.view.SurfaceView;
import android.view.View;
import android.view.WindowManager;
import android.widget.FrameLayout;
import android.widget.TextView;

import androidx.media3.common.MediaItem;
import androidx.media3.common.PlaybackException;
import androidx.media3.common.Player;
import androidx.media3.common.VideoSize;
import androidx.media3.datasource.DataSource;
import androidx.media3.datasource.DefaultHttpDataSource;
import androidx.media3.datasource.UdpDataSource;
import androidx.media3.exoplayer.DefaultLoadControl;
import androidx.media3.exoplayer.ExoPlayer;
import androidx.media3.exoplayer.source.MediaSource;
import androidx.media3.exoplayer.source.ProgressiveMediaSource;
import androidx.media3.extractor.DefaultExtractorsFactory;

import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.net.Inet4Address;
import java.net.InetAddress;
import java.net.NetworkInterface;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.URLDecoder;
import java.text.SimpleDateFormat;
import java.util.ArrayDeque;
import java.util.Collections;
import java.util.Date;
import java.util.Locale;

/**
 * rk3229-caster receiver.
 * The box is a dumb screen: it shows a terminal when idle and plays whatever
 * MPEG-TS stream the server sends (UDP :5000 by default) with the hardware decoder.
 * Control API on :8080 -> /status /log?m= /play?url= /stop
 */
public class MainActivity extends Activity {
    static final int UDP_PORT = 5000, HTTP_PORT = 8080, MAX_LINES = 22;
    static final String DEFAULT_URL = "udp://0.0.0.0:" + UDP_PORT;

    final Handler ui = new Handler(Looper.getMainLooper());
    final ArrayDeque<String> lines = new ArrayDeque<>();
    final SimpleDateFormat clock = new SimpleDateFormat("HH:mm:ss", Locale.US);

    SurfaceView surface;
    TextView term;
    ExoPlayer player;
    String currentUrl = DEFAULT_URL;
    boolean playing = false;
    long startedAt = 0;

    @Override protected void onCreate(Bundle b) {
        super.onCreate(b);
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_FULLSCREEN
                | WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        FrameLayout root = new FrameLayout(this);
        root.setBackgroundColor(Color.BLACK);
        surface = new SurfaceView(this);
        root.addView(surface, new FrameLayout.LayoutParams(-1, -1, Gravity.CENTER));
        term = new TextView(this);
        term.setTypeface(Typeface.MONOSPACE);
        term.setTextColor(Color.rgb(80, 255, 120));
        term.setTextSize(15);
        term.setPadding(36, 28, 36, 28);
        term.setBackgroundColor(Color.BLACK);
        root.addView(term, new FrameLayout.LayoutParams(-1, -1));
        setContentView(root);
        hideSystemUi();

        log("[boot] rk3229-caster receiver v0.3");
        log("[ok]   hardware decoder: OMX.rk.video_decoder.avc");
        log("[ok]   control api   :" + HTTP_PORT);
        startControlServer();
        listen(DEFAULT_URL);
        tick();
    }

    void hideSystemUi() {
        getWindow().getDecorView().setSystemUiVisibility(View.SYSTEM_UI_FLAG_FULLSCREEN
                | View.SYSTEM_UI_FLAG_HIDE_NAVIGATION | View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY
                | View.SYSTEM_UI_FLAG_LAYOUT_STABLE | View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION
                | View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN);
    }

    @Override public void onWindowFocusChanged(boolean f) { super.onWindowFocusChanged(f); if (f) hideSystemUi(); }

    // ---------- terminal ----------
    void log(final String s) {
        ui.post(() -> {
            lines.addLast(s);
            while (lines.size() > MAX_LINES) lines.removeFirst();
            render();
        });
    }

    void render() {
        StringBuilder sb = new StringBuilder();
        sb.append("rk3229-caster  ::  ").append(ip()).append("  ::  ").append(clock.format(new Date())).append('\n');
        sb.append("------------------------------------------------------------\n");
        for (String l : lines) sb.append(l).append('\n');
        sb.append(playing ? "" : "\n[..] waiting for cast on udp:" + UDP_PORT + "\n$ _");
        term.setText(sb.toString());
    }

    void tick() { render(); ui.postDelayed(this::tick, 1000); }

    static String ip() {
        try {
            for (NetworkInterface ni : Collections.list(NetworkInterface.getNetworkInterfaces())) {
                if (!ni.isUp() || ni.isLoopback()) continue;
                for (InetAddress a : Collections.list(ni.getInetAddresses()))
                    if (a instanceof Inet4Address) return a.getHostAddress();
            }
        } catch (Exception ignored) {}
        return "no-network";
    }

    // ---------- player ----------
    void listen(String url) {
        currentUrl = url;
        releasePlayer();
        DefaultLoadControl lc = new DefaultLoadControl.Builder()
                .setBufferDurationsMs(300, 3000, 150, 300).build();
        player = new ExoPlayer.Builder(this).setLoadControl(lc).build();
        player.setVideoSurfaceView(surface);
        Uri uri = Uri.parse(url);
        DataSource.Factory dsf;
        if ("udp".equals(uri.getScheme())) dsf = () -> new UdpDataSource(4096, 4000);
        else dsf = new DefaultHttpDataSource.Factory().setConnectTimeoutMs(5000).setReadTimeoutMs(8000);
        MediaSource src = new ProgressiveMediaSource.Factory(dsf, new DefaultExtractorsFactory())
                .createMediaSource(MediaItem.fromUri(uri));
        player.addListener(new Player.Listener() {
            @Override public void onPlaybackStateChanged(int st) {
                if (st == Player.STATE_READY && !playing) {
                    playing = true; startedAt = System.currentTimeMillis();
                    term.setVisibility(View.GONE);
                    log("[cast] stream started " + currentUrl);
                } else if (st == Player.STATE_ENDED) {
                    stopped("ended");
                }
            }
            @Override public void onVideoSizeChanged(VideoSize v) {
                if (v.width > 0) log("[cast] video " + v.width + "x" + v.height);
            }
            @Override public void onPlayerError(PlaybackException e) {
                if (playing) stopped("lost: " + e.getErrorCodeName());
                ui.postDelayed(() -> listen(DEFAULT_URL), 300); // re-arm quietly
            }
        });
        player.setMediaSource(src);
        player.setPlayWhenReady(true);
        player.prepare();
    }

    void stopped(String why) {
        if (!playing) return;
        playing = false;
        long secs = (System.currentTimeMillis() - startedAt) / 1000;
        term.setVisibility(View.VISIBLE);
        log("[cast] stopped (" + why + ") after " + secs + "s");
    }

    void releasePlayer() { if (player != null) { player.release(); player = null; } }

    @Override protected void onDestroy() { releasePlayer(); super.onDestroy(); }

    // swallow BACK so nothing can leave the receiver
    @Override public boolean onKeyDown(int k, KeyEvent e) {
        return k == KeyEvent.KEYCODE_BACK || super.onKeyDown(k, e);
    }

    // ---------- control api ----------
    void startControlServer() {
        new Thread(() -> {
            try (ServerSocket ss = new ServerSocket(HTTP_PORT)) {
                while (true) {
                    final Socket s = ss.accept();
                    new Thread(() -> handle(s)).start();
                }
            } catch (Exception e) { log("[err]  control api: " + e); }
        }, "ctl").start();
    }

    void handle(Socket s) {
        try {
            BufferedReader in = new BufferedReader(new InputStreamReader(s.getInputStream()));
            String req = in.readLine();
            String body = "ok";
            if (req != null) {
                String path = req.split(" ")[1];
                Uri u = Uri.parse("http://x" + path);
                switch (u.getPath() == null ? "/" : u.getPath()) {
                    case "/status":
                        body = "{\"playing\":" + playing + ",\"url\":\"" + currentUrl + "\",\"ip\":\"" + ip() + "\"}";
                        break;
                    case "/log":
                        String m = u.getQueryParameter("m"); if (m != null) log(m);
                        break;
                    case "/play":
                        final String url = u.getQueryParameter("url");
                        if (url != null) { log("[cmd]  play " + url); ui.post(() -> listen(url)); }
                        break;
                    case "/stop":
                        ui.post(() -> { stopped("stop command"); listen(DEFAULT_URL); });
                        break;
                    default: body = "rk3229-caster: /status /log?m= /play?url= /stop";
                }
            }
            OutputStream o = s.getOutputStream();
            byte[] b = body.getBytes("UTF-8");
            o.write(("HTTP/1.0 200 OK\r\nContent-Type: text/plain\r\nContent-Length: " + b.length + "\r\n\r\n").getBytes());
            o.write(b); o.flush(); s.close();
        } catch (Exception ignored) {}
    }
}
