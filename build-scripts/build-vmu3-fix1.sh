#!/bin/bash
# XD VMU-3 candidate FIX 1 build (Play VMU picker: recursive scan).
# Same tree/procedure as build-vmu3.sh; only change vs vc15 is the
# vmuImageCandidates() scan fix + versionCode 16. Deliverable is copied
# to ~/workspace/your_files/XD-VMU3-candidate.apk (XD.apk untouched).
# Signing password comes from the XD_KS_PASS env var (never written to
# disk or into logs); extracted at runtime from the existing Dolphin
# build script, only its length is echoed.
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
