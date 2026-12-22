#!/usr/bin/env bash
# Build the Sunmi Print Server APK.
# Requires JDK 17-24 (Gradle 8.14 does not run on JDK 25) and the Android SDK.
set -euo pipefail
cd "$(dirname "$0")"

if [ -z "${JAVA_HOME:-}" ]; then
    for candidate in /tmp/opencode/jdk/jdk-17* /usr/lib/jvm/java-17* /usr/lib/jvm/java-21*; do
        if [ -x "$candidate/bin/javac" ]; then
            export JAVA_HOME="$candidate"
            break
        fi
    done
fi

if [ -z "${JAVA_HOME:-}" ] || [ ! -x "$JAVA_HOME/bin/javac" ]; then
    echo "Set JAVA_HOME to a JDK 17-24 installation." >&2
    exit 1
fi

export ANDROID_HOME="${ANDROID_HOME:-${ANDROID_SDK_ROOT:-$HOME/Android/Sdk}}"
export ANDROID_SDK_ROOT="$ANDROID_HOME"
export PATH="$JAVA_HOME/bin:$PATH"

./gradlew --no-daemon "${@:-assembleRelease}"
