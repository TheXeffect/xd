Built with the help of AI. Tested on the AYN Thor only. Untested on other devices.

I'm still a rookie — this is my first time developing apps and building with AI. Please go easy on me.

## Moving your VMU to XVMU (the phone VMU)

Two ways to get your VMU onto your phone:

**1. Wi-Fi VMU Link (no files to copy)**
Put the Thor and your phone on the same Wi-Fi. In XD open **VMU Link** and host; in XVMU on your phone open **VMU Link** and join. Once linked you can copy files, trade, mate Chao, and battle.

**2. Copy the file**
XD's live VMU file sits in the `data` folder inside XD's home folder — look for a file like `MK-51000_vmu_save_A1.bin`. Copy that `.bin` to your phone, then in XVMU tap **Load VMU** and pick it.

Use the file inside `data`. A VMU file sitting in the top level of the home folder is an old copy, not the live one.

Before you copy: save inside the game and quit the game properly. Don't rely on save states — they don't keep the VMU in sync with the game.

# ⚠️ IMPORTANT: Save properly, or the VMU won't work right

## Moving your VMU to XVMU (the phone VMU)

Two ways to get your VMU onto your phone:

**1. Wi-Fi VMU Link (no files to copy)**
Put the Thor and your phone on the same Wi-Fi. In XD open **VMU Link** and host; in XVMU on your phone open **VMU Link** and join. Once linked you can copy files, trade, mate Chao, and battle.

**2. Copy the file**
XD's live VMU file sits in the `data` folder inside XD's home folder — look for a file like `MK-51000_vmu_save_A1.bin`. Copy that `.bin` to your phone, then in XVMU tap **Load VMU** and pick it.

Use the file inside `data`. A VMU file sitting in the top level of the home folder is an old copy, not the live one.

Before you copy: save inside the game and quit the game properly. Don't rely on save states — they don't keep the VMU in sync with the game.

**Always save inside the game the normal way and quit the game properly.** Do **not** rely on the emulator's save states (quick save / quick load / continue) for anything VMU-related — a save state does not keep the VMU in sync with the game, so your Chao can be lost or stop working properly. If you want your Chao and VMU saves to stay correct, save in-game and exit properly every time.

# XD VMU-3 — Codex Handoff

The [complete source tree](flycast-vmu3) on main includes internal build vc31 (public version 1.3). The [v19 baseline](../../tree/614026b8275d9192b4bafbe7d18d502b06aa2096/flycast-vmu3) is available in history. Vendored dependencies are included. Do not apply the patch a second time on main.

See [test notes](v20/README.md). Run the host regression test from flycast-vmu3 with `python3 ../v20/test-stop.py`. The release signer and device testing remain separate. Keep signing material outside this repository.

## Current state — public version 1.3 (internal build vc31)

Public releases of XD use dotted versions (1.0, 1.1, ...) in the version name and release tag; the internal build count (vc31, versionCode 31, versionName XD-VMU3-v31) keeps climbing underneath.

What's added on top of stock Flycast:

- A playable VMU on the second (bottom) screen, with VMU save round-trip (Chao included) between the emulator and the VMU.
- VMU Screen FX panel on the top screen: GBA DS-style shader patterns (subpixels, scanlines, soft cells), pattern strength, color correction, LCD ghosting, and scaling filters (Smooth, Scale2x, Scale4x, HQ2x, MMPX, xBR levels 2/3, OmniScale, Sharpen) with five second-screen scale modes.
- vc26: VMU Screen panel fit fix (all settings reachable by scrolling, nothing clipped) and the "VMU Screen"/"Back" toggle button; new launcher icon.
- vc27: Wi-Fi VMU link — two VMUs connect over the local network for file copy/trading, Chao mating and battles (EvmuSio link engine in libevmu, TCP credit protocol, host/join pairing UI with a Reset VMU escape), plus a same-device local link between two VMU images in one app; in-app update check (stays silent until a newer release exists).
- vc28: every in-panel Back button removed from XD's own panels (VMU Screen, VMU Image, VMU Link) — they took up too much space; going back is only the bottom button flipping to "Back" while its panel is open, now on every bottom-row panel. The update check also recognizes dotted public release tags (1.0, 1.1, ...), so the first public release prompts on installed builds.
- vc29: the update prompt's Download now downloads the new APK and hands it to the system installer from inside the app (with a progress dialog) instead of opening the browser; the browser is only the fallback if the in-app download or install can't start.
- vc30: while browsing the game library, the highlighted game's name now shows in large text on the bottom screen (starting a game hands the screen back to the VMU, returning to the library brings the name back). The VMU Link menu moves to the TOP screen as an overlay (the bottom panel overflowed the Thor's bottom screen — Host and the lower buttons were unreachable; the bottom screen's VMU display now stays untouched while the menu is open), and typing the host's IP there raises the on-screen keyboard (it never appeared in the old bottom panel). Link stability fixed: after a real disconnect the link state used to flap connected/lost at frame rate and sessions went stale ("link already active", the other side never unplugging) — a dead connection now ends the session exactly once on both ends, and Unplug fully clears all link state. Also fixed: the "VMU Screen" button could be left reading "Back" with nothing open (its panel's toggle state could desync when another panel opened). And the update checker no longer loops: it knows this build is public 1.2, so releases 1.1/1.2 don't prompt again after updating (a genuinely newer one, e.g. 1.3, still will), and a release downloaded in-app is remembered so it can never prompt twice.
- vc31: the library game-name display on the bottom screen is removed (the regular VMU image shows in the library again). The bottom-screen Settings button now closes Settings on a second tap, exactly like Done. Cheats you enable now stay enabled per game after quitting and relaunching. Typing an IP address with dots in the VMU Link manual-IP field works properly. The five main bottom-screen buttons (Settings, VMU Screen, Play VMU, VMU Image, VMU Link) now use the XVMU theme colors. The update checker knows this build is public 1.3, so release 1.3 won't prompt on it (a newer one, e.g. 1.4, still will).
- 923 bundled cheat codes.
