#!/usr/bin/env python3
"""M0.4 spike: what "other_streams: keep" can honour when muxing into mp4 and mkv.

Usage: python3 -I spikes/subtitle_keep.py <workdir>
"""
import json
import os
import struct
import subprocess
import sys

WORK = os.path.abspath(sys.argv[1])
os.makedirs(WORK, exist_ok=True)
BASE = ["ffmpeg", "-nostdin", "-v", "error", "-y"]


def w(name):
    return os.path.join(WORK, name)


def ffmpeg(args):
    p = subprocess.run(BASE + args, capture_output=True, text=True)
    errors = [line for line in p.stderr.splitlines() if line.strip()]
    return p.returncode, errors


def must(args):
    code, errors = ffmpeg(args)
    if code:
        raise RuntimeError("\n".join(errors))


def probe(path):
    out = subprocess.run(["ffprobe", "-v", "error", "-show_streams", "-show_chapters", "-show_format", "-of", "json",
                          path], capture_output=True, text=True, check=True).stdout
    return json.loads(out)


def write_pgs(path):
    """A minimal Blu-ray PGS (.sup) file: ffmpeg can read this format but cannot create it."""
    def segment(pts, kind, body):
        return b"PG" + struct.pack(">IIBH", int(pts * 90000), 0, kind, len(body)) + body

    width, height = 64, 16
    rle = (b"\x01" * width + b"\x00\x00") * height
    out = b""
    for i, start in enumerate((0.5, 2.5)):
        show = struct.pack(">HHBHBBBB", 320, 180, 0x10, i * 2, 0x80, 0, 0, 1) + struct.pack(">HBBHH", 0, 0, 0, 100, 140)
        window = struct.pack(">BBHHHH", 1, 0, 100, 140, width, height)
        palette = struct.pack(">BB", 0, 0) + struct.pack(">BBBBB", 1, 235, 128, 128, 255)
        obj = struct.pack(">HBB", 0, 0, 0xC0) + (len(rle) + 4).to_bytes(3, "big") + struct.pack(">HH", width, height) + rle
        out += segment(start, 0x16, show) + segment(start, 0x17, window) + segment(start, 0x14, palette)
        out += segment(start, 0x15, obj) + segment(start, 0x80, b"")
        clear = struct.pack(">HHBHBBBB", 320, 180, 0x10, i * 2 + 1, 0x00, 0, 0, 0)
        out += segment(start + 1, 0x16, clear) + segment(start + 1, 0x17, window) + segment(start + 1, 0x80, b"")
    with open(path, "wb") as fh:
        fh.write(out)


def main():
    with open(w("t.srt"), "w") as fh:
        fh.write("1\n00:00:00,500 --> 00:00:01,500\n<i>hello</i>\n\n2\n00:00:02,500 --> 00:00:03,500\nworld\n")
    with open(w("meta.txt"), "w") as fh:
        fh.write(";FFMETADATA1\ntitle=My Title\nCUSTOMTAG=custom value\n"
                 "[CHAPTER]\nTIMEBASE=1/1000\nSTART=0\nEND=2000\ntitle=One\n"
                 "[CHAPTER]\nTIMEBASE=1/1000\nSTART=2000\nEND=4000\ntitle=Two\n")
    write_pgs(w("t.sup"))
    with open(w("font.ttf"), "wb") as fh:
        fh.write(os.urandom(2048))
    must(["-f", "lavfi", "-i", "testsrc2=size=320x180:rate=30:duration=4", "-f", "lavfi", "-i", "sine=duration=4",
          "-c:v", "libx264", "-c:a", "aac", w("av.mp4")])
    must(["-f", "lavfi", "-i", "color=red:size=64x64:duration=1", "-frames:v", "1", w("cover.png")])

    def with_sub(name, sub_input, codec):
        must(["-i", w("av.mp4"), "-i", w(sub_input), "-map", "0", "-map", "1", "-c", "copy", "-c:s", codec,
              "-metadata:s:s:0", "language=deu", "-metadata:s:s:0", "title=Signs", "-disposition:s:0", "forced", w(name)])

    sources = {}
    for label, name, sub, codec in (("subrip", "srt.mkv", "t.srt", "srt"), ("ass", "ass.mkv", "t.srt", "ass"),
                                    ("webvtt", "vtt.mkv", "t.srt", "webvtt"), ("mov_text", "movtext.mp4", "t.srt", "mov_text"),
                                    ("PGS bitmap", "pgs.mkv", "t.sup", "copy"), ("VobSub bitmap", "vob.mkv", "t.sup", "dvdsub"),
                                    ("DVB bitmap", "dvb.mkv", "t.sup", "dvbsub")):
        try:
            with_sub(name, sub, codec)
            sources[label] = name
        except RuntimeError as e:
            print(f"could not build {label}: {e}")
    must(["-i", w("av.mp4"), "-map", "0", "-c", "copy", "-attach", w("font.ttf"), "-metadata:s:t:0",
          "mimetype=application/x-truetype-font", w("font.mkv")])
    sources["font attachment"] = "font.mkv"
    for ext in ("mp4", "mkv"):
        must(["-i", w("av.mp4"), "-i", w("meta.txt"), "-map", "0", "-map_metadata", "1", "-map_chapters", "1",
              "-c", "copy"] + (["-movflags", "+use_metadata_tags"] if ext == "mp4" else []) + [w("chap." + ext)])
        sources[f"chapters+tags ({ext} source)"] = "chap." + ext
    must(["-i", w("av.mp4"), "-i", w("cover.png"), "-map", "0", "-map", "1", "-c", "copy", "-disposition:v:1",
          "attached_pic", w("cover.mp4")])
    sources["cover art (mp4 source)"] = "cover.mp4"
    must(["-i", w("av.mp4"), "-map", "0", "-c", "copy", "-attach", w("cover.png"), "-metadata:s:t:0",
          "mimetype=image/png", "-metadata:s:t:0", "filename=cover.png", w("cover.mkv")])
    sources["cover art (mkv source)"] = "cover.mkv"
    must(["-i", w("av.mp4"), "-map", "0", "-c", "copy", "-timecode", "01:00:00:00", w("tmcd.mp4")])
    sources["timecode data track"] = "tmcd.mp4"

    def describe(info):
        streams = []
        for s in info["streams"][2:]:
            extra = "".join(f" {k}={v}" for k, v in s.get("tags", {}).items() if k in ("language", "title", "filename"))
            flags = ",".join(k for k, v in s["disposition"].items() if v and k != "default")
            streams.append(f"{s['codec_type']}/{s.get('codec_name', '?')}{extra}{' [' + flags + ']' if flags else ''}")
        tags = {k for k in info["format"].get("tags", {}) if k.lower() in ("title", "customtag")}
        return f"{streams or '-'} chapters={len(info['chapters'])} tags={sorted(tags) or '-'}"

    for label, name in sources.items():
        info = probe(w(name))
        print(f"\n## {label}\n  source: {describe(info)}")
        for ext in ("mp4", "mkv"):
            args = ["-i", w(name), "-map", "0", "-map_metadata", "0", "-map_chapters", "0", "-c", "copy"]
            subs = [s for s in info["streams"] if s["codec_type"] == "subtitle"]
            if ext == "mp4":
                if subs and subs[0]["codec_name"] in ("subrip", "ass", "webvtt", "mov_text"):
                    args += ["-c:s", "mov_text"]
                args += ["-movflags", "+use_metadata_tags"]
            elif subs and subs[0]["codec_name"] == "mov_text":
                args += ["-c:s", "srt"]
            code, errors = ffmpeg(args + [w(f"o_{name}.{ext}")])
            if code:
                print(f"  -> {ext}: FAILS: {errors[0] if errors else code}")
            else:
                print(f"  -> {ext}: {describe(probe(w(f'o_{name}.{ext}')))}" + (f"  warnings: {errors[:2]}" if errors else ""))


if __name__ == "__main__":
    main()
