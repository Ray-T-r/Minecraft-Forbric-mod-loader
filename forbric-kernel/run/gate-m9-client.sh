#!/usr/bin/env bash
# M9 gate — the CLIENT half. A Fabric + NeoForge instance must reach a rendered world and leave it cleanly.
#
# Every client fix in this kernel was verified by launching the game and reading the log by hand, so none of them
# was protected against the next change. This gate is that protection: it drives a real client into a real world
# with -Dforbric.clientSmoke, then asserts the absence of each failure that has actually cost a world load here.
# Those check_absent lines are the point of the gate — they are a list of bugs, each one paid for.
#
# WHY IT KILLS BY PID. A developer (or a second agent session) may have their own Minecraft client open, and a
# name-matched kill would take it down with no warning and no way to tell whose it was. This gate kills the
# process tree it started and nothing else. The server gates now do the same, via await_server in lib.sh.
#
# The window between disconnect and exit is deliberate. Vanilla's own watchdog logs "Client shutdown from
# post-main" ~15s after main returns if a non-daemon thread is still alive, which is how a leaked mod thread
# announces itself — so the gate waits for the process to end on its own rather than killing it at the disconnect.
# GATE-PARALLEL: clone=client-merged-pack:M9_RUNDIR mem=3000
set -uo pipefail
. "$(cd "$(dirname "$0")" && pwd)/lib.sh"

RUNDIR="${M9_RUNDIR:-$KERNEL/run/client-merged-pack}"
WORLD="${M9_WORLD:-ForbricTest}"
LOG="$BUILD/gate-m9-client-boot.log"
COMPAT_STARTED_NS="$(python3 -c 'import time; print(time.time_ns())')"
mkdir -p "$BUILD"

if [ ! -d "$RUNDIR/saves/$WORLD" ]; then
  echo "[kernel] SKIP-FATAL: no world at $RUNDIR/saves/$WORLD — this gate needs a pre-generated save" >&2
  exit 3
fi
if [ ! -f "$RUNDIR/options.txt" ]; then
  # Without it the accessibility onboarding screen sits in front of --quickPlaySingleplayer and nothing ever loads.
  echo "[kernel] SKIP-FATAL: no $RUNDIR/options.txt — quick-play would be blocked by the onboarding screen" >&2
  exit 3
fi
# The gate writes into its rundir (options.txt, the mip probe, the save), so it refuses the shared fixture itself and
# any link into it: run it on a clone (`cp -c -R "$(cd run/client-merged-pack && pwd -P)" <dir>`, M9_RUNDIR=<dir>), as
# gates-parallel.py does.
# (After the missing-fixture check, so a machine without the fixture still gets that check's own words, as
# gates-parallel.py expects when it leaves the rundir variable unset; nothing above writes into the rundir.)
refuse_shared_rundir "$RUNDIR"

# SEED A MODIFIER BINDING, every run. A modified key is saved as
# `key_key.jei.toggleOverlay:key.keyboard.o:CONTROL_OR_COMMAND`. On the merged base MinecraftForge's loader handed that
# whole value to vanilla's InputConstants.getKey, which throws on the suffix; Options.load wraps the whole file, so the
# player lost every setting AND the client then SAVED the defaults over the file (this fixture lost three of JEI's that
# way). On NeoForge's base its own Options.processOptions splits ":<modifier>" off before getKey (javap, C5 wave 2), so
# the kernel's repair for it is gone (C5 wave 2b, D73; KeyModifierSplitStagedTest holds every getKey call on the base and
# carrier to a split or colon-free name). The binding is still seeded every run, so the survival checks below (the load,
# and JEI's own bindings, five of them with :SHIFT, written back unchanged) always have a modified key to read.
# M9_KEY_MODIFIER_SEED_BEGIN — the contract test runs this exact step against a fixture options.txt.
python3 - "$RUNDIR/options.txt" <<'PY_SEED' || exit 3
from pathlib import Path
import sys
options = Path(sys.argv[1])
lines = options.read_text(encoding='utf-8').splitlines()
for i, line in enumerate(lines):
    if not line.startswith('key_key.') or ':' not in line:
        continue
    name, _, value = line.partition(':')
    if value.endswith(':CONTROL_OR_COMMAND'):
        break
    lines[i] = f'{name}:{value}:CONTROL_OR_COMMAND'
    options.write_text('\n'.join(lines) + '\n', encoding='utf-8')
    print(f'[kernel] seeded a modifier binding: {lines[i]}')
    break
else:
    raise SystemExit('no key_key.* binding in options.txt to give a modifier to')
PY_SEED
# M9_KEY_MODIFIER_SEED_END
# A NEOFORGE MOD'S SAVED KEY BINDINGS, before the run. JEI's bindings are in this file; the game re-reads options.txt
# after the mods registered their keys and writes the file back whenever an options screen closes (the smoke opens the
# key binds screen). A load that failed would write defaults over it, so the same lines must come back after the run.
JEI_KEYS_BEFORE="$(grep -aE '^key_key\.jei\.' "$RUNDIR/options.txt" | sort)"
OPTIONS_SEEDED="$BUILD/gate-m9-options-seeded.stamp"; sleep 1; : > "$OPTIONS_SEEDED"

# A SPRITE SMALLER THAN THE MIP LEVEL, every run. Vanilla's SpriteLoader lowers an atlas's mip level to fit its
# smallest sprite, and so does NeoForge's (the same bytes). The merged base gated that on MinecraftForge's
# allowMipmapLowering (default false), so such a sprite made the GPU refuse the upload and the client rendered a black
# screen; this pack has none of its own (mipmapLevels:4, every sprite >= 16x16), so the mip checks below could not go red.
# A 0-class Fabric mod with one 8x8 block texture gives them a subject; it is removed again when the gate exits.
MIPPROBE="$RUNDIR/mods/forbric-mipprobe.jar"
trap 'rc=$?; rm -f "$MIPPROBE"; _gate_exit "$rc"' EXIT
python3 - "$MIPPROBE" <<'PY_MIPPROBE' || exit 3
import struct, sys, zipfile, zlib
def chunk(kind, data):
    return struct.pack('>I', len(data)) + kind + data + struct.pack('>I', zlib.crc32(kind + data) & 0xffffffff)
rows = b''.join(b'\x00' + b'\x80\x40\xc0\xff' * 8 for _ in range(8))
png = (b'\x89PNG\r\n\x1a\n' + chunk(b'IHDR', struct.pack('>IIBBBBB', 8, 8, 8, 6, 0, 0, 0))
       + chunk(b'IDAT', zlib.compress(rows)) + chunk(b'IEND', b''))
with zipfile.ZipFile(sys.argv[1], 'w', zipfile.ZIP_DEFLATED) as jar:
    jar.writestr('fabric.mod.json', '{"schemaVersion":1,"id":"forbricmipprobe","version":"1.0.0","name":"Forbric mip probe",'
                 '"description":"One 8x8 block texture: a sprite smaller than the mip level (gate-m9).","environment":"*",'
                 '"depends":{"fabricloader":"*"}}')
    jar.writestr('assets/forbricmipprobe/textures/block/tiny.png', png)
PY_MIPPROBE

kernel_jar
mkdir -p "$RUNDIR/quickPlay"
rm -f "$RUNDIR/logs/latest.log"
# Mixin exports every class it wove (-Dmixin.debug.export=true below) for the full-chain lambda scan at the end; a
# previous run's export must not answer for this one.
rm -rf "$RUNDIR/.mixin.out"
: > "$LOG"

step "launch the client into $WORLD via quick-play ($(ls -1 "$RUNDIR/mods"/*.jar 2>/dev/null | wc -l | tr -d ' ') mods, no compatibility flags)"
# M9_EXTRA_JVM is how the gate's teeth are demonstrated: switch a fix off and this must go RED. Every recipe below was
# re-measured on NeoForge's base in one batch (C5 wave 2, 2026-11-09; each on a fresh clone of the fixture; the same gate
# without a switch was 163 PASS / 0 FAIL). "STRICT stop" means a required mixin (or, for fabricMainInConstructor, a
# required entrypoint) was lost, so this STRICT client stopped at ~60 s before any world: every in-world check went red
# with the named ones, which is the switch working.
#   -Dforbric.keyModifierSuffix is RETIRED (C5 wave 2b, D73): measured off in wave 2, only the repair's own line went red
#                                      ("options.txt loads with modded modifier bindings in it" and JEI's bindings stayed
#                                      green), because NeoForge's Options.processOptions splits ":<modifier>" off before
#                                      InputConstants.getKey. The repair and its line are gone; the merged base's 2 red
#                                      (512c5e9a) included the options-load check, which stays as the survival check.
#   -Dforbric.carrierLanguages=off -> 1 red ("NeoForge's own screens have their text"). The merged base's second red,
#                                      "and MinecraftForge's do too", went with the MinecraftForge carrier in Stage 4.
#   -Dforbric.modDataPacks=off     -> 3 red: "the carrier sits below the mods" (no mod pack above it), "loot-modifier scan
#                                      ran and hid the legacy index" and "and the conditions no source guard owns are still
#                                      judged" (both read mods' own data).
#   -Dforbric.aliasPresenceParity=off -> 2 red ("registry alias parity restored", and "no alias warns that its target is
#                                      missing": 134 such warnings, as C3 counted).
#   -Dforbric.neoRegistrationOrder is RETIRED (K3): RegisterEvent is posted by NeoForge's own GameData.postRegisterEvents,
#                                      which walks NeoForge's registration order itself, so the kernel has no order of its
#                                      own to switch off. Its red (35, measured on the merged base and C4) showed what field
#                                      order costs; "no unbound data component" is the symptom check, and the client's seam
#                                      pair below (C5 wave 2b) replaced the presence check of the method's own line.
#   -Dforbric.lootModifierIndex=off -> 2 red: "no data file fails to parse" names neoforge:global_loot_modifiers again,
#                                      and "loot-modifier scan ran and hid the legacy index" is gone.
#   -Dforbric.blockStateCaches=off -> 1 red ("every block state's cache is computed"). Off, a block a mod
#                                      registered carries an uninitialised cache all run. Vanilla computes it
#                                      lazily, so this is a hot-path repair, not a crash repair — the Lithium
#                                      crash it was once credited with is forbric.registryElementCallbacks, below.
#   -Dforbric.registryElementCallbacks=off  -> 1 red ("a closed block-state walk is instrumented"). Off, a block
#                                      registered after Lithium's one pass (fired from FuelValues.vanillaBurnTimes)
#                                      misses it, and Lithium throws rather than computing a missed state's flags
#                                      later: verified on Windows as "Could not initialize block state flags for
#                                      Block{biomesoplenty:fir_leaves}" during feature placement. In THIS pack the
#                                      pass now fires at world start, after the last registration, so there is no
#                                      late wave for the switch to lose — see the check itself, below.
#                                      The blockstate→id map half is M26's.
#   -Dforbric.splitterPacketContext=off -> 2 red ("NeoForge's splitter encodes in Fabric's packet context",
#                                      and the anchor census noticing a repair that was handed its target and
#                                      declined — which is the switch working, said twice).
#                                      Off, a Fabric codec reading PacketContext.get() from inside NeoForge's
#                                      splitter sees null; with Polymer in the pack that is update_recipes
#                                      failing to encode and the client disconnected at world join.
#   -Dforbric.clientSmokeTooltipEvent=off -> 1 red ("a NeoForge mod can add a line to an item's tooltip"): the smoke
#                                      probe withholds its own NeoForge ItemTooltipEvent listener, so nothing adds the
#                                      line the check counts. The control for the check, not for a repair: the game's
#                                      getTooltipLines posts the event itself.
#   -Dforbric.fabricMainInConstructor=off -> 43 red, a STRICT stop at ~65 s: "Fabric main entrypoints run where Fabric
#                                      runs them", "and not in the pre-Minecraft window", the datapack-declaration pair
#                                      below, "strict compatibility acceptance" and every in-world check. The mains run
#                                      before Minecraft exists, voxy-extra's main reads Minecraft.getInstance().gameDirectory
#                                      and throws a NullPointerException (the gate's CAUGHT line), and STRICT counts
#                                      initialization:entrypoint:main as a required loss. No crash report. (On the merged
#                                      base ClickCrystals killed the client inside Minecraft.<init>; it is not in this pack.)
#   The recipes written beside their checks below, measured in the same batch:
#     guestInjectorPruner=off 3 red; "mixinRetarget=off mixinStubRebind=off" 49 red (STRICT stop; the two rebound lines,
#     the two half-applied absences, the isAir pair); mixinRetarget=off 44 red (STRICT stop; the isAir rebound pair and
#     its half-applied absence, malilib's relay checks); snippetFunnel=off 42 red (STRICT stop; its three checks);
#     widenedFieldTwins=off 42 red (STRICT stop; its three checks); tooltipOrderScrape=off 1; fieldDriftAudit=off 1;
#     fabricTooltipBridge=off 2; mixinStubRebind=off 1 (malilib's language format hook); mixinRetarget.renameCensus.
#     uncalled=off 41 red (STRICT stop; malilib's never-runs pair, measured before the tooltip slot relay);
#     tooltipSlotRelay=off: malilib's four relay checks (expected, not measured); decodeSourceScopes=off 2; fabricConditions=off 1;
#     datapackDeclarationAfterFabric=off 2.
# (-Dforbric.pruneDuplicateLambdas=off was a control here on the merged base, where it brought back StubException and the
# failed world load; NeoForge's base carries no lambda name twice and the pruner was deleted in Stage 4.)
FORBRIC_JVM="${FORBRIC_JVM:-} -Dmixin.debug.export=true -Dforbric.clientSmoke=true -Dforbric.clientSmokeWorld=$WORLD -Dforbric.clientSmokeReadyTicks=60 -Dforbric.clientSmokeModsScreen=80 -Dforbric.clientSmokeKeyBinds=70 -Dforbric.clientSmokeDisconnectTicks=140 ${M9_EXTRA_JVM:-}" \
RUNDIR="$RUNDIR" "$KERNEL/run/launch-kernel-client.sh" \
  --quickPlayPath "$RUNDIR/quickPlay/log.json" --quickPlaySingleplayer "$WORLD" > "$LOG" 2>&1 &
CLIENT_PID=$!
echo "[kernel] client pid=$CLIENT_PID (this gate never kills by name — another client may be running)"

# The game log is the one with the mod chatter in it; the launcher log carries the JVM's own output.
GAMELOG="$RUNDIR/logs/latest.log"
for i in $(seq 1 400); do
  kill -0 "$CLIENT_PID" 2>/dev/null || { echo "[kernel] client exited on its own after ~${i}s"; break; }
  grep -qE 'ClientSmoke\] clean disconnect observed|Game crashed|Mod Loading has failed|Failed to load level data|Network Protocol Error' \
       "$GAMELOG" 2>/dev/null && { echo "[kernel] outcome reached after ~${i}s"; break; }
  sleep 1
done

step "let vanilla's post-main watchdog speak before killing anything"
for i in $(seq 1 25); do
  kill -0 "$CLIENT_PID" 2>/dev/null || break
  sleep 1
done

# ONLY this gate's own process tree.
stop_tree "$CLIENT_PID"   # the whole tree: lib.sh says why children-only orphans a JVM
wait "$CLIENT_PID" 2>/dev/null

# The launcher log already carries the console appender, so this mostly duplicates it — deliberately, because
# the file appender is the only place some detail lands. Duplication cannot change a verdict: check is >=1
# and check_absent is ==0, so the counts printed below may read double and mean nothing by it.
cat "$GAMELOG" >> "$LOG" 2>/dev/null || true

step "the client entered a world and left it cleanly (must PASS)"
check "smoke controller armed"        "ClientSmoke\] armed on Minecraft.tick"      "$LOG"
check "joined a world"                "ClientSmoke\] joined world via quick-play"  "$LOG"
check "survived real simulation"      "ClientSmoke\] client-ready after"           "$LOG"

# The anchor census on the side that has the most repairs to lose. It must FIRE -- a census that never ran looks
# exactly like a clean one -- and nothing may have been handed its target class and declined it. Every miss here
# is a feature gone with no other symptom, which is how four of them arrived together with a carrier upgrade.
check        "the anchor census ran"        "Forbric/Anchor\] [0-9]+ of [1-9][0-9]* declared repair" "$LOG"
check_absent "every declared repair landed" "Forbric/Anchor\] [0-9]+ of [0-9]+ declared repair\(s\) landed, and" "$LOG"
check_absent "no repair was handed its target and declined" "Forbric/Anchor\] .* made no edit" "$LOG"
# J12: every AT line and access-widener entry is judged against the class it was applied to. Measured on this
# pack: 23 matched nothing — 16 AT lines naming members this Minecraft does not have at all (journeymap's
# SRG-named fields and 1.x members), 6 AT methods whose name is there under another descriptor (an overload this
# Minecraft lacks or a merge re-typing — not judged: bagus_lib's Model.animate, YACL's and Jade's constructors,
# sophisticatedcore's recipe builders), all of which a native loader ignores the same and which mark nobody.
# Every access WIDENER found its member. fabric-biome-api's featuresPerStep one used to miss at ACCESS on the merged
# base and be replayed after a COREMOD repair gave the field vanilla's descriptor back; NeoForge's base declares it
# with vanilla's descriptor, so it matches first time. "0 AW" asserts the outcome (no widener left unmatched), not which
# path got it there. The replay itself is RestoredAccessTransformerTest's.
check        "the access census ran"               "Forbric/Access\] [0-9]+ directive\(s\) matched nothing across [1-9][0-9]* transformed class" "$LOG"
check        "no directive remains re-typed by an ecosystem" "Forbric/Access\] [0-9]+ directive\(s\) matched nothing.*: 0 re-typed by an ecosystem" "$LOG"
check        "every access widener reached its member" "Forbric/Access\] [0-9]+ directive\(s\) matched nothing across [0-9]+ transformed class\(es\) \([0-9]+ AT, 0 AW\)" "$LOG"
check "the window title was read"      "ClientSmoke\] window title: Minecraft"     "$LOG"
check_absent "…and it names no single loader" "ClientSmoke\] window title: .*(NeoForge|Forge|Fabric)" "$LOG"
check "left the world cleanly"        "ClientSmoke\] clean disconnect observed"    "$LOG"
check "server side really ran"        "joined the game"                            "$LOG"
check "datapacks fully loaded"        "Loaded [1-9][0-9]* advancements"                 "$LOG"

step "a sprite smaller than the mip level lowers the atlas's mip level, and a modded key binding loads (client-fatal both times)"
# VANILLA lowers an atlas's mip level to fit its smallest sprite, and so does NeoForge's own SpriteLoader (the same
# bytes, no setting gating it). The merged base gated it on MinecraftForge's allowMipmapLowering (default FALSE), so a
# sprite smaller than the mip level (Logistics has an 8x8 one) made the GPU refuse the upload, the FIRST resource
# reload died, Minecraft dropped every pack, reloaded into the same failure -- and the client rendered a BLACK SCREEN
# for the rest of the run with no crash report and no further log line. The mip probe written above is that sprite:
# vanilla's own lowering line names it, and the two absences say the upload and the reload survived it. Measured on the
# merged base with the old repair off and an 8x8 sprite aboard: both absences red, black screen (C3 evidence 2b').
check "vanilla lowered the atlas's mip level for the probe's 8x8 sprite" \
  'Texture forbricmipprobe:block/tiny with size 8x8 limits mip level from 4 to' "$LOG"
# …and the reload went on to build the block atlas at the lowered level (x3: the probe's 8 = 2^3), which is what the
# player then sees. TextureAtlas logs "Created:" from its upload, so a reload abandoned before the atlas was applied
# leaves the line out; the two absences below are the failure's own words.
check "the block atlas was uploaded at the lowered mip level after the reload" \
  'Created: [0-9]+x[0-9]+x3 minecraft:textures/atlas/blocks.png-atlas' "$LOG"
check_absent "no resource reload was abandoned" 'Caught error loading resourcepacks' "$LOG"
check_absent "no atlas was refused by the GPU" 'mipLevels must be at most' "$LOG"
# On the merged base MinecraftForge handed a modified binding's whole value (key.keyboard.o:CONTROL_OR_COMMAND) to
# InputConstants.getKey before splitting the modifier off, vanilla's Integer.parseInt threw, and Options.load (one
# try/catch around the WHOLE file) cost the player every setting; this fixture lost three of JEI's that way. On
# NeoForge's base the game splits the modifier off first (see the seed step above), so the kernel's repair and the check
# on its line went in C5 wave 2b (D73). What is left is the survival check: the file loads with the seeded binding and
# JEI's own modifier bindings in it, and the game writes JEI's back unchanged.
check_absent "options.txt loads with modded modifier bindings in it" 'Failed to load options' "$LOG"
# …and a NeoForge mod's own bindings survive the load and the save after it (Stage 2's ForgeOptionsInjector re-read only
# keys on the merged base; NeoForge's own Options load reads the whole file once the mods' keys exist).
JEI_KEYS_AFTER="$(grep -aE '^key_key\.jei\.' "$RUNDIR/options.txt" | sort)"
# Only a file the game wrote back says anything about the binding it held: an untouched file compares equal too.
if [ "$RUNDIR/options.txt" -nt "$OPTIONS_SEEDED" ]; then
  echo "[kernel] PASS the game wrote options.txt back during the run"
else
  echo "[kernel] FAIL the game never wrote options.txt back, so the binding check below compares the seed with itself"; FAIL=1
fi
if [ -n "$JEI_KEYS_BEFORE" ] && [ "$JEI_KEYS_BEFORE" = "$JEI_KEYS_AFTER" ]; then
  echo "[kernel] PASS JEI's $(printf '%s\n' "$JEI_KEYS_BEFORE" | wc -l | tr -d ' ') saved key binding(s) are in options.txt after the run, unchanged"
else
  echo "[kernel] FAIL JEI's saved key bindings did not survive the run: before [$(printf '%s' "$JEI_KEYS_BEFORE" | paste -sd' ' -)] after [$(printf '%s' "$JEI_KEYS_AFTER" | paste -sd' ' -)]"; FAIL=1
fi

step "the full FML mod lifecycle ran, not just the phases the kernel used to know about"
# Each of these was missing outright until the kernel started mirroring CommonModLoader.load's task order.
check "construct phase posted"        "posted FML construct to [1-9][0-9]* NeoForge mod"      "$LOG"
# A1: mods were constructed in jar-file-name order, which is not an order. A mod whose jar sorts before a library
# it requires ran first and called that library before it had initialised — the error then comes out of the
# library, blamed on the library. Two real dependency pairs from this pack, each with the library's name sorting
# AFTER its user, so alphabetical order gets both of them wrong.
# The sentence is the kernel's verdict that the dependency order was applied, written whether or not a class moved and
# never when the order names none of the classes (ConstructionOrderVerdictTest); that it moved the right ones in THIS
# pack is what the two pairs below measure.
check "construction is in dependency order" \
  "Forbric/Order\] construction order is dependency order" "$LOG"
# Fabric mods are NOT in dependency order, because Fabric Loader has none: it sorts its resolved set by mod id and
# hands every entrypoint key back in that order, and Fabric mods are written against it. Pets Mod's JOIN listener
# throws in every singleplayer world and fabric-api's invoker does not catch per listener, so each listener
# registered after it is skipped. Natively that spares bclib and OptiGUI, whose ids sort first. In dependency order
# both came after Pets Mod and lost their join handlers. The line is written only once the reorder has happened.
check "Fabric mods initialise in Fabric Loader's order (by mod id)" \
  "Forbric/Order\] [1-9][0-9]* Fabric mod\(s\) initialise in Fabric Loader.s order, by mod id" "$LOG"
for PAIR in "balm:cookingforblockheads" "creativecore:ambientsounds"; do
  LIB="${PAIR%%:*}"; USER_MOD="${PAIR##*:}"
  LIB_AT=$(grep -nE "constructed @Mod $LIB " "$LOG" | head -1 | cut -d: -f1)
  USER_AT=$(grep -nE "constructed @Mod $USER_MOD " "$LOG" | head -1 | cut -d: -f1)
  if [ -n "$LIB_AT" ] && [ -n "$USER_AT" ] && [ "$LIB_AT" -lt "$USER_AT" ]; then
    printf '[kernel] PASS %s is constructed before %s (line %s < %s)\n' "$LIB" "$USER_MOD" "$LIB_AT" "$USER_AT"
  else
    printf '[kernel] FAIL %s is constructed before %s (lib=%s user=%s)\n' "$LIB" "$USER_MOD" "${LIB_AT:-none}" "${USER_AT:-none}"; FAIL=1
  fi
done
check "client setup posted"           "posted FML client setup to [1-9][0-9]* NeoForge mod"   "$LOG"
# B3: common setup used to be posted from the kernel's pre-Minecraft window, on the main thread, with
# Minecraft.getInstance() still null — and common setup is exactly where a mod does its dist-guarded client
# initialisation (caching that singleton into a static, or handing work to its executor). Genuine NeoForge posts
# it from inside Minecraft's own constructor. The THREAD is the evidence: before the fix this line said [main].
check "common setup posted inside Minecraft's constructor" \
  "\[Render thread/INFO\]: \[Forbric/Lifecycle\] posted FML common setup to [1-9][0-9]* NeoForge mod" "$LOG"
check_absent "and not from the window before it exists" \
  "\[main/INFO\]: \[Forbric/Lifecycle\] posted FML common setup" "$LOG"
COMMON_AT=$(grep -nE "posted FML common setup to" "$LOG" | head -1 | cut -d: -f1)
CLIENT_AT=$(grep -nE "posted FML client setup to" "$LOG" | head -1 | cut -d: -f1)
if [ -n "$COMMON_AT" ] && [ -n "$CLIENT_AT" ] && [ "$COMMON_AT" -lt "$CLIENT_AT" ]; then
  printf '[kernel] PASS common setup precedes the sided phase (line %s < %s)\n' "$COMMON_AT" "$CLIENT_AT"
else
  printf '[kernel] FAIL common setup precedes the sided phase (common=%s client=%s)\n' "${COMMON_AT:-none}" "${CLIENT_AT:-none}"; FAIL=1
fi
# With a data map count: NeoForge registers eleven types of its own, so a run whose count is zero or unreadable
# has no proof its data maps exist (the kernel words a zero-count run so that it cannot match this line either).
check "registration events ran"       "ran NeoForge.s registration events.* [1-9][0-9]* data map type" "$LOG"
check "IMC enqueued and processed"    "posted FML IMC (enqueue|process) to [1-9][0-9]* NeoForge mod" "$LOG" 2
check "load complete posted"          "posted FML load complete to [1-9][0-9]* NeoForge mod"  "$LOG"
check_absent "no mod failed a phase"  "Failed to wait for future " "$LOG"

# (The EventMux bridge inventory that stood here -- NeoForge events relayed to MinecraftForge listeners on the client
# mod bus, the game buses, Minecraft.<init> and registration -- went with the multiplexer in Stage 4: no MinecraftForge
# mod loads, so NeoForge's own buses deliver to every listener there is, and the inventory line is never written.)
# F2: fabric-model-loading-api-v1's ModelManagerMixin is TRIMMED to the eight injectors that fit NeoForge's
# ModelManager instead of pinned whole, so Fabric ModelLoadingPlugins dispatch. RED with
# M9_EXTRA_JVM=-Dforbric.guestInjectorPruner=off (the pin returns and the 'pruned' line is absent). The
# check_absent is the missingno regression guard: half-applied, all 4666 block models died on this parse error
# and the world rendered as the checkerboard with no other symptom.
check "ModelManagerMixin trimmed, not pinned" "GuestInjectorPruner\] pruned 2 injector\(s\) from .*ModelManagerMixin" "$LOG"
check_absent "block models still parse"       "JSON data was null or empty"                "$LOG"
# G1: an injector bound by explicit descriptor to a carrier-added DELEGATING STUB (NeoForge moved the body of
# SimpleContainer.setItem(int,ItemStack) into a 3-arg overload) is rebound to the delegate, so fabric-transfer's
# setChanged suppression applies again instead of reading PARTIAL. MixinStubRebind makes the move (setItem is a
# carrier-stubs.txt row, and MixinFit judges it where it lands); with it off, MixinRetarget's renamed-body rule makes
# the same one. RED with M9_EXTRA_JVM="-Dforbric.mixinRetarget=off -Dforbric.mixinStubRebind=off" (no move line, and
# the 'applies only partially' lines return).
check "fabric-transfer's SimpleContainer suppression rebound" "Forbric/Mixin\] (retargeted guest mixin fabric-transfer-api-v1 .*SimpleContainerMixin .*setItem\(ILnet/minecraft/world/item/ItemStack;\)V → setItem\(ILnet/minecraft/world/item/ItemStack;Z\)V.*PARTIAL→FIT|net.fabricmc.fabric.mixin.transfer.SimpleContainerMixin: fabric_redirectChanged now targets net.minecraft.world.SimpleContainer.setItem\(ILnet/minecraft/world/item/ItemStack;Z\)V)" "$LOG"
check "…and its BaseContainerBlockEntity twin"      "Forbric/Mixin\] (retargeted guest mixin fabric-transfer-api-v1 .*BaseContainerBlockEntityMixin .*PARTIAL→FIT|net.fabricmc.fabric.mixin.transfer.BaseContainerBlockEntityMixin: fabric_redirectSetChanged now targets net.minecraft.world.level.block.entity.BaseContainerBlockEntity.setItem\(ILnet/minecraft/world/item/ItemStack;Z\)V)" "$LOG"
check_absent "SimpleContainerMixin no longer half-applied" "SimpleContainerMixin applies only partially" "$LOG"
check_absent "BaseContainerBlockEntityMixin no longer half-applied" "BaseContainerBlockEntityMixin applies only partially" "$LOG"
# G3: NeoForge's 12-arg Snippet constructor made MixinExtras reject fabric-rendering-v1's 11-arg wrap whole
# ('has an invalid signature'); buildSnippet now constructs through the vanilla-shaped constructor with the
# stencil test carried by a kernel scope. RED with M9_EXTRA_JVM=-Dforbric.snippetFunnel=off (the 'routed' line
# is absent and the invalid-signature apply failure returns).
check "the snippet call site was funnelled"   "SnippetFunnel\] routed 1 RenderPipeline\\\$Builder.buildSnippet" "$LOG"
check_absent "fabric-rendering-v1's snippet wrap matches the constructor" "RenderPipelineBuilderMixin.*has an invalid signature|Found unexpected argument type com.llamalad7.mixinextras.injector.wrapoperation.Operation" "$LOG"
check_absent "RenderPipelineBuilderMixin is not half-applied either" "RenderPipelineBuilderMixin applies only partially" "$LOG"
# G4: NeoForge swapped BlockState.isAir() for its overridable isEmpty() in LevelChunkSection; fabric-block-api's
# redirect handler IS NeoForge's default isEmpty predicate, so the @At follows the swap (a KNOWN row, census-pinned).
# RED with M9_EXTRA_JVM=-Dforbric.mixinRetarget=off (shared with G1).
check "fabric-block-api's isAir redirect rebound to isEmpty" "Forbric/Mixin\] retargeted guest mixin fabric-block-api-v1 .*LevelChunkSectionMixin .*isAir → isEmpty.*PARTIAL→FIT" "$LOG"
check "…and the block-counter twin"                   "Forbric/Mixin\] retargeted guest mixin fabric-block-api-v1 .*ChunkSectionBlockStateCounterMixin .*isAir → isEmpty.*PARTIAL→FIT" "$LOG"
check_absent "LevelChunkSectionMixin no longer half-applied" "LevelChunkSectionMixin applies only partially" "$LOG"
# G5: the merge re-typed AttributeSupplier$Builder.builder (ImmutableMap.Builder → Map) and widened the two ranged
# goals' `mob` (Monster → Mob); a vanilla-descriptor twin now sits beside each, so fabric-object-builder's
# @Accessor binds instead of InvalidAccessorException on every boot. The goals are only loaded when a ranged mob
# spawns, so only the builder is asserted. RED with M9_EXTRA_JVM=-Dforbric.widenedFieldTwins=off.
check "the attribute builder got its vanilla-typed twin" "WidenedFields\] net.minecraft.world.entity.ai.attributes.AttributeSupplier\\\$Builder: vanilla-descriptor twin" "$LOG"
check_absent "fabric-object-builder's attribute accessor binds" "InvalidAccessorException.*builder:Lcom/google/common/collect/ImmutableMap\\\$Builder;" "$LOG"
check_absent "…and the kernel reports no unbound accessor for it" "guest accessor mixin .*AttributeSupplierBuilderAccessor cannot bind" "$LOG"
# G6: ItemStack.addDetailsToTooltip is scrapeable again (vanilla's component order copied to its head from the
# merge's own renamed body). RED with M9_EXTRA_JVM=-Dforbric.tooltipOrderScrape=off.
check "vanilla's tooltip component order restored" "TooltipOrder\] restored a scrapeable vanilla component order of [2-9][0-9] type" "$LOG"
# G7: no mixin in this pack lands on a renumbered vanilla anonymous class (chat_heads' ChatComponent$1 is
# capture-only and must NOT be named). No RED demonstration is possible here — no staged mixin targets a
# relocated name; the unit test carries the mechanism. This pins today's state.
check_absent "no pack mixin lands on a renumbered anonymous class" "targets .* a renumbered anonymous class" "$LOG"
# G8: every installed jar is scanned for reads of a vanilla field the merge re-typed (KeyMapping.MAP as a Map,
# WeightedList$Builder.result as an ImmutableList.Builder). The count line always prints; the pack's readers are
# NeoForge builds compiled against the lookup descriptor, so the finding is 0. RED (line absent) with
# M9_EXTRA_JVM=-Dforbric.fieldDriftAudit=off.
check "field-drift audit ran over the whole pack" "Forbric/FieldDrift\] scanned [0-9][0-9]+ jar\(s\): [0-9]+ reference" "$LOG"
check_absent "no pack jar reads a re-typed vanilla field" "Forbric/FieldDrift\] .* reads .* \(cost" "$LOG"

step "a NeoForge mod's own content and data actually arrived (must PASS)"
# Fixes that only this pack exercises, each demonstrable: -Dforbric.modDataPacks=off and -Dforbric.aliasPresenceParity=off
# each turn this gate RED (measured on NeoForge's base: 3 and 2 red, listed in the recipe list at the top). The registration
# order is NeoForge's own since K3 (GameData.postRegisterEvents posts RegisterEvent), so it has no switch any more.
check "datapacks served"              "Forbric/DataPacks\] served [1-9][0-9]* datapack"             "$LOG"
# The carrier is where the c: convention-tag skeleton lives — tag files that exist in NO other jar, and that every
# cross-mod recipe is written against. Assert the NUMBER: the line keeps printing when the count goes to zero. One
# carrier since Stage 4: NeoForge's (the MinecraftForge carrier and its pack went with MinecraftForge).
CARRIERS=$(grep -aoE 'served [0-9]+ datapack\(s\).*— [0-9]+ loader carrier' "$LOG" | grep -oE '[0-9]+ loader' | grep -oE '[0-9]+' | head -1)
assert_eq "the loader carrier is served" 1 "${CARRIERS:-none}"
# The ORDER, not the file name: the carrier's pack is the FIRST in the list, so every mod's data sits above it. Its id is
# rank + the jar's file name (KernelDataPacks.carrierPackId), so the name is matched loosely: the stage's jar is
# neoforge-runtime.jar, an installed game's is neoforge-runtime-<version>.jar. (UPG's D43 fix makes the id stable; until
# it lands, pinning the bare id would fail every install for a reason that has nothing to do with where the carrier sits.)
check "the carrier sits below the mods" "datapack\(s\) to the server PackRepository.*: \[forbric/carrier/2-neoforge-runtime[^,]*, forbric/data/" "$LOG"
# NeoForge's DeferredRegister applies a mod's aliases before it registers their targets, in the same call, and NeoForge's
# own addAlias never warns about that. fabric-registry-sync's mixin-added addAlias overrides it and warns for every
# target not registered yet ("... but the latter doesn't exist"), so a NeoForge mod got a Fabric warning about
# NeoForge's design on every boot (KernelRegistryAliases). The repair line says the warning is answered, and the absence
# says so from the log's side: 134 such lines in this gate's log with -Dforbric.aliasPresenceParity=off (C3).
check "registry alias parity restored" "Forbric/Aliases\] post-mixin repair: net.minecraft.core.MappedRegistry.addAlias no longer warns" "$LOG"
check_absent "no alias warns that its target is missing" "but the latter doesn't exist" "$LOG"
# RegisterEvent is posted by NeoForge's own GameData.postRegisterEvents (K3), with the kernel's seam on its call sites.
# The method's own line ("fired RegisterEvent in NeoForge's registration order") prints whether the seam applied or not,
# so a check on it could not go red (K3 review B-3); this gate checked it until C5 wave 2b. gate-m1 checks the seam on a
# dedicated server; this pair is the CLIENT's, after Mixin has woven whatever this pack aims at the method: if that
# leaves a shape the seam does not know, the seam stands down and NeoForge's method runs as shipped (one mod's throwing
# listener rolls every registry back), and only this pair says so. RED, measured C5 wave 2b on a clone with the seam
# never applied (K3's no-seam mutation, c5/g-c/w2b/gates/m9-noseam): 160 PASS / 3 FAIL, this pair and "NeoForge's tooltip
# appenders are built" (the kernel prints that line from the seam's tail step). compat/assert.sh asks the same pair.
check "the client's postRegisterEvents carries the kernel's seam" \
  "GameData.postRegisterEvents posts RegisterEvent itself, every mixin on it applied: .* [0-9]+ tail step" "$LOG"
check_absent "the client's postRegisterEvents is the shape the seam knows" \
  "GameData.postRegisterEvents is not the shape the kernel knows" "$LOG"
# A mod whose items name their own data components: with RegisterEvent in field order the item registry is filled
# 57 registries too early, DeferredHolder.value() throws, and the mod loses every item it had not reached yet.
check_absent "no unbound data component" "Trying to access unbound value"                      "$LOG"
# I5: the kernel owns the registry freeze on both windows (server + client entrypoint) and runs NeoForge's freezeData
# there, which must finish. (Its old RED control, -Dforbric.freezeNeoForgeFirst=off, froze MinecraftForge's registries
# first on the merged base; it retired with MinecraftForge in Stage 4. The line keeps its "NeoForge-first" wording.)
check_absent "NeoForge's freezeData finished on both windows" "GameData.freezeData\(\) THREW" "$LOG"
check "registries frozen NeoForge-first, twice"  "froze the registries NeoForge-first: [1-9][0-9]* registr(ies|y), [0-9]+ tag key" "$LOG" 2
check_absent "no RegisterEvent listener failed" "RegisterEvent listener failed"                "$LOG"
check_absent "no tag lost to a dangling id"     "Couldn.t load tag"                            "$LOG"

step "one NightConfig, and it is the working one (must PASS)"
# The MinecraftForge carrier bundled NightConfig 3.7.4 at the UNSHADED package name, where
# StampedConfig.valueMap() is a stub that throws. Child-first handed the game that copy and shadowed the working
# 3.8.x on the parent classpath, so every config read that descends a dotted path into a nested table died. That carrier
# is gone (Stage 4); the absence stays as the pin that no carrier brings a second NightConfig back.
# zfastnoise is the visible victim — it reads config in its mixin PLUGIN's constructor, and Mixin responds to a
# plugin it cannot build by applying that config's mixins with no opinion, which then killed chunk generation.
# The positive assertion is the load-bearing one: the plugin only gets guarded once it has been CONSTRUCTED.
check "a config-reading mixin plugin constructs" "guarded .*FastNoiseMixinPlugin"             "$LOG"
check_absent "no NightConfig version split"      "StampedConfig does not support valueMap"      "$LOG"

step "every failure that has cost a world load here (must be ABSENT)"
# Each of these is a bug that actually happened on this pack; the wording is the log's, not ours to change lightly.
check_absent "JEI found its plugins"        "plugins must not be empty"                        "$LOG"
check_absent "no plugin name unloadable"    "Failed to load: [a-z0-9_]+/"                      "$LOG"
check_absent "no null pack reached the repo" "streamSelfAndChildren.* because .pack. is null"  "$LOG"
check_absent "no pack metadata read failed" "Failed to read pack .* metadata"                  "$LOG"
check_absent "no entity missing attributes" "has no attributes"                                "$LOG"
check_absent "render-layer latch is set"    "Render layers can only be set"                    "$LOG"
check_absent "no skipped-element leak"      "StubException"                                    "$LOG"
check_absent "no duplicate registry key"    "Duplicate key ResourceKey"                        "$LOG"
# NOT a bare "Unknown registry key": a save carries chunk sections referencing content the CURRENT mod set no
# longer has, and vanilla reports those as "Recoverable errors when loading section" — 1214 of them here,
# every one a terralith biome from before that mod was dropped. That is a property of the save. The shape
# that matters is a datapack ELEMENT failing to parse, which is what an unregistered modifier type produced.
check_absent "no datapack element unparseable" "Failed to parse .* from pack"                 "$LOG"
# A SimpleJsonResourceReloadListener names EVERY element it rejects, so assert the SET rather than the absence.
# The one data file in this pack shipped for a contract that moved is one a genuine NeoForge 26.2 instance rejects too:
#   *:global_loot_modifiers  — the legacy Forge list file (replace/entries). NeoForge's LootModifierManager runs
#     IGlobalLootModifier.DIRECT_CODEC over every file in loot_modifiers/ and has no list-file concept; its own
#     GlobalLootModifierProvider stopped writing one. The MODIFIERS are fine — usefulfood:glow_squid and
#     earthmobsmod:desert_in_ruby are not named here, and this loader names everything that fails.
#   (earthmobsmod:entities/tropical_slime used to be the third. The mod left the pack when the carrier moved to
#     NeoForge 26.2.0.88: its EntityFluidInteraction mixin calls isInFluid(TagKey) with its own earthmobsmod:mud
#     tag, and from .88 that path goes through getFluidTypeByTag, which knows water and lava and throws on
#     anything else — verified against the stock NeoForge-patched jar, so it is not a Forbric failure.)
# I7: the manager's directory scan runs over a view that hides the legacy index, so NOTHING fails to parse — a
# genuinely broken loot modifier is distinguishable again. One index since Stage 4 (NeoForge's own namespace; the
# forge: one came with the MinecraftForge carrier). RED with M9_EXTRA_JVM=-Dforbric.lootModifierIndex=off: the index's
# ERROR line returns, so the unparseable set is that one file again, and the scan line below is gone (measured on
# NeoForge's base: exactly those 2 red, see the recipe list at the top).
UNPARSEABLE=$(grep -aoE "Couldn.t parse data file '[^']*'" "$LOG" | sed -E "s/.*'(.*)'/\1/" | sort -u | paste -sd, -)
assert_eq "no data file fails to parse" "" "$UNPARSEABLE"
check "loot-modifier scan ran and hid the legacy index" "loot-modifier directory scan: [1-9][0-9]* file\(s\) kept, 1 legacy index file\(s\) hidden \[neoforge:loot_modifiers/global_loot_modifiers.json\]" "$LOG"
# J8: every installed jar's NeoForge class references resolve against the carrier, the game base and the pack itself.
# 0 on this pack is the false-positive pin (CustomSkinLoader's fml/loading refs are out of scope by rule); a mod compiled
# against another NeoForge would be named here and DEGRADED on its row.
check "abi audit ran and found no dangling Forge-family reference" "AbiAudit\] scanned [1-9][0-9]* jar\(s\) in [0-9]+ ms: 0 with dangling" "$LOG"
check_absent "join negotiation succeeded"   "Network Protocol Error"                           "$LOG"
# Same treatment for "was loaded too early": pin the SET, so a new name is a decision rather than a line nobody reads. Mixin's select() runs selectConfigs -> Extensions.select -> prepareConfigs, so EVERY guest config plugin
# is constructed before ANY config is prepared. A game class that a plugin's static initialiser loads therefore
# misses every mixin — on any Mixin platform, genuine Fabric and NeoForge included. Measured here with
# -Dforbric.traceClassDefine=net.minecraft.world.level.BlockGetter, which named the chain Mixin will not:
#   PluginHandle.<init> -> IrisMixinPlugin.<clinit> -> IrisPlatformHelpers.<clinit> -> ServiceLoader.findFirst()
#   -> defining IrisForgeHelpers -> loadClass(BlockGetter).
# On the genuine platforms that costs lithium's raycast optimisation. Under the kernel it no longer happens: a class
# defined while Mixin is weaving (IrisForgeHelpers here) has the types it only mentions deferred to link time
# (VerifierTypeDeferral) instead of loaded by the verifier, so BlockGetter is not loaded early and the set is empty.
# Plugin construction itself is still the genuine contract; any name that appears here now is ours.
TOO_EARLY=$(grep -aoE 'Critical problem: [^ ]+ from mod' "$LOG" | sed -E 's/Critical problem: (.*) from mod/\1/' | sort -u | paste -sd, -)
assert_eq "no plugin-clinit casualty loads too early" \
  "" \
  "$TOO_EARLY"
check_absent "no registry load failure"     "Failed to load registries due to errors"          "$LOG"
check_absent "no crash report"              "Preparing crash report"                           "$LOG"
# Raw-ASM bytecode patching, the kind CustomSkinLoader does instead of Mixin, fails SILENTLY at WARN and takes a
# whole feature with it, so the SET of patches that found nothing to change is pinned: a new one must be a decision
# rather than a line nobody reads. The protocol version reading 0 (a pre-1.20.2 patch variant, see
# run/game-metadata-jar.sh) was the first; it is fixed and stays out.
#
# One is expected, and it is not Forbric's to settle. Shoulder Surfing's @Redirect takes the RenderTypes.entitySolid
# call in CapeLayer.submit, and CustomSkinLoader's cape patch runs from its mixin config plugin's postApply, which
# Mixin calls only after every injector has been applied. A Fabric game with both mods weaves the same bytes, and so
# does a NeoForge one: CustomSkinLoader's NeoForge class processor runs after FML's simple-processor group, which runs
# after neoforge:mixin. This pack used to pin Shoulder Surfing's mixin out by name, which was a built-in mod priority
# list; now ContendedCallSites names the two mods and the call instead. The capes lose CustomSkinLoader's alpha here
# exactly as they do with both mods on either loader. CustomSkinLoader says it twice, once for the submit variant and
# once for the cape-layer group that variant belongs to; nothing else in its render patch may join them.
PATCH_NOOPS=$(grep -aoE "Patch '[^']+' matched protocol [0-9]+ but did not modify any bytecode" "$LOG" \
  | sed -E "s/Patch '([^']+)'.*/\1/" | sort -u | paste -sd, -)
assert_eq "only the reported cape contention leaves a bytecode patch with nothing to change" \
  "customskinloader:render-patch:cape-layer,customskinloader:render-patch:cape-layer.submit.v2" "$PATCH_NOOPS"
check "the cape call site contention is reported, naming both mods" \
  "Forbric/CallSite\] contended call site net\.minecraft\.client\.renderer\.entity\.layers\.CapeLayer\.submit -> RenderTypes\.entitySolid: shouldersurfing's @Redirect .* before customskinloader-bootstrap's post-Mixin patch" "$LOG"
python3 - "$RUNDIR/.forbric-kernel/compatibility-report.json" <<'PY_CONTENTION'
import json, pathlib, sys
report = json.loads(pathlib.Path(sys.argv[1]).read_text())
rows = [row for row in report['findings'] if row['source'] == 'ContendedCallSites']
want = 'call-site-contention:net.minecraft.client.renderer.entity.layers.CapeLayer.submit'
ok = (sorted(row['modId'] for row in rows) == ['customskinloader-bootstrap', 'shouldersurfing']
      and all(row['id'].startswith(want) and 'RenderTypes;entitySolid' in row['id'] for row in rows)
      and all(row['confidence'] == 'SUSPECTED' and not row['required'] for row in rows))
print('[kernel] PASS the contention is in the compatibility report once per mod, as a suspicion' if ok
      else '[kernel] FAIL the contention is not reported once per mod as a suspicion: ' + str(rows))
raise SystemExit(0 if ok else 1)
PY_CONTENTION
[ $? -eq 0 ] || FAIL=1

step "the pack is honestly provisioned (must PASS)"
# A genuine NeoForge refuses to launch when a mod's versionRange on neoforge is not satisfied. The kernel parses
# those ranges and used to evaluate none of them, so an under-provisioned mod loaded and failed later somewhere
# that named neither it nor the version: JEI 30.14.0.87 wants [26.2.0.16-beta,), the carrier WAS 26.2.0.7-beta,
# and what that actually looked like was NeoForgeGuiPlugin dying on NoClassDefFoundError for TooltipFlagExtension
# — an interface .7 genuinely does not have, because those methods are inlined on TooltipFlag there instead.
#
# That audit is why the carrier is now 26.2.0.38-beta (see forbric-loader/run/assemble-neoforge-runtime.sh for
# why .38 and not the newest .64): the bump is what closed the only entry this set ever had. So the expected
# value is now "none" — and keeping the assertion, rather than deleting it with the finding, is the point. It
# fails in both directions: a mod whose range outruns the carrier turns it red, and so does silently sliding
# the carrier back. Anything appearing here must be a decision, not a surprise.
check "ecosystem versions reported"   "Forbric/Versions\] this instance provides"                "$LOG"
UNDERPROVISIONED=$(grep -aoE 'Forbric/Versions\] [a-z0-9_]+ requires' "$LOG" \
  | sed -E 's/.*\] ([a-z0-9_]+) requires/\1/' | sort -u | paste -sd, -)
assert_eq "no under-provisioned mod" "none" "${UNDERPROVISIONED:-none}"

step "every mod's own assets are reachable once the reload has run (must PASS)"
# EnhancedVisuals emits 21 `Could not find any resources for 'damaged'!` during startup, and they look exactly
# like the kernel failing to serve a Forge-family mod's assets. They are not: the mod's EVClient probes its
# textures EAGERLY, before the resource reload that selects the ecosystem packs (measured: the warnings land at
# log line 1654-1674, `Reloading ResourceManager:` — which lists forbric/EnhancedVisuals_… — starts at 1706), and
# the reload then loads all 21 silently. Every one of those 20 names ships in the mod's own jar at exactly the
# path it asks for, `assets/enhancedvisuals/visuals/<category>/<name>/<name><n>.png`.
#
# So the assertion is not "no such warning" — that would pin startup noise and go red the day a mod probes early.
# It is "none of them SURVIVES the reload", which is the property that actually matters and the one that breaks
# if ecosystem asset packs ever stop being served or lose a namespace.
RELOAD_LINE=$(grep -an 'Reloading ResourceManager' "$GAMELOG" 2>/dev/null | head -1 | cut -d: -f1)
if [ -n "$RELOAD_LINE" ]; then
  UNRESOLVED=$(grep -an "Could not find any resources for" "$GAMELOG" 2>/dev/null \
    | cut -d: -f1 | awk -v r="$RELOAD_LINE" '$1 > r' | wc -l | tr -d ' ')
  assert_eq "no mod resource still unresolved after the reload" "0" "$UNRESOLVED"
else
  echo "[kernel] FAIL never saw a resource reload"; FAIL=1
fi

step "the lost BlockGetter interface injection still has no consumer (must PASS)"
# fabric-block-getter-api-v2's BlockGetterMixin is one of the two mixins lost to a plugin <clinit> loading its
# target early on the genuine platforms (see the set above). It is an EMPTY interface-injection mixin: its whole job is to make
# net.minecraft.world.level.BlockGetter implement FabricBlockGetter (getBlockEntityRenderData, hasBiomes,
# getBiomeFabric). Losing it costs nothing while nothing casts to that interface — and today nothing does. The
# only jar in this pack that implements it is Fabric Sodium's LevelSliceMixin, and Fabric Sodium LOSES
# arbitration: the pack runs sodium-neoforge, whose LevelSlice keeps its own blockEntityRenderDataArrays and
# never names FabricBlockGetter at all.
#
# That is a coincidence of this pack, not a property of the kernel, and it would stop holding silently — flip one
# line in forbric-mods.txt to `sodium = fabric`, or add a mod that uses the render-data API, and the cast starts
# throwing with nothing in the log pointing back here. Both triggers are asserted.
BG_CONSUMERS=$(python3 - "$RUNDIR/mods" <<'PYEOF'
import os, sys, zipfile, io
needle = b"net/fabricmc/fabric/api/blockgetter/v2/FabricBlockGetter"
found = set()
def walk(data, top, depth=0):
    try: z = zipfile.ZipFile(io.BytesIO(data))
    except Exception: return
    for n in z.namelist():
        if n.endswith(".class"):
            try:
                if needle in z.read(n): found.add(top)
            except Exception: pass
        elif n.endswith(".jar") and depth < 2:
            try: walk(z.read(n), top, depth + 1)
            except Exception: pass
d = sys.argv[1]
for f in sorted(os.listdir(d)) if os.path.isdir(d) else []:
    if f.endswith(".jar"):
        with open(os.path.join(d, f), "rb") as fh: walk(fh.read(), f)
# fabric-api ships the interface itself; only third parties count as consumers.
print(",".join(sorted(j for j in found if not j.startswith("fabric-api-"))) or "none")
PYEOF
)
assert_eq "only the known-inert consumer of FabricBlockGetter" "[钠] sodium-fabric-0.9.1+mc26.2.jar" "$BG_CONSUMERS"
SODIUM_SIDE=$(grep -aoE '^# sodium = [a-z]+' "$RUNDIR/forbric-mods.txt" 2>/dev/null | awk '{print $4}')
assert_eq "and it is still the side that lost arbitration" "neoforge" "${SODIUM_SIDE:-unknown}"

step "the unified Mods screen opens and draws (must PASS)"
# The only thing here no unit test can reach: a Screen's init and its draw run when a player clicks the button,
# so a mistake in either is a crash mid-frame on someone else's machine. The smoke opens it the way the pause
# menu does, holds it, and reads back the frame count the screen itself kept -- "no exception reached the caller"
# would still be true of a screen the crash handler had replaced.
# THE assertion, and the one that was missing: a player presses the pause menu's mods button. Everything else
# here reaches the screen by NAME, which proves the screen and proves nothing about the button — and the button
# is what a player has. The pause menu on a modded instance carries more than one "Mods" button (Mod Menu inserts
# its own next to the Forge family's), so the label is asserted too: a redirect nobody can tell took effect reads
# as "nothing happened", which is exactly how it was reported.
# BOTH screens, because they do not share a button. The title screen's is not built in TitleScreen at all -- it
# is neoforge.client.gui.widget.ModsButton, a widget whose own create() builds it and whose own lambda opens the
# old list -- so the first version of this redirect reported a site re-pointed in TitleScreen (a dead one the
# byte merge left) while the button a player can see went on opening NeoForge's list. Asserting only the pause
# menu measured the wrong half and called the feature done.
# The icon too. A button wearing NeoForge's logo while opening every ecosystem's mods is a picture that is wrong
# about what the button does, and a GUI sprite that resolves to nothing renders as a magenta square rather than
# failing — so the absence of an error proves nothing on its own. Assert the rewrite AND that the pack carrying
# the texture reached the client repository.
check "the widget's icon is the kernel's own" \
  "ModsButton's mods button now opens the unified list and says so \\([0-9]+ construction site\\(s\\) re-pointed, [1-9][0-9]* label" "$LOG"
check "the kernel's own assets reached the pack repository" "forbric/forbric-kernel-runtime" "$LOG"
check_absent "and its sprite resolved"  "Missing sprite: forbric" "$LOG"
check "the title screen's mods button is labelled as ours" \
  "title-screen button #[0-9]+: net\.neoforged\..*ModsButton \"Mods \(Forbric\)\"" "$LOG"
check "pressing it opens the unified list" \
  "the title screen's mods button opened: net\.forbric\.kernel\.runtime\.KernelModListScreen" "$LOG"
check_absent "and pressing it did not fail" "could not press the title screen's mods button" "$LOG"
# Asserted on the LABEL, not on the widget class. NeoForge 26.2.0.88 moved the pause menu's mods button out of
# PauseScreen into its own neoforge.client.gui.widget.ModsButton, so a pattern that also pinned
# net.minecraft...SpriteIconButton went red while the button said exactly what it was supposed to say. The claim
# here is what a player reads off the button; which class draws it is upstream's business.
check "the Forge-family mods button is labelled as ours" \
  "pause-menu button: [^ ]+ \"Mods \(Forbric\)\"" "$LOG"
# And exactly once, on each screen. A base that keeps both families' edits of createPauseMenu carries both families'
# mods buttons, and once both open the unified list the pause menu showed "Mods (Forbric)" twice, as an icon and as a
# full-width row under Options. That was seen on screen, never in a log line: the check above is ">= 1" and stayed
# green. Counted in the game log alone, because $LOG carries every line of it twice.
PAUSE_OURS=$(grep -acE 'pause-menu button: [^ ]+ "Mods \(Forbric\)"' "$GAMELOG" 2>/dev/null)
TITLE_OURS=$(grep -acE 'title-screen button #[0-9]+: [^ ]+ "Mods \(Forbric\)"' "$GAMELOG" 2>/dev/null)
assert_eq "the pause menu shows the unified mods button once" "1" "${PAUSE_OURS:-0}"
assert_eq "and so does the title screen" "1" "${TITLE_OURS:-0}"
check "pressing it opens the unified list" \
  "the mods button opened: net\.forbric\.kernel\.runtime\.KernelModListScreen"   "$LOG"
check_absent "and pressing it did not fail" "could not press the pause menu's mods button" "$LOG"
# The double-click shortcut, exercised through a row's own mouseClicked with doubled=true -- the same call the
# widget makes on the second click. Calling the resolver by name proves the resolver and says nothing about
# whether the flag is wired to it, which is the exact shape of the mods-button bug.
# NOT "opened: <something>": the line prints either way, and when the shortcut is not wired what it names is the
# mod list itself — which the obvious pattern matches. Mutation-testing this assertion is what caught that. What
# has teeth is that the screen in front of the player is no longer the list.
DBL=$(grep -oE "double-clicking [a-z0-9_]+ in the unified list opened: [A-Za-z0-9_.$]+" "$LOG" | head -1)
case "${DBL:-}" in
  "") echo "[kernel] FAIL double-clicking a row never reported a screen"; FAIL=1 ;;
  *KernelModListScreen) echo "[kernel] FAIL double-clicking a row left the list up — the shortcut is not wired"; FAIL=1 ;;
  *) echo "[kernel] PASS ${DBL#double-clicking }" ;;
esac
check_absent "and the double-click did not fail" "could not double-click a row" "$LOG"
check "the screen opened"  "ClientSmoke\] opened the unified Mods screen" "$LOG"
FRAMES=$(grep -oE 'unified Mods screen drew [0-9]+ frame' "$LOG" | grep -oE '[0-9]+' | head -1)
ROWS=$(grep -oE 'frame\(s\) listing [0-9]+ mod' "$LOG" | grep -oE '[0-9]+' | head -1)
[ "${FRAMES:-0}" -ge 1 ] && echo "[kernel] PASS it actually rendered ($FRAMES frames)" \
  || { echo "[kernel] FAIL the Mods screen drew no frames (got ${FRAMES:-none}) — constructed is not rendered"; FAIL=1; }
[ "${ROWS:-0}" -ge 1 ] && echo "[kernel] PASS and it listed mods ($ROWS rows)" \
  || { echo "[kernel] FAIL the Mods screen listed nothing (got ${ROWS:-none})"; FAIL=1; }
check_absent "the screen did not throw" "the unified Mods screen could not be opened" "$LOG"
# A client command registered through NeoForge's client-command event is in the tree the game runs. (The MinecraftForge
# halves -- its listeners hearing the join, the leave, fog, chat, screen drawing and the reloads, and its own client
# command -- went with KernelGameClientEvents and the MinecraftForge probes in Stage 4: no MinecraftForge mod loads.)
check "a NeoForge mod's client command is in the game's command tree" \
  "ClientSmoke\] client command tree after joining: neo=true" "$LOG"
# NeoForge's ScreenEvent.Opening, judged by a NeoForge mod's own answer: Controlling swaps vanilla's key binds screen
# for its own. NeoForge's Gui.setScreen posts Opening and Closing itself; on the merged base, whose Gui.setScreen was
# MinecraftForge's, a kernel repair had to post them, and this check went red without it.
check "a NeoForge mod's screen swap is obeyed (Controlling)" \
  "ClientSmoke\] opened vanilla's KeyBindsScreen; the game shows com.blamejared.controlling.client.NewKeyBindsScreen" "$LOG"
# fabric-screen-api's per-screen draw events (Jade's overlay on an open screen): NeoForge draws the screen from
# ClientHooks.extractScreen, so Fabric's own wrap binds nothing and FabricClientMixinAnchors moves it onto that call.
check "Fabric's screen draw events reach an open screen" \
  "ClientSmoke\] Fabric ScreenEvents on the Mods screen: beforeExtract [1-9][0-9]*, afterExtract [1-9]" "$LOG"

step "a mod's assets are applied but are not resource packs the player has to see (must PASS)"
# Pack.isHidden gates LISTING, never application: getAvailableIds/getSelectedIds filter on it, openAllSelected
# and getSelectedPacks do not, and rebuildSelected re-inserts every required pack regardless. The byte merge kept
# NeoForge's Pack (so the flag exists) and vanilla's TransferableSelectionList (so nothing read it), which put
# every ecosystem's asset pack in the player's list as a row they did not add and cannot remove.
#
# Counted from the SCREEN's own rows and not from the repository: the repository's id accessors already filter
# hidden packs and would report success whether or not the screen does.
# A8 (overlays half): the kernel SYNTHESISED each pack's metadata with an empty overlay list, so a mod declaring
# overlays — the mechanism for shipping one set of assets per game version — had them dropped without a word.
# The packs are now read through the loader's own reader, which fills them in. The count is the evidence: under
# the old code it was zero however many mods declared them.
check "mod packs carry the overlays they declare" \
  "ClientPacks\] served [0-9]+ ecosystem asset pack\(s\).*, [1-9][0-9]* of them declaring overlays" "$LOG"
check_absent "and no pack fell back to synthesised metadata" \
  "could not read a pack's own metadata" "$LOG"

# (The repair line "restored the hidden-pack filter" went with PackScreenHiddenFilterInjector in Stage 4: NeoForge's own
# pack screen reads Pack.isHidden. What it was for is asserted below from the screen's own rows.)
# EXACTLY ONE row, and it is the parent. Seventy-odd rows would be the old "every mod is a row the player did
# not add" problem; zero would mean the player has no way to put their own pack above a mod's textures, which is
# what required+fixed+TOP on every mod pack used to guarantee.
#
# The count itself was measuring nothing until now: it read each row's NARRATION, which is the pack's title, and
# matched it against "forbric/". That only worked while the kernel titled each pack after its own id, so the
# moment a pack got a real title the count answered "none" whatever the screen held. It reads the row's pack id
# now.
PACKROWS=$(grep -oE 'resource-pack screen lists [0-9]+ pack row\(s\), [0-9]+ of them' "$LOG" | grep -oE '[0-9]+' | tail -1)
if [ -n "$PACKROWS" ] && [ "$PACKROWS" -eq 1 ]; then
  echo "[kernel] PASS the kernel's assets are one movable row, not one per mod"
else
  echo "[kernel] FAIL the resource-pack screen lists ${PACKROWS:-?} of the kernel's packs, expected exactly 1"; FAIL=1
fi
check "and that row is the parent pack" "rows: \[.*forbric/mod_resources" "$LOG"
# …and they are still APPLIED. A screen with nothing in it would pass the check above and cost every mod its
# textures, which is the failure this assertion exists to tell apart from success.
check "and they are still selected in the repository" \
  "repository holds [1-9][0-9]* selected" "$LOG"
check_absent "the screen opened at all" "could not open the resource-pack screen" "$LOG"

step "a config registered too late for the early pass is still opened (must PASS)"
# The early config pass runs once, before mod content registration. A mod registering a config from a Fabric
# client entrypoint is past it, and nothing else opens a non-STARTUP config -- the carrier eagerly opens STARTUP
# only. The mod then reads a config that was registered and never loaded, and what it gets is not a default but
# "Cannot get config value before config is loaded", thrown wherever it first asked. ShoulderSurfing asks from a
# mixin in Minecraft.<init>, so the whole client dies.
# This used to assert that the LATE pass opened 18 configs. It did -- and then loadEarlyConfigs, which runs after
# it used to, opened all 18 again through ConfigTracker.loadConfigs (a sweep of the whole type that does not skip
# a config with a loaded one). So the assertion pinned the double open: 36 "Opening a config that was already
# loaded" warnings per boot on the main thread, ModConfigEvent.Loading delivered twice to every one of those mods,
# each file re-read and a second watcher installed. The early pass now runs first and covers them, so the late
# pass correctly finds nothing left -- which is why the count assertion had to go rather than be retargeted.
#
# What is asserted instead is the OUTCOME: the early pass ran over both types, the config that used to crash the
# client is loaded, and no config is opened twice during boot. The Server-thread double open at world join (16 per
# run, the per-world SERVER configs) is a SEPARATE defect and is deliberately not covered here yet.
# In native NeoForge's order (CommonModLoader.begin: CLIENT, then COMMON; Stage 4 C5 K3b review A-3). COMMON first is red.
check "the early pass loads both boot-time config types" \
  "Forbric/Lifecycle\] loaded NeoForge configs \(CLIENT\+COMMON\)" "$LOG"
check_absent "and no config is opened twice during boot" \
  "\[main/WARN\]: Opening a config that was already loaded" "$LOG"
check_absent "and nothing read a config before it was loaded" \
  "Cannot get config value before config is loaded" "$LOG"
# The late pass opens only what has no loaded config yet. Re-opening one the early pass already did warns and
# installs a SECOND file watcher, so every later edit of that file fires the reload twice.
check_absent "and nothing was opened twice" "Attempted to load config .* more than once|Overwriting non-null config" "$LOG"

step "a Fabric mod shipping its own copy of a Forge-family class is named (must PASS)"
# ForgeConfigAPIPort ships net.neoforged.fml.config.* so Fabric mods can use NeoForge's config API. Under Forbric
# that package is ALWAYS_GAME, so the carrier's copy wins and the port's own compiled call sites meet an API they
# were not built against -- registerConfig takes a ModContainer here and a mod-id String there. Unreported, that
# surfaces as a NoSuchMethodError in whichever mod registered a config, several steps later.
check "the audit names the port and the class" \
  "Forbric/PortAudit\] ForgeConfigAPIPort.*ConfigTracker.* does NOT match the carrier" "$LOG"
check "and it says which member differs" \
  "Forbric/PortAudit\].*registerConfig.*Lnet/neoforged/fml/ModContainer;" "$LOG"
check_absent "nothing actually failed on that API" "NoSuchMethodError.*ConfigTracker" "$LOG"

step "item tooltips have their component lines and Fabric's providers are drawn among them (must PASS)"
# The merged ItemStack.addDetailsToTooltip is NeoForge's dispatcher over the appender lists ItemTooltipHandler.init
# builds; the kernel's copy of GameData.postRegisterEvents' tail left init out, so tooltips showed only the name.
# fabric-item-api's ItemStackMixin threads five injectors through vanilla's single body: R3 once moved three of them
# into NeoForge's renamed addDetailsToTooltipComponents — which nothing calls — and one onto the tail, where it drew
# every Fabric line at once above the id in F3+H. The five are pruned and the kernel draws Fabric's providers from
# NeoForge's appenders (gate M51 renders them). RED with M9_EXTRA_JVM=-Dforbric.fabricTooltipBridge=off.
check "NeoForge's tooltip appenders are built" \
  "Tooltips\] NeoForge tooltip appenders built: 32 vanilla component appender" "$LOG"
check "fabric-item-api's tooltip injectors are pruned" \
  "GuestInjectorPruner\] pruned 5 injector\(s\) from net.fabricmc.fabric.mixin.item.ItemStackMixin" "$LOG"
check "and Fabric's providers are drawn from NeoForge's appenders" \
  "Tooltips\] fabric-item-api's component tooltip providers are drawn from NeoForge's appenders" "$LOG"
check "a tooltip drawn in the world has its lore, attribute and durability lines" \
  "ClientSmoke\] advanced tooltip of a damaged iron sword with lore: [0-9]+ line\(s\), lore true, attributes true, durability true" "$LOG"
check_absent "the mixin is no longer retargeted into a body nothing calls" \
  "retargeted guest mixin fabric-item-api-v1.*ItemStackMixin" "$LOG"
check_absent "the stale 'recorded but not applied' claim is gone" \
  "recorded but not applied" "$LOG"
# malilib keeps its mods' number formats (%02d, %.2f) through a @ModifyArgs on Language.loadFromJson(InputStream,
# BiConsumer) — on the merged base a stub passing a no-op lambda to NeoForge's three-argument body, which the rebind
# now follows (gate M46 proves the formats). RED with M9_EXTRA_JVM=-Dforbric.mixinStubRebind=off.
check "malilib's language format hook reaches the body the game calls" \
  "MixinLanguage: malilib_onLoadCustomText now targets net.minecraft.locale.Language.loadFromJson\(Ljava/io/InputStream;Ljava/util/function/BiConsumer;Ljava/util/function/BiConsumer;\)V" "$LOG"
# malilib's onGetTooltipComponentsLast (required: defaultRequire=1) is an @Inject after addToTooltip ordinal 23 of
# vanilla's tooltip body — BLOCK_STATE's call — and on the merged base that body is only NeoForge's renamed
# addDetailsToTooltipComponents, which nothing calls: NeoForge draws its lines from one appender per component. The hook
# is relayed to the kernel's slot after BLOCK_STATE's appender (MixinTooltipSlotRelay): its injector leaves the mixin,
# which reads FIT, and the bridge Mixin merges into ItemStack runs where vanilla's body ran the hook — the smoke's
# tooltip draws through it. Nothing marks malilib's row. RED with M9_EXTRA_JVM=-Dforbric.tooltipSlotRelay=off: R3 binds
# the hook in the renamed body again, where it never runs (these four fail; the row is marked, the strict acceptance
# holds); with -Dforbric.mixinRetarget.renameCensus.uncalled=off as well it binds nowhere, a confirmed required loss that
# stops this STRICT client.
check "malilib's last tooltip hook is relayed to NeoForge's tooltip slot after BLOCK_STATE's lines" \
  "retargeted guest mixin malilib.*MixinItemStack — onGetTooltipComponentsLast\(.* → addDetailsToTooltip\(.* after:net/minecraft/core/component/DataComponents\.BLOCK_STATE \(.*verdict PARTIAL→FIT" "$LOG"
check "and NeoForge's tooltip draws it there" \
  "Tooltips\] fi\.dy\.masa\.malilib\.mixin\.item\.MixinItemStack\.onGetTooltipComponentsLast, written into vanilla's tooltip body, is drawn in NeoForge's tooltip after DataComponents\.BLOCK_STATE" "$LOG"
check "and it ran when the smoke drew a tooltip" \
  "Tooltips\] fi\.dy\.masa\.malilib\.mixin\.item\.MixinItemStack\.onGetTooltipComponentsLast ran in NeoForge's tooltip after DataComponents\.BLOCK_STATE" "$LOG"
python3 - "$RUNDIR/.forbric-kernel/compatibility-report.json" <<'PY_MALILIB'
import json, pathlib, sys
report = json.loads(pathlib.Path(sys.argv[1]).read_text())
last = [row for row in report['findings'] if 'MixinItemStack#onGetTooltipComponentsLast' in row['id'] and row['confidence'] != 'RESOLVED']
ok = not last
print('[kernel] PASS malilib\'s last tooltip hook marks no row: it runs' if ok
      else '[kernel] FAIL malilib\'s last tooltip hook is still reported: ' + str(last))
raise SystemExit(0 if ok else 1)
PY_MALILIB
[ $? -eq 0 ] || FAIL=1

step "an access directive the kernel already satisfies does not mark its mod (must PASS)"
# fabric-biome-api's widener asks for ChunkGenerator.featuresPerStep as vanilla's Supplier. MinecraftForge re-typed
# that field to its own ClearableLazy, and the merged base that kept only that declaration left the widener matching
# nothing and the mod marked. NeoForge's base declares the field as vanilla's Supplier, so the widener matches at ACCESS
# and makes the field public non-final, which is its whole job. Asserted: the directive is not reported unmatched in
# any form, and no row is marked for it.
check_absent "fabric-biome-api's widener is not left unmatched" \
  "Forbric/Access\] AW directive from [^ ]*fabric-biome-api" "$LOG"
check_absent "and its mod is not marked for it" \
  "Forbric/Access\] AW directive from fabric-biome-api.*the mod is marked" "$LOG"

step "no row says the same thing twice (must PASS)"
# A reason is often SEVERAL clauses already joined with "; " — one repair naming two things it could not do —
# and the dedup compared the whole incoming text to each existing clause, so the same multi-clause reason
# arriving twice was printed twice. fabric-item-api's tooltip row read that way on the Mods screen and in the
# load report. Checked over the whole report rather than that one row: a repeated reason is a reporting defect
# wherever it appears, and pinning the row would go stale the moment the pack changes.
# M9_LOAD_REPORT_DEDUP_BEGIN — the contract test runs this exact step against a fixture report.
python3 - "$RUNDIR/.forbric-kernel/load-report.txt" <<'PY_DEDUP'
from pathlib import Path
import sys, json
report = Path(sys.argv[1])
if not report.is_file():
    facts = report.with_name('compatibility-report.json')
    if facts.is_file():
        data = json.loads(facts.read_text(encoding='utf-8'))
        mods = data.get('mods', [])
        if data.get('schemaVersion') == 1 and data.get('confirmedRequired') == 0 and mods \
                and all(mod['status'] == 'OK' for mod in mods) and not data.get('catalogFailures'):
            print('[kernel] PASS all runtime mods report OK; no failure-only text report is expected')
            raise SystemExit(0)
    print(f'[kernel] FAIL no load report at {report}')
    raise SystemExit(1)
bad = []
for line in report.read_text(encoding='utf-8').splitlines():
    clauses = [c.strip() for c in line.split('; ') if c.strip()]
    if len(clauses) != len(set(clauses)):
        bad.append(line.strip()[:120])
if bad:
    for line in bad:
        print(f'[kernel] FAIL a load-report row repeats a reason: {line}')
    raise SystemExit(1)
print('[kernel] PASS no load-report row repeats a reason')
PY_DEDUP
[ $? -eq 0 ] || FAIL=1
# M9_LOAD_REPORT_DEDUP_END

step "fabric-resource-conditions' reload-listener mixin applies, so nothing has to take it over (must PASS)"
# fabric-resource-conditions' SimpleJsonResourceReloadListenerMixin could not apply here for a long time: NeoForge's
# patch of scanDirectory made the value Optional and reordered the lambda's captures, so the descriptor Mixin expects
# was not the one the mod was built against. The kernel then did that job one level down, on ConditionalOps' own
# funnel, and SupersededMixins resolved the failure so the mod was not marked for a loss that did not happen.
#
# Since MixinDecodeScopeAdapter (2b9c8baa) carries the mixin's source decode guard and its closed marker consumer
# into the native parse scope, it is judged FIT and applies whole: Fabric's own guard judges those files, and the
# kernel's funnel stands aside for any input a completed source guard already judged. So the line asserted is the
# adapter keeping the guard, and the superseded resolution is now a regression, not a pass -- it means the mixin
# failed and fell back. RED with M9_EXTRA_JVM=-Dforbric.decodeSourceScopes=off (the mixin fails and is superseded
# again). MixinDecodeScopeAdapterTest greps the adapter's real output with the first pattern;
# KernelMixinErrorHandlerTest runs the block between the markers against the handler's and the proof's own output.
check "its source decode guard is kept as it is handed to Mixin" \
  "Forbric/Mixin\] net\.fabricmc\.fabric\.mixin\.resource\.conditions\.SimpleJsonResourceReloadListenerMixin retains source decode guards" "$LOG"
# M9_SUPERSEDED_MIXIN_BEGIN
check_absent "it applied: it never failed, and no repair had to supersede it" \
  "Forbric/Mixin\].*SimpleJsonResourceReloadListenerMixin (failed to apply|is superseded)" "$LOG"
check_absent "and its mod is not marked" \
  "Forbric/Mixin\].*SimpleJsonResourceReloadListenerMixin.*is marked" "$LOG"
# M9_SUPERSEDED_MIXIN_END
# A decode no source guard owns -- a datapack registry element through ConditionalOps -- is still judged, by the
# kernel asking Fabric's own evaluator. RED with M9_EXTRA_JVM=-Dforbric.fabricConditions=off.
check "and the conditions no source guard owns are still judged" \
  "Forbric/Conditions\] a native decode without a completed source guard asks Fabric's resource-condition evaluator directly" "$LOG"

step "the carrier's own screens have their own text (must PASS)"
# The carrier keeps a second translation table beside Minecraft's, because the text on it -- the loading screen,
# the mod list, the branding line under the logo -- has to render before a resource pack exists. FMLTranslations
# reads only that table and NEVER the resource manager, and a missing key there renders as the key itself. NeoForge
# fills it in exactly one place, inside the client mod loader the kernel replaces, so the table stayed empty: a
# Forbric client showed "fml.menu.branding" under the logo and "fml.button.continue.launch" on the button that leaves
# the loading screen. (MinecraftForge's table and its check went with the MinecraftForge carrier in Stage 4.)
#
# The probe key is asserted, not just the count: a table that loaded the WRONG file is still a broken screen, and
# that failure used to look identical to a healthy one in the log.
check "NeoForge's own screens have their text" \
  "Forbric/Lang\] neoforge carrier: [0-9]+ built-in translation\(s\) loaded; 'fml.menu.branding' resolves" "$LOG"
check_absent "and no carrier loaded a table without its own keys in it" \
  "Forbric/Lang\].*still does not resolve" "$LOG"
# (The check that both carriers' namespaces were visible to the resource manager read the kernel's client-resource
# preload, which filled the manager before mod setup for MinecraftForge's sake. NeoForge runs its client setup before
# the first reload, as this client now does, so the preload and that check went in Stage 4 C3.)

step "the world is on disk before the process ends (must PASS)"
# A real player Alt+F4'd and lost a minute of play: IntegratedServer.stopServer runs teardownPublishedState
# FIRST and unguarded, and MinecraftServer.stopServer -- which writes players and worlds -- second, so one throw
# on the way out ended the process with level.dat at the last autosave. The repair is a two-instruction exception
# range; what is asserted here is the OUTCOME, because a handler that exists and a save that runs are different
# claims and only the second is the one that matters.
# Fabric's own Hooks.startClient runs main and then client from inside Minecraft.<init>, after instance = this.
# The kernel ran main in its pre-Minecraft registration window, where getInstance() is null -- so the thread name
# is the assertion: "main" is the pre-Minecraft window, "Render thread" is the constructor.
# A @Group is a mod's own statement that some of its alternatives are MEANT to miss — they are the shapes other
# game versions have. Anything the kernel does to injection points has to leave those alone, and the cost of not
# doing so is the whole mixin class: Iris' LevelRenderer group took every shader hook in it down with one.
check_absent "no callback group is broken by a point the kernel moved" \
  "Callback group @Group.*failed injection check" "$LOG"

# Asserted on the POST, not on the transformer's line: the seam being in the bytecode is what the census proves,
# and what a player gets is the event actually firing while a tooltip is built.
# Asserted on the transformer, not the runtime line: the splitter only announces itself once a Fabric packet
# context exists to bind, and this pack has no mod that needs one — what must hold here is that the seam is in.
check "every block state's cache is computed" \
  "\[Forbric/Lifecycle\] initialised [1-9][0-9]* block state cache\(s\)" "$LOG"

# Lithium computes its per-state flags in ONE pass, fired from FuelValues.vanillaBurnTimes, and throws rather
# than computing a state it missed later. Any state registered after that pass needs the same callback. The
# kernel does not know whose pass it is: it recognises any closed per-element walk of a platform registry, proved
# from data and control flow (RegistryWalkProof) whatever loop the mod wrote -- an iterator loop, an index loop
# over size()/byId, or forEach on the registry or its sequential stream -- that gives every element the same
# public no-argument interface callback(s) exactly once and unconditionally, and after which the method does
# nothing observable but further walks. It records which elements each walk reached, and at each registration
# close runs the same callback on the ones it did not ("[Forbric/Lifecycle] completed N registry element
# callback(s) for late registrations"). In this pack the walker is Lithium's, over the block-state registry,
# which is the one the check below names.
#
# Measured on this pack (2026-10-09): the pass fires at WORLD START, from the kernel's fuel bridge running
# vanillaBurnTimes' return hooks, i.e. after the last registration window. So every state exists when it walks,
# nothing is late, and the completion line correctly never appears here — the old "re-ran Lithium's pass over
# all N states" check only passed because the old repair ran Lithium's pass itself, early. What this pack CAN
# assert is that the walk is recognised and that Lithium never meets a state without its flags. The late
# completion itself, and the line it prints, are M9MechanismLinesContractTest's.
check "a closed block-state walk is instrumented" \
  "\[Forbric/RegistryCallbacks\] [^ ]+ is a closed walk of the block-state registry with [1-9][0-9]* per-element callback\(s\)" "$LOG"
check_absent "no block state is left without a mod's per-state flags" \
  "Could not initialize block state flags" "$LOG"

check "NeoForge's splitter encodes in Fabric's packet context" \
  "\[Forbric/Net\] .*GenericPacketSplitter.encode now runs inside the connection's Fabric packet context" "$LOG"

# Asked of a listener, not of a log line: the smoke probe (KernelClientSmoke.probeTooltip) registers a NeoForge
# ItemTooltipEvent listener that adds one line to its sword's tooltip, as Architectury and RarityCore add theirs. The
# game posts the event from getTooltipLines (EventHooks.onItemTooltip), so the listener is heard once and its line drawn
# once; 0 is a body that never posts it, 2 a second post beside the game's. RED with
# M9_EXTRA_JVM=-Dforbric.clientSmokeTooltipEvent=off.
check "a NeoForge mod can add a line to an item's tooltip" \
  "ClientSmoke\] a NeoForge ItemTooltipEvent listener on that tooltip: heard 1 time\(s\), its line drawn 1 time\(s\)" "$LOG"

check "Fabric main entrypoints run where Fabric runs them" \
  "\[Render thread/INFO\]: \[Forbric/Fabric\] invoked [1-9][0-9]* Fabric main entrypoint\(s\) in the Minecraft.<init> window" "$LOG"
check_absent "and not in the pre-Minecraft window" \
  "\[main/INFO\]: \[Forbric/Fabric\] invoked [0-9]+ Fabric main entrypoint" "$LOG"

# The datapack-registry declaration initialises RegistryDataLoader, whose initialiser runs Fabric mod code
# (WorldWeaver's datapack entrypoints ride a TAIL injector there). Declared from the pre-Minecraft window it ran
# before every Fabric main with minecraft:root frozen; on the sweep pack that threw "Registry is already frozen" and
# poisoned world loading for the session. It follows the mains into Minecraft.<init>, so the thread is the evidence
# again. -Dforbric.datapackDeclarationAfterFabric=off declares from the pre-Minecraft window and turns both red.
check "datapack registries are declared after the Fabric mains" \
  "\[Render thread/INFO\]: \[Forbric/Lifecycle\] posted datapack-registry declaration to" "$LOG"
check_absent "and not before them" \
  "\[main/INFO\]: \[Forbric/Lifecycle\] posted datapack-registry declaration" "$LOG"

check "the save ran on the way out"        "Saving worlds"                                    "$LOG"
check "and it finished"                    "ThreadedAnvilChunkStorage: All dimensions are saved" "$LOG"
check_absent "nothing aborted the stop"    "Exception stopping the server"                    "$LOG"

step "no class the client wove declares one lambda name twice (must PASS)"
# The full chain as Mixin wove it: every class Mixin wove, every mod's mixins applied, exported by Mixin itself -- so
# BEFORE the kernel's post-Mixin passes (NativeCoremodParity, PostMixinFixups, UncalledValueRelay, the conflicts pass,
# codec-return arbitration, callback priority; KernelMixinBootstrap), whose output this scan does not see. Two methods
# with one lambda$ name in one class is the shape the merged base produced (MinecraftForge's
# and NeoForge's bodies of one method each kept their lambdas) and that a mixin then bound to the wrong one of; the
# pruner that answered it went in Stage 4 because NeoForge's base carries no lambda name twice. The staged census test
# proves that for the base, its twins and the compat repairs; this proves it for the classes as woven, guest mixins
# included (C3: 1,227 classes, 0 at d253a14d). The count is the denominator: an export that never ran finds nothing.
python3 - "$RUNDIR/.mixin.out/class" <<'PY_DUPSCAN'
import os, struct, sys
root = sys.argv[1]
def method_names(data):
    if data[:4] != b'\xca\xfe\xba\xbe':
        raise ValueError('not a class file')
    count = struct.unpack('>H', data[8:10])[0]
    utf8, i, slot = {}, 10, 1
    while slot < count:
        tag = data[i]
        if tag == 1:
            n = struct.unpack('>H', data[i + 1:i + 3])[0]
            utf8[slot] = data[i + 3:i + 3 + n].decode('utf-8', 'replace'); i += 3 + n
        elif tag in (3, 4, 9, 10, 11, 12, 17, 18): i += 5
        elif tag in (5, 6): i += 9; slot += 1
        elif tag in (7, 8, 16, 19, 20): i += 3
        elif tag == 15: i += 4
        else: raise ValueError('constant pool tag %d' % tag)
        slot += 1
    i += 6
    i += 2 + 2 * struct.unpack('>H', data[i:i + 2])[0]
    def members(i):
        out = []
        count, i = struct.unpack('>H', data[i:i + 2])[0], i + 2
        for _ in range(count):
            out.append(utf8[struct.unpack('>H', data[i + 2:i + 4])[0]])
            attrs, i = struct.unpack('>H', data[i + 6:i + 8])[0], i + 8
            for _ in range(attrs):
                i += 6 + struct.unpack('>I', data[i + 2:i + 6])[0]
        return out, i
    _, i = members(i)
    methods, _ = members(i)
    return methods
classes, dupes = 0, []
for base, _, files in os.walk(root):
    for f in files:
        if not f.endswith('.class'):
            continue
        path = os.path.join(base, f)
        with open(path, 'rb') as fh:
            names = method_names(fh.read())
        classes += 1
        seen = {}
        for n in names:
            if n.startswith('lambda$'):
                seen[n] = seen.get(n, 0) + 1
        dupes += ['%s.%s x%d' % (os.path.relpath(path, root)[:-6], n, c) for n, c in sorted(seen.items()) if c > 1]
print('[kernel] the mixin export holds %d woven class(es)' % classes)
if classes < int(os.environ.get('M9_DUPSCAN_MIN_CLASSES', '500')):
    print('[kernel] FAIL the mixin export is too small to say anything (%d class(es)): did -Dmixin.debug.export reach the client?' % classes)
    raise SystemExit(1)
for d in dupes[:20]:
    print('[kernel]   ' + d)
print(('[kernel] PASS no woven class declares one lambda$ name twice (%d classes)' % classes) if not dupes
      else ('[kernel] FAIL %d lambda$ name(s) declared twice in one woven class' % len(dupes)))
raise SystemExit(0 if not dupes else 1)
PY_DUPSCAN
[ $? -eq 0 ] || FAIL=1

step "nothing leaked past main"
# Vanilla logs this ~15s after main returns when a non-daemon thread is still alive — a leaked mod thread.
check_absent "no thread leaked past main"   "Client shutdown from post-main"                   "$LOG"

# M9_COMPATIBILITY_REPORT_BEGIN
if python3 - "$RUNDIR/.forbric-kernel/compatibility-report.json" "$COMPAT_STARTED_NS" <<'PY_COMPAT'
import json, pathlib, sys
path = pathlib.Path(sys.argv[1])
assert path.is_file() and path.stat().st_mtime_ns >= int(sys.argv[2]), 'missing or stale compatibility evidence'
report = json.loads(path.read_text())
assert report['schemaVersion'] == 1 and report['policy'] == 'STRICT', 'diagnostic continuation cannot satisfy acceptance'
required = [row for row in report['findings'] if row['confidence'] == 'CONFIRMED' and row['required']]
assert report['confirmedRequired'] == len(required) == 0, 'confirmed required losses: ' + str([row['id'] for row in required])
assert not any(row['status'] == 'FAILED' for row in report.get('catalogFailures', [])), 'unclassified initialization failure'
PY_COMPAT
then echo "[kernel] PASS fresh strict compatibility evidence has no required losses"
else echo "[kernel] FAIL strict compatibility acceptance — see compatibility-report.json"; FAIL=1
fi
# M9_COMPATIBILITY_REPORT_END

step "a NeoForge mod's multipart entity is tracked on the client with all its parts (must PASS)"
# A multipart entity is where a client once disconnected: the merged base's tracking callback (Forbric 0.3.x and earlier)
# read the other family's part array, which is null for a NeoForge mod's entity. This pack has no NeoForge multipart mod,
# so a second, small client runs with TofuCraft's (and its library bagus_lib, both from client-popular) and the smoke
# summons TofuCraft's shudofuspider and vanilla's ender dragon beside the player, then reads on the CLIENT whether each is
# there with every part its getParts() answers in the level's part list. C3 measured 7 of 7 and 8 of 8. The dragon is
# the control that must always hold; the spider is the subject. A client that disconnected never says anything, so
# the clean-leave line is asserted too.
MP_RUNDIR="${M9_MULTIPART_RUNDIR:-$BUILD/gate-m9-multipart}"
refuse_shared_rundir "$MP_RUNDIR"
MP_MODS="${M9_MULTIPART_MODS:-$KERNEL/run/client-popular/mods}"
MP_LOG="$BUILD/gate-m9-multipart.log"
MP_JARS=("$(ls "$MP_MODS"/tofucraft-*.jar 2>/dev/null | head -1)" "$(ls "$MP_MODS"/bagus_lib-*.jar 2>/dev/null | head -1)")
if [ -z "${MP_JARS[0]}" ] || [ -z "${MP_JARS[1]}" ]; then
  echo "[kernel] FAIL no tofucraft-*.jar and bagus_lib-*.jar in $MP_MODS (set M9_MULTIPART_MODS)"; FAIL=1
else
  rm -rf "$MP_RUNDIR"
  mkdir -p "$MP_RUNDIR/mods" "$MP_RUNDIR/saves" "$MP_RUNDIR/quickPlay"
  cp "${MP_JARS[@]}" "$MP_RUNDIR/mods/"
  cp -R "$RUNDIR/saves/$WORLD" "$MP_RUNDIR/saves/"
  printf 'version:4903\nonboardAccessibility:false\npauseOnLostFocus:false\ntutorialStep:none\nlang:en_us\n' > "$MP_RUNDIR/options.txt"
  : > "$MP_LOG"
  FORBRIC_JVM="${FORBRIC_JVM:-} -Dforbric.clientSmoke=true -Dforbric.clientSmokeWorld=$WORLD -Dforbric.clientSmokeReadyTicks=60 -Dforbric.clientSmokeMultipart=80 -Dforbric.clientSmokeMultipartTypes=tofucraft:shudofuspider,minecraft:ender_dragon -Dforbric.clientSmokeDisconnectTicks=180 ${M9_MULTIPART_EXTRA_JVM:-}" \
  RUNDIR="$MP_RUNDIR" "$KERNEL/run/launch-kernel-client.sh" \
    --quickPlayPath "$MP_RUNDIR/quickPlay/log.json" --quickPlaySingleplayer "$WORLD" > "$MP_LOG" 2>&1 &
  MP_PID=$!
  echo "[kernel] multipart client pid=$MP_PID ($(ls -1 "$MP_RUNDIR/mods" | paste -sd' ' -))"
  for i in $(seq 1 300); do
    kill -0 "$MP_PID" 2>/dev/null || break
    grep -qE 'ClientSmoke\] clean disconnect observed|Game crashed|Mod Loading has failed|Failed to load level data' \
         "$MP_RUNDIR/logs/latest.log" 2>/dev/null && break
    sleep 1
  done
  for i in $(seq 1 25); do kill -0 "$MP_PID" 2>/dev/null || break; sleep 1; done
  stop_tree "$MP_PID"
  wait "$MP_PID" 2>/dev/null
  cat "$MP_RUNDIR/logs/latest.log" >> "$MP_LOG" 2>/dev/null || true
  for TYPE in tofucraft:shudofuspider minecraft:ender_dragon; do
    LINE=$(grep -aoE "multipart: $TYPE tracked on the client: multipart=[a-z]+, -?[0-9]+ part\(s\) from its getParts\(\), [0-9]+ of them" "$MP_LOG" | head -1)
    PARTS=$(printf '%s' "$LINE" | sed -E 's/.*, (-?[0-9]+) part\(s\).*/\1/')
    LISTED=$(printf '%s' "$LINE" | sed -E 's/.*getParts\(\), ([0-9]+) of them/\1/')
    case "$LINE" in
      *multipart=true*) if [ "${PARTS:-0}" -ge 1 ] && [ "$PARTS" = "$LISTED" ]; then
                          echo "[kernel] PASS $TYPE is tracked on the client with all its parts ($LISTED of $PARTS in the level's part list)"
                        else
                          echo "[kernel] FAIL $TYPE is tracked on the client with all its parts (${LISTED:-?} of ${PARTS:-?})"; FAIL=1
                        fi ;;
      *) echo "[kernel] FAIL $TYPE was not reported as a multipart entity on the client: ${LINE:-$(grep -aoE "multipart: no $TYPE[^\[]*" "$MP_LOG" | head -1)}"; FAIL=1 ;;
    esac
  done
  check_absent "the multipart probe did not fail" "multipart probe failed" "$MP_LOG"
  check "the multipart client left the world cleanly" "ClientSmoke\] clean disconnect observed" "$MP_LOG"
  check_absent "and it did not crash" "Preparing crash report" "$MP_LOG"
  rm -rf "$MP_RUNDIR"
fi

step "M9 result"
if [ "$FAIL" -eq 0 ]; then
  echo "[kernel] ✅ M9 CLIENT GATE GREEN — Fabric + NeoForge client entered a world and left it cleanly"
else
  echo "[kernel] ❌ M9 CLIENT GATE RED — see $LOG"
fi
exit "$FAIL"
