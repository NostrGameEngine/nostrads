#!/bin/bash
set -euo pipefail

umask 077
java_command=(
    java
    -Dsaferalloc.native.override=/app/native/libsaferalloc.so
    -Dorg.sqlite.lib.path=/app/native
    -Dorg.sqlite.lib.name=libsqlitejdbc.so
    -jar /app/nostrads-delegate.jar "$@"
)
if [[ -z "${TUNNEL_TOKEN:-}" && -z "${TUNNEL_TOKEN_FILE:-}" ]]; then
    exec "${java_command[@]}"
fi

# Both processes share one container; stop the other child if either service exits.
env -u TUNNEL_TOKEN -u TUNNEL_TOKEN_FILE "${java_command[@]}" &
delegate_pid=$!
cloudflared tunnel --no-autoupdate run &
tunnel_pid=$!

stop_services() {
    kill -TERM "$delegate_pid" "$tunnel_pid" 2>/dev/null || true
    wait "$delegate_pid" "$tunnel_pid" 2>/dev/null || true
}
trap stop_services EXIT
trap 'exit 143' TERM
trap 'exit 130' INT
set +e
wait -n "$delegate_pid" "$tunnel_pid"
status=$?
set -e
if [[ "$status" == 0 ]]; then status=1; fi
exit "$status"
