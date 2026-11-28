#!/usr/bin/env bash
# M0.1 follow-up: what survives split -> encode -> merge. Usage: vfr_metadata.sh <workdir>
set -euo pipefail
W=$1; mkdir -p "$W"; cd "$W"
F=(ffmpeg -nostdin -v error -y)
show() { ffprobe -v error -select_streams v:0 -show_entries \
  stream=pix_fmt,color_range,color_space,color_transfer,color_primaries,sample_aspect_ratio:stream_side_data=side_data_type,rotation \
  -of compact "$1"; }

"${F[@]}" -f lavfi -i testsrc2=size=320x180:rate=30:duration=4 \
  -vf setsar=4/3,setparams=color_primaries=bt2020:color_trc=smpte2084:colorspace=bt2020nc:range=tv \
  -c:v libx265 -pix_fmt yuv420p10le -g 60 -x265-params \
  'log-level=error:open-gop=0:keyint=60:min-keyint=60:scenecut=0:master-display=G(13250,34500)B(7500,3000)R(34000,16000)WP(15635,16450)L(10000000,1):max-cll=1000,400' hdr.mp4
"${F[@]}" -display_rotation 90 -i hdr.mp4 -c copy rot.mp4
echo "== source";  show rot.mp4
"${F[@]}" -i rot.mp4 -map 0:v:0 -c copy -f segment -segment_format nut -reset_timestamps 1 -segment_frames 60 'src%02d.nut'
echo "== nut segment"; show src00.nut
for i in 00 01; do
  "${F[@]}" -noautorotate -i src$i.nut -map 0:v:0 -c:v libx265 -preset fast -x265-params log-level=error \
    -fps_mode passthrough -enc_time_base:v demux enc$i.mp4
done
printf "ffconcat version 1.0\nfile enc00.mp4\nduration 2\nfile enc01.mp4\n" > l.ffconcat
for ext in mp4 mkv; do
  "${F[@]}" -display_rotation:v:0 90 -f concat -i l.ffconcat -c copy -tag:v hvc1 out.$ext
  echo "== merged $ext"; show out.$ext
  echo "   HDR frame side data:"; ffprobe -v error -select_streams v:0 -read_intervals '%+#1' \
    -show_entries frame_side_data=side_data_type -of csv=p=0 out.$ext | sort -u
done

echo "== edit-list pre-roll dropped with select=gte(n,K)"
"${F[@]}" -f lavfi -i testsrc2=size=320x180:rate=30:duration=8 -c:v libx264 -g 60 b.mp4
"${F[@]}" -ss 1.2 -i b.mp4 -c copy t.mp4
total=$(ffprobe -v error -select_streams v:0 -show_entries packet=flags -of csv=p=0 t.mp4 | wc -l)
drop=$(ffprobe -v error -select_streams v:0 -show_entries packet=flags -of csv=p=0 t.mp4 | grep -c D || true)
"${F[@]}" -i t.mp4 -map 0:v:0 -c copy -f segment -segment_format nut -reset_timestamps 1 -segment_time 100 'tr%02d.nut'
"${F[@]}" -i tr00.nut -vf "select='gte(n,$drop)',setpts=PTS-STARTPTS" -c:v libx265 -preset fast \
  -x265-params log-level=error -fps_mode passthrough -enc_time_base:v demux tr.mp4
"${F[@]}" -i tr.mp4 -c copy tr.mkv
echo "total=$total discard=$drop expected=$((total-drop)) got=$(ffprobe -v error -count_frames -select_streams v:0 \
  -show_entries stream=nb_read_frames -of csv=p=0 tr.mkv)"
