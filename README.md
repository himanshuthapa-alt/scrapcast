# scrapcast

Turn a cheap, junk-filled RK3229 Android TV box into a **headless wireless display** for an old "dumb" TV:
no Android UI, boots straight into a green terminal, and receives casts from iPhone / iPad / Mac — with a
PC "brain" doing the heavy lifting.

```
iPhone/iPad/Mac ──AirPlay mirror──────────────► TV box (hardware H.264 decode)
YouTube app ──AirPlay video──► box ──playlist──► PC brain (ffmpeg: 720p H.264) ──► box
Any link ──"Play on TV"──────────────────────► PC brain (yt-dlp + ffmpeg) ──────► box
```

## Hardware
- Generic "Andbox" TV box: Rockchip **RK3229** (4× Cortex-A7, 32-bit), 2 GB RAM, raw MLC **NAND**, SSV6256P Wi-Fi.
  Ships as "Android 11.1" — really Android 7.1 (SDK 25), `userdebug` build (so `adb root` works).
- Old TV over HDMI, box on Ethernet. Windows PC (WSL2 Fedora, mirrored networking) as the always-on brain.

## What's here
| Folder | What it is |
|---|---|
| `box-receiver/` | The box app: fork of [jqssun/android-airplay-server](https://github.com/jqssun/android-airplay-server) (UxPlay-based) with the Compose UI removed and replaced by a terminal home screen. Mirroring decodes on the box; YouTube "AirPlay video" is handed to the PC brain. Control API on `:8080` (`/status /log /play /stop /pause`). |
| `server/brain.py` | The PC brain (`:8090`): `/play?url=` (yt-dlp), `/hls` (YouTube AirPlay playlists from the box), `/stop`, `/pause`, `/stream.ts`. Repackages 720p H.264 + AAC into MPEG-TS — no re-encoding. |
| `server/start-brain.ps1` | One-shot setup on Windows: Hyper-V firewall rule (TCP 8090, LAN only), builds/runs the brain with podman in WSL, auto-start at logon. |
| `box-app-v0/` | First prototype receiver (plain UDP MPEG-TS player). |
| `server/run.sh`, `Dockerfile`, `start-wsl.ps1` | Earlier PC-side AirPlay (UxPlay in WSL → box). Retired; kept for reference. |

## Box setup notes (what we did over adb)
- Uninstalled all preinstalled third-party apps (several were sketchy "push service / optimizer" packages).
- Disabled launcher, SystemUI, settings fallback home, Google/Play services, OTA updater, factory/test apps.
- Receiver is `directBootAware` and registered as HOME — required so Android finishes booting with no other home.
- Animations off. Network ADB stays on (`service.adb.tcp.port=5555`).

## Hard-won lessons
- Docker Desktop on Windows can't expose containers to the LAN (mDNS/AirPlay invisible) → use WSL mirrored networking + podman.
- iPhones only send mirror frames when the screen changes; muxers that wait for both audio and video stall.
- The box's VP9 decoder outputs **no picture**; YouTube's HLS through the box's own player garbles → hand it to ffmpeg on the PC.
- yt-dlp stable broke on YouTube (Dec 2026) → use nightly + deno. ffmpeg ≥7.1 needs `-extension_picky 0` for YouTube HLS segments.
- DRM services (Netflix, Hotstar, Prime) can't be received by any non-Apple-certified receiver.

## Roadmap
- Morning briefing on the TV (calendar, urgent mail, assigned tasks) when idle.
- ESP32 IR blaster to power the TV on/off.
- Custom boot logo.

## License
GPL-3.0 (inherits from android-airplay-server / UxPlay). Native libraries in `box-receiver/app/src/main/jniLibs`
come from the upstream F-Droid release v0.0.36; source at the upstream repo.
