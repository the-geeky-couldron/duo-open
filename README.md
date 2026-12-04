# Duo Open

The iPhone "Duo" frosted-glass effect, playing system-wide or as a live
wallpaper on **any Android 13+ phone** — driven by **tilting the phone left or
right** on standard (non-foldable) phones, or by the **real hinge angle** on
book-style foldables — no root.

Forked from [marcoazeem/duo-open](https://github.com/marcoazeem/duo-open) and
based on the AGSL shader from
[Atomicx7/Duo-animation](https://github.com/Atomicx7/Duo-animation).

## What it does

- **Phone tilt mode (default on non-foldables, optional on foldables):** The
  whole screen acts as a single pane of frosted glass. Tilting the phone **left
  or right** sweeps frost, darkening, and perspective in from the tilted edge;
  returning upright settles smoothly back into focus. Forward/backward
  (topwise) pitching and in-plane rotation are ignored, so raising or lowering
  your phone never triggers false frost.
- **Hinge mode (default on foldables):** Each half of the screen acts as a pane
  of frosted glass hinged at the crease. While the phone is partly folded the
  moving half is blurred and darkened by how far it is from flat; as the hinge
  reaches 180° the picture settles into focus. Both panels take part: the cover
  screen frosts in from closed until the inner screen takes over (~20° on the
  OnePlus Open, ~85° on a Galaxy Z Fold — the app learns where your phone does
  it), then the inner screen picks up fully frosted and clears. Closing plays
  it in reverse.

It works over *everything* — your own wallpaper, icons, widgets, the lock
screen, whatever app is open — because it runs as an accessibility service
that draws a touch-transparent overlay above every window. There's also a plain
live wallpaper mode if you'd rather not enable an accessibility service (works
on both slab phones and foldables).

Two ways to draw the whole-screen effect (**Tune → How it's drawn**):

- **Snapshot** (default): captures the screen when motion starts and bends it
  through the shader. Smooth frost gradient, darkening and the perspective bend
  at the far edge — though the picture is frozen while it plays unless Shizuku
  fast live capture is enabled (and on foldables, a panel that has just
  switched on can't be captured for ~0.4 s; see below).
- **Live blur**: no screenshot at all. The system's own window blur
  (SurfaceFlinger cross-window blur, the thing behind the notification shade)
  is applied to the live screen through a handful of strip windows, each
  blurred by the radius the shader would use at that distance from the crisp
  edge/crease, with the darkening painted on top. Starts instantly, content
  keeps moving underneath, no capture rate limit. The frost is stepped rather
  than smooth and there's no perspective bend. Needs window blur enabled on the
  device (`WindowManager.isCrossWindowBlurEnabled`); the chip is greyed out
  otherwise, and battery saver can switch blur off system-wide.

## How phone tilting works

On devices without a hinge sensor, **Tune → What drives it** defaults to **Auto**
(which automatically selects **Phone tilt**). Foldable owners can also switch
between **Hinge** and **Phone tilt** anytime.

- **Left/right roll only:** Tracks side-to-side roll relative to your current
  holding angle via `TYPE_GAME_ROTATION_VECTOR` (gyro + accelerometer, immune
  to magnetic interference), with automatic fallbacks to
  `TYPE_ROTATION_VECTOR`, `TYPE_GRAVITY`, and low-pass `TYPE_ACCELEROMETER`.
  Using orientation quaternions means rolling left or right works identically
  whether the phone lies flat on a desk, is angled in your hand, or is held
  completely vertically.
- **Topwise pitch & spin ignored:** Swing-twist decomposition (`fold/TiltTracker.kt`)
  absorbs forward/backward (top/bottom) pitching and in-plane Z-spin into the
  neutral baseline so normal posture adjustments or rotating into landscape
  never cause phantom frost or drift.
- **Deadzone & auto-recenter:** Small hand micro-movements (~5°) keep the
  screen completely crisp. While actively tilting, the baseline stays locked so
  returning upright lands cleanly at 0° without opposite-edge overshoot; holding
  still at a new angle smoothly adopts that pose as clear (**Tune →
  Auto-recenter**, plus one-tap **Recenter** in the preview or Tune sheet).
- **Battery friendly:** Continuous motion sensors only run while actively
  needed — while the app preview is open, while the live wallpaper is visible,
  or (in whole-screen mode) while the screen is interactive. Sensors unregister
  immediately when the screen switches off or the wallpaper is hidden.

## One screen at a time vs. both screens on (foldables)

This matters more than anything else for how the effect looks, so it's worth
understanding before you judge it.

**Phones that only ever light one panel (OnePlus Open, and most book-style
foldables).** The cover screen switches *off* and the inner screen switches
*on* at ~10–30° into an unfold — there is never a moment when both are lit,
and no app can draw on a panel that is off. On top of that the freshly-lit
panel shows the system's own black-to-reveal for ~0.4 s before there is
anything to screenshot, and Android allows one screenshot per ~333 ms. So
the effect is necessarily two phases with a gap at the swap:

1. cover screen frosts in as you start opening → *swap: black, then the
   system reveal* → 2. inner screen picks up frosted and clears.

On a normal-speed open you see both; on a fast flick the second phase may
not have time to appear before you're at 180°, and it is skipped rather than
popping in late. Closing is the same in reverse. This is a platform limit
(mostly software: the OS turns the other panel off), not something the app
can work around without root.

**Phones that keep both panels on.** The service runs one engine per lit
built-in display, so if your phone leaves the cover screen on while the
inner screen is active, the cover and inner effects run side by side and the
handover has no gap: the cover frosts in from closed, the inner screen lights
up fully frosted exactly where it appeared, and both then clear together as
you reach flat. The cover's frost is one continuous curve — up to the
takeover angle, then back down over the same range the inner screen clears
over — whether or not the inner panel is lit, so nothing jumps when the
inner panel switches on or off. Closing is the mirror image.

I don't own such a device, so this path is verified only on an emulator with
a simulated second display (Android's *Developer options → Simulate
secondary displays*, plus `adb shell settings put global duoopen_test_displays 1`
so the service accepts it): both panels get an engine and play together.
Two emulator quirks to know when reproducing that: add the simulated display
*before* enabling the service (accessibility windows can't attach to one
added afterwards), and the emulator never changes display 0's physical mode
when folded, so display 0 always counts as the inner panel there. Drive the
hinge with `adb emu sensor set hinge-angle0 <degrees>`; the AVD derives its
CLOSED / HALF_OPENED / OPENED device states from it (0–30 / 30–150 / 150–180),
which is how the posture feed was checked.
Two things to know on real hardware: Android's screenshot rate limit is
global, so in **Snapshot** mode the second panel's capture lands ~0.35 s after
the first — **Live blur** has no such limit and is the better choice there;
and I'd like to hear how it behaves — please open an issue with
`adb logcat -s DuoOverlay` from one open/close; the log shows which displays
got an engine and when each captured.

## Install

Two editions, available from [Releases](../../releases) or the latest
[GitHub Actions](../../actions/workflows/build.yml) build artifacts
(`duo-open-apks`):

- **`DuoOpen-full.apk`** — full: whole-screen effect (accessibility service)
  plus the live wallpaper. Needs the restricted-settings dance below.
- **`DuoOpen-lite.apk`** — wallpaper only. No accessibility service is declared
  or compiled in, so Play Protect and restricted settings never get involved;
  the effect plays on the home/lock-screen wallpaper and icons stay sharp.
  Separate app id (`com.duoopen.lite`), so it installs alongside the full
  edition.

Full edition:

1. Download `DuoOpen-full.apk` and install it.
2. Open **Duo Open** → **Tune** → **Turn on** → enable *Duo Open full-screen
   fold* in Accessibility.
   - Android 13+ blocks accessibility for sideloaded apps until you allow
     it. If the toggle is greyed out: tap it once so Android refuses you,
     then go to *Settings → Apps → Duo Open → ⋮ (top right) → Allow
     restricted settings* and try again. **Tune → Toggle greyed out?** walks
     through it with deep links.
   - Samsung: turn off *Settings → Security and privacy → Auto Blocker*
     first if the option is missing.
   - Or skip the whole check by installing over USB — apps installed with
     `adb install` aren't restricted:
     `adb uninstall com.duoopen; adb install DuoOpen-full.apk`
3. Tilt the phone left or right (or fold/open on a foldable). **Tune → Test**
   replays the effect on demand.
4. Optional: install [Shizuku](https://shizuku.rikka.app/), start it (wireless
   debugging or a computer — once per boot), then **Tune → Shizuku mode →
   Authorise**. See *Shizuku mode* below — enables fast live capture on any
   phone (keeping content moving under the frosted glass) and continuous hinge
   angles on Galaxy Z Folds.

The **Tune** sheet has **What drives it** (`Auto` / `Phone tilt` / `Hinge`),
tilt range, auto-recenter, recenter, strength, frost, darkening, eye distance,
foldable panel options (in Hinge mode), the Shizuku switches, and a tilt /
hinge simulator.

Wallpaper-only mode: **Set wallpaper** in the app (home + lock screen). Works
on any Android 13+ phone — only the wallpaper reacts in that mode while icons
stay sharp.

## Privacy

Motion sensors used in phone-tilt mode require no runtime permissions and are
only read in memory while the preview, wallpaper, or screen is active.

The accessibility service takes a screenshot of the display when an effect
starts and keeps it in memory only while the overlay is on screen. Nothing is
stored, logged or sent anywhere; the app has no network permission. Screens the
system marks secure (banking apps, DRM video) can't be captured and the effect
simply doesn't play there.

With **Shizuku mode** on, a helper process running with ADB (shell)
privileges does the capturing instead — again only into memory, only while
the fold plays, and it refuses frames that contain secure content. For the
Samsung continuous angle it also tails the system log, but only for two
tags: the sensor HAL's (`sensors-hal`), of which it parses just the two
hinge sensors' readings and the hall sensor's shut/open line, and Samsung's
fold wallpaper (`SprWallpaper|FoldInteractive`), of which it parses just the
replies to Duo Open's own pings. Nothing else is read. Both helpers exit when
the service stops, and none of it runs unless you authorise Duo Open in
Shizuku.

Without Shizuku the service also listens to the system's fold posture
(closed / tent / half-open / open) through a hidden Android API, the same
signal that decides which screen is lit. Nothing is sent anywhere.

## Known limits

- **Phone tilt on devices without a gyroscope:** Falls back to gravity /
  accelerometer sensing, which tracks left/right roll when the phone is flat or
  angled, but cannot observe turning around the vertical axis when the phone is
  held completely vertically (90°).
- **Static snapshot while holding a tilt:** In whole-screen Snapshot mode
  without Live blur or Shizuku fast live capture, the overlay fades out after
  holding still (~1 s) and recenters so the live screen is never stuck behind a
  frozen screenshot.
- On foldables that light one panel at a time there is an unavoidable gap at
  the panel swap, and on a fast flick the second phase may not appear at all
  — see *One screen at a time vs. both screens on* above.
- If you stop partway mid-fold (tent mode) the overlay fades out after ~0.7 s
  so the live screen isn't hidden.
- Reinstalling the app turns the accessibility service off again.
- **Stops-only hinge sensors.** Galaxy Z Folds only let apps read three
  hinge positions — `hinge_angle` reports 0 / 90 / 180 (`resolution 90°`),
  measured on a Fold 7 and a Fold 8; Samsung's continuous `folding_angle`
  sensor needs a system permission. Without Shizuku the fold can't follow
  your hand there: each posture or stop change plays a timed ease instead
  (the cover frosts in as soon as the system says *tent*, before the first
  90° report; the inner screen picks up frosted and clears once the open
  stop arrives). **Tune** says so when it detects one, and **Copy sensor
  report** dumps every hinge-related sensor and posture for a bug report.
  **Shizuku mode** lifts the limit — see below. The Pixel Folds and the
  OnePlus Open expose a continuous angle.

## How the hinge is followed

What the shader draws each frame comes from `fold/HingeAngleSource.estimate`,
not straight from the last sensor event:

- **Fine sensors** (OnePlus Open, Pixel Fold: ~1° steps at ~50 Hz) get a
  ~25 ms lead from their measured speed, fading out as soon as events stop,
  which takes the sensor pipeline's latency out of the ease without
  overshooting when you stop.
- **Sparse sources** (Samsung's sensor log via Shizuku: a reading every
  ~5°) are tracked between readings (`fold/HingeTracker.kt`): speed from
  consecutive readings of the same sensor, position carried forward from
  each sensor's last reading, and a glide that eases off before the point
  the next reading must have come from — so a hand that slows down meets a
  frost that slows down, and the frost never moves backwards mid-fold.
- **Fold posture** from the hidden `DeviceStateManager` (no Shizuku) —
  CLOSED is authoritative everywhere (the OnePlus hinge goes quiet at ~30°
  on a close; the posture says when it's shut), and on a stops-only sensor
  TENT / HALF_OPENED / OPENED stand in for the angle, arriving before the
  stops do.
- **The panel-swap angle is learned.** Whenever a swap is seen with a
  continuous angle (display 0 flipping modes, a second display lighting, or
  Samsung's TENT→HALF_OPENED), the angle is remembered (`fold/HingeProfile`,
  across restarts). The cover is fully frosted exactly there and the inner
  screen clears from exactly there — ~20° on the OnePlus Open, ~85° on a
  Galaxy Z Fold, whatever a Pixel does. Until learned: 85° where the phone
  exposes a device state, else 20°. **Tune → Forget learned angles** resets
  it.
- **Pausing mid-fold** (tent, flex mode) still fades the overlay out after
  ~0.7 s so the live screen shows; moving the hinge another ~6° brings it
  back with a fresh capture instead of leaving the rest of that fold bare.

## Build & CI

```
./gradlew assembleFullDebug      # debug-signed, full edition
./gradlew assembleLiteRelease    # wallpaper-only edition
./gradlew assembleRelease        # both editions, signed with keystore.properties if present
./gradlew testFullDebugUnitTest  # JVM tests: tilt tracker, hinge tracker, shader mapping, Samsung log parser
./gradlew testLiteDebugUnitTest  # JVM tests for the lite flavor
```
The `full`/`lite` product flavors differ only by `src/full` (accessibility
service, overlay, setup guide) and `src/lite` (stubs); everything else is
shared.
Release signing reads `keystore.properties` in the project root
(`storeFile`, `storePassword`, `keyAlias`, `keyPassword`); without it the
release build uses the debug key.

**GitHub Actions (`.github/workflows/build.yml`):** Automatically runs the unit
tests and builds both `DuoOpen-full.apk` and `DuoOpen-lite.apk` on every push
to `main`/`master`, pull request, version tag (`v*`), or manual dispatch. APKs
are uploaded as the `duo-open-apks` workflow artifact, and pushes to `main`
automatically publish/update the **Latest Build** GitHub Release (pushing a
`v*` tag creates a versioned release). Optionally set repository secrets
`KEYSTORE_BASE64`, `KEYSTORE_PASSWORD`, `KEY_ALIAS`, and `KEY_PASSWORD` to sign
CI builds with your release keystore.

Handy adb bits: enable the service with
`adb shell settings put secure enabled_accessibility_services com.duoopen/com.duoopen.overlay.FoldOverlayService`,
replay the effect with `adb shell am broadcast -a com.duoopen.DEMO`,
watch it with `adb logcat -s DuoOverlay`.

## Layout

```
.github/workflows/build.yml               CI workflow: unit tests, APK builds, artifacts & tag releases
app/src/main/res/raw/duo_unfold.agsl      frosted-glass shader (hinge split + whole-screen tilt modes)
src/full/…/shell/DuoShellService.kt       Shizuku user service: display capture, Samsung hinge log reader
src/full/…/shell/SamsungHingeLog.kt       parses the sensor-HAL and fold-wallpaper log lines
src/full/…/shell/ShizukuBridge.kt         app side: state, permission, binder calls
src/full/…/shell/SamsungAngleFeed.kt      feeds the shell reader's angles in; pings the fold wallpaper if set
fold/DuoShader.kt                         uniforms, hinge & phone-tilt mapping, fold placement
fold/TiltTracker.kt                       pure-Kotlin roll-only relative tilt tracker (pitch & Z-spin stripped)
fold/PhoneTiltSource.kt                   IMU sensor picker (game rotation vector / gravity fallback) & report
fold/VectorTiltFollower.kt                per-vsync Cartesian tilt smoother for left/right transitions
fold/HingeAngleSource.kt                  hinge sensor picker, external feed, posture, estimate(), report
fold/HingeTracker.kt                      carries the hinge between a sparse source's readings
fold/HingeProfile.kt                      learned panel-swap angle, persisted
fold/DeviceStateFeed.kt                   fold posture from the hidden DeviceStateManager
fold/TiltFollower.kt                      per-vsync ease; follows estimate() every frame
fold/Panels.kt                            inner vs cover panel from the display mode
overlay/OverlayFeature.kt                 per-flavor facade (full: the service; lite: stubs)
src/full/…/overlay/FoldOverlayService.kt  accessibility service: one engine per lit display, screen-on IMU gating
src/full/…/overlay/PanelEngine.kt         per-display effect: capture + overlay + hinge or phone-tilt tracking
src/full/…/overlay/FoldSurface.kt         snapshot surface, or live-blur strip windows
src/full/…/overlay/FoldOverlayView.kt     draws the snapshot through the shader (half-res layer)
wallpaper/DuoWallpaperService.kt          live wallpaper engine (phone tilt on any screen, or foldable hinge)
wallpaper/WallpaperImage.kt               picked image / generated default
ui/                                       Compose app: preview, Tune sheet, restricted-settings guide
settings/DuoSettings.kt                   shared tuning (SharedPreferences + StateFlow)
```

## Galaxy Z Fold 8 notes

- Measured 2026-09-26 (SM-F971B, Android 17). Two separate logical displays:
  0 is the cover (1248×1972); 1 is the inner panel (2448×1848), flagged
  `FLAG_PRESENTATION` and **off** whenever the phone is closed. On a normal
  open the OS turns the cover off and puts the inner panel under display 0,
  exactly like the OnePlus — the phone does *not* keep both screens on while
  you fold it. Its `CONCURRENT_INNER/OUTER_DEFAULT` device states exist but
  are only entered when an app asks for dual-screen (camera cover preview,
  Interpreter); the service accepts the second built-in display when that
  happens (it matches the default display's name, "Built-in Screen").
- Public `hinge_angle` reports only 0 / 90 / 180. Without Shizuku the fold
  plays as timed eases: the cover frosts in when the device state says TENT
  (which on a Z Fold 8 Ultra arrives ~0.4 s before the first 90° report),
  the inner panel lights at ~85° (HALF_OPENED), its capture takes ~0.2–0.3 s,
  then it clears when the open stop arrives. With Shizuku the sensor HAL's
  log gives a reading every ~5° and the fold follows your hand.
- One UI has SurfaceFlinger window blur disabled, so **Live blur** is greyed
  out; Snapshot only.

## OnePlus Open notes

- Inner panel 2268×2440, fold splits the short side; display 0 swaps between
  the cover (1116×2484) and inner panels at ~10–30° depending on speed.
- The hinge sensor is wake-up only and sends nothing on registration, goes
  quiet at ~30° during a close, and idles anywhere from 0–5° when shut. The
  service compensates for all three (the device state's CLOSED, where
  available, is the definitive "shut").

## Related projects

Other takes on the same idea, useful for comparing approaches:

- [OrangeHubX/duo-open-for-galaxy](https://github.com/OrangeHubX/duo-open-for-galaxy)
  — Samsung-only fork of this app (Fold 8 Ultra) with the sensor-log angle
  source, early screen takeover through a device-state override, and black
  dips at the hand-overs. See Credits.
- [ServerReset/duo-open](https://github.com/ServerReset/duo-open) and
  [nihal711/Z-Fold-Duo-TEST](https://github.com/nihal711/Z-Fold-Duo-TEST)
  — forks of this app for the Galaxy Z Fold 7/8. The sensor picker and the
  coarse-sensor handling here follow what they found on Samsung hardware;
  Z-Fold-Duo also streams live frames through an embedded ADB shell process.
- [bunkaich/Folduo](https://github.com/bunkaich/Folduo) and its Fold 8 fork
  [sjw1933/Folduo](https://github.com/sjw1933/Folduo) — another take with
  the fold-wallpaper angle via Shizuku; documented the Fold 7 vs Fold 8
  wallpaper log formats.
- [iamkeeler/FoldFX](https://github.com/iamkeeler/FoldFX) — no screenshots:
  a transparent overlay with compositor blur behind it, plus scrim and light
  sweep. Live content and no accessibility service, but no perspective and
  nothing over the lock screen.
- [keepYaoung/android-also-could-fold](https://github.com/keepYaoung/android-also-could-fold)
  — Samsung compositor snapshots via a local ADB client.
- [mossan819/DuoFoldWallpaper](https://github.com/mossan819/DuoFoldWallpaper),
  [StepFPV/foldwall](https://github.com/StepFPV/foldwall),
  [Ant-lib/hingewave](https://github.com/Ant-lib/hingewave) — live-wallpaper
  only variants.

## Shizuku mode (optional)

[Shizuku](https://shizuku.rikka.app/) lends apps ADB-level helpers without
root (you start it once per boot over wireless debugging or a computer).
When Duo Open is authorised in Shizuku, **Tune → Shizuku mode** offers:

- **Fast live capture.** The screen is captured through a shell-side helper
  using the hidden WindowManager display capture, with Duo Open's own overlay
  excluded — no one-per-333 ms limit, ~50 ms even on a panel that has just
  switched on, and the picture under the frost is re-captured at ~12 fps so
  it stays *live* instead of frozen.
- **Continuous hinge angle on Samsung foldables.** The public sensor on a
  Galaxy Z Fold only reports 0°/90°/180°. Samsung's own hinge sensors,
  `folding_angle` and `lid_angle_fusion`, need a system-only permission —
  but the sensor HAL writes each step of both to the system log (every 11°
  and every 10°, interleaved: a reading every ~5°, with the time it was
  sampled), over the whole fold and whatever is on screen. The shell helper
  reads just those lines and the fold tracks your hand, with nothing else to
  set up. If Samsung's built-in "Fold interactive" home wallpaper is set as
  well, Duo Open also pings it ~30×/s and takes its 1° readings while it is
  visible, dropping back to the sensor log the moment an app covers it.

The capture and the wallpaper angle were worked out by **Duo Fold Live**,
the sensor-log angle, the between-readings tracking and the posture feed by
**Duo Open for Galaxy** — see Credits. Without Shizuku everything falls back
to the accessibility screenshot, the public sensor and the fold posture.

## Credits

- **[marcoazeem/duo-open](https://github.com/marcoazeem/duo-open)** (MIT) —
  the upstream foldable Duo Open app this fork extends with non-foldable
  phone-tilt support and automated APK builds.
- **[Atomicx7/Duo-animation](https://github.com/Atomicx7/Duo-animation)** —
  the frosted-glass fold shader (Metal → AGSL port) this project started from.
- **[joeconsorti/duo-fold-live](https://github.com/joeconsorti/duo-fold-live)**
  (MIT) — an independent Fold-8-only take on the same idea. Its authors
  found the Samsung fold-wallpaper angle source and the shell-side display
  capture with layer exclusion; Duo Open's Shizuku mode re-implements those
  techniques and follows their capture-API resolution and log-format
  findings. Thank you.
- **[OrangeHubX/duo-open-for-galaxy](https://github.com/OrangeHubX/duo-open-for-galaxy)**
  (MIT) — a Samsung-only fork of this app, developed on a Galaxy Z Fold 8
  Ultra. It found that Samsung's sensor HAL logs the real hinge angle in
  10–11° steps, wrote the tracker that carries the hinge between those
  readings, and read the fold posture from the hidden device-state API;
  `HingeTracker`, `DeviceStateFeed` and the sensor-log parsing here are
  adapted from it, and the learned panel-swap angle follows its lead.
  Thank you.
- **[Shizuku](https://github.com/RikkaApps/Shizuku)** (Apache-2.0) — the
  ADB-assisted access behind Shizuku mode.
- **[AndroidHiddenApiBypass](https://github.com/LSPosed/AndroidHiddenApiBypass)**
  (Apache-2.0) — lets the app read its own window's layer id for capture
  exclusion.

See [THIRD_PARTY_NOTICES.md](THIRD_PARTY_NOTICES.md). These credits don't
imply the upstream authors endorse this app.

## License

MIT — see [LICENSE](LICENSE).
