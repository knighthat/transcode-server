# transcode-server

A single-node HTTP service that transcodes media files with ffmpeg. A client reserves a job, uploads the file
resumably, polls the status and downloads the result. Video is encoded with libx265, libx264, SVT-AV1 or VP9
in parallel segments, or copied without re-encoding.

**It has no authentication. Run it on a private network only.**

## Requirements

- Linux. The build provides a Java runtime and ffmpeg for x86_64, so neither needs to be installed on the
  server (see [Java](#java) and [ffmpeg](#ffmpeg)). The ffmpeg needs glibc 2.28 or newer.
- Local disk with room for roughly three times the size of every unfinished upload, plus finished outputs.

## Build and run

Building needs JDK 21, `tar` with gzip and xz support and, the first time, access to github.com to download the
Java runtime and ffmpeg.

```sh
./gradlew assemble
```

This lays out everything a server needs:

```
dist/start.sh                                   launch script
dist/transcode-server/transcode-server.jar      the service
dist/ffmpeg/                                    ffmpeg: bin/, lib/ and its license
dist/jre/                                       Java runtime
```

Copy these four, keeping their relative places, and start the script:

```sh
export SIGNING_SECRET="$(openssl rand -base64 48)"   # keep it: changing it invalidates issued URLs
export STORAGE_DIR=/var/lib/transcode                # writable by the service user, not containing '%'
dist/start.sh
```

The script passes `JAVA_OPTS` to the JVM and its own arguments to the service.

Instead of exporting variables, copy [.env.example](.env.example) to `.env` next to the script
(`dist/.env`), or name another file with `ENV_FILE`. It holds one `NAME=value` per line, taken literally, so
without quotes. Variables already set in the environment win. Make the file readable by the service user only.
`./gradlew clean` removes what the build put into `dist/` and leaves a `.env` there alone.

## Java

The launch script runs `bin/java` of the directory named by `JAVA_HOME` and sets it to the `jre` directory next
to itself, unless it is already set. **Many machines set `JAVA_HOME` globally; then that Java is used.** To use
the pinned runtime there, unset it:

```sh
env -u JAVA_HOME dist/start.sh
JAVA_HOME=/opt/my-jdk dist/start.sh    # another Java, 21 or newer
```

The pinned runtime is an [Eclipse Temurin](https://adoptium.net) 25 JRE for Linux x86_64, checked against its
SHA-256. To change it, edit the `jre` and `jre-sha256` versions and the `jre` library's file name in
`gradle/libs.versions.toml`; it receives no updates otherwise. `-PjreArchive=/path/to/archive.tar.gz` builds
without the download. Its license and notices are in `dist/jre/legal`.

## ffmpeg

The service runs `bin/ffmpeg` and `bin/ffprobe` of the directory named by `FFMPEG_HOME`. The launch script sets
it to the `ffmpeg` directory next to itself, unless it is already set:

```sh
FFMPEG_HOME=/opt/my-ffmpeg dist/start.sh    # another build
FFMPEG_HOME=/usr dist/start.sh              # the one installed on the machine
```

Such a build must run without `LD_LIBRARY_PATH`: ffmpeg is started with an almost empty environment. Only
ffmpeg 9.1 is tested. Running the jar without the script requires `FFMPEG_HOME` to be set.

**The pinned build** is one fixed [FFmpeg-Builds](https://github.com/FFmpeg-Builds/FFmpeg-Builds) release
(formerly BtbN): the shared GPL build of ffmpeg 9.1 for Linux x86_64, about 200 MB unpacked. Its SHA-256 is
checked when it is unpacked into `dist/ffmpeg`. To change the version, edit the `ffmpeg` and `ffmpeg-sha256`
versions and the `ffmpeg` library's file name in `gradle/libs.versions.toml`, taking the checksum from the
release's `checksums.sha256`. FFmpeg-Builds keeps the last build of each month for two years and other daily builds for only 14 days, so **pin a month's
last build**. To build without the download, or after a release is gone, keep a copy of the archive and run
`./gradlew assemble -PffmpegArchive=/path/to/archive.tar.xz`.

**License:** the pinned build is under the GPL, version 3 or later. If you give it to others, on its own or in a
container image, you have to meet the GPL's terms for it, including offering the corresponding source.

## Using it

```sh
SIZE=$(stat -c %s input.mp4)
HASH=$(sha256sum input.mp4 | cut -d' ' -f1)

# 1. Reserve a job.
curl -i -X POST http://localhost:8080/v1/transcodes -H 'Content-Type: application/json' -d "{
  \"file\": { \"size\": $SIZE, \"sha256\": \"$HASH\" },
  \"output\": {
    \"container\": \"mp4\",
    \"video\": { \"codec\": \"libx265\", \"preset\": \"slow\", \"crf\": 23 },
    \"audio\": { \"codec\": \"aac\" },
    \"other_streams\": \"drop\",
    \"force\": false
  },
  \"retention\": 86400
}"

# 2. Upload to the upload_url of the response, in one request or several. -T streams the file from disk.
curl -i -X PATCH "$UPLOAD_URL" -H 'Content-Type: application/offset+octet-stream' -H 'Upload-Offset: 0' \
     -T input.mp4

#    After an interruption, ask where to continue, then send the rest.
curl -I "$UPLOAD_URL"                       # Upload-Offset: 1048576
tail -c +1048577 input.mp4 | curl -i -X PATCH "$UPLOAD_URL" \
     -H 'Content-Type: application/offset+octet-stream' -H 'Upload-Offset: 1048576' -T -

# 3. Poll until FINISHED or FAILED.
curl http://localhost:8080/v1/transcodes/$ID

# 4. Download from download_url. Ranges are supported, so an interrupted download can be resumed.
curl -C - -o output.mp4 "$DOWNLOAD_URL"
```

## API

| method and path | purpose |
|---|---|
| `GET /v1/capabilities` | containers, and the codecs, presets, CRF ranges and pixel formats this server offers |
| `POST /v1/transcodes` | reserve a job: `201`, `Location`, `upload_url`, `expires` |
| `HEAD {upload_url}` | `Upload-Offset` and `Upload-Length` |
| `PATCH {upload_url}` | append bytes: `204`, or `200` with queue position and ETA when complete |
| `GET /v1/transcodes` | the queue: `jobs`, each with the fields of its status, from queue position 0 on |
| `GET /v1/transcodes/{id}` | status, progress, ETA, segments, `estimated_size_bytes`, `video_copied`, `expires`, `download_url`, `error` |
| `GET {download_url}` | the result; `Range`, `If-Range`, `If-None-Match` and `HEAD` are supported |

Errors are RFC 9457 problem documents. Statuses:
`RESERVED → UPLOADING → VERIFYING → QUEUED → SPLITTING → TRANSCODING → MERGING → FINISHED`, with `FAILED` and
`EXPIRED` as side exits. A video copy goes from `QUEUED` straight to `MERGING`,
whether it was requested or the video [already matched](#streams-that-already-match).

`expires` is the upload deadline in `RESERVED`, `UPLOADING` and `EXPIRED`, the download deadline in `FINISHED`,
and `null` otherwise.

The queue holds the jobs whose upload is complete and that are not done: `VERIFYING`, `QUEUED`, `SPLITTING`,
`TRANSCODING` and `MERGING`. A job being processed comes first, the others follow in the order their uploads
completed.

| upload request answer | meaning |
|---|---|
| `403` | signature missing or wrong |
| `410` | upload deadline passed |
| `409` | wrong offset (the right one is in `Upload-Offset`), another request is writing, or the upload is closed |
| `413` | more bytes than declared; none of that request is kept |
| `415` | wrong `Content-Type` |

| failure code | cause |
|---|---|
| `HASH_MISMATCH`, `SIZE_MISMATCH` | the upload is not the declared file |
| `UNSUPPORTED_INPUT` | not readable video, or something that cannot be preserved (pixel format, timestamps) |
| `COPY_NOT_POSSIBLE` | a stream to be copied does not fit the container |
| `KEEP_STREAMS_UNSUPPORTED` | `keep` was requested and something would have been lost |
| `ENCODE_FAILED` | ffmpeg failed, for a segment after all attempts |
| `MERGE_VERIFICATION_FAILED` | the output does not match the source in frames, timing or streams |
| `TIMEOUT` | a process stalled or exceeded its time limit |
| `INTERNAL` | a fault in the service; details are in the log and the job row |

### What a server supports

At every start, each encoder that ffmpeg lists is proven with tiny test encodes: every pixel format, every
preset and the CRF limits. Whatever fails is not offered. Ask `GET /v1/capabilities` for the result.

| `codec` | `preset` | default `crf` range | containers |
|---|---|---|---|
| `libx265` | `ultrafast` to `veryslow` | 18 to 35 | `mp4`, `mkv` |
| `libx264` | `ultrafast` to `veryslow` | 18 to 35 | `mp4`, `mkv` |
| `libsvtav1` | `2` (slowest) to `9` | 18 to 50 | `mp4`, `mkv` |
| `libvpx-vp9` | `0` (slowest) to `5`: `-cpu-used` at the `good` deadline | 15 to 50 | `mkv` |

CRF values of different encoders are not comparable. Hardware encoders are not supported.

### Estimated output size

While a job is `TRANSCODING`, `estimated_size_bytes` is the likely size of the result. It is `null` until the
first segment is finished and is updated with each one. The video of the finished segments is scaled up to all
frames, and the audio and kept streams, which are complete after the split, are added.

It is an estimate: CRF encoding spends more bytes on some scenes than on others, so it can be far off while few
segments are done. It is `null` in every other status, and a video copy has none.

### Streams that already match

A stream that is already in the requested codec is copied instead of encoded, for example HEVC video when
`libx265` is requested. Video is decided when the upload is verified, audio for each stream on its own. A copy
keeps the source's bit rate and quality: `preset`, `crf` and the audio bit rate do not apply to it. The status
shows `video_copied`.

A stream that an edit list cuts, as in a file trimmed without re-encoding, is encoded even if its codec matches,
because a copy could bring the hidden part back. For video that means any hidden frame, for audio more than
`DURATION_TOLERANCE_MS`; the priming at the start of ordinary AAC audio is shorter.

To encode everything as requested, for example to make a large HEVC file smaller, add `"force": true` to
`output`. It is optional and `false` by default.

The upload's answer is sent while the file is still being verified, so its `eta_seconds` can assume an encode
that will not happen. A video copy has no ETA.

### Choosing `keep`

| source has | `mp4` | `mkv` |
|---|---|---|
| text subtitles | converted to `mov_text`, styling is lost | kept (`mov_text` becomes ASS) |
| bitmap subtitles (PGS, VobSub, DVB), font attachments | fails | kept |
| cover art | kept, unless there are also custom global tags | kept |
| timecode and other data tracks (common in camera files) | fails | fails |
| chapters, language, track titles, tags | kept | kept |

## Configuration

Environment variables. Invalid values stop startup.

| variable | default | meaning |
|---|---|---|
| `SIGNING_SECRET` | required | HMAC key for signed URLs, at least 32 bytes |
| `STORAGE_DIR` | required | uploads, segments and outputs |
| `SQLITE_PATH` | `${STORAGE_DIR}/transcode.db` | database file; keep it on local disk |
| `PORT` | 8080 | HTTP port |
| `MAX_QUEUE_SIZE` | 10 | jobs from reservation to finish; further `POST`s get `503` |
| `UPLOAD_WINDOW_SECONDS` | 86400 | time to complete an upload |
| `DEFAULT_RETENTION_SECONDS` | 86400 | download window when the client names none |
| `RETENTION_MIN_SECONDS` | 3600 | shortest `retention` a client may ask for |
| `RETENTION_MAX_SECONDS` | 604800 | longest `retention` a client may ask for |
| `EXPIRED_GRACE_SECONDS` | 3600 | how long an expired upload still answers `EXPIRED` |
| `MAX_FILE_BYTES` | 68719476736 (64 GiB) | largest accepted upload |
| `DISK_RESERVE_FACTOR` | 3.0 | disk reserved per job, as a multiple of the upload size (at least 1) |
| `DEFAULT_AUDIO_BITRATE_KBPS` | 192 | bit rate of each encoded audio stream |
| `SEGMENT_SECONDS` | 180 | target segment length |
| `CONCURRENT_SEGMENTS` | 0 (automatic) | segments encoded at once |
| `THREADS_PER_SEGMENT` | 0 (automatic) | encoder threads per segment |
| `BENCHMARK_ENABLED` | `true` | measure encoding speed at startup when the setup has changed |
| `BENCHMARK_TIMEOUT_SECONDS` | 120 | limit for one benchmark encode; a preset that exceeds it gets no estimate |
| `SEGMENT_MAX_ATTEMPTS` | 3 | attempts before a segment fails the job |
| `STALL_TIMEOUT_SECONDS` | 600 | kill ffmpeg after this long without progress |
| `FFMPEG_TIMEOUT_SECONDS` | 86400 | hard limit for any one ffmpeg run; a segment gets at least 20 s per frame |
| `FFPROBE_TIMEOUT_SECONDS` | 120 | limit for reading a file's headers |
| `VERIFY_CONCURRENCY` | 2 | uploads hashed at the same time |
| `SWEEP_INTERVAL_SECONDS` | 60 | how often expired jobs and orphaned files are removed |
| `X265_CRF_MIN`, `X265_CRF_MAX` | 18, 35 | accepted libx265 CRF range |
| `X264_CRF_MIN`, `X264_CRF_MAX` | 18, 35 | accepted libx264 CRF range |
| `SVTAV1_CRF_MIN`, `SVTAV1_CRF_MAX` | 18, 50 | accepted SVT-AV1 CRF range |
| `VP9_CRF_MIN`, `VP9_CRF_MAX` | 15, 50 | accepted VP9 CRF range |
| `INPUT_FORMATS` | `mov,matroska,mpegts` | ffmpeg demuxers allowed for uploads |
| `TIMESTAMP_TOLERANCE_MS` | 2 | verification: allowed error of the last frame's timestamp |
| `DURATION_TOLERANCE_MS` | 250 | verification: allowed error of an audio stream's duration |
| `FFMPEG_HOME` | set by `start.sh` | directory with `bin/ffmpeg` and `bin/ffprobe` |
| `LOG_FORMAT` | `ecs` | structured log format: `ecs`, `logstash` or `gelf` |
| `SERVER_FORWARD_HEADERS_STRATEGY` | unset | set to `native` behind a proxy, so that signed URLs use its address |

**Do not add playlist or script demuxers** (`hls`, `concat`, ...) to `INPUT_FORMATS`: they let an uploaded file
read other files.

## Sizing

Jobs run one at a time. Unless configured, a segment gets up to 4 threads and as many segments run at once as
the processors allow (16 processors: 4 segments of 4 threads), respecting a container's CPU limit. Memory is not
taken into account; on a machine with many processors and little memory, lower `CONCURRENT_SEGMENTS`.

Each server measures its own speed for ETA estimates. When ffmpeg's version output, the processor, the layout
or the offered presets differ from the last measurement, startup encodes a short 720p clip with every preset
before the service answers. That took under 5 minutes for 32 presets on an 8-core Ryzen 7 5700X, mostly for the
slow VP9 presets; other starts spent about 2 seconds on the scan. The values are rough: larger resolutions are
derived from 720p by pixel count, and finished segments correct them. With your own ffmpeg, a library
upgrade that leaves `ffmpeg -version` unchanged goes unnoticed; to measure again, run
`sqlite3 "$SQLITE_PATH" "DELETE FROM benchmark"` and restart.

## Operations

- **Health:** `GET /actuator/health`. **Metrics:** `GET /actuator/metrics/{name}` with `transcode.queue.size`,
  `transcode.job.active`, `transcode.segments.done`, `transcode.segments.total`, `transcode.disk.reserved`,
  `transcode.disk.free`.
- **Logs** are structured JSON on stdout; lines about a job carry `jobId`.
- **Failures:** the end of ffmpeg's error output is in the job row:
  `sqlite3 "$SQLITE_PATH" "SELECT error_code, error_log FROM jobs WHERE id = '<id>'"`.
- **Restarts:** safe at any time. Finished segments are not encoded again; an interrupted split, merge or
  verification is repeated. After `kill -9`, an ffmpeg process can outlive the service; run it under a
  supervisor that kills the whole process group (systemd and containers do).
- **Cleanup:** files in the storage directories that are named after a job id and belong to no job are deleted.
  Do not point a fresh database at a directory with outputs you want to keep.
- Rows of `FAILED` jobs are kept, so that their status stays available.

## Security

- Ids are random UUIDv4. Whoever knows a job id can read its status, including the download URL.
  `GET /v1/transcodes` lists the ids of all queued jobs, so **everyone who can reach the service can download
  their results**.
- Upload and download URLs are signed with HMAC-SHA256 and expire.
- ffmpeg and ffprobe get argument lists (no shell), `-nostdin`, an almost empty environment, a protocol
  whitelist of `file`, a demuxer whitelist, and hard and stall timeouts. No client string becomes an argument:
  options come from fixed lists, and text taken from the uploaded file reaches ffmpeg in a metadata file.
- A malicious file can still attack a decoder or exhaust memory. Contain the process.
- Install the service so that its user cannot write to `start.sh`, the jar, `JAVA_HOME` or `FFMPEG_HOME`.

### Running in a container

```sh
SIGNING_SECRET="$(openssl rand -base64 48)" docker compose -f deploy/compose.yaml up --build
```

[deploy/compose.yaml](deploy/compose.yaml) runs the service as an unprivileged user with a read-only root file
system, no capabilities, CPU, memory and process limits, and **only an internal network, so it has no way out**.
A small nginx proxy publishes the API on `127.0.0.1:8080` (`LISTEN_ADDRESS`) and hides the actuator endpoints.

**The image and the compose file have not been built or run.** They use Debian, while the tests ran
on another distribution. Run a few representative files through the container before relying on it.

## Tests

```sh
./gradlew test
```

The tests use the pinned Java runtime and ffmpeg. They need Linux x86_64, `/bin/sh` and loopback networking.

## Known limitations

- **Java 21 to 23 and virtual threads** (not the pinned runtime): a thread that blocks inside a `synchronized` block pins its carrier, and a
  burst of such blocks can deadlock the JVM. One case was found and removed during development. Java 24 and newer
  do not pin in this situation, so prefer them if you set `JAVA_HOME` yourself.
- A source with few safe keyframes (some open-GOP material) yields few, long segments, which limits parallelism.
- Verification is strict: a damaged file whose frames cannot all be decoded fails instead of producing a
  slightly shorter output.
- Not handled: AVI (not in the default `INPUT_FORMATS`), video without timestamps on every packet, edit lists
  that hide frames in the middle of a file. Field-coded interlaced H.264 and Dolby Vision are untested and may
  fail.
- Display rotation is preserved; mirrored display matrices are not.
- A client that trickles an upload very slowly keeps its job open, even past the deadline.

## License

Copyright 2026 knighthat. Licensed under the [Apache License, Version 2.0](LICENSE).

That covers this project's own code. What the build puts beside it or inside the jar keeps its own license: the
pinned [ffmpeg](#ffmpeg) is under the GPL, the Java runtime's terms are in `dist/jre/legal`, and each bundled
library has its own.
