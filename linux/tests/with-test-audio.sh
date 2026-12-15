#!/usr/bin/env bash
# Requires pulseaudio and pactl. No hardware modules or default server.
set -eu
dir=$(mktemp -d)
export HOME="$dir" XDG_RUNTIME_DIR="$dir" PULSE_RUNTIME_PATH="$dir"
export PULSE_SERVER="unix:$dir/native" LC_ALL=C
pulseaudio -n --daemonize=no --use-pid-file=no --exit-idle-time=-1 \
    -L "module-native-protocol-unix socket=$dir/native" \
    -L "module-null-sink sink_name=other channels=2" &
server=$!
trap 'kill "$server" 2>/dev/null || true; wait "$server" || true; rm -rf -- "$dir"' EXIT
for _ in {1..100}; do
    if pactl info >/dev/null 2>&1; then
        dbus-run-session -- "$1"
        exit
    fi
    sleep 0.05
done
echo "Test audio server did not start" >&2
exit 1
