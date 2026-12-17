#!/usr/bin/env bash
set -euo pipefail

API="${1:?Android SDK version required}"
case "$API" in 35|37.0) ;; *) exit 2 ;; esac
export ANDROID_AVD_HOME="$HOME/.android/avd"
export PATH="$ANDROID_HOME/cmdline-tools/latest/bin:$ANDROID_HOME/platform-tools:$ANDROID_HOME/emulator:$PATH"
mkdir -p "$ANDROID_AVD_HOME" .validation
(yes | sdkmanager --licenses >/dev/null) || true
for attempt in 1 2 3; do
  if sdkmanager --install "platforms;android-37.0" "build-tools;37.0.0" platform-tools emulator "system-images;android-$API;google_apis;x86_64" >/dev/null; then
    break
  fi
  if [ "$attempt" = 3 ]; then exit 1; fi
  sleep 5
done
echo no | avdmanager create avd --name casting-phone --package "system-images;android-$API;google_apis;x86_64"
# The generic phone profile avoids the Pixel profile's broken Linux virtual-display buffers.
printf 'hw.cpu.ncore=4\nhw.ramSize=3072M\nhw.heapSize=512M\n' >> "$ANDROID_AVD_HOME/casting-phone.avd/config.ini"
echo 'disk.dataPartition.size=6G' >> "$ANDROID_AVD_HOME/casting-phone.avd/config.ini"
adb start-server
# Pass upstream resolvers explicitly: the Linux loopback DNS stub is not reachable
# through the emulator's DNS aliases on every hosted runner.
resolver_files=()
for resolver_file in /run/systemd/resolve/resolv.conf /etc/resolv.conf; do
  if [ -r "$resolver_file" ]; then resolver_files+=("$resolver_file"); fi
done
dns_servers="$(awk '$1 == "nameserver" && $2 !~ /^127\./ && $2 != "::1" && !seen[$2]++ && count++ < 4 {
  printf "%s%s", separator, $2; separator=","
}' "${resolver_files[@]}")"
dns_servers="${dns_servers:-8.8.8.8,8.8.4.4}"
echo "Emulator DNS servers: $dns_servers"
emulator_options=(-memory 3072 -cores 4 -dns-server "$dns_servers")
emulator_features=-HardwareDecoder
if [ "$API" = 37.0 ]; then
  # Linux host DMA readback conflicts with API 37's mapper.ranchu, aborting SurfaceFlinger.
  emulator_features+=,-GLDirectMem
  # gfxstream initializes its own feature controls from the environment, not the CLI override.
  export ANDROID_EMULATOR_FEATURES="$emulator_features"
fi
emulator -avd casting-phone -port 5554 -no-window -gpu swangle -feature "$emulator_features" \
  "${emulator_options[@]}" \
  -no-audio -no-snapshot -no-boot-anim -camera-back none -no-metrics \
  > .validation/emulator.log 2>&1 &
emulator_pid=$!
cleanup() {
  timeout 20s adb -s emulator-5554 logcat -d > .validation/device-logcat.txt 2>&1 || true
  timeout 20s adb -s emulator-5554 pull /sdcard/Android/data/com.aliflix.app/files/ .validation/ui-screenshots >/dev/null 2>&1 || true
  kill "$emulator_pid" 2>/dev/null || true
}
trap cleanup EXIT

# Android 17 can report boot completion before its input/package services are ready.
ready=false
for attempt in $(seq 1 180); do
  if ! kill -0 "$emulator_pid" 2>/dev/null; then cat .validation/emulator.log; exit 1; fi
  if [ "$(timeout 10s adb -s emulator-5554 shell getprop sys.boot_completed 2>/dev/null | tr -d '\r')" = 1 ] &&
     timeout 10s adb -s emulator-5554 shell input keyevent 82 >/dev/null 2>&1 &&
     timeout 10s adb -s emulator-5554 shell pm path android >/dev/null 2>&1 &&
     timeout 10s adb -s emulator-5554 shell sm list-volumes all >/dev/null 2>&1; then
    ready=true; break
  fi
  sleep 5
done
if [ "$ready" != true ]; then cat .validation/emulator.log; exit 1; fi
# Boot completion precedes the launcher's first layout on a fresh image. Let its
# initial HOME launch settle before the app's decoder/Compose work starts.
timeout 30s adb -s emulator-5554 shell am start -W -a android.intent.action.MAIN -c android.intent.category.HOME
sleep 5
for setting in window_animation_scale transition_animation_scale animator_duration_scale; do
  adb -s emulator-5554 shell settings put global "$setting" 0
done

ensure_network() {
  for network_attempt in $(seq 1 30); do
    timeout 10s adb -s emulator-5554 shell dumpsys connectivity > .validation/network-state.txt || true
    if grep -Eq 'NetworkAgentInfo.*Capabilities:.*[&[:space:]]VALIDATED([&[:space:]]|])' .validation/network-state.txt; then return 0; fi
    sleep 2
  done
  echo 'Emulator has no validated Internet connection; refusing to run online-gated UI fixtures.'
  cat .validation/network-state.txt
  return 1
}
ensure_network
echo "Android phone API $API ready; running decoded-frame and notification regressions."
classes=com.aliflix.app.player.NativeBackgroundPlaybackTest,com.aliflix.app.player.WebStreamHandoffTest,com.aliflix.app.player.NativeSkipControlsTest,com.aliflix.app.DetailsStabilityTest,com.aliflix.app.data.ExactProgressTest,com.aliflix.app.player.CastSubtitleTracksTest,com.aliflix.app.player.NativeSubtitleRenderingTest,com.aliflix.app.ui.PhonePlayerPolishTest,com.aliflix.app.ui.DiscoverCatalogueUiTest
classes="$classes,com.aliflix.app.ui.MobilePolishUiTest,com.aliflix.app.downloads.DownloadBatchUiTest"
classes="$classes,com.aliflix.app.player.PlayerHeaderVisualTest"
classes="$classes,com.aliflix.app.player.MobileRefinementUiTest"
classes="$classes,com.aliflix.app.player.PlayerPremiumControlsTest"
classes="$classes,com.aliflix.app.player.SharedSceneDeviceTest"
classes="$classes,com.aliflix.app.player.BufferedDialogueDeviceTest"
classes="$classes,com.aliflix.app.player.NativeAudioSelectionDeviceTest,com.aliflix.app.ui.Mobile168UiTest,com.aliflix.app.talk.TalkVoiceUiTest,com.aliflix.app.player.PlayerMoreMenuTest,com.aliflix.app.player.NativeUpNextDeviceTest"
classes="$classes,com.aliflix.app.ui.UnifiedAskUiTest"
classes="$classes,com.aliflix.app.talk.TalkTitleCardsDeviceTest"
classes="$classes,com.aliflix.app.talk.TalkAppNavigationDeviceTest"
classes="$classes,com.aliflix.app.talk.TalkWireReplayDeviceTest"
classes="$classes,com.aliflix.app.ui.LibraryMetadataDeviceTest"
classes="$classes,com.aliflix.app.account.MobileSyncLifetimeTest"
classes="${ALIFLIX_TEST_CLASSES:-$classes}"
# Use a deterministic modern phone viewport for full and focused suites alike.
# The generic AVD's inherited tiny viewport clips nested-sheet/player fixtures.
adb -s emulator-5554 shell wm size 480x960
adb -s emulator-5554 shell wm density 160
# Use the same installation/instrumentation path validated on the physical
# phone and API 35 locally. Keep test files available for the exit-trap capture;
# Gradle's connected-test cleanup uninstalls the app before they can be pulled.
  ./gradlew :app:assembleMobileDebug :app:assembleMobileDebugAndroidTest --no-daemon --console=plain
  ensure_network
  adb -s emulator-5554 install -r app/build/outputs/apk/mobile/debug/app-mobile-debug.apk
  adb -s emulator-5554 install -r app/build/outputs/apk/androidTest/mobile/debug/app-mobile-debug-androidTest.apk
  # Fresh AVDs otherwise cover the player's first taps with Android's tutorial.
  adb -s emulator-5554 shell settings put secure immersive_mode_confirmations confirmed
  adb -s emulator-5554 shell am instrument -w -r -e class "$classes" \
    com.aliflix.app.test/androidx.test.runner.AndroidJUnitRunner | tee .validation/instrumentation.txt
  # am instrument can exit zero even when assertions fail. Require a completed successful test run.
  tr -d '\r' < .validation/instrumentation.txt | grep -Eq '^OK \([1-9][0-9]* tests?\)$'

# The exit trap retains rendered screens and failure diagnostics on either result.
