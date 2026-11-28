# M0 spike findings

Environment: AMD Ryzen 7 5700X (8 cores, 16 threads), 31 GiB RAM, ffmpeg n9.1 with libx265, Linux.
All sources are synthetic (`lavfi`); no real-world media was available. Scripts are in `spikes/` and are
throwaway code.

## 1. VFR merge drift

Scripts: `vfr_drift.py`, `vfr_stress.py`, `vfr_metadata.sh`.

Method: generate sources with irregular timestamps, split the video with `-c copy`, encode each segment with
libx265 and timestamp passthrough, concatenate, mux with the audio, then compare every video PTS (relative to the
first frame) with the source, count packets and decoded frames, compare frames by PSNR to detect shifted or
repeated pictures, and measure audio/video sync from a click placed at t = 3 s.

Sources: jittered intervals (MP4 and Matroska), large gaps, gaps placed on segment boundaries, 59.94 fps, delayed
video, delayed audio, MPEG-TS starting at 101 s, an edit-list trim, open GOP, and HEVC, VP9, AV1, MPEG-2 and
10-bit H.264 inputs.

### Result: it works, with the rules below

Every case kept the exact frame count. Worst timestamp error was 0.78 ms into Matroska output and 0 ms into MP4
output. Audio sync error was at most 0.5 ms, including re-encoded AAC and Opus.

### Intermediate container for encoded segments: MP4

Worst per-frame PTS error over the first-round sources (MP4 encoded segments had their timescale forced to 90 kHz in
that round):

| encoded segment | into MP4 | into MKV | note |
|---|---|---|---|
| Matroska | 1.00 ms | 1.00 ms | rounds to 1 ms; 1.00 ms leaves no margin |
| MPEG-TS | 0 ms | 0.50 ms | exact only because these sources use a 90 kHz clock; TS forces that clock and has a 33-bit wrap |
| MP4 | 0 ms | 0.50 ms | keeps the source time base |
| NUT | 0 ms | 0.50 ms | equally exact |

**Choice: MP4.** It reproduces the source time base exactly (confirmed later without forcing a timescale),
stores per-sample durations and an index, and is the best exercised input of the concat demuxer. NUT would also do.

### Intermediate container for source segments: NUT

NUT keeps the source time base exactly. Matroska source segments added 0.44 ms of rounding. NUT drops one thing:
the rotation display matrix, which the merge step re-applies (`-display_rotation`). Pixel format, colour tags,
sample aspect ratio and HDR10 mastering/light-level metadata survive.

### Rules the pipeline must follow

| Rule | What goes wrong otherwise |
|---|---|
| Split only at *safe* keyframes: every earlier packet has a lower PTS and every later packet has a PTS at least as high. Pass the packet numbers to `-segment_frames`. | Open GOP: splitting at any keyframe lost 8 of 720 frames. |
| `-fps_mode passthrough -enc_time_base:v demux` | Default encoder time base gave 1.1 ms error. |
| Give x265 one nominal frame rate for all segments (`-x265-params fps=N/D`), computed from the packet timestamps. | The derived rate differs per input and changes rate control; `avg_frame_rate` is `0/0` for MPEG-TS and broke the encode. |
| Concat list carries an explicit `duration` per segment, equal to the distance between the first PTS of consecutive segments. | Container-derived durations are unreliable for VFR. |
| Merge with `-copyts -itsoffset <first video PTS - container start>`; create the aux file with `-copyts -start_at_zero`. | Audio/video offset is lost. |
| Edit-list pre-roll packets (flag `D`) are removed with `select` while encoding the first/last segment. | NUT loses the flag: 27 hidden frames became visible in MKV. Expected frame count = packets without `D`. |
| Re-apply rotation at merge time. | Rotated phone video comes out sideways. |

### Limitations

- A stream with no safe keyframe becomes **one segment** (observed: ffmpeg's default open-GOP MPEG-2). It is
  correct but cannot be parallelised. x264 open GOP still offered many safe points (836 of 1800 keyframes).
- Discarded packets in the *middle* of a stream (multi-entry edit lists) are not handled; such input is rejected.
- Input without presentation timestamps on every video packet (typical for AVI) cannot be verified and is rejected.

## 2. x265 throughput and threads

Script: `x265_bench.py`. CRF 23, 8-bit 4:2:0, 60 fps H.264 input.

### Limiting threads

Preset medium, 1080p, one process:

| variant | cores used |
|---|---|
| no limit | 11.0 |
| `-threads 4` as output option | 10.7 (**no effect**) |
| `-x265-params pools=4` | 4.2 |
| `pools=4:frame-threads=1` | 3.5 (25% slower) |
| `pools=4` plus input `-threads 4 -filter_threads 1` | 4.2, process threads drop from 43 to 16 |

**Use `-x265-params pools=THREADS_PER_SEGMENT`**, leave `frame-threads` to x265, and cap the decoder and filters
with input `-threads` and `-filter_threads 1`.

### Segments x threads (aggregate fps at 1080p)

| layout | medium | slow | veryslow |
|---|---|---|---|
| 1 x 16 | 65.0 | 27.3 | 3.53 |
| 2 x 8 | 75.1 | 33.1 | 4.43 |
| 3 x 6 | 77.8 | 33.9 | 4.54 |
| **4 x 4** | **80.6** | **33.8** | **4.50** |
| 6 x 3 | 78.8 | 33.5 | 4.46 |
| 8 x 2 | 77.0 | 32.8 | 4.44 |

**Defaults: `CONCURRENT_SEGMENTS=4`, `THREADS_PER_SEGMENT=4`.** Memory use was not measured; each concurrent
encode costs memory, noticeably at 2160p with slow presets.

### Per-segment fps at 4 x 4 (ETA seed table)

Two kinds of content (a fractal zoom, and a test card with temporal noise); the seed is their geometric mean.

| resolution | preset | fractal | noise | seed |
|---|---|---|---|---|
| 720p | fast | 40.04 | 22.25 | 29.85 |
| 720p | medium | 37.36 | 21.02 | 28.02 |
| 720p | slow | 15.09 | 9.82 | 12.17 |
| 720p | slower | 3.53 | 2.39 | 2.90 |
| 720p | veryslow | 2.19 | 1.42 | 1.76 |
| 1080p | fast | 18.94 | 12.99 | 15.68 |
| 1080p | medium | 18.89 | 8.71 | 12.83 |
| 1080p | slow | 8.34 | 4.43 | 6.08 |
| 1080p | slower | 1.84 | 1.01 | 1.37 |
| 1080p | veryslow | 1.28 | 0.68 | 0.93 |
| 2160p | fast | 6.29 | 3.25 | 4.52 |
| 2160p | medium | 5.85 | 2.04 | 3.46 |
| 2160p | slow | 2.49 | 1.07 | 1.64 |
| 2160p | slower | 0.63 | 0.24 | 0.39 |
| 2160p | veryslow | 0.42 | 0.17 | 0.27 |

For scale: a 2 hour 1080p60 file is 432,000 frames, about **32 hours** at `veryslow` (3.7 fps aggregate) and
about 5 hours at `slow`. 1440p has no measurement, so it has no seed: ETA stays null until a segment finishes.

## 3. Segment lengths at `SEGMENT_SECONDS=180`

Script: `segment_lengths.py`. One hour per source.

| source | keyframes | safe points | segments | min s | median s | max s |
|---|---|---|---|---|---|---|
| x264 defaults (keyint 250, scene cuts) | 432 | 431 | 20 | 116.6 | 183.3 | 183.3 |
| streaming/OBS (fixed 2 s GOP) | 1800 | 1799 | 20 | 180.0 | 180.0 | 180.0 |
| VFR capture (keyint 250) | 720 | 719 | 22 | 150.0 | 183.3 | 183.3 |
| long GOP (keyint 1800) | 60 | 59 | 20 | 180.0 | 180.0 | 180.0 |
| open GOP (keyint 48) | 1800 | 836 | 20 | 160.0 | 180.0 | 186.0 |
| a single keyframe | 1 | 0 | 1 | 3600 | 3600 | 3600 |

Lengths overshoot the target by at most one GOP; only the last segment is short. Segment length is therefore a
property of the source: sparse keyframes mean long segments, up to the whole file.

## 4. `other_streams: keep`

Scripts: `subtitle_keep.py`, `keep_metadata.sh`.

| source stream | into MP4 | into MKV |
|---|---|---|
| SubRip, ASS, WebVTT | converted to `mov_text` (ASS styling is lost) | copied |
| `mov_text` | copied | converted (ffmpeg cannot copy it) |
| PGS, VobSub, DVB (bitmap) | **fails** | copied |
| font attachment | **fails** | copied |
| cover art | works only without `use_metadata_tags` | must be extracted and re-attached, otherwise it turns into a video track |
| chapters | kept (ffmpeg adds a `bin_data` chapter track, which must not be copied as a data stream) | kept |
| timecode and other data tracks | **fail** | **fail** |
| custom global tags | need `use_metadata_tags` | kept |
| track titles | written from `title`, read back as `name`; **copying MP4 to MP4 silently drops them** | kept |

### Consequences

- MP4 cannot hold cover art *and* custom global tags at once; that combination fails.
- Tags and chapters are written from a generated **ffmetadata file**. This keeps strings that came from the
  uploaded file out of ffmpeg's argument list and repairs the MP4 track-title loss.
- ffmpeg drops things without an error, so output verification compares stream counts, chapters, language, track
  titles and global tags against the source and fails with `KEEP_STREAMS_UNSUPPORTED` on any loss.
- Not compared, because containers rewrite them: `encoder`, brand tags, `creation_time`, `handler_name`, and
  per-track statistics tags such as `DURATION` or `BPS`.
