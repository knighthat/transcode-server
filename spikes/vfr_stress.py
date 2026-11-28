#!/usr/bin/env python3
"""M0.1 follow-up: boundary DTS stress, odd start times, edit lists, encoded aux audio,
other source codecs. Uses NUT source segments and MP4 encoded segments.

Usage: python3 -I spikes/vfr_stress.py <workdir>
"""
import json
import os
import sys

sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)))
import vfr_drift as d  # noqa: E402

WORK = os.path.abspath(sys.argv[1])
os.makedirs(WORK, exist_ok=True)
d.WORK = WORK


def out(name):
    return os.path.join(WORK, name)


def packets(path):
    raw = d.run(["ffprobe", "-v", "error", "-select_streams", "v:0", "-show_entries",
                 "packet=pts_time,flags", "-of", "json", path]).stdout
    return json.loads(raw)["packets"]


def segmented(source, tag, audio, out_ext):
    """Same as the service pipeline: aux first (maybe re-encoded), clean split, encode, merge."""
    folder = out(tag)
    os.makedirs(folder, exist_ok=True)
    for f in os.listdir(folder):
        os.remove(os.path.join(folder, f))
    j = lambda n: os.path.join(folder, n)
    meta = json.loads(d.run(["ffprobe", "-v", "error", "-show_entries",
                             "format=start_time", "-of", "json", source]).stdout)
    start = float(meta["format"]["start_time"])
    d.run(d.BASE + ["-copyts", "-start_at_zero", "-i", source, "-map", "0:a?", "-c:a", audio, j("aux.mka")])
    src, _, _ = d.probe(source)
    frames = d.choose_splits(src, d.SEGMENT_SECONDS)
    d.run(d.BASE + ["-i", source, "-map", "0:v:0", "-c", "copy", "-f", "segment", "-segment_format", "nut",
                    "-reset_timestamps", "1"]
          + (["-segment_frames", ",".join(map(str, frames))] if frames else ["-segment_time", "1000000000"])
          + [j("src%05d.nut")])
    ordered = sorted(t for t, _ in src)
    # Nominal rate from the packets: avg_frame_rate is 0/0 for some inputs (MPEG-TS).
    fps = f"{round((len(ordered) - 1) / float(ordered[-1] - ordered[0]) * 1000)}/1000"
    bounds = [0] + frames + [len(src)]
    with open(j("list.ffconcat"), "w") as fh:
        fh.write("ffconcat version 1.0\n")
        for n in range(len(bounds) - 1):
            d.run(d.BASE + ["-i", j(f"src{n:05d}.nut"), "-map", "0:v:0", "-c:v", "libx265", "-preset", "fast",
                            "-crf", "28", "-x265-params", f"log-level=error:fps={fps}", "-fps_mode",
                            "passthrough", "-enc_time_base:v", "demux", j(f"enc{n:05d}.mp4")])
            fh.write(f"file 'enc{n:05d}.mp4'\n")
            if n + 2 < len(bounds):
                fh.write(f"duration {float(ordered[bounds[n + 1]] - ordered[bounds[n]]):.6f}\n")
    result = out(os.path.join(tag, f"out.{out_ext}"))
    p = d.run(d.BASE + ["-copyts", "-itsoffset", f"{float(ordered[0]) - start:.6f}", "-f", "concat", "-i",
                        j("list.ffconcat"), "-i", j("aux.mka"), "-map", "0:v:0", "-map", "1:a?", "-c", "copy",
                        "-tag:v", "hvc1", result])
    warnings = [line for line in p.stderr.splitlines() if line.strip()]
    stats = d.compare(source, result)
    return stats | {"segments": len(bounds) - 1, "warnings": warnings[:2]}


def case(label, source, audio="copy", out_ext="mp4"):
    try:
        r = segmented(source, label.replace(" ", "_"), audio, out_ext)
    except Exception as e:
        r = {"error": str(e).strip().splitlines()[-1]}
    print(label, json.dumps(r), flush=True)


jitter = "N*1500+400*mod(N*7,5)"
gop = "keyint=150:min-keyint=150:scenecut=0:bframes=3"
# One second gaps in the first two intervals of every GOP, 16 ms intervals just before it.
boundary = d.make_source("boundary", jitter + "+90000*floor((N+149)/150)+90000*floor((N+148)/150)", "mp4", gop)
boundary2 = d.make_source("boundary2", jitter + "+180000*floor((N+2)/150)", "mp4", gop)
base = d.make_source("base", jitter, "mp4")

ts = out("start.ts")
d.run(d.BASE + ["-i", base, "-c", "copy", "-output_ts_offset", "100", ts])
audiolate = out("audiolate.mp4")
d.run(d.BASE + ["-i", base, "-itsoffset", "0.7", "-i", base, "-map", "0:v", "-map", "1:a", "-c", "copy", audiolate])
trimmed = out("trimmed.mp4")
d.run(d.BASE + ["-ss", "1.7", "-i", base, "-c", "copy", trimmed])
others = {}
for name, args, ext in (("hevc", ["-c:v", "libx265", "-x265-params", "log-level=error:open-gop=1"], "mkv"),
                        ("vp9", ["-c:v", "libvpx-vp9", "-b:v", "300k", "-g", "60"], "webm"),
                        ("av1", ["-c:v", "libsvtav1", "-g", "60"], "mp4"),
                        ("mpeg2", ["-c:v", "mpeg2video", "-g", "30", "-bf", "2"], "ts"),
                        ("h264_10bit", ["-c:v", "libx264", "-pix_fmt", "yuv420p10le", "-g", "60"], "mkv")):
    others[name] = out(f"{name}.{ext}")
    audio = ["-c:a", "libopus"] if ext == "webm" else ["-c:a", "aac"]
    d.run(d.BASE + ["-f", "lavfi", "-i", "testsrc2=size=320x180:rate=30:duration=10", "-f", "lavfi", "-i",
                    "sine=duration=10", "-shortest"] + args + audio + [others[name]])

for ext in ("mp4", "mkv"):
    case(f"boundary {ext}", boundary, out_ext=ext)
    case(f"boundary2 {ext}", boundary2, out_ext=ext)
for audio in ("copy", "aac", "libopus"):
    for ext in ("mp4", "mkv"):
        case(f"audio-{audio} {ext}", base, audio, ext)
case("ts-start-100s", ts)
case("ts-start-100s aac mkv", ts, "aac", "mkv")
case("audio-late", audiolate)
case("audio-late aac", audiolate, "aac")
print("trimmed source: packets", len(packets(trimmed)), "discard-flagged",
      sum("D" in p["flags"] for p in packets(trimmed)))
case("edit-list-trim", trimmed)
for name, path in others.items():
    case(f"codec {name}", path)
