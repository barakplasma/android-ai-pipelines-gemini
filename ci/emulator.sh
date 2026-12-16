#!/usr/bin/env bash
set -euo pipefail
mkdir -p /out
emulator_pid=""
finish() {
    local result="$?"
    trap - EXIT
    timeout 20 adb logcat -d > /out/logcat.txt 2>&1 || true
    timeout 10 adb exec-out screencap -p > /out/screen.png 2>/dev/null || true
    if [[ -n "$emulator_pid" ]]; then
        timeout 10 adb emu kill >/dev/null 2>&1 || true
        kill "$emulator_pid" 2>/dev/null || true
        for attempt in 1 2 3 4 5; do
            if ! kill -0 "$emulator_pid" 2>/dev/null; then break; fi
            sleep 1
        done
        kill -KILL "$emulator_pid" 2>/dev/null || true
        wait "$emulator_pid" 2>/dev/null || true
    fi
    printf '%s\n' "$result" > /out/emulator-exit-code
    if [[ "$result" != 0 ]]; then tail -100 /out/emulator.log 2>/dev/null || true; fi
    exit "$result"
}
trap finish EXIT
source /ci/java-network.sh
# The preflight already checked KVM before downloading the Android image.
if [[ ! -c /dev/kvm && -d /sys/module/kvm ]]; then mknod /dev/kvm c 10 232; fi
emulator -accel-check
acceleration=on
boot_timeout=300
printf 'Starting local Android 16 emulator: acceleration=%s, boot timeout=%ss\n' "$acceleration" "$boot_timeout"
printf 'no\n' | avdmanager create avd --force --name ci-api36 --package 'system-images;android-36;google_apis_playstore;x86_64'
cat >> /root/.android/avd/ci-api36.avd/config.ini <<'CONFIG'
hw.lcd.width=480
hw.lcd.height=800
hw.lcd.density=160
CONFIG
emulator -avd ci-api36 -accel "$acceleration" -no-window -gpu swiftshader_indirect \
    -no-snapshot -noaudio -no-boot-anim -no-metrics -memory 2048 -cores 2 \
    -feature -Vulkan > /out/emulator.log 2>&1 &
emulator_pid="$!"
adb start-server
deadline="$((SECONDS + boot_timeout))"
until [[ "$(timeout 5 adb shell getprop sys.boot_completed 2>/dev/null | tr -d '\r')" == 1 ]]; do
    if ! kill -0 "$emulator_pid" 2>/dev/null; then echo 'Emulator exited before boot'; exit 1; fi
    if (( SECONDS >= deadline )); then echo 'Android 16 boot timed out'; exit 1; fi
    sleep 2
done
echo 'Android 16 booted; disabling animations and running the same instrumentation APKs'
adb shell settings put global window_animation_scale 0
adb shell settings put global transition_animation_scale 0
adb shell settings put global animator_duration_scale 0
adb shell input keyevent 82
timeout 600 bash ci/instrumentation.sh /out /out/instrumentation.txt
