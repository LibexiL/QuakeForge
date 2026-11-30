# QuakeForge

Live earthquake monitoring and alerts for **Android** and **PC** (Windows and Linux).

QuakeForge merges two real-time sources into one catalog:

| Source | How | Latency |
|---|---|---|
| **USGS** GeoJSON feeds | polled every 15 s by default (5–120 s), using conditional requests | usually within about a minute of USGS publishing |
| **EMSC** Seismic Portal | live WebSocket push, plus FDSN backfill after reconnects | seconds |

When both sources report the same quake (matched within 25 s and 150 km), they're merged into a single event. USGS values are preferred once they arrive. Every change to magnitude, epicenter, depth, review status, PAGER level, tsunami flag or deletion is recorded in the event's **revision history**.

## Features
- **Alerts:** magnitude thresholds for anywhere in the world and within a radius of home, tsunami flag, USGS PAGER level, and re-alerts when a magnitude is revised by ± X
- **Audio cues:** a distinct tone for each tier (minor, light, moderate, strong, major). Custom sounds per tier, spoken announcements (TTS), and a repeat setting for M7+
- **Quiet hours:** alerts stay silent, but big quakes (configurable) still make noise
- **Map:** an interactive 3D globe (MapLibre GL, shared by both apps) that you can switch to a flat map. Colour quakes by age or magnitude, show tectonic plate boundaries and your home radius, and choose dark, light, streets, satellite or terrain styles. Esri basemaps need no API key. Add a free MapTiler key in Settings to unlock MapTiler's styles
- **Stability:** every network call has timeouts, backoff and auto-reconnect. Bad records are skipped. Cache writes are atomic. One bad message can't crash the app
- **Desktop:** runs in the tray, starts with Windows, single instance, Windows toast notifications
- **Android:** foreground monitoring service, boot start, a watchdog worker, per-tier notification channels (pick any ringtone), and a heads-up alarm channel for M7+

## Install
Grab the latest files from **[Releases](https://github.com/LibexiL/QuakeForge/releases)**.

**Android tips (Samsung especially):** after installing, open *Settings → Allow background activity* in the app so One UI doesn't put it to sleep. Turn on *Keep CPU awake* if you want USGS polling to stay fast while the screen is off. The EMSC push feed works either way.

## Build from source
```bash
# desktop
cd desktop && pip install -r requirements.txt && python run.py
python -m pytest -q          # core engine tests

# android (JDK 17 + Android SDK)
cd android && ./gradlew assembleDebug testDebugUnitTest
```
**Releasing:** go to *Actions → Build & release → Run workflow*, enter a version like `1.0.1` and run it. Pushing a `vX.Y.Z` tag works too. CI builds the APK, Windows installer, portable zip and Linux tarball, smoke-tests the Windows build against live data, then publishes the release. Every push to `main` also builds downloadable artifacts.

## Layout
```
desktop/quakeforge/core   pure-Python engine: parsing, merge/revisions, alert rules (unit-tested)
desktop/quakeforge/app    PySide6 UI, network sources, sounds/TTS, tray
shared/web                the MapLibre globe page used by both apps
android/app/.../core      Kotlin port of the same engine (unit-tested)
android/app/.../data      repository, USGS poller, EMSC websocket, settings
android/app/.../ui        Jetpack Compose screens (list, map, details, settings)
```

## Data & credits
Earthquake data comes from the [USGS Earthquake Hazards Program](https://earthquake.usgs.gov) and the [EMSC](https://www.seismicportal.eu). Plate boundaries are from Bird (2003) via [fraxen/tectonicplates](https://github.com/fraxen/tectonicplates) (ODC-BY). Map tiles are © Esri and partners, and © MapTiler / OpenStreetMap contributors when a key is set. The map engine is [MapLibre GL JS](https://maplibre.org) (BSD-3-Clause).

**QuakeForge is not an official warning system.** For earthquake early warning and tsunami warnings, rely on your local authorities.

**APK signing:** CI signs the APK with the key stored in the repository secrets `QF_KEYSTORE_B64` (a base64-encoded keystore with alias `quakeforge`) and `QF_KEYSTORE_PASSWORD`. If those secrets aren't set, CI uses a throwaway debug key, so you'll need to uninstall before installing the next build.
