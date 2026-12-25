#!/bin/bash
# XD VMU-3 candidate build (Play VMU mode: libevmu integration).
# Built in the SEPARATE copy ~/workspace/flycast-inspect/flycast-vmu3/ so the
# Stage 8 build in flycast/ is never disturbed. versionCode 15; deliverable is
# copied to ~/workspace/your_files/XD-VMU3-candidate.apk (XD.apk is Stage 8's).
# Same procedure/signing as Stage 7/8. Signing password comes from the
# XD_KS_PASS env var (never written to disk or into logs); it is extracted at
# runtime from the existing Dolphin build script that already carries it for
# apksigner, and only its length is echoed.
source ~/workspace/android-toolchain/gradle-env.sh
export JAVA_HOME=~/workspace/android-toolchain/jdk21
export PATH="$JAVA_HOME/bin:$PATH"
# Flycast-specific truststore (egress proxy CA rotates; shared .gradle-home one is stale)
export JAVA_TOOL_OPTIONS="-Djava.net.preferIPv4Stack=true -Djavax.net.ssl.trustStore=/home/hatch/workspace/flycast-inspect/truststore.p12 -Djavax.net.ssl.trustStorePassword=changeit -Djavax.net.ssl.trustStoreType=PKCS12"
export XD_KS_PASS="$(grep -oE 'ks-pass pass:[^ \\]+' ~/workspace/dolphin-split/stage9-7-build.sh | head -1 | sed 's/.*pass://')"
echo "XD_KS_PASS length: ${#XD_KS_PASS}"
# NOTE: do NOT pkill GradleDaemon here (Stage 8 may still have a daemon for
# the flycast/ tree). The shared ~/.gradle-home (pre-staged wrapper dist +
# dependency cache from Stage 1) is used; Gradle locks its caches per project.
cd ~/workspace/flycast-inspect/flycast-vmu3/shell/android-studio || exit 1
./gradlew assembleDebug --max-workers=1
echo "GRADLE_EXIT=$?"
ls -la flycast/build/outputs/apk/debug/ 2>/dev/null
