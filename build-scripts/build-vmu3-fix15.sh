#!/bin/bash
# XD VMU-3 candidate FIX 15 build (vc30, on top of vc29).
# From Xue's live Thor test of vc28 + XVMU (2026-12-25 ~16:31-16:46
# CST) — the link CONNECTED and a Chao Adventure exchange ran, then
# flapped connected/lost repeatedly, froze on disconnect, and left
# stale sessions behind; the link panel also overflowed the bottom
# screen and its IP field never raised the keyboard. His go for
# this build came at ~16:46 CST after reviewing the fix list.
#
# Fix 15 changes:
# 1. VMU Link menu -> TOP screen: new VmuLinkDialog (plain Dialog
#    on NativeGLActivity, the Fix 9 VmuFxDialog mechanism) holding
#    the whole link UI — status, Host, NSD join rows, manual-IP
#    join, local-link, VMU view switch, Unplug, Reset VMU (Unplug/
#    Reset below the scroll area, always reachable). The bottom
#    screen's VMU display is untouched while the menu is open. The
#    bottom "VMU Link" button keeps the vc28 toggle behavior
#    (reads "Back" while the menu is open, label resets on every
#    close path); no in-panel Back buttons anywhere. The bottom
#    panel remains only as the loudly-logged fallback. All link
#    actions moved into shared onLink* callbacks in
#    VmuPresentation, so both surfaces behave identically.
# 2. Keyboard: the IP field in the top-screen dialog is a normal
#    focusable EditText in the activity's window (digits+dot input
#    type, focusableInTouchMode, explicit showSoftInput on tap /
#    focus; window SOFT_INPUT_ADJUST_RESIZE; no NOT_FOCUSABLE /
#    ALT_FOCUSABLE_IM flags). The old bottom-panel field could
#    never raise the IME — Android does not target an IME at a
#    secondary-display Presentation window.
# 3. Link stability (vmu_link.cpp): the flap's root cause was
#    session-end handling, not the wire protocol. XD_LINK_DOWN was
#    not terminal in xdLinkEmuSlice: the frame after a socket death
#    detached the cable, the still-validated HELLO re-attached it
#    the next frame, the still-dead socket detached it again —
#    Connected/Lost oscillation at frame rate (reproduced in the
#    desktop harness with the pre-fix file: 1,491 state transitions
#    / 747 re-connects in 25 s after a peer kill; fixed file:
#    exactly 1 transition to DOWN, then stable). DOWN is now
#    terminal, a dead socket is checked before the HELLO-attach and
#    voids it, failSession() shuts the transport down (new
#    g_activeFd tracking + shutdown) so the peer sees a failure at
#    once instead of sitting "Connected" on a half-open socket,
#    and xdLinkStop() resets the whole protocol state. Wire
#    protocol, HELLO semantics and the credit rule are unchanged —
#    no stall can drop the cable; only a real socket death ends a
#    session. Harness soak with injected frame-pump jitter:
#    see logs/vmu3-fix15.log and vmu-link-spike/fix15/.
# 4. Parked vc28 item ("VMU Screen panel doesn't have a back
#    button"): REAL BUG FOUND. The VMU Image / VMU Link open
#    handlers hid the bottom fx fallback panel with a bare
#    setVisibility(GONE), leaving fxSettingsOpen set — the
#    "VMU Screen" button kept reading "Back" with nothing open and
#    the next tap opened instead of closing. Hides now go through
#    hideFxPanel() (visibility + toggle state together), and
#    toggleFxSettings closes the fallback panel directly when it
#    is the open route. All other close paths (dialog dismiss
#    listener, toggle, hardware Back) were verified consistent.
#
# NOT changed: package, the update checker incl. vc29's in-app
# download/install, the icon, cheats. Deliverable overwrites
# ~/workspace/your_files/XD-VMU3-candidate.apk (stable vc14 XD.apk
# untouched). Signing password comes from the XD_KS_PASS env var
# (never written to disk or into logs).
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
cp flycast/build/outputs/apk/debug/flycast-debug.apk ~/workspace/your_files/XD-VMU3-candidate.apk
echo "COPIED:"
ls -la ~/workspace/your_files/XD-VMU3-candidate.apk
sha256sum ~/workspace/your_files/XD-VMU3-candidate.apk
