#!/bin/sh
# Ten minutes of 720p in 4 second pieces named like pictures, as many video sites serve them.
set -e
d=app/src/androidTest/assets/site/long
mkdir -p $d
ffmpeg -v error -y -f lavfi -i testsrc2=size=1280x720:rate=30 -f lavfi -i sine=440:sample_rate=48000 -t 600 \
  -c:v libx264 -preset veryfast -profile:v high -level 3.1 -bf 3 -b:v 1600k -minrate 1600k -maxrate 1600k -bufsize 3200k \
  -x264-params nal-hrd=cbr -g 120 -pix_fmt yuv420p -c:a aac -b:a 128k -ac 2 \
  -f hls -hls_time 4 -hls_playlist_type vod -hls_segment_filename "$d/video%d.ts" $d/video.m3u8
for f in $d/*.ts; do mv "$f" "${f%.ts}.jpeg"; done
sed -i 's/\.ts$/.jpeg/' $d/video.m3u8
du -sh $d
