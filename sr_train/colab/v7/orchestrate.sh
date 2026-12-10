#!/usr/bin/env bash
# Local loop for the v7 Colab runs (sr_train/PLAN_V7.md). Colab reclaims a VM left ~20 min
# without an exec, and drops long execs: so one short status exec every 4 min, and every
# third round pull the new checkpoints (+ the newest training state, for a resume on a new
# VM). Strictly one colab call at a time — while this runs, make no other colab call.
# Writes $OUT/status.log (watch_v7.sh shows it) and $OUT/ckpt/<tag>/. Stop: touch $OUT/stop.
# A one-off for the VM (start training, start the eval): put it in $OUT/todo.py; it runs
# once, after a status poll that shows the setup done.
S=${S:-v7sr}; OUT=${OUT:-$HOME/.cache/mv_work/v7}; C=$HOME/.local/bin/colab
HERE=$(dirname "$(readlink -f "$0")")
TAGS=${TAGS:-"f96c12 f80c16 f64c24"}
EXP=/content/Real-ESRGAN/experiments
q() { grep -v "update\|new version\|silence" ; }
mkdir -p "$OUT/ckpt"; rm -f "$OUT/stop"
fails=0; n=0
while [ ! -f "$OUT/stop" ]; do
  ts=$(date +%H:%M)
  out=$(timeout 180 "$C" exec -s "$S" -f "$HERE/vm_status.py" 2>&1 | q)
  if echo "$out" | grep -q "^setup:"; then
    fails=0; { echo "== $ts"; echo "$out" | grep -v "^\s*$"; } >> "$OUT/status.log"
  else
    fails=$((fails+1)); echo "== $ts poll FAILED ($fails in a row): $(echo "$out" | tail -1)" >> "$OUT/status.log"
  fi
  # a queued one-off (vm_* launchers): $OUT/todo.py, run once the VM setup is done
  if [ -f "$OUT/todo.py" ] && echo "$out" | grep -q "^setup: SETUP DONE"; then
    r=$(timeout 180 "$C" exec -s "$S" --timeout 120 -f "$OUT/todo.py" 2>&1 | q)
    echo "   todo: $(echo "$r" | tail -4 | tr '\n' ' ')" >> "$OUT/status.log"
    mv "$OUT/todo.py" "$OUT/todo.done.$(date +%H%M%S).py"
  fi
  n=$((n+1))
  if [ $((n % 3)) -eq 0 ] && [ $fails -eq 0 ]; then
    for t in $TAGS; do
      mkdir -p "$OUT/ckpt/$t"
      have=$(timeout 120 "$C" ls -s "$S" "$EXP/thermal_v7_$t/models" 2>&1 | grep -o "net_g_[0-9]*\.pth" | sort -u)
      for f in $have; do
        [ -s "$OUT/ckpt/$t/$f" ] && continue
        timeout 300 "$C" download -s "$S" "$EXP/thermal_v7_$t/models/$f" "$OUT/ckpt/$t/$f" > /dev/null 2>&1 \
          && echo "   pulled $t/$f" >> "$OUT/status.log"
        st=${f#net_g_}; st=${st%.pth}.state
        timeout 300 "$C" download -s "$S" "$EXP/thermal_v7_$t/training_states/$st" "$OUT/ckpt/$t/$st" > /dev/null 2>&1
      done
    done
  fi
  [ $fails -ge 3 ] && echo "== $ts VM unreachable 3 times — resume on a new VM (PLAN_V7.md)" >> "$OUT/status.log"
  for i in $(seq 24); do [ -f "$OUT/stop" ] && break; sleep 10; done
done
echo "== $(date +%H:%M) orchestrator stopped" >> "$OUT/status.log"
