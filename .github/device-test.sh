#!/bin/bash
# Runs the instrumented tests; keeps the Gradle output and the device's error log for the report step.
set -o pipefail
adb logcat -c || true
./gradlew connectedDebugAndroidTest --no-daemon 2>&1 | tee gradle.log
status=$?
adb logcat -d '*:E' > logcat.txt 2>/dev/null || true
exit $status
