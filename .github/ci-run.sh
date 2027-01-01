#!/bin/bash
set -o pipefail
./gradlew ':core:media:testDebugUnitTest' '--tests' '*CarLyricsPlayerTest' --continue --no-daemon --console=plain 2>&1 | tee gradle.log | grep -vE "^w: |This declaration needs opt-in"
