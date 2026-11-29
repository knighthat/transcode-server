#!/bin/sh
# Starts the server. Settings are environment variables, see the README. Arguments are passed to the server.
#
#   FFMPEG_HOME  directory with bin/ffmpeg and bin/ffprobe; default: the ffmpeg next to this script
#   JAVA_HOME    Java to run with, 21 or newer; default: the runtime next to this script
#   JAVA_OPTS    options for the JVM, separated by spaces
set -eu

here=$(dirname -- "$(readlink -f -- "$0")")
export FFMPEG_HOME="${FFMPEG_HOME:-$here/ffmpeg}"
export JAVA_HOME="${JAVA_HOME:-$here/jre}"

# exec, so that signals reach the server; JAVA_OPTS is split into words on purpose.
set -f
exec "$JAVA_HOME/bin/java" ${JAVA_OPTS:-} -jar "$here/transcode-server/transcode-server.jar" "$@"
