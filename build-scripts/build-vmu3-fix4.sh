#!/bin/bash
# XD VMU-3 candidate FIX 4 build (play-mode orientation identity +
# render change-gate + D-pad focus/HAT fixes + import host reference).
# Same tree/procedure as build-vmu3-fix3.sh; changes vs vc18 are in
# VmuPresentation.java / NativeGLActivity.java / vmu_emu_jni.cpp
# (comment only) + versionCode 19.
# Deliverable is copied to ~/workspace/your_files/XD-VMU3-candidate.apk
# (XD.apk untouched). Signing password comes from the XD_KS_PASS env var
# (never written to disk or into logs); extracted at runtime from the
# existing Dolphin build script, only its length is echoed.
#
# MEMORY GATE: an XW/XC Dolphin Gradle build may be parked at its own
# >= 3 GB gate in ~/workspace/dolphin-split. Do NOT OOM-fight it: wait
# here until MemAvailable >= 350 MB (the warm Flycast daemon is already
# resident; this incremental build needs little extra), then build
# with --max-workers=1 exactly like Fix 1/3 did.
i=0
while true; do
  i=$((i+1))
  AVAIL=$(awk '/MemAvailable/ {print $2}' /proc/meminfo)
  echo "mem gate $i: MemAvailable=${AVAIL}kB"
  if [ "$AVAIL" -ge 350000 ]; then break; fi
  if [ "$i" -ge 40 ]; then echo "MEM GATE TIMEOUT after 40 checks"; exit 1; fi
  sleep 30
done

source ~/workspace/android-toolchain/gradle-env.sh
export JAVA_HOME=~/workspace/android-toolchain/jdk21
export PATH="$JAVA_HOME/bin:$PATH"
# Flycast-specific truststore (egress proxy CA rotates; shared .gradle-home one is stale)
export JAVA_TOOL_OPTIONS="-Djava.net.preferIPv4Stack=true -Djavax.net.ssl.trustStore=/home/hatch/workspace/flycast-inspect/truststore.p12 -Djavax.net.ssl.trustStorePassword=changeit -Djavax.net.ssl.trustStoreType=PKCS12"
export XD_KS_PASS="$(grep -oE 'ks-pass pass:[^ \\]+' ~/workspace/dolphin-split/stage9-7-build.sh | head -1 | sed 's/.*pass://')"
echo "XD_KS_PASS length: ${#XD_KS_PASS}"
# NOTE: do NOT pkill GradleDaemon (other trees may have daemons; the
# Dolphin hotfix script is parked at its memory gate, not building).
cd ~/workspace/flycast-inspect/flycast-vmu3/shell/android-studio || exit 1
./gradlew assembleDebug --max-workers=1
echo "GRADLE_EXIT=$?"
ls -la flycast/build/outputs/apk/debug/ 2>/dev/null
cp flycast/build/outputs/apk/debug/flycast-debug.apk ~/workspace/your_files/XD-VMU3-candidate.apk
echo "COPIED:"
ls -la ~/workspace/your_files/XD-VMU3-candidate.apk
sha256sum ~/workspace/your_files/XD-VMU3-candidate.apk
