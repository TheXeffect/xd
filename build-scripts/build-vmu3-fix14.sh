#!/bin/bash
# XD VMU-3 candidate FIX 14 build (vc29, on top of vc28).
# Xue's complaint after the first end-to-end update test
# (2026-12-25 ~16:12 CST): vc28's update prompt fired on the
# 1.0 release he published, but tapping Download sent him to the
# GitHub website — "I don't like it that it sends it to the
# website. Why didn't it just install it within the app?"
# Fix 14 changes ONLY the update-download behavior in
# UpdateChecker.java: Download now downloads the release APK
# inside the app (background thread, "Downloading update…"
# progress dialog) and hands the finished file to the system
# installer via the app FileProvider (cache/updates/, new
# cache-path in provider_paths.xml; REQUEST_INSTALL_PACKAGES
# added to the manifest). The browser opens only as the failure
# fallback. Comparison/dismissal logic, panels, link, cheats
# and icon are exactly as vc28. Same tree/procedure as
# build-vmu3-fix13.sh. Deliverable is copied to
# ~/workspace/your_files/XD-VMU3-candidate.apk (XD.apk
# untouched). Signing password comes from the XD_KS_PASS env
# var (never written to disk or into logs).
#
# MEMORY GATE: other Gradle builds (WatermelonU merge, SmartTube)
# are running concurrently. Do NOT OOM-fight them: wait until
# MemAvailable >= 1.5 GB for 3 consecutive 30 s checks, then build
# with --max-workers=1 and --no-daemon. Never kill or disturb other
# builds or daemons.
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
