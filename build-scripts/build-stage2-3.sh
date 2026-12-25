#!/bin/bash
# XD Stage 2+3 build. Signing password comes from the XD_KS_PASS env var
# (never written to disk or into logs).
source ~/workspace/android-toolchain/gradle-env.sh
export JAVA_HOME=~/workspace/android-toolchain/jdk21
export PATH="$JAVA_HOME/bin:$PATH"
# Flycast-specific truststore (egress proxy CA rotates; shared .gradle-home one is stale)
export JAVA_TOOL_OPTIONS="-Djava.net.preferIPv4Stack=true -Djavax.net.ssl.trustStore=/home/hatch/workspace/flycast-inspect/truststore.p12 -Djavax.net.ssl.trustStorePassword=changeit -Djavax.net.ssl.trustStoreType=PKCS12"
# Kill stale Gradle daemons (Stage 1 hit a cache lock held by one)
pkill -f 'GradleDaemon' 2>/dev/null
sleep 2
cd ~/workspace/flycast-inspect/flycast/shell/android-studio || exit 1
./gradlew assembleDebug --max-workers=1
echo "GRADLE_EXIT=$?"
ls -la flycast/build/outputs/apk/debug/ 2>/dev/null
