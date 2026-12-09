#!/usr/bin/env bash
# A 12 s clip with people close up, made from three of the downloaded Commons photos (slow pan/zoom),
# so the video part of the demo has people large enough to recognise.  $1 = media dir, $2 = output file
set -e
D="$1"; OUT="$2"
ARGS=(); i=0; FC=""
for f in 02_camper_van_wm.jpg 06_senior_laptop_wm.jpg 03_classic_car_wm.jpg; do
  ARGS+=(-loop 1 -t 4 -i "$D/$f")
  FC+="[$i:v]scale=1600:-2,crop=1280:720:'(in_w-1280)*t/4':'(in_h-720)/2',setsar=1,fps=30[v$i];"
  i=$((i+1))
done
FC+="[v0][v1][v2]concat=n=3:v=1,format=yuv420p[out]"
case "$OUT" in
  *.webm) CODEC=(-c:v libvpx-vp9 -b:v 2M -deadline realtime -cpu-used 8);;
  *)      CODEC=(-c:v libx264 -preset veryfast -crf 24 -profile:v baseline);;
esac
ffmpeg -y -loglevel error "${ARGS[@]}" -filter_complex "$FC" -map "[out]" "${CODEC[@]}" "$OUT"
echo "made $OUT"
