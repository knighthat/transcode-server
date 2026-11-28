#!/usr/bin/env bash
# M0.4 follow-up: cover art, stream titles and tags into mp4/mkv. Usage: keep_metadata.sh <workdir>
# Run after subtitle_keep.py, in the same work directory.
set -uo pipefail
cd "$1"
F=(ffmpeg -nostdin -v error -y)
show() { ffprobe -v error -show_entries stream=index,codec_type,codec_name:stream_tags:stream_disposition=attached_pic,forced,default:format_tags -of compact "$1" | sed 's/^/    /'; }

echo "== A. cover into mp4, no use_metadata_tags"
"${F[@]}" -i cover.mp4 -map 0 -c copy -disposition:v:1 attached_pic A.mp4; show A.mp4
echo "== B. cover into mp4, with use_metadata_tags"
"${F[@]}" -i cover.mp4 -map 0 -c copy -disposition:v:1 attached_pic -movflags +use_metadata_tags B.mp4; show B.mp4
echo "== C. cover extracted, re-attached to mkv"
"${F[@]}" -i cover.mkv -map 0:v:1 -c copy -frames:v 1 -f image2 -update 1 c.png
"${F[@]}" -i av.mp4 -map 0 -c copy -attach c.png -metadata:s:t:0 mimetype=image/png -metadata:s:t:0 filename=cover.png C.mkv; show C.mkv
echo "== D. tags mkv -> mp4 without use_metadata_tags"
"${F[@]}" -i chap.mkv -map 0 -c copy -metadata comment=Hi -metadata artist=Me D.mp4; show D.mp4
echo "== E. stream titles into mp4 (title, handler_name)"
"${F[@]}" -i srt.mkv -map 0 -c copy -c:s mov_text -metadata:s:a:0 title=Commentary -metadata:s:a:0 language=fra \
  -metadata:s:s:0 handler_name=Signs E.mp4; show E.mp4
echo "== F. via Matroska aux: mov_text -> ass -> mov_text, tags, chapters, tmcd-free"
"${F[@]}" -i chap.mp4 -i movtext.mp4 -map 0:a -map 1:s -c copy -c:s ass -map_metadata 0 -map_chapters 0 -copyts -f matroska aux.mka
show aux.mka
"${F[@]}" -i aux.mka -map 0 -c copy -c:s mov_text -map_metadata 0 -map_chapters 0 -movflags +use_metadata_tags F.mp4; show F.mp4
ffprobe -v error -show_chapters -of compact F.mp4 | cut -c1-200
echo "== G. drop: what remains with -map_metadata -1"
for ext in mp4 mkv; do
  "${F[@]}" -i srt.mkv -map 0:v:0 -map 0:a -c copy -map_metadata -1 -map_metadata:s -1 -map_chapters -1 G.$ext; show G.$ext
done
