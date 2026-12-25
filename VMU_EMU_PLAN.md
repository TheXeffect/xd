# XD VMU-1 — VMU CPU Emulator Feasibility Study

**Date:** 2026-12-24 · **Status:** RESEARCH ONLY — no flycast/ files were modified, no APK built.
**Goal:** Make VMU minigames (above all Chao Adventure from Sonic Adventure) actually *playable* on the Thor's bottom screen in XD, with working controls — not just displayed.

## Why this is needed (recap of established facts)

- Flycast's VMU support is storage + an LCD framebuffer only (`vmu_lcd_data`, `core/rend/osd.cpp`). There is **no LC86K (VMU CPU) emulation and no VMU button-input path anywhere in the core**.
- XD's bottom screen (`VmuPresentation.java`) renders that framebuffer. The Chao is visible, but nothing can be pressed — the VMU program that would respond to buttons is never executed by anyone.
- A real VMU is a self-contained 8-bit computer (Sanyo LC86K-series CPU, 128 KB flash, 48×32 LCD, buzzer, its own buttons: D-pad, A, B, Mode, Sleep). Playing Chao Adventure means emulating that computer.

## Candidates inspected

All sources cloned 2026-12-24 into `~/workspace/flycast-inspect/vmu-research/` (inspection was read-only; nothing was built or run).

### 1. DreamPotato — Rikki Gibson

- **URL:** https://github.com/RikkiGibson/DreamPotato · **HEAD:** `8e75f28a4b776a17bdb135bd23f1cd4147440dc3` (2026-12-11) · **License:** MIT · **Local:** `vmu-research/dreampotato/`
- **What it is:** A complete, actively maintained VMU emulator in C# (`DreamPotato.Core`: `Cpu.cs`, `Memory.cs`, `Display.cs`, `Audio.cs`, `FileSystem.cs`, `Maple.cs`, plus a full xunit test suite). Frontend is MonoGame, desktop only (Windows/macOS/Linux). Targets .NET 9 (SDK 10.0.400 per `global.json`); core is marked `IsAotCompatible`.
- **Completeness:** Best-in-class standalone VMU emulation. Its own `compatibility.md`: **Chao Adventure 🟡 — "The basics appear to work"** (VMU-to-VMU connections can freeze; not thoroughly tested); Chao Adventure 2 🟡; Pinta's Quest 🟢 with hardware-accurate timing; Power Stone Mini 🟢. Buttons (D-pad/A/B/Mode/Sleep), buzzer audio (standalone mode), save states, and a full VMU FAT filesystem are all implemented.
- **BIOS requirement:** **REQUIRED.** It executes the real VMU firmware: the user must supply `american_v1.05.bin` (the 64 KB VMU BIOS dump). It is *not* in the repo — build instructions say to copy it into `src/DreamPotato.Core/Data/`, from where it deploys as a loose content file and is loaded from disk at runtime. So the "user-supplied file at runtime" model works, but there is **no HLE fallback — no BIOS file, no boot**.
- **VMU image compatibility:** Excellent. It opens raw `.vmu`/`.bin` flash images and **modifies the file on disk while running** to persist save/minigame progress — exactly the round-trip XD needs, using the same 128 KB image format Flycast writes (`vmu_save_A1.bin` etc.).
- **Porting cost to XD/Android: HIGH.** The core is C#/.NET. Getting it into an Android APK means either (a) .NET-for-Android with a Mono/.NET runtime shipped in the APK (tens of MB, and the MonoGame frontend here is desktop-only — a new Android frontend + JNI surface would have to be written), or (b) NativeAOT for android-arm64, which is still an experimental, unsupported target. Either way XD gains a second runtime and a long debugging tail. The code quality is high, but the language/runtime mismatch with XD (C++/JNI + Java) is the worst of the three candidates.

### 2. SoftVMS — Marcus Comstedt (and descendants)

- **Canonical source:** http://mc.pp.se/dc/files/softvms.tar.gz (SoftVMS 1.10, "source only"; the tarball itself could not be fetched in this sandbox, so the assessment below is from two source-available descendants that contain the SoftVMS core). Marcus's own page: http://mc.pp.se/dc/sw.html ("An emulator capable of running some VMS games… Version 1.10").
- **Ports cloned:**
  - ESPboy port — https://github.com/ESPboy-edu/ESPboy_SegaDreamcastVMU · HEAD `9b7a0179c81d8c028b56ec66ca1e51740fbf51f5` (2022-05-31) · `vmu-research/softvms-espboy/` (itself via Felipe Manga's Pokitto port of SoftVMS)
  - vmu-dingoo — https://github.com/Emulators-Salvacam/vmu-dingoo · HEAD `5c8212fbdb8ebd46923fa340120499479abf9221` (2021-08-07) · `vmu-research/softvms-dingoo/` (GPLv2 LICENSE in repo; SoftVMS is described by the VMU scene as portable GPL C code)
- **Completeness:** The CPU core is tiny (~1,300 lines of C in the ESPboy port's `cpu.cpp`) and has run basic VMU games since 2000. Buttons and LCD are emulated. **But it is architecturally the wrong shape for XD:** SoftVMS loads and executes a single bare `.VMS` game file. It does **not** maintain a VMU flash image or FAT filesystem — the ESPboy port embeds one game in a header and explicitly has **no saves**; the Dingoo port picks a `.VMS` from a selector. There is no persistence layer to round-trip Chao data through.
- **BIOS requirement:** Optional. The core has a `hasbios` flag and a `do_vmsgame(filename, biosname)` entry: with no BIOS it HLE-traps firmware calls; with a BIOS image it can run the real firmware. (Firmware-call coverage is partial — unknown vectors raise errors — which is one reason game compatibility is spotty.)
- **VMU image compatibility:** **Poor — the dealbreaker.** Chao Adventure is not a bare `.VMS` you just run: Sonic Adventure installs it as the GAME file *inside the VMU's filesystem* and the Chao's data lives in that filesystem, written by the DC game and read back by it. SoftVMS has no filesystem, so using it would mean writing the entire VMU FAT + flash-persistence layer ourselves — i.e. re-implementing the hardest part of a VMU emulator on top of the weakest core.
- **Porting cost:** The core itself would drop into C++/JNI trivially (it's plain C), but the missing filesystem/persistence work makes total cost **HIGH**, with the worst Chao Adventure confidence of the three.

### 3. libevmu (libElysianVMU) — Falco Girgis / Elysian Shadows Team

- **URL:** https://github.com/gyrovorbis/libevmu · **HEAD:** `d6f31e4ebc8cb897369e2626f23f65d568dcf874` (2026-12-06) on the default branch `libgimbal-refactor` (a `master` branch and tag `v1.6.1` also exist) · **License:** MIT · **Local:** `vmu-research/libevmu/`
- **Dependency:** git submodule `lib/lib/libgimbal` → https://github.com/gyrovorbis/libgimbal.git (same author's C utility/type-system library, also MIT). Must be vendored alongside; it was not initialized in this inspection clone.
- **What it is:** A standalone VMU emulator **core library** in C17, built with CMake, explicitly designed to be embedded and wrapped by other projects. CI-tested platforms include **Android** (also Windows/macOS/Linux/Dreamcast/PSVita/WASM/iOS). ~28 C files, ~750 KB under `lib/`, with a clean public API in `lib/api/evmu/`.
- **Completeness:** Full device model: LC86K CPU (`EvmuCpu_execute`/`EvmuCpu_runNext`), flash (2 banks × 64 KB = the VMU's 128 KB), RAM/WRAM, timers, PIC, clock, battery (low-voltage signal), buzzer (generates PCM buffers for the host audio backend), LCD (virtual framebuffer abstraction, refresh callbacks only when contents change, plus ghosting/grayscale effects), and gamepad. The ElysianVMU frontend built on it is rated "Compatibility: Very Good" (dreamcast.wiki); Chao Adventure is the project's flagship test case, and DreamPotato's author is a libevmu contributor/collaborator — the two projects cross-check each other.
- **BIOS requirement:** **OPTIONAL — this is the standout feature.** `EVMU_BIOS_TYPE_EMULATED` is the *default*: libevmu software-emulates the firmware subroutines VMU games actually call (flash write `FM_WRT_EX`, flash read/verify, base-timer, sleep, Mode-button exit — see `EVMU_BIOS_SUBROUTINE_*` in `evmu_rom.h`). If the user supplies a real dump it is also accepted and CRC-identified (`american_v1.05.bin` US v1.05, Japanese v1.04). **XD can ship with zero bundled firmware and still boot games.**
- **VMU image compatibility:** Excellent, and API-shaped for exactly our use: `EvmuFileManager_load(path)` / `EvmuFileManager_save(path)` load/save whole flash images with format determined by extension (`.bin` raw image supported, alongside .VMI/.VMS/.DCI/.DCM/.flash), plus a full FAT API (file enumeration, finding the loaded GAME file via `EvmuFileManager_game()`, import/export, defrag, checksums). Its flash model *is* Flycast's file: a 128 KB raw image.
- **Input API:** `EvmuGamepad` exposes a plain bitfield — `up/down/left/right/a/b/mode/sleep` (+ turbo/fast-forward/slow-motion) — fed by polling or an "updatingButtons" signal. Trivial to drive from JNI.
- **Porting cost to XD/Android: LOWEST of the three.** Plain C + CMake drops into Flycast's existing CMake/NDK build as a static library; a thin JNI shim exposes create/load/run-slice/read-LCD/set-buttons/save. No new runtime, no managed code, small footprint (a VMU core is computationally trivial — the LC86K runs at ~6 MHz).
- **Risks specific to libevmu:** The default branch is a mid-flight refactor (`libgimbal-refactor`): `evmu_rom.h` carries a TODO list, and `evmu_emulator.h` lists known bugs (e.g. "Pac-It runs slowly"). Mitigation: pin a fixed commit (evaluate HEAD `d6f31e4` vs tag `v1.6.1`/`master` during the spike), vendor the source into the XD tree (don't track upstream HEAD), and gate the whole feature on the VMU-2 spike below before committing to full integration.

## Alternative architecture: the DreamPotato link (Flycast's existing TCP/Maple path)

**How it works (verified in `core/input/dreampotato.cpp`):** Flycast is a TCP *client*. When a port is configured with a Sega VMU expansion + `NetworkExpansionDevices[bus][0] == 1`, it connects to `127.0.0.1:37393 + bus` and speaks a line-based hex-text Maple protocol (`sendMsg`/`receiveMsg` in the file). The external program (DreamPotato) is the server and behaves as the actual docked VMU on the Maple bus — storage reads/writes and LCD frames flow over the socket while the DC game runs. DreamPotato's `Maple.cs`/`MapleMessageBroker.cs` implement the VMU side of this.

**What XD would need to use it:**
1. A VMU emulator that implements the **VMU-side Maple device protocol** — DreamPotato does; **libevmu does not** (it only latches Maple address SFRs used by the firmware's serial routines; there is no Maple device stack), and SoftVMS doesn't either. So this path effectively forces DreamPotato.
2. A server process on the Thor listening on those ports. With DreamPotato that means shipping a .NET runtime inside the APK (see candidate 1 — the cost lands here anyway), or writing a new native server around a ported core.
3. Config plumbing in XD (expansion-device config per port) and living with the link's fragility: 100–500 ms socket expiries on a bus protocol, reconnect handling, and Flycast treating disconnects as device removal.

**Verdict: worse for XD — rejected as the primary path.** It buys one thing standalone mode can't: playing the VMU *while* a DC game is running, docked live. But it costs a second runtime/process, a network-protocol debugging surface, and the least reliable failure modes, to solve a problem Xue hasn't asked to solve — on real hardware you also mostly play Chao Adventure with the VMU *out* of the controller. Recorded here as a possible far-future "docked live mode" (VMU-4+), not part of the recommendation.

## Recommended architecture: embedded libevmu, standalone "Play VMU" mode

### Core decision: when it runs, and who owns the flash image

**The VMU emulator runs only while no Dreamcast game is running.** Flycast's Maple VMU owns `vmu_save_<port>.bin` while a game is up; two writers on one flash image is a corruption guarantee, and "merge on exit" is not viable for a FAT flash image (block-allocation state can't be merged safely). So:

- **Enter Play VMU mode** (from the bottom screen, see below): require the DC side to be stopped (XD already dismisses the bottom-screen Presentation when a game stops; Play VMU is offered from the library/idle state, not mid-game). Load the image fresh from disk with `EvmuFileManager_load()`.
- **While in the mode:** libevmu is the sole owner. It auto-boots the GAME file in the image (Chao Adventure if Sonic Adventure put it there), or the emulated-BIOS file manager/clock if no GAME exists.
- **Exit the mode:** `EvmuFileManager_save()` back to the *same path*, then release. Flycast re-reads the image when the next game starts (VMU devices are created per emulation start), so Chao progress/fruit earned in the minigame is there when Xue goes back into Sonic Adventure. **This round-trip must be explicitly verified in the spike and again on device** (see risks).

This mirrors how the hardware is actually used (VMU out of the controller = standalone; VMU in the controller = DC's), and it keeps exactly one writer at a time with the file as the hand-off point.

### Display

- Reuse the existing `VmuPresentation` surface and its Stage 5 rendering pipeline (integer upscale, LCD palette, the GBA DS-style effects: grid patterns, color LUT, ghosting — they apply to any 48×32 source).
- In Play VMU mode the pixel source switches: instead of polling Flycast's `vmu_lcd_data` via `JNIdc.vmuCopyPixels`, the Presentation polls a new JNI call backed by libevmu's LCD framebuffer (48×32). libevmu even offers change-only refresh callbacks and its own ghosting, but v1 should just reuse XD's existing effects chain for a consistent look.
- The existing passive VMU display (during DC games) is **unchanged**.

### Controls (Thor → VMU), active only in Play VMU mode

| Thor input | VMU input | Notes |
|---|---|---|
| D-pad | D-pad | Mode owns input focus while active (same focus conventions as XD's bottom-screen control) |
| A button | A | |
| B button | B | B is also XD's usual "back" — in Play VMU mode B must go to the VMU; exit is via the on-screen Exit button / Mode combo below |
| Start | Mode | Mode is how you leave a game for the VMU menu on hardware |
| Select | Sleep | Sleep/wake |
| On-screen touch buttons (bottom screen) | Mode, Sleep, Exit Play VMU | Always-available escape hatch; drawn next to the VMU screen like the existing SETTINGS / VMU SCREEN buttons |

Buzzer: libevmu produces PCM buffers; v1 may ship silent with a `VMU Sound` toggle stubbed, or route PCM to an Android `AudioTrack` — decide in VMU-2c. (Chao Adventure is fully playable muted; do not let audio block the first playable build.)

### Which VMU

Default to Port A slot 1 (`vmu_save_A1.bin`) — where Xue's Sonic Adventure Chao lives. If A1 has no GAME file but another slot does, offer the slot picker on the Play VMU screen (A1/A2/B1/… as files exist). Per-game VMU images (Flycast's per-game save prefix variants in `core/oslib/oslib.cpp`) are out of scope for v1; note as a known gap.

### BIOS/firmware policy

- **Nothing is bundled. Ever.** Default configuration is libevmu's emulated BIOS (`EVMU_BIOS_TYPE_EMULATED`) — no user file needed.
- Optional future toggle: "Use real VMU BIOS" pointing at a user-supplied `american_v1.05.bin` in XD's data folder. **User-provided prerequisite only** — Pepper does not supply, download, or bundle this file. Not required for VMU-2.

## Effort estimate (honest)

The VMU core itself is the *easy* part (libevmu does it); the work is integration and verification. Rough sizes in focused build sessions, following XD's staged pattern:

| Stage | Scope | Rough size |
|---|---|---|
| **VMU-2 spike** (go/no-go) | Desktop harness: build vendored libevmu+libgimbal with CMake on Linux; load a real `vmu_save_A1.bin`; boot its GAME file headless; assert LCD frames change, button input changes execution, save file round-trips byte-coherently. Decide pinned commit (HEAD vs v1.6.1/master). | 1 session |
| **VMU-3** Android integration | Vendor libevmu+libgimbal into Flycast's CMake build (arm64), JNI bridge (`VmuEmu` native class: create/load/runSlice/getLcd/setButtons/save/destroy), Play VMU mode in `VmuPresentation` with the controls table above, save-on-exit. Deliverable APK for Thor test. | 2–3 sessions |
| **VMU-4** polish | Buzzer audio, slot picker, settings toggles (VMU sound, real-BIOS path), edge cases (no GAME file → BIOS menu behavior, corrupt image → reformat offer), README/attribution (MIT notices for libevmu + libgimbal). | 1–2 sessions |

**Total: ~4–6 sessions.** Risk-adjusted: if the spike shows the refactor branch can't boot Chao Adventure, add 1–2 sessions to fall back to `master`/v1.6.1 or patch the HLE — the spike exists precisely to learn this cheaply.

## Risks

1. **libevmu refactor-branch maturity** (biggest risk). Mitigated by the spike + commit pinning + vendoring.
2. **Chao Adventure's firmware-call coverage under the emulated BIOS.** Chao Adventure leans on firmware flash routines; libevmu HLEs them, and ElysianVMU's compatibility is rated very good, but this exact build must be proven in the spike with a real Chao-bearing image.
3. **Round-trip integrity.** If Flycast caches the VMU image in memory across game starts instead of re-reading the file, external edits could be overwritten. Flycast creates VMU devices at emulation start and persists to the file, so re-reading is expected — still, VMU-3's device test must include: earn something in Play VMU → save → launch Sonic Adventure → confirm the DC side sees it (and the reverse).
4. **Input focus conflicts** with XD's bottom-screen control scheme (L1/R1 engage, A/B semantics). The controls table above isolates Play VMU as a modal state; B-as-VMU-B vs B-as-back is the sharp edge — the on-screen Exit button is the guaranteed way out.
5. **Timing.** DreamPotato's author found other emulators' speeds off enough to break timing-based mechanics in Pinta's Quest. Chao Adventure is far less timing-sensitive; accept minor speed variance in v1.
6. **License hygiene:** libevmu + libgimbal are MIT (compatible with Flycast's GPLv2+ distribution; keep their copyright notices in XD's credits). SoftVMS (GPL) and DreamPotato (MIT) are not used in the recommended path.

## Stage VMU-2 build spec (the spike — build this first, on approval)

**Objective:** Prove libevmu can run Chao Adventure from a real Flycast VMU image, headless, before any Android work.

1. Vendor into `~/workspace/flycast-inspect/vmu-emu/` (NOT inside `flycast/` — Stage 6 owns that tree):
   - libevmu at the chosen pin (start with HEAD `d6f31e4ebc8cb897369e2626f23f65d568dcf874`, branch `libgimbal-refactor`; fall back to tag `v1.6.1` if the build or boot fails) with the libgimbal submodule initialized.
   - Keep upstream LICENSE files intact.
2. Write a small C harness (`harness.c`, CMake, host Linux x86_64 is fine):
   - `EvmuDevice_create`, `EvmuFileManager_load(argv[1])` on a copy of a real `vmu_save_A1.bin` containing Chao Adventure (use a copy — never mutate Xue's live image in a spike).
   - Boot to the GAME file (emulated BIOS default; no BIOS file present — proving the no-BIOS path is part of the test).
   - Run N seconds of emulated time in slices via the CPU/behavior update APIs; dump the LCD framebuffer to a PPM/PNG at intervals.
   - Script button input (e.g. press A at t=2s) and show the framebuffer/execution state responds.
   - `EvmuFileManager_save()` to a second file; verify the saved image still parses (reload it; optionally verify Flycast-side FAT readability by re-loading in the harness and listing files).
3. **Pass criteria (all required):** clean CMake build; Chao Adventure reaches its title/gameplay frames (framebuffer visibly animating across dumps, not a static BIOS error screen); scripted input has an observable effect; saved image reloads with the GAME file intact.
4. **Deliverable:** a short `VMU2_SPIKE.md` in `~/workspace/flycast-inspect/` with build log summary, frame dumps, the pinned commit decision, and a go/no-go for VMU-3. No APK, no flycast/ changes.

## Bottom line

- **Recommendation: PROCEED with embedded libevmu** in a standalone, modal "Play VMU" mode on the bottom screen — it's the only candidate that is simultaneously embeddable in XD's C++/JNI world, filesystem-compatible with Flycast's own VMU images, controllable through a clean input API, and bootable **without any BIOS file**.
- **BIOS prerequisite: none** for the recommended path (software-emulated firmware by default). A user-supplied `american_v1.05.bin` is an optional later enhancement only.
- **Next step:** the VMU-2 spike above — one session, fully reversible, answers the only question that matters (does Chao Adventure actually run?) before any APK work is scheduled.

## VMU-2 spike — RESULTS (2026-12-24, complete)

Full evidence: `~/workspace/flycast-inspect/logs/vmu2-spike.log`. Harness:
`~/workspace/flycast-inspect/vmu-research/spike/` (harness.c + CMakeLists.txt);
vendored libevmu at `vmu-research/libevmu-vendored/`, pinned
`d6f31e4ebc8cb897369e2626f23f65d568dcf874` + libgimbal
`550a9fcf802895e29dcedd21635721cf6d483d66` (pin held — no v1.6.1 fallback needed).

| Proof point | Result |
|---|---|
| 1. Create/load/save/reload a VMU flash image | **PASS** — 131,072 B image built from tetris.vms (sha256 fc3e4abd…), FAT lists GAME 'Mini VMU Tet' (type 204, 7 blocks); save→reload parses identically. Real-world image ReadFiles_01.vmu also loads (7 files incl. GAME 'Pacman'). |
| 2. Boot a GAME under emulated BIOS, no BIOS file | **PASS** — biosType=0 (EMULATED) throughout; core launches the GAME file on reset (PC trace: entry → Tetris start: 0x0680); HLE TIMER_EX exercised every base-timer tick; stable 40 s+ runs. helloworld and Pac-Man also boot. |
| 3. Scripted gamepad input registers | **PASS** — bitfield writes on `device->pGamepad` reach games via P3 (active-low). Tetris needs A+B together to start (its waitstart waits for P3 bits 4+5 == 0): A+B → game starts (frame hash changes), Right/Left move the piece, A rotates, Down drops; framebuffer evolves continuously on the game timer. |
| 4. Save/reload round-trip | **PASS** — via raw write-out (see gap below); reload in a fresh device, FAT identical. |
| 5. Chao Adventure on a Chao-bearing image | **NOT PROVEN — blocked on Xue's file.** No Chao image exists in any cloned repo. Needed: `vmu_save_A1.bin` from the Thor at `Android/data/com.xue.xd/files/` (Sonic Adventure wrote his Chao into it). Work on a copy only. |

**Gaps/conditions found (feed into VMU-3):**
1. `EvmuFileManager_save()` is declared but **not implemented** at the pin (nor in v1.6.1) — link fails. Proven workaround: raw 128 KB write via `EvmuIMemory_readBytes(EVMU_IMEMORY(device->pFileMgr), …)`. VMU-3 persists this way (or implements save).
2. **Unformatted (all-0xFF) image segfaults `EvmuFileManager_load`** (exit 139). VMU-3 must pre-validate images (size + FAT sanity) before load — in the APK this crash would take XD down with it.
3. API gotchas: `GBL_RESULT_SUCCESS == 0x1` (1 means success — use the macro); build libevmu with `-DEVMU_RESULT_ERROR_ASSERT=OFF`; HLE BIOS calls end the current `update()` slice early (harmless; explains PC=0x001b sampling artifacts).
4. LCD orientation via `EvmuLcd_pixel(lcd, row, col)` is correct for real games (Tetris/Pac-Man upright); eyeball the Chao screen once on device anyway.

**VMU-3 recommendation: GO**, gated on (a) the raw-write-out persistence, (b) image pre-validation, and (c) booting Chao Adventure from Xue's `vmu_save_A1.bin` in this harness as VMU-3's first milestone, before the full Play VMU UI is wired.

## VMU-3 Milestone 1 — RESULTS (2026-12-24, complete): NO-GO

Full evidence: `~/workspace/flycast-inspect/logs/vmu3-milestone1.log`. Harness: the VMU-2 spike
harness (extended with Chao input scripts); libevmu pin unchanged (`d6f31e4` + libgimbal
`550a9fc`). flycast/ tree untouched; no APK built; Xue's uploaded original never modified
(all runs on copies in `vmu-research/spike/`).

**Input:** Xue's per-game VMU A1 image for Sonic Adventure,
`MK-51000_vmu_save_A1_0_47fc.bin` (131,072 B, sha256 `c6c3606b…b90`).

| Milestone-1 check | Result |
|---|---|
| Pre-validation (gate b) | **PASS** — exact size; FAT lists 3 files: `SONICADV_INT` (data, 10 blocks), `SONICADV__VM` (**GAME, 128 blocks = Chao Adventure**), `SONICADV_ALF` (data, 28 blocks — the A-Life/Chao data). |
| Boot Chao Adventure, emulated BIOS | **PARTIAL → PARKED** — BIOS boots (emblem ~0.25 s, two more screens ~2 s / ~4 s, brief game-region execution at 0x11eb–0x121f), then at ~5 s the framebuffer freezes (hash `742078db8515eeeb`, 438 lit px) and the CPU parks in a wait loop at PC 0x0159/0x016e — 98.5% of trace samples at 0x0159 over the last 0.5 s of an 8 s trace; unchanged across a full 90 s run. |
| Scripted input | **FAIL** — two scripted runs (90 s + 40 s) covering A, B, A+B, D-pad (all four directions), Mode ×2, Sleep, as taps and 1 s holds, early and late: zero framebuffer or PC changes attributable to any press. |
| Round-trip (gate a) | **PASS mechanically, vacuous for progress** — raw 128 KB write-out reloads in a fresh device with an identical FAT listing; but the written image is byte-identical to the input because the game never ran and never wrote flash. Progress persistence remains unproven. |
| Control (harness sanity) | Tetris on the same harness/libevmu still boots and responds (A+B → frame change in 0.25 s). The failure is specific to this image/game, not the harness. |

**Verdict: NO-GO for the full VMU-3 Android integration until the park is understood.** This is
the exact failure VMU-2's gate (c) existed to catch: with the pinned libevmu + emulated BIOS,
Chao Adventure on Xue's real image stops ~5 s after reset in an input-deaf wait loop, so a Play
VMU UI built now would freeze the same way. Open questions for a desk investigation before any
Android work: what the 0x0159 loop waits on (an incompletely HLE'd firmware behavior for this
first-party 128-block game? a clock/date condition? a button-interrupt path polling doesn't
satisfy?), whether tag v1.6.1 / master behaves differently on this image, and what the frozen
screen depicts (reference: DreamPotato rates Chao Adventure "basics work", but it requires a
user-supplied real BIOS dump, which Pepper does not provide).

## VMU-3 Milestone 2 — RESULTS (2026-12-24, complete): GO (Milestone 1 NO-GO overturned)

Full evidence: `~/workspace/flycast-inspect/logs/vmu3-milestone2.log`. Harness work only —
flycast/ tree untouched, no APK built; libevmu pin unchanged (`d6f31e4` + libgimbal `550a9fc`);
Xue's original image re-verified unchanged (131,072 B, sha256 `c6c3606b…b90`); all runs on
copies in `vmu-research/spike/`. New tools: `spike/disas.c` (LC86K disassembler on libevmu's
own decode), `spike/trace2.c` (fine-slice tracer), `spike/render.py`.

**The "park" was a misdiagnosis — there is no freeze.** Three findings:

1. **The frozen screen is Chao Adventure's title screen** ("CHAO" / "ADVENTURE" in a box /
   "PUSH A"). Milestone 1's frame dumps were transposed: `EvmuLcd_pixel()` is implemented as
   `(x, y)` despite its header saying `(row, col)`, so M1 read the framebuffer sideways and
   its frame evidence was unreliable. Rendered correctly, the boot sequence is emblem →
   SEGA copyright screen → title screen. The game booted fine all along.
2. **The wait loop at PC 0x0159/0x016e is the game's normal HALT-based button-wait helper**
   (flash 0x153 / 0x168): it sleeps in PCON HALT, wakes on every base-timer interrupt
   (ISR at flash 0x130 calls HLE TIMER_EX, increments the game tick counter), snapshots the
   P3 buttons into game vars, and returns. At park the machine is healthy: IE=0xff,
   P3INT=0xfd (P3 IRQ armed), date/time set and advancing. The title-screen caller
   (flash 0x8fd) loops until the button snapshot shows **A and B pressed simultaneously**
   (bits 4+5 both 0, active-low) — despite the "PUSH A" prompt. Same hidden A+B start
   VMU-2 found in Mini VMU Tetris.
3. **A+B works, reproducibly (3×):** a 2 s A+B hold at the title starts the game — PC moves
   into game code (0x19xx–0x23xx), frames animate continuously, and in an extended run
   (Right hold + A taps) it progresses through multiple screens (walking scene → event
   screen → text message card) with input delivered during play. A alone does nothing
   (matches the code). M1's contrary A+B result could not be reproduced; its scripts are
   gone, but its sweep included Mode — which at the title takes the EXIT_EX path and ends
   the session (see caveats) — and its frame comparisons were based on the transposed dumps.

| Milestone-2 check | Result |
|---|---|
| Frozen screen identified | **YES** — Chao Adventure title screen (M1's dumps were transposed via the `EvmuLcd_pixel` (x,y)/(row,col) API trap) |
| Park condition identified | **YES** — title loop at flash 0x8fd exits only on A+B together (snapshot [0x18] bits 4+5 == 0); the 0x0159/0x016e "park" is the game's healthy HALT idle between base-timer wakes |
| A+B start / playability | **PASS** — starts deterministically, animates, advances through multiple screens, input-responsive, on Xue's real image under the emulated BIOS (no BIOS file) |
| Alternate versions | **INCOMPLETE** — default-branch HEAD *is* the pin (`d6f31e4`), so nothing newer exists to test; v1.6.1 (568a6da) never built (its libgimbal submodule URL resolves to a nonexistent repo); 2022 `master` (52de3cd) predates the libgimbal API. A security check then barred further work in those clones; the tests are moot since the pin works |
| Patch | **None needed** — no HLE gap blocks play; no Tetris regression possible (no code changed) |
| Round-trip / persistence | Raw write-out round-trip stands (VMU-2). Chao itself wrote no flash during ~20 s of observed play (writes on game events) — a longer soak test is recommended inside VMU-3 |

**Caveats for the VMU-3 build:** (a) EXIT_EX (0x1f0) and SLEEP_EX are unimplemented in the
emulated BIOS — pressing **Mode** in-game ends the session on a blank screen (verified), so
the app must intercept Mode as its own "exit Play VMU" action; (b) VMU-2's gates still apply:
pre-validate images before load (unformatted image segfaults `EvmuFileManager_load`), and
persist via the raw 128 KB write-out (`EvmuFileManager_save` is unimplemented at the pin).

**Verdict: GO for the full VMU-3 Android integration.** The gate VMU-2 set — Chao Adventure
playable on Xue's real image under the emulated BIOS — is met at the pinned libevmu, which is
also upstream's current default-branch HEAD. No real VMU BIOS dump is needed for this game.

**Xue's go (2026-12-24 ~13:20 CST, voice call):** told the Milestone 2 GO verdict, Xue said
"Yeah go don't wait for me. When it's ready just build it." VMU-3 Android integration build
dispatched the same call, working in its own copy so it doesn't clash with the XD Stage 8
build running in the flycast/ tree; the VMU work merges into XD once Stage 8 lands, shipping
as one XD. (At call time Stage 8 had been quiet for over an hour — status to re-check.)

## VMU-3 — full Android integration (DONE, candidate built 2026-12-24)

Full detail: `logs/vmu3-build.log`. Built in a separate tree copy
(`flycast-vmu3/`) because Stage 8 was building in `flycast/`; the copy
was snapshotted at ~19:25 UTC with Stage 8's changes already landed
(versionCode 14, menu background already reverted), then bumped to
versionCode **15**.

**What shipped in the candidate:**
- libevmu (pin `d6f31e4`, emulated BIOS — no BIOS file) vendored at
  `jni/libevmu/`, built as a static lib with
  `-DEVMU_RESULT_ERROR_ASSERT=OFF`, linked into libflycast.so.
- New bridge `jni/src/vmu_emu_jni.cpp`: session lifecycle, LCD
  readback (via `EvmuLcd_pixel(lcd, x, y)` — the Milestone 2
  signature trap), gamepad bitfield, image pre-validation (size +
  root block + directory sanity — the unformatted-image segfault
  guard), persistence via the raw 128 KB `EvmuIMemory_readBytes`
  write-out (temp file + rename), 15 s autosave, and the single-writer
  interlock (entry refused while a DC game is loaded; a native
  Event::Start/Resume listener force-saves + releases the session if
  a game starts mid-play).
- UI: a third bottom-screen button **Play VMU** (same size/DC theme as
  SETTINGS and VMU SCREEN) in `VmuPresentation`, a status line, and a
  touch pad (D-pad/A/B/Sleep). In play mode the pixel source of the
  Stage 5 effects pipeline switches to the emulated VMU's LCD.
  Candidate image order: per-game A1 (newest first) → plain A1 →
  other slots; native prefers the first image containing a GAME file.
- Controls: physical controller forwarded by NativeGLActivity only
  while play mode is active (D-pad incl. HAT, A, B, Select=Sleep,
  **Start = exit Play VMU**). Mode is never sent to the gamepad —
  Exit/Start IS the Mode action at the app layer (EXIT_EX caveat).
  Buzzer not wired (silent) in this candidate.
- Chao Adventure's title needs **A+B together** (Milestone 2) — both
  the touch pad and the controller support holding both.

**Soak check (new this stage, `vmu-research/spike/soak.c`):** 720
emulated seconds of scripted Chao Adventure on a COPY of Xue's image.
The game wrote flash during play (3 bytes at t=70 s, inside the
SONICADV__VM blocks); the raw write-out reloaded byte-identical to
the final in-session flash with all 3 files intact — **persistence
PASS**. No SONICADV_ALF change was observed, so a Chao-stat change
specifically remains for Xue's on-device play to confirm. Xue's
original image was never touched (sha256 re-verified unchanged).

**Deliverable:** `~/workspace/your_files/XD-VMU3-candidate.apk` —
16,876,851 B, sha256 `6cbcc2675e7ac36b766e28f7d95cf241fecbc8ab1615d0601e7369fb169a3089`,
package `com.xue.xd`, versionCode 15, label XD, arm64-v8a only,
peppermini signer verified; 923 cheats assets, triangle icon, VMU
Presentation + effects, widescreen default, touch-controls toggle
all carried over. `~/workspace/your_files/XD.apk` was NOT overwritten
(Stage 8 delivered vc14 there at 20:08 UTC).

**Merge status with Stage 8:** post-delivery diffs show the
candidate's `core/` is byte-identical to Stage 8's final core except
the generated BUILD_DATE stamp in version.h, and the shell src diff
is exactly the VMU-3 change set — so the candidate already contains
Stage 8's black background and right-stick fix. Still owed before
this becomes mainline XD.apk: the formal ship step if the main tree
moves again (change set recorded in `logs/vmu3-build.log`), the Play
VMU reachability gap (after a DC game stops, the Presentation is
dismissed — Play VMU is reachable again after an app restart), and
the on-device LCD orientation check (play-mode pixels go through the
same Stage 5 Y-flip as Flycast's framebuffer; if Chao appears
flipped, skip the flip for the play-mode source only).

**Unproven until Xue's Thor test:** end-to-end on-device behavior —
entry from the bottom screen, LCD orientation, controller forwarding
focus on the Thor, touch-pad feel, Chao progress persisting across
an exit and a later DC-game VMU read, and the 100 ms poll cadence.

**VMU-3 Fix 1 (2026-12-24, vc16 candidate): Play VMU picker found no images.**
Xue's Thor test of vc15: tapping Play VMU showed "No VMU image found in XD's data
folder". Root cause: `vmuImageCandidates()` scanned only the top level of home,
but Flycast writes VMU images into the data directory under home
(`get_writable_data_path()` = user_data_dir + name, via `hostfs::getVmuPath()`).
Fix (only change): recursive scan of home to depth 2 (covers `home/data/`),
canonical-path dedupe, bucket order preserved (per-game A1 newest → plain A1
newest → other slots newest). `config::VMUPath` is native-only (emu.cfg); the
Java side cannot read it, so a custom VMU path outside home is still not
followed — default layout covered. Verified by a JVM harness against a
synthetic layout with a copy of Xue's image at `data/MK-51000_vmu_save_A1.bin`:
old logic returned only a stale top-level file; new logic returns the Chao
per-game A1 first (all 9 harness checks passed). Rebuilt candidate:
`~/workspace/your_files/XD-VMU3-candidate.apk`, versionCode 16, 16,877,188 B,
sha256 `2df6a07f8da11a4ceed27b74b83d7d62995adcd55f4e90c852d2e8879f2c1277`,
peppermini verified, 923 cheats + all vc15 contents carried over; XD.apk
untouched. Full log: `logs/vmu3-fix1.log`. On-device Play VMU entry is the
remaining proof.

**VMU-3 Fix 2 (2026-12-24, vc17 candidate): Play VMU reachability after a DC game stops.**
The VMU-3 build's known gap: Stage 5 dismissed the VmuPresentation when a DC
game stopped (`NativeGLActivity.onGameStateChange(false)` →
`dismissVmuPresentation()`), so after closing a game there was no bottom-screen
panel and Play VMU was unreachable until the app was restarted. Fix (only
change, approved by Xue 2026-12-24 ~14:51 CST): the dismiss-on-stop is removed —
the game-state runnable now calls `showVmuOnSecondaryDisplay(dm)` for both
transitions. On stop the presentation simply stays up (it early-returns while
alive), and it is re-created if somehow gone (e.g. its display was removed
mid-game). Post-stop state now matches cold start: panel present, passive VMU
view, Play VMU tappable. `onDestroy`/`onDisplayRemoved` still dismiss;
the play-mode guard (DC game starting mid-session force-saves + exits) is
unchanged; picker, effects, cheats, Stage 8 core untouched. Bytecode-verified
in the shipped APK (dexdump: `onGameStateChange` no longer invokes
`dismissVmuPresentation`; the runnable invokes `showVmuOnSecondaryDisplay`
unconditionally). Rebuilt candidate: `~/workspace/your_files/XD-VMU3-candidate.apk`,
versionCode 17, 16,877,161 B, sha256
`477e4c725c76c4c5e0169556b8352087977547af53c29f7de60beaa47491cac0`,
peppermini verified, 923 cheats + libevmu + all vc16 contents carried over;
XD.apk untouched; Xue's original VMU image sha256 re-verified unchanged.
Full log: `logs/vmu3-fix2.log`. Remaining proof is on-device: game → stop →
panel still present → Play VMU without restarting XD.

**VMU-3 Fix 3 (2026-12-24, vc18 candidate): orientation, speed/input, freeze
hardening, controller forwarding, image chooser/import.** Xue's vc17 device
test: Play VMU booted Chao Adventure (Fix 1 picker works) but the LCD was
rotated 180°, gameplay was "really laggy" with input "slow to respond", it
froze completely shortly after starting play, and the physical D-pad/buttons
did nothing (touch pad only). Fixes (full detail: `logs/vmu3-fix3.log`):
(1) Orientation — the two LCD sources sit 180° apart (passive buffer is
Y-flip-of-true, libevmu's `EvmuLcd_pixel(x, y)` buffer is X-flip-of-true), so
play mode now maps X-flip only in renderSharp/renderSmooth; passive path
byte-for-byte unchanged; index-math harness 5/5 PASS. (2) Speed + input —
vc17 stepped the emulator from the UI thread's 100 ms poll with a 100 ms
catch-up cap, discarding emulated time every poll and consuming input only
at 10 Hz; the session now runs on a dedicated native thread at ~60 Hz
(real elapsed time, ≤1/60 s slices), the button mask is a lock-free atomic
applied right before stepping (≤ ~16.7 ms to the CPU), the LCD is published
to a snapshot the UI copies under a tiny lock, and the play-mode render poll
runs at ~30 Hz. (3) Freeze — no single smoking gun found (the harness ran
the pin 720 s clean); the structural causes were removed: the 15 s autosave
no longer does file I/O on the UI thread under the session mutex (flash
snapshot under a brief lock, file write lock-free on the session thread),
plus a frame-heartbeat watchdog in the Java poll (3 s stall → graceful exit)
and a detach-instead-of-join stop path if the thread ever wedges (session
marked dead, app stays alive). (4) Controller — gamepad events are delivered
to the focused window, which is the Presentation itself once Xue taps Play
VMU, so vc15's NativeGLActivity-only forwarding never fired; VmuPresentation
now forwards at its own dispatch level too (bytecode-verified). (5) NEW
feature at Xue's request: a "VMU Image" chooser/import panel in the
Presentation (the codebase's Android settings-panel pattern; ImGui has no
file-picker/list pattern) — lists the Fix 1 scan plus any other 128 KB .bin
under home, with filename, parsed product/slot, and GAME name from a new
native inspector (same pre-validation as load); tap-to-choose persists in
SharedPreferences and overrides the automatic pick (deleted choice falls
back to Automatic); import uses the system document picker
(ACTION_OPEN_DOCUMENT via NativeGLActivity, AndroidStorage pattern — Xue
picks with ZArchiver/Files, no in-app browser), validates before copying
into home/data/ under the original name (collision suffixing), and never
copies invalid files. Rebuilt candidate:
`~/workspace/your_files/XD-VMU3-candidate.apk`, versionCode 18, 16,885,279 B,
sha256 `c4b3ce2c70dc02ce53ad0ad7ac97549115a84f32c9dd4ed9f686c50a007c31e4`,
peppermini verified, 923 cheats + libevmu + all vc17 contents carried over;
XD.apk untouched; Xue's original VMU image sha256 re-verified unchanged.
Remaining proof is on-device: orientation, speed/input (touch + physical),
autosave-boundary stability, chooser/import end-to-end, Chao persistence.

## VMU-3 Fix 4 (vc19) — 2026-12-24
vc18 device test: title = pure horizontal mirror; still laggy; physical
D-pad dead; Import intermittently "unavailable"; image flashes/froze.
Fix 4 verdicts (full evidence in logs/vmu3-fix4.log): (1) ORIENTATION —
the Fix 3 deduction was wrong: a native harness on the app's own vendored
libevmu (harness4.c) proves the published snapshot IS the true image
(RAW == COMPOSED == DECOR in 80/80 samples, STAD always 0, title ASCII
reads CHAO/ADVENTURE/PUSH A). A JVM harness driving the real renderer
methods showed vc18 mirrored in EVERY path (no separate effects path —
geometry lives only in renderSharp/renderSmooth) and Fix 4 (play =
identity, passive Y-flip untouched) reproduces the true frame in all 7
configs. (2) LAG — stepping benchmarked at 86x real-time (native side
exonerated); vc18 re-rendered the full screen every 33 ms poll because
vmuEmuCopyPixels returns true for any snapshot; Fix 4 content-gates the
render (render only on frame change + <=4 ghost-settle renders) and
polls at 16 ms. (3) D-PAD — forwarding chain verified in the shipped
dex; real defects fixed: handlePlayMotion cleared key-held D-pad bits
on any non-HAT motion event (now gated on the device actually having
HAT axes), and panel buttons stayed focusable during play (now
non-focusable, root takes focus, restored on exit). (4) IMPORT — vc18
found the activity by unwrapping the Presentation's display/window
context, whose base chain only sometimes reaches the Activity (hence
intermittent); NativeGLActivity now passes a direct host reference,
unwrap kept as fallback, final message names the exact step.
(5) FLASH/FREEZE — emulator produces no blank/stale frames and no page
flips for this title; the flash was the unconditional re-render +
poll-cadence ghosting steps; the gate fixes both. Delivered candidate
~/workspace/your_files/XD-VMU3-candidate.apk, versionCode 19,
16,885,967 B, sha256 9c9cdb3864ce2620672b0e7cfb95ca81617fa7b3ccf6b009e6c12dac7e1e3d81,
peppermini verified; XD.apk untouched; Xue's original VMU image sha256
re-verified unchanged. Awaiting Thor test: orientation, lag feel,
physical D-pad (Thor pad + Xbox), import idle + in-session, no
flashing, Chao persistence.

## VMU-3 Fix 4 (vc19) — Xue device test, 2026-12-24 ~16:15-16:19 CST
- Orientation: CORRECT (Xue confirmed "it is correct") — the identity mapping is right; Fix 3's X-flip was the mirror, as the Fix 4 harness proved.
- Physical D-pad in Play VMU: WORKS (Xue confirmed).
- Chooser panel: lists his images correctly (Automatic / MK-51000 A1 in use w/ SONICADV__VM / A2 w/ SONICADV__VM / DC_NVMEM.BIN correctly flagged not a valid VMU image); Import button present.
- STILL WRONG: animation is CHOPPY — picture moves in steps, not smooth. Xue tested with the VMU Screen effects OFF — same choppiness, so the effects pipeline is ruled out. Remaining suspect: the frame-delivery rate (native snapshot publish cadence / Java pickup), not input latency (buttons fine) and not render load. Queued as the Fix 5 investigation, to run after the XW/XC v26 and FG Fix 3 builds clear the memory gate.
- Refinement (~16:19 CST): Xue clarifies the symptom is SLOW MOTION and then STUCK — the emulation itself runs below real-time on device and stalls, not merely a low display rate. Fix 5 should target the on-device session-thread stepping (wake cadence/sleep math, per-slice catch-up caps discarding emulated time, thread priority/scheduling on the Thor) and the stall, not the renderer. Harness benchmark (86x real-time) was on the build machine and does not clear the on-device thread behavior.
- New defect (~16:31 CST, same vc19 session): the VMU Image panel traps the user — after tapping Import and finishing, there is NO way to get out of the panel (no back/close button). Fix 5 must add a clear Back/Close affordance to the VMU Image panel (and check the VMU Screen effects panel for the same trap).

## Fix 5 input — freeze behavior (Xue, 2026-12-24 ~18:12 CST)
On the vc19 stall, the whole thing stuck — the back gesture did NOT respond; the app/presentation was fully unresponsive, not just the VMU image. (Answers Codex's question in the 2026-12-24 relay; slowdown is present from the start, then a full stall.)

## Fix 5 / v20 direction (Codex, relayed 2026-12-24 ~18:13 CST)
Treat the stall as a potential full app freeze: check whether libevmu is blocking Android's UI thread, review clock pacing/stepping, and keep the back control responsive even if emulation stalls. Also on Codex's v20 list: protection against simultaneous writes to shared VMU files.

## Fix 5 (vc20, Codex patch) — BUILT 2026-12-24 ~19:05 CST
Xue handed the vc19 faults to Codex (handoff repo TheXeffect/xd-vmu-handoff). Codex's fix came back as fix5.patch (repo commit d6a172a), test-stop.py (e85e5fc), v20 README/notes (55d01e4). Pepper applied, built, and signed; log `logs/vmu3-fix5-codex.log`; build script `build-vmu3-fix5.sh`; fetched files in `codex-fix5/`.
- Patch applied CLEANLY (git apply --check passed, no rejects) against the vc19 tree. Codex's test-stop.py host simulation PASSED here (normal stop, blocked worker, repeated stop, late return, Maple ownership, stale save rejected).
- What the patch changes, per file:
  - `vmu_emu_jni.cpp` — mutex split: lifecycle mutex (never waited on by the worker) vs a timed core mutex serializing libevmu stepping with chooser inspection; stop no longer claims a save when the worker wedges (session quarantined until app restart, path/device never reused); autosave commit guarded so a late autosave can NEVER overwrite an image once cancelled/Maple owns it (temp-file commit cancelled); slow-motion/fast-forward modifiers cleared in standalone mode; pace logging every 2 s (wall vs requested vs dropped ms + frames) aimed at the startup slowdown; chooser image inspection bounded by a 75 ms timed lock; new xdAcquireMapleImages/xdReleaseMapleImages ownership hooks; vmuEmuIsActive now reports the run flag.
  - `core/hw/maple/maple_devs.cpp` — under XD_VMU_GUARD: the DC side reserves image ownership before reading a VMU file and holds it through fclose, finishing any standalone session first; vmuEmuStart refuses while Maple owns images.
  - `VmuPresentation.java` — visible Back button added to BOTH the VMU Image panel and the VMU Screen (effects) panel; hardware Back routed to close whichever panel is open; Play VMU stop moved OFF the UI thread (dedicated "XD-VMU-stop" thread + re-entry guard); stop status text no longer claims "VMU saved" (now "Play VMU closed").
  - `NativeGLActivity.java` — hardware Back routing to the presentation's panel handler at activity dispatch level.
  - `CMakeLists.txt` — libevmu compiled -O2 in Debug builds (Thor uses the debug variant; targets the slow emulation); XD_VMU_GUARD=1 defined.
  - `build.gradle.kts` — versionCode 20, versionName "XD-VMU3-v20" (set by the patch itself).
- Build: SUCCESS (9m 44s). Delivered `~/workspace/your_files/XD-VMU3-candidate.apk` 16,883,890 B sha256 `c9ab65d68a9766924b2172fec0b716045670f5ab77d143a428025a6decca2983`, package com.xue.xd, versionCode 20, arm64-only, signer peppermini cert SHA-256 `68f5c96e…64e76` IDENTICAL to vc14/vc19 (original XD key — installs as in-place update). 923 cheats + libevmu (456 Evmu symbols) verified in the APK; patch marker strings verified in native lib and dex. `XD.apk` (vc14 stable) NOT overwritten.
- DEVICE TEST OWED (Xue, Thor Max; use disposable VMU copies per Codex's notes): startup slowdown — capture the XD-VMU3 "pace" log lines (compare requested_ms vs wall_ms, check dropped_ms); freeze — play several minutes through multiple 15 s autosaves, try rapid stop/restart and switching to Dreamcast and back; BOTH Back buttons (before and after import) + hardware Back; D-pad and orientation unchanged; passive mirroring vs standalone; verify save contents after reopening an image. Known caveat from Codex: a wedged session now requires restarting XD and may lose unsaved changes (by design — no more fake "saved" claim).

- **Fix 5 / vc20 DEVICE TEST (2026-12-24 ~19:08 CST):** Xue installed vc20 in place and started Play VMU. First report: **still slow** — "Was it supposed to be this slow? I don't remember it being this slow." The -O2 libevmu change did NOT visibly fix the slow-from-start problem; the slowdown root cause remains open (pace logs in the build are the next evidence). Freeze behavior and Back buttons not yet reported in this session.

- **vc20 test continued (2026-12-24 ~19:09–19:14 CST):** D-pad works in Play VMU. **No freezing so far** in Chao Adventure ("feels like it's not going to crash"). **NEW layout defect:** in the VMU Image panel the Import button sits all the way at the bottom, partially off-screen — Xue can barely see it. Power Stone ran with cheats working (invincibility confirmed). **NEW defect after exiting Power Stone:** back in the XD library, **D-pad and joystick cannot select any game** (touch not yet tried; restart not yet tried). Possibly the v20 Back-routing/focus changes or the bottom panel holding focus after game stop.
- **vc20 test update (~19:15 CST):** library selection recovered — Xue: "Okay, now it works" (whether touch restored focus or it recovered on its own is unconfirmed). He moved on to the Chao round-trip test.
- **vc20 test — A/B buttons (2026-12-24 ~19:18 CST):** In Play VMU the physical D-pad works, but **A and B do not reach the VMU — Xue has to use the touchscreen for A/B**. His question: if the D-pad can be physical, why not A/B? Likely the panel/UI consumes A/B (select/confirm) before the Presentation forwards them to the VMU session. **Fix 6 / vc21 item: forward physical A/B to the VMU session while Play VMU is active, same as the D-pad.**
- **Round-trip test marker (2026-12-24 ~19:20 CST):** No items available this early in Chao Adventure, so Xue's test change is a **rename: the Chao is now "Ace"** in the VMU mini-game. Check: exit Play VMU (let it save), open Sonic Adventure, pull the Chao out of the VMU — if Sonic shows the name **Ace One**, the round trip works.

- **vc20 ROUND-TRIP TEST RESULT (2026-12-24 ~19:25–19:34 CST): FAILED, with a clear pattern.** (1) Chao renamed "Ace One" in Play VMU → exited → pulled out in Sonic Adventure: **name gone**. (2) Reopening Play VMU: **the name IS still there** — Play VMU's own save persists. (3) Chao sent from Sonic to the VMU → quit → open Play VMU: **no Chao there**. (4) Repeat: name set in Play VMU again missing on the Sonic side. **Leading hypothesis: Play VMU and the Dreamcast side are using DIFFERENT VMU image files** (e.g. Play VMU session on the standalone A1 image while Sonic/Per-Game VMU writes the per-game image, or the chooser's selected image differs from the one Maple loads). Each side is self-consistent; they just never meet. Next fix must verify, on device, exactly which file Play VMU opens vs which file Flycast's Maple layer reads/writes for Sonic Adventure, and unify them. Xue's next marker name: "Ace Two".
- **vc21 UI change (Xue, 2026-12-24 ~19:38 CST):** once physical A/B work in Play VMU (with the D-pad), **remove the on-screen touch button row** — Left, Up, Down, Right, A, B — from the Play VMU panel. Physical controls only; the touch row goes away entirely. Sequence matters: A/B forwarding must work FIRST, then remove the row.
- **vc21 UI change addendum (Xue, 2026-12-24 ~19:39 CST):** also remove the **Sleep** touch button — it doesn't work (consistent with the VMU-2 finding: SLEEP_EX is unimplemented in libevmu's emulated BIOS). So the removal list is the full touch row: Left, Up, Down, Right, A, B, and Sleep.
- **vc21 button colors (Xue, 2026-12-24 ~19:39 CST):** the four bottom-panel buttons get SOLID colors like the Dreamcast controller buttons: **Settings = blue, VMU Screen = green, Exit VMU = yellow, VMU Image = red.**

## Fix 6 (vc21) — BUILT 2026-12-24 ~19:57 CST (log `logs/vmu3-fix6.log`, script `build-vmu3-fix6.sh`)
Sequencing: GitHub source snapshot verified complete BEFORE any edit (repo head = SOURCE-README.md 948084c7 on Codex's v19-source + v20-candidate commits).

**Round-trip diagnosis (code-traced):** Maple's writable VMU root is ALWAYS `<home>/data/` (`hostfs::getVmuPath` -> `get_writable_data_path`; `config::VMUPath` is empty on Android — desktop-GUI-only). Sonic's A1 = `<home>/data/MK-51000_vmu_save_A1.bin`. Both sides open their file directly (no copies/caches). **The defect: candidate ranking was mtime-based ACROSS locations**, so a stale top-level `home/` copy of the per-game A1 with a newer mtime outranked the live `data/` copy — and Maple never writes a top-level copy, so a session on it can never meet the game (exactly the vc20 pattern: each side self-consistent). **Fix:** location outranks mtime on BOTH sides — Java `vmuImageCandidates()` now buckets `data/` {per-game A1, plain A1, others} before the same buckets elsewhere; native `vmuEmuStart` pass 0 only considers candidates under the writable data dir. Path proof logging: Maple `OnSetup` logs `XD-VMU3: VMU A1 read="..." write="..."` (**WARN_LOG** — this build's MAX_LOGLEVEL is LWARNING, so INFO_LOG is compiled out entirely; verified no INFO_LOG strings from that file exist in the binary), Play VMU logs `start: data dir=...` + `start: path=...` (tag XD-VMU3). Chooser rows now name the folder ("data/ folder — the game's own VMU" vs "in <parent>/ — not the game's folder"); the session status line shows the folder too. **Documented caveat:** Chao Adventure's SETTING items (NAME/GENDER/COLOR/D.O.B/TEL/U LIKE/SECRET) edit the VMU **owner profile**, which Sonic does not display as the Chao's name — the "Ace One" rename may have been an owner-name edit, invisible in Sonic even with the same file. Round-trip markers must be Chao presence / a stat or item change / a garden-set name, not the SETTING name.
**A/B:** new native hook `xdVmuPadButton()` in vmu_emu_jni.cpp, consulted at the top of `joystickButtonEvent` (android_input.cpp — the layer physical pad input actually flows through; Stage 8's lesson). While a session runs, D-pad + A/B (keycodes 19/20/21/22/96/97) feed a separate `g_padMask` OR-ed into the session mask (Java path kept, logs the keycodes it sees). Start/Select/Back not intercepted. Trade-off: during a session the pad drives the VMU, not the GUI behind it.
**UI:** touch pad row removed entirely (Left/Up/Down/Right/A/B/Sleep — buildPadPanel/padButton/padPanel deleted). Four main buttons now SOLID via styleDcButtonSolid: Settings blue, VMU Screen green, Play VMU/Exit VMU yellow (dark text), VMU Image red. VMU Image panel: list ScrollView fixed 300dp -> weight 1 and the panel itself is weighted in the root, so Import is always fully visible.
**Build:** SUCCESS. Delivered `~/workspace/your_files/XD-VMU3-candidate.apk` 16,950,657 B sha256 `bd4ab6f9f7a75287a2823e5fec7ea3d023b67b784ef8ff59ea931b0e43370b4f`, package com.xue.xd, versionCode 21, versionName XD-VMU3-v21, signer cert `68f5c96e…64e76` IDENTICAL to vc14/vc20. 923 cheats verified; native markers (`XD-VMU3: VMU %s read=`, `pad: keycode=`, `start: data dir=`) and dex markers verified in the APK. `XD.apk` (vc14) untouched. All vc20 content carried over (Fix 5 protections, Maple ownership rules, back buttons, libevmu, triangle icon, Stage 8 core).

**DEVICE TEST OWED (Xue, Thor Max):**
1. Install vc21 in place over vc20.
2. Tap **Play VMU**: the status line should read the Sonic image with **(data/)** after the file name. In Chao Adventure, press **physical A+B together** at the title screen — the game should start (this also proves physical A/B). Play with D-pad + A/B only; the touch button row should be GONE.
3. Exit via **Exit VMU** (solid yellow). Check the four buttons: Settings solid blue, VMU Screen solid green, Exit VMU solid yellow, VMU Image solid red.
4. Open **VMU Image**: the whole panel fits — **Import button fully visible**; Sonic's image row says "data/ folder — the game's own VMU".
5. **Round trip, Play VMU -> Sonic:** in Chao Adventure make a change Sonic can show — raise a stat or gain an item (do NOT use the SETTING-menu name; that edits the VMU owner profile, not the Chao's name). Exit Play VMU (let it save), launch Sonic Adventure, pull the Chao out at the Chao Transporter: the change should be there.
6. **Round trip, Sonic -> Play VMU:** in Sonic, send a Chao (or an egg) to the VMU, quit the game, open Play VMU: that Chao should be present in Chao Adventure.
7. If either direction fails, grab a logcat filtered on XD-VMU3: Sonic's `XD-VMU3: VMU A1 read="..." write="..."` and Play VMU's `start: path=...` must print the IDENTICAL absolute path — if they match and the change still doesn't cross, the cause is inside the image data, not file identity.
8. Still open from vc20 (not Fix 6 scope): Play VMU slow-from-start (capture the "pace" log lines if it persists); the one-off library focus loss after exiting Power Stone.

## vc21 Thor test (2026-12-24 ~20:10-20:30 CST) — ROUND TRIP WORKS
- Bottom buttons: solid colors confirmed ("that bottom looks sick... now it feels like a real Dreamcast").
- Physical A/B in Play VMU: WORK.
- Chao round trip: name set in Chao Adventure ("ABCDE") showed in Sonic Adventure after pickup, and persisted across a proper save + quit + reload. Earlier failures in this same session traced to quick load / quick save / continue flows — Sonic loses track of the VMU Chao unless the game is saved and quit properly and loaded normally. Xue's verdict: "You have to quit properly... you cannot quick load, quick save and continue, otherwise the game will lose track." File identity fix (vc21) + proper save flow = round trip PROVEN on device.
- Next fix requested by Xue (~20:32 CST): the VMU screen display is too small — make it WIDER.

## Fix 7 (vc22) — BUILT 2026-12-25 ~05:41 CST (log `logs/vmu3-fix7.log`, script `build-vmu3-fix7.sh`)
Directed by Xue right after the vc21 Thor test PASSED (~20:32-20:36 CST): (1) the VMU display is too small — make it WIDER; (2) the VMU Screen effects "are not as perfect as I want... not the same as the GBA DS" — his diagnosis: GBA DS uses actual SHADERS, XD's Java re-implementation is an approximation, and "the pixels are too big"; copy ALL of GBA DS's settings/shaders wholesale (mirror-the-whole-list rule), incl. the items he named live: Subpixels Strong, Scanlines, Soft Cells, pattern strength 0-100 in steps of 5, color correction ON/OFF, LCD ghosting ON/OFF, scale modes (Full Width / Zoom / Stretch / Edge Stretch / Pixel Perfect), and the full scaling-filter list (Smooth, Scale 2x, Scale 4x, HQ 2x, MMPX, XBR Lv2 + Lv3, OmniScale, "Sharpen").

**What shipped:** the Stage 5 CPU bitmap pipeline is REPLACED by an OpenGL ES pipeline — a GLSurfaceView (ES 3.0, render-when-dirty) filling ALL the space above the button row, drawn by the new `VmuGlRenderer.java`; passive display and Play VMU both render through it. The GBA DS pack GLSL was extracted byte-for-byte from the reference clone's `src/upscale_shaders.c` into `assets/vmu_shaders/` (generator `gen-vmu-glshaders.py`; all 7 files verified identical to `third_party/mgba-shaders` + embed_shaders.py's ES fixes). The upscale harness mirrors `upscale.c` (fullscreen quad, FBO passes, tex/texSize/outputSize + manifest uniforms at defaults, ES 1.00 header tried before ES 3.00, GPU gating lists tooWeak {Mali-G52} / triedFine {Adreno 840}, unbuildable filter draws as Sharp). Patterns (pattern_at / pipe_grid / pipe_grid_fine / pipe_pattern) are evaluated per-fragment at destination resolution in GLSL ports; grid line/soft bytes computed in C integer math on CPU. Scale modes port fit_rect_at + put_pic's Edge Stretch curve; **Full Width is the default**. CPU keeps only what upstream does on CPU: recolor, ghosting (now an On/Off toggle, On = Light; vc21-era Smart/Strong values read as On), and the color-correction LUT (verified Stage 5 port, unchanged). "Sharpen" = GBA DS's "Sharp" (nearest sampling) — no separate sharpen filter exists in the reference. Documented divergences (in the log, not hidden): under Stretch/Edge Stretch the mask stays crisp/glued instead of upstream's intermediate-target blur; ghosting cadence is per-render, not per-60 Hz-frame (unchanged from Stage 5); the reference's GB-only "Dot matrix" pattern and GBC color matrix are not part of the GBA list and are not exposed.

**Build:** memory-gated (≥1.5 GB ×3 checks) behind the Jarngreipr + XW/XC builds; first two Gradle starts failed on the shared `.gradle-home` journal-1 lock held by the Jarngreipr daemon (infrastructure, other build untouched); third start BUILD SUCCESSFUL in 7m 37s. Delivered `~/workspace/your_files/XD-VMU3-candidate.apk` 16,907,950 B sha256 `abdd1906824581583b0b299a6fd2f2fce326f7b4bad8f2add20053486470e0ac`, package com.xue.xd, versionCode 22, versionName XD-VMU3-v22, peppermini signer `68f5c96e…64e76` identical to vc14/vc20/vc21; 923 cheats + all 8 vmu_shaders assets verified in the APK; `XD.apk` (vc14) untouched. All vc21 content carried (round-trip fix, A/B hook, solid buttons, panels, libevmu, Stage 8 core).

**DEVICE TEST OWED (Xue, Thor Max):**
1. Install vc22 in place over vc21.
2. Launch Sonic: the passive VMU picture should fill the bottom screen's width (Full Width default) with the buttons/status line clear below it. If the VMU area is BLACK, grab a logcat filtered on XD-VMU3 (GL renderer string + per-filter build results print there) — the GL surface is the new risk.
3. VMU Screen panel: Scale cycles Pixel Perfect / Full Width / Zoom / Stretch / Edge Stretch; Pattern cycles the 7 (Off, LCD Grid, Scanlines, Soft Cells, Subpixels Light/plain/Strong); Strength 0-100 step 5; Color correction On/Off; Ghosting On/Off.
4. Scaling filter through all nine: Sharp, Smooth, Scale 2x, Scale 4x, HQ 2x, MMPX, XBR Level 2, XBR Level 3, OmniScale. First selection of each upscaler builds its shader program (brief pause is normal; a filter that can't build on the Thor's GPU draws as Sharp and logs why).
5. Play VMU: still renders/plays (orientation, physical A/B, round trip unchanged paths).
6. Still open (not Fix 7 scope): Play VMU slow-from-start; one-off library focus loss after Power Stone.

## vc22 Thor test (2026-12-25 ~00:05 CST) — panel too cramped; Zoom "does nothing"

Xue's photo shows the VMU Screen panel open inside the bottom screen: the VMU reduced to a thin strip at the top, the settings rows crammed underneath. His words: the menu "is just so small," "it's distorted," "needs more space" — and while it's open the VMU picture gets squeezed. He also cycled to the Zoom scale mode and saw no change, and judged the effects through that cramped panel ("doesn't hit me," some "kind of weird"). His fix list (~00:08 CST, go given): (1) settings pop up on the TOP screen while the bottom keeps the VMU at regular size; (2) use the bigger screen — more room, more settings to tweak; (3) fix Zoom; (4) add LCD-effect ideas from other apps (RetroArch, SkyEmu, Shaderlay — researched 2026-12-25).

## Fix 8 (vc23) — BUILT 2026-12-25 ~03:19 CST (log `logs/vmu3-fix8.log`, script `build-vmu3-fix8.sh`)

**What shipped:**
1. **Settings on the top display.** New `VmuFxPresentation` — a second Presentation on the display that is NOT the VMU's own (host picks it in `NativeGLActivity.createVmuFxPresentation`). The bottom "VMU Screen" button toggles it; the bottom screen's layout is never touched, so the VMU cannot be resized/squeezed/distorted by opening or adjusting settings. Full-display window: 26sp title + Back button, a live-preview hint, and roomy rows (18sp, 64dp-min buttons) — Scale cycle, Pattern cycle, **pattern strength as a real SeekBar slider (0–100 step 5)** replacing the −/+ buttons, Color correction On/Off, Ghosting On/Off, Ghost strength slider, Scaling filter cycle. The panel owns no state: every control writes `VmuPresentation`'s fx fields and calls `onFxChanged()` — same prefs, applied live to the VMU below. Fully controller-operable (D-pad focus, A activates, B/Back closes and returns focus; focus starts on Scale). While open, the controller serves the panel — the same modal bargain as stock Settings; a Play VMU session keeps running underneath. Fallback: if there is no second display or show() throws, the legacy bottom panel toggles exactly as in vc22 (kept unchanged).
2. **Zoom root cause: the squeeze, not the math.** `fitRect` is a faithful port of the reference (verified line-by-line vs `gba-ds-ref/src/ui.c`); Zoom = fill height, sides cropped. Zoom differs from Full Width only when the GL area is width-limited; with the vc22 panel open on the bottom screen the GL area collapses to a short wide strip where fit's min-ratio IS the height ratio — fit ≡ zoom by construction, and the panel was the only place the mode could be changed. Harness (fitRect verbatim): at full GL area 1240×913 all five modes are distinct (Zoom 1369×913, x=−64); at panel-open strips 1240×260 and 1240×420 Zoom == Full Width byte-identical — Xue's observation reproduced. The relocation removes the squeeze; no renderer change was needed or made.
3. **Ghosting strength** (the gap the other-apps research exposed): new `ghost_strength` pref, 0–95% step 5, slider on the top panel (greyed while ghosting is Off). GH_LIGHT's blend is now weighted per channel; at 50% it reduces to exactly the shipped bit-trick (kept as fast path). Play-mode settle renders scale with strength (`ghostSettleCount`, max 60) so heavy trails still converge. License discipline: behavior/values modeled only — NO code copied from RetroArch/SkyEmu/Shaderlay/arqGBA; the only ported code remains the GBA DS / mgba-shaders pack from Fix 7. Considered-but-not-added, named in the log: RetroArch's slang-shader library (duplicates the Fix 7 pack; CRT looks don't fit a 48×32 mono LCD), SkyEmu's per-system adaptive filter (XD has exactly one LCD), Shaderlay's per-app presets/overlay (different product), subpixel-pattern retune (kept per the mirror-the-list rule). Defaults unchanged — Xue's "weird" verdicts were made through the cramped panel at 100% strength (his photo), not evidence against the defaults.
4. **VMU Image chooser deliberately NOT moved** — it works on the bottom screen (Fix 6), moving it would risk the proven import/round-trip paths for no reported problem; stated in the log per the task's guardrail.

**Kept from vc21/vc22 (verified in the change set):** GL ES pipeline, all 9 GPU scaling filters, all patterns, all 5 scale modes, color-correction LUT, round-trip fix (data/ outranks mtime), physical A/B hook (xdVmuPadButton), no touch row, solid-color buttons, Import layout, back affordances, 923 cheats, libevmu, Stage 8 core, Maple ownership. Native code untouched (Java + version bump only). Standalone javac of the four touched/new files: clean.

**Build:** first gated start (~00:10 CST) failed in 1m 16s on the shared `.gradle-home` journal-1 lock (Owner PID 7234, another build's daemon — not disturbed, deliverable not overwritten). A waiter polled for the owner to exit; it exited 03:16 CST and the re-run was BUILD SUCCESSFUL in 1m 32s. Delivered `~/workspace/your_files/XD-VMU3-candidate.apk` 16,912,418 B sha256 `d858561055485cf2fa49ba1206b7e165cb97657fb6a8337a16ba48c2dd0bc68d`, package com.xue.xd, versionCode 23, versionName XD-VMU3-v23, peppermini signer `68f5c96e…64e76` identical to vc14/vc21/vc22; 923 cheats + 8 vmu_shaders assets + VmuFxPresentation in dex verified; `XD.apk` (vc14) untouched (sha256 `0ff47da6…6d` unchanged).

**DEVICE TEST OWED (Xue, Thor Max):**
1. Install vc23 in place over vc22.
2. Open VMU Screen settings: panel on the TOP screen, big and readable; VMU on the bottom unchanged in size while opening/adjusting/closing.
3. Strength slider works live; Scale/Pattern/Filter rows, Color correction + Ghosting toggles work by touch and controller (D-pad + A; B or Back closes, focus returns to bottom).
4. Zoom now visibly distinct from Full Width (fills height, sides cropped).
5. Ghosting On + Ghost strength slider: trail weight follows the slider (50% = vc22's exact look).
6. Play VMU still works.
7. Still open (not Fix 8 scope): Play VMU slow-from-start; one-off library focus loss after Power Stone.

## vc23 Thor test (2026-12-25 ~04:05 CST) — top-screen panel never appeared

Xue installed vc23 and pressed "VMU Screen": the settings still opened in the same spot — the small cramped panel on the bottom screen, identical to vc22. His words: "When I hit VMU screen, it should pop to the top. Well, it's not." / "pretty much didn't do anything." Fix 8's headline feature is device-FAILED as shipped. He gave the go for the next build at ~04:06 CST ("Okay. We'll start building the next one.").

## Fix 9 (vc24) — BUILT 2026-12-25 ~04:22 CST (log `logs/vmu3-fix9.log`, script `build-vmu3-fix9.sh`)

**Root cause — the Fix 8 mechanism is impossible on this device, not merely buggy.** Fix 8 aimed a `Presentation` at the DEFAULT display. The AOSP Presentation class doc states that creating a presentation on the main display makes `show()` throw `WindowManager.InvalidDisplayException` — and on the Thor the top screen IS the main display (display 0, 1920×1080; the VMU's bottom screen is display 4, 1240×1080). So every "VMU Screen" press in vc23 constructed fine, threw at `show()`, and the catch fell back to the legacy bottom panel — which is why what Xue saw was literally the vc22 panel. Suspects cleared from the code first: there is exactly ONE "VMU Screen" entry point (the button row's fxButton → toggleFxSettings; no second route exists), hostActivity is set on the single creation path before show(), the display-selection logic itself picked the right display, and the shipped vc23 dex verifiably contained the Fix 8 code (not a stale build).

**The fix — host the panel in a Dialog on the activity.** New `VmuFxDialog` (a plain `android.app.Dialog` hosted by NativeGLActivity, whose window is on the top display — the panel is on the top screen by construction, the same route stock Settings takes). Fix 8's panel carried over verbatim: same full-screen layout, roomy rows, pattern-strength slider (0–100 step 5), ghost-strength slider, all cycle rows/toggles, same state ownership (writes VmuPresentation's fx fields, `onFxChanged()` applies live to the VMU below), same controller behavior (D-pad/A, B/Back closes, focus starts on Scale). `VmuFxPresentation.java` is DELETED (0 references in source, 0 hits in the vc24 dex). `NativeGLActivity.createVmuFxDialog` replaces the old creator — no display enumeration at all. The bottom-panel fallback remains, but is no longer silent anywhere: every step of `toggleFxSettings()` logs under XD-VMU3 (no host activity / creation failed / show() threw + exception / success), so if the bottom panel ever appears again, logcat names the exact step that refused.

**Kept from vc21–vc23 (verified in the change set):** GL ES pipeline, all 9 GPU scaling filters, shader pack (8 assets), 923 cheats, round-trip fix, physical A/B hook, solid-color buttons, Import layout, VMU Image chooser on the bottom screen (still deliberately not moved). Native code untouched (Java + version bump only). Standalone javac of the three touched/new files: clean.

**Build:** first start (~04:11 CST) bounced off the shared `.gradle-home` journal-1 lock (Owner PID 55628, another build's daemon — waited via `build-vmu3-fix9-waiter.sh`, not disturbed); owner exited and the re-run was BUILD SUCCESSFUL in 1m 28s, `--no-daemon`, memory gate honored. Delivered `~/workspace/your_files/XD-VMU3-candidate.apk` 16,912,559 B sha256 `e6f56f02647265e8f9393567ce4a6770df8a575cd2fb4edea18af3e777a4c3e6`, package com.xue.xd, versionCode 24, versionName XD-VMU3-v24, peppermini signer `68f5c96e…64e76` identical to vc14/vc21/vc22/vc23; 923 cheats + 8 vmu_shaders assets + VmuFxDialog in dex verified; `XD.apk` (vc14) untouched (sha256 `0ff47da6…76d` unchanged).

**DEVICE TEST OWED (Xue, Thor Max):**
1. Install vc24 in place over vc23.
2. Press "VMU Screen": panel on the TOP screen, big and readable; VMU on the bottom unchanged in size while opening/adjusting/closing. (If the bottom panel appears instead, grab a logcat under tag XD-VMU3 before any further change — it now names the failing step.)
3. Strength slider works live; Scale/Pattern/Filter rows, Color correction + Ghosting toggles work by touch and controller (D-pad + A; B or Back closes, focus returns to bottom).
4. Zoom now visibly distinct from Full Width (fills height, sides cropped).
5. Ghosting On + Ghost strength slider: trail weight follows the slider (50% = vc22's exact look).
6. Play VMU still works.
7. Still open (not Fix 9 scope): Play VMU slow-from-start; one-off library focus loss after Power Stone.

## For Claude (shared 2026-12-25, Xue's request)
- Wi-Fi VMU mating idea (Xue's, logged earlier, NOT started, feasibility unproven): Chao Adventure mating wants a second VMU. Xue prefers a Wi-Fi link between two devices running XD over a same-device second virtual VMU. If you (Claude) want to explore it, start from the Play VMU / libevmu code and the proven data/ round-trip paths — do not break those.

## Wi-Fi VMU mating — research (2026-12-25)
Full report: `~/workspace/flycast-inspect/VMU_WIFI_RESEARCH.md`. Scope widened by Xue: not just Chao mating — also VMU link battling and general VMU-to-VMU trading, between two devices running XD over Wi-Fi.
- Real hardware: two VMUs plug directly into each other (no console involved) and talk over the LC86K87's SIO1 synchronous serial port — effectively SPI, one master / one slave. Every link feature is a short burst exchange, not a continuous stream: BIOS file copy (with a 1-byte echo handshake), Chao mating (swap Chao records), Chao battle (both Chao records copied to both VMUs, then the battle runs locally — you could literally unplug mid-battle on real hardware), Chao Adventure 2 mate/battle, and Godzilla Generations' Gamera/Mothra Dream Battle (the only other confirmed 2P link games). Everything else (Pocket GT, Pinta's Quest, Power Stone minis) is 1P only.
- The gap is in libevmu, not the network: XD's vendored libevmu defines the SIO registers (SCON0/SCON1/SBUF0/SBUF1) but has NO serial peripheral — SCON writes are no-op `break;` cases in evmu_ram.c, nothing shifts bytes or raises the serial interrupt. No link feature can work until that engine is written, even on one device.
- Flycast upstream has no VMU-to-VMU link (its MapleLink/DreamLink/DreamPotato code is the docked console↔VMU path — different thing). Prior art: DreamPotato (standalone VMU emulator) shipped VMU-to-VMU in 2025 between two instances in one app, "not perfectly accurate" — proof the approach works. ElysianVMU planned serial-over-TCP years ago, never shipped usable; nobody has done it over a network.
- Options ranked: (B) app-level file/Chao trading over Wi-Fi using XD's proven import paths — easiest, ships anytime, but trading only (mating/battle logic lives in the game, can't be faked by file swap); (C) write the SIO1 engine + second VMU instance in XD, bridge in-process — covers everything between Xue's own two VMUs on one Thor, and is the required testbed; (A) same bridge over a LAN socket between two XD installs — the actual goal, plausible because all link protocols are turn-based bursts that tolerate latency.
- Recommended order: C's milestone first (two local VMUs, BIOS file copy crosses), then split the pipe over Wi-Fi (A); B anytime as a bonus. Hardest unknown: the missing serial engine + connection-detect/handshake behavior (reference: gyrovorbis/vmu-bios-disassembly). Bottom line: feasible, proven in-process by DreamPotato; the Wi-Fi is the easy half.

## Wi-Fi VMU link spike — milestone 1 DONE (2026-12-25)

Full report: `~/workspace/flycast-inspect/vmu-link-spike/SPIKE_REPORT.md`. The missing SIO engine now exists (in a scratch copy of libevmu at `vmu-link-spike/libevmu/`, shipping tree untouched): SIO0-out cross-wired to the peer's SIO1-in both ways, sender clocked from SBR and only while the peer's receiver is armed, END/OV/IRQ semantics per Sega's samples, and P7.3 connection-detect raised on both devices by `EvmuSio_attachLink`. Validated in two phases: (1) Sega's unmodified SioTx/SioRx samples exchanged their counting sequence in order; (2) a real file copy — a 512-byte LINKTEST file created on VMU A was read via `fm_prd_ex`, sent byte-by-byte with the BIOS 1-byte-echo handshake, written into VMU B's flash via `fm_wrt_ex`, and published with real FAT/dir entries. All 512 data bytes and all 512 echoes traced bit-exact inside the engine; B's saved image holds LINKTEST at block 100 byte-identical to A's, and B's filesystem lists it. Notable gotcha for future VMU code: `@r2`/`@r3` indirect addressing hits the SFR page, only `@r0`/`@r1` reach RAM — that was the one real bug in the transfer programs. Next step is milestone 2 (Option A): carry the same bridge over a LAN socket between two XD installs — transport must preserve the sender-stalls-until-receiver-arms semantics, P7.3 follows socket state, and the SIO1 interrupt path (implemented, untested) needs checking against a real game (Chao Adventure) driving the link.

## Fix 10 (vc25) — BUILT 2026-12-25 ~04:38 CST (log `logs/vmu3-fix10.log`, script `build-vmu3-fix10.sh`)

**Xue's vc24 Thor test (~04:28 CST): the top-screen panel WORKS** — "Once I click that it's actually at the top screen." Two layout asks, verbatim: "Can you move that all the way to the top and move the bottom back down to the bottom right instead of to the bottom top right?" (the header's Back button was "just harder to reach") and "have it down to the bottom right and shift all the UI more to the top so there's space at the bottom for the back button."

**The change — `VmuFxDialog.java` only, layout only.** (1) Back button out of the header (title alone now) into a new footer row at the very bottom, gravity END — bottom right corner; same button, same styling, same tap-to-dismiss; controller B / Back key still closes (dispatchKeyEvent untouched). (2) The settings ScrollView is wrap-content instead of the weighted fill, so header + hint + all seven rows pack against the top of the screen; a weighted spacer pushes the footer to the bottom edge and the footer carries a 16dp top margin, so the Back button always sits in its own row with clear open space above it — never crowding or overlapping the last settings row. Everything else identical to vc24: Dialog mechanism, XD-VMU3 logging, all rows/sliders/toggles, live apply via `onFxChanged()`, GL pipeline, shader pack, round-trip. Native code untouched. Standalone javac of the modified file: clean.

**Build:** memory gate passed at check 12 (MemAvailable 1,897,424 kB; sibling builds vc27/vc16 undisturbed), BUILD SUCCESSFUL in 1m 17s, `--no-daemon`. Delivered `~/workspace/your_files/XD-VMU3-candidate.apk` 16,912,662 B sha256 `296b1d9f98224f46ec95a509dc6b65abc21bd9fc267d2406b9b18ec6119ded3d`, package com.xue.xd, versionCode 25, versionName XD-VMU3-v25, peppermini signer `68f5c96e…64e76` identical to vc24; 923 cheats + 8 vmu_shaders assets verified; `XD.apk` (vc14) untouched.

**DEVICE TEST OWED (Xue, Thor Max):**
1. Install vc25 in place over vc24.
2. Press "VMU Screen": panel on the top screen; settings start at the very top; clear open space at the bottom; Back at the bottom right, not touching the last row.
3. Tap Back (bottom right) closes; controller B / Back key still closes.
4. Spot-check unchanged: strength slider live, all rows/toggles, Zoom distinct, Play VMU underneath.
5. Still open (not Fix 10 scope): Play VMU slow-from-start; one-off library focus loss after Power Stone.

## Fix 11 (vc26) — BUILT 2026-12-25 ~10:37 CST (log `logs/vmu3-fix11.log`, script `build-vmu3-fix11.sh`)

**Xue's vc25 Thor test (~05:23 CST): the panel is CUT OFF and Back is unreachable** — "It's cut off. I told you guys to move the rest of it up. It's cut." / "I can't even get back." **Why vc25 clipped:** Fix 10 stacked a WRAP_CONTENT-height ScrollView above a weight-1 spacer and the footer in a vertical LinearLayout; the seven rows total ~680 dp, taller than the top display's usable height, so the ScrollView claimed the content's full height in the first measure pass, the spacer collapsed to zero, and the footer was laid out at/past the window's bottom edge — Back rendered off-screen. **Xue then replaced the Back-placement spec (~05:24 CST):** "Remove that back button and add it to the VM screen when you click on the settings, the VM screen." / "When you click on it, have it show back. And then when you click back, that should disappear and show VMU screen again."

**The changes.** (1) **Fit (`VmuFxDialog.java`):** footer/Back/spacer removed; the ScrollView is now height 0 + weight 1 — exactly the space the window leaves under header+hint on the real display — with the rows at natural height scrolling inside it (touch native; D-pad focus scrolls rows into view); content still anchored to the top; a post-layout log under XD-VMU3 records window/viewport/content heights so a logcat proves the fit. (2) **Toggle (`VmuPresentation.java`):** the panel has NO Back button; the existing "VMU Screen" button is the toggle — `fxButton` is a field now, and `setFxSettingsOpen(open, how)` is the single state driver: after a successful `show()` it sets the label to "Back"; close-via-button (toggle dismisses, field nulled first) and close-via-controller (the dialog's OnDismissListener catch-all, which also covers `dismissFxSettings()`) both reset it to "VMU Screen"; the helper is idempotent and logs every transition under XD-VMU3, so the label stays in sync on all three paths. Controller B/Back close inside the dialog is unchanged; the bottom-panel fallback keeps the same label sync. (3) **Launcher icon (Xue, ~07:24 CST):** new artwork from `~/workspace/your_files/XD-icon-final.webp` (sha256 `85844858…020b9`, verified) — white DC-style controller + VMU, blue Wi-Fi arcs, orange triangle on dark. Legacy mipmaps replaced with full-bleed resizes (48–192 px); adaptive foreground is now a 432×432 bitmap (artwork at 64%, centered, safe-zone safe) replacing the old vector triangle; background kept dark, its solid matched #14181D → the artwork's edge #151921 for a seamless blend. Everything else identical to vc25: Dialog mechanism, row order/controls, live apply, GL pipeline, shader pack, 923 cheats, round-trip; native code untouched; standalone javac of both Java files clean.

**Build:** the memory gate waited ~7 h across six rounds behind the Jarngreipr vc16 / FG-2 builds (two 240-check timeouts, three rounds killed by VM restarts, siblings never disturbed); after the last restart no sibling builds were alive (MemAvailable ~1.83 GB), the gate passed at once and Gradle finished BUILD SUCCESSFUL in 1m 19s, `--no-daemon`. Delivered `~/workspace/your_files/XD-VMU3-candidate.apk` 17,063,619 B sha256 `cbe319e555576b7f561e694bd46cf181f20c9a8147955987a71c27179e7899ea`, package com.xue.xd, versionCode 26, versionName XD-VMU3-v26, peppermini signer `68f5c96e…64e76` identical to vc25; 923 cheats + 8 shader assets + new icon assets verified in the APK; `XD.apk` (vc14) untouched.

**DEVICE TEST OWED (Xue, Thor Max):**
1. Install vc26 in place over vc25; launcher icon = new controller/VMU artwork on dark.
2. Press "VMU Screen": panel on the top screen, settings from the very top, all rows reachable (scroll if needed), nothing clipped; NO Back button in the panel.
3. While open, the bottom button reads "Back" — tap it: panel closes, VMU screen returns, button reads "VMU Screen" again.
4. Reopen and close with controller B/Back: panel closes AND the button still resets to "VMU Screen".
5. Spot-check unchanged: sliders live, Zoom distinct, Play VMU underneath.
6. Still open (not Fix 11 scope): Play VMU slow-from-start; one-off library focus loss after Power Stone.

## Fix 12 (vc27) — BUILT 2026-12-25 ~15:10 CST (log `logs/wifi-link-v27.log`, script `build-vmu3-fix12.sh`)

**The Wi-Fi VMU link integration** (Xue's go ~14:33 CST after vc26 tested GOOD: "Just start building it"). The design is the one the two spike milestones proved (`vmu-link-spike/`): milestone 1 crossed a 512-byte LINKTEST VMU→VMU byte-identical through the EvmuSio cross-wiring; milestone 2 ran the full thing over a real TCP socket with the 1-byte credit protocol, including the clean LINK DOWN negative test. SPIKE2_REPORT's integration checklist was the work list.

**Engine move.** The spike libevmu was diffed against XD's vendored libevmu and the delta applied as a patch: 19 hunks across 6 files (`lib/CMakeLists.txt`, `evmu_device.h`, `evmu_device_.h`, `evmu_device.c`, `evmu_cpu.c`, `evmu_rom.c`) plus 3 new files (`evmu_sio.h`, `evmu_sio.c`, `evmu_sio_.h`). A `diff -rq` afterwards shows the vendored tree matches the spike libevmu exactly. The SIO1 IRQ dispatches to vector **$3B** in this libevmu (not the $33 in Sega's sample comments) — honored. One hunk to know about: the spike widens the emulated-BIOS `fm_wrt_ex` HLE in `evmu_rom.c` to write any in-range flash page (stock only permits writes inside the game file's own blocks); BIOS-driven file creation (the FAT/dir writes behind file copy/trading) needs it, and in-range game writes behave identically to stock.

**Transport (`jni/src/vmu_link.cpp` + `vmu_link.h`).** Thread split per the checklist: a dedicated socket thread moves ONLY raw bytes between the fd and two mutex-guarded deques and flags socket death; every protocol and device/SFR touch happens in `xdLinkEmuSlice(cycles)`, called from the VMU session thread under `g_coreMutex` with the frame's elapsed cycles (ns→6 MHz). Each side attach-links its real VMU to a local shadow EvmuDevice (CPU never runs; only `EvmuSio__advance` at 6000 cycles per 1 ms chunk) — the harness arrangement verbatim, including the credit rule (grant only while local SCON1.CTRL is set and creditsGranted == delivered + in-flight + queued; at most one byte in flight per direction) and P7.3 following the socket exactly (attach after the session is up, detach the moment it dies; a filecopy receiver on link-down never saves, so no partial files). Wire protocol: `'H' <version=1> <role>` HELLO (host 'A', guest 'B') / `'C'` CREDIT / `'D' <byte>` DATA on TCP port **52100**; the host binds INADDR_ANY, the guest retries the connect for ~30 s. Version mismatch or same-role pairing fails the session. Deliberate deviation from the harness: the cable attaches only AFTER the peer's HELLO validates, not when our HELLO is queued — P7.3 must not rise for a mispairing. Session end saves VMU 2 (local mode) before teardown; the wedged-session path aborts only the socket thread and leaves the link's devices quarantined with the session device.

**JNI (`vmu_emu_jni.cpp`).** New exports: `vmuLinkHostWifi`, `vmuLinkJoinWifi(ip)`, `vmuLinkLocal(candidates)`, `vmuLinkStop`, `vmuLinkState`, `vmuLinkStatus`, `vmuLinkSecondPath`, `vmuLinkSetActive`, `vmuLinkActive`, `vmuLinkReset`. An atomic active-VMU selector routes the pad + LCD to VMU 2 in local mode (the other VMU gets mask 0); VMU 2 steps with the same elapsed budget and autosaves on the same 15 s cadence. Local start skips the session's own image, prefers the first other image containing a GAME file, falls back to the first loadable image, else answers "No second VMU image found — import another VMU image first". All link starts require a live Play VMU session.

**UI (`VmuPresentation.java`).** A fifth equal-weight solid button, "VMU Link" (purple — blue/green/yellow/red were taken by the vc21 set), opens the link panel (same weighted-slot pattern as the image panel; controller Back closes it; opening any panel closes the others). Panel: live status line (polled), **Host a link**, NSD-discovered hosts as tap-to-join rows plus a manual-IP field + Join, **Link a second VMU on this device**, the VMU 1/VMU 2 view switch (local mode only, labeled with VMU 2's file name), **Unplug link**, and **Reset VMU** (resets the VMU out of a stuck link state; the cable stays plugged). NSD: service type `_xdvmulink._tcp`, name "XD VMU Link", port 52100; the host registers on Host tap and unregisters on unplug/link-down/session end; discovery runs while the panel is open; a WifiManager multicast lock is held while discovering or hosting; resolves are serialized (older Android allows one outstanding resolve). No manifest changes were needed — stock Flycast already declares INTERNET, ACCESS_NETWORK_STATE, ACCESS_WIFI_STATE and CHANGE_WIFI_MULTICAST_STATE.

**Update check (`UpdateChecker.java`, Xue's standing rule).** Once per process from `NativeGLActivity.onCreate`: background GET of `api.github.com/repos/TheXeffect/xd/releases/latest`; on a strictly newer release, one prompt — "There's an update — do you want to download?" — Download opens the APK asset, Later/dismiss remembers that version. The repo does not exist yet, so today the check 404s and stays silent, as designed. Adaptation vs the XW/XC checker: XD's versionName is "XD-VMU3-vNN", not a dotted public version, so both sides compare by build number — the trailing `vNN` of the installed versionName (fallback versionCode) against the last `vNN` in the release tag; tags for TheXeffect/xd should carry the build number (e.g. `v28`). Asset pick: first asset named `XD*.apk`, else the first `.apk`.

**Build:** memory gate waited behind the concurrent WatermelonU-merge and SmartTube builds (MemAvailable dipped to ~300 MB; nothing killed or disturbed), then BUILD SUCCESSFUL in 15m 38s, `--max-workers=1 --no-daemon`. Pre-build checks: `vmu_link.cpp` host-compiled clean against the vendored headers with the real libgimbal defines; the two edited Java files are error-free under javac (only missing-classpath noise in unrelated files). One compiler warning kept as-is: an unused `wireOutPush` helper in vmu_link.cpp (the slice flush writes the outbox directly; the socket path was verified complete in both directions in the source). Delivered `~/workspace/your_files/XD-VMU3-candidate.apk` 17,090,127 B sha256 `b0b9feea9eeffe140a429bb634590b94a552a884ad83bc0fb8d87a18ec5e97f8`, package com.xue.xd, versionCode 27, versionName XD-VMU3-v27, peppermini signer `68f5c96e…64e76` identical to vc26 (installs over vc26); 923 cheats assets + link status strings in libflycast.so verified in the APK; `XD.apk` (vc14) untouched.

**DEVICE TEST OWED (Xue, Thor Max) — one Thor:**
1. Install vc27 over vc26; confirm everything vc26 does still works (Play VMU, VMU Screen panel toggle, cheats).
2. Import a second VMU image (VMU Image panel) if only one is on the device.
3. Play VMU → VMU Link → "Link a second VMU on this device": status should read "Linked on this device — VMU 2 is plugged in"; the view-switch button appears — flip between VMU 1 and VMU 2 and drive each with the pad.
4. In a link-capable VMU program (e.g. the VMU BIOS file manager / Chao Adventure link features), run a copy/trade between the two VMUs; quit Play VMU properly and confirm both images kept their changes (the save-and-quit rule from vc21 applies).
5. Unplug mid-link and Reset VMU: the VMU should recover to its menu instead of hanging on a link screen.
6. Update check: nothing should appear (the xd repo has no releases — silence is correct).

**NEEDS A SECOND DEVICE (Xue has one Thor — untestable by him):** actual two-XD Wi-Fi pairing — Host on one, NSD row or IP join on the other, HELLO handshake, then file copy / Chao mating / Chao battle / link mini-games between two physical VMUs; and the two-device link-down behavior.
