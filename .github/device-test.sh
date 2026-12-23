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
adb logcat -G 16M
adb logcat > $out/logcat.txt &
failed=0
for t in plainFile hlsTransportStream hlsWithSeparateSound dash discontinuityWithAdvertisement webPageVideosAreFoundAndDownloaded adsAreBlocked videosAreFoundWithoutPlayingThem newWindowsOfOtherSitesStayAway commonFormatsPlay longVideoKeepsPlaying oldDownloadIsRepaired; do
  timeout 120 adb wait-for-device
  timeout 420 adb shell am instrument -w -r -e class "$app.DeviceTest#$t" "$app.test/androidx.test.runner.AndroidJUnitRunner" > "$out/$t.txt" 2>&1
  if ! grep -q '^OK (1 test)' "$out/$t.txt"; then echo "FAILED $t"; tail -40 "$out/$t.txt"; failed=1
  elif grep -q 'INSTRUMENTATION_STATUS_CODE: -[34]' "$out/$t.txt"; then echo "SKIPPED $t"; failed=1
  else echo "PASSED $t"; fi
done
for n in $(adb shell run-as $app ls files | tr -d '\r' | grep '\.png$'); do adb exec-out run-as $app cat "files/$n" > "$out/$n"; done
# How the long film was stored: order of the samples in the file, and their times.
f=$(adb shell ls -S /sdcard/Movies/MyVideo | tr -d '\r' | head -1)
adb pull "/sdcard/Movies/MyVideo/$f" long.mp4 && python3 .github/mp4-layout.py long.mp4 | tee $out/layout.txt
adb get-state || echo "the emulator itself is gone"
exit $failed
