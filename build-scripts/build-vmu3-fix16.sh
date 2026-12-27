#!/bin/bash
# XD VMU-3 FIX 16 build (vc31, public 1.3, on top of vc30).
# Xue's go 2026-12-26, from his vc30 device test + the XD queue.
# Exactly five items, nothing else:
# 1. Library game-name display REMOVED (the Fix 15 menu mode he
#    reversed after seeing it live: "that just shows the name. I
#    don't want the name. I thought you were going to display the
#    regular image from the VMU."). The bottom screen shows the
#    regular VMU image in the library again: menuGameLabel, its
#    poll and the JNIdc.guiHighlightedGameName getter are gone
#    from VmuPresentation/JNIdc/Android.cpp, and gui.cpp no longer
#    records the highlighted item (setter, getter and both call
#    sites removed). guiIsContentBrowser stays (BaseGLActivity
#    uses it).
# 2. Bottom-screen Settings button is now a true TOGGLE. It calls
#    gui_show_settings(), which used to early-return when already
#    in GuiState::Settings — opening worked, a second press never
#    closed ("in the setting still doesn't go back"). The Settings
#    screen's Done body now lives in gui_close_settings()
#    (core/ui/settings.cpp, declared in gui.h; the maple change
#    trackers moved to file scope), the Done button calls it, and
#    gui_show_settings() calls it when already in Settings — so
#    closing from the bottom button is identical to Done (return
#    to Commands in-game / Main otherwise, maple reconnects,
#    SaveSettings).
# 3. Cheats persist per game. Root cause was twofold: toggling a
#    cheat only flipped an in-memory flag (enableCheat), and
#    saveCheatFile() forced every "enable" to false when writing.
#    enableCheat() is now out-of-line (core/cheats.cpp) and saves
#    the set back to the game's recorded .cht file on every
#    toggle (failures logged, never thrown into the GUI);
#    saveCheatFile() writes the real enabled flags. Companion fix
#    in BaseGLActivity.seedBundledCheats: an existing .cht is
#    never overwritten anymore — the old length-differs re-copy
#    would have wiped the saved flags on the next launch.
# 4. Manual-IP dot fix in the VMU Link UI: VmuLinkDialog's field
#    used TYPE_CLASS_NUMBER | TYPE_NUMBER_FLAG_DECIMAL, whose
#    keypad drops periods (the XVMU bug). It now uses XVMU's exact
#    fix: DigitsKeyListener("0123456789.") over a raw
#    TYPE_CLASS_TEXT | TYPE_TEXT_VARIATION_URI |
#    TYPE_TEXT_FLAG_NO_SUGGESTIONS input type. The bottom
#    fallback panel's field in VmuPresentation got the same
#    recipe for consistency.
# 5. The five main bottom-screen buttons take the XVMU theme
#    colors: the exact shell() gradient triples + label colors
#    from XVMU's BodyColors (Blue/Green/Yellow/Red/Purple — the
#    five colors Xue added to the VMU lineup), one per button,
#    keeping each button's color identity (Settings blue, VMU
#    Screen green, Play VMU yellow, VMU Image red, VMU Link
#    purple) in XVMU's TL_BR shell-gradient style
#    (styleVmuButton in VmuPresentation). Panel/dialog buttons
#    are unchanged.
# Version: versionCode 31, versionName "XD-VMU3-v31" (the tree's
# convention, as vc30 was "XD-VMU3-v30"), and UpdateChecker's
# PUBLIC_VERSION baked to "1.3" the same way vc30 baked "1.2" —
# tag 1.3 must NOT prompt on this build, 1.4 must. Update
# checker still points at TheXeffect/xd.
# NOT changed: package, icon, link protocol/engine, VMU Screen
# effects, cheats database contents. Deliverable overwrites
# ~/workspace/your_files/XD.apk (this is the public 1.3 build;
# a copy also lands in XD-VMU3-candidate.apk per tree habit).
# Signing password comes from the XD_KS_PASS env var (never
# written to disk or into logs).
#
# MEMORY GATE: other Gradle builds share this box. Do NOT
# OOM-fight them: wait until MemAvailable >= 1.5 GB for 3
# consecutive 30 s checks, then build with --max-workers=1 and
# --no-daemon. Never kill or disturb other builds or daemons.
i=0
streak=0
while true; do
  i=$((i+1))
  AVAIL=$(awk '/MemAvailable/ {print $2}' /proc/meminfo)
  if [ "$AVAIL" -ge 1500000 ]; then streak=$((streak+1)); else streak=0; fi
  echo "mem gate $i: MemAvailable=${AVAIL}kB streak=$streak/3"
  if [ "$streak" -ge 3 ]; then break; fi
  if [ "$i" -ge 240 ]; then echo "MEM GATE TIMEOUT after 240 checks"; exit 1; fi
  sleep 30
done

source ~/workspace/android-toolchain/gradle-env.sh
export JAVA_HOME=~/workspace/android-toolchain/jdk21
export PATH="$JAVA_HOME/bin:$PATH"
# Flycast-specific truststore (egress proxy CA rotates; shared .gradle-home one is stale)
export JAVA_TOOL_OPTIONS="-Djava.net.preferIPv4Stack=true -Djavax.net.ssl.trustStore=/home/hatch/workspace/flycast-inspect/truststore.p12 -Djavax.net.ssl.trustStorePassword=changeit -Djavax.net.ssl.trustStoreType=PKCS12"
export XD_KS_PASS="$(grep -oE 'ks-pass pass:[^ \\]+' ~/workspace/dolphin-split/stage9-7-build.sh | head -1 | sed 's/.*pass://')"
echo "XD_KS_PASS length: ${#XD_KS_PASS}"
# NOTE: do NOT pkill GradleDaemon (other trees may have daemons).
cd ~/workspace/flycast-inspect/flycast-vmu3/shell/android-studio || exit 1
./gradlew assembleDebug --max-workers=1 --no-daemon
GX=$?
echo "GRADLE_EXIT=$GX"
ls -la flycast/build/outputs/apk/debug/ 2>/dev/null
if [ "$GX" != "0" ]; then echo "BUILD FAILED - deliverable NOT overwritten"; exit 1; fi
cp flycast/build/outputs/apk/debug/flycast-debug.apk ~/workspace/your_files/XD.apk
cp flycast/build/outputs/apk/debug/flycast-debug.apk ~/workspace/your_files/XD-VMU3-candidate.apk
echo "COPIED:"
ls -la ~/workspace/your_files/XD.apk ~/workspace/your_files/XD-VMU3-candidate.apk
sha256sum ~/workspace/your_files/XD.apk
