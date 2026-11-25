#!/usr/bin/env python3
"""Compile the fluid probes and compare server runs with and without MixinFluidReactionAdapter's neighbour-change replay.

fabric-block-api's FluidFlowEvents veto and Create Fly's lava reaction are cancellable HEAD @Injects on vanilla's
LiquidBlock.shouldSpreadLiquid, which vanilla asks on placement and on a neighbour change; the gate's own Fabric capture
probe (canary/fluidhead/capture) is a reaction INSIDE that method, at its first setBlockAndUpdate, with the method's
locals captured, plus a HEAD hook that counts entries. NeoForge's base asks the method on placement only (its
neighborChanged asks NeoForge's FluidInteractionRegistry), so without the kernel every handler runs on placement alone.
The fixed run (STRICT, the replay: the neighbour change asks vanilla's method again) must pass every case and announce the
replay of every loaded mixin; the replay-off run (-Dforbric.fluidReactionNeighbourChange.replay=off: one copied handler
per mixin) must fail exactly the captured reaction on a neighbour change, which no copied handler can be handed the
locals of; the off run (-Dforbric.fluidReactionNeighbourChange=off) must fail exactly the neighbour-change cases and
announce nothing.
"""
import argparse
from datetime import datetime
import json
import os
from pathlib import Path
import shutil
import subprocess
import tempfile
import zipfile

# Pass in every run: placement asks vanilla's method on NeoForge's base, and an un-vetoed neighbour change asks the registry.
CONTROLS = {'place.veto', 'neighbor.allow.reaction', 'place.capture.reaction'}
CREATE_CONTROLS = {'create.place.reaction'}
# Fail with the neighbour-change repair off: the handlers then run where NeoForge's base runs them, on placement alone.
# A copied HEAD handler (the replay off) still carries them.
HEAD = {'neighbor.veto', 'neighbor.veto.reaction', 'neighbor.capture.open'}
CREATE_HEAD = {'create.neighbor.reaction'}
# Fail without the replay too: the reaction reads vanilla's locals, which only vanilla's method, asked again, hands it.
CAPTURE = {'neighbor.capture.reaction'}
OFF = '-Dforbric.fluidReactionNeighbourChange=off'
REPLAY_OFF = '-Dforbric.fluidReactionNeighbourChange.replay=off'
CAPTURE_MIXIN = 'forbric.fluidcapture.mixin.LiquidBlockCaptureMixin'


def nested(jar, prefix, into):
    """The first nested jar of `jar` whose name starts with META-INF/jars/<prefix>, extracted into `into`."""
    with zipfile.ZipFile(jar) as outer:
        for name in outer.namelist():
            if name.startswith('META-INF/jars/' + prefix) and name.endswith('.jar'):
                path = into / Path(name).name
                path.write_bytes(outer.read(name))
                return path
    raise SystemExit(f'{jar} has no nested {prefix}*.jar')


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--fabric-api', type=Path, required=True, help='fabric-api 0.161.0+26.2 or later (fabric-block-api 3.1.0+)')
    parser.add_argument('--create', type=Path, help='Create Fly (adds its lava + honey cases)')
    parser.add_argument('--staged-root', type=Path, help='The staged run directory (default: $FORBRIC_OLD/run)')
    parser.add_argument('--output', type=Path, help='A new directory for logs, worlds and reports')
    parser.add_argument('--off', default=OFF, help='JVM switch of the negative run (default: the neighbour-change repair off). '
                        'Any other switch only reports which cases fail, without asserting them.')
    args = parser.parse_args()
    kernel = Path(__file__).resolve().parents[2]
    stage = (args.staged_root or Path(os.environ.get('FORBRIC_OLD', kernel.parent / 'forbric-loader')) / 'run').resolve()
    mc = stage.parent / 'minecraft'
    if not (mc / 'versions/26.2/26.2.json').is_file():
        mc = Path(os.environ.get('MC_DIR', Path.home() / 'Library/Application Support/minecraft'))
    output = (args.output or kernel / 'build/verification' / ('fluid-head-' + datetime.now().strftime('%Y%m%d-%H%M%S'))).resolve()
    output.mkdir(parents=True, exist_ok=False)
    root = kernel / 'canary/fluidhead'
    game = stage / 'neoforge-patched/patched-mc-neoforge-26.2.jar'
    neo = stage / 'neoforge-runtime/neoforge-runtime.jar'
    mods = [args.fabric_api.resolve()] + ([args.create.resolve()] if args.create else [])
    for path in [game, neo, *mods]:
        if not path.is_file():
            parser.error(f'Missing prerequisite: {path}')
    vanilla = mc / 'versions/26.2/26.2.jar'
    sponge = sorted((mc / 'libraries/net/fabricmc/sponge-mixin').glob('*/sponge-mixin-*.jar'))
    sponge = Path(os.environ['FORBRIC_SPONGE_MIXIN']) if os.environ.get('FORBRIC_SPONGE_MIXIN') else sponge[-1] if sponge else None
    for path in [vanilla, sponge]:
        if path is None or not path.is_file():
            parser.error(f'Missing prerequisite for the Fabric capture probe: {path or mc / "libraries/net/fabricmc/sponge-mixin"} '
                         '(set FORBRIC_SPONGE_MIXIN to a sponge-mixin jar)')
    libraries = []
    for lib in json.loads((mc / 'versions/26.2/26.2.json').read_text())['libraries']:
        path = lib.get('downloads', {}).get('artifact', {}).get('path')
        if path and (mc / 'libraries' / path).is_file():
            libraries.append(mc / 'libraries' / path)

    def build(temp, name, sources, classpath, extra):
        classes = temp / (name + '-classes')
        subprocess.run(['javac', '-proc:none', '--release', '21', '-cp', os.pathsep.join(map(str, classpath)),
                        '-d', str(classes), *map(str, sorted(sources.rglob('*.java')))], check=True)
        jar_path = output / (name + '.jar')
        with zipfile.ZipFile(jar_path, 'w', zipfile.ZIP_DEFLATED) as jar:
            for path in sorted(classes.rglob('*.class')):
                jar.write(path, path.relative_to(classes).as_posix())
            for source, arc in extra:
                jar.write(source, arc)
        return jar_path

    with tempfile.TemporaryDirectory(prefix='fluid-head-probe-', dir=output) as temp:
        temp = Path(temp)
        cp = [game, neo, nested(mods[0], 'fabric-block-api-v1-', temp), nested(mods[0], 'fabric-api-base-', temp), *libraries]
        probe = build(temp, 'forbricfluidheadprobe', root / 'src', cp, [(root / 'META-INF/neoforge.mods.toml', 'META-INF/neoforge.mods.toml')])
        # The capture probe is a Fabric mod, compiled against vanilla as Fabric mods are.
        capture = build(temp, 'forbricfluidcapture', root / 'capture/src', [vanilla, sponge, *libraries],
                        [(root / 'capture/fabric.mod.json', 'fabric.mod.json'),
                         (root / 'capture/forbricfluidcapture.mixins.json', 'forbricfluidcapture.mixins.json')])
    controls = CONTROLS | (CREATE_CONTROLS if args.create else set())
    head = HEAD | (CREATE_HEAD if args.create else set())
    expected = len(controls | head | CAPTURE)
    port = int(os.environ.get('GATE_PORT', '0'))
    results = {}
    switches = {'off': args.off, 'replay-off': REPLAY_OFF, 'fixed': ''}
    for index, phase in enumerate(('off', 'replay-off', 'fixed')):
        run = output / phase
        (run / 'mods').mkdir(parents=True)
        shutil.copy2(probe, run / 'mods' / probe.name)
        shutil.copy2(capture, run / 'mods' / capture.name)
        for mod in mods:
            shutil.copy2(mod, run / 'mods' / mod.name)
        (run / 'server.properties').write_text(
            f'server-ip=127.0.0.1\nserver-port={port + index if port else 0}\nlevel-name=world\nlevel-type=minecraft:flat\n'
            'generate-structures=false\nonline-mode=false\nmax-tick-time=-1\npause-when-empty-seconds=0\n'
            'view-distance=2\nsimulation-distance=2\nspawn-protection=0\n')
        env = dict(os.environ, FORBRIC_OLD=str(stage.parent), RUNDIR=str(run),
                   FORBRIC_COMPAT_POLICY='strict' if phase == 'fixed' else 'continue',
                   FORBRIC_JVM=os.environ.get('FORBRIC_JVM', '') + ' -Xmx3G' + (' ' + switches[phase] if switches[phase] else ''))
        with (run / 'console.log').open('w') as log:
            subprocess.run([str(kernel / 'run/launch-kernel-server.sh')], env=env,
                           stdin=subprocess.DEVNULL, stdout=log, stderr=subprocess.STDOUT, check=True, timeout=600)
        text = (run / 'console.log').read_text(errors='replace')
        if 'All dimensions are saved' not in text:
            raise RuntimeError(f'{phase}: server did not complete normal shutdown')
        cases = json.loads((run / 'fluid-head-probe.json').read_text())['cases']
        names = {c['name'] for c in cases}
        if len(cases) != expected or names != controls | head | CAPTURE:
            raise RuntimeError(f'{phase}: expected the {expected} cases {sorted(controls | head | CAPTURE)}, got {sorted(names)}')
        failed = {c['name'] for c in cases if not c['pass']}
        lines = [line.split('[Forbric/Mixin] ', 1)[1] for line in text.splitlines()
                 if '[Forbric/Mixin] ' in line and ' now also runs on a neighbour change' in line]
        replays = sorted({line.split(': ')[0] for line in lines if "with this mixin's handlers in it" in line})
        wraps = sorted({line.split(': ')[0] for line in lines if "with this mixin's handlers in it" not in line})
        relayed = sorted({line.split('[Forbric/Mixin] ', 1)[1].split(': ')[0] for line in text.splitlines()
                          if '[Forbric/Mixin] ' in line and 'is asked again by' in line})
        results[phase] = {'switch': switches[phase], 'passed': len(cases) - len(failed), 'failed': sorted(failed),
                          'wrapped': wraps, 'replayed': replays, 'relayed': relayed,
                          'details': {c['name']: c['detail'] for c in cases if not c['pass']}}
        print(f'{phase}: {len(cases) - len(failed)}/{len(cases)} cases passed, wraps {wraps}, replays {replays}')
    (output / 'summary.json').write_text(json.dumps(results, indent=2) + '\n')
    off, arms, fixed = results['off'], results['replay-off'], results['fixed']
    if fixed['failed']:
        raise SystemExit(f'Fixed run failed {fixed["failed"]}: {fixed["details"]}')
    want = {'net.fabricmc.fabric.mixin.block.LiquidBlockMixin', CAPTURE_MIXIN} | ({'com.zurrtum.create.mixin.LiquidBlockMixin'} if args.create else set())
    if fixed['wrapped'] or not want <= set(fixed['replayed']):
        raise SystemExit(f'Fixed run must announce the replay of {sorted(want)} and no copied handler: '
                         f'replays {fixed["replayed"]}, wraps {fixed["wrapped"]}')
    if set(arms['failed']) != CAPTURE:
        raise SystemExit(f'Replay-off control failed: it failed {arms["failed"]}, expected exactly {sorted(CAPTURE)}: {arms["details"]}')
    if arms['replayed'] or not want <= set(arms['wrapped']):
        raise SystemExit(f'Replay-off control must copy a handler of each of {sorted(want)} and replay none: '
                         f'wraps {arms["wrapped"]}, replays {arms["replayed"]}')
    if args.off != OFF:
        print(f'fluid-head gate: fixed run passes; with {args.off} the run failed {off["failed"]} (reported, not asserted)')
        return
    if set(off['failed']) != head | CAPTURE:
        raise SystemExit(f'Negative control failed: off failed {off["failed"]}, expected exactly {sorted(head | CAPTURE)}')
    if off['wrapped'] or off['replayed']:
        raise SystemExit(f'Negative control failed: off still wrapped {off["wrapped"]} or replayed {off["replayed"]}')
    print('fluid-head gate: PASS')


if __name__ == '__main__':
    main()
