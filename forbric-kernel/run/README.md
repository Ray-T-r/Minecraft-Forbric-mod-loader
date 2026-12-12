# Kernel development and verification

Start from the repository root with a full **JDK 25+** and **Python 3.9+**. No Fabric substrate checkout,
player installer, existing game installation, or manually assembled game jars are required for the new
workflow. `tools/dev.py` uses the installer's artifact builder and the kernel from your current source.

## Start a development instance

```bash
python3 tools/dev.py client
```

On Windows, use `py tools/dev.py client` (or `python` if that is your Python command). The first run
prepares the game automatically: it downloads Minecraft 26.2, builds NeoForge's patched game, the NeoForge
carrier and the vanilla-reference sidecar, checks their links, downloads platform libraries/assets and pinned
Fabric API/Energy APIs, builds the NeoForge canary mod the unit tests read (`forbric-loader/run/livemod-src-neoforge`,
as `build-testmods.sh` does), then builds and launches the kernel. Later launches reuse those inputs and rebuild
changed kernel source.

Everything goes under `forbric-kernel/.dev/`: `minecraft/` holds upstream downloads and build caches,
`staged/run/` holds the assembled game inputs, `api/` holds the compile APIs, `client/` and `server/`
hold separate instances. That directory is ignored by Git. Put development mods in the instance's `mods/`;
Fabric API and Energy are included automatically. First preparation needs network access and several
minutes; Gradle caches its dependencies and preparation verifies downloaded file hashes.

For a dedicated server, accept Minecraft's EULA for the development instance:

```bash
python3 tools/dev.py server --accept-eula
```

New development servers bind to localhost and allow the client's local identity; edit `server.properties`
inside the instance if your testing needs other settings. The server console is interactive: type `stop`
to save and shut down. The client uses a local development
identity; these commands are for local development, not authenticated online play.

You can also use Gradle (Windows: `gradlew.bat`):

```bash
cd forbric-kernel
./gradlew prepareDev
./gradlew runClient
# Or: ./gradlew runServer -Pforbric.acceptEula
```

Keep preparation and launch in **separate invocations**. The runtime source set is wired when Gradle
configures the build, before preparation has written the jars. The one-command Python entry point handles
this separation automatically.

## Check the environment and customize a launch

```bash
python3 tools/dev.py doctor          # read-only; exit 2 means preparation is needed
python3 tools/dev.py prepare         # prepare/download without launching
python3 tools/dev.py client --dry-run # build and print the command without opening a game window
python3 tools/dev.py client --jvm=-Xmx4G -- --width 1280 --height 720
```

| Option | Environment variable | Default |
| --- | --- | --- |
| `--mc-dir` | `MC_DIR` | `.dev/minecraft/`; an existing Minecraft directory can be used explicitly |
| `--staged` | `FORBRIC_OLD` | `.dev/staged/`; the directory **containing** `run/` |
| `--instance` | `RUNDIR` | `.dev/client/` or `.dev/server/` |
| `--natives` | `NATIVES_DIR` | `.dev/natives/<platform-architecture>/` |
| `--java` | `FORBRIC_JAVA`, then `JAVA_HOME`, then PATH | JDK home or Java executable |
| Repeat `--jvm=...` | — | Additional JVM arguments |

The portable launcher uses native Java classpath separators and a Java argument file, so Windows paths
with spaces and long classpaths work. Windows Unicode arguments travel through UTF-8 JSON and
classpath entries through URL-encoded manifests, avoiding native-launcher codepage conversion. Only macOS receives `-XstartOnFirstThread`. Native libraries are
selected for the chosen JVM architecture. Developer launches use strict compatibility decisions.

Gradle also accepts `-Pforbric.python=<executable>`, `-Pforbric.instance=<directory>` and
`-Pforbric.dryRun`. Compilation overrides remain `-Pforbric.stagedRoot=<run directory>`,
`-Pforbric.mcLibraries=<libraries directory>`, `-Pforbric.fabricApi=<jar>` and
`-Pforbric.rebornEnergy=<jar>`. A partial staged tree fails with a prerequisite error.

## Know what a green result means

| Entry point | What it verifies |
| --- | --- |
| `cd forbric-kernel && ./gradlew build` (JDK 21+ on a fresh clone) | Boot compilation and available unit tests; with prepared inputs, also builds the game side |
| `python3 tools/dev.py test` / `./gradlew check` | Unit suite, available transfer tests, Python tooling self-tests and packaged installer link-gate positive/negative controls |
| `python3 tools/dev.py tool-test` / `./gradlew toolTest` | Development, evidence, soak and world-parity tools' self-tests; no game jars required |
| `python3 tools/dev.py integration` / `./gradlew integrationTest` | Unit, transfer and tool suites with strict enforcement: missing game inputs, zero tests or **any skipped assertion fail** |
| `python3 tools/dev.py gate --gate m0` | Existing full staged-build/discovery/link/oracle gate, using its documented mod sets |
| `python3 tools/dev.py gate --gate m33-transfer` | A particular real-instance gate; [the gate table](../../introduction.md#16-build-and-test) lists coverage |

Gradle prints test and skip counts, and HTML reports live in `forbric-kernel/build/reports/tests/`.
A boot-only build cannot prove the game or mods work. `integration` prepares the base game automatically,
but the full suite also needs the particular third-party fixtures named in its reports (Create, Carpet,
compatibility packs, etc.). It fails when those are missing rather than claiming complete coverage.
On a freshly prepared clone every test that needs only the base game runs: the tests read Minecraft's jar
and libraries from the directory Gradle compiled against (passed as `MC_DIR`) and the pinned Fabric API
from `.dev/api/`, so what remains skipped, and listed in the report, is the third-party packs alone.

Legacy `gate-m*.sh` checks are Bash integration tools with gate-specific packs, worlds and platform
assumptions; they are not a fresh-clone smoke test. They remain runnable at their original paths, and
`gate-m0.sh` retains its no-skips contract. CI runs the boot build plus tool checks without game files,
and separately checks the portable tools and packaged link gate on Windows, Linux and macOS. Without game files
about a third of the unit tests skip; CI holds that set to `src/test/skip-baseline/ci-unstaged.tsv`
(`./gradlew check -Pforbric.skipBaseline=ci-unstaged`), so a test that starts skipping fails the job. If your
change makes a test skip there, or stop skipping, update that file in the same commit: the failing job prints the
`+`/`-` lines, and its `kernel-test-results` artifact holds the complete `skips-actual-ci-unstaged.tsv`.

## Spend verification time where it can still find something

A full round used to sweep every gate five or six times (each lane, its reviewers' replays, the merger, VERIFY in
English, VERIFY in Chinese), several of them on the same tree, plus the unit suite in a single JVM each time. Most
of that re-derived verdicts that were already known. The tools now skip that part, and nothing runs in Chinese any
more (below); use them by tier:

| Tier | Run | Why that is enough |
| --- | --- | --- |
| While changing code | the unit tests of the area, then `gates-all.sh --only <gate> ...` for the gates that exercise it | a red here is cheap to act on; the full sweep comes later anyway |
| Before merging a lane | `gates-all.sh -j 4`, or the full unit suite alone when the lane sweeps no gate | gate-m0 runs the full unit suite inside the sweep (with the one opt-in fixture, and red on any skip), so a separate suite before it runs the same tests twice; the verdict cache re-runs only the gates whose inputs changed since the last GREEN on this machine, in any worktree |
| After a merge / VERIFY | `gates-all.sh -j 4` | a sweep of a tip another tree already swept is answered from the cache |
| Release acceptance | `gates-all.sh --release` (never cached, no skip allowed), plus the soak | an acceptance is a fresh measurement by definition |

**No Chinese run.** Only four things change with the language -- the load report, the merge report, the crash
analysis and DialogLang's windows (the dependency dialog, the compatibility confirmation, the crash-suspects offer, a
refused mod's finding) -- and every log line a gate asserts on is English in any locale (lane ZH, 2026-11-15: a full
zh sweep differed from the English one in no verdict). The normal unit suite forces zh_CN and English on each
component that reads the locale and asserts both texts (KernelLoadReportTest, MergeReportTest, CrashAttributionTest,
DisabledModsTest, MinecraftForgeRefusalTest, DialogLangTest, DependencyDialogTest), so there is no zh suite and no zh
sweep. `FORBRIC_JVM` still reaches every gate's game JVMs (`test_gate_locale.py`), for any flag a run needs.

A reviewer who wants to reproduce a lane's sweep rather than read it passes `--no-cache`, and so does anyone who
changed a fixture *world* by hand (the cache keys on jars and sources, not on saves). A cached line says so:
`RESULT gate-mN.sh GREEN (exit=0; cached: same inputs went GREEN at <time>)`, and its log is that run's log, so
`[kernel] PASS` counts still read real output. The unit suite now runs in up to four worker JVMs
(`-Pforbric.testForks=1` restores the single-JVM run when a test is suspected of depending on another's state).

## Repository navigation

| Location | Purpose |
| --- | --- |
| `tools/dev.py`, `tools/test_dev.py` | Current portable development entry point and its tests |
| `forbric-kernel/src/test/`, `src/transferTest/` | Gradle-managed unit and transfer-engine tests |
| `forbric-kernel/canary/` | Tracked probe-mod source; generated jars go to `run/canary/` |
| `forbric-kernel/run/gate-m*.sh`, `build-*-canary.sh` | Legacy integration gates and their fixture builders |
| `forbric-kernel/run/compat/` | Compatibility sweep, evidence and platform tools; see [PROTOCOL.md](compat/PROTOCOL.md) |
| `forbric-kernel/.dev/`, `run/client-*/`, `run/server-*/` | Ignored local runtime state |
| `forbric-kernel/build/` | Build outputs, test reports and gate logs |
| `forbric-kernel/src/main/java/net/forbric/kernel/linkcheck/` | Standalone link checker bundled into the installer (`:linkCheckJar`) |
| `forbric-kernel-installer/` | Current player installer and the artifact pipeline reused by `devToolsJar` |
| `forbric-loader/`, `forbric-installer/` | Retired first-generation boot and installer modules |

Keep new probes under `forbric-kernel/canary/` and verification tools under `run/compat/`, rather than
inside an instance directory. The old scripts retain their paths because existing gates and external
automation call them directly; use the entry points above instead of choosing among them by filename.
