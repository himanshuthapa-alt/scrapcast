package io.github.jqssun.airplay.renderer

import android.content.Context
import android.os.Handler
import android.os.HandlerThread
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import android.view.Surface
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.Inet4Address
import java.net.NetworkInterface
import java.net.URL
import java.net.URLEncoder

// rate is 0 while buffering; speed is the configured rate regardless of pause state
data class PlaybackSnapshot(
    val position: Float,
    val duration: Float,
    val rate: Float,
    val ready: Boolean,
    val playWhenReady: Boolean,
    val speed: Float = 1f,
    val skipSilence: Boolean = false,
    val buffering: Boolean = false,
)

/**
 * rk3229-caster: "AirPlay video" (YouTube's AirPlay button) is handed to the PC brain.
 * The box's own decoder can't parse YouTube's HLS stream, so the PC reads the playlist the
 * phone gave us (through this box's AirPlay engine), repackages 720p H.264, and streams it back
 * to the box's player. Pause / seek / stop from the phone are relayed to the PC.
 * Position is tracked locally so the phone's progress bar keeps moving.
 */
class AirPlayVideoPlayer(private val context: Context) {
    private val mainHandler = Handler(Looper.getMainLooper())
    private val net = Handler(HandlerThread("brain-net").apply { start() }.looper)

    var onPlaybackInfo: ((PlaybackSnapshot) -> Unit)? = null
    var onVideoSize: ((width: Int, height: Int, aspect: Float) -> Unit)? = null
    var onTitle: ((String?) -> Unit)? = null
    var onEnded: (() -> Unit)? = null

    private var playlist: String? = null
    private var active = false
    private var playing = false
    private var ready = false
    private var duration = 0f
    private var basePos = 0f
    private var baseAt = 0L

    private val brain: String
        get() = context.getSharedPreferences("settings", Context.MODE_PRIVATE)
            .getString("brain_host", "192.168.1.5:8090")!!

    private val _reportTick = object : Runnable {
        override fun run() {
            report()
            if (active) mainHandler.postDelayed(this, 500)
        }
    }

    private fun position(): Float {
        val p = if (playing) basePos + (SystemClock.elapsedRealtime() - baseAt) / 1000f else basePos
        return if (duration > 0f) p.coerceAtMost(duration) else p
    }

    private fun report() {
        if (!active) return
        if (duration > 0f && position() >= duration - 0.5f) { stop(); onEnded?.invoke(); return }
        onPlaybackInfo?.invoke(PlaybackSnapshot(position(), duration, if (playing && ready) 1f else 0f, ready, playing))
    }

    private fun boxIp(): String = try {
        NetworkInterface.getNetworkInterfaces().toList().filter { it.isUp && !it.isLoopback }
            .flatMap { it.inetAddresses.toList() }.first { it is Inet4Address }.hostAddress!!
    } catch (e: Exception) { "192.168.1.188" }

    private fun call(path: String): String? = try {
        val c = URL("http://$brain$path").openConnection() as HttpURLConnection
        c.connectTimeout = 4000; c.readTimeout = 90000
        c.inputStream.bufferedReader().use { it.readText() }.also { c.disconnect() }
    } catch (e: Exception) { Log.w(TAG, "brain $path failed: $e"); null }

    /** ask the pc to (re)start the stream at [start] seconds */
    private fun startRemote(start: Float) {
        val pl = playlist ?: return
        ready = false
        basePos = start; baseAt = SystemClock.elapsedRealtime(); playing = true
        net.post {
            val body = call("/hls?url=" + URLEncoder.encode(pl, "UTF-8") + "&start=$start")
            mainHandler.post {
                if (body == null) { Log.w(TAG, "brain unreachable"); return@post }
                try {
                    val j = JSONObject(body)
                    duration = j.optDouble("duration", 0.0).toFloat()
                    j.optString("title").takeIf { it.isNotEmpty() }?.let { onTitle?.invoke(it) }
                } catch (_: Exception) {}
                ready = true
                basePos = start; baseAt = SystemClock.elapsedRealtime()
                onVideoSize?.invoke(1280, 720, 16f / 9f)
                report()
            }
        }
    }

    fun play(location: String, startPositionSeconds: Float) = mainHandler.post {
        // the playlist lives on this box's airplay engine; make it reachable from the pc
        playlist = location.replace("localhost", boxIp()).replace("127.0.0.1", boxIp())
        active = true; duration = 0f
        Log.i(TAG, "handing to brain: $playlist @ $startPositionSeconds")
        onPlaybackInfo?.invoke(PlaybackSnapshot(startPositionSeconds, 0f, 0f, false, true))
        startRemote(startPositionSeconds)
        mainHandler.removeCallbacks(_reportTick); mainHandler.postDelayed(_reportTick, 500)
    }

    fun scrub(positionSeconds: Float) = mainHandler.post { if (active) startRemote(positionSeconds.coerceAtLeast(0f)) }

    fun setScrubbing(enabled: Boolean) {}

    fun setRate(rate: Float) = mainHandler.post { setPlayingInternal(rate > 0f) }

    fun setPlaying(playing: Boolean) = mainHandler.post { setPlayingInternal(playing) }

    private fun setPlayingInternal(want: Boolean) {
        if (!active || want == playing) return
        basePos = position(); baseAt = SystemClock.elapsedRealtime(); playing = want
        net.post { call("/pause?on=" + if (want) "0" else "1") }
        report()
    }

    fun setSpeed(speed: Float) {}
    fun setClientGain(gain: Float) {}
    fun setSkipSilence(enabled: Boolean) {}

    fun seekBy(deltaMs: Long) = mainHandler.post { if (active) startRemote((position() + deltaMs / 1000f).coerceAtLeast(0f)) }

    fun setSurface(surface: Surface) {}
    fun clearSurface(surface: Surface) {}

    fun stop() = mainHandler.post {
        if (!active) return@post
        active = false; playing = false; playlist = null
        mainHandler.removeCallbacks(_reportTick)
        net.post { call("/stop") }
        // duration=-1 is the "video finished" sentinel for the playback-info handler
        onPlaybackInfo?.invoke(PlaybackSnapshot(0f, -1f, 0f, false, false))
    }

    companion object { private const val TAG = "RemoteVideoPlayer" }
}
