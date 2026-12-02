# Auto TDP (beta): design and test plan

Status: proposal, no code written. Inspired by the idea behind PULSE's AutoTDP
(GPL-2.0): hold a target FPS at the lowest power. The controller below is an
independent design; no PULSE code is copied.

## 1. Goal and scope

- Per-game, opt-in, **off by default**. A new `AUTO` option on a per-app tuner
  profile: target FPS (30 / 40 / 60 / 120) and a bias (Efficient / Balanced /
  Smooth).
- While a game with Auto is in front, adjust the CPU efficiency cluster, CPU
  performance cluster and GPU **max caps** in small steps so FPS stays at the
  target with the least clock (and so the least power and heat).
- Out of scope for the first version: core parking, the fan (it keeps using the
  user's fan mode; the fan loop is not touched), frame-time/jank rules, power
  ceiling, learning across sessions.
- Respects the tuner master switch (`Prefs.tunerServicesEnabled`).

## 2. Inputs (what we have and what is missing)

Available now from `PerfSampler.sample(context, wantFps)` / `PerfStats`:
`fps` + `fpsValid`, `cpuUsage`, `gpuUsage`, per-core usage, `cpuTempC`,
`gpuTempC`, `powerW` (battery draw, handles charging), `cpuHz`/`gpuHz` versus
their caps, `charging`, foreground package.

Missing / weak:
- **Frame-time and jank.** FPS is an integer from a SurfaceFlinger frame counter
  over ~0.6 s windows through a root script. PULSE also uses worst
  present-to-present time and late-frame counts; we do not read those. Phase 4.
- **Sampler cost and sharing.** The FPS script dumps SurfaceFlinger via PServer.
  Auto must reuse the overlay's sampler results (or one shared sampler) so two
  loops never run the script at the same time.
- **FPS validity.** Loading screens, menus, frame limiters and VRR can look like
  low FPS. The controller must treat `!fpsValid` and big FPS swings as "hold".

## 3. Controller (pure Java, no Android types)

`AutoTdpController.step(Inputs, long nowMs) -> Decision` where `Decision` is a
set of per-domain target caps (as indices into the device frequency tables) and a
reason string. Everything about the device is passed in, so it is unit-testable.

Cadence: one step about every 2 s. Step size 1 table entry (about 5 %) per
domain per step. Hard floors: CPU 35 % and GPU 40 % of max (tunable), never below
the user's own profile minimum.

Rules, in priority order; the first that fires decides the step:

1. **Hard thermal trim.** Either temperature >= trip (default 90 C): trim all
   domains one step, ignore floors and rate limits.
2. **Thermal ceiling.** Temperature >= bias ceiling (82 / 84 / 87 C): hold, no
   raises, trim the hottest domain.
3. **Invalid FPS.** `!fpsValid` or charging-only data gaps: hold.
4. **Stall.** FPS below 20 or below 60 % of target for 2 steps: raise every
   domain two steps and clear learned floors.
5. **Undo.** A trim in the last 3 steps followed by FPS below `0.97 x target`:
   undo that trim and raise that domain's floor by one step.
6. **Below target.** FPS below `0.97 x target`: raise the busiest domain (highest
   utilisation per cap) one step.
7. **Harvest.** FPS steady (low variance over 3 steps) and at or above
   `0.97 x target`, and not within `1.08 x target` jitter: trim the domain with
   the lowest utilisation one step, but not below its floor.
8. **Hold.**

Oscillation guards: a hysteresis band (0.97 / 1.08), a floor ratchet after each
undone trim, a cool-down of 3 steps after any undo, and a rate limit of one
domain change per step. Floors decay after about 150 calm steps.

All thresholds live in one `AutoTdpParams` object so the simulator and the device
use the same numbers.

## 4. Integration

- **Writing caps.** Reuse what per-app profiles already do: Auto computes a
  `TuneConfig`, stores it with `Prefs.setTuneTargets`, and the existing
  `PerfTuneService` hold enforces it against the vendor service lifting caps.
  Auto never writes sysfs directly.
- **Host.** A small `AutoTdpEngine` run like `FanEngine`: hosted by the
  accessibility service when connected (no notification), otherwise a foreground
  service. Same start gates as the other tuner services.
- **Config.** `TuneConfig` gains `autoFps` (0 = off) and `autoBias`. Stored per
  app in `TuneStore`, so the existing per-app UI and "USE GLOBAL" flow apply.
- **UI.** An `AUTO` chip next to `TUNER` / `HOLD` in the tuner header, and a
  target-FPS + bias row in the per-app profile.
- **Interplay.** The user's profile caps are the ceiling: Auto only moves below
  them. HOLD's temperature stepping is paused while Auto is active for that app.
  The big-core boost keeps working. The fan loop is not involved.

## 5. Safety

- Release (restore the profile caps, clear floors) when: the game leaves the
  foreground, the screen turns off, Auto or the master switch is turned off, the
  service stops, or the sampler goes silent for more than 10 s.
- Benchmarks are excluded unless bound explicitly (`com.futuremark.`, `com.ul.`,
  `com.primatelabs.`, `com.antutu.`, `com.glbenchmark.`).
- Never raise above the profile caps; never trim below the floors; a trip always
  wins over everything else.
- If the process is killed, the caps stay at the last value, which is lower than
  the profile, so it is safe for heat but may hurt FPS. The existing hold and a
  future watchdog restore the profile on restart.
- Ship in **shadow mode** first: decisions are logged, nothing is written.

## 6. Test plan

**A. Unit tests (no device), table-driven.** A plain Java test runner under
`tools/test/` (no Gradle; compiled with the same JDK as `build.sh`). One test per
rule: trip beats everything; invalid FPS holds; stall raises two steps; undo
reverts the trim and raises the floor; harvest only above 0.97 x target and only
when steady; floors respected; hysteresis; cool-down; rate limit; release resets
state. Also covers `FanCurveController`, `FanCurve.dutyAt` and `FanTempGuard`,
which would have caught the five-slot median bug.

**B. Closed-loop simulator.** A synthetic game: FPS is the lower of a CPU limit
and a GPU limit that depend on the caps, plus noise, load phases (menu, fight,
loading) and optional frame limiter; power and temperature follow simple models.
Assertions: converges within N steps; no oscillation (cap changes per minute below
a bound); never leaves FPS below 0.9 x target for more than M steps in steady
phases; recovers from a stall; obeys thermal trip.

**C. Replay.** Add a `PavoAutoTdp` log line per step (inputs, rule, decision).
Capture logs on the Odin 3 and replay them through the real controller with no-op
writers to catch regressions in decisions (not an FPS predictor).

**D. On-device checklist** (needed before it leaves beta):
- 3 games at 30 / 60 FPS targets: average watts and temperatures versus stock
  caps over 15 minutes, FPS held, no visible stutter.
- Menu and loading screens do not cause runaway trims or raises.
- App switch, screen off, process kill, master switch off, charging.
- The fan loop's behaviour is unchanged; listen at idle and under load.
- Shadow-mode logs match what the live controller would have done.

## 7. Phases

Status: phase 1 is done (`AutoTdpController`, `AutoTdpParams`, rule tests and a
closed-loop simulator in `tools/test`, run with `tools/test/run.sh`). Phase 2
(shadow mode) is in: `AutoTdpShadow` runs the controller against the real FPS,
temperatures and utilisation while a game is in front and logs what it would do
(`adb logcat -s PavoAutoTdp`), applying nothing. The `AUTO` chip in the Performance Tuner header opens the Auto TDP window
(`AutoTdpDialog`): on/off (off by default), target frame rate (30/40/60/120) and
mode (Efficient/Balanced/Smooth), saved globally. It reads the overlay's
sample through `PerfStatsHub` (the FPS script keeps static state, so there must be
one sampler) and falls back to its own sampler when the overlay is not running.
Note that the device keeps its real caps, so FPS does not react to the virtual
trims: the log shows FPS validity and stability, headroom and which rules would
fire, not how the game responds to lower caps. Live mode (phase 3) is still to do.

0. Prerequisites: shared sampler, GPU cap drift check in `PerfTuneService`, unit
   test runner, `AutoTdpParams`.
1. `AutoTdpController` plus unit tests and the simulator. No device writes.
2. Shadow mode on device (log only), collect replay fixtures.
3. Live, opt-in, per-game, one domain at a time (GPU first), then all three.
4. Frame-time / jank input, power ceiling, learned floors across sessions,
   optional core parking.

## 8. Open questions

- Is the integer FPS from the SurfaceFlinger counter stable enough at 2 s
  windows, especially for 30 FPS games and VRR panels? Prototype in shadow mode.
- Do we cap the two CPU clusters independently or together? The Odin has an
  efficiency cluster (C0-C5) and a performance cluster (C6-C7).
- How should Auto behave when the user changes a preset or the firmware
  performance mode mid-game (probably: release and re-arm on the next stable
  window)?
- Bias to watt-limit mapping (PULSE uses about 11 / 12.5 / 14 W on the Odin 3):
  measure on our device before picking defaults.
- Licensing: keep the implementation independent of PULSE (GPL-2.0).
