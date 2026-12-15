# Magnetic field mapper

A single-page WebXR prototype that maps the magnetic field around you. Sweep an Android phone through a space: each magnetometer reading is pinned to the phone's tracked position, binned into a 3D grid and drawn as arrows anchored in the room.

Live: https://code-conjurer.github.io/magnetic-field-mapper/

## Android app

The `android/` folder is a native version that reads the magnetometer directly (no Chrome flags) and uses ARCore for tracking. GitHub Actions builds it on every push to `android/` and publishes the APK here:

https://github.com/Code-Conjurer/magnetic-field-mapper/releases/latest/download/magnetic-field-mapper.apk

It uses the uncalibrated magnetometer minus a bias frozen when you start (or tap Clear), so Android's background recalibration can't shift readings mid-session. Do a figure-8 wave before tapping Clear for a good baseline.

### Storage: grouped cells

Raw samples are not kept. Each reading is folded into its 5 cm cell's running average, and a cell stops accepting readings after 24, so re-sweeping a covered area costs nothing. Memory is bounded by area covered (at most 20,000 cells, about 2 MB), not by time. Export writes one row per cell: position, mean field, spread and count.

### Display: source fog

Nothing is drawn until a localized source is found: cells must stand above the background by more than the detection threshold (at least 3 µT, or 5× the noise). The app fits point dipoles (background and moments solved exactly, positions refined with Levenberg–Marquardt, up to 3 sources). It then renders each source as coloured fog drifting along its field lines from north pole to south pole, denser and warmer where the field is stronger, fading out where it drops below the threshold.

**Locked** means you can stop sampling: the fit explains ≥85% of the anomaly, each source position is within 1.5 cm, and it has held still for 3 consecutive fits.

## Web modes

- **Start AR mapping**: real magnetometer readings, rotated into room coordinates using WebXR pose tracking.
- **AR with simulated magnet**: places a virtual 3 A·m² bar magnet about 60 cm in front of you. Needs WebXR only.
- **Preview, no AR**: a virtual sensor sweeps a Lissajous path around a simulated magnet. Runs on any device.

## Requirements for AR

- Android phone with Chrome and Google Play Services for AR (ARCore)
- For real readings: enable **Generic Sensor Extra Classes** in `chrome://flags` and relaunch Chrome
- Served over HTTPS (GitHub Pages is fine)

iOS Safari has neither WebXR AR nor the raw Magnetometer API, so only the preview runs there.

## Controls

- **Recording / Paused**: toggles sample capture
- **View: total / anomaly**: anomaly subtracts the per-axis median of all cells
- **Grid**: 3, 5 or 10 cm cells; re-bins from raw samples
- **Export**: JSON of every raw sample

## Export format

```json
{
  "units": {"t": "s", "position": "m", "field": "uT"},
  "frame": "WebXR local reference space, +Y up",
  "columns": ["t", "px", "py", "pz", "bx", "by", "bz"],
  "samples": [[0.016, 0.01, -0.02, 0.03, 12.1, -47.9, -18.3], ...]
}
```

## Known limits

- Android may recalibrate the compass mid-session, shifting readings.
- The magnetometer sits a few cm from the camera; the phone's own parts bias it.
- Only static fields map cleanly; mains-frequency fields and moving metal blur.
