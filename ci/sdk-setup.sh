#!/usr/bin/env bash
set -euo pipefail
source /ci/java-network.sh
sdkmanager="$ANDROID_HOME/cmdline-tools/latest/bin/sdkmanager"
# yes may receive SIGPIPE when sdkmanager closes stdin; check sdkmanager's result.
set +o pipefail
yes | "$sdkmanager" --licenses >/dev/null
licenses_result="${PIPESTATUS[1]}"
set -o pipefail
test "$licenses_result" -eq 0
"$sdkmanager" 'platforms;android-36' 'build-tools;36.0.0' 'platform-tools'
if [[ "${1:-}" == emulator ]]; then
    "$sdkmanager" emulator 'system-images;android-36;google_apis_playstore;x86_64'
fi
