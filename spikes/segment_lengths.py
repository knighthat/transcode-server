#!/usr/bin/env python3
"""M0.3 spike: segment lengths when copy-splitting at safe keyframes, target 180 s.

The sources are synthetic one-hour clips whose GOP structure imitates common producers.
Usage: python3 -I spikes/segment_lengths.py <workdir>
"""
import os
import statistics
import sys

sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)))
import vfr_drift as d  # noqa: E402

WORK = os.path.abspath(sys.argv[1])
os.makedirs(WORK, exist_ok=True)
TARGET = 180.0
HOUR = 3600

# Scene changes every 7..53 s so that x264's scenecut places keyframes irregularly.
SCENES = "hue=h='90*floor(t/7)+45*floor(t/53)'"
VFR = "settb=1/90000,setpts='N*2000+400*mod(N*7,5)'"

SOURCES = {
    "x264 defaults (keyint 250, scenecut)": (SCENES, 30, ""),
    "streaming/OBS (fixed 2 s GOP)": (SCENES, 60, "keyint=120:min-keyint=120:scenecut=0"),
    "VFR capture (keyint 250)": (SCENES + "," + VFR, 50, "keyint=250"),
    "long GOP (keyint 1800, no scenecut)": (SCENES, 30, "keyint=1800:scenecut=0"),
    "open GOP (keyint 48, as on discs)": (SCENES, 24, "keyint=48:open-gop=1:bframes=3"),
    "sparse keyframes (keyint infinite, no scenecut)": (SCENES, 30, "keyint=infinite:scenecut=0"),
}


def main():
    print("| source | keyframes | safe points | segments | min s | median s | max s |\n|---|---|---|---|---|---|---|")
    for n, (name, (graph, rate, params)) in enumerate(SOURCES.items()):
        path = os.path.join(WORK, f"long{n}.mp4")
        if not os.path.exists(path):
            args = d.BASE + ["-f", "lavfi", "-i", f"testsrc2=size=160x90:rate={rate}:duration={HOUR}", "-vf", graph,
                             "-fps_mode", "passthrough", "-c:v", "libx264", "-preset", "veryfast", "-pix_fmt",
                             "yuv420p"]
            if "setpts" in graph:
                args += ["-enc_time_base:v", "1/90000", "-video_track_timescale", "90000"]
            d.run(args + (["-x264-params", params] if params else []) + [path])
        packets, _, _ = d.probe(path)
        splits = d.choose_splits(packets, TARGET)
        ordered = sorted(t for t, _ in packets)
        edges = [ordered[0]] + [packets[i][0] for i in splits] + [ordered[-1]]
        lengths = [float(b - a) for a, b in zip(edges, edges[1:])]
        keys = sum("K" in flags for _, flags in packets)
        print(f"| {name} | {keys} | {len(d.clean_split_points(packets))} | {len(lengths)} | {min(lengths):.1f} "
              f"| {statistics.median(lengths):.1f} | {max(lengths):.1f} |", flush=True)


if __name__ == "__main__":
    main()
