#!/bin/sh
# Runs every device test on its own and keeps the device log and screenshots in device-out/.
app=com.jimmy.myvideo
out=device-out
mkdir -p $out
adb install -r app/build/outputs/apk/debug/app-debug.apk || exit 1
adb install -r -t app/build/outputs/apk/androidTest/debug/app-debug-androidTest.apk || exit 1
# A fresh system still restarts things; the connection drops for a moment then.
sleep 20
adb wait-for-device
# The system's one-time hint about full screen would lie over the first video.
adb shell settings put secure immersive_mode_confirmations confirmed
adb logcat -G 16M
adb logcat > $out/logcat.txt &
failed=0
gms="Killing [0-9]*:$app/.*depends on provider com.google.android.gms/"
run() {
  timeout 420 adb shell am instrument -w -r -e class "$app.DeviceTest#$1" "$app.test/androidx.test.runner.AndroidJUnitRunner" > "$out/$1.txt" 2>&1
}
# These first, in this order; tests that are not named here follow by themselves.
tests="plainFile hlsTransportStream hlsWithSeparateSound dash discontinuityWithAdvertisement longVideoKeepsPlaying oldDownloadIsRepaired webPageVideosAreFoundAndDownloaded adsAreBlocked videosAreFoundWithoutPlayingThem newWindowsOfOtherSitesStayAway commonFormatsPlay timelineSettings controlsHide tapsNearTimelineDoNotPause pastDownloadsAreKept unplayableFileIsNotKept onlyDeletedVideosAreGone logIsShownWithoutNames cancellingAConversionKeepsTheVideo swipesWorkWhileZoomed muteStaysForTheNextVideo"
for t in $(sed -n 's/.*@Test fun \([A-Za-z0-9_]*\)(.*/\1/p' app/src/androidTest/java/com/jimmy/myvideo/DeviceTest.kt); do
  case " $tests " in *" $t "*) ;; *) tests="$tests $t" ;; esac
done
tests="probeFit missingPieceIsTakenFromAnotherQuality hlsTransportStream discontinuityWithAdvertisement hlsWithSeparateSound commonFormatsPlay oldDownloadIsRepaired"
for t in $tests; do
  timeout 60 adb wait-for-device || { echo "FAILED $t: no emulator"; failed=1; continue; }
  before=$(grep -c "$gms" $out/logcat.txt)
  run "$t"
  # Android ends every app that uses a provider of Play services when those crash, which
  # they do on emulators. Only for that reason, stated in the device log, a test runs again.
  if grep -q 'Process crashed' "$out/$t.txt" && sleep 2 && [ "$(grep -c "$gms" $out/logcat.txt)" -gt "$before" ]; then
    echo "AGAIN $t: Play services on the emulator crashed"
    mv "$out/$t.txt" "$out/$t.first.txt"
    run "$t"
  fi
  if ! grep -q '^OK (1 test)' "$out/$t.txt"; then echo "FAILED $t"; tail -40 "$out/$t.txt"; failed=1
  elif grep -q 'INSTRUMENTATION_STATUS_CODE: -[34]' "$out/$t.txt"; then echo "SKIPPED $t"; failed=1
  else echo "PASSED $t"; fi
done
for n in $(adb shell run-as $app ls files | tr -d '\r' | grep '\.png$'); do adb exec-out run-as $app cat "files/$n" > "$out/$n"; done
# How the long film was stored: order of the samples in the file, and their times.
f=$(adb shell ls -S /sdcard/Movies/MyVideo | tr -d '\r' | head -1)
adb pull "/sdcard/Movies/MyVideo/$f" long.mp4 && python3 .github/mp4-layout.py long.mp4 | tee $out/layout.txt
python3 .github/release-test.py || failed=1
adb get-state || echo "the emulator itself is gone"
exit $failed
