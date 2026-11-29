#!/bin/sh
# Starts the server. Settings are environment variables, see the README. They can also be put in a file named
# .env next to this script, see .env.example. Arguments are passed to the server.
#
#   ENV_FILE     settings file to read instead of that .env
#   FFMPEG_HOME  directory with bin/ffmpeg and bin/ffprobe; default: the ffmpeg next to this script
#   JAVA_HOME    Java to run with, 21 or newer; default: the runtime next to this script
#   JAVA_OPTS    options for the JVM, separated by spaces
set -eu

here=$(dirname -- "$(readlink -f -- "$0")")

# Reads NAME=value lines. Values are taken literally: they are not run, expanded or unquoted. A variable that is
# already set in the environment wins over the file.
load_env() {
    while IFS= read -r line || [ -n "$line" ]; do
        case $line in
            '' | '#'*) continue ;;
        esac
        name=${line%%=*}
        case $name in
            "$line" | '' | [0-9]* | *[!A-Za-z0-9_]*)
                # The line itself is not printed: it may hold a secret.
                echo "$1: expected NAME=value, a comment or an empty line" >&2
                exit 1
                ;;
        esac
        printenv "$name" >/dev/null || export "$name=${line#*=}"
    done <"$1"
}

if [ -n "${ENV_FILE:-}" ]; then
    # A file that was asked for must exist.
    load_env "$ENV_FILE"
elif [ -f "$here/.env" ]; then
    load_env "$here/.env"
fi

export FFMPEG_HOME="${FFMPEG_HOME:-$here/ffmpeg}"
export JAVA_HOME="${JAVA_HOME:-$here/jre}"

# exec, so that signals reach the server; JAVA_OPTS is split into words on purpose.
set -f
exec "$JAVA_HOME/bin/java" ${JAVA_OPTS:-} -jar "$here/transcode-server/transcode-server.jar" "$@"
