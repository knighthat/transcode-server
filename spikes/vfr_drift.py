#!/usr/bin/env python3
"""M0.1 spike: split -> per-segment libx265 encode -> concat/mux, compared frame by frame.

Usage: python3 -I spikes/vfr_drift.py <workdir>
Throwaway code. Findings live in docs/spikes.md.
"""
import hashlib
import json
import os
import struct
import subprocess
import sys
from fractions import Fraction

WORK = os.path.abspath(sys.argv[1])
SEGMENT_SECONDS = 2.0
BASE = ["ffmpeg", "-nostdin", "-v", "error", "-y"]


def run(args, allow_fail=False):
    p = subprocess.run(args, capture_output=True, text=True)
    if p.returncode != 0 and not allow_fail:
        raise RuntimeError(" ".join(args) + "\n" + p.stderr[-3000:])
    return p


def probe(path, stream="v:0"):
    out = run(["ffprobe", "-v", "error", "-select_streams", stream, "-show_entries",
               "packet=pts,dts,flags:stream=time_base,start_time", "-of", "json", path]).stdout
    data = json.loads(out)
    tb = Fraction(data["streams"][0]["time_base"])
    packets = [(Fraction(int(p["pts"])) * tb, p["flags"]) for p in data["packets"] if "pts" in p]
    return packets, len(data["packets"]), tb


def make_source(name, setpts, ext, x264_params="keyint=75:min-keyint=20:bframes=3", video_delay=0.0):
    path = os.path.join(WORK, f"{name}.{ext}")
    args = BASE + ["-itsoffset", str(video_delay),
                   "-f", "lavfi", "-i", "testsrc2=size=320x180:rate=60:duration=12",
                   "-f", "lavfi", "-i",
                   "aevalsrc='if(between(t,3,3.05),0.9,0.01)*sin(2*PI*1000*t)':s=48000:d=14",
                   "-map", "0:v", "-map", "1:a", "-vf", f"settb=1/90000,setpts='{setpts}'",
                   "-fps_mode", "passthrough", "-enc_time_base:v", "1/90000",
                   "-c:v", "libx264", "-preset", "veryfast", "-pix_fmt", "yuv420p",
                   "-x264-params", x264_params, "-c:a", "aac"]
    if ext == "mp4":
        args += ["-video_track_timescale", "90000"]
    run(args + [path])
    return path


def clean_split_points(packets):
    """Packet indexes (decode order) of keyframes where no frame crosses the boundary."""
    pts = [p for p, _ in packets]
    suffix_min = pts[:]
    for i in range(len(pts) - 2, -1, -1):
        suffix_min[i] = min(pts[i], suffix_min[i + 1])
    points, prefix_max = [], None
    for i, (t, flags) in enumerate(packets):
        if i and "K" in flags and prefix_max < t <= suffix_min[i]:
            points.append(i)
        prefix_max = t if prefix_max is None else max(prefix_max, t)
    return points


def choose_splits(packets, target):
    chosen, last = [], min(p for p, _ in packets)
    for i in clean_split_points(packets):
        if packets[i][0] - last >= target:
            chosen.append(i)
            last = packets[i][0]
    return chosen


def pipeline(source, tag, src_seg_fmt, enc_fmt, out_ext, enc_tb="demux", fixed_fps=True,
             naive_split=False):
    d = os.path.join(WORK, tag)
    os.makedirs(d, exist_ok=True)
    for f in os.listdir(d):
        os.remove(os.path.join(d, f))
    src_packets, _, _ = probe(source)
    aux = os.path.join(d, "aux.mka")
    # Timestamps of the aux file stay relative to the source container start.
    run(BASE + ["-copyts", "-start_at_zero", "-i", source, "-map", "0:a", "-c", "copy", aux])
    info = json.loads(run(["ffprobe", "-v", "error", "-show_entries",
                           "format=start_time:stream=avg_frame_rate", "-select_streams", "v:0",
                           "-of", "json", source]).stdout)
    fmt_start = Fraction(info["format"]["start_time"])
    fps = info["streams"][0]["avg_frame_rate"]

    split = BASE + ["-i", source, "-map", "0:v:0", "-c", "copy", "-f", "segment",
                    "-segment_format", src_seg_fmt, "-reset_timestamps", "1"]
    if naive_split:
        split += ["-segment_time", str(SEGMENT_SECONDS)]
    else:
        frames = choose_splits(src_packets, SEGMENT_SECONDS)
        split += ["-segment_frames", ",".join(map(str, frames))] if frames else ["-segment_time", "1000000000"]
    run(split + [os.path.join(d, f"src%05d.{src_seg_fmt}")])
    segs = sorted(f for f in os.listdir(d) if f.startswith("src"))

    firsts, counts, encoded, extradata = [], [], [], set()
    ordered = sorted(p for p, _ in src_packets)
    cursor = 0
    for n, s in enumerate(segs):
        _, count, _ = probe(os.path.join(d, s))
        counts.append(count)
        firsts.append(ordered[cursor])
        cursor += count
        out = os.path.join(d, f"enc{n:05d}.{enc_fmt}")
        params = "log-level=error"
        if fixed_fps:
            params += f":fps={fps}"
        args = BASE + ["-i", os.path.join(d, s), "-map", "0:v:0", "-an", "-c:v", "libx265",
                       "-preset", "fast", "-crf", "28", "-x265-params", params,
                       "-fps_mode", "passthrough"]
        if enc_tb:
            args += ["-enc_time_base:v", enc_tb]
        if enc_fmt == "mp4":
            args += ["-video_track_timescale", "90000"]
        run(args + [out])
        encoded.append(out)
        ed = run(["ffprobe", "-v", "error", "-show_data_hash", "sha256", "-show_entries",
                  "stream=extradata_hash", "-of", "csv=p=0", out]).stdout.strip()
        extradata.add(ed)

    listing = os.path.join(d, "list.ffconcat")
    with open(listing, "w") as fh:
        fh.write("ffconcat version 1.0\n")
        for n, e in enumerate(encoded):
            fh.write(f"file '{os.path.basename(e)}'\n")
            if n + 1 < len(encoded):
                fh.write(f"duration {float(firsts[n + 1] - firsts[n]):.6f}\n")
    out = os.path.join(d, f"out.{out_ext}")
    merge = BASE + ["-copyts", "-itsoffset", f"{float(firsts[0] - fmt_start):.6f}",
                    "-f", "concat", "-i", listing, "-i", aux,
                    "-map", "0:v:0", "-map", "1:a", "-c", "copy", "-tag:v", "hvc1"]
    if out_ext == "mp4":
        merge += ["-movflags", "+faststart", "-video_track_timescale", "90000"]
    p = run(merge + [out])
    warnings = [l for l in p.stderr.splitlines() if l.strip()]
    return compare(source, out) | {"segments": len(segs), "extradata_variants": len(extradata),
                                   "merge_warnings": len(warnings)}


def click_onset(path):
    """Container time (seconds) of the first loud audio sample, after decoder priming removal."""
    p = subprocess.run(["ffmpeg", "-nostdin", "-v", "error", "-copyts", "-i", path, "-map", "0:a:0",
                        "-af", "aresample=48000:first_pts=0", "-ac", "1", "-f", "f32le", "-"],
                       capture_output=True, check=True)
    for i, (v,) in enumerate(struct.iter_unpack("<f", p.stdout)):
        if abs(v) > 0.4:
            return Fraction(i, 48000)
    return None


def compare(source, out):
    sv, sn, _ = probe(source)
    ov, on, _ = probe(out)
    s = sorted(p for p, _ in sv)
    o = sorted(p for p, _ in ov)
    errors = [abs((a - s[0]) - (b - o[0])) for a, b in zip(s, o)]
    first = lambda packets: min(t for t, flags in packets if "D" not in flags)
    source_click, out_click = click_onset(source), click_onset(out)
    av_err = None
    if source_click is not None and out_click is not None:
        av_err = abs((source_click - first(sv)) - (out_click - first(ov)))
    # Content check: frame i of the output must look like frame i of the source.
    psnr_log = out + ".psnr"
    run(["ffmpeg", "-nostdin", "-v", "error", "-i", out, "-i", source, "-lavfi",
         f"[0:v]settb=1/1000,setpts=N[a];[1:v]settb=1/1000,setpts=N[b];[a][b]psnr=stats_file={psnr_log}",
         "-f", "null", "-"])
    with open(psnr_log) as fh:
        values = [float(line.split("psnr_avg:")[1].split()[0]) for line in fh]
    decoded = run(["ffprobe", "-v", "error", "-count_frames", "-select_streams", "v:0",
                   "-show_entries", "stream=nb_read_frames", "-of", "csv=p=0", out]).stdout.strip()
    return {"frames": f"{sn}/{on}", "decoded": int(decoded.strip(",")),
            "max_err_ms": round(float(max(errors)) * 1000, 4),
            "av_sync_err_ms": None if av_err is None else round(float(av_err) * 1000, 3),
            "min_psnr": round(min(values), 1)}


def main():
    os.makedirs(WORK, exist_ok=True)
    jitter = "N*1500+400*mod(N*7,5)"
    sources = {
        "vfr_mp4": make_source("vfr_mp4", jitter, "mp4"),
        "vfr_mkv": make_source("vfr_mkv", jitter, "mkv"),
        "gaps_mp4": make_source("gaps_mp4", jitter + "+floor(N/37)*45000", "mp4"),
        "delay_mp4": make_source("delay_mp4", jitter + "+45000", "mp4"),
        "ntsc_mp4": make_source("ntsc_mp4", "N*1501.5", "mp4"),
        "opengop_mp4": make_source("opengop_mp4", jitter, "mp4",
                                   "keyint=60:min-keyint=60:bframes=3:open-gop=1:scenecut=0"),
    }
    rows = []

    def case(label, src, **kw):
        tag = label.replace(" ", "_")
        try:
            result = pipeline(sources[src], tag, **kw)
        except Exception as e:  # spike: record and carry on
            result = {"error": str(e).strip().splitlines()[-1]}
        rows.append((label, result))
        print(label, json.dumps(result), flush=True)

    print("== encoded segment container (source segments: nut)")
    for src in sources:
        for enc in ("mkv", "ts", "mp4", "nut"):
            for ext in ("mp4", "mkv"):
                case(f"{src} enc={enc} out={ext}", src, src_seg_fmt="nut", enc_fmt=enc, out_ext=ext)
    print("== source segment container")
    for src in ("vfr_mp4", "gaps_mp4"):
        for fmt in ("mp4", "matroska", "mpegts"):
            ext = {"matroska": "matroska", "mpegts": "mpegts"}.get(fmt, fmt)
            case(f"{src} srcseg={fmt}", src, src_seg_fmt=ext, enc_fmt="mp4", out_ext="mp4")
    print("== failure modes")
    case("vfr_mp4 default-enc-timebase", "vfr_mp4", src_seg_fmt="nut", enc_fmt="mp4", out_ext="mp4", enc_tb=None)
    case("vfr_mp4 per-segment-fps", "vfr_mp4", src_seg_fmt="nut", enc_fmt="mp4", out_ext="mp4", fixed_fps=False)
    case("opengop_mp4 naive-split", "opengop_mp4", src_seg_fmt="nut", enc_fmt="mp4", out_ext="mp4", naive_split=True)


if __name__ == "__main__":
    main()
