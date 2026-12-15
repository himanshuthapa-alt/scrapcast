package io.github.jqssun.airplay

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.graphics.Color
import android.graphics.Typeface
import android.net.Uri
import android.os.Bundle
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.view.Gravity
import android.view.KeyEvent
import android.view.SurfaceHolder
import android.view.SurfaceView
import android.view.View
import android.view.WindowManager
import android.widget.FrameLayout
import android.widget.TextView
import androidx.activity.ComponentActivity
import androidx.lifecycle.lifecycleScope
import androidx.media3.common.MediaItem
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.exoplayer.ExoPlayer
import io.github.jqssun.airplay.service.AirPlayService
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.launch
import java.net.Inet4Address
import java.net.NetworkInterface
import java.net.ServerSocket
import java.text.SimpleDateFormat
import java.util.ArrayDeque
import java.util.Date
import java.util.Locale

/**
 * rk3229-caster: terminal front-end over the open-source AirPlay engine.
 * Layer 1: terminal (idle). Layer 2: full-screen video while a device mirrors / plays.
 * Control API on :8080 -> /status  /log?m=
 */
class MainActivity : ComponentActivity() {
    private val ui = Handler(Looper.getMainLooper())
    private val lines = ArrayDeque<String>()
    private val clock = SimpleDateFormat("HH:mm:ss", Locale.US)
    private lateinit var term: TextView
    private lateinit var mirrorView: SurfaceView
    private lateinit var videoView: SurfaceView
    private var service: AirPlayService? = null
    private var mirrorSurfaceReady = false
    private var videoSurfaceReady = false
    @Volatile private var casting = false
    private var tvPlayer: ExoPlayer? = null   // "play on tv": streams the pc sends us

    private val connection = object : ServiceConnection {
        override fun onServiceConnected(name: ComponentName?, binder: IBinder?) {
            val svc = (binder as? AirPlayService.LocalBinder)?.service ?: return
            service = svc
            if (mirrorSurfaceReady) svc.setVideoSurface(mirrorView.holder.surface)
            if (videoSurfaceReady) svc.setVideoPlaybackSurface(videoView.holder.surface)
            if (svc.serverState.value != AirPlayService.ServerState.RUNNING) {
                startService(Intent(this@MainActivity, AirPlayService::class.java)
                    .setAction(AirPlayService.ACTION_START_SERVER))
            }
            watch(svc)
        }
        override fun onServiceDisconnected(name: ComponentName?) { service = null }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        seedDefaults()
        window.addFlags(WindowManager.LayoutParams.FLAG_FULLSCREEN or WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)

        val root = FrameLayout(this).apply { setBackgroundColor(Color.BLACK) }
        mirrorView = SurfaceView(this)
        videoView = SurfaceView(this).apply { visibility = View.GONE; setZOrderMediaOverlay(true) }
        root.addView(mirrorView, FrameLayout.LayoutParams(-1, -1, Gravity.CENTER))
        root.addView(videoView, FrameLayout.LayoutParams(-1, -1, Gravity.CENTER))
        term = TextView(this).apply {
            typeface = Typeface.MONOSPACE; textSize = 15f
            setTextColor(Color.rgb(80, 255, 120)); setBackgroundColor(Color.BLACK)
            setPadding(36, 28, 36, 28)
        }
        root.addView(term, FrameLayout.LayoutParams(-1, -1))
        setContentView(root)
        hideSystemUi()

        mirrorView.holder.addCallback(object : SurfaceHolder.Callback {
            override fun surfaceCreated(h: SurfaceHolder) { mirrorSurfaceReady = true; service?.setVideoSurface(h.surface) }
            override fun surfaceChanged(h: SurfaceHolder, f: Int, w: Int, hh: Int) {}
            override fun surfaceDestroyed(h: SurfaceHolder) { mirrorSurfaceReady = false; service?.clearVideoSurface(h.surface) }
        })
        videoView.holder.addCallback(object : SurfaceHolder.Callback {
            override fun surfaceCreated(h: SurfaceHolder) { videoSurfaceReady = true; service?.setVideoPlaybackSurface(h.surface) }
            override fun surfaceChanged(h: SurfaceHolder, f: Int, w: Int, hh: Int) {}
            override fun surfaceDestroyed(h: SurfaceHolder) { videoSurfaceReady = false }
        })

        log("[boot] rk3229-caster v0.4  (airplay engine: uxplay, open source)")
        log("[ok]   hardware decoder on box, no pc needed for mirroring")
        startControlServer()
        bindService(Intent(this, AirPlayService::class.java), connection, Context.BIND_AUTO_CREATE)
        tick()
    }

    /** one-time defaults suited to the RK3229: H.264 only, 720p30, our name */
    private fun seedDefaults() {
        val p = getSharedPreferences(Prefs.NAME, MODE_PRIVATE)
        if (p.getBoolean("caster_seeded", false)) return
        p.edit()
            .putString("server_name", "Underthinker TV")
            .putString("resolution", "1280x720")
            .putInt("max_fps", 30)
            .putString("h265", Prefs.OFF)
            .putBoolean("advertise_video", true)
            .putBoolean("auto_start", true)
            .putBoolean("boot_auto_start", true)
            .putBoolean("run_in_background", true)
            .putBoolean("caster_seeded", true)
            .apply()
    }

    private fun watch(svc: AirPlayService) {
        lifecycleScope.launch {
            svc.serverState.collect { log("[srv]  airplay server: ${it.name.lowercase()}  as \"Underthinker TV\"") }
        }
        lifecycleScope.launch {
            combine(svc.mirroringActive, svc.videoPlaybackActive) { m, v -> m to v }.collect { (mirror, video) ->
                if (tvPlayer == null) videoView.visibility = if (video) View.VISIBLE else View.GONE
                val now = mirror || video
                if (tvPlayer == null && now != casting) {
                    casting = now
                    term.visibility = if (now) View.GONE else View.VISIBLE
                    log(if (now) "[cast] ${if (video) "video" else "screen mirror"} started" else "[cast] stopped")
                }
            }
        }
        lifecycleScope.launch { svc.videoResolution.collect { if (it.isNotEmpty()) log("[cast] video $it") } }
        lifecycleScope.launch { svc.videoTitle.collect { if (it.isNotEmpty()) log("[cast] playing: $it") } }
    }

    // ---------- play on tv (pc sends an http mpeg-ts stream) ----------
    private fun playUrl(url: String) = ui.post {
        stopNow(quiet = true)
        log("[play] $url")
        mirrorView.visibility = View.GONE      // only one video layer at a time on this chip
        videoView.visibility = View.VISIBLE
        term.visibility = View.GONE
        casting = true
        tvPlayer = ExoPlayer.Builder(this).build().also { p ->
            p.setVideoSurfaceView(videoView)
            p.addListener(object : Player.Listener {
                override fun onPlaybackStateChanged(state: Int) {
                    if (state == Player.STATE_READY) log("[play] playing")
                    if (state == Player.STATE_ENDED) stopUrl()
                }
                override fun onPlayerError(error: PlaybackException) {
                    log("[play] error: ${error.errorCodeName}"); stopUrl()
                }
            })
            p.setMediaItem(MediaItem.fromUri(url))
            p.playWhenReady = true
            p.prepare()
        }
    }

    private fun stopUrl(quiet: Boolean = false) = ui.post { stopNow(quiet) }

    private fun stopNow(quiet: Boolean) {
        val p = tvPlayer ?: return
        tvPlayer = null
        p.release()
        videoView.visibility = View.GONE
        mirrorView.visibility = View.VISIBLE
        casting = false
        term.visibility = View.VISIBLE
        if (!quiet) log("[play] stopped")
    }

    private fun pauseToggle(on: String?) = ui.post {
        tvPlayer?.let { it.playWhenReady = when (on) { "1" -> false; "0" -> true; else -> !it.playWhenReady } }
    }

    // ---------- terminal ----------
    fun log(s: String) = ui.post {
        lines.addLast(s); while (lines.size > 22) lines.removeFirst(); render()
    }

    private fun render() {
        val sb = StringBuilder()
        sb.append("rk3229-caster  ::  ").append(ip()).append("  ::  ").append(clock.format(Date())).append('\n')
        sb.append("------------------------------------------------------------\n")
        lines.forEach { sb.append(it).append('\n') }
        if (!casting) sb.append("\n[..] ready: screen mirroring -> \"Underthinker TV\"\n$ _")
        term.text = sb
    }

    private fun tick() { render(); ui.postDelayed(::tick, 1000) }

    private fun ip(): String = try {
        NetworkInterface.getNetworkInterfaces().toList().filter { it.isUp && !it.isLoopback }
            .flatMap { it.inetAddresses.toList() }.firstOrNull { it is Inet4Address }?.hostAddress ?: "no-network"
    } catch (e: Exception) { "no-network" }

    private fun hideSystemUi() {
        @Suppress("DEPRECATION")
        window.decorView.systemUiVisibility = (View.SYSTEM_UI_FLAG_FULLSCREEN or View.SYSTEM_UI_FLAG_HIDE_NAVIGATION
            or View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY or View.SYSTEM_UI_FLAG_LAYOUT_STABLE
            or View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION or View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN)
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) { super.onWindowFocusChanged(hasFocus); if (hasFocus) hideSystemUi() }

    // nothing can leave the receiver
    override fun onKeyDown(keyCode: Int, event: KeyEvent?): Boolean =
        keyCode == KeyEvent.KEYCODE_BACK || super.onKeyDown(keyCode, event)

    override fun onDestroy() { tvPlayer?.release(); try { unbindService(connection) } catch (_: Exception) {}; super.onDestroy() }

    // ---------- control api (pc dashboard pushes lines here) ----------
    private fun startControlServer() = Thread({
        try {
            ServerSocket(8080).use { ss ->
                while (true) {
                    val s = ss.accept()
                    Thread {
                        s.use { sock ->
                            val req = sock.getInputStream().bufferedReader().readLine() ?: return@use
                            val u = Uri.parse("http://x" + req.split(" ")[1])
                            val body = when (u.path) {
                                "/status" -> "{\"casting\":$casting,\"ip\":\"${ip()}\"}"
                                "/log" -> { u.getQueryParameter("m")?.let { log(it) }; "ok" }
                                "/play" -> { u.getQueryParameter("url")?.let { playUrl(it) }; "ok" }
                                "/stop" -> { stopUrl(); "ok" }
                                "/pause" -> { pauseToggle(u.getQueryParameter("on")); "ok" }
                                else -> "rk3229-caster: /status /log?m= /play?url= /stop /pause"
                            }
                            val b = body.toByteArray()
                            sock.getOutputStream().apply {
                                write("HTTP/1.0 200 OK\r\nContent-Type: text/plain\r\nContent-Length: ${b.size}\r\n\r\n".toByteArray())
                                write(b); flush()
                            }
                        }
                    }.start()
                }
            }
        } catch (e: Exception) { log("[err]  control api: $e") }
    }, "ctl").start()
}
