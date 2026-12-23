#!/bin/bash
set -o pipefail
./gradlew ':core:data:testDebugUnitTest' '--tests' 'com.stash.core.data.weblink.*' ':data:download:testDebugUnitTest' '--tests' 'com.stash.data.download.files.Send*' --continue --no-daemon --console=plain 2>&1 | tee gradle.log | grep -vE "^w: |This declaration needs opt-in"
