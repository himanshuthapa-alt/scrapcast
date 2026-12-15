#!/usr/bin/env python3
"""rk3229-caster brain: send a link -> PC fetches it with yt-dlp -> streams box-friendly H.264 to the TV.

  GET /play?url=<youtube or other link>   start playing on the TV (phone can lock afterwards)
  GET /stop                               stop and return the TV to the terminal
  GET /pause                              pause / resume on the TV
  GET /status                             what's playing
  GET /stream.ts                          (used by the box) the MPEG-TS stream
"""
import json, os, re, subprocess, threading, urllib.parse, urllib.request
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer

BOX = os.environ.get("BOX_IP", "192.168.1.188")
PC = os.environ.get("PC_IP", "192.168.1.5")
PORT = int(os.environ.get("PORT", "8090"))
# box hardware: H.264 up to 720p is smooth; VP9/AV1 show no picture
FORMAT = "bv*[vcodec^=avc1][height<=720][fps<=30]+ba[ext=m4a][audio_channels<=2]/bv*[vcodec^=avc1][height<=720]+ba[ext=m4a]/b[vcodec^=avc1][height<=720]/b[height<=720]/b"

def _hls_opts():
    """youtube's hls segment links have no file extension; newer ffmpeg rejects those unless told otherwise"""
    try:
        h = subprocess.run(["ffmpeg", "-hide_banner", "-h", "demuxer=hls"], capture_output=True, text=True, timeout=10).stdout
    except Exception:
        return []
    opts = []
    if "extension_picky" in h:
        opts += ["-extension_picky", "0"]
    if "allowed_segment_extensions" in h:
        opts += ["-allowed_segment_extensions", "ALL"]
    if "allowed_extensions" in h:
        opts += ["-allowed_extensions", "ALL"]
    return opts


HLS_OPTS = _hls_opts()

state = {"title": None, "source": None, "inputs": None, "status": "idle", "start": 0.0, "seq": 0}
lock = threading.Lock()
current_ff = None


def box(path, **q):
    try:
        urllib.request.urlopen(f"http://{BOX}:8080{path}?" + urllib.parse.urlencode(q), timeout=3).read()
    except Exception as e:
        print("box unreachable:", e, flush=True)


def log(msg):
    print(msg, flush=True)
    box("/log", m=msg)


def resolve(url):
    out = subprocess.run(["yt-dlp", "-j", "--no-playlist", "-f", FORMAT, url],
                         capture_output=True, text=True, timeout=120)
    if out.returncode != 0:
        raise RuntimeError(out.stderr.strip().splitlines()[-1] if out.stderr.strip() else "yt-dlp failed")
    info = json.loads(out.stdout)
    fmts = info.get("requested_formats") or [info]
    inputs = []
    for f in fmts:
        hdrs = "".join(f"{k}: {v}\r\n" for k, v in (f.get("http_headers") or {}).items())
        inputs.append((f["url"], hdrs))
    return info.get("title", url), inputs


def kill_ff():
    global current_ff
    if current_ff and current_ff.poll() is None:
        current_ff.kill()
    current_ff = None


def start_play(url):
    with lock:
        state.update(status="fetching", source=url, title=None)
        log(f"[pc]   fetching: {url}")
        try:
            title, inputs = resolve(url)
        except Exception as e:
            state["status"] = "error"
            log(f"[pc]   error: {e}")
            return
        kill_ff()
        state.update(title=title, inputs=inputs, status="playing", start=0.0, seq=state["seq"] + 1)
        log(f"[pc]   now playing: {title}")
        box("/play", url=f"http://{PC}:{PORT}/stream.ts?n={state['seq']}")


def fetch(url, timeout=20):
    with urllib.request.urlopen(url, timeout=timeout) as r:
        return r.read().decode("utf-8", "replace")


def attrs(line):
    return dict((k, v.strip('"')) for k, v in re.findall(r'([A-Z0-9-]+)=("[^"]*"|[^,]*)', line.split(":", 1)[1]))


def pick_hls(master_url):
    """YouTube AirPlay playlist -> (video playlist, audio playlist, duration). Prefer H.264 <=720p, <=30fps."""
    text = fetch(master_url)
    lines = text.splitlines()
    audio = {}
    for ln in lines:
        if ln.startswith("#EXT-X-MEDIA:") and "TYPE=AUDIO" in ln:
            a = attrs(ln)
            if "URI" in a:
                g = audio.setdefault(a.get("GROUP-ID", ""), [])
                g.append((a.get("DEFAULT") == "YES", a["URI"]))
    variants = []
    for i, ln in enumerate(lines):
        if ln.startswith("#EXT-X-STREAM-INF:") and i + 1 < len(lines):
            a = attrs(ln)
            h = int(a.get("RESOLUTION", "0x0").split("x")[-1] or 0)
            fps = float(a.get("FRAME-RATE", "30") or 30)
            variants.append(dict(uri=lines[i + 1].strip(), codecs=a.get("CODECS", ""), h=h, fps=fps,
                                 bw=int(a.get("BANDWIDTH", "0") or 0), group=a.get("AUDIO", "")))
    if not variants:   # already a media playlist
        return master_url, None, playlist_duration(text)
    def score(v):
        return (("avc1" in v["codecs"]), v["h"] <= 720, v["fps"] <= 31, v["h"] if v["h"] <= 720 else -v["h"], v["bw"])
    best = max(variants, key=score)
    vurl = fix_host(urllib.parse.urljoin(master_url, best["uri"]), master_url)
    aurl = None
    if best["group"] in audio:
        opts = sorted(audio[best["group"]], key=lambda x: not x[0])
        aurl = fix_host(urllib.parse.urljoin(master_url, opts[0][1]), master_url)
    try:
        dur = playlist_duration(fetch(vurl))
    except Exception:
        dur = 0.0
    print(f"hls pick: {best['codecs']} {best['h']}p {best['fps']}fps  audio={'yes' if aurl else 'muxed'}  dur={dur:.0f}s", flush=True)
    return vurl, aurl, dur


def fix_host(url, master_url):
    """the box's engine writes localhost into its playlists; point them back at the box"""
    host = urllib.parse.urlparse(master_url).hostname
    return re.sub(r"//(localhost|127\.0\.0\.1)(?=[:/])", "//" + host, url)


def playlist_duration(text):
    return sum(float(m) for m in re.findall(r"#EXTINF:([0-9.]+)", text))


class H(BaseHTTPRequestHandler):
    def reply(self, code, body, ctype="text/plain; charset=utf-8"):
        b = body.encode() if isinstance(body, str) else body
        self.send_response(code)
        self.send_header("Content-Type", ctype)
        self.send_header("Content-Length", str(len(b)))
        self.end_headers()
        self.wfile.write(b)

    def do_GET(self):
        u = urllib.parse.urlparse(self.path)
        q = urllib.parse.parse_qs(u.query)
        if u.path == "/play":
            link = (q.get("url") or [""])[0].strip()
            if not link:
                return self.reply(400, "need ?url=")
            threading.Thread(target=start_play, args=(link,), daemon=True).start()
            return self.reply(200, "sending to TV")
        if u.path == "/hls":
            url = (q.get("url") or [""])[0]
            start = float((q.get("start") or ["0"])[0] or 0)
            try:
                vurl, aurl, dur = pick_hls(url)
            except Exception as e:
                log(f"[pc]   airplay video error: {e}")
                return self.reply(502, json.dumps({"error": str(e)}), "application/json")
            kill_ff()
            inputs = [(vurl, "")] + ([(aurl, "")] if aurl else [])
            state.update(inputs=inputs, start=start, status="playing", source="airplay", title="YouTube (AirPlay)",
                         seq=state["seq"] + 1)
            log(f"[pc]   airplay video -> pc stream @ {int(start)}s")
            box("/play", url=f"http://{PC}:{PORT}/stream.ts?n={state['seq']}")
            return self.reply(200, json.dumps({"duration": dur}), "application/json")
        if u.path == "/stop":
            kill_ff(); state.update(status="idle", title=None, inputs=None)
            box("/stop"); return self.reply(200, "stopped")
        if u.path == "/pause":
            on = (q.get("on") or [None])[0]
            box("/pause", **({"on": on} if on is not None else {})); return self.reply(200, "ok")
        if u.path == "/status":
            s = {k: v for k, v in state.items() if k != "inputs"}
            return self.reply(200, json.dumps(s), "application/json")
        if u.path == "/stream.ts":
            return self.stream()
        self.reply(200, __doc__)

    def stream(self):
        global current_ff
        inputs = state.get("inputs")
        if not inputs:
            return self.reply(404, "nothing playing")
        cmd = ["ffmpeg", "-hide_banner", "-loglevel", "error"]
        start = state.get("start") or 0.0
        for url, hdrs in inputs:
            if hdrs:
                cmd += ["-headers", hdrs]
            if start > 0:
                cmd += ["-ss", f"{start:.2f}"]
            if ".m3u8" in url:
                # youtube's hls segment links have no file extension; ffmpeg 7 rejects those by default
                cmd += HLS_OPTS
            cmd += ["-thread_queue_size", "512", "-i", url]
        if len(inputs) > 1:
            cmd += ["-map", "0:v:0", "-map", "1:a:0"]
        # no re-encode: just repackage into MPEG-TS for the box's hardware decoder
        cmd += ["-c", "copy", "-f", "mpegts", "pipe:1"]
        kill_ff()
        ff = subprocess.Popen(cmd, stdout=subprocess.PIPE, stderr=subprocess.PIPE)
        current_ff = ff
        errs = []
        def drain():
            for ln in ff.stderr:
                t = ln.decode("utf-8", "replace").strip()
                if t and "thread_queue_size" not in t:
                    errs.append(t); print("ffmpeg:", t, flush=True)
        threading.Thread(target=drain, daemon=True).start()
        sent = 0
        self.send_response(200)
        self.send_header("Content-Type", "video/mp2t")
        self.end_headers()
        try:
            while True:
                chunk = ff.stdout.read(64 * 1024)
                if not chunk:
                    break
                self.wfile.write(chunk); sent += len(chunk)
        except (BrokenPipeError, ConnectionResetError):
            pass
        finally:
            if ff.poll() is None:
                ff.kill()
            if sent < 200000:
                log(f"[pc]   stream failed ({sent}B sent): " + (errs[-1][:150] if errs else "no ffmpeg output"))

    def log_message(self, *a):
        pass


if __name__ == "__main__":
    print(f"brain on :{PORT}  box={BOX}  pc={PC}  hls_opts={HLS_OPTS}", flush=True)
    try:
        ffv = subprocess.run(["ffmpeg", "-version"], capture_output=True, text=True).stdout.split()[2]
    except Exception:
        ffv = "?"
    box("/log", m=f"[pc]   brain up (ffmpeg {ffv}, hls opts: {len(HLS_OPTS)//2})")
    ThreadingHTTPServer(("0.0.0.0", PORT), H).serve_forever()
