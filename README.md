# IslandBridge

[Project page](https://valorance.net/islandbridge/) · [Security and privacy](SECURITY.md)

IslandBridge turns compatible Android progress notifications into Live Updates. During an Immich background backup, a transparent speed curve appears in the HyperOS Island. Tap the notification to open a draggable 60-second chart.

![Compact Island on HyperOS](docs/mini.png)

<img width="500" src="docs/progress.png" alt="Expanded speed chart using illustrative data">

The compact capture shows real device traffic. The expanded capture uses the built-in sample. The phone decides whether to promote an update, how to tint it and where to display it. The app has no overlay or Internet permission.

## Build

Use Bash on Linux with JDK 17, zip, Android SDK Platform 36 and Build Tools 36.0.0. Set ANDROID_HOME to your SDK directory. Android 16 (API 36) or newer is required.

```sh
bash build.sh
adb install -r islandbridge.apk
```

The script generates a local development key if needed. Never distribute that key. For a controlled build, set ISLAND_KEYSTORE to an external single-key signing keystore and enter the password at the prompt. Updates must use the same signing identity.

## Setup

1. Enable IslandBridge notifications, Live Updates and Notification Access in Android settings. Notification Access is sensitive. Read [the permission notes](SECURITY.md) first.
2. Choose which progress updates to forward. The app skips media playback, messages, calls, private profiles other than the current user, and secret notifications. App support depends on what the originating notification contains.
3. Start an Immich background backup. The app observes the worker notification. A foreground upload with no notification cannot be detected this way.
4. Optional auto-resume uses Usage Access and a temporary image row. Enable only if you understand the compatibility tradeoffs. The graph works independently.

## Interpretation

The chart shows recent outgoing traffic with a relative vertical scale. It samples about every two seconds on an interactive screen. When Android hides per-app counters, ≈ means a device-wide estimate. Other apps and split-tunnel VPN routing can distort it. The VPN fallback halves the aggregate as a heuristic. Neither speed nor byte totals prove successful delivery. Check Immich for confirmed backup status.

## Verification

Run `python3 checks.py` after building. For a device check, verify a compact curve during a backup, open the chart, drag it, turn off bridging, and confirm the forwarded card goes away. Repeat while locked, offline and after an app update. Test representative OEM builds before deployment. No production signing key or binary is included.
