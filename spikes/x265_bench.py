#!/usr/bin/env python3
"""M0.2 spike: x265 thread limiting, concurrency layout and per-preset throughput.

Usage: python3 -I spikes/x265_bench.py <workdir> threads|layout|presets
"""
import os
import resource
import subprocess
import sys
import threading
import time

WORK = os.path.abspath(sys.argv[1])
PRESETS = ["fast", "medium", "slow", "slower", "veryslow"]
SIZES = {720: "1280x720", 1080: "1920x1080", 2160: "3840x2160"}
BASE = ["ffmpeg", "-nostdin", "-v", "error", "-y"]


def clip(height, kind, frames):
    """H.264 test clips. Two kinds of content, because synthetic speed varies a lot with detail."""
    path = os.path.join(WORK, f"{kind}_{height}_{frames}.mp4")
    if os.path.exists(path):
        return path
    size = SIZES[height]
    graph = {"fractal": f"mandelbrot=size={size}:rate=60",
             "grain": f"testsrc2=size={size}:rate=60,noise=alls=12:allf=t"}[kind]
    subprocess.run(BASE + ["-f", "lavfi", "-i", graph, "-frames:v", str(frames), "-c:v", "libx264", "-preset",
                           "veryfast", "-crf", "18", "-pix_fmt", "yuv420p", "-g", "120", path], check=True)
    return path


def encode_args(src, preset, input_args=(), output_args=(), params=""):
    p = "log-level=error" + (":" + params if params else "")
    return BASE + list(input_args) + ["-i", src, "-an", "-c:v", "libx265", "-preset", preset, "-crf", "23",
                                      "-x265-params", p] + list(output_args) + ["-f", "null", "-"]


def measure(commands):
    """Runs the commands in parallel. Returns wall seconds, CPU cores used, peak threads per process."""
    before = resource.getrusage(resource.RUSAGE_CHILDREN)
    start = time.monotonic()
    procs = [subprocess.Popen(c) for c in commands]
    peak = [0]

    def watch():
        while any(p.poll() is None for p in procs):
            for p in procs:
                try:
                    with open(f"/proc/{p.pid}/status") as fh:
                        for line in fh:
                            if line.startswith("Threads:"):
                                peak[0] = max(peak[0], int(line.split()[1]))
                except OSError:
                    pass
            time.sleep(0.2)

    t = threading.Thread(target=watch)
    t.start()
    for p in procs:
        if p.wait() != 0:
            raise RuntimeError("ffmpeg failed")
    wall = time.monotonic() - start
    t.join()
    after = resource.getrusage(resource.RUSAGE_CHILDREN)
    cpu = after.ru_utime + after.ru_stime - before.ru_utime - before.ru_stime
    return wall, cpu / wall, peak[0]


def threads():
    frames = 240
    src = clip(1080, "fractal", frames)
    variants = {
        "no limit": {},
        "-threads 4 (output)": {"output_args": ["-threads", "4"]},
        "pools=4": {"params": "pools=4"},
        "pools=4 frame-threads=1": {"params": "pools=4:frame-threads=1"},
        "pools=4 frame-threads=2": {"params": "pools=4:frame-threads=2"},
        "pools=4 + decoder/filter threads 4": {"params": "pools=4", "input_args": ["-threads", "4",
                                                                                   "-filter_threads", "1"]},
        "pools=1 frame-threads=1": {"params": "pools=1:frame-threads=1"},
    }
    print("| variant (preset medium, 1080p) | wall s | cores used | peak threads |\n|---|---|---|---|")
    for name, kw in variants.items():
        wall, cores, peak = measure([encode_args(src, "medium", **kw)])
        print(f"| {name} | {wall:.1f} | {cores:.2f} | {peak} |", flush=True)


def worker_args(src, preset, n):
    return encode_args(src, preset, input_args=["-threads", str(n)], params=f"pools={n}")


def layout():
    print("| preset | segments x threads | aggregate fps | per-segment fps | cores used |\n|---|---|---|---|---|")
    for preset, frames in (("medium", 240), ("slow", 180), ("veryslow", 48)):
        src = clip(1080, "fractal", frames)
        for segments, n in ((1, 16), (2, 8), (3, 6), (4, 4), (6, 3), (8, 2)):
            wall, cores, _ = measure([worker_args(src, preset, n) for _ in range(segments)])
            total = segments * frames / wall
            print(f"| {preset} | {segments} x {n} | {total:.2f} | {total / segments:.2f} | {cores:.1f} |", flush=True)


def presets():
    segments, n = int(os.environ.get("SEGMENTS", "4")), int(os.environ.get("THREADS", "4"))
    plan = {720: {"fast": 360, "medium": 360, "slow": 180, "slower": 60, "veryslow": 48},
            1080: {"fast": 240, "medium": 240, "slow": 120, "slower": 48, "veryslow": 32},
            2160: {"fast": 90, "medium": 90, "slow": 48, "slower": 20, "veryslow": 16}}
    print(f"layout {segments} x {n}\n| height | preset | content | per-segment fps | aggregate fps |\n|---|---|---|---|---|")
    for height, by_preset in plan.items():
        for preset in PRESETS:
            for kind in ("fractal", "grain"):
                frames = by_preset[preset]
                src = clip(height, kind, frames)
                wall, _, _ = measure([worker_args(src, preset, n) for _ in range(segments)])
                print(f"| {height} | {preset} | {kind} | {frames / wall:.3f} | {segments * frames / wall:.3f} |",
                      flush=True)


if __name__ == "__main__":
    os.makedirs(WORK, exist_ok=True)
    {"threads": threads, "layout": layout, "presets": presets}[sys.argv[2]]()
