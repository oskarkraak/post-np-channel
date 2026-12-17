# PNPC Entropy Check (prototype)

An Android app that measures whether a phone's camera can produce pad randomness the way the user journey describes ([user-journey.md](../../docs/user-journey.md) §5.2): torch on, the phone lying on its back on a sheet of white paper. It's a measurement tool, not a messenger. **Its output files are test data, never pads.**

## How to use it

1. Build the APK (see [Building](#building)) and install `app/build/outputs/apk/debug/app-debug.apk` on a phone with Android 10 or newer. Copy it to the phone and open it, or run `adb install app/build/outputs/apk/debug/app-debug.apk`. Android will ask you to allow installs from the app you open it with, because it isn't from the Play Store.
2. Open **PNPC Entropy Check** and allow camera access.
3. Tap **Check camera**. This takes a second and shows whether the phone offers what the test needs.
4. Tap **Calibrate**. You get 10 seconds to lay the phone on its back, screen up, on a sheet of white printer paper. The torch comes on; leave the phone still for about a minute. The result is **PASS** or **FAIL**, with reasons.
5. Optional: tap **Overnight run** in the evening, with the phone plugged in and lying the same way. It recalibrates, then generates test output all night at the target rate shown on the button (tap the target to change it). Tap **Stop** in the morning.
6. Tap **Export** to copy the results to `Download/PNPC-entropy/<run>` on the phone.

## What it measures

**Camera check.** The phone needs raw sensor frames (`RAW_SENSOR`), manual exposure control (`MANUAL_SENSOR`), a torch on the rear camera, and a Bayer or monochrome sensor.

**Calibration**, all with the torch on and only the green pixels of a central 1024 × 1024 region (green pixels get the most light, as in Sanguinetti et al. 2014):

1. **Light level.** At the sensor's lowest ISO, it searches for the exposure that fills the pixels to about half their range. Too bright or too dark at the limits is a FAIL with a hint.
2. **Photon transfer curve.** At about ten exposure times it captures frame pairs and plots the noise variance against the mean signal. Photon shot noise makes variance grow in a straight line with the signal: variance = K × mean + read noise². A straight line (R² ≥ 0.98) confirms the noise is photon noise, and its slope gives the sensor gain K in digital units per electron.
3. **Processing check.** Noise reduction or other processing correlates neighbouring pixels or consecutive frames. It checks both correlations on frame differences: neighbours must stay below 0.1 and frames below 0.05.
4. **Sample bits.** From the shot noise alone, σ = √(K × mean), it picks how many bits of each pixel to use: k = ⌊log₂ σ⌋, shifted past the gain where K > 1. Because shot noise alone spreads each pixel over more values than the window holds, those bits come out close to uniform whatever fixed offset the pixel has. The unit tests check this on simulated shot noise with no read noise at all. Read noise is not counted.
5. **Statistical estimate.** It runs the NIST SP 800-90B *most common value* estimator on over two million samples.
6. **Credit.** It counts **half** of the k bits per sample as entropy, or the statistical estimate if that's lower. A sample with k = 3 is credited 1.5 bits.
7. **Extractor speed.** It times the extractor on all CPU cores.

**PASS** needs all of: the camera check, a reachable light level, a straight photon transfer curve, no processing found, k ≥ 2, and a statistical estimate of at least half of k.

**Overnight run.** The calibration's settings stay fixed, the exposure follows if the torch drifts, and every frame is checked before its bits are used:

- **Physics check:** the frame-to-frame noise variance must stay within 0.75–1.33 times what the calibrated curve predicts for the current brightness, and brightness must stay within range. Covering, moving or uncovering the phone fails this, and the frame is skipped.
- **SP 800-90B health tests:** the repetition count test and the adaptive proportion test (window 512) run on every sample, with cutoffs for a false alarm rate of 2⁻²⁰.
- **Extraction:** Toeplitz hashing, 4,096 input bits per block, output = credited entropy − 128 bits, so each block is within 2⁻⁶⁴ of uniform (leftover hash lemma).
- **Logging, once a minute:** frames, failures, brightness, noise ratio, rates, battery temperature and the phone's thermal status. The first 64 MiB of output is kept for statistical testing on a PC.

## Exported files

| File | What it's for |
|---|---|
| `report.txt` | Calibration results and the PASS/FAIL reasons |
| `ptc.csv` | Photon transfer curve points |
| `samples-<k>bit.bin` | One k-bit sample per byte, for NIST's `ea_non_iid` tool: `ea_non_iid samples-3bit.bin 3` |
| `soak.csv` | Overnight log, one row a minute |
| `extracted-TEST-ONLY.bin` | Extractor output for tests such as `ent` or dieharder. Never use it as a pad |

## Testing so far

- **Unit tests (23, on the PC).** The tests cover:
  - the Toeplitz extractor against a bit-by-bit definition;
  - health-test cutoffs against independently computed values;
  - the photon transfer fit on simulated sensors;
  - whether the sample bits are uniform from shot noise alone.

  The overnight loop also runs against a simulated sensor:
  - clean shot noise is used, and the extracted bytes look uniform;
  - smoothed frames are rejected;
  - a dimming torch is followed;
  - darkness pauses generation;
  - the target rate holds.
- **Android emulator.** The emulator's camera offers raw frames, manual exposure and a torch, so the whole app ran end to end: check, calibration, report and export. Its camera renders a synthetic scene, not sensor noise, and calibration rejected it for four reasons:
  - a curved photon transfer curve (R² 0.83–0.94);
  - neighbouring pixels correlated at about 0.9;
  - correlated frames;
  - too little noise.

  The NIST statistical estimate alone would have passed it (0.996 of 1 bit), which is why the physics checks come first.
- **One real phone.** Calibration passed, at 2.1 Mbit/s, but only with no light leaking in around the phone. The thresholds still need tuning on more phones.

## Building

JDK 17 and the Android SDK (platform 36). Run `gradlew testDebugUnitTest assembleDebug`; the APK lands in `app/build/outputs/apk/debug/`. The build downloads the Android Gradle plugin and JUnit from Google's Maven repository and Maven Central.

## Limits of this prototype

- **The Toeplitz seed comes from Android's random generator.** The seed may be public, and physical noise can't adapt to it, but a reviewer may prefer a seed from an earlier camera run.
- **Only one estimator runs on the phone.** The full SP 800-90B set runs on a PC with NIST's tool on the exported samples. Restart tests aren't collected.
- **Thresholds are first guesses.** They need tuning on more phones.
- **The screen stays on**, dimmed, because Android stops camera access when the screen turns off.
- **Only one phone generates.** Combining two phones is for the real app.
- **It reads only a central 1024 × 1024 patch** of the sensor, so the overnight run is slower than a full app would be. Calibration also reports the rate a full app could reach from the whole sensor.
- **The APK is debug-signed**, so it can't be updated by a future release-signed build without uninstalling first.
