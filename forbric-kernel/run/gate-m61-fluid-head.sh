#!/usr/bin/env bash
# M61: fabric-block-api's and Create Fly's cancellable HEAD handlers on vanilla's LiquidBlock.shouldSpreadLiquid, the
# gate's own Fabric capture probe (a reaction inside that method, at its first setBlockAndUpdate, with the method's
# locals captured -- a nether mod's blue obsidian's shape), and NeoForge's BlockEvent.FluidPlaceBlockEvent all run on a
# neighbour change too, once, where native Fabric / NeoForge run them -- run/compat/fluid-head-gate.py (canary/fluidhead,
# canary/fluidhead/capture) wired into the gate list (D61).
#
# NeoForge's onPlace asks vanilla's shouldSpreadLiquid, its neighborChanged asks NeoForge's fluid interaction registry,
# so without MixinFluidReactionAdapter (-Dforbric.fluidReactionNeighbourChange) the handlers run on placement alone; it
# asks vanilla's method again there (the replay) and post-Mixin routes vanilla's reaction placements in shouldSpreadLiquid
# through EventHooks.fireFluidPlaceBlockEvent. Because Create Fly's HEAD injector handles lava + water in its own
# registry before fabric-block-api's veto and before vanilla's setBlockAndUpdate (verified on native Fabric 0.19.5), the
# driver runs five servers on GATE_PORT..GATE_PORT+4:
#   - vanilla+capture world (fabric-api + capture probe): off (4/8), replay-off (7/8, failing only neighbor.capture.reaction),
#     fixed (8/8, strict, including FluidPlaceBlockEvent count and state override);
#   - Create Fly world (fabric-api + Create Fly): create-off (4/6), create-fixed (6/6, strict, matching native Fabric HEAD order).
#
# Inputs (each overridable, none downloaded): fabric-api 0.161.0+26.2 (fabric-block-api 3.1.0, the first with the veto)
# and Create Fly, from the compatibility inputs this tree's build/ links to.
# GATE-PARALLEL: mem=3500
set -uo pipefail
GATE_PORT="${GATE_PORT:-25656}"
. "$(cd "$(dirname "$0")" && pwd)/lib.sh"
FAPI="${M61_FABRIC_API:-$BUILD/purefabric-2026-10-03/mods/fabric-api-0.161.0+26.2.jar}"
CREATE="${M61_CREATE:-$BUILD/compat-inputs/create-fly/create-fly.jar}"
RESULTS="$BUILD/verification/m61-fluid-head"
OUT="$RESULTS/run-$(date +%Y%m%d-%H%M%S)-$$"
LOG="$OUT.log"
mkdir -p "$RESULTS"

step "inputs"
for input in "$FAPI" "$CREATE"; do
  if [ -f "$input" ]; then echo "[kernel] PASS input present: $input"
  else echo "[kernel] FAIL input missing: $input (set M61_FABRIC_API / M61_CREATE)"; exit 1; fi
done

step "fluid-head-gate.py: off, replay-off, fixed (vanilla+capture), then create-off, create-fixed"
rc=0
GATE_PORT="$GATE_PORT" python3 "$KERNEL/run/compat/fluid-head-gate.py" --fabric-api "$FAPI" --create "$CREATE" \
  --staged-root "$RUN_OLD" --output "$OUT" > "$LOG" 2>&1 || rc=$?
cat "$LOG"
for phase in off replay-off fixed create-off create-fixed; do port_was_free "$OUT/$phase/console.log"; done
if [ "$rc" -eq 0 ]; then echo "[kernel] PASS the driver accepted all runs (exit 0)"
else echo "[kernel] FAIL the driver stopped with exit $rc — see $LOG"; FAIL=1; fi
check_exactly "off passed exactly the four placement and NeoForge-event cases and wrapped nothing" "^off: 4/8 cases passed, wraps \[\], replays \[\]$" "$LOG" 1
check_exactly "replay-off failed only the captured reaction on a neighbour change" "^replay-off: 7/8 cases passed, wraps \[.*\], replays \[\]$" "$LOG" 1
check_exactly "fixed passed all eight vanilla+capture+event cases with the replay alone" "^fixed: 8/8 cases passed, wraps \[\], replays \[.*LiquidBlockCaptureMixin.*\]$" "$LOG" 1
check_exactly "create-off failed only the two Create/veto neighbour-change cases and wrapped nothing" "^create-off: 4/6 cases passed, wraps \[\], replays \[\]$" "$LOG" 1
check_exactly "create-fixed passed all six Create Fly cases with the replay alone" "^create-fixed: 6/6 cases passed, wraps \[\], replays \[.*com\.zurrtum\.create\.mixin\.LiquidBlockMixin.*\]$" "$LOG" 1
check "the driver's verdict" "^fluid-head gate: PASS$" "$LOG"

if [ "$FAIL" -eq 0 ]; then
  echo "[kernel] ✅ M61 FLUID HEAD GATE GREEN — 8/8 vanilla+capture+event fixed (4/8 off, 7/8 replay-off), 6/6 Create Fly fixed (4/6 create-off)"
else
  echo "[kernel] ❌ M61 GATE RED — $OUT"
fi
exit "$FAIL"
