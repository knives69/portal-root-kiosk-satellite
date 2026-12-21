# Meta Portal Root — `portal-root-kiosk-satellite` (fork)

**Per-boot root, hardening and wake-word stack for Meta Portal / Portal+ (`aloha`, Android 9).**

This is a maintained fork of [itsgreat2misha/portal-root-kiosk-satellite][upstream] (which is
archived). Upstream was a host-side provisioner for a Portal in kiosk mode; **this fork is what
actually runs on the device today**: an on-device **autoroot helper** that re-establishes `uid 0`
on every boot with no host attached, a **production `apply.sh`** that applies the verified system
tunings as root at boot, and a **hardware DSP wake-word app**.

Verified on **Meta Portal+ (1st gen, `aloha`, Qualcomm msm8998)** — see [Tested target](#tested-target).

| capability | how | evidence |
|---|---|---|
| **Root every boot** | `autoroot-helper` APK + the CVE exploit `.so` + Shizuku handoff — no host, no cable | `shizuku_server` runs as **uid 0**; `boot → root ≈ 2 min 10 s` |
| **Boot hardening (`apply.sh`)** | 3 CPU/bus floors via the vendor perf HAL, post-boot watchdog, 10 log tags silenced, fixed location, camera app-op guard, artifact manifest + self-repair | `apply.log` (`uid=0`, `release_verify=OK`, `camera_appop=allow`, `fin`) |
| **Wake-word (DSP)** | `apps/heyportal` — enrolls `HEY_PORTAL_FB` in the Knowles/Qualcomm DSP via Meta's `IAudioServiceManager` (needs uid 0) and fires Google Assistant | `ENROLLED kw=HEY_PORTAL_FB enrollId=1`; detections at confidence ≥ 0.99 |

---

## Tested target

| item | value |
|---|---|
| device | Meta Portal+ 1st gen — platform `aloha`, SoC Snapdragon 835 (`msm8998`) |
| Android | 9 / API 28 |
| build | `PKQ1.191202.001` · incremental `1041515800015050` · `Tue Oct 14 11:27:50 AM PDT 2025` |
| fingerprint | `Facebook/aloha_prod/aloha:9/PKQ1.191202.001/1041515800015050:user/prod-keys` |
| kernel | `4.4.153+ #1 SMP PREEMPT Tue Oct 14 11:36:39 PDT 2025` |
| boot state | AVB `verifiedbootstate=green`, `ro.secure=1`, `ro.debuggable=0` (locked user build) |
| ADB | over TCP `5555` (`persist.adb.tcp.port=5555`) or USB |

Other `exploit/targets/` entries exist for sibling builds; **only `portal-aloha-1041515800015050`
is validated here**. `autoroot.conf` carries that fingerprint and the helper refuses to attempt root
on a mismatch (`EXPECTED_FINGERPRINT`).

Hardware notes that shape everything below: there is **no GNSS hardware** (location has to be
simulated) and the only kernel/user attack surface that is stable on this build is the one in
`exploit/src`.

---

## How it works

```
 boot (Android 9, user build, AVB locked)
   │
   ├─ ~boot+20 s  autoroot-helper (direct-boot aware, LOCKED_BOOT_COMPLETED)
   │                connects to adbd on 127.0.0.1:5555 (adbkey in app data)
   │
   ├─ boot+60 s   BootFlushGuard satisfied (protects the WiFi config store flush)
   │                meanwhile, in parallel:
   │                  · memstart  from `bugreportz`: watch the growing dumpstate .tmp for
   │                    `memory : 0x…` (incremental scan, ~28 s), then stop dumpstate
   │                  · KASLR     from `simpleperf` sampling (~3-4 s)
   │
   ├─ attempt      run `sh run.sh <kaslr> <memstart> <n>` with env from env-odd.sh/env-even.sh:
   │                  · LD_PRELOAD=/data/local/tmp/preload-portal.so into `/system/bin/true`
   │                  · the exploit lands inside a privileged child of the boot window
   │                  · camera is muted for the window (appops CAMERA ignore → allow after)
   │
   ├─ verdict      helper polls attempt.log for `WATCH_CFI_OK=1 … ROOT=1`
   │                  · WIN → checks the root daemon answers `ID uid=0`; cuts the shell
   │                    immediately (no fixed 120 s grace)
   │                  · FAIL → fail-fast watchdog; orphan sweeps; bounded retries
   │
   ├─ handoff      launches Shizuku (libshizuku.so) as root → `shizuku_server` uid 0
   │
   ├─ apply.sh     runs as uid 0 through the root daemon (port 37373) before the daemon stops
   │                  (see § What apply.sh does)
   │
   └─ done         daemon stops; `state: done_boot=…`; `result: RESULT=started · LOCK_REPAIR=ok`
```

**Measured boot timeline** (Portal+, helper 1.20.3):

| milestone | time from boot |
|---|---|
| helper starts (direct-boot) | +21 s |
| `BootFlushGuard` ok / attempt starts | +60 s (discovery finishes inside the wait) |
| exploit lands (WIN) → early cut | +126 s |
| **`shizuku_server` uid 0** | **+130 s = 2 min 10 s** |
| **`apply.sh` finished (`fin`)** | **+154 s = 2 min 34 s** |

Evolution of the autoroot landing time: `6:03` (first working stack) → `3:59` (early cut on WIN)
→ `3:08` (discovery overlapped with the guard) → `2:08–2:10` (helper 1.20.x: `.tmp` scan,
handoff in 3 s). Current floor ≈ 2:05: guard 60 s + exploit 61–66 s + handoff 3 s.

Notes:
* **Reboot while nobody is in front of the camera** when you want the best odds. Presence work
  (aiservice CV + camera) adds load in exactly the landing window.
* The exploit is a race: a landing can occasionally fail (`WATCH_CFI_OK=0…` or a panic, which
  reboots). The helper counts attempts in a session (default `MAX_ATTEMPTS=8`), reboots for a
  clean attempt on failure, and is **idempotent across reboots** (budget persisted in `state`).
* The daemon (`/data/local/tmp/portal-root-daemon`, `ID` / `EXEC` / `STOP` on `127.0.0.1:37373`)
  exists only inside the privileged window and is stopped after the Shizuku handoff.

---

## Repository layout

| path | what it is |
|---|---|
| `autoroot-helper/` | **on-device orchestrator APK** (1.20.3): `AutorootService`, `AttemptWatchdog`, `BootFlushGuard`, `AdbClient`, `FailureBudget`, `OrphanSweep`, `BootReceiver`, `AutorootActivity`; `run.sh` and `Makefile` |
| `device/` | the staged on-device files: **`apply.sh`** (v8+3c boot hardening), `run.sh` env pairs `env-odd.sh` / `env-even.sh`, `autoroot.conf` |
| `exploit/` | the CVE exploit sources (`src/root.c`, `fops.c`, `common.h`, …) with per-target configs in `targets/`; `Makefile` builds `build/preload-<target>.so` (NDK, arm64) |
| `root-daemon/` | source of **`portal-root-daemon`** (uid-0 bootstrap, protocol in `README.md`) |
| `apps/heyportal/` | **Hey Portal** app: DSP wake-word daemon + dashboard (sources, `build.sh`, signed APK, [own repo][heyportal]) |
| `exploit-sentinel/`, `helper/`, `presence-helper/`, `shizuku-helper/`, `uid1000-helper/` | companion helper APKs used along the history (Shizuku helper, presence tooling, uid-1000 experiments) |
| `tools/` | the upstream host provisioner (`provision_portal.py`), Java control tools (`PortalComponentCtl`, `PortalAccountCtl`, `PortalAudioCtl`, …) and their NDK builds |
| `tests/` | python tests for the autoroot helper flows: failure budget, boot guard, adbkey rotation, etc. |
| `analysis/` | diagnostic probes and scripts kept from the research phase |
| `artifacts/` | notes about large files excluded from git (exact firmware pieces can be rebuilt from public OTA) |
| `assets/` | banners and images |
| `DEVICE.md`, `FORK.md`, `CHANGELOG.md` | device reference (verified artifacts, hardening, restore), fork history, change log |
| `android-env.mk` | shared build paths (SDK/NDK/build-tools/android.jar/keystore) |

Requires `adb`. Builds need a host with Android SDK + NDK (arm64), `javac`, `aapt`/`aapt2`, `d8`.

---

## Build

All makefiles read `android-env.mk`; override paths if your SDK lives elsewhere:

```sh
export ANDROID_SDK_ROOT=$HOME/Android/Sdk      # or ANDROID_HOME
export ANDROID_NDK_HOME=$ANDROID_SDK_ROOT/ndk/<version>

# 1) exploit .so (arm64, NDK clang, links libbinder_ndk)
make -C exploit PORTAL_TARGET=portal-aloha-1041515800015050
#   → exploit/build/preload-portal-aloha-1041515800015050.so   (deployed as preload-portal.so)

# 2) autoroot helper APK (signed with ./debug.keystore — same key across builds
#    so `adb install -r` upgrades in place and keeps files/adbkey)
make -C autoroot-helper
#   → autoroot-helper/build/portal-autoroot-helper.apk

# 3) root daemon (static arm64)
make -C root-daemon
#   → root-daemon/build/portal-root-daemon  (usually copied to /data/local/tmp/portal-root-daemon)

# 4) Hey Portal app (own repo — see apps/heyportal/README.md)
./apps/heyportal/scripts/build.sh
```

You also need an arm64 `simpleperf` binary at `/data/local/tmp/portal-simpleperf`
(`autoroot.conf`: `SIMPLEPERF=`). It is **not** in `/system` on this build.

---

## Deploy and run (host-side staging)

Everything is pure `adb`; no host-side daemon is needed after staging.

```sh
A="adb -s <portal-ip>:5555"
DIR=/data/local/tmp/portal-autoroot

# 0) ADB must be on: on the Portal, Settings → Debug → ADB Enabled
#    (Settings → System → About → tap "Build number" x7 reveals developer options if needed)

$A install -r -d autoroot-helper/build/portal-autoroot-helper.apk
$A shell "mkdir -p $DIR"

# device scripts and config
$A push device/apply.sh       $DIR/apply.sh
$A push device/run.sh         $DIR/run.sh
$A push device/env-odd.sh     $DIR/env-odd.sh
$A push device/env-even.sh    $DIR/env-even.sh
$A push device/autoroot.conf  $DIR/autoroot.conf

# payload, simpleperf, optional fixed-location helper
$A push exploit/build/preload-portal-aloha-1041515800015050.so /data/local/tmp/preload-portal.so
$A push <your-simpleperf-arm64>                                 /data/local/tmp/portal-simpleperf

$A shell "chmod 0755 $DIR/apply.sh $DIR/run.sh /data/local/tmp/preload-portal.so /data/local/tmp/portal-simpleperf"
$A shell "chmod 0644 $DIR/env-*.sh $DIR/autoroot.conf"

# 1) arm and reboot (nobody in front of the camera preferred)
$A shell 'rm -f /data/local/tmp/portal-autoroot.disable /data/local/tmp/portal-autoroot/state'
$A reboot
```

Wait for the landing (`service.log` appends `shizuku root ok pid=…`):

```sh
$A shell 'tail -8 /data/local/tmp/portal-autoroot/service.log'
$A shell 'cat /data/local/tmp/portal-autoroot/result'          # RESULT=started · LOCK_REPAIR=ok
$A shell 'cat /data/local/tmp/portal-autoroot/apply.log'       # ends with "fin"
$A shell 'ps -A | grep shizuku_server'                         # uid 0
```

### Files the helper owns (`/data/local/tmp/portal-autoroot/`)

| file | content |
|---|---|
| `autoroot.conf` | `MAX_ATTEMPTS=8`, `SESSION_WINDOW_SEC=3600`, `SIMPLEPERF=/data/local/tmp/portal-simpleperf`, `KASLR_OFFSETS=0x3354`, `EXPECTED_FINGERPRINT=…` |
| `env-odd.sh` / `env-even.sh` | `GHOSTLOCK_*` exploit knobs; `LD_PRELOAD=/data/local/tmp/preload-portal.so`; presence-cap stage flags |
| `apply.sh` | root boot actions (below) |
| `service.log` | orchestrator timeline (`attempt N of 8`, `discovered kaslr=…`, `camera_quiet=0/1`, `daemon up attempt=…`, `shizuku root ok pidx`) |
| `attempt.log` | raw exploit output (`WATCH_CFI_OK=… ROOT=… STEP=…`) |
| `apply.log` | output of `apply.sh` (as `uid=0 sid=u:r:shell:s0`) |
| `state` / `result` | per-boot state (`done_boot=…`), final result line |
| `watchdog.log` | post-boot core_ctl watchdog |
| `perf_handle` | last perf HAL lock handle (to release manually if needed) |

Disable autoroot without uninstalling: `adb shell touch /data/local/tmp/portal-autoroot.disable`.

---

## What `apply.sh` does (v8+3c)

`apply.sh` is executed **as uid 0** (`u:r:shell:s0`) every boot while the root daemon is alive.
Everything with verified effect is active; blocks that the `shell` domain cannot perform remain
**commented with evidence** (do not re-enable without a different domain).

Active:

1. **Three CPU/bus floors via `vendor.perfservice` (Binder)** — qualify the only path that works
   from `shell`: release → acquire one bundle:
   * KSM off (`0x42000000`)
   * `core_ctl.min_cpus = 0` for the big cluster (`0x41000000`)
   * `cpubw min_freq` (`0x41800000`)
   Verified by `perf_bundle=… handle=…` and `core_ctl.min_cpus=0`.
2. **KSM readback** via `ksmd` jiffies (`ksmd_delta=0`).
3. **Post-boot watchdog** (detached, dies by itself): waits for `vendor.post_boot.parsed=1`,
   re-checks `core_ctl/min_cpus` and re-acquires the bundle if `init.qcom.post_boot.sh` reset it.
4. **10 firmware log tags silenced**: `persist.log.tag.<TAG>=S` (QCamera, ImmortalSensors,
   aloha.*, …) — liblog honours them immediately and the value persists; `QCamera` drops from
   ~2,400 of 4,000 log lines to 0.
5. **Fixed simulated location** — `setlocation.dex` + `location.conf` (`40.3282 -3.7635`):
   a `TestProvider` for `fused`, `network` and `gps` (the firmware has no GNSS stack).
6. **Starts the Hey Portal root daemon** (`app_process … dev.portal.heyportal.daemon.RootDaemon`)
   so the DSP wake-word engine is live from boot; kills a previous instance first.
7. **Restores the camera app-op** (`appops set com.facebook.portal.aiservice CAMERA allow`) —
   the helper mutes the camera (`ignore`) during each root attempt and always restores it; this is
   the boot-time safety net.
8. **Artifact hardening**: creates `portal-release-<date>/` + `MANIFEST.sha256`, makes the boot
   artifacts root-owned `0555`, the autoroot dir sticky `1777`, and self-repairs anything that no
   longer matches the manifest (`release_verify=OK`). To intentionally update artifacts, create
   `.release-refresh` in the autoroot dir (the next run regenerates the manifest).

Commented (no effect from the `shell` domain — SELinux denies even `stat`): `printk`,
`lowmemorykiller/debug_level`, `vm/swappiness`, `cnss_diag`, thermal-engine renice,
`sdm.*.skip_validate`, `kallsyms`/`pstore` capture, the probe of aiservice data dir.

---

## Companion: Hey Portal (`apps/heyportal`)

A tiny `app_process` root daemon + app that uses Meta's own audio service
(`com.facebook.IAudioServiceManager`) to enroll one wake-word in the **Knowles/Qualcomm DSP**
(`HEY_PORTAL_FB`, fallback `HEY_FACEBOOK`, also `ALEXA`), and on detection fires
`android.intent.action.VOICE_COMMAND` (Google Assistant), plays a chime and wakes the display.

* Idle CPU cost: **0.0 % of one core** (the DSP does the listening).
* Control: loopback TCP `127.0.0.1:45454`, banner `HEYPORTAL_DAEMON v2 AUTH_REQUIRED` and an
  ephemeral 256-bit token delivered over Binder (`TokenReceiver`, signature permission).
* `FgTracker` accessibility service auto-dismisses the Assistant overlay after 15 s idle
  (TTS-aware, touch resets, safe `BACK`).
* Power profiles through `vendor.perfservice` while the screen is off: `BIG min=0 / max=1 @1344`
  and `LITTLE ≤1248` (deliberately **not** all-BIG-off: that can starve `mm-camera`).
* Source, APK and its own README: this repo `apps/heyportal/` and
  [`knives69/portal-heyportal`][heyportal].

---

## Safety rules (learned the hard way)

* **Never** `pm disable` / `pm clear` `com.facebook.portal.aiservice` (device 0 dies, presence
  state is lost; `pm clear` also wipes `mcs_information`, `files/adbkey`).
* **Never** stop `fwanalytics`, `ping-service` or `thermal-engine`, and never debloat the
  `*WorkerService` components inside aiservice or edit `settings_config.xml`.
* **Never run CPU stress tests while the screen is off**: on this device that starved the camera
  pipeline and wedged the camera HAL until a reboot (`mct_stream_get_metadata_buffer: Failed to
  get_buf`, `Request ID counter` frozen).
* **Reboot while absent** from the camera field of view when possible — the exploit lands first try
  far more often without presence load.
* **`--skip-build` deploys whatever `.so` is in the tree you run it from.** Check
  `sha256sum /data/local/tmp/preload-portal.so` before and after any host run.
* `apply.sh` must stay non-blocking on failure (always `exit 0`).
* The root daemon is a privileged bridge that stops after the Shizuku handoff. Don't leave extra
  root listeners around.

---

## Status and known limits

* Root is re-established **per boot**; `shizuku_server` does not survive a reboot.
* Landing time floor ≈ **2:05** (60 s WiFi-store guard + 61–66 s exploit + 3 s handoff). The guard
  protects the deferred WiFi config write; lowering it risks corrupting the saved network store.
* The exploit is a race; occasional failures are handled by retries/reboots (state in `state`).
* No GNSS hardware: precise location is impossible; location is a fixed `TestProvider` mock.
* The presence CPU cap (seven `prefs_db` rows written by a delegated `installd` child) is applied
  per boot from `env-odd/even.sh` (`GHOSTLOCK_PRESENCE_CAP_STAGE=1`); it lowers `aiservice` CPU
  from ~193 % to ~76–78 %.
* `db` logs and samples are written under `/data/local/tmp/portal-autoroot/` only.

---

## Relation to upstream

[itsgreat2misha/portal-root-kiosk-satellite][upstream] is archived. This fork started from
upstream `main` (`2b7fbbe`) and replaces the host-driven provisioning with the on-device stack:

| area | upstream | this fork |
|---|---|---|
| root | host CLI `tools/provision_portal.py` over USB/TCP, interactive/attended | `autoroot-helper` APK re-establishes root **every boot**, unattended (helper 1.20.3: direct-boot, watchdog, `adbd` relay, Shizuku handoff in 3 s) |
| boot actions | commands inside the provisioner | versioned `device/apply.sh` (3 perf floors, watchdog, log tags, mock location, camera app-op guard, hardening) |
| apps | none | `apps/heyportal` DSP wake-word stack |
| discovery | host finds addresses | on-device: `bugreportz` `.tmp` incremental scan for memstart + `simpleperf` KASLR |
| docs | upstream README | this README + `DEVICE.md`, `FORK.md`, `CHANGELOG.md` |

The upstream provisioner (`tools/provision_portal.py`) and its helpers are kept for reference and
for techniques that need a host (e.g. custom-payload staging); see `FORK.md` for the full
history and measurements.

---

## License

Apache License 2.0 — see [LICENSE](LICENSE) and [NOTICE](NOTICE) for upstream attribution.
Meta Portal and the DSP firmware are Meta Platforms' property; this is an interoperability project
for hardware you own.

[upstream]: https://github.com/itsgreat2misha/portal-root-kiosk-satellite
[heyportal]: https://github.com/knives69/portal-heyportal
