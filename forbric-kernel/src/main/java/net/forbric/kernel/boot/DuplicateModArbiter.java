/*
 * Copyright 2026 The Forbric Project
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

package net.forbric.kernel.boot;

import java.io.InputStream;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.BiPredicate;
import java.util.jar.JarFile;
import java.util.zip.ZipEntry;

import net.fabricmc.api.EnvType;
import net.forbric.api.DiscoveredMod;
import net.forbric.api.Ecosystem;
import net.forbric.kernel.discovery.EarlyServiceJars;
import net.forbric.kernel.discovery.ForbricModDiscoverer;
import net.forbric.kernel.discovery.LoaderPluginJudge;
import net.forbric.kernel.fabric.FabricModMetadataParser;
import net.forbric.kernel.fabric.KernelModMetadata;
import net.forbric.kernel.util.Caught;
import net.forbric.kernel.util.ForbricLog;

/**
 * Arbitrates TWO SEPARATE JARS that declare the SAME mod id — the case that appears the moment a Fabric modpack and
 * a NeoForge modpack are merged into one instance.
 *
 * <p><b>Why this is not part of {@link MultiLoaderArbiter}.</b> That one arbitrates ONE jar declaring several loader
 * manifests, and is keyed by jar path; it cannot see two files sharing an id. The two arbitrations also have
 * opposite effects on the classpath: {@code suppressedFor(jar, mine)} means "this jar acts as one family" and the
 * jar STAYS on the classpath, because the winning family needs its classes. Cross-jar means the jar is superseded
 * by a different file and must come OFF, or the losing copy still shadows classes (first-URL-wins: 662 of the
 * Fabric Sodium jar's 777 classes were measured as shadowed by the NeoForge one) and still contributes its mixin
 * configs — which nothing dedupes by mixin CLASS, only by config NAME, with {@code required} stripped, so a double
 * apply is silent. Folding the two together would make {@code suppressedFor} mean two things.
 *
 * <p><b>Reading ids.</b> Forge family via {@link ForbricModDiscoverer}; Fabric via
 * {@link FabricModMetadataParser}, deliberately NOT the metadata-package reader — only the parser reads
 * {@code environment}, and the runtime Fabric scanner filters on it. Arbitrating with a reader blind to
 * {@code environment} would let a client-only Fabric jar win an id on a dedicated server and then be dropped by the
 * environment filter, leaving the mod loaded by NOBODY. Claims are made on the declared id only, never on
 * {@code provides} aliases — {@code sodium-fabric} provides {@code indium}, and an alias claim would suppress a
 * real Indium jar.
 *
 * <p>Composes with the per-jar arbiter: {@link MultiLoaderArbiter#ownerOf} runs first, and only the ids declared
 * under that ecosystem count, so a universal jar enters as exactly one claim.
 *
 * <p>Switches: {@code -Dforbric.crossJarArbitration=off} disables it entirely;
 * {@code -Dforbric.modOwner=sodium=fabric,lithostitched=neoforge} overrides individual mods;
 * {@code -Dforbric.multiLoaderPreference} (shared with {@link MultiLoaderArbiter}) sets the global order.
 * {@link DisabledMods}' {@code forbric-disabled.txt} is applied here too, with the switch on or off: it is the
 * player's own list of jars not to load, not an arbitration.
 */
public final class DuplicateModArbiter {
	static final String SWITCH = "forbric.crossJarArbitration";
	static final String OWNER_OVERRIDE = "forbric.modOwner";
	/** The player-facing override file, next to {@code mods/}. See {@link #loadOverrideFile}. */
	static final String OVERRIDE_FILE = "forbric-mods.txt";

	/** One jar's claim: the ecosystem it loads as, and the mod ids it declares under that ecosystem. */
	public record Claim(Path jar, Ecosystem ecosystem, List<String> modIds,
			Map<String, String> versions) {
		public Claim(Path jar, Ecosystem ecosystem, List<String> modIds) {
			this(jar, ecosystem, modIds, Map.of());
		}

		String versionOf(String modId) {
			return versions.getOrDefault(modId, "0");
		}
	}

	/**
	 * A mod id whose jar for {@code ecosystem} was suppressed, so that ecosystem lost the mod's IDENTITY even
	 * though the winner still supplies its classes.
	 *
	 * <p>This is the residual of arbitration, and it is narrow but real. Two builds of the same multiloader mod are
	 * 98–100% the same classes — measured on the two packs: ferritecore and YACL are identical, lithostitched
	 * differs by 2 + 8 platform-glue classes, Jade by 20 + 8. So a mod on the LOSING side still links against the
	 * winner's copy and still sees the content the winner registered. What it cannot see is the mod itself:
	 * {@code ModList.get().isLoaded(id)} answers false, and a mod that gates an integration on that check silently
	 * disables it. Registering a presence-only container on the losing side closes exactly that gap and nothing
	 * more.
	 */
	public record Alias(String modId, Ecosystem ecosystem, String version) {
	}

	/**
	 * Which jars must not be loaded, who owns each contested id, and which ecosystems need a presence alias.
	 *
	 * <p>{@code rescueJars} is the subset the class loader may still serve a missing class from (see
	 * ForbricClassLoader.setRescueJars). It is NOT every suppressed jar: discovery must skip every unselected
	 * physical candidate, but only the other ecosystem's build of a mod that did load may lend it a class. A
	 * losing JarJar version would mix two builds of one library, a side-excluded jar would make client-only
	 * code loadable on a server, and a losing root's nested tree was never meant to run (PLAN.md:63).
	 *
	 * <p>{@code independent} maps each unselected jar that claims a loaded mod's id but shares none of its classes to
	 * the selected jar it shares nothing with: two different mods under one id (two independent ports), not two builds
	 * of one mod. Never a rescue jar; see {@link #independentImplementations}.
	 *
	 * <p>{@code crossEcosystemIds} is the subset of {@code ownerByModId}'s keys whose claimants span more than one
	 * ecosystem — the ids a player can actually switch between loaders in {@code forbric-mods.txt} and that
	 * {@link MergeReport} reports. Same-ecosystem duplicates (such as a Fabric library bundled by two Fabric mods)
	 * stay in {@code ownerByModId} for internal callers without pretending to be a cross-ecosystem merge.
	 */
	public record Decision(Set<Path> suppressedJars, Map<String, Path> ownerByModId, List<Alias> aliases, Set<Path> rescueJars,
			Map<Path, Path> independent, Set<String> crossEcosystemIds) {
		/** The top-level-only passes, where every suppressed jar is exactly such another-ecosystem build. */
		public Decision(Set<Path> suppressedJars, Map<String, Path> ownerByModId, List<Alias> aliases) {
			this(suppressedJars, ownerByModId, aliases, suppressedJars);
		}

		public Decision(Set<Path> suppressedJars, Map<String, Path> ownerByModId, List<Alias> aliases, Set<Path> rescueJars) {
			this(suppressedJars, ownerByModId, aliases, rescueJars, Map.of());
		}

		public Decision(Set<Path> suppressedJars, Map<String, Path> ownerByModId, List<Alias> aliases, Set<Path> rescueJars,
				Map<Path, Path> independent) {
			this(suppressedJars, ownerByModId, aliases, rescueJars, independent, Set.copyOf(ownerByModId.keySet()));
		}

		public boolean suppressed(Path jar) {
			return jar != null && suppressedJars.contains(jar.toAbsolutePath());
		}

		/** The aliases this ecosystem must publish so {@code isLoaded(id)} answers for mods it lost. */
		public List<Alias> aliasesFor(Ecosystem ecosystem) {
			List<Alias> mine = new ArrayList<>();
			for (Alias alias : aliases) {
				if (alias.ecosystem() == ecosystem) mine.add(alias);
			}
			return mine;
		}

		public static Decision none() {
			return new Decision(Set.of(), Map.of(), List.of());
		}
	}

	private static volatile Decision cached;
	private static volatile Path cachedDir;
	private static volatile EnvType cachedSide;
	private static volatile NestedCandidatePlan wholeInstancePlan;

	/**
	 * What the top-level pass claimed, kept so the nested pass can arbitrate over the UNION rather than over the
	 * nested jars alone. Without them a nested jar could only ever be compared with other nested jars, and a
	 * library nested beside a top-level copy of itself would still load twice.
	 */
	private static volatile List<Claim> topLevelClaims = List.of();
	private static volatile List<Alias> topLevelAliases = List.of();

	private DuplicateModArbiter() {
	}

	/**
	 * The decision this boot already made, or {@link Decision#none()} if arbitration has not run.
	 *
	 * <p>For consumers that run after {@code KernelBoot} decided and must not re-scan — notably
	 * {@code KernelModLoader}, which publishes the NeoForge presence aliases long after the mods directory was
	 * walked.
	 */
	public static synchronized Decision current() {
		return cached != null ? cached : Decision.none();
	}

	/**
	 * The jar this boot loads that declares {@code modId} (spelling-normalised as arbitration compares ids), or
	 * {@code null} when none does or arbitration has not run.
	 *
	 * <p>Asked about a refused MinecraftForge build. A refused jar claims nothing ({@link #claimOf}), so it never
	 * becomes the losing duplicate of the NeoForge or Fabric build of the same mod beside it — which is exactly the
	 * shape of a player who downloaded every file a mod page offered. Without this question its refusal was a
	 * confirmed, required finding on the shared id: it stopped a dedicated server over a mod that loads, and marked the
	 * row of the build that does load DEGRADED with "it is not loaded". With it, the refusal is a note naming the file
	 * that supplies the mod.
	 *
	 * <p>Read from the whole-instance plan when there is one — nested candidates included, only what it selected —
	 * and from the top-level claims otherwise; a suppressed or switched-off jar never answers.
	 */
	public static synchronized Path loadedClaimant(String modId) {
		if (modId == null || modId.isBlank()) return null;
		String wanted = JointCandidateSelector.key(modId);
		Decision decision = current();
		NestedCandidatePlan plan = wholeInstancePlan;
		List<Claim> claims = plan != null ? plan.inventory().claims() : topLevelClaims;
		for (Claim claim : claims) {
			if (decision.suppressed(claim.jar())) continue;
			if (plan != null && !plan.selected().contains(claim.jar())) continue;
			for (String id : claim.modIds()) {
				if (JointCandidateSelector.key(id).equals(wanted)) return claim.jar().toAbsolutePath();
			}
		}
		return null;
	}

	/** Forgets the decision — for tests, and so a re-launch in one process re-arbitrates. */
	public static synchronized void reset() {
		DisabledMods.reset();
		NeoEarlyLocators.reset();
		net.forbric.kernel.fabric.EnvironmentExcludedMods.reset();
		cached = null;
		cachedDir = null;
		cachedSide = null;
		wholeInstancePlan = null;
		topLevelClaims = List.of();
		topLevelAliases = List.of();
		fileOverrides = Map.of();
	}

	/** Scans {@code modsDir} once and arbitrates. Repeat calls for the same directory return the same decision. */
	public static synchronized Decision arbitrate(Path modsDir, EnvType envType) {
		return arbitrate(modsDir, envType, null);
	}

	/**
	 * As {@link #arbitrate(Path, EnvType)}, holding nested Fabric mods' {@code minecraft} requirements against
	 * {@code minecraftVersion} ({@code null}: not judged). See {@link net.forbric.kernel.fabric.NestedFabricRequirements}.
	 */
	public static synchronized Decision arbitrate(Path modsDir, EnvType envType, String minecraftVersion) {
		// Before any jar of mods/ is read as a mod, as genuine FML locates its early-service jars before its mod
		// discovery: such a jar declares no mod, whichever pass asks (EarlyServiceJars).
		EarlyServiceJars.locate(modsDir);
		if (minecraftVersion != null) {
			net.forbric.kernel.metadata.forge.EcosystemVersions.recordMinecraft(minecraftVersion);
		}
		if ("off".equalsIgnoreCase(System.getProperty(SWITCH, "on"))) {
			wholeInstancePlan = null;
			cached = null; cachedDir = null; cachedSide = null;
			ForbricLog.warn("[Forbric/DupeId] cross-jar arbitration DISABLED (-D%s=off) — two jars sharing a mod id "
					+ "will BOTH load, shadowing each other's classes and applying each other's mixins", SWITCH);
			// The switch turns off arbitration, not the player's own list. Cached, because the seeder asks
			// current() rather than being handed this, and would otherwise list a jar nobody loaded.
			Set<Path> disabled = DisabledMods.load(modsDir == null ? null : modsDir.getParent(), modsDir);
			Set<Path> wrongGame = scanWrongGameOnly(modsDir, minecraftVersion, disabled);
			Set<Path> excluded = new LinkedHashSet<>(disabled);
			excluded.addAll(wrongGame);
			if (excluded.isEmpty()) return Decision.none();
			cached = new Decision(Set.copyOf(excluded), Map.of(), List.of(), Set.of());
			cachedDir = modsDir;
			cachedSide = envType;
			return cached;
		}
		if (cached != null && modsDir != null && modsDir.equals(cachedDir) && envType == cachedSide) return cached;

		Path rundir = modsDir == null ? null : modsDir.getParent();
		loadOverrideFile(rundir);
		// Read before the scan, so a switched-off jar never becomes a claim: it cannot win an id, lose one to a
		// build that is also off, or have its nested jars inventoried.
		Set<Path> disabled = DisabledMods.load(rundir, modsDir);
		List<Alias> universalAliases = new ArrayList<>();
		Set<Path> wrongGame = new LinkedHashSet<>();
		List<Claim> claims = scan(modsDir, envType, universalAliases, disabled, minecraftVersion, wrongGame);
		topLevelClaims = List.copyOf(claims);
		topLevelAliases = List.copyOf(universalAliases);
		Decision decision;
		if (claims.isEmpty()) {
			wholeInstancePlan = null;
			decision = new Decision(Set.of(), Map.of(), List.copyOf(universalAliases));
		} else {
			NestedCandidateInventory scanned = NestedCandidateInventory.scan(claims,
					rundir.resolve(".forbric-kernel").resolve("candidates"), envType,
					net.forbric.kernel.fabric.NestedFabricRequirements.Platform.running(minecraftVersion));
			List<Claim> all = scanned.claims();
			Map<String, Ecosystem> overrides = new LinkedHashMap<>();
			for (Claim claim : all) for (String id : claim.modIds()) { Ecosystem forced = overrideFor(id); if (forced != null) overrides.put(id, forced); }
			int limit = Math.max(1, Math.min(1_000_000, Integer.getInteger("forbric.arbitrationMaxNodes", 100_000)));
			// Fabric Loader's one mod per id, provides included, among what arbitration chose (FabricUniqueIds); deciding
			// it before the selection let a build arbitration then dropped push its rival out. Each mod that loses a
			// rivalry is excluded (with the other builds of its id that lose the same way to a jar in mods/), and
			// arbitration runs again only where another build of something left out is there to take its place; what
			// merely went with a loser is decided afresh each round. Bounded: each round excludes more.
			NestedCandidateInventory inventory = scanned;
			Set<Path> outForIds = new LinkedHashSet<>();
			Map<Path, String> everLeftOut = new LinkedHashMap<>();
			JointCandidateSelector.Result selection;
			net.forbric.kernel.fabric.FabricUniqueIds.Outcome<Path> unique;
			int rounds = 0;
			for (int round = 1; ; round++) {
				rounds = round;
				List<JointCandidateSelector.Rule> contracts = CandidateContractScanner.scanPhysical(inventory.claims(), envType,
						inventory.symbolOwners());
				selection = ReachableCandidateSelector.solve(inventory, contracts, preference(), nestedPreference(), overrides, limit);
				unique = inventory.oneModPerId(selection.selected(), outForIds);
				unique.leftOut().forEach(everLeftOut::putIfAbsent);
				Map<Path, String> outvoted = inventory.outvoted(unique, outForIds);
				if (outvoted.isEmpty()) break;
				outForIds.addAll(outvoted.keySet());
				if (!scanned.anotherBuildOf(unique.leftOut().keySet(), outForIds, selection.selected())) break;
				if (round == ONE_MOD_PER_ID_ROUNDS) {
					ForbricLog.warn("[Forbric/JiJ] one mod per id still left mods out after %d arbitration rounds; using the last", round);
					break;
				}
				inventory = scanned.withExcluded(outForIds);
			}
			var result = unique.leftOut().isEmpty() ? selection : withoutLeftOut(selection, unique.leftOut().keySet());
			// Every round's verdicts, once, for what did not load in the end.
			Map<Path, String> idOut = new LinkedHashMap<>();
			everLeftOut.forEach((path, why) -> { if (!result.selected().contains(path)) idOut.put(path, why); });
			if (!idOut.isEmpty() || !unique.keptBack().isEmpty()) {
				ForbricLog.info("[Forbric/JiJ] one mod per id: decided in %d arbitration round(s)", rounds);
			}
			inventory.logOneModPerId(idOut, unique.keptBack());
			wholeInstancePlan = new NestedCandidatePlan(inventory, result,
					new net.forbric.kernel.fabric.NestedFabricRequirements.Resolution<>(idOut, unique.keptBack()));
			reportSelection(all, result, overrides);
			// A parent the scan stopped inside has nested jars nobody examined, and both discoveries read only
			// this plan, so they will not load. That must stop or prompt, not pass as a quiet suspicion.
			for (var issue : inventory.issues()) if (issue.bound() && result.selected().contains(issue.source())) {
				String owner = wholeInstancePlan.ownerOf(issue.source());
				net.forbric.api.CompatibilityFindings.record(new net.forbric.api.CompatibilityFinding("arbitration:inventory", owner,
						"Bundled libraries", "arbitration:inventory", net.forbric.api.CompatibilityFinding.Confidence.CONFIRMED, true,
						"Some libraries bundled in this mod were not examined and will not be loaded", List.of(issue.source() + ": " + issue.detail())));
			}
			List<Alias> aliases = new ArrayList<>(universalAliases); aliases.addAll(inventory.universalAliases());
			decision = decisionFromSelection(all, aliases, "whole-instance", result, inventory::payloadRelated);
			Set<Path> suppressed = new LinkedHashSet<>(decision.suppressedJars());
			for (var node : inventory.nodes().values()) if (!result.selected().contains(node.path())) suppressed.add(node.path());
			// One listing per jar for both class comparisons below.
			Map<Path, Set<String>> read = new HashMap<>();
			Map<Path, Path> independent = independentImplementations(inventory, result, read);
			decision = new Decision(Set.copyOf(suppressed), decision.ownerByModId(), decision.aliases(),
					rescuable(inventory, result, independent.keySet()), Map.copyOf(independent), decision.crossEcosystemIds());
			reportIndependent(inventory, independent);
			// Each physical candidate owns only its own classes. Do not count losing nested classes as a root's.
			for (String line : divergenceReport(all, decision, read)) ForbricLog.info("%s", line);
		}
		Set<Path> excludedRoots = new LinkedHashSet<>(disabled);
		excludedRoots.addAll(wrongGame);
		decision = withDisabled(decision, excludedRoots);
		writeOverrideTemplate(rundir, decision);
		MergeReport.write(rundir, modsDir, decision);
		cached = decision;
		cachedDir = modsDir;
		cachedSide = envType;
		return decision;
	}

	/**
	 * {@code decision} with the player's switched-off jars added to what is suppressed and to nothing else.
	 *
	 * <p>Not rescue jars. A rescue jar is another ecosystem's build of a mod that IS loaded, lending a class the
	 * winner lacks; a switched-off jar is a mod the player asked not to run, and serving its classes on demand
	 * would run it piecemeal.
	 */
	static Decision withDisabled(Decision decision, Set<Path> disabled) {
		if (disabled.isEmpty()) return decision;
		Set<Path> suppressed = new LinkedHashSet<>(decision.suppressedJars());
		suppressed.addAll(disabled);
		return new Decision(Set.copyOf(suppressed), decision.ownerByModId(), decision.aliases(), decision.rescueJars(),
				decision.independent(), decision.crossEcosystemIds());
	}

	/**
	 * Unselected candidates that are another ecosystem's build of a mod that did load: every id they claim is
	 * owned by a selected build of a different ecosystem, and they were themselves reachable (a root, or a child
	 * of a selected parent). Side-excluded jars, same-ecosystem version losers, anonymous libraries and anything
	 * inside a losing root are left out, and so is a jar in {@code independent}: a different mod that only shares
	 * the id has no platform half to lend, only an implementation nobody set up.
	 */
	static Set<Path> rescuable(NestedCandidateInventory inventory, JointCandidateSelector.Result result, Set<Path> independent) {
		Set<Path> rescue = new LinkedHashSet<>(otherBuilds(inventory, result).keySet());
		rescue.removeAll(independent);
		return Set.copyOf(rescue);
	}

	/** The rescue candidates before the class comparison, each with the selected nodes that own its ids. */
	private static Map<Path, Set<Path>> otherBuilds(NestedCandidateInventory inventory, JointCandidateSelector.Result result) {
		Map<String, Set<Ecosystem>> winners = new HashMap<>();
		Map<String, Set<Path>> owners = new HashMap<>();
		for (var node : inventory.nodes().values()) {
			if (!result.selected().contains(node.path()) || node.claim() == null) continue;
			for (String id : node.claim().modIds()) {
				winners.computeIfAbsent(JointCandidateSelector.key(id), k -> new HashSet<>()).add(node.claim().ecosystem());
				owners.computeIfAbsent(JointCandidateSelector.key(id), k -> new LinkedHashSet<>()).add(node.path());
			}
		}
		Map<Path, Set<Path>> builds = new LinkedHashMap<>();
		for (var node : inventory.nodes().values()) {
			if (result.selected().contains(node.path()) || node.excluded() || node.claim() == null || node.claim().modIds().isEmpty()) continue;
			boolean reachable = inventory.installed(node.path())
					|| inventory.edges().stream().anyMatch(e -> e.child().equals(node.path()) && result.selected().contains(e.parent()));
			boolean otherBuild = node.claim().modIds().stream().allMatch(id -> {
				Set<Ecosystem> families = winners.get(JointCandidateSelector.key(id));
				return families != null && !families.contains(node.claim().ecosystem());
			});
			if (!reachable || !otherBuild) continue;
			Set<Path> selected = new LinkedHashSet<>();
			for (String id : node.claim().modIds()) selected.addAll(owners.get(JointCandidateSelector.key(id)));
			builds.put(node.path(), selected);
		}
		return builds;
	}

	/**
	 * Other-ecosystem candidates of a loaded mod's id that share NONE of its classes: two different mods under one id,
	 * not two builds of one mod. Create Fly (Fabric, {@code com.zurrtum.create}, 4641 classes) and Create: Adapted
	 * (NeoForge, {@code com.simibubi.create}) both declare {@code create} and share no class name.
	 *
	 * <p>Rescue and the presence alias were designed for the other shape: two builds of one multiloader mod are 98-100%
	 * the same class names (Jade, lithostitched, ferritecore, YACL, sodium with its bundled half counted), and the loser
	 * only adds a few platform-glue classes. Nothing checked that premise. For an independent port, rescue served its
	 * whole implementation class by class, static initialisers included, to whatever linked against it.
	 *
	 * <p>Measured by class names only, and leaning to "one mod" wherever that is unclear, since that keeps today's
	 * rescue. Each side is the jar's whole tree: its own classes (top level, anonymous bundled jars, bundled jars of the
	 * same id) and its bundled LIBRARIES (bundled jars claiming another id); the winner's side is the selected jars that
	 * own the id with their selected bundled jars. A name counts as shared when one side has it as its own and the other
	 * has it at all: a build that inlines its common half matches the other build that bundles it as a separate mod.
	 * So does a name in the same namespace (first two package segments) as the winner's own classes: thin platform
	 * wrappers of one mod ({@code io.nebula.fabric} beside {@code io.nebula.neoforge}) may share no class, never an
	 * author's namespace, while the two Create ports do not even share that ({@code com.zurrtum} vs {@code com.simibubi}).
	 * Not counted: a name both sides only bundle as a library, and one the launch classpath or a loaded jar outside the
	 * winner's tree also serves (a library both happen to carry). Independent means the loser has classes of its own,
	 * the winner has classes, and nothing is shared: zero, the measured line that separates every real double build seen
	 * so far from the one real independent pair. An empty or unreadable side proves nothing; the jar stays a rescue jar.
	 * Two unrelated ports under one generic namespace ({@code io.github}) read as one mod and keep the old rescue.
	 *
	 * @return loser path → the first selected jar that owns one of its ids
	 */
	static Map<Path, Path> independentImplementations(NestedCandidateInventory inventory, JointCandidateSelector.Result result,
			Map<Path, Set<String>> read) {
		Map<Path, Path> independent = new LinkedHashMap<>();
		for (var candidate : otherBuilds(inventory, result).entrySet()) {
			var loser = inventory.nodes().get(candidate.getKey());
			Set<String> keys = new HashSet<>();
			for (String id : loser.claim().modIds()) keys.add(JointCandidateSelector.key(id));
			Tree mine = Tree.of(inventory, Set.of(candidate.getKey()), keys, null, read);
			Tree theirs = Tree.of(inventory, candidate.getValue(), keys, result.selected(), read);
			if (mine.own().isEmpty() || theirs.own().isEmpty() && theirs.library().isEmpty()) continue;
			Set<String> namespaces = new HashSet<>();
			for (String name : theirs.own()) { String namespace = namespace(name); if (namespace != null) namespaces.add(namespace); }
			boolean shared = false, own = false;
			for (String name : mine.own()) {
				boolean common = theirs.own().contains(name) || theirs.library().contains(name) || namespaces.contains(namespace(name));
				// Once the loser is known to bring a class of its own, only the names both sides carry still matter.
				if (!common && own) continue;
				if (onTheLaunchClasspath(name) || servedOutside(name, theirs.nodes(), inventory, result, read)) continue;
				if (common) { shared = true; break; }
				own = true;
			}
			for (String name : mine.library()) {
				if (shared || !theirs.own().contains(name)) continue;
				if (!onTheLaunchClasspath(name) && !servedOutside(name, theirs.nodes(), inventory, result, read)) shared = true;
			}
			if (own && !shared) independent.put(candidate.getKey(), candidate.getValue().iterator().next());
		}
		return independent;
	}

	/**
	 * The classes of a jar's tree, split by whose they are: {@code own} (the roots, anonymous bundled jars and bundled
	 * jars claiming one of {@code keys}) and {@code library} (bundled jars claiming another id). {@code selected} null
	 * walks every bundled jar; otherwise only selected ones. A jar that cannot be listed contributes nothing.
	 */
	private record Tree(Set<Path> nodes, Set<String> own, Set<String> library) {
		static Tree of(NestedCandidateInventory inventory, Set<Path> roots, Set<String> keys, Set<Path> selected,
				Map<Path, Set<String>> read) {
			Set<Path> nodes = new LinkedHashSet<>(roots);
			Set<String> own = new HashSet<>(), library = new HashSet<>();
			for (Path root : roots) { Set<String> names = classEntries(root, read); if (names != null) own.addAll(names); }
			java.util.ArrayDeque<Path> pending = new java.util.ArrayDeque<>(roots);
			while (!pending.isEmpty()) {
				Path parent = pending.removeFirst();
				for (var edge : inventory.edges()) {
					if (!edge.parent().equals(parent) || selected != null && !selected.contains(edge.child()) || !nodes.add(edge.child())) continue;
					pending.add(edge.child());
					var child = inventory.nodes().get(edge.child());
					Set<String> names = classEntries(edge.child(), read);
					if (names == null) continue;
					boolean ownId = child == null || child.claim() == null || child.claim().modIds().isEmpty()
							|| child.claim().modIds().stream().anyMatch(id -> keys.contains(JointCandidateSelector.key(id)));
					(ownId ? own : library).addAll(names);
				}
			}
			return new Tree(nodes, own, library);
		}
	}

	/**
	 * The first two segments of a dotted class name's package (the whole package when it has fewer), or null in the
	 * default package: the namespace an author keeps one mod's builds in ({@code net.caffeinemc}, {@code com.simibubi}).
	 */
	private static String namespace(String dottedName) {
		int last = dottedName.lastIndexOf('.');
		if (last < 0) return null;
		String pkg = dottedName.substring(0, last);
		int first = pkg.indexOf('.');
		int second = first < 0 ? -1 : pkg.indexOf('.', first + 1);
		return second < 0 ? pkg : pkg.substring(0, second);
	}

	/** A loaded jar outside {@code tree} serves {@code name}: a library both sides carry, not a half they share. */
	private static boolean servedOutside(String name, Set<Path> tree, NestedCandidateInventory inventory,
			JointCandidateSelector.Result result, Map<Path, Set<String>> read) {
		for (Path selected : result.selected()) {
			if (tree.contains(selected) || !inventory.nodes().containsKey(selected)) continue;
			Set<String> names = classEntries(selected, read);
			if (names != null && names.contains(name)) return true;
		}
		return false;
	}

	/**
	 * Says, once per pair, that two different mods share an id: only one runs, nothing of the other is lent to the
	 * mods that need it, and a mod written for the other one will not find its classes. A note on the id, which the
	 * loaded mod also answers to: it marks nothing, since the mod that loaded is fine. A mixin written for the other
	 * one is named on its own mod's row when it is woven (ArbitratedAwayClasses, kind INDEPENDENT).
	 */
	private static void reportIndependent(NestedCandidateInventory inventory, Map<Path, Path> independent) {
		for (var pair : independent.entrySet()) {
			var loser = inventory.nodes().get(pair.getKey());
			var winner = inventory.nodes().get(pair.getValue());
			if (loser == null || loser.claim() == null || winner == null || winner.claim() == null) continue;
			String id = loser.claim().modIds().getFirst();
			String detail = pair.getKey().getFileName() + " (" + loser.claim().ecosystem() + ") and " + pair.getValue().getFileName()
					+ " (" + winner.claim().ecosystem() + ") share none of their classes: they are two different mods that both use the id "
					+ id + ", not two builds of one mod. Only " + pair.getValue().getFileName() + " runs, and mods made for "
					+ pair.getKey().getFileName() + " will not find its classes";
			ForbricLog.info("[Forbric/DupeId] %s", detail);
			net.forbric.api.CompatibilityFindings.record(new net.forbric.api.CompatibilityFinding("arbitration:independent:" + id, id,
					"Two mods with one id", "arbitration:" + pair.getKey().getFileName(), net.forbric.api.CompatibilityFinding.Confidence.SUSPECTED,
					false, detail, List.of("loaded=" + pair.getValue(), "not loaded=" + pair.getKey(), "shared classes=0")));
		}
	}

	/** For discovery only: another mods directory or physical side must never borrow this plan. */
	public static NestedCandidatePlan planned(Path modsDir, EnvType side) {
		return modsDir != null && modsDir.equals(cachedDir) && side == cachedSide ? wholeInstancePlan : null;
	}

	public static NestedCandidatePlan currentPlan() { return wholeInstancePlan; }

	/**
	 * The SECOND pass: the same arbitration, over the nested jars both families extract out of their mods.
	 *
	 * <p>A JarJar/JiJ child is not in {@code mods/}, so {@link #arbitrate(Path, EnvType)} never saw it — and each
	 * loader only dedupes against its own family ({@code KernelFabricLoader.register} drops a duplicate Fabric id,
	 * {@code KernelModLoader} the same for {@code @Mod}), so nobody was checking across. A library nested by a
	 * Fabric mod AND by a MinecraftForge mod therefore loaded twice, once per ecosystem, and initialised twice.
	 * Xaero's is the worked example: {@code xaerominimap-fabric} nests {@code xaerolib-fabric},
	 * {@code xaeroworldmap-forge} nests {@code xaerolib-forge}, and the second {@code XaeroLib.<init>} died on
	 * "Attempted to register a duplicate config channel: xaerolib:main" — but only AFTER its superclass
	 * constructor had already overwritten {@code XaeroLib.INSTANCE} with the half-built object, so a live mixin
	 * then called into it and took the client down on a render frame.
	 *
	 * <p>Arbitrated over the UNION of the top-level claims and the nested ones, not over the nested ones alone:
	 * a nested copy must also lose to a top-level jar of the same mod. The top-level half of the answer is then
	 * held fixed — those jars' discovery has already run by the time this is called, so re-deciding them would
	 * describe a load that did not happen. A union that WOULD have changed one is a bug in the ordering, and says
	 * so rather than pretending.
	 *
	 * @param nestedJars every nested jar both families extracted, in extraction order
	 * @return a decision that suppresses everything phase one did, plus the nested losers
	 */
	/**
	 * One line per suppressed jar whose build carries classes the winning build does not — report only. The
	 * residual the Alias javadoc measures (Jade: 20 Fabric-only + 8 NeoForge-only) is what a mod on the losing side
	 * cannot link against; a loser-only glue class is not a KNOWN loss, so nothing is marked — a confidently wrong
	 * mark is worse than none. Zip listings only, no bytecode. Silent for a pair whose class sets agree.
	 */
	static List<String> divergenceReport(List<Claim> claims, Decision decision) {
		return divergenceReport(claims, decision, new HashMap<>());
	}

	/** As above, reusing the class listings {@code read} already holds. */
	static List<String> divergenceReport(List<Claim> claims, Decision decision, Map<Path, Set<String>> read) {
		List<String> lines = new ArrayList<>();
		Set<String> elsewhere = null;
		for (Claim loser : claims) {
			if (!decision.suppressed(loser.jar())) continue;
			Path winner = null;
			for (String id : loser.modIds()) {
				Path owner = decision.ownerByModId().get(id);
				if (owner != null && !owner.equals(loser.jar().toAbsolutePath())) { winner = owner; break; }
			}
			if (winner == null) continue;
			List<String> only = loserOnlyClasses(loser.jar(), winner, read);
			if (only.isEmpty()) continue;
			Ecosystem winnerFamily = null;
			for (Claim claim : claims) if (claim.jar().toAbsolutePath().equals(winner)) winnerFamily = claim.ecosystem();
			// The same measurement, kept rather than only printed: a guest mixin that targets one of these has no
			// target on this instance, and nothing else in the chain can tell that from an ordinary absence.
			//
			// But "only the losing build has it" is not "nothing in this instance has it", and the registry is
			// read as the second. A losing build routinely bundles a third mod's classes: sodium's FABRIC build
			// ships fabric-api's ExtendedBlockModelSubmit, and the player's own fabric-api supplies it whatever
			// sodium does. Recording it unsubtracted marked four mods on a 28-mod instance for mixins that were
			// fine. So what every jar that DID load provides — including inside its bundled jars — is taken back
			// out first, and only classes no loaded jar has reach the registry.
			if (elsewhere == null) elsewhere = classesStillLoaded(claims, decision, read);
			List<String> gone = new ArrayList<>();
			for (String name : only) if (!elsewhere.contains(name) && !onTheLaunchClasspath(name)) gone.add(name);
			// Not the platform half of one mod: every class of a different mod that only shares the id.
			boolean independent = decision.independent().containsKey(loser.jar().toAbsolutePath().normalize());
			if (!gone.isEmpty()) {
				ArbitratedAwayClasses.record(gone,
						new ArbitratedAwayClasses.Loss(loser.modIds().get(0), loser.ecosystem(), winnerFamily,
								String.valueOf(loser.jar().getFileName()),
								independent ? ArbitratedAwayClasses.Kind.INDEPENDENT : ArbitratedAwayClasses.Kind.BUILD));
			}
			List<String> shown = only.subList(0, Math.min(8, only.size()));
			lines.add("[Forbric/DupeId] " + loser.modIds().get(0) + ": the " + (independent ? "other " : "losing ") + loser.ecosystem()
					+ (independent ? " mod" : " build") + " (" + loser.jar().getFileName() + ") carries " + only.size() + " class(es) the "
					+ (independent ? "loaded " : "winning ") + (winnerFamily == null ? "other" : winnerFamily.toString())
					+ (independent ? " mod" : " build") + " does not: " + String.join(", ", shown) + (only.size() > shown.size() ? ", …" : ""));
		}
		return lines;
	}

	/** The .class entries (dotted, no extension) in {@code loser} that {@code winner} lacks; empty if either is unreadable. */
	static List<String> loserOnlyClasses(Path loser, Path winner) {
		return loserOnlyClasses(loser, winner, new HashMap<>());
	}

	private static List<String> loserOnlyClasses(Path loser, Path winner, Map<Path, Set<String>> read) {
		Set<String> winning = classEntries(winner, read);
		if (winning == null) return List.of();
		Set<String> losing = classEntries(loser, read);
		if (losing == null) return List.of();
		List<String> only = new ArrayList<>();
		for (String name : losing) if (!winning.contains(name)) only.add(name);
		java.util.Collections.sort(only);
		return only;
	}

	/**
	 * Every class the jars that DID load bring, so the ones that did not can be named exactly.
	 *
	 * <p>Read once per arbitration, and only when there is something to subtract from — on an instance with no
	 * duplicated mod id nothing here is opened at all. A jar that cannot be read contributes nothing, which
	 * widens the "lost" set rather than narrowing it; that direction is the one a reader can check, because a
	 * name that turns out to be present is visible the moment the mixin applies anyway.
	 */
	private static Set<String> classesStillLoaded(List<Claim> claims, Decision decision, Map<Path, Set<String>> read) {
		Set<String> loaded = new HashSet<>();
		for (Claim claim : claims) {
			if (decision.suppressed(claim.jar())) continue;
			Set<String> names = classEntries(claim.jar(), read);
			if (names != null) loaded.addAll(names);
		}
		return loaded;
	}

	/**
	 * Whether the launch classpath already serves {@code name}, so losing a mod's copy of it costs nothing.
	 *
	 * <p>The third source, after the winning build and the other mods. A losing build often bundles a shaded
	 * LIBRARY: glitchcore's Fabric build carries all 189 {@code com.electronwill.nightconfig.core.*} classes,
	 * which the game's own {@code libraries/} supplies to every mod regardless of which glitchcore loaded. Without
	 * this those 189 were the whole "arbitrated away" set for that mod, measured on the 28-mod instance.
	 *
	 * <p>The system loader is the right question and the sovereign loader is not: this one has {@code libraries/}
	 * and NOT {@code mods/}, which is exactly the line being drawn. Asking the sovereign loader would answer yes
	 * for the losing jar's own classes too — it keeps them readable — and that is measured: the live boot still
	 * served {@code sodium.fabric.render.FluidRendererImpl}'s bytes while the loaded sodium was the NeoForge
	 * build, so a resource check against it was silent on the one case this registry was written for.
	 */
	private static boolean onTheLaunchClasspath(String dottedName) {
		return ClassLoader.getSystemResource(dottedName.replace('.', '/') + ".class") != null;
	}

	private static Set<String> classEntries(Path jar, Map<Path, Set<String>> read) {
		if (read.containsKey(jar)) return read.get(jar);
		Set<String> names = classEntries(jar);
		read.put(jar, names);
		return names;
	}

	/**
	 * Every class a jar brings, INCLUDING the ones inside its bundled jars.
	 *
	 * <p>Counting only top-level entries makes two builds of the same mod look wildly different when one of them
	 * nests its shared half and the other inlines it: sodium's NeoForge build bundles the common
	 * {@code sodium.client.*} classes in {@code META-INF/jars/}, so a flat comparison called 727 classes
	 * "Fabric-only" that both builds plainly have. That was harmless while this fed one log line and stopped
	 * being harmless the moment {@link ArbitratedAwayClasses} made a mixin's target depend on it — four mods were
	 * marked for mixins against classes that were present all along.
	 */
	private static Set<String> classEntries(Path jar) {
		Set<String> names = new LinkedHashSet<>();
		if (wholeInstancePlan != null && wholeInstancePlan.inventory().nodes().containsKey(jar.toAbsolutePath().normalize())) {
			try (var zip = new java.util.zip.ZipFile(jar.toFile())) {
				zip.stream().map(java.util.zip.ZipEntry::getName).filter(name -> name.endsWith(".class"))
						.forEach(name -> names.add(name.substring(0, name.length() - 6).replace('/', '.')));
				return names;
			} catch (IOException unreadable) {
				Caught.warn(unreadable, "[Forbric/DupeId] could not list the classes of %s; its class comparison is "
						+ "skipped", jar.getFileName());
				return null;
			}
		}
		if (!collectClasses(jar, names)) return null;
		return names;
	}

	/** Adds {@code jar}'s classes and those of its bundled jars; false when the jar itself cannot be read. */
	private static boolean collectClasses(Path jar, Set<String> names) {
		try (java.util.zip.ZipFile zip = new java.util.zip.ZipFile(jar.toFile())) {
			for (java.util.zip.ZipEntry entry : zip.stream().toList()) {
				String name = entry.getName();
				if (name.endsWith(".class")) {
					names.add(name.substring(0, name.length() - 6).replace('/', '.'));
				} else if (name.endsWith(".jar")) {
					// Read in memory: the nested jar is a comparison input, not something to extract.
					try (java.util.zip.ZipInputStream nested =
							new java.util.zip.ZipInputStream(zip.getInputStream(entry))) {
						for (java.util.zip.ZipEntry inner; (inner = nested.getNextEntry()) != null; ) {
							String innerName = inner.getName();
							if (!innerName.endsWith(".class")) continue;
							names.add(innerName.substring(0, innerName.length() - 6).replace('/', '.'));
						}
					} catch (java.io.IOException unreadableNested) {
						// One unreadable bundle must not make the whole jar unreadable — it only widens the diff.
						Caught.warn(unreadableNested, "[Forbric/DupeId] could not read bundled %s in %s; its classes "
								+ "are left out of the comparison", name, jar.getFileName());
					}
				}
			}
		} catch (java.io.IOException unreadable) {
			Caught.warn(unreadable, "[Forbric/DupeId] could not list the classes of %s; its class comparison is "
					+ "skipped", jar.getFileName());
			return false;
		}
		return true;
	}

	public static synchronized Decision arbitrateNested(EnvType envType, List<Path> nestedJars) {
		Decision phase1 = current();
		if ("off".equalsIgnoreCase(System.getProperty(SWITCH, "on"))) return phase1;
		if (wholeInstancePlan != null && envType == cachedSide) {
			wholeInstancePlan.verify(nestedJars == null ? List.of() : nestedJars);
			return phase1;
		}
		if (nestedJars == null || nestedJars.isEmpty()) return phase1;

		ForbricModDiscoverer discoverer = new ForbricModDiscoverer();
		List<Claim> nestedClaims = new ArrayList<>();
		List<Alias> ignored = new ArrayList<>();
		for (Path jar : nestedJars) {
			Claim claim = claimOf(discoverer, jar, envType, ignored);
			if (claim != null) nestedClaims.add(claim);
		}
		if (nestedClaims.isEmpty()) return phase1;
		// Published, not just returned. KernelModLoader reads current() long after the mods directory was walked,
		// to hand NeoForge the presence aliases (KernelModLoader:159), and PassiveSeeder reads it to skip
		// suppressed jars. Leaving the nested half out of the cache would mean the answer this boot acted on and
		// the answer those two see are different answers.
		cached = arbitrateNested(phase1, topLevelClaims, nestedClaims);
		return cached;
	}

	/**
	 * The pure half of the nested pass, so tests can drive it without a filesystem — the same split as
	 * {@link #arbitrate(List, List)}.
	 */
	static Decision arbitrateNested(Decision phase1, List<Claim> topLevel, List<Claim> nestedClaims) {
		// Everything that can claim an id, so a nested copy is also weighed against a TOP-LEVEL jar of the same
		// mod — a library nested inside a Fabric mod must still lose to the NeoForge build the user installed.
		Map<String, List<Claim>> byId = new LinkedHashMap<>();
		for (Claim claim : topLevel) {
			if (phase1.suppressed(claim.jar())) continue;   // already lost phase one; it is not a live claimant
			for (String id : claim.modIds()) byId.computeIfAbsent(id, k -> new ArrayList<>()).add(claim);
		}
		Set<Path> nestedPaths = new LinkedHashSet<>();
		for (Claim claim : nestedClaims) {
			nestedPaths.add(claim.jar().toAbsolutePath());
			for (String id : claim.modIds()) byId.computeIfAbsent(id, k -> new ArrayList<>()).add(claim);
		}

		Set<Path> suppressed = new LinkedHashSet<>(phase1.suppressedJars());
		Map<String, Path> owners = new LinkedHashMap<>(phase1.ownerByModId());
		Set<String> crossEcosystemIds = new LinkedHashSet<>(phase1.crossEcosystemIds());
		List<Alias> aliases = new ArrayList<>(phase1.aliases());
		int contested = 0;
		for (Map.Entry<String, List<Claim>> e : byId.entrySet()) {
			List<Claim> claimants = e.getValue();
			if (claimants.size() < 2) continue;

			// ONLY a cross-ECOSYSTEM contest. Same-family duplicates are the ordinary shape of JarJar — one
			// library nested by five mods that each bundle it — and both loaders already keep the first and ignore
			// the rest, without taking anything off the classpath. Withdrawing those jars is not a smaller
			// version of this fix, it is a different and much larger change: it took Sodium's NeoForge build off
			// the classpath (its real mod jar is nested inside a wrapper that declares the same id) and its
			// ServiceLoader lookup then failed. What no loader handles, and what this pass exists for, is the
			// SAME id claimed by two ecosystems, because each family only ever deduplicates within itself.
			Set<Ecosystem> families = new LinkedHashSet<>();
			boolean anyNested = false;
			for (Claim claim : claimants) {
				families.add(claim.ecosystem());
				if (nestedPaths.contains(claim.jar().toAbsolutePath())) anyNested = true;
			}
			if (!anyNested || families.size() < 2) continue;

			Claim winner = pick(e.getKey(), claimants, nestedPreference());
			// A top-level jar is past the point of being withdrawn: phase one already handed it to its family's
			// discovery. If the preference would pick a nested jar over one, keep the top-level jar and say so.
			if (nestedPaths.contains(winner.jar().toAbsolutePath())) {
				Claim installed = null;
				for (Claim claim : claimants) {
					if (!nestedPaths.contains(claim.jar().toAbsolutePath())) { installed = claim; break; }
				}
				if (installed != null) {
					ForbricLog.warn("[Forbric/DupeId] '%s' would be taken from the nested %s, but the top-level %s "
							+ "is already loaded and cannot be withdrawn — keeping the top-level one",
							e.getKey(), winner.jar().getFileName(), installed.jar().getFileName());
					winner = installed;
				}
			}

			contested++;
			owners.put(e.getKey(), winner.jar().toAbsolutePath());
			crossEcosystemIds.add(e.getKey());
			Set<Ecosystem> lost = new LinkedHashSet<>();
			for (Claim claim : claimants) {
				if (claim == winner) continue;
				if (claim.ecosystem() != winner.ecosystem()) lost.add(claim.ecosystem());
				// SUBSET RULE, as in the top-level pass: a jar may only lose if every id it declares is also
				// claimed by someone else, or a library bundling foo + foo_compat is withdrawn because foo alone
				// collided and foo_compat ends up loaded by nobody.
				if (!nestedPaths.contains(claim.jar().toAbsolutePath())) continue;
				List<String> orphaned = new ArrayList<>();
				for (String id : claim.modIds()) {
					List<Claim> others = byId.getOrDefault(id, List.of());
					if (others.size() < 2) orphaned.add(id);
				}
				if (!orphaned.isEmpty()) {
					ForbricLog.warn("[Forbric/DupeId] keeping the nested %s despite losing '%s' — it also declares "
							+ "%s, which nothing else provides", claim.jar().getFileName(), e.getKey(), orphaned);
					continue;
				}
				suppressed.add(claim.jar().toAbsolutePath());
			}
			// The winner's version, but fall back to any claimant that declared one: an alias exists so
			// isModLoaded answers, and a mod comparing the version it gets back against a range is better served
			// by the losing jar's real number than by versionOf's "0" placeholder.
			String version = winner.versionOf(e.getKey());
			if ("0".equals(version)) {
				for (Claim claim : claimants) {
					String declared = claim.versionOf(e.getKey());
					if (!"0".equals(declared)) { version = declared; break; }
				}
			}
			for (Ecosystem ecosystem : lost) aliases.add(new Alias(e.getKey(), ecosystem, version));
			ForbricLog.info("[Forbric/DupeId] nested mod id '%s' is claimed by %d jars across %s — loading %s (%s). "
					+ "Each loader only deduplicates within its own family, so without this it would have been "
					+ "constructed once per ecosystem%s", e.getKey(), claimants.size(), families,
					winner.jar().getFileName(), winner.ecosystem(),
					lost.isEmpty() ? "" : ", aliased into " + lost);
		}
		if (contested == 0) {
			ForbricLog.debug("[Forbric/DupeId] nested pass: %d nested jar(s), no mod id claimed by more than one "
					+ "ecosystem — nothing to arbitrate", nestedClaims.size());
			return phase1;
		}
		ForbricLog.info("[Forbric/DupeId] nested pass: %d nested jar(s), %d mod id(s) claimed across ecosystems, "
				+ "%d nested jar(s) suppressed", nestedClaims.size(), contested,
				suppressed.size() - phase1.suppressedJars().size());
		// What phase one kept out of the rescue set stays out: a switched-off jar does not become a class source
		// because a nested contest happened to rebuild the decision.
		Set<Path> rescue = new LinkedHashSet<>(suppressed);
		for (Path jar : phase1.suppressedJars()) if (!phase1.rescueJars().contains(jar)) rescue.remove(jar);
		return new Decision(Set.copyOf(suppressed), Map.copyOf(owners), List.copyOf(aliases), Set.copyOf(rescue),
				phase1.independent(), Set.copyOf(crossEcosystemIds));
	}

	/** The pure half: decide from claims alone. Package-visible so tests can drive it without a filesystem. */
	static Decision arbitrate(List<Claim> claims) {
		return arbitrate(claims, List.of());
	}

	/**
	 * The pure half, plus the aliases a universal jar's losing manifests need.
	 *
	 * <p>Those aliases must survive the no-contest early return below: an instance can have universal jars and no
	 * duplicate ids at all, and that is the common case.
	 */
	static Decision arbitrate(List<Claim> claims, List<Alias> universalAliases) {
		return arbitrate(claims, universalAliases, "top-level");
	}

	/**
	 * @param pass which walk these claims came from, so the two passes' log lines cannot be mistaken for each
	 *             other. A gate reading "cross-jar arbitration: 0 duplicate mod id(s)" has to know WHICH walk
	 *             found none — the top-level one finding none says nothing about the nested one.
	 */
	static Decision arbitrate(List<Claim> claims, List<Alias> universalAliases, String pass) {
		return chooseJoint(claims, universalAliases, pass, List.of());
	}

	/** Metadata and bytecode clauses are read only for a real contest; ordinary single-jar boots keep their path. */
	static Decision arbitrateJoint(List<Claim> claims, List<Alias> aliases, EnvType side) {
		Map<String, Integer> counts = new HashMap<>();
		for (Claim claim : claims) for (String id : claim.modIds()) counts.merge(JointCandidateSelector.key(id), 1, Integer::sum);
		List<JointCandidateSelector.Rule> rules = counts.values().stream().anyMatch(n -> n > 1)
				? CandidateContractScanner.scan(claims, side) : List.of();
		return chooseJoint(claims, aliases, "top-level", rules);
	}

	private static Decision chooseJoint(List<Claim> claims, List<Alias> universalAliases, String pass,
			List<JointCandidateSelector.Rule> rules) {
		Map<String, List<Claim>> byId = new java.util.TreeMap<>();
		Map<String, Ecosystem> overrides = new LinkedHashMap<>();
		for (Claim claim : claims) for (String id : claim.modIds()) {
			byId.computeIfAbsent(JointCandidateSelector.key(id), ignored -> new ArrayList<>()).add(claim);
			Ecosystem forced = overrideFor(id); if (forced != null) overrides.put(id, forced);
		}
		long contested = byId.values().stream().filter(list -> list.size() > 1).count();
		if (contested == 0) {
			logUniversalAliases(universalAliases);
			return new Decision(Set.of(), Map.of(), List.copyOf(universalAliases));
		}
		int limit = Math.max(1, Math.min(1_000_000, Integer.getInteger("forbric.arbitrationMaxNodes", 100_000)));
		JointCandidateSelector.Result result = JointCandidateSelector.solve(claims, rules, preference(), overrides, limit);
		reportSelection(claims, result, overrides);
		return decisionFromSelection(claims, universalAliases, pass, result, (a, b) -> false);
	}

	/**
	 * At most this many arbitration rounds with Fabric's one mod per id in between. One when nothing a round leaves out
	 * has another build left to take its place (owo-sentinel beside the owo-lib jar in mods/: every sentinel build
	 * loses the same way and goes at once); another for each round that does leave such a build, whether or not it then
	 * loads. A winner nested rather than in mods/ takes one build of the loser's id per round.
	 */
	static final int ONE_MOD_PER_ID_ROUNDS = 8;

	/** {@code selection} with {@code leftOut} taken out of what it selects; every verdict on its contracts is kept. */
	private static JointCandidateSelector.Result withoutLeftOut(JointCandidateSelector.Result selection, Set<Path> leftOut) {
		Set<Path> kept = new LinkedHashSet<>(selection.selected());
		kept.removeAll(leftOut);
		return new JointCandidateSelector.Result(selection.status(), Set.copyOf(kept), selection.unsatisfied(),
				selection.uncertain(), selection.visited(), selection.unavoidable(), selection.refusedOverrides(),
				selection.impossibleOverrides());
	}

	/** True when at least two distinct claimants are not related as a wrapper and its own same-identity payload. */
	private static boolean hasCompetingClaimants(List<Claim> claimants, BiPredicate<Path, Path> sameMod) {
		for (int i = 0; i < claimants.size(); i++) {
			Path a = JointCandidateSelector.path(claimants.get(i));
			for (int j = i + 1; j < claimants.size(); j++) {
				Path b = JointCandidateSelector.path(claimants.get(j));
				if (!a.equals(b) && !sameMod.test(a, b)) return true;
			}
		}
		return false;
	}

	private static Decision decisionFromSelection(List<Claim> claims, List<Alias> universalAliases, String pass,
			JointCandidateSelector.Result result, BiPredicate<Path, Path> sameMod) {
		Map<String, List<Claim>> byId = new java.util.TreeMap<>();
		for (Claim claim : claims) for (String id : claim.modIds()) byId.computeIfAbsent(JointCandidateSelector.key(id), ignored -> new ArrayList<>()).add(claim);
		Set<Path> suppressed = new LinkedHashSet<>(); Map<String, Path> owners = new LinkedHashMap<>();
		Set<String> crossEcosystemIds = new LinkedHashSet<>();
		for (Claim claim : claims) if (!result.selected().contains(JointCandidateSelector.path(claim))) suppressed.add(claim.jar().toAbsolutePath());
		List<Alias> aliases = new ArrayList<>(universalAliases);
		long contested = 0;
		long sameEcosystemDuplicates = 0;
		for (var entry : byId.entrySet()) {
			List<Claim> claimants = entry.getValue();
			if (claimants.size() < 2 || !hasCompetingClaimants(claimants, sameMod)) continue;
			Claim winner = claimants.stream().filter(c -> result.selected().contains(JointCandidateSelector.path(c))).findFirst().orElse(null);
			if (winner == null) continue;
			contested++;
			Set<Ecosystem> families = new LinkedHashSet<>();
			Set<Ecosystem> lost = new LinkedHashSet<>();
			for (Claim claim : claimants) {
				if (claim.ecosystem() != null) families.add(claim.ecosystem());
				for (String id : claim.modIds()) if (JointCandidateSelector.key(id).equals(entry.getKey())) owners.put(id, winner.jar().toAbsolutePath());
				if (suppressed.contains(claim.jar().toAbsolutePath()) && claim.ecosystem() != winner.ecosystem()) lost.add(claim.ecosystem());
			}
			String winningId = winner.modIds().stream().filter(id -> JointCandidateSelector.key(id).equals(entry.getKey())).findFirst().orElse(entry.getKey());
			for (Claim claim : claimants) {
				if (!suppressed.contains(claim.jar().toAbsolutePath()) || claim.ecosystem() == winner.ecosystem()) continue;
				for (String id : claim.modIds()) {
					if (!JointCandidateSelector.key(id).equals(entry.getKey())) continue;
					Alias alias = new Alias(id, claim.ecosystem(), winner.versionOf(winningId));
					if (!aliases.contains(alias)) aliases.add(alias);
				}
			}
			if (families.size() >= 2) {
				crossEcosystemIds.add(winningId);
				ForbricLog.info("[Forbric/DupeId] mod id '%s' claimed by %d jars — loading %s (%s)%s", winningId,
						claimants.size(), winner.jar().getFileName(), winner.ecosystem(), lost.isEmpty() ? "" : ", aliased into " + lost);
			} else {
				sameEcosystemDuplicates++;
				ForbricLog.debug("[Forbric/DupeId] mod id '%s' claimed by %d jars within %s — loading %s", winningId,
						claimants.size(), winner.ecosystem(), winner.jar().getFileName());
			}
		}
		if (sameEcosystemDuplicates > 0) {
			ForbricLog.info("[Forbric/DupeId] %d same-ecosystem duplicate mod id(s) deduplicated to one copy each",
					sameEcosystemDuplicates);
		}
		logUniversalAliases(universalAliases);
		ForbricLog.info("[Forbric/DupeId] cross-jar arbitration (%s): %d duplicate mod id(s), %d jar(s) suppressed, %d presence alias(es)",
				pass, contested, suppressed.size(), aliases.size());
		return new Decision(Set.copyOf(suppressed), Map.copyOf(owners), List.copyOf(aliases),
				Set.copyOf(suppressed), Map.of(), Set.copyOf(crossEcosystemIds));
	}

	private static void reportSelection(List<Claim> claims, JointCandidateSelector.Result result, Map<String, Ecosystem> overrides) {
		Map<Path, Claim> byPath = new HashMap<>();
		for (Claim claim : claims) byPath.put(JointCandidateSelector.path(claim), claim);
		// A bounded search's selection is its best model so far, not a proof that the rest is impossible: what it
		// leaves unmet stays visible but cannot be confirmed (the same pack must not stop on a slower machine).
		boolean bounded = result.status() == JointCandidateSelector.Status.SEARCH_LIMIT;
		for (var rule : result.unsatisfied()) recordRule(byPath.get(rule.consumer()), rule, !bounded);
		// Uses of a dependency's build for another ecosystem than the one installed: never a choice, reported per
		// consumer and dependency below rather than one note per class.
		List<JointCandidateSelector.Rule> missingBuilds = result.uncertain().stream()
				.filter(rule -> CandidateContractScanner.MissingBuild.of(rule) != null).toList();
		// A soft closure rule only says the scan could not follow a path that may not run; it steers nothing and
		// names no member, so it stays in the count below instead of becoming one of hundreds of player notes.
		for (var rule : result.uncertain()) if (CandidateContractScanner.MissingBuild.of(rule) == null
				&& (rule.hard() || !rule.id().startsWith("entry-closure:"))) recordRule(byPath.get(rule.consumer()), rule, false);
		recordMissingBuilds(claims, byPath, missingBuilds);
		// No installed combination meets these, so no choice made here caused them: reported, never a launch stop.
		for (var rule : result.unavoidable()) recordRule(byPath.get(rule.consumer()), rule, false);
		recordOverrides(result.refusedOverrides(), overrides, true);
		recordOverrides(result.impossibleOverrides(), overrides, false);
		if (result.status() != JointCandidateSelector.Status.SOLVED) {
			boolean confirmed = result.status() == JointCandidateSelector.Status.UNSATISFIABLE;
			// The aggregate row is the arbitration's own verdict. Filing it under the first selected jar marked
			// whichever mod sorted first in mods/ DEGRADED and named it in the prompt; the mods actually involved
			// already carry their own rows (recordRule / recordOverrides) and are listed here as evidence.
			Set<String> involved = new LinkedHashSet<>();
			for (var rule : confirmed ? result.unsatisfied() : result.uncertain()) {
				if (CandidateContractScanner.MissingBuild.of(rule) != null) continue;
				Claim owner = byPath.get(rule.consumer());
				if (owner != null && !owner.modIds().isEmpty()) involved.add(owner.modIds().getFirst());
			}
			for (String pinned : result.refusedOverrides().keySet()) {
				involved.add(overrides.keySet().stream().filter(raw -> JointCandidateSelector.key(raw).equals(pinned)).findFirst().orElse(pinned));
			}
			net.forbric.api.CompatibilityFindings.record(new net.forbric.api.CompatibilityFinding(
					"arbitration:selection", "forbric", "Mod dependency combination", "arbitration",
					confirmed ? net.forbric.api.CompatibilityFinding.Confidence.CONFIRMED : net.forbric.api.CompatibilityFinding.Confidence.SUSPECTED,
					confirmed, confirmed ? "No installed candidate combination satisfies all modeled required contracts and explicit overrides"
							: result.status() == JointCandidateSelector.Status.SEARCH_LIMIT
									? "Candidate search reached its bound; this selection has not been proved compatible"
									: "Some required candidate contracts could not be verified; this selection remains unproved",
					List.of("status=" + result.status(), "visited=" + result.visited(), "overrides=" + overrides, "involved=" + involved)));
		}
		ForbricLog.info("[Forbric/Arbitration] status=%s; nodes=%d; confirmed violations=%d; unproved contracts=%d%s%s",
				result.status(), result.visited(), bounded ? 0 : result.unsatisfied().size(), result.uncertain().size() - missingBuilds.size(),
				result.unavoidable().isEmpty() ? "" : "; unmeetable by any installed build=" + result.unavoidable().size(),
				missingBuilds.isEmpty() ? "" : "; uses of a dependency build that is not installed=" + missingBuilds.size());
	}

	/**
	 * One finding per consumer and dependency for {@link CandidateContractScanner.MissingBuild} rules: the consumer was
	 * built against the dependency's build for its OWN ecosystem, and only another ecosystem's build is installed, so
	 * what it uses from that build is in no jar here. Iris' Fabric build beside sodium's NeoForge build boots clean and
	 * throws ClassCastException at the first chunk of water once shaders are on; this is the line that says why.
	 *
	 * <p>CONFIRMED when one of the uses is an unconditional required contract (a required mixin's target, a call on an
	 * entrypoint's unconditional path), a suspicion otherwise. Never required by this finding itself. Native Mixin
	 * only warns about a missing target below compatibility level 17004 (fabricloader below 0.19.4, or NeoForge) or in
	 * a config that is not {@code required}; at level 17004 or above in a required config it ends the launch with an
	 * {@code InvalidMixinException}. The kernel serves guest configs relaxed ({@code required} false), so it only warns
	 * at every level; {@code -Dforbric.relaxGuestMixins=off} restores the native stop. No build installed here could have been chosen instead.
	 */
	private static void recordMissingBuilds(List<Claim> claims, Map<Path, Claim> byPath, List<JointCandidateSelector.Rule> rules) {
		Map<Path, Map<String, List<CandidateContractScanner.MissingBuild>>> grouped = new LinkedHashMap<>();
		Map<Path, Map<String, List<String>>> evidence = new LinkedHashMap<>();
		for (var rule : rules) {
			var missing = CandidateContractScanner.MissingBuild.of(rule);
			grouped.computeIfAbsent(rule.consumer(), k -> new LinkedHashMap<>()).computeIfAbsent(missing.dependency(), k -> new ArrayList<>()).add(missing);
			evidence.computeIfAbsent(rule.consumer(), k -> new LinkedHashMap<>()).computeIfAbsent(missing.dependency(), k -> new ArrayList<>()).add(rule.detail());
		}
		for (var consumer : grouped.entrySet()) {
			Claim owner = byPath.get(consumer.getKey());
			String mod = owner == null || owner.modIds().isEmpty() ? "forbric" : owner.modIds().getFirst();
			String needed = owner == null || owner.ecosystem() == null ? "own" : owner.ecosystem().toString();
			for (var dependency : consumer.getValue().entrySet()) {
				String key = dependency.getKey(), id = key;
				List<String> classes = new ArrayList<>();
				boolean confirmed = false;
				for (var missing : dependency.getValue()) { classes.add(missing.owner().replace('/', '.')); confirmed |= missing.required(); }
				Set<Ecosystem> installed = new java.util.TreeSet<>();
				for (Claim claim : claims) for (String declared : claim.modIds()) {
					if (claim.ecosystem() == null || !JointCandidateSelector.key(declared).equals(key)) continue;
					// Named as the installed build declares it, not by the comparison key.
					if (installed.isEmpty()) id = declared;
					installed.add(claim.ecosystem());
				}
				String other = installed.isEmpty() ? "another ecosystem's build" : "its " + String.join("/", installed.stream().map(String::valueOf).toList()) + " build";
				List<String> shown = classes.subList(0, Math.min(4, classes.size()));
				String detail = mod + " needs the " + needed + " build of " + id + ", and only " + other + " is installed: it uses "
						+ classes.size() + " class(es) only that build has (" + String.join(", ", shown) + (classes.size() > shown.size() ? ", …" : "")
						+ "). Install " + id + "'s " + needed + " build" + (installed.size() == 1 ? ", or " + mod + "'s " + installed.iterator().next() + " build" : "");
				if (confirmed) ForbricLog.warn("[Forbric/Arbitration] %s", detail);
				else ForbricLog.info("[Forbric/Arbitration] %s", detail);
				net.forbric.api.CompatibilityFindings.record(new net.forbric.api.CompatibilityFinding(
						"arbitration:ecosystem-build:" + id, mod, "Dependency build for this loader", "arbitration:" + consumer.getKey().getFileName(),
						confirmed ? net.forbric.api.CompatibilityFinding.Confidence.CONFIRMED : net.forbric.api.CompatibilityFinding.Confidence.SUSPECTED,
						false, detail, evidence.get(consumer.getKey()).get(key)));
			}
		}
	}

	/**
	 * A pin that was not honoured, filed under the pinned mod. {@code conflicting}: it clashes with another pin or
	 * with what a bundling parent requires, which the player has to resolve. Otherwise the named ecosystem has no
	 * usable build of the mod at all; like the old per-id pick, that is a warning and the automatic choice stands.
	 */
	private static void recordOverrides(Map<String, Ecosystem> pins, Map<String, Ecosystem> requested, boolean conflicting) {
		for (var pin : pins.entrySet()) {
			String id = requested.keySet().stream().filter(raw -> JointCandidateSelector.key(raw).equals(pin.getKey())).findFirst().orElse(pin.getKey());
			if (!conflicting) ForbricLog.warn("[Forbric/DupeId] %s asks for '%s' from %s, but no usable jar of that ecosystem claims it — "
					+ "keeping the automatic choice", OVERRIDE_FILE + " / -D" + OWNER_OVERRIDE, id, pin.getValue());
			net.forbric.api.CompatibilityFindings.record(new net.forbric.api.CompatibilityFinding(
					"arbitration:override:" + id, id, "Chosen mod build", "arbitration:override",
					conflicting ? net.forbric.api.CompatibilityFinding.Confidence.CONFIRMED : net.forbric.api.CompatibilityFinding.Confidence.SUSPECTED,
					conflicting, conflicting ? "The requested " + pin.getValue() + " build cannot be combined with the other explicit choices or its bundling mods"
							: "No usable " + pin.getValue() + " build of this mod is installed; the automatic choice was kept",
					List.of("override=" + id + "=" + pin.getValue())));
		}
	}

	private static void recordRule(Claim owner, JointCandidateSelector.Rule rule, boolean confirmed) {
		String mod = owner == null || owner.modIds().isEmpty() ? "forbric" : owner.modIds().getFirst();
		net.forbric.api.CompatibilityFindings.record(new net.forbric.api.CompatibilityFinding(
				"arbitration:" + rule.id(), mod, "Mod dependency integration", "arbitration:" + rule.consumer().getFileName(),
				confirmed ? net.forbric.api.CompatibilityFinding.Confidence.CONFIRMED : net.forbric.api.CompatibilityFinding.Confidence.SUSPECTED,
				confirmed && rule.hard(), rule.detail(), List.of("candidate=" + rule.consumer(), "providers=" + rule.providers(), "unresolved=" + rule.uncertainProviders())));
	}

	private static void logUniversalAliases(List<Alias> universalAliases) {
		if (universalAliases.isEmpty()) return;
		Map<Ecosystem, List<String>> byEcosystem = new LinkedHashMap<>();
		for (Alias alias : universalAliases) {
			byEcosystem.computeIfAbsent(alias.ecosystem(), k -> new ArrayList<>()).add(alias.modId());
		}
		ForbricLog.info("[Forbric/DupeId] %d universal jar identit(ies) handed back to the side that did not load "
				+ "them, so isModLoaded still answers: %s", universalAliases.size(), byEcosystem);
	}

	private static List<String> contestedOf(Claim claim, Map<String, Claim> winners) {
		List<String> lost = new ArrayList<>();
		for (String id : claim.modIds()) {
			if (winners.get(id) != null && winners.get(id) != claim) lost.add(id);
		}
		return lost;
	}

	/** Per-mod override first, then the global ecosystem preference, then first-by-path. */
	private static Claim pick(String modId, List<Claim> claimants) {
		return pick(modId, claimants, preference());
	}

	private static Claim pick(String modId, List<Claim> claimants, List<Ecosystem> order) {
		Ecosystem forced = overrideFor(modId);
		if (forced != null) {
			for (Claim claim : claimants) {
				if (claim.ecosystem() == forced) return claim;
			}
			// A typo, or an ecosystem that has no claim on this id, must never unload the mod entirely.
			ForbricLog.warn("[Forbric/DupeId] -D%s asks for '%s' from %s, but no such jar claims it — falling back "
					+ "to the preference order", OWNER_OVERRIDE, modId, forced);
		}
		for (Ecosystem candidate : order) {
			for (Claim claim : claimants) {
				if (claim.ecosystem() == candidate) return claim;
			}
		}
		// Same ecosystem twice (two versions of one jar in mods/), or an ecosystem the preference does not list:
		// keep the first by path, matching KernelFabricLoader's "keeping the first".
		return claimants.get(0);
	}

	/**
	 * {@code -Dforbric.dupeIdPreference}, falling back to the shared {@code -Dforbric.multiLoaderPreference}.
	 *
	 * <p>These started as ONE knob, on the reasoning that "prefer Fabric on this instance" should mean one thing.
	 * Merging the two real packs disproved it: the two arbitrations answer different questions. Per-jar asks "this
	 * jar ships both manifests — which of ITS OWN implementations do we run?", and the right answer is the one the
	 * pack it came from was built around. Cross-jar asks "two different FILES claim this id — which project do we
	 * keep?". Setting the shared knob to Fabric-first to resolve the second flipped the first as well, and every
	 * universal jar in the NeoForge pack (CreativeCore, EnhancedVisuals, AmbientSounds — all shipping a
	 * fabric.mod.json despite {@code _NEOFORGE_} filenames) started running its Fabric path instead of the tested
	 * NeoForge one. EnhancedVisuals' entrypoint then failed and its renderer took the client down.
	 *
	 * <p>So they default to the same value and can be separated when an instance needs it.
	 */
	static List<Ecosystem> preference() {
		String csv = System.getProperty("forbric.dupeIdPreference");
		if (csv == null || csv.isBlank()) return MultiLoaderArbiter.preference();

		List<Ecosystem> order = new ArrayList<>();
		boolean namedMinecraftForge = false;
		for (String raw : csv.split(",")) {
			if (ignoredMinecraftForge(raw, "-Dforbric.dupeIdPreference")) {
				namedMinecraftForge = true;
				continue;
			}
			Ecosystem parsed = Ecosystem.parse(raw);
			if (parsed != null) {
				order.add(parsed);
			} else {
				ForbricLog.warn("[Forbric/DupeId] ignoring unknown ecosystem '%s' in -Dforbric.dupeIdPreference",
						raw.trim());
			}
		}
		return order.isEmpty() && !namedMinecraftForge ? MultiLoaderArbiter.preference() : order;
	}

	/**
	 * {@code -Dforbric.nestedDupePreference}, defaulting to NEOFORGE, then FABRIC.
	 *
	 * <p>Deliberately not the top-level order. A duplicate there is two builds of a mod the USER chose, and the
	 * pack they built around it is the one whose glue is most likely intact. A nested jar is chosen by nobody: it
	 * is a library its parents happened to bundle, both families' parents call it, and only one copy of a class
	 * can exist. So the question is not "which build was this pack tested with" but "which build, when it is the
	 * only one, leaves the fewest callers talking to a method that does nothing".
	 *
	 * <p>That last clause is the whole difficulty, because a multi-loader library ships one build per loader and
	 * each build STUBS OUT the phases its own loader does not have. The stub is an empty method, not an error:
	 * the caller registers nothing, hears nothing, and dies much later somewhere else. Both defects below are
	 * that same shape, and between them they fix the order:
	 *
	 * <p><b>FORGE lost to FABRIC</b> (while Forbric loaded MinecraftForge mods). Xaero's {@code xaerolib} is nested by a Fabric minimap and a
	 * MinecraftForge world map. Its Fabric bootstrap sets {@code XaeroLib.client} from {@code onInitializeClient},
	 * which the kernel runs inside {@code Minecraft.<init>} — before any tick. Its MinecraftForge bootstrap sets
	 * the same field from {@code FMLClientSetupEvent}. Letting MinecraftForge win left the Fabric minimap's
	 * first-tick hook calling {@code XaeroLib.getClient()} on a null: "Cannot invoke
	 * XaeroLibClient.getBufferProvider() because the return value of XaeroLib.getClient() is null", at
	 * {@code CustomRenderTypes.applyFixedOrder}. Letting Fabric win produced a clean boot with BOTH mods up — the
	 * world map is a traditional-Forge {@code @Mod} and did not mind at all.
	 *
	 * <p><b>FABRIC loses to NEOFORGE.</b> tr7zw's {@code transition} is nested by EntityCulling (Fabric, the
	 * {@code -fabric-} build) and NotEnoughAnimations (NeoForge, the {@code -neoforge-} build) — same id, same
	 * version 1.0.25, one host each, so nothing about the contest itself separates them. The two builds differ in
	 * exactly two of their 5,800 methods, and the Fabric one is
	 * {@code ModLoaderEventUtil.registerClientSetupListener(Runnable)}, whose entire Fabric body is {@code return}
	 * — Fabric has no client-setup phase. NotEnoughAnimations does ALL of its initialisation from that listener.
	 * With the Fabric copy loaded its {@code @Mod} constructor handed the runnable to an empty method, nothing
	 * was registered, nothing was logged, {@code NEABaseMod.config} stayed null, and twenty seconds later the
	 * first player tick threw "Cannot read field maxBlockingAngle" out of its own mixin and took the client with
	 * it. The other direction costs {@code ModLoaderUtil.disableDisplayTest}, stubbed in the NeoForge build and
	 * called by both hosts — a server-list version marker, cosmetic, and nothing waits on it.
	 *
	 * <p>So the loss is real either way and this is a default, not a law: {@code -Dforbric.modOwner=<id>=<ecosystem>}
	 * overrides it per mod and this knob replaces the order wholesale. What the order buys is that when a nested
	 * library is contested, the family that loses is the one whose callers lose the least.
	 */
	static List<Ecosystem> nestedPreference() {
		String csv = System.getProperty("forbric.nestedDupePreference");
		if (csv == null || csv.isBlank()) return NESTED_DEFAULT;

		List<Ecosystem> order = new ArrayList<>();
		boolean namedMinecraftForge = false;
		for (String raw : csv.split(",")) {
			if (ignoredMinecraftForge(raw, "-Dforbric.nestedDupePreference")) {
				namedMinecraftForge = true;
				continue;
			}
			Ecosystem parsed = Ecosystem.parse(raw);
			if (parsed != null) {
				order.add(parsed);
			} else {
				ForbricLog.warn("[Forbric/DupeId] ignoring unknown ecosystem '%s' in -Dforbric.nestedDupePreference",
						raw.trim());
			}
		}
		return order.isEmpty() && !namedMinecraftForge ? NESTED_DEFAULT : order;
	}

	/**
	 * Whether {@code raw}, one entry of a preference order, names MinecraftForge — warned about, and read as if it were
	 * not there. No jar is ever claimed by MinecraftForge now, so the entry could only rank a family nothing belongs to;
	 * an old launch profile that names it is told why it stopped meaning anything, as
	 * {@code -Dforbric.multiLoaderPreference} tells it.
	 *
	 * <p>An order that names nothing but MinecraftForge is still an order, and an empty one rather than none: it used to
	 * rank only a family no claim has, so every claim tied and the first by path won. It still does; falling back to the
	 * default order instead would have made NeoForge win where it never did.
	 */
	private static boolean ignoredMinecraftForge(String raw, String where) {
		if (!Ecosystem.namesMinecraftForge(raw)) return false;
		ForbricLog.warn("[Forbric/DupeId] ignoring '%s' in %s — Forbric no longer loads MinecraftForge mods; the order is "
				+ "read as if it were not there", raw.trim(), where);
		return true;
	}

	/** See {@link #nestedPreference()} — both halves of this order are a measured defect, one each way. */
	private static final List<Ecosystem> NESTED_DEFAULT =
			List.of(Ecosystem.NEOFORGE, Ecosystem.FABRIC);

	/** {@code -Dforbric.modOwner=sodium=fabric,lithostitched=neoforge} */
	private static Ecosystem overrideFor(String modId) {
		String csv = System.getProperty(OWNER_OVERRIDE);
		if (csv != null && !csv.isBlank()) {
			for (String raw : csv.split(",")) {
				int eq = raw.indexOf('=');
				if (eq <= 0) continue;
				if (!raw.substring(0, eq).trim().equals(modId)) continue;
				Ecosystem eco = ecosystem(raw.substring(eq + 1), "-D" + OWNER_OVERRIDE);
				if (eco != null) return eco;
			}
		}
		// The command line wins, so a launcher argument can always override a stale file.
		return fileOverrides.get(modId);
	}

	/** Parsed {@code forbric-mods.txt}; empty until {@link #loadOverrideFile} runs, and after {@link #reset}. */
	private static volatile Map<String, Ecosystem> fileOverrides = Map.of();

	/**
	 * Reads {@code <rundir>/forbric-mods.txt} — the way a player picks a side without touching JVM arguments.
	 *
	 * <p>Launchers make {@code -D} flags awkward to set and easy to lose; a text file next to {@code mods/} is
	 * something anyone can edit, and {@link #writeOverrideTemplate} puts one there with every duplicate already
	 * listed and commented out, so the edit is deleting a {@code #}.
	 *
	 * <p>Parsing is deliberately forgiving — blank lines, {@code #} comments (whole-line and trailing), any casing,
	 * any spacing. A line that cannot be understood is warned about and SKIPPED: a typo must never be able to stop
	 * a mod from loading, which is the same rule the ecosystem-name handling follows.
	 */
	private static void loadOverrideFile(Path rundir) {
		fileOverrides = Map.of();
		if (rundir == null) return;
		Path file = rundir.resolve(OVERRIDE_FILE);
		if (!Files.isRegularFile(file)) return;

		Map<String, Ecosystem> parsed = new LinkedHashMap<>();
		try {
			int lineNo = 0;
			for (String raw : Files.readAllLines(file)) {
				lineNo++;
				int hash = raw.indexOf('#');
				String line = (hash >= 0 ? raw.substring(0, hash) : raw).trim();
				if (line.isEmpty()) continue;

				int eq = line.indexOf('=');
				if (eq <= 0) {
					ForbricLog.warn("[Forbric/DupeId] %s line %d: expected '<mod id> = <loader>', got '%s' — skipped",
							OVERRIDE_FILE, lineNo, line);
					continue;
				}
				Ecosystem eco = ecosystem(line.substring(eq + 1), OVERRIDE_FILE + " line " + lineNo);
				if (eco != null) parsed.put(line.substring(0, eq).trim(), eco);
			}
		} catch (Throwable t) {
			Caught.warn(t, "[Forbric/DupeId] could not read %s — using the automatic choice", OVERRIDE_FILE);
			return;
		}
		fileOverrides = Map.copyOf(parsed);
		if (!parsed.isEmpty()) {
			ForbricLog.info("[Forbric/DupeId] %s pins %s", OVERRIDE_FILE, parsed);
		}
	}

	/**
	 * Writes {@code forbric-mods.txt} the first time an instance has duplicates, pre-filled and fully commented out.
	 *
	 * <p>The point is that the player never has to compose anything: every duplicate is already there with the
	 * choice the kernel made, so switching one is deleting a {@code #}. Never overwrites an existing file — that
	 * file is the player's.
	 *
	 * <p>Best-effort. A read-only rundir must cost a debug line, not the boot.
	 */
	private static void writeOverrideTemplate(Path rundir, Decision decision) {
		if (rundir == null || decision.crossEcosystemIds().isEmpty()) return;
		Path file = rundir.resolve(OVERRIDE_FILE);
		if (Files.exists(file)) return;

		try {
			StringBuilder out = new StringBuilder();
			for (String line : MergeReport.overrideTemplateHeader()) out.append(line).append('\n');
			for (String id : decision.crossEcosystemIds().stream().sorted().toList()) {
				Path winner = decision.ownerByModId().get(id);
				if (winner == null) continue;
				// A winner is never a refused jar: a refused jar claims no id.
				JarClaim claim = MultiLoaderArbiter.claimOf(winner);
				out.append("# ").append(id).append(" = ")
						.append(claim instanceof JarClaim.Owned owned ? owned.ecosystem().configId() : "fabric")
						.append('\n');
			}
			Files.writeString(file, out.toString());
			ForbricLog.info("[Forbric/DupeId] wrote %s — edit it to pick a different copy of any duplicated mod",
					file);
		} catch (IOException | RuntimeException e) {
			Caught.warn(e, "[Forbric/DupeId] could not write %s; there is no template to edit", OVERRIDE_FILE);
		}
	}

	/** Parses one ecosystem name, warning (and returning null) rather than throwing on anything unrecognised. */
	private static Ecosystem ecosystem(String raw, String where) {
		// The file this reads is the PLAYER'S. It has always spelled traditional Forge "minecraftforge", which is
		// why parsing goes through Ecosystem.parse rather than valueOf, and an override someone wrote months ago must
		// still read back.
		if (Ecosystem.namesMinecraftForge(raw)) {
			// Still read — a line someone wrote months ago is told why it stopped working — and not obeyed: no jar is
			// ever owned by MinecraftForge now, so the pin could only fail to apply further down, without a word.
			ForbricLog.warn("[Forbric/DupeId] %s: '%s' is ignored — Forbric no longer loads MinecraftForge mods; use "
					+ "fabric or neoforge", where, raw.trim());
			return null;
		}
		Ecosystem parsed = Ecosystem.parse(raw);
		if (parsed == null) {
			ForbricLog.warn("[Forbric/DupeId] %s: '%s' is not a loader — use fabric or neoforge", where, raw.trim());
		}
		return parsed;
	}

	/**
	 * Top-level jars only, sorted by path so ties are deterministic.
	 *
	 * <p>{@code universalAliases} collects the other half of the identity problem. A UNIVERSAL jar — one file
	 * carrying manifests for several loaders — enters as exactly ONE claim, under whichever ecosystem
	 * {@link MultiLoaderArbiter} picked, so the cross-jar pass below never sees it as contested and never issues
	 * an alias for it. But the losing side's identity is just as gone: the file is loaded once, and a Fabric mod
	 * asking {@code isModLoaded("iris")} of a jar loaded as NeoForge got no for an answer even though every class
	 * it wanted was present. Read those manifests here, where the file is already open, and hand their ids back.
	 */
	private static Set<Path> scanWrongGameOnly(Path modsDir, String minecraftVersion, Set<Path> disabled) {
		Set<Path> wrongGame = new LinkedHashSet<>();
		if (modsDir == null || !Files.isDirectory(modsDir)) return wrongGame;
		List<Path> jars;
		try (var entries = Files.list(modsDir)) {
			jars = entries.filter(p -> p.getFileName().toString().endsWith(".jar"))
					.filter(Files::isRegularFile).sorted().toList();
		} catch (Exception e) {
			Caught.warn(e, "[Forbric/DupeId] could not list %s", modsDir);
			return wrongGame;
		}
		for (Path jar : jars) {
			if (disabled.contains(jar.toAbsolutePath())) continue;
			refusedByPlatformRange(jar, minecraftVersion, wrongGame);
		}
		return wrongGame;
	}

	private static boolean refusedByPlatformRange(Path jar, String minecraftVersion, Set<Path> wrongGame) {
		if (!(MultiLoaderArbiter.claimOf(jar) instanceof JarClaim.Owned owned)) return false;
		Ecosystem owner = owned.ecosystem();
		if (owner == Ecosystem.FABRIC) {
			var mismatch = net.forbric.kernel.fabric.NestedFabricRequirements.unmetRoot(
					jar, net.forbric.kernel.fabric.NestedFabricRequirements.Platform.running(minecraftVersion));
			if (mismatch == null) return false;
			if (net.forbric.kernel.metadata.forge.EcosystemVersions.refusesRootPlatformRange()) {
				net.forbric.kernel.discovery.MetadataFailures.record(
						net.forbric.kernel.discovery.MetadataFailures.Failure.wrongGame(
								jar, Ecosystem.FABRIC, ForbricModDiscoverer.FABRIC_MANIFEST,
								List.of(mismatch.modId()), mismatch.displayName(), mismatch.reason()));
				wrongGame.add(jar.toAbsolutePath());
				return true;
			}
			net.forbric.kernel.metadata.forge.EcosystemVersions.recordMismatch();
			ForbricLog.warn("[Forbric/Versions] %s (%s) does not match this platform (%s) — loaded anyway because -D%s=load",
					mismatch.modId(), jar.getFileName(), mismatch.reason(),
					net.forbric.kernel.metadata.forge.EcosystemVersions.ROOT_PLATFORM_RANGE_SWITCH);
			return false;
		}
		if (owner == Ecosystem.NEOFORGE && !EarlyServiceJars.located(jar)) {
			var mismatch = net.forbric.kernel.metadata.forge.EcosystemVersions.unmetJar(jar);
			if (mismatch == null) return false;
			if (net.forbric.kernel.metadata.forge.EcosystemVersions.refusesRootPlatformRange()) {
				net.forbric.kernel.discovery.MetadataFailures.record(
						net.forbric.kernel.discovery.MetadataFailures.Failure.wrongGame(
								jar, Ecosystem.NEOFORGE, ForbricModDiscoverer.NEOFORGE_MANIFEST,
								mismatch.modIds(), mismatch.displayName(), mismatch.reason()));
				wrongGame.add(jar.toAbsolutePath());
				return true;
			}
			net.forbric.kernel.metadata.forge.EcosystemVersions.recordMismatch();
			return false;
		}
		return false;
	}

	private static List<Claim> scan(Path modsDir, EnvType envType, List<Alias> universalAliases, Set<Path> disabled,
			String minecraftVersion, Set<Path> wrongGame) {
		List<Claim> claims = new ArrayList<>();
		if (modsDir == null || !Files.isDirectory(modsDir)) return claims;

		ForbricModDiscoverer discoverer = new ForbricModDiscoverer();
		List<Path> jars;
		try (var entries = Files.list(modsDir)) {
			jars = new ArrayList<>(entries.filter(p -> p.getFileName().toString().endsWith(".jar"))
					.filter(Files::isRegularFile).sorted().toList());
		} catch (Exception e) {
			Caught.warn(e, "[Forbric/DupeId] could not list %s", modsDir);
			return claims;
		}
		// Run NeoForge early locators (IModFileCandidateLocator / IDependencyLocator / IModFileReader) before
		// arbitration so any candidate jars they add enter discovery and full cross-jar arbitration.
		Set<Path> seenPaths = new LinkedHashSet<>();
		for (Path jar : jars) seenPaths.add(jar.toAbsolutePath().normalize());
		for (Path extra : NeoEarlyLocators.locate(modsDir, envType, disabled)) {
			if (seenPaths.add(extra.toAbsolutePath().normalize())) jars.add(extra);
		}

		for (Path jar : jars) {
			if (disabled.contains(jar.toAbsolutePath())) continue;
			if (refusedByPlatformRange(jar, minecraftVersion, wrongGame)) continue;
			Claim claim = claimOf(discoverer, jar, envType, universalAliases);
			// An early-service jar NeoForge owns declares no mod (FML never reads its toml), yet it is the file the player
			// installed and the mod it carries is in its JarJar, with or without JarJar metadata (a service that locates
			// it adds it on NeoForge). An empty identity keeps it a root: its own classes and services stay, its nested
			// jars are inventoried, and the id its launcher toml repeats is claimed only by the mod that has it.
			if (claim == null && EarlyServiceJars.located(jar) && MultiLoaderArbiter.claimOf(jar).ownedBy(Ecosystem.NEOFORGE)) {
				claim = new Claim(jar, Ecosystem.NEOFORGE, List.of(), Map.of());
			}
			// Language/runtime bundles (notably kotlinforforge's -all jar) have JarJar metadata but no
			// mod manifest. Keep their physical root in the plan so their declared children are discovered.
			// An empty identity claims no mod id and cannot compete with a real mod or invent its presence.
			// Unowned, not merely without an owner: a refused jar's nested jars are not a library bundle's.
			// But not a NeoForge loader plug-in shaped like one: its JarJar mod is built against the plug-in, which Forbric
			// does not run, so neither loads, and the refusal is reported (LoaderPluginJudge).
			if (claim == null && MultiLoaderArbiter.claimOf(jar).unowned() && !LoaderPluginJudge.refuse(jar)) {
				try (JarFile zip = new JarFile(jar.toFile())) {
					if (zip.getEntry("META-INF/jarjar/metadata.json") != null) {
						claim = new Claim(jar, Ecosystem.NEOFORGE, List.of(), Map.of());
					}
				} catch (Exception e) {
					Caught.warn(e, "[Forbric/DupeId] could not inspect library bundle %s", jar.getFileName());
				}
			}
			if (claim != null) claims.add(claim);
		}
		return claims;
	}

	/**
	 * One jar's claim on the ids it declares, or {@code null} for a plain library — nobody claims it, so it cannot
	 * contest an id.
	 *
	 * <p>Split out of {@link #scan} so the nested pass can build claims for jars that are not in {@code mods/}:
	 * a JarJar/JiJ child is extracted to {@code .forbric-kernel/}, and the walk that produced this decision never
	 * goes there.
	 */
	static Claim claimOf(ForbricModDiscoverer discoverer, Path jar, EnvType envType, List<Alias> aliasesOut) {
		// Only an owned jar claims. A plain library has no identity; a refused MinecraftForge build claims nothing
		// either: it cannot win an id from the NeoForge or Fabric build of the same mod beside it, have its nested jars
		// inventoried as a mod's, or publish presence aliases from its fake halves. Its refusal is reported by discovery.
		if (!(MultiLoaderArbiter.claimOf(jar) instanceof JarClaim.Owned owned)) return null;
		Ecosystem owner = owned.ecosystem();
		Map<String, String> versions = new LinkedHashMap<>();
		List<String> ids = owner == Ecosystem.FABRIC
				? fabricIds(jar, envType, versions, true)
				: forgeFamilyIds(discoverer, jar, versions, owner);
		collectUniversalAliases(discoverer, jar, owner, envType, aliasesOut);
		return ids.isEmpty() ? null : new Claim(jar, owner, ids, Map.copyOf(versions));
	}

	/**
	 * Presence aliases for every ecosystem a universal jar declares but is not loaded as.
	 *
	 * <p>The id must come from the LOSING manifest, never the winner's — they are not always the same name. The
	 * JourneyMap jar declares {@code journeymap} to NeoForge and {@code journeymap-wrongloader} to Fabric, the
	 * latter being a deliberate marker so stock Fabric ignores the file. Aliasing the winner's id into Fabric
	 * would answer a question nobody asked and leave the real one unanswered.
	 */
	private static void collectUniversalAliases(ForbricModDiscoverer discoverer, Path jar,
			Ecosystem owner, EnvType envType, List<Alias> out) {
		List<Ecosystem> declared = MultiLoaderArbiter.declaredBy(jar);
		if (declared.size() < 2) return;

		for (Ecosystem lost : declared) {
			// declaredBy lists only the ecosystems Forbric loads: a MinecraftForge half is set aside, not lost to another
			// family, and no MinecraftForge mod list exists for an alias to answer in.
			if (lost == owner) continue;
			Map<String, String> versions = new LinkedHashMap<>();
			List<String> ids = lost == Ecosystem.FABRIC
					? fabricIds(jar, envType, versions, false)
					: forgeFamilyIds(discoverer, jar, versions, lost);
			for (String id : ids) {
				out.add(new Alias(id, lost, versions.get(id)));
			}
		}
	}

	private static List<String> fabricIds(Path jar, EnvType envType, Map<String, String> versions,
			boolean recordExcluded) {
		try (JarFile zip = new JarFile(jar.toFile())) {
			ZipEntry entry = zip.getEntry(ForbricModDiscoverer.FABRIC_MANIFEST);
			if (entry == null) return List.of();
			try (InputStream in = zip.getInputStream(entry)) {
				KernelModMetadata metadata = FabricModMetadataParser.read(in);
				if (metadata == null || metadata.getId() == null) return List.of();
				// The environment filter, mirrored from FabricModDiscovery: a jar the running side will drop must
				// not win an id here, or the mod ends up loaded by nobody.
				if (envType != null && !metadata.getEnvironment().matches(envType)) {
					if (recordExcluded) net.forbric.kernel.fabric.EnvironmentExcludedMods.record(metadata, jar);
					return List.of();
				}
				if (metadata.getVersion() != null) versions.put(metadata.getId(), metadata.getVersion().toString());
				return List.of(metadata.getId());
			}
		} catch (Exception e) {
			Caught.warn(e, "[Forbric/DupeId] could not read Fabric metadata from %s; it claims no Fabric mod id",
					jar.getFileName());
			return List.of();
		}
	}

	private static List<String> forgeFamilyIds(ForbricModDiscoverer discoverer, Path jar,
			Map<String, String> versions, Ecosystem family) {
		List<String> ids = new ArrayList<>();
		try {
			for (DiscoveredMod mod : discoverer.discoverJar(jar)) {
				if (mod.getEcosystem() != family) continue;
				if (mod.getId() == null || ids.contains(mod.getId())) continue;
				ids.add(mod.getId());
				if (mod.getVersion() != null) versions.put(mod.getId(), mod.getVersion());
			}
		} catch (Exception e) {
			Caught.warn(e, "[Forbric/DupeId] could not read Forge-family metadata from %s; it claims no %s mod id",
					jar.getFileName(), family);
		}
		return ids;
	}
}
