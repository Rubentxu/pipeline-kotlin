#!/usr/bin/env bash
# gate-lock.sh — run one order holding the machine's gate lock.
#
# WHY: two heavy gates on one machine — this gate and another repository's —
# used to measure a busy machine and call the result a verdict about the
# tree. The lock serializes whole gates: a gate waits for its turn, and a
# red means the code again. Class-level inner-loop runs do not take it.
#
# The lock file lives outside every worktree (same default path as the
# other repository's copy of this tool, so both gates contend for one
# lock): the kernel releases an flock when its holder dies, descriptor
# included, so a killed holder never leaves the lock taken. The wait is
# measured apart from the order's own time and, when GATE_LOCK_WAIT_FILE
# or GATE_LOCK_HOLD_FILE is set, written there as one integer line.
#
# This file is a second copy of a shared contract — same lock path, same
# exit codes, same wait reporting — and the copies are kept in step by
# hand: changing the semantics here without changing the other copy
# silently un-serializes the gates again.
#
# It never runs unlocked: without flock, or when the lock file cannot be
# opened, the order does not run and the exit is 2. Bad usage exits 1.
# Any other exit is the order's own, propagated.
#
#   scripts/gate-lock.sh [--] ORDEN [ARGS...]
#   scripts/gate-lock.sh --self-test

set -euo pipefail

refuse() { echo "gate-lock: me niego — $*" >&2; exit 1; }
cannot_measure() { echo "gate-lock: no pude medir — $*" >&2; exit 2; }

SELF_DIR=""
trap 'if [ -n "$SELF_DIR" ]; then /usr/bin/rm -rf "$SELF_DIR" >/dev/null 2>&1 || true; fi' EXIT

await_line() {
  local deadline=$(( $(date +%s) + $3 ))
  while [ "$(date +%s)" -lt "$deadline" ]; do
    grep -q "$2" "$1" 2>/dev/null && return 0
    sleep 0.2
  done
  return 1
}

self_test() {
  local self failures=0 started
  self="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)/$(basename "${BASH_SOURCE[0]}")"
  SELF_DIR="$(mktemp -d "${TMPDIR:-/tmp}/gate-lock-self.XXXXXX")"
  local dir="$SELF_DIR"
  started=$(date +%s)

  # Without flock nothing runs: exit 2 and no sentinel.
  local sentinel noflock_code=0
  sentinel="$dir/sentinel"
  env PATH="$dir/no-such-bin" GATE_LOCK_FILE="$dir/lock" \
    /bin/bash "$self" /bin/touch "$sentinel" >"$dir/noflock.out" 2>"$dir/noflock.err" || noflock_code=$?
  [ "$noflock_code" -eq 2 ] || { echo "  FALLA: sin flock salió $noflock_code y 2 esperaba"; failures=$((failures+1)); }
  [ ! -e "$sentinel" ] || { echo "  FALLA: sin flock la orden corrió igual"; failures=$((failures+1)); }

  # Two real processes serialize; the second's measured wait covers the
  # first one's remaining hold.
  GATE_LOCK_FILE="$dir/lock" /bin/bash "$self" sleep 3 >"$dir/holder.out" 2>"$dir/holder.err" &
  local holder=$!
  await_line "$dir/holder.err" "candado tomado" 15 || { echo "  FALLA: el primero no tomó el candado"; failures=$((failures+1)); }
  local waited=0 held=0 second_code=0
  GATE_LOCK_FILE="$dir/lock" GATE_LOCK_WAIT_FILE="$dir/second.wait" GATE_LOCK_HOLD_FILE="$dir/second.hold" \
    /bin/bash "$self" true >"$dir/second.out" 2>"$dir/second.err" &
  local second=$!
  wait "$second" || second_code=$?
  [ "$second_code" -eq 0 ] || { echo "  FALLA: el segundo salió $second_code"; failures=$((failures+1)); }
  read -r waited <"$dir/second.wait" 2>/dev/null || waited=0
  read -r held <"$dir/second.hold" 2>/dev/null || held=0
  [ "$waited" -ge 2 ] || { echo "  FALLA: el segundo esperó ${waited}s con 3 s de ocupación ajena"; failures=$((failures+1)); }
  [ "$held" -le 2 ] || { echo "  FALLA: true ocupó ${held}s y 2 o menos esperaba"; failures=$((failures+1)); }
  wait "$holder" || true

  # A holder killed at SIGKILL leaves the lock free for the next one.
  GATE_LOCK_FILE="$dir/lock" /bin/bash "$self" sleep 60 >"$dir/victim.out" 2>"$dir/victim.err" &
  local victim=$!
  await_line "$dir/victim.err" "candado tomado" 15 || { echo "  FALLA: la víctima no tomó el candado"; failures=$((failures+1)); }
  kill -9 "$victim"; wait "$victim" || true
  pkill -9 -P "$victim" 2>/dev/null || true
  GATE_LOCK_FILE="$dir/lock" /bin/bash "$self" true >"$dir/after.out" 2>"$dir/after.err" &
  local after=$!
  await_line "$dir/after.err" "candado tomado" 15 || { echo "  FALLA: tras la muerte el candado siguió tomado"; failures=$((failures+1)); }
  wait "$after" || { echo "  FALLA: el siguiente falló tras tomar el candado"; failures=$((failures+1)); }

  # Bad usage is refused with 1.
  local misuse_code=0
  GATE_LOCK_FILE="$dir/lock" /bin/bash "$self" >"$dir/misuse.out" 2>"$dir/misuse.err" || misuse_code=$?
  [ "$misuse_code" -eq 1 ] || { echo "  FALLA: el mal uso salió $misuse_code y 1 esperaba"; failures=$((failures+1)); }

  if [ "$failures" -ne 0 ]; then
    echo "gate-lock: self-test NO certificado — $failures aserciones fallaron."
    return 3
  fi
  echo "gate-lock: self-test certificado — sin flock no corre (2), dos procesos se serializan (espera ${waited}s, ocupación ${held}s), el que muere suelta el candado y el mal uso se niega (1) — $(($(date +%s) - started)) s."
  return 0
}

if [ "${1:-}" = "--self-test" ]; then
  self_test
  exit $?
fi

[ $# -ge 1 ] || refuse "no hay ninguna orden que correr bajo el candado"
[ "$1" = "--" ] && shift

command -v flock >/dev/null 2>&1 ||
  cannot_measure "no hay flock en PATH; sin candado la orden no se ejecuta"

LOCK_FILE="${GATE_LOCK_FILE:-${XDG_RUNTIME_DIR:-/tmp}/pipelinek/gate.lock}"
mkdir -p "$(dirname "$LOCK_FILE")" 2>/dev/null ||
  cannot_measure "no se pudo crear el directorio del candado ($(dirname "$LOCK_FILE"))"
( : >>"$LOCK_FILE" ) 2>/dev/null ||
  cannot_measure "no se pudo abrir el fichero del candado ($LOCK_FILE)"

exec 9>>"$LOCK_FILE"

lock_started=$(date +%s)
if ! flock -n 9; then
  echo "gate-lock: el candado está tomado ($LOCK_FILE); espero — el kernel lo suelta si su titular muere" >&2
  flock 9
fi
waited=$(( $(date +%s) - lock_started ))
if [ -n "${GATE_LOCK_WAIT_FILE:-}" ]; then
  printf '%s\n' "$waited" >"$GATE_LOCK_WAIT_FILE" 2>/dev/null ||
    echo "gate-lock: la espera (${waited}s) no cupo en $GATE_LOCK_WAIT_FILE" >&2
fi
echo "gate-lock: candado tomado tras ${waited}s de espera" >&2

order_started=$(date +%s)
code=0
"$@" 9>&- || code=$?
held=$(( $(date +%s) - order_started ))
if [ -n "${GATE_LOCK_HOLD_FILE:-}" ]; then
  printf '%s\n' "$held" >"$GATE_LOCK_HOLD_FILE" 2>/dev/null ||
    echo "gate-lock: la ocupación (${held}s) no cupo en $GATE_LOCK_HOLD_FILE" >&2
fi
echo "gate-lock: candado liberado — la orden tardó ${held}s y la espera costó ${waited}s" >&2

exit "$code"
