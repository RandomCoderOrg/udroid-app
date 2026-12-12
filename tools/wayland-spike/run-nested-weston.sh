#!/usr/bin/env bash
# Phase 0 nested-Weston spike for the Wayland runtime plan.
# Run INSIDE the PRoot guest, with the uDroid X11 display active.
# See docs/graphics/WAYLAND_RUNTIME_PLAN.md.
set -uo pipefail

WIDTH=${WIDTH:-1280}
HEIGHT=${HEIGHT:-720}
SOCKET=${SOCKET:-wayland-udroid-spike}
OUT=${OUT:-${TMPDIR:-/tmp}/udroid-wayland-spike-$(date +%Y%m%dT%H%M%S)}
TIMEOUT=${TIMEOUT:-15}
XDG_RUNTIME_DIR=${XDG_RUNTIME_DIR:-/tmp/udroid-wayland-spike-runtime}

log() { printf '== %s\n' "$*"; }
fail() { printf 'FAIL: %s\n' "$*" >&2; FAILED=$((FAILED + 1)); }
skip() { printf 'skip: %s\n' "$*"; SKIPPED=$((SKIPPED + 1)); }

FAILED=0
SKIPPED=0
WESTON_PID=

cleanup() {
    if [[ -n "$WESTON_PID" ]] && kill -0 "$WESTON_PID" 2>/dev/null; then
        kill "$WESTON_PID" 2>/dev/null
        wait "$WESTON_PID" 2>/dev/null
    fi
}
trap cleanup EXIT

require() {
    command -v "$1" >/dev/null 2>&1 || {
        printf 'missing required tool: %s\n' "$1" >&2
        exit 2
    }
}

require weston
require timeout

[[ -n "${DISPLAY:-}" ]] || {
    printf 'DISPLAY is unset; start the uDroid X11 session first\n' >&2
    exit 2
}

mkdir -p "$OUT" "$XDG_RUNTIME_DIR"
chmod 700 "$XDG_RUNTIME_DIR"
export XDG_RUNTIME_DIR
rm -f "$XDG_RUNTIME_DIR/$SOCKET" "$XDG_RUNTIME_DIR/$SOCKET.lock"

log "output directory: $OUT"
log "starting Weston on X11 at ${WIDTH}x${HEIGHT} (socket $SOCKET)"

weston \
    --backend=x11-backend.so \
    --width="$WIDTH" \
    --height="$HEIGHT" \
    --socket="$SOCKET" \
    --idle-time=0 \
    --no-config \
    >"$OUT/weston.log" 2>&1 &
WESTON_PID=$!

for _ in $(seq 1 100); do
    [[ -S "$XDG_RUNTIME_DIR/$SOCKET" ]] && break
    kill -0 "$WESTON_PID" 2>/dev/null || {
        printf 'Weston exited before creating its socket\n' >&2
        tail -40 "$OUT/weston.log" >&2
        exit 1
    }
    sleep 0.1
done

[[ -S "$XDG_RUNTIME_DIR/$SOCKET" ]] || {
    printf 'Weston socket did not appear\n' >&2
    exit 1
}

export WAYLAND_DISPLAY="$SOCKET"
log "WAYLAND_DISPLAY=$WAYLAND_DISPLAY"

# run_case <name> <required|optional> <command...>
run_case() {
    local name=$1
    local mode=$2
    shift 2
    if ! command -v "$1" >/dev/null 2>&1; then
        skip "$name ($1 not installed)"
        return
    fi
    log "$name: $*"
    (
        export WAYLAND_DEBUG=${WAYLAND_DEBUG:-0}
        timeout "$TIMEOUT" "$@"
    ) >"$OUT/$name.log" 2>&1
    local status=$?
    # 124 is an expected timeout for applications that loop forever.
    if [[ $status -eq 0 || $status -eq 124 ]]; then
        printf 'ok: %s\n' "$name"
    elif [[ $mode == optional ]]; then
        skip "$name (exit $status, see $OUT/$name.log)"
    else
        fail "$name (exit $status, see $OUT/$name.log)"
    fi
}

run_case wayland-info required wayland-info
run_case simple-egl required weston-simple-egl
run_case dmabuf-egl required weston-simple-dmabuf-egl
run_case vkcube required vkcube --wsi wayland --c 300
run_case glmark2 required glmark2-es2-wayland -b :duration=5
run_case mpv optional mpv --no-config --vo=gpu --gpu-context=wayland \
    --frames=120 --really-quiet "av://lavfi:testsrc2=size=${WIDTH}x${HEIGHT}:rate=60"

if command -v weston-info >/dev/null 2>&1; then
    run_case weston-info optional weston-info
fi

# Restart the compositor and confirm clients can reconnect.
log "restarting Weston to test client reconnect"
kill "$WESTON_PID" 2>/dev/null
wait "$WESTON_PID" 2>/dev/null
WESTON_PID=
weston \
    --backend=x11-backend.so \
    --width="$WIDTH" \
    --height="$HEIGHT" \
    --socket="$SOCKET" \
    --idle-time=0 \
    --no-config \
    >>"$OUT/weston.log" 2>&1 &
WESTON_PID=$!
for _ in $(seq 1 100); do
    [[ -S "$XDG_RUNTIME_DIR/$SOCKET" ]] && break
    sleep 0.1
done
run_case reconnect required wayland-info

printf '\n== summary: %d failed, %d skipped, logs in %s\n' \
    "$FAILED" "$SKIPPED" "$OUT"
printf '== Weston log tail:\n'
tail -20 "$OUT/weston.log"

[[ $FAILED -eq 0 ]]
