#!/bin/bash
# iPhone/iPad/Mac --AirPlay--> uxplay --RTP h264+pcm--> mux (steady 30fps 720p) --MPEG-TS/UDP--> box:5000
BOX_IP=${BOX_IP:-192.168.1.188}
NAME=${TV_NAME:-Underthinker TV}
boxlog() { curl -s -m 2 "http://$BOX_IP:8080/log" --get --data-urlencode "m=$1" >/dev/null || true; }
MUXPID=""

start_mux() {
  [ -n "$MUXPID" ] && kill -0 "$MUXPID" 2>/dev/null && return
  echo "==== mux start $(date)" >> /logs/mux.log
  # compositor keeps re-sending the last iPhone frame over a live black background -> steady 30fps,
  # so the box's player never starves when the phone screen is still.
  GST_DEBUG="*:2" gst-launch-1.0 -e \
    udpsrc port=6000 caps="application/x-rtp,media=video,clock-rate=90000,encoding-name=H264,payload=96" \
      ! rtpjitterbuffer latency=50 ! rtph264depay ! h264parse ! avdec_h264 ! videoconvert \
      ! videoscale add-borders=true ! video/x-raw,width=1280,height=720,pixel-aspect-ratio=1/1 \
      ! queue leaky=downstream max-size-buffers=3 ! comp.sink_1 \
    videotestsrc pattern=black is-live=true ! video/x-raw,width=1280,height=720,framerate=30/1 ! comp.sink_0 \
    compositor name=comp background=black sink_1::zorder=1 ! video/x-raw,framerate=30/1 ! videoconvert \
      ! x264enc tune=zerolatency speed-preset=ultrafast bitrate=3500 key-int-max=30 ! video/x-h264,profile=main \
      ! h264parse config-interval=-1 ! queue ! mux. \
    udpsrc port=6002 caps="application/x-rtp,media=audio,clock-rate=44100,encoding-name=L16,encoding-params=2,channels=2,payload=96" \
      ! rtpjitterbuffer latency=50 ! rtpL16depay ! audioconvert ! audioresample \
      ! audio/x-raw,format=S16LE,rate=48000,channels=2 ! amix. \
    audiotestsrc wave=silence is-live=true ! audio/x-raw,format=S16LE,rate=48000,channels=2 ! amix. \
    audiomixer name=amix ! audioconvert ! avenc_aac bitrate=128000 ! aacparse ! queue ! mux. \
    mpegtsmux name=mux alignment=7 ! udpsink host="$BOX_IP" port=5000 sync=false \
    >> /logs/mux.log 2>&1 &
  MUXPID=$!
  boxlog "[cast] device connected, streaming"
}

stop_mux() {
  [ -n "$MUXPID" ] && kill "$MUXPID" 2>/dev/null
  MUXPID=""
  echo "==== mux stop $(date)" >> /logs/mux.log
}

echo "==== start $(date)" >> /logs/server.log
boxlog "[srv]  server up, airplay name: $NAME"
# uxplay debug output drives start/stop; only the interesting lines go to the log
stdbuf -oL -eL uxplay -n "$NAME" -nh -p 7700 -d -s 1280x720@30 -fps 30 \
  -vrtp "config-interval=1 pt=96 ! udpsink host=127.0.0.1 port=6000" \
  -artp "pt=96 ! udpsink host=127.0.0.1 port=6002" 2>&1 |
while IFS= read -r line; do
  case "$line" in
    *"method = SETUP"*)    start_mux; echo "$(date +%T) SETUP" >> /logs/server.log ;;
    *"TEARDOWN request"*)
      echo "$(date +%T) $line" >> /logs/server.log
      # "96=1, 110=0" = audio-only teardown (phone stopped sound) -> keep streaming.
      # stop only when the mirror (110) stream goes, or a full teardown (no stream list).
      case "$line" in *"110=1"*|*"TEARDOWN request"[[:space:]]) stop_mux ;; *"96="*) ;; *) stop_mux ;; esac ;;
    raop_rtp*|*ntp*|*NTP*|"") ;;
    *) echo "$line" >> /logs/server.log ;;
  esac
done
