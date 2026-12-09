/* Copyright 2026 The Forbric Project. Licensed under the Apache License, Version 2.0. */
package net.forbric.kernel.boot;

import java.io.*;
import java.nio.file.Path;
import java.util.*;
import java.util.jar.JarFile;
import java.util.zip.ZipEntry;
import java.util.zip.ZipInputStream;
import net.fabricmc.api.EnvType;
import net.forbric.api.*;
import net.forbric.kernel.discovery.ForbricModDiscoverer;
import net.forbric.kernel.discovery.ModAnnotationScanner;
import net.forbric.kernel.fabric.FabricModMetadataParser;
import net.forbric.kernel.util.Caught;
import net.forbric.kernel.util.ForbricLog;
import org.objectweb.asm.ClassReader;
import org.objectweb.asm.Opcodes;
import org.objectweb.asm.Type;
import org.objectweb.asm.tree.*;

/** Reads only evidence strong enough to constrain candidate selection; arbitrary class references are not requirements. */
final class CandidateContractScanner {
	private enum Match { YES, NO, UNKNOWN }
	/**
	 * {@code unsupported} names an entrypoint form the closure cannot follow; it is then unproved, never skipped.
	 * {@code desc} null means the one public method of that name. {@code alwaysRuns} false (an event listener whose
	 * event may never fire) keeps every contract it finds soft and does not report what it could not follow.
	 */
	private record Entry(String owner, String method, String unsupported, String desc, boolean alwaysRuns) {
		Entry(String owner, String method, String unsupported) { this(owner, method, unsupported, null, true); }
	}
	/** {@code merged}: Mixin code runs inside its target, where access wideners and subclass access apply. */
	private record MemberUse(boolean field, int opcode, boolean interfaceOwner, String caller, boolean merged, String symbolicOwner) {
		MemberUse(boolean field, int opcode, boolean interfaceOwner, String caller) { this(field, opcode, interfaceOwner, caller, false, null); }
		MemberUse(boolean field, int opcode, boolean interfaceOwner, String caller, boolean merged) { this(field, opcode, interfaceOwner, caller, merged, null); }
		boolean staticUse() { return opcode == Opcodes.INVOKESTATIC || opcode == Opcodes.GETSTATIC || opcode == Opcodes.PUTSTATIC; }
		boolean writesField() { return opcode == Opcodes.PUTFIELD || opcode == Opcodes.PUTSTATIC; }
	}
	/** One way a Mixin member can be located in its target: {@code desc} null matches any descriptor. */
	record Selector(String name, String desc) { }
	/**
	 * What a Mixin needs its target to declare itself (Mixin searches the target class, not its supertypes).
	 * {@code isStatic} null means the modifier is not compared (injector targets); {@code necessary} false means
	 * Mixin carries on without it (an injector nobody requires to match).
	 */
	private record MixinMember(boolean field, List<Selector> alternatives, Boolean isStatic, String kind, boolean necessary) { }
	/** Every declared Mixin target, and the members each Mixin (by class) merges into it. */
	private record Declared(Set<String> targets, Map<String, Map<String, Set<String>>> added) { }
	private static final String SHADOW = "Lorg/spongepowered/asm/mixin/Shadow;", OVERWRITE = "Lorg/spongepowered/asm/mixin/Overwrite;",
			ACCESSOR = "Lorg/spongepowered/asm/mixin/gen/Accessor;", INVOKER = "Lorg/spongepowered/asm/mixin/gen/Invoker;";
	/** Injectors whose {@code method} selectors name methods of the target (Mixin and MixinExtras). */
	private static final Set<String> INJECTORS = Set.of("Lorg/spongepowered/asm/mixin/injection/Inject;",
			"Lorg/spongepowered/asm/mixin/injection/Redirect;", "Lorg/spongepowered/asm/mixin/injection/ModifyArg;",
			"Lorg/spongepowered/asm/mixin/injection/ModifyArgs;", "Lorg/spongepowered/asm/mixin/injection/ModifyVariable;",
			"Lorg/spongepowered/asm/mixin/injection/ModifyConstant;", "Lcom/llamalad7/mixinextras/injector/ModifyExpressionValue;",
			"Lcom/llamalad7/mixinextras/injector/ModifyReceiver;", "Lcom/llamalad7/mixinextras/injector/ModifyReturnValue;",
			"Lcom/llamalad7/mixinextras/injector/WrapWithCondition;", "Lcom/llamalad7/mixinextras/injector/v2/WrapWithCondition;",
			"Lcom/llamalad7/mixinextras/injector/wrapoperation/WrapOperation;", "Lcom/llamalad7/mixinextras/injector/wrapmethod/WrapMethod;");
	private record Metadata(List<UnifiedDependency> dependencies, Map<String, String> provides,
			List<String> mixins, List<Entry> entries, List<Exclusion> exclusions) { }
	/** A declared "cannot run with": {@code constraint} null means the range could not be read. */
	private record Exclusion(String modId, String constraint, boolean hard) { }
	private static final Set<String> LISTENERS = Set.of("Lnet/minecraftforge/eventbus/api/listener/SubscribeEvent;",
			"Lnet/minecraftforge/eventbus/api/SubscribeEvent;", "Lnet/neoforged/bus/api/SubscribeEvent;");
	/** Mod-bus lifecycle events FML posts on every launch of that side; a null side means both. */
	private static final Map<String, Optional<EnvType>> LIFECYCLE = lifecycleEvents();
	private static Map<String, Optional<EnvType>> lifecycleEvents() {
		Map<String, Optional<EnvType>> events = new HashMap<>();
		for (String pkg : List.of("net/minecraftforge/fml/event/lifecycle/", "net/neoforged/fml/event/lifecycle/")) {
			for (String common : List.of("FMLCommonSetupEvent", "FMLLoadCompleteEvent", "InterModEnqueueEvent", "InterModProcessEvent")) events.put(pkg + common, Optional.empty());
			events.put(pkg + "FMLClientSetupEvent", Optional.of(EnvType.CLIENT));
			events.put(pkg + "FMLDedicatedServerSetupEvent", Optional.of(EnvType.SERVER));
		}
		return Map.copyOf(events);
	}
	static final int HELPER_DEPTH_LIMIT = 32;
	static final int HELPER_NODE_LIMIT = 256;
	static final int HELPER_INSTRUCTION_LIMIT = 32768;

	/**
	 * A reference no installed jar can meet because it names the build of a dependency made for the consumer's OWN
	 * ecosystem, while every installed build of that dependency is another ecosystem's: iris' Fabric build beside
	 * only sodium's NeoForge build, whose {@code MixinFluidRendererImpl} targets
	 * {@code sodium.fabric.render.FluidRendererImpl}. Neither native loader can produce that pairing (native Fabric
	 * refuses to start without a Fabric sodium); it exists because this one satisfies a dependency across ecosystems.
	 *
	 * <p>Rules of this kind never steer: no installed build has the class, so no choice can meet them, and a hard rule
	 * with no provider would drop a nested consumer or fail the legacy search. They are reported instead, CONFIRMED
	 * when the reference is an unconditional required contract ({@code required}), a suspicion otherwise.
	 */
	record MissingBuild(String dependency, String owner, boolean required) {
		static final String PREFIX = "ecosystem-build:";
		String ruleId() { return PREFIX + (required ? "required:" : "unproved:") + dependency + ":" + owner; }
		/** The reference a rule of this kind carries, or null for any other rule. Mod ids and class names hold no ':'. */
		static MissingBuild of(JointCandidateSelector.Rule rule) {
			if (!rule.id().startsWith(PREFIX)) return null;
			String[] parts = rule.id().substring(PREFIX.length()).split(":", 3);
			return parts.length == 3 ? new MissingBuild(parts[1], parts[2], parts[0].equals("required")) : null;
		}
	}
	/** Fewer leading package segments than this name no namespace a dependency can be said to own. */
	static final int MIN_ROOT_SEGMENTS = 3;

	private CandidateContractScanner() { }

	static List<JointCandidateSelector.Rule> scan(List<DuplicateModArbiter.Claim> claims, EnvType side) {
		Map<Path, Set<String>> owners = new LinkedHashMap<>();
		for (var claim : claims) owners.put(JointCandidateSelector.path(claim), Set.copyOf(claim.modIds()));
		return scan(claims, side, false, owners);
	}

	/** The complete graph supplies each physical jar separately; a parent must not claim a losing child's classes. */
	static List<JointCandidateSelector.Rule> scanPhysical(List<DuplicateModArbiter.Claim> claims, EnvType side,
			Map<Path, Set<String>> symbolOwners) {
		return scan(claims, side, true, symbolOwners);
	}

	private static List<JointCandidateSelector.Rule> scan(List<DuplicateModArbiter.Claim> claims, EnvType side,
			boolean physicalOnly, Map<Path, Set<String>> symbolOwners) {
		Map<Path, Inventory> inventories = new LinkedHashMap<>();
		Map<Path, Metadata> metadata = new LinkedHashMap<>();
		List<JointCandidateSelector.Rule> rules = new ArrayList<>();
		for (var claim : claims) {
			Path path = JointCandidateSelector.path(claim);
			try {
				Inventory inventory = new Inventory(path, physicalOnly);
				inventories.put(path, inventory);
				metadata.put(path, readMetadata(claim, inventory, side));
			} catch (Exception unreadable) {
				Caught.warn(unreadable, "[Forbric/Arbitration] could not read the candidate contracts of %s; arbitration "
						+ "treats it as uncertain", path.getFileName());
				Map<String, String> knownProvides = new LinkedHashMap<>();
				for (String id : claim.modIds()) knownProvides.put(JointCandidateSelector.key(id), claim.versionOf(id));
				metadata.put(path, new Metadata(List.of(), knownProvides, List.of(), List.of(), List.of()));
				rules.add(new JointCandidateSelector.Rule("metadata", path, Set.of(), Set.of(path), true,
						"candidate contracts could not be fully read: " + unreadable.getClass().getSimpleName()));
			}
		}
		// Candidate bytecode is pre-Mixin. Even an optional/plugin-controlled declaration can add the very
		// member an entrypoint will call; its declaration proves uncertainty, not that the member stays absent.
		Set<String> transformedTargets = new HashSet<>();
		Map<String, Map<String, Set<String>>> mixinAdded = new HashMap<>();
		for (var entry : metadata.entrySet()) {
			Declared declared = declaredMixins(entry.getValue(), inventories.get(entry.getKey()), side);
			transformedTargets.addAll(declared.targets());
			declared.added().forEach((target, members) -> members.forEach((member, by) ->
					mixinAdded.computeIfAbsent(target, k -> new HashMap<>()).computeIfAbsent(member, k -> new HashSet<>()).addAll(by)));
		}
		Map<Path, Ecosystem> ecosystems = new HashMap<>();
		for (var claim : claims) ecosystems.put(JointCandidateSelector.path(claim), claim.ecosystem());
		Map<String, Integer> providerCounts = new HashMap<>();
		for (Metadata candidate : metadata.values()) for (String key : candidate.provides().keySet()) providerCounts.merge(key, 1, Integer::sum);
		Set<String> contestedKeys = new HashSet<>();
		providerCounts.forEach((key, count) -> { if (count > 1) contestedKeys.add(key); });
		ForeignBuilds foreignBuilds = new ForeignBuilds(metadata, inventories, ecosystems);
		int omittedUncontested = 0;
		for (var claim : claims) {
			Path source = JointCandidateSelector.path(claim);
			Metadata mod = metadata.get(source); Inventory inventory = inventories.get(source);
			if (mod == null || inventory == null) continue;
			List<UnifiedDependency> mandatory = mod.dependencies().stream().filter(UnifiedDependency::isMandatory)
					.filter(d -> d.appliesOn(side == EnvType.SERVER ? Side.DEDICATED_SERVER : Side.CLIENT)).toList();
			List<UnifiedDependency> symbolDependencies = new ArrayList<>();
			List<String> requiredKeys = new ArrayList<>();
			for (UnifiedDependency dependency : mandatory) {
				if (net.forbric.kernel.util.PlatformIds.provides(dependency.getModId())) continue;
				String key = providedKey(dependency.getModId(), metadata);
				// DependencyAudit owns a missing installation and a version nobody installed: it warns, offers its
				// dialog and loads the mod anyway. Arbitration only decides between installed candidates, so a
				// requirement that no candidate can meet is not a choice here and must not become one (gate-m20).
				if (key == null) continue;
				if (!mod.provides().containsKey(key)) requiredKeys.add(key);
				symbolDependencies.add(new UnifiedDependency(key, dependency.getVersionConstraint(), true));
				Set<Path> providers = new LinkedHashSet<>(), unknown = new LinkedHashSet<>();
				for (var candidate : metadata.entrySet()) {
					String version = candidate.getValue().provides().get(key);
					if (version == null) continue;
					if (VersionPredicate.matchesStrictly(dependency.getVersionConstraint(), version)) providers.add(candidate.getKey());
					else if (VersionPredicate.matches(dependency.getVersionConstraint(), version)) unknown.add(candidate.getKey());
				}
				if (providers.isEmpty() && unknown.isEmpty()) continue;
				rules.add(new JointCandidateSelector.Rule("dependency:" + dependency.getModId(), source, providers, unknown, true,
						"requires " + dependency.getModId() + " " + dependency.getVersionConstraint()));
			}
			// Negative constraints are dependency constraints too (PLAN.md:62): prefer the build the mod can run with.
			for (Exclusion exclusion : mod.exclusions()) {
				if (net.forbric.kernel.util.PlatformIds.provides(exclusion.modId())) continue;
				String key = providedKey(exclusion.modId(), metadata); if (key == null) continue;
				Set<Path> excluded = new LinkedHashSet<>(), maybe = new LinkedHashSet<>();
				for (var candidate : metadata.entrySet()) {
					String version = candidate.getValue().provides().get(key);
					if (version == null || candidate.getKey().equals(source)) continue;
					if (exclusion.constraint() != null && VersionPredicate.matchesStrictly(exclusion.constraint(), version)) excluded.add(candidate.getKey());
					else if (exclusion.constraint() == null || VersionPredicate.matches(exclusion.constraint(), version)) maybe.add(candidate.getKey());
				}
				if (excluded.isEmpty() && maybe.isEmpty()) continue;
				String range = exclusion.constraint() == null ? "(unreadable range)" : exclusion.constraint();
				rules.add(new JointCandidateSelector.Rule((exclusion.hard() ? "breaks:" : "conflicts:") + exclusion.modId(), source, excluded, maybe,
						exclusion.hard(), (exclusion.hard() ? "declares it cannot run with " : "declares it conflicts with ") + exclusion.modId() + " " + range, true));
			}
			if (physicalOnly) for (String own : symbolOwners.getOrDefault(source, Set.of())) symbolDependencies.add(new UnifiedDependency(own, "*", true));
			ForeignBuilds.Consumer foreign = foreignBuilds.of(source, claim.ecosystem(), requiredKeys, rules);
			for (String config : mod.mixins()) scanMixins(source, config, inventory, symbolDependencies, symbolOwners, inventories, side,
					transformedTargets, mixinAdded, foreign, rules);
			boolean relevantToContest = isRelevantToContest(mod, symbolDependencies, symbolOwners, metadata, contestedKeys);
			var calls = new EntrypointCalls(source, inventory, symbolDependencies, symbolOwners, inventories, transformedTargets,
					foreign, rules, relevantToContest);
			// Scan unconditional lifecycle entrypoints before optional event subscribers so the latter cannot exhaust the mod-level instruction cap first.
			for (Entry entry : mod.entries()) if (entry.alwaysRuns()) calls.scan(entry);
			for (Entry entry : mod.entries()) if (!entry.alwaysRuns()) calls.scan(entry);
			omittedUncontested += calls.omittedUncontested();
		}
		if (omittedUncontested > 0) {
			ForbricLog.debug("[Forbric/Arbitration] omitted %d entrypoint closure note(s) for mod(s) with no contested candidate or dependency",
					omittedUncontested);
		}
		return List.copyOf(rules);
	}

	/**
	 * Whether this consumer's entrypoint closure can constrain any choice between competing candidates: either the
	 * consumer itself provides a contested id, or one of the candidates matched by its symbol dependencies does.
	 */
	private static boolean isRelevantToContest(Metadata mod, List<UnifiedDependency> symbolDependencies,
			Map<Path, Set<String>> symbolOwners, Map<Path, Metadata> metadata, Set<String> contestedKeys) {
		if (contestedKeys.isEmpty()) return false;
		if (mod.provides().keySet().stream().anyMatch(contestedKeys::contains)) return true;
		Set<String> depKeys = new HashSet<>();
		for (UnifiedDependency dep : symbolDependencies) {
			String key = JointCandidateSelector.key(dep.getModId());
			if (contestedKeys.contains(key)) return true;
			depKeys.add(key);
		}
		for (var entry : symbolOwners.entrySet()) {
			boolean matchesDep = false;
			boolean ownsContested = false;
			for (String raw : entry.getValue()) {
				String key = JointCandidateSelector.key(raw);
				if (depKeys.contains(key)) matchesDep = true;
				if (contestedKeys.contains(key)) ownsContested = true;
			}
			if (!matchesDep) continue;
			if (ownsContested) return true;
			Metadata candidate = metadata.get(entry.getKey());
			if (candidate != null && candidate.provides().keySet().stream().anyMatch(contestedKeys::contains)) return true;
		}
		return false;
	}

	/**
	 * The provides key an installed candidate answers {@code id} under, or null when none does. Same order as
	 * DependencyAudit: the exact id (and every provides alias) first, then {@link ModIds#collapsed} only when
	 * exactly one installed mod collapses to it. Several jars of that ONE mod (its builds for each ecosystem) are
	 * still one mod; two different mods collapsing to the same key decline, exactly as the audit does.
	 */
	private static String providedKey(String id, Map<Path, Metadata> metadata) {
		String exact = JointCandidateSelector.key(id);
		Set<String> keys = new TreeSet<>();
		for (Metadata candidate : metadata.values()) keys.addAll(candidate.provides().keySet());
		if (keys.contains(exact)) return exact;
		if (!ModIds.enabled()) return null;
		String wanted = ModIds.collapsed(id);
		if (wanted == null || wanted.isEmpty()) return null;
		// Keyed by who provides it: one mod reached under its id and a provides alias is still one candidate set.
		Map<Set<Path>, String> spelled = new LinkedHashMap<>();
		for (String key : keys) {
			if (!wanted.equals(ModIds.collapsed(key))) continue;
			Set<Path> providers = new HashSet<>();
			for (var candidate : metadata.entrySet()) if (candidate.getValue().provides().containsKey(key)) providers.add(candidate.getKey());
			spelled.putIfAbsent(providers, key);
		}
		return spelled.size() == 1 ? spelled.values().iterator().next() : null;
	}

	private static Metadata readMetadata(DuplicateModArbiter.Claim claim, Inventory jar, EnvType side) throws Exception {
		List<UnifiedDependency> dependencies = new ArrayList<>(); Map<String, String> provides = new LinkedHashMap<>();
		for (String id : claim.modIds()) provides.put(JointCandidateSelector.key(id), claim.versionOf(id));
		List<String> mixins = new ArrayList<>(); List<Entry> entries = new ArrayList<>(); List<Exclusion> exclusions = new ArrayList<>();
		if (claim.ecosystem() == null) return new Metadata(List.of(), Map.of(), List.of(), List.of(), List.of());
		if (claim.ecosystem() == Ecosystem.FABRIC) {
			byte[] manifest = jar.read("fabric.mod.json");
			if (manifest == null) throw new IOException("no Fabric metadata");
			var mod = FabricModMetadataParser.read(new ByteArrayInputStream(manifest));
			dependencies.addAll(KernelFabricEcosystem.unifiedDependencies(mod));
			for (var dependency : mod.getDependencies()) {
				var kind = dependency.getKind();
				if (kind == net.fabricmc.loader.api.metadata.ModDependency.Kind.BREAKS || kind == net.fabricmc.loader.api.metadata.ModDependency.Kind.CONFLICTS)
					exclusions.add(new Exclusion(dependency.getModId(), KernelFabricEcosystem.constraintOf(dependency), !kind.isSoft()));
			}
			for (String alias : mod.getProvides()) provides.put(JointCandidateSelector.key(alias), mod.getVersion().getFriendlyString());
			for (var config : mod.getMixinConfigs()) if (side == null || config.environment().matches(side)) mixins.add(config.config());
			Map<String, String> phases = new LinkedHashMap<>(Map.of("preLaunch", "onPreLaunch", "main", "onInitialize"));
			phases.put(side == EnvType.SERVER ? "server" : "client", side == EnvType.SERVER ? "onInitializeServer" : "onInitializeClient");
			for (var phase : phases.entrySet()) for (var entry : mod.getEntrypoints().getOrDefault(phase.getKey(), List.of())) {
				// These all run (KernelFabricLoader resolves "Cls::member" and hands other adapters to their
				// language adapter), so none may be dropped silently. The default and Kotlin adapters both call the
				// named method, or the phase method on the class/object; another adapter is explicitly unproved.
				String value = entry.value(); int member = value.indexOf("::");
				String owner = (member < 0 ? value : value.substring(0, member)).replace('.', '/');
				if (!entry.isDefaultAdapter() && !"kotlin".equals(entry.adapter())) {
					entries.add(new Entry(owner, null, "language adapter '" + entry.adapter() + "'")); continue;
				}
				entries.add(new Entry(owner, member < 0 ? phase.getValue() : value.substring(member + 2), null));
			}
		} else {
			for (DiscoveredMod mod : new ForbricModDiscoverer().discoverJar(claim.jar())) {
				if (mod.getEcosystem() != claim.ecosystem() || !claim.modIds().contains(mod.getId())) continue;
				dependencies.addAll(mod.getDependencies()); mixins.addAll(mod.getMixinConfigs());
			}
			exclusions.addAll(forgeExclusions(claim, jar, side));
			for (var entry : ModAnnotationScanner.scan(claim.jar())) {
				if (entry.family != claim.ecosystem() || !claim.modIds().contains(entry.modId)) continue;
				if (!entry.dists.isEmpty() && !entry.dists.contains(side == EnvType.SERVER ? "DEDICATED_SERVER" : "CLIENT")) continue;
				entries.add(new Entry(entry.className.replace('.', '/'), "<init>", null));
			}
			entries.addAll(subscriberEntries(claim, jar, side));
		}
		return new Metadata(List.copyOf(dependencies), Map.copyOf(provides), List.copyOf(mixins), List.copyOf(entries), List.copyOf(exclusions));
	}

	/**
	 * The static listeners of a Forge-family mod's {@code @EventBusSubscriber} classes. One for an FML lifecycle
	 * event of this side runs on every launch, so it is held to entrypoint rules; any other may never fire.
	 */
	private static List<Entry> subscriberEntries(DuplicateModArbiter.Claim claim, Inventory jar, EnvType side) throws IOException {
		String annotation = claim.ecosystem() == Ecosystem.NEOFORGE ? "Lnet/neoforged/fml/common/EventBusSubscriber;" : "Lnet/minecraftforge/fml/common/Mod$EventBusSubscriber;";
		String dist = side == EnvType.SERVER ? "DEDICATED_SERVER" : "CLIENT";
		List<Entry> entries = new ArrayList<>();
		for (ClassNode node : jar.classesMentioning("EventBusSubscriber")) {
			AnnotationNode subscriber = find(annotations(node.visibleAnnotations, node.invisibleAnnotations), annotation);
			if (subscriber == null) continue;
			if (value(subscriber, "modid") instanceof String owner && !owner.isEmpty() && !claim.modIds().contains(owner)) continue;
			if (side != null && value(subscriber, "value") instanceof List<?> dists && !dists.isEmpty()
					&& dists.stream().noneMatch(d -> d instanceof String[] e && e.length == 2 && e[1].equals(dist))) continue;
			for (MethodNode method : node.methods) {
				if ((method.access & Opcodes.ACC_STATIC) == 0 || annotations(method.visibleAnnotations, method.invisibleAnnotations)
						.stream().noneMatch(a -> LISTENERS.contains(a.desc))) continue;
				Type[] arguments = Type.getArgumentTypes(method.desc);
				Optional<EnvType> lifecycle = arguments.length == 1 && arguments[0].getSort() == Type.OBJECT ? LIFECYCLE.get(arguments[0].getInternalName()) : null;
				boolean always = lifecycle != null && (lifecycle.isEmpty() || lifecycle.get() == side);
				entries.add(new Entry(node.name, method.name, null, method.desc, always));
			}
		}
		return entries;
	}

	/**
	 * NeoForge {@code type="incompatible"} (hard) and {@code "discouraged"} (soft) entries, read from the toml here
	 * because the shared parser models only positive dependencies and reads both as optional ones.
	 */
	private static List<Exclusion> forgeExclusions(DuplicateModArbiter.Claim claim, Inventory jar, EnvType side) throws IOException {
		byte[] toml = jar.read(claim.ecosystem() == Ecosystem.NEOFORGE ? "META-INF/neoforge.mods.toml" : "META-INF/mods.toml");
		if (toml == null) return List.of();
		com.electronwill.nightconfig.core.UnmodifiableConfig config;
		try { config = new com.electronwill.nightconfig.toml.TomlParser().parse(new StringReader(new String(toml, java.nio.charset.StandardCharsets.UTF_8))); }
		catch (RuntimeException malformed) {
			Caught.warn(malformed, "[Forbric/Arbitration] could not parse the mods.toml of %s; its incompatible and "
					+ "discouraged entries are not applied", jar.jar.getFileName());
			return List.of();
		}
		List<Exclusion> exclusions = new ArrayList<>();
		for (String id : claim.modIds()) {
			Object declared = config.get(List.of("dependencies", id));
			if (!(declared instanceof List<?> entries)) continue;
			for (Object entry : entries) {
				if (!(entry instanceof com.electronwill.nightconfig.core.UnmodifiableConfig dependency)) continue;
				String type = dependency.getOrElse("type", ""), modId = dependency.getOrElse("modId", "");
				boolean hard = "incompatible".equalsIgnoreCase(type.trim());
				if (!hard && !"discouraged".equalsIgnoreCase(type.trim()) || modId.isBlank()) continue;
				if (!UnifiedDependency.SideScope.parse(dependency.getOrElse("side", (String) null)).includes(side == EnvType.SERVER ? Side.DEDICATED_SERVER : Side.CLIENT)) continue;
				String constraint;
				try { constraint = net.forbric.kernel.metadata.forge.ForgeVersionRangeTranslator.toFabricPredicate(dependency.getOrElse("versionRange", (String) null)); }
				catch (IllegalArgumentException malformed) {
					Caught.warn(malformed, "[Forbric/Arbitration] %s's %s entry for %s has an unreadable versionRange; it "
							+ "applies to every version", jar.jar.getFileName(), type.trim(), modId);
					constraint = null;
				}
				exclusions.add(new Exclusion(modId, constraint, hard));
			}
		}
		return exclusions;
	}

	private static void scanMixins(Path source, String name, Inventory jar, List<UnifiedDependency> dependencies,
			Map<Path, Set<String>> symbolOwners, Map<Path, Inventory> inventories, EnvType side, Set<String> transformedTargets,
			Map<String, Map<String, Set<String>>> mixinAdded, ForeignBuilds.Consumer foreign, List<JointCandidateSelector.Rule> rules) {
		try {
			byte[] bytes = jar.read(name); if (bytes == null) { rules.add(unknown(source, "config:" + name, "mixin config not readable")); return; }
			var config = net.forbric.kernel.mixin.MixinConfigJson.parse(bytes);
			String pkg = config.get("package"); if (pkg == null) return;
			boolean required = Boolean.TRUE.equals(config.get("required"));
			boolean unconditional = config.get("plugin") == null;
			// Native Mixin: an injector's own require wins; otherwise the config's injectors.defaultRequire (default 0).
			int defaultRequire = config.get(List.of("injectors", "defaultRequire")) instanceof Number number ? number.intValue() : 0;
			List<String> mixins = new ArrayList<>();
			for (String list : List.of("mixins", side == EnvType.SERVER ? "server" : "client")) {
				Object value = config.get(list); if (value instanceof List<?> rows) for (Object row : rows) if (row instanceof String text) mixins.add(text);
			}
			Set<String> memberIds = new HashSet<>();
			for (String mixin : mixins) {
				ClassNode node = jar.node((pkg + "." + mixin).replace('.', '/'));
				if (node == null) { rules.add(unknown(source, "mixin:" + name + ":" + mixin, "mixin class not readable")); continue; }
				List<String> targets = new ArrayList<>(); boolean conditionalAnnotation = false, disabledOnSide = false;
				for (AnnotationNode annotation : annotations(node.visibleAnnotations, node.invisibleAnnotations)) {
					if (annotation.desc.equals("Lorg/spongepowered/asm/mixin/Mixin;")) {
						if (annotation.values == null) continue;
						for (int i = 0; i < annotation.values.size(); i += 2) {
							String key = String.valueOf(annotation.values.get(i));
							if (!(key.equals("value") || key.equals("targets"))) continue;
							Object value = annotation.values.get(i + 1);
							if (value instanceof List<?> list) for (Object target : list) targets.add(target instanceof Type type ? type.getInternalName() : String.valueOf(target).replace('.', '/'));
						}
					} else if (annotation.desc.equals("Lnet/fabricmc/api/Environment;")) {
						boolean known = false;
						if (side != null && annotation.values != null) for (int i = 0; i < annotation.values.size(); i += 2) {
							if (!"value".equals(annotation.values.get(i)) || !(annotation.values.get(i + 1) instanceof String[] value) || value.length != 2) continue;
							known = value[1].equals("CLIENT") || value[1].equals("SERVER");
							if (known && !value[1].equals(side.name())) disabledOnSide = true;
						}
						if (!known) conditionalAnnotation = true;
					} else conditionalAnnotation = true;
				}
				if (disabledOnSide) continue;
				boolean hard = required && unconditional && !conditionalAnnotation;
				for (String target : targets) {
					if (!belongsToDependency(target, dependencies, symbolOwners, inventories)) {
						foreign.note(target, hard, "its mixin " + mixin + " targets");
						continue;
					}
					addSymbolRule(source, "mixin:" + name + ":" + mixin + ":" + target, target, null, null, null,
							hard, "mixin " + mixin + " needs target " + target, inventories, Set.of(), rules);
					// A class this jar ships itself is the build the Mixin was compiled with: no choice between builds.
					if (jar.has(target)) continue;
					Map<String, Set<String>> added = mixinAdded.getOrDefault(target, Map.of());
					for (MixinMember member : mixinMembers(node, target, defaultRequire)) {
						String wanted = member.alternatives().stream().map(s -> s.name() + (s.desc() == null ? "" : (member.field() ? ":" : "") + s.desc()))
								.collect(java.util.stream.Collectors.joining("|"));
						String id = "mixin-member:" + name + ":" + mixin + ":" + target + ":" + member.kind() + ":" + wanted + ":" + (hard && member.necessary());
						if (!memberIds.add(id)) continue;
						// Mixin rejects the whole class when one of these is missing, exactly like a missing target;
						// an injector only when its require (or the config's defaultRequire) asks for a match.
						addRule(source, id, target,
								candidate -> candidate.mixinMember(target, member, added, node.name), hard && member.necessary(),
								"mixin " + mixin + " " + member.kind() + " " + target + "#" + wanted, inventories, rules);
					}
				}
				scanMixinBody(source, mixin, node, targets, jar, dependencies, symbolOwners, inventories, transformedTargets, foreign, rules);
			}
		} catch (Exception malformed) {
			Caught.warn(malformed, "[Forbric/Arbitration] could not verify the activation of mixin config %s in %s; "
					+ "arbitration treats it as uncertain", name, source.getFileName());
			rules.add(unknown(source, "config:" + name, "could not verify mixin activation: " + malformed.getClass().getSimpleName()));
		}
	}

	/**
	 * The members a Mixin's own code calls or reads in its dependencies. That code runs only when its target
	 * does, so a missing member is a suspicion to report, never a required contract.
	 */
	private static void scanMixinBody(Path source, String mixin, ClassNode node, List<String> targets, Inventory jar,
			List<UnifiedDependency> dependencies, Map<Path, Set<String>> symbolOwners, Map<Path, Inventory> inventories,
			Set<String> transformedTargets, ForeignBuilds.Consumer foreign, List<JointCandidateSelector.Rule> rules) {
		String caller = targets.isEmpty() ? node.name : targets.getFirst();
		Set<String> seen = new HashSet<>();
		for (MethodNode method : node.methods) {
			if (method.instructions.size() == 0 || annotations(method.visibleAnnotations, method.invisibleAnnotations).stream()
					.anyMatch(a -> a.desc.equals(SHADOW) || a.desc.equals(ACCESSOR) || a.desc.equals(INVOKER))) continue;
			for (AbstractInsnNode instruction : method.instructions) {
				String owner, member, desc; MemberUse use;
				if (instruction instanceof MethodInsnNode call) {
					owner = call.owner; member = call.name; desc = call.desc; use = new MemberUse(false, call.getOpcode(), call.itf, caller, true);
				} else if (instruction instanceof FieldInsnNode field) {
					owner = field.owner; member = field.name; desc = field.desc; use = new MemberUse(true, field.getOpcode(), false, caller, true);
				} else continue;
				if (jar.has(owner)) continue;
				if (!belongsToDependency(owner, dependencies, symbolOwners, inventories)) {
					foreign.note(owner, false, "its mixin " + mixin + " (runs only when its target does) uses");
					continue;
				}
				String id = "mixin-use:" + mixin + ":" + owner + "#" + member + desc + ":" + instruction.getOpcode();
				if (!seen.add(id)) continue;
				addSymbolRule(source, id, owner, member, desc, use, false, "mixin " + mixin + " (runs only when its target does) uses "
						+ org.objectweb.asm.util.Printer.OPCODES[instruction.getOpcode()] + " " + owner + "#" + member + desc,
						inventories, transformedTargets, rules);
			}
		}
	}

	/** The members this Mixin needs {@code target} itself to declare, with the name rules native Mixin applies. */
	private static List<MixinMember> mixinMembers(ClassNode mixin, String target, int defaultRequire) {
		List<MixinMember> members = new ArrayList<>();
		for (FieldNode field : mixin.fields) {
			AnnotationNode shadow = find(annotations(field.visibleAnnotations, field.invisibleAnnotations), SHADOW);
			if (shadow == null) continue;
			List<Selector> names = new ArrayList<>(List.of(new Selector(field.name, field.desc)));
			for (String alias : strings(shadow, "aliases")) names.add(new Selector(alias, field.desc));
			members.add(new MixinMember(true, names, (field.access & Opcodes.ACC_STATIC) != 0, "shadows field", true));
		}
		for (MethodNode method : mixin.methods) {
			boolean isStatic = (method.access & Opcodes.ACC_STATIC) != 0;
			for (AnnotationNode annotation : annotations(method.visibleAnnotations, method.invisibleAnnotations)) {
				if (annotation.desc.equals(SHADOW) || annotation.desc.equals(OVERWRITE)) {
					boolean shadow = annotation.desc.equals(SHADOW);
					String prefix = shadow ? string(annotation, "prefix", "shadow$") : "";
					String own = !prefix.isEmpty() && method.name.startsWith(prefix) ? method.name.substring(prefix.length()) : method.name;
					List<Selector> names = new ArrayList<>(List.of(new Selector(own, method.desc)));
					for (String alias : strings(annotation, "aliases")) names.add(new Selector(alias, method.desc));
					members.add(new MixinMember(false, names, isStatic, shadow ? "shadows method" : "overwrites", true));
				} else if (annotation.desc.equals(ACCESSOR)) {
					Type[] arguments = Type.getArgumentTypes(method.desc); Type returned = Type.getReturnType(method.desc);
					String fieldDesc = arguments.length == 0 && returned.getSort() != Type.VOID ? returned.getDescriptor()
							: arguments.length == 1 && returned.getSort() == Type.VOID ? arguments[0].getDescriptor() : null;
					List<String> names = named(annotation, method.name, target, "get|is|set");
					if (fieldDesc == null || names.isEmpty()) continue;
					members.add(new MixinMember(true, names.stream().map(n -> new Selector(n, fieldDesc)).toList(), isStatic, "accesses field", true));
				} else if (annotation.desc.equals(INVOKER)) {
					Type[] arguments = Type.getArgumentTypes(method.desc);
					java.util.regex.Matcher factory = java.util.regex.Pattern.compile("^(new|create)[A-Z].*").matcher(method.name);
					String explicit = string(annotation, "value", "");
					if (explicit.equals("<init>") || explicit.isEmpty() && factory.matches()) {
						// A factory invoker calls the target's constructor with the same arguments.
						if (!Type.getReturnType(method.desc).getDescriptor().equals("L" + target + ";")) continue;
						members.add(new MixinMember(false, List.of(new Selector("<init>", Type.getMethodDescriptor(Type.VOID_TYPE, arguments))), null, "invokes", true));
						continue;
					}
					List<String> names = named(annotation, method.name, target, "call|invoke");
					if (names.isEmpty()) continue;
					members.add(new MixinMember(false, names.stream().map(n -> new Selector(n, method.desc)).toList(), isStatic, "invokes", true));
				} else if (INJECTORS.contains(annotation.desc)) {
					List<String> raw = strings(annotation, "method");
					List<Selector> alternatives = new ArrayList<>();
					for (String text : raw) {
						Selector selector = selector(text, target);
						// A wildcard, pattern or dynamic selector names no single member; leave the injector unmodelled.
						if (selector == null || selector.name() == null) { alternatives.clear(); break; }
						alternatives.add(selector);
					}
					if (alternatives.isEmpty()) continue;
					int require = annotation.values == null ? -1 : value(annotation, "require") instanceof Integer n ? n : -1;
					members.add(new MixinMember(false, List.copyOf(alternatives), null, "injects into", (require < 0 ? defaultRequire : require) > 0));
				}
			}
		}
		return members;
	}

	/** An accessor/invoker's explicit name, or the name Mixin inflects from the method (both cases tried). */
	private static List<String> named(AnnotationNode annotation, String method, String target, String prefixes) {
		String explicit = string(annotation, "value", "");
		if (!explicit.isEmpty()) {
			Selector selector = selector(explicit, target);
			return selector == null || selector.name() == null ? List.of() : List.of(selector.name());
		}
		java.util.regex.Matcher matcher = java.util.regex.Pattern.compile("^(" + prefixes + ")(([A-Z])(.*?))(_\\$md.*)?$").matcher(method);
		if (!matcher.matches()) return List.of();
		String part = matcher.group(2);
		String inflected = part.equals(part.toUpperCase(Locale.ROOT)) ? part : matcher.group(3).toLowerCase(Locale.ROOT) + matcher.group(4);
		return inflected.equals(part) ? List.of(part) : List.of(inflected, part);
	}

	/**
	 * Mixin's member selector ({@code name}, {@code name(desc)ret}, {@code Lowner;name(desc)ret}, {@code name:desc},
	 * quantifier suffixes). Null for patterns, dynamic selectors and selectors naming another class; a null name
	 * for a wildcard.
	 */
	static Selector selector(String raw, String target) {
		String text = raw == null ? "" : raw.replaceAll("\\s", "");
		if (text.isEmpty() || text.startsWith("/") || text.startsWith("@") || text.contains("->")) return null;
		String owner = null;
		int dot = text.lastIndexOf('.'), semicolon = text.indexOf(';');
		if (dot > -1) { owner = text.substring(0, dot).replace('.', '/'); text = text.substring(dot + 1); }
		else if (semicolon > -1 && text.startsWith("L")) { owner = text.substring(1, semicolon); text = text.substring(semicolon + 1); }
		String desc = null;
		int paren = text.indexOf('('), colon = text.indexOf(':');
		if (paren > -1) {
			desc = text.substring(paren); text = text.substring(0, paren);
			int close = desc.indexOf(')'); if (close < 0 || close == desc.length() - 1) return null;
		} else if (colon > -1) { desc = text.substring(colon + 1); text = text.substring(0, colon); if (desc.isEmpty()) return null; }
		if (owner != null && target != null && !owner.equals(target)) return null;
		if (text.contains("/")) return null;
		text = text.replaceFirst("(\\*|\\+|\\{[0-9,]*\\})$", "");
		if (text.contains("*") || text.contains("{") || text.contains("+")) return null;
		return new Selector(text.isEmpty() ? null : text, desc);
	}

	private static List<AnnotationNode> annotations(List<AnnotationNode> visible, List<AnnotationNode> invisible) {
		List<AnnotationNode> all = new ArrayList<>();
		if (visible != null) all.addAll(visible);
		if (invisible != null) all.addAll(invisible);
		return all;
	}
	private static AnnotationNode find(List<AnnotationNode> annotations, String desc) {
		for (AnnotationNode annotation : annotations) if (annotation.desc.equals(desc)) return annotation;
		return null;
	}
	private static Object value(AnnotationNode annotation, String key) {
		if (annotation.values != null) for (int i = 0; i + 1 < annotation.values.size(); i += 2) if (key.equals(annotation.values.get(i))) return annotation.values.get(i + 1);
		return null;
	}
	private static String string(AnnotationNode annotation, String key, String fallback) {
		return value(annotation, key) instanceof String text ? text : fallback;
	}
	private static List<String> strings(AnnotationNode annotation, String key) {
		Object value = value(annotation, key);
		if (value instanceof String text) return List.of(text);
		List<String> all = new ArrayList<>();
		if (value instanceof List<?> list) for (Object item : list) if (item instanceof String text) all.add(text);
		return all;
	}

	/** Bounded same-jar closure, not a reflection/lambda or general virtual-dispatch analysis. */
	private static final class EntrypointCalls {
		private static final Set<String> PUBLIC_OBJECT_METHODS = Set.of(
				"toString()Ljava/lang/String;", "equals(Ljava/lang/Object;)Z", "hashCode()I",
				"getClass()Ljava/lang/Class;", "notify()V", "notifyAll()V",
				"wait()V", "wait(J)V", "wait(JI)V");
		private static final Set<String> PROTECTED_OBJECT_METHODS = Set.of(
				"clone()Ljava/lang/Object;", "finalize()V");
		private static final Set<String> OBJECT_METHODS = Set.of(
				"toString()Ljava/lang/String;", "equals(Ljava/lang/Object;)Z", "hashCode()I",
				"getClass()Ljava/lang/Class;", "clone()Ljava/lang/Object;", "notify()V", "notifyAll()V",
				"wait()V", "wait(J)V", "wait(JI)V", "finalize()V");
		private record ExternalCandidate(String owner, boolean interfaceOwner) { }
		private record MethodRef(String owner, String name, String desc) {
			String symbol() { return owner + "#" + name + desc; }
		}
		private record Visit(MethodRef method, boolean hard) { }
		private sealed interface LocalResolution {
			record Resolved(ClassNode symbolic, ClassNode declaring, MethodNode helper, Inventory declaringJar,
					boolean touchedTransformed, boolean externalOverridePossible) implements LocalResolution { }
			record External(String owner, boolean interfaceOwner, boolean touchedTransformed) implements LocalResolution { }
			record Unproved(String symbol, String reason) implements LocalResolution { }
			record ObjectMethod() implements LocalResolution { }
		}
		private final Path source;
		private final Inventory jar;
		private final List<UnifiedDependency> dependencies;
		private final Map<Path, Set<String>> symbolOwners;
		private final Map<Path, Inventory> inventories;
		private final Set<String> transformedTargets;
		private final ForeignBuilds.Consumer foreign;
		private final List<JointCandidateSelector.Rule> rules;
		private final boolean relevantToContest;
		private final Set<MethodRef> active = new HashSet<>();
		private final Map<Visit, Boolean> visited = new HashMap<>();
		private final Set<String> issues = new HashSet<>();
		private Inventory entryJar;
		private int nodes, instructions, omittedUncontested;
		private boolean reportSoft = true;

		EntrypointCalls(Path source, Inventory jar, List<UnifiedDependency> dependencies,
				Map<Path, Set<String>> symbolOwners, Map<Path, Inventory> inventories, Set<String> transformedTargets,
				ForeignBuilds.Consumer foreign, List<JointCandidateSelector.Rule> rules, boolean relevantToContest) {
			this.source = source; this.jar = jar; this.dependencies = dependencies; this.symbolOwners = symbolOwners;
			this.inventories = inventories; this.transformedTargets = transformedTargets; this.foreign = foreign;
			this.rules = rules; this.relevantToContest = relevantToContest; this.entryJar = jar;
		}

		int omittedUncontested() { return omittedUncontested; }

		private Inventory localJar(String owner) {
			if (jar.has(owner)) return jar;
			return entryJar != jar && entryJar.has(owner) ? entryJar : null;
		}

		void scan(Entry entry) {
			nodes = 0;
			reportSoft = entry.alwaysRuns();
			entryJar = jar;
			if (entry.unsupported() != null) {
				unproved(entry.owner(), "entrypoint uses " + entry.unsupported() + ", which this scan does not follow", entry.alwaysRuns());
				return;
			}
			ClassNode node = jar.node(entry.owner());
			if (node == null) {
				Inventory bundled = findBundledOwner(entry.owner());
				if (bundled != null) { entryJar = bundled; node = bundled.node(entry.owner()); }
			}
			List<MethodNode> methods = node == null ? List.of() : node.methods.stream().filter(m -> m.name.equals(entry.method())
					&& (entry.desc() == null ? (m.access & Opcodes.ACC_PUBLIC) != 0 : m.desc.equals(entry.desc()))).toList();
			if (methods.size() != 1) {
				unproved(entry.owner() + "#" + entry.method(), "entrypoint dispatch/body is not uniquely known", entry.alwaysRuns());
				return;
			}
			walk(node, methods.getFirst(), entry.alwaysRuns(), 0);
		}

		/** Under physicalOnly scans, an entrypoint class may reside in a bundled library candidate of the same mod. */
		private Inventory findBundledOwner(String owner) {
			Set<String> ownKeys = new HashSet<>();
			for (String raw : symbolOwners.getOrDefault(source, Set.of())) ownKeys.add(JointCandidateSelector.key(raw));
			if (ownKeys.isEmpty()) return null;
			List<Inventory> matches = new ArrayList<>();
			for (var candidate : inventories.entrySet()) {
				if (candidate.getKey().equals(source) || !candidate.getValue().has(owner)) continue;
				for (String raw : symbolOwners.getOrDefault(candidate.getKey(), Set.of())) {
					if (ownKeys.contains(JointCandidateSelector.key(raw))) { matches.add(candidate.getValue()); break; }
				}
			}
			return matches.size() == 1 ? matches.getFirst() : null;
		}

		/** False means later instructions cannot inherit a proved unconditional call/return path. */
		private boolean walk(ClassNode owner, MethodNode method, boolean hard, int depth) {
			MethodRef ref = new MethodRef(owner.name, method.name, method.desc);
			if (active.contains(ref)) { unproved(ref.symbol(), "recursive helper call", hard); return false; }
			Visit visit = new Visit(ref, hard);
			Boolean previous = visited.get(visit); if (previous != null) return previous;
			if (depth > HELPER_DEPTH_LIMIT || nodes >= HELPER_NODE_LIMIT || instructions >= HELPER_INSTRUCTION_LIMIT) {
				unproved(ref.symbol(), "helper closure limit (depth=" + depth + ", nodes=" + nodes + ", instructions=" + instructions + ")", hard);
				return false;
			}
			nodes++;
			if ((method.access & (Opcodes.ACC_ABSTRACT | Opcodes.ACC_NATIVE)) != 0 || method.instructions.size() == 0) {
				unproved(ref.symbol(), "helper has no inspectable executable body", hard); visited.put(visit, false); return false;
			}
			boolean straight = method.tryCatchBlocks.isEmpty();
			for (AbstractInsnNode instruction : method.instructions) {
				if (instruction instanceof JumpInsnNode || instruction instanceof TableSwitchInsnNode || instruction instanceof LookupSwitchInsnNode) straight = false;
			}
			// Branches/handlers weaken member requirements, but a fully scanned guard is not an
			// uncovered member contract. Only unresolved calls/bodies or bounds produce closure findings.
			if (transformedTargets.contains(owner.name)) {
				unproved(ref.symbol(), "local body may be changed by a declared Mixin", hard); straight = false;
			}
			boolean path = hard && straight, complete = straight;
			active.add(ref);
			try {
				for (AbstractInsnNode instruction : method.instructions) {
					if (++instructions > HELPER_INSTRUCTION_LIMIT) {
						unproved(ref.symbol(), "helper instruction limit", path); complete = false; break;
					}
					String target = null, name = null, descriptor = null; MemberUse use = null;
					if (instruction instanceof MethodInsnNode call) {
						target = call.owner; name = call.name; descriptor = call.desc;
						int callOpcode = call.getOpcode();
						use = new MemberUse(false, callOpcode, call.itf, owner.name);
						Inventory targetJar = localJar(target);
						if (targetJar != null) {
							LocalResolution resolution = resolveLocalMethod(targetJar, owner, call);
							if (resolution instanceof LocalResolution.ObjectMethod) continue;
							if (resolution instanceof LocalResolution.Unproved failed) {
								unproved(failed.symbol(), failed.reason(), path);
								path = false; complete = false; continue;
							}
							if (resolution instanceof LocalResolution.External ext) {
								if (ext.touchedTransformed()) {
									unproved(target + "#" + name + descriptor, "local hierarchy may be changed by a declared Mixin", path);
									path = false; complete = false;
								}
								if (ext.owner() != null) {
									MemberUse extUse = new MemberUse(false, callOpcode, ext.interfaceOwner(), owner.name, false, target);
									if (belongsToDependency(ext.owner(), dependencies, symbolOwners, inventories)) {
										addSymbolRule(source, "entry:" + ref.symbol() + ":" + ext.owner() + "#" + name + descriptor + ":" + callOpcode,
												ext.owner(), name, descriptor, extUse, path, "entrypoint-reachable " + ref.symbol() + " uses "
														+ org.objectweb.asm.util.Printer.OPCODES[callOpcode] + " " + ext.owner() + "#" + name + descriptor,
												inventories, transformedTargets, rules);
									} else {
										foreign.note(ext.owner(), path, "its entrypoint-reachable " + ref.symbol().replace('/', '.') + " uses");
									}
								}
								continue;
							}
							var resolved = (LocalResolution.Resolved) resolution;
							MethodNode helper = resolved.helper();
							ClassNode declaring = resolved.declaring();
							boolean staticCall = callOpcode == Opcodes.INVOKESTATIC;
							boolean specialCall = callOpcode == Opcodes.INVOKESPECIAL;
							boolean unique = staticCall == ((helper.access & Opcodes.ACC_STATIC) != 0)
									&& (helper.access & Opcodes.ACC_ABSTRACT) == 0
									&& !resolved.touchedTransformed()
									&& !resolved.externalOverridePossible()
									&& Inventory.accessible(helper.access, declaring.name, owner.name, target, name.equals("<init>"),
											use, resolved.declaringJar(), jar, inventories)
									&& (staticCall || specialCall
											|| (helper.access & (Opcodes.ACC_PRIVATE | Opcodes.ACC_FINAL)) != 0
											|| (resolved.symbolic().access & Opcodes.ACC_FINAL) != 0);
							if (resolved.touchedTransformed()) {
								unproved(target + "#" + name + descriptor, "local hierarchy may be changed by a declared Mixin", path);
							} else if (!unique) {
								unproved(declaring.name + "#" + name + descriptor, "local helper dispatch may select another body", path);
							}
							boolean followed = walk(declaring, helper, path && unique, depth + 1);
							if (!unique || !followed) { path = false; complete = false; }
							continue;
						}
					}
					if (instruction instanceof FieldInsnNode call) {
						target = call.owner; name = call.name; descriptor = call.desc;
						use = new MemberUse(true, call.getOpcode(), false, owner.name);
					}
					if (target != null && localJar(target) == null && belongsToDependency(target, dependencies, symbolOwners, inventories)) {
						addSymbolRule(source, "entry:" + ref.symbol() + ":" + target + "#" + name + descriptor + ":" + instruction.getOpcode(),
								target, name, descriptor, use, path, "entrypoint-reachable " + ref.symbol() + " uses "
										+ org.objectweb.asm.util.Printer.OPCODES[instruction.getOpcode()] + " " + target + "#" + name + descriptor,
								inventories, transformedTargets, rules);
					} else if (target != null && localJar(target) == null) {
						foreign.note(target, path, "its entrypoint-reachable " + ref.symbol().replace('/', '.') + " uses");
					}
					// Do not promote unreachable instructions after an unconditional return/throw into contracts.
					int opcode = instruction.getOpcode();
					if (opcode == Opcodes.ATHROW || opcode >= Opcodes.IRETURN && opcode <= Opcodes.RETURN) {
						if (straight) { if (opcode == Opcodes.ATHROW) complete = false; break; }
					}
				}
			} finally { active.remove(ref); }
			visited.put(visit, complete);
			return complete;
		}

		/** Resolves a call whose symbolic owner is in this jar per JVMS 5.4.3.3 / 5.4.3.4. */
		private LocalResolution resolveLocalMethod(Inventory targetJar, ClassNode caller, MethodInsnNode call) {
			String symbol = call.owner + "#" + call.name + call.desc;
			ClassNode symbolic = targetJar.node(call.owner);
			if (symbolic == null) return new LocalResolution.Unproved(symbol, "local helper class could not be read");
			if (call.itf != ((symbolic.access & Opcodes.ACC_INTERFACE) != 0)) {
				return new LocalResolution.Unproved(symbol, "local helper class/interface kind mismatch");
			}
			int opcode = call.getOpcode();
			if (call.name.equals("<init>")) {
				MethodNode match = findDeclared(symbolic, call.name, call.desc);
				return match != null ? new LocalResolution.Resolved(symbolic, symbolic, match, targetJar, false, false)
						: new LocalResolution.Unproved(symbol, "local helper is declared nowhere in its owner's in-jar hierarchy");
			}
			if (opcode == Opcodes.INVOKESTATIC) {
				if (call.itf) {
					MethodNode match = findDeclared(symbolic, call.name, call.desc);
					return match != null ? new LocalResolution.Resolved(symbolic, symbolic, match, targetJar, false, false)
							: new LocalResolution.Unproved(symbol, "local helper is declared nowhere in its owner's in-jar hierarchy");
				}
				return walkSuperclasses(symbolic, symbolic, targetJar, call.name, call.desc, symbol, null);
			}
			// JVMS 6.5 invokespecial with ACC_SUPER: a call naming a proper superclass selects from caller's direct superclass.
			ClassNode start = symbolic;
			Inventory startJar = targetJar;
			boolean touchedTransformed = false;
			if (opcode == Opcodes.INVOKESPECIAL && !call.itf && (caller.access & Opcodes.ACC_SUPER) != 0
					&& !call.owner.equals(caller.name) && caller.superName != null
					&& Inventory.isSubclass(caller.name, call.owner, targetJar, jar, inventories)) {
				Inventory supJar = localJar(caller.superName);
				if (supJar == null) {
					if (OBJECT_METHODS.contains(call.name + call.desc)) return new LocalResolution.ObjectMethod();
					return new LocalResolution.External(caller.superName, false, transformedTargets.contains(caller.name));
				}
				ClassNode supNode = supJar.node(caller.superName);
				if (supNode == null) return new LocalResolution.Unproved(symbol, "local helper class could not be read");
				start = supNode; startJar = supJar;
			}
			List<String> interfaceRoots = new ArrayList<>();
			if (!call.itf) {
				return walkSuperclasses(symbolic, start, startJar, call.name, call.desc, symbol, interfaceRoots);
			}
			MethodNode direct = findDeclared(symbolic, call.name, call.desc);
			if (direct != null) return new LocalResolution.Resolved(symbolic, symbolic, direct, targetJar, false, false);
			if (PUBLIC_OBJECT_METHODS.contains(call.name + call.desc)) return new LocalResolution.ObjectMethod();
			touchedTransformed = transformedTargets.contains(symbolic.name);
			if (symbolic.interfaces != null) interfaceRoots.addAll(symbolic.interfaces);
			return resolveSuperinterfaces(symbolic, interfaceRoots, null, call.name, call.desc, symbol, touchedTransformed);
		}

		/**
		 * Walks the in-jar superclass chain for a matching method. When {@code interfaceRoots} is non-null (virtual /
		 * special calls), reaching {@code java/lang/Object} or an external superclass checks {@code java/lang/Object}
		 * methods and then falls through to {@link #resolveSuperinterfaces} so local superinterface declarations are
		 * honoured before blaming an external superclass.
		 */
		private LocalResolution walkSuperclasses(ClassNode symbolic, ClassNode start, Inventory startJar,
				String name, String desc, String symbol, List<String> interfaceRoots) {
			ClassNode cur = start;
			Inventory curJar = startJar;
			boolean touchedTransformed = false;
			Set<String> seen = new HashSet<>();
			while (cur != null && seen.add(cur.name)) {
				if (interfaceRoots != null && cur.interfaces != null) interfaceRoots.addAll(cur.interfaces);
				MethodNode match = findDeclared(cur, name, desc);
				if (match != null) return new LocalResolution.Resolved(symbolic, cur, match, curJar, touchedTransformed, false);
				if (transformedTargets.contains(cur.name)) touchedTransformed = true;
				String sup = cur.superName;
				if (sup == null || sup.equals("java/lang/Object")) {
					if (interfaceRoots != null && OBJECT_METHODS.contains(name + desc)) return new LocalResolution.ObjectMethod();
					return interfaceRoots != null
							? resolveSuperinterfaces(symbolic, interfaceRoots, null, name, desc, symbol, touchedTransformed)
							: new LocalResolution.Unproved(symbol, "local helper is declared nowhere in its owner's in-jar hierarchy");
				}
				Inventory supJar = localJar(sup);
				if (supJar == null) {
					if (interfaceRoots == null) return new LocalResolution.External(sup, false, touchedTransformed);
					if (OBJECT_METHODS.contains(name + desc)) return new LocalResolution.ObjectMethod();
					return resolveSuperinterfaces(symbolic, interfaceRoots, sup, name, desc, symbol, touchedTransformed);
				}
				curJar = supJar;
				cur = supJar.node(sup);
				if (cur == null) return new LocalResolution.Unproved(symbol, "local helper class could not be read");
			}
			return new LocalResolution.Unproved(symbol, "local helper is declared nowhere in its owner's in-jar hierarchy");
		}

		private LocalResolution resolveSuperinterfaces(ClassNode symbolic, List<String> roots, String externalSuper,
				String name, String desc, String symbol, boolean touchedTransformed) {
			Map<String, ClassNode> ifaceNodes = new LinkedHashMap<>();
			Map<String, Inventory> ifaceJars = new HashMap<>();
			Map<String, List<String>> supers = new HashMap<>();
			Map<String, MethodNode> declared = new LinkedHashMap<>();
			List<String> external = new ArrayList<>();
			Set<String> seen = new HashSet<>();
			Deque<String> queue = new ArrayDeque<>(roots);
			while (!queue.isEmpty()) {
				String iface = queue.removeFirst();
				if (!seen.add(iface)) continue;
				Inventory iJar = localJar(iface);
				if (iJar == null) { external.add(iface); continue; }
				ClassNode iNode = iJar.node(iface);
				if (iNode == null) return new LocalResolution.Unproved(symbol, "local helper class could not be read");
				ifaceNodes.put(iface, iNode);
				ifaceJars.put(iface, iJar);
				if (transformedTargets.contains(iface)) touchedTransformed = true;
				MethodNode match = findDeclared(iNode, name, desc);
				// Static and private interface methods are never inherited.
				if (match != null && (match.access & (Opcodes.ACC_STATIC | Opcodes.ACC_PRIVATE)) == 0) declared.put(iface, match);
				List<String> parents = iNode.interfaces == null ? List.of() : iNode.interfaces;
				supers.put(iface, parents);
				queue.addAll(parents);
			}
			List<String> maxAll = new ArrayList<>();
			List<String> maxConcrete = new ArrayList<>();
			for (String candidate : declared.keySet()) {
				boolean shadowed = false;
				for (String other : declared.keySet()) {
					if (!other.equals(candidate) && isSubinterface(other, candidate, supers)) { shadowed = true; break; }
				}
				if (shadowed) continue;
				maxAll.add(candidate);
				if ((declared.get(candidate).access & Opcodes.ACC_ABSTRACT) == 0) maxConcrete.add(candidate);
			}
			boolean hasExternal = externalSuper != null || !external.isEmpty();
			if (maxConcrete.size() > 1) {
				return new LocalResolution.Unproved(symbol, "local helper resolution is ambiguous across superinterfaces");
			}
			if (maxConcrete.size() == 1) {
				String winner = maxConcrete.getFirst();
				return new LocalResolution.Resolved(symbolic, ifaceNodes.get(winner), declared.get(winner),
						ifaceJars.get(winner), touchedTransformed, hasExternal);
			}
			if (!maxAll.isEmpty()) {
				String first = maxAll.getFirst();
				return new LocalResolution.Resolved(symbolic, ifaceNodes.get(first), declared.get(first),
						ifaceJars.get(first), touchedTransformed, hasExternal);
			}
			if (PUBLIC_OBJECT_METHODS.contains(name + desc)) return new LocalResolution.ObjectMethod();
			if (!hasExternal) {
				return new LocalResolution.Unproved(symbol, "local helper is declared nowhere in its owner's in-jar hierarchy");
			}
			if (externalSuper != null && external.isEmpty()) {
				return new LocalResolution.External(externalSuper, false, touchedTransformed);
			}
			if (externalSuper == null && external.size() == 1) {
				return new LocalResolution.External(external.getFirst(), true, touchedTransformed);
			}
			// Multiple external supertypes: attribute to a dependency supertype only when it is the sole
			// external supertype known to carry the member in some installed build, avoiding false Match.NO on unrelated ones.
			List<ExternalCandidate> candidates = new ArrayList<>();
			if (externalSuper != null) candidates.add(new ExternalCandidate(externalSuper, false));
			for (String ext : external) candidates.add(new ExternalCandidate(ext, true));
			List<ExternalCandidate> depMatches = new ArrayList<>();
			for (ExternalCandidate cand : candidates) {
				if (!belongsToDependency(cand.owner(), dependencies, symbolOwners, inventories)) continue;
				MemberUse probe = new MemberUse(false, cand.interfaceOwner() ? Opcodes.INVOKEINTERFACE : Opcodes.INVOKEVIRTUAL,
						cand.interfaceOwner(), symbolic.name, true);
				boolean anyHas = false;
				for (Inventory inv : inventories.values()) {
					if (inv.has(cand.owner()) && inv.member(cand.owner(), name, desc, probe, Set.of(), jar, inventories) == Match.YES) {
						anyHas = true; break;
					}
				}
				if (anyHas) depMatches.add(cand);
			}
			if (depMatches.size() == 1) {
				return new LocalResolution.External(depMatches.getFirst().owner(), depMatches.getFirst().interfaceOwner(), touchedTransformed);
			}
			if (depMatches.isEmpty() && externalSuper != null && !belongsToDependency(externalSuper, dependencies, symbolOwners, inventories)) {
				return new LocalResolution.External(externalSuper, false, touchedTransformed);
			}
			return new LocalResolution.External(null, externalSuper == null, touchedTransformed);
		}

		private static boolean isSubinterface(String sub, String ancestor, Map<String, List<String>> supers) {
			Set<String> seen = new HashSet<>();
			Deque<String> queue = new ArrayDeque<>(supers.getOrDefault(sub, List.of()));
			while (!queue.isEmpty()) {
				String cur = queue.removeFirst();
				if (cur.equals(ancestor)) return true;
				if (seen.add(cur)) queue.addAll(supers.getOrDefault(cur, List.of()));
			}
			return false;
		}

		private static MethodNode findDeclared(ClassNode node, String name, String desc) {
			MethodNode found = null;
			for (MethodNode m : node.methods) {
				if (!m.name.equals(name) || !m.desc.equals(desc)) continue;
				if (found != null) return null;
				found = m;
			}
			return found;
		}

		private void unproved(String symbol, String reason, boolean requiredPath) {
			// A listener that may never run: what the scan could not follow in it says nothing about the mod.
			if (!requiredPath && !reportSoft) return;
			// Relevance gate: a mod with no contested candidate or dependency cannot steer any choice.
			if (!relevantToContest) { omittedUncontested++; return; }
			String id = "entry-closure:" + symbol + ":" + reason + ":" + requiredPath;
			if (issues.add(id)) rules.add(new JointCandidateSelector.Rule(id, source, Set.of(), Set.of(source), requiredPath,
					"Entrypoint member closure remains unproved: " + symbol + ": " + reason));
		}
	}

	private static boolean belongsToDependency(String owner, List<UnifiedDependency> dependencies,
			Map<Path, Set<String>> symbolOwners, Map<Path, Inventory> inventories) {
		for (var claim : symbolOwners.entrySet()) {
			Inventory inventory = inventories.get(claim.getKey());
			if (inventory == null || !inventory.has(owner)) continue;
			for (String id : claim.getValue()) if (dependencies.stream().anyMatch(d -> JointCandidateSelector.key(d.getModId()).equals(JointCandidateSelector.key(id)))) return true;
		}
		return false;
	}

	/**
	 * The second way a reference belongs to a dependency, for a class that is in NO installed jar: it lies in the
	 * dependency's own packages, and every installed build of that dependency is another ecosystem's than the
	 * consumer's. {@link #belongsToDependency} needs the class to exist somewhere, so these references used to belong
	 * to nobody and no rule or finding said why the consumer's mixin went inert. See {@link MissingBuild}.
	 *
	 * <p>Narrow on purpose, because a class no jar has is ordinarily a compat mixin for a mod that is simply not
	 * installed. The class must not be in any candidate, nor on the launch classpath; it must lie under the common
	 * package root of the dependency's own (top-level) classes, of at least {@link #MIN_ROOT_SEGMENTS} segments; and no
	 * installed build of the dependency may be the consumer's ecosystem, which leaves version drift between builds of
	 * one ecosystem to the contracts above.
	 */
	private static final class ForeignBuilds {
		private final Map<Path, Metadata> metadata;
		private final Map<Path, Inventory> inventories;
		private final Map<Path, Ecosystem> ecosystems;
		private final Map<String, Optional<String>> roots = new HashMap<>();
		private final Map<String, Boolean> absent = new HashMap<>();

		ForeignBuilds(Map<Path, Metadata> metadata, Map<Path, Inventory> inventories, Map<Path, Ecosystem> ecosystems) {
			this.metadata = metadata; this.inventories = inventories; this.ecosystems = ecosystems;
		}

		/** The checks for one consumer: its ecosystem and the dependency keys it requires that it does not provide itself. */
		Consumer of(Path source, Ecosystem ecosystem, List<String> required, List<JointCandidateSelector.Rule> rules) {
			Map<String, String> foreignRoots = new LinkedHashMap<>();
			if (ecosystem != null) for (String key : required) {
				Set<Ecosystem> builds = new HashSet<>();
				for (var candidate : metadata.entrySet()) if (candidate.getValue().provides().containsKey(key)) builds.add(ecosystems.get(candidate.getKey()));
				if (builds.isEmpty() || builds.contains(null) || builds.contains(ecosystem)) continue;
				String root = root(key);
				if (root != null) foreignRoots.put(key, root);
			}
			return new Consumer(source, ecosystem, foreignRoots, rules);
		}

		/** {@code key}'s own package root with a trailing '/', or null when its classes share fewer segments. */
		private String root(String key) {
			return roots.computeIfAbsent(key, ignored -> {
				List<String> common = null;
				for (var candidate : metadata.entrySet()) {
					if (!candidate.getValue().provides().containsKey(key)) continue;
					Inventory inventory = inventories.get(candidate.getKey());
					if (inventory == null) continue;
					for (String owner : inventory.ownClasses()) {
						List<String> segments = List.of(owner.substring(0, owner.lastIndexOf('/')).split("/"));
						if (common == null) { common = segments; continue; }
						int shared = 0;
						while (shared < common.size() && shared < segments.size() && common.get(shared).equals(segments.get(shared))) shared++;
						common = common.subList(0, shared);
					}
				}
				return common == null || common.size() < MIN_ROOT_SEGMENTS ? Optional.empty() : Optional.of(String.join("/", common) + "/");
			}).orElse(null);
		}

		/** No candidate ships {@code owner} and the launch classpath does not serve it either. */
		private boolean absent(String owner) {
			return absent.computeIfAbsent(owner, ignored -> {
				for (Inventory inventory : inventories.values()) if (inventory.has(owner)) return false;
				return ClassLoader.getSystemResource(owner + ".class") == null;
			});
		}

		final class Consumer {
			private final Path source;
			private final Ecosystem ecosystem;
			private final Map<String, String> foreignRoots;
			private final List<JointCandidateSelector.Rule> rules;
			/** Rule index per missing class, so one class is one rule however often it is used. */
			private final Map<String, Integer> noted = new HashMap<>();

			private Consumer(Path source, Ecosystem ecosystem, Map<String, String> foreignRoots, List<JointCandidateSelector.Rule> rules) {
				this.source = source; this.ecosystem = ecosystem; this.foreignRoots = foreignRoots; this.rules = rules;
			}

			/** Records {@code owner} when it is a class of a foreign-only dependency's missing build; {@code how} is the use. */
			void note(String owner, boolean required, String how) {
				if (foreignRoots.isEmpty() || owner == null || owner.startsWith("[")) return;
				String dependency = null;
				for (var root : foreignRoots.entrySet()) if (owner.startsWith(root.getValue())) { dependency = root.getKey(); break; }
				if (dependency == null || !absent(owner)) return;
				Integer previous = noted.get(owner);
				if (previous != null && (!required || MissingBuild.of(rules.get(previous)).required())) return;
				Set<Ecosystem> installed = new java.util.TreeSet<>();
				for (var candidate : metadata.entrySet()) if (candidate.getValue().provides().containsKey(dependency)) installed.add(ecosystems.get(candidate.getKey()));
				var rule = new JointCandidateSelector.Rule(new MissingBuild(dependency, owner, required).ruleId(), source, Set.of(), Set.of(), false,
						how + " " + owner.replace('/', '.') + ", a class of " + dependency + "'s own packages that only its " + ecosystem
								+ " build can have; every installed build of " + dependency + " is " + installed
								+ (required ? " (unconditional required contract)" : " (activation not proved)"));
				if (previous == null) { noted.put(owner, rules.size()); rules.add(rule); } else rules.set(previous, rule);
			}
		}
	}

	private static void addSymbolRule(Path source, String id, String owner, String name, String descriptor, MemberUse use,
			boolean hard, String detail, Map<Path, Inventory> inventories, Set<String> transformedTargets, List<JointCandidateSelector.Rule> rules) {
		Inventory callerInventory = inventories.get(source);
		addRule(source, id, owner, candidate -> name == null ? Match.YES : candidate.member(owner, name, descriptor, use, transformedTargets, callerInventory, inventories),
				hard, detail, inventories, rules);
	}

	/** Every candidate that ships {@code owner} is asked by {@code probe}; the others cannot provide it. */
	private static void addRule(Path source, String id, String owner, java.util.function.Function<Inventory, Match> probe,
			boolean hard, String detail, Map<Path, Inventory> inventories, List<JointCandidateSelector.Rule> rules) {
		Set<Path> providers = new LinkedHashSet<>(), uncertain = new LinkedHashSet<>();
		for (var candidate : inventories.entrySet()) {
			if (!candidate.getValue().has(owner)) continue;
			Match match = probe.apply(candidate.getValue());
			if (match == Match.YES) providers.add(candidate.getKey());
			else if (match == Match.UNKNOWN) uncertain.add(candidate.getKey());
		}
		// A class served by the system libraries is available independently of which duplicate jar won.
		try (InputStream external = ClassLoader.getSystemResourceAsStream(owner + ".class")) {
			if (external != null) { uncertain.add(source); hard = false; }
		} catch (IOException ignored) {
			Caught.expected(ignored);
		}
		rules.add(new JointCandidateSelector.Rule(id, source, providers, uncertain, hard,
				detail + (hard ? " (unconditional required contract)" : " (activation or member resolution not proved)")));
	}

	private static JointCandidateSelector.Rule unknown(Path source, String id, String detail) {
		return new JointCandidateSelector.Rule(id, source, Set.of(), Set.of(), false, detail);
	}

	private static Declared declaredMixins(Metadata metadata, Inventory jar, EnvType side) {
		Set<String> targets = new HashSet<>();
		Map<String, Map<String, Set<String>>> added = new HashMap<>();
		for (String configName : metadata.mixins()) {
			try {
				byte[] bytes = jar.read(configName); if (bytes == null) continue;
				var config = net.forbric.kernel.mixin.MixinConfigJson.parse(bytes);
				String pkg = config.get("package"); if (pkg == null) continue;
				for (String section : List.of("mixins", side == EnvType.SERVER ? "server" : "client")) {
					Object raw = config.get(section); if (!(raw instanceof List<?> mixins)) continue;
					for (Object entry : mixins) {
						if (!(entry instanceof String name)) continue;
						ClassNode node = jar.node((pkg + "." + name).replace('.', '/')); if (node == null) continue;
						boolean disabled = false;
						Set<String> declared = new HashSet<>();
						for (AnnotationNode annotation : annotations(node.visibleAnnotations, node.invisibleAnnotations)) {
							if (annotation.values == null) continue;
							for (int i = 0; i < annotation.values.size(); i += 2) {
								Object value = annotation.values.get(i + 1);
								if (annotation.desc.equals("Lnet/fabricmc/api/Environment;") && side != null
										&& value instanceof String[] environment && environment.length == 2
										&& (environment[1].equals("CLIENT") || environment[1].equals("SERVER"))
										&& !environment[1].equals(side.name())) disabled = true;
								if (!annotation.desc.equals("Lorg/spongepowered/asm/mixin/Mixin;")) continue;
								Object key = annotation.values.get(i);
								if (!("value".equals(key) || "targets".equals(key)) || !(value instanceof List<?> list)) continue;
								for (Object target : list) declared.add(target instanceof Type type ? type.getInternalName() : String.valueOf(target).replace('.', '/'));
							}
						}
						if (disabled) continue;
						targets.addAll(declared);
						// What this Mixin merges into each target under its own name. Injector handlers are renamed
						// on merge, and shadows/overwrites add nothing.
						Set<String> members = new HashSet<>();
						for (FieldNode field : node.fields) {
							if (find(annotations(field.visibleAnnotations, field.invisibleAnnotations), SHADOW) != null) continue;
							members.add("f:" + field.name); members.add("f:" + field.name + ":" + field.desc);
						}
						for (MethodNode method : node.methods) {
							if (method.name.startsWith("<") || annotations(method.visibleAnnotations, method.invisibleAnnotations).stream()
									.anyMatch(a -> a.desc.equals(SHADOW) || a.desc.equals(OVERWRITE) || INJECTORS.contains(a.desc))) continue;
							members.add("m:" + method.name); members.add("m:" + method.name + method.desc);
						}
						for (String target : declared) for (String member : members)
							added.computeIfAbsent(target, k -> new HashMap<>()).computeIfAbsent(member, k -> new HashSet<>()).add(node.name);
					}
				}
			} catch (IOException | RuntimeException ignored) {
				// scanMixins keeps the unreadable declaration as its own uncertainty finding.
				Caught.warn(ignored, "[Forbric/Arbitration] could not read mixin config %s in %s for the members it adds",
						configName, jar.jar.getFileName());
			}
		}
		return new Declared(targets, added);
	}

	/** Resource inventory including bundled jars. Reads requested classes lazily and caps archive nesting. */
	private static final class Inventory {
		private final Path jar;
		private final Map<String, List<String>> resources = new LinkedHashMap<>();
		private final Map<String, ClassNode> nodes = new HashMap<>();
		Inventory(Path jar, boolean physicalOnly) throws IOException {
			this.jar = jar;
			try (JarFile zip = new JarFile(jar.toFile())) {
				for (ZipEntry entry : zip.stream().toList()) {
					resources.put(entry.getName(), List.of(entry.getName()));
					if (!physicalOnly && entry.getName().endsWith(".jar")) try (InputStream in = zip.getInputStream(entry)) { indexNested(in, List.of(entry.getName()), 1); }
				}
			}
		}
		private void indexNested(InputStream bytes, List<String> parents, int depth) throws IOException {
			if (depth > 4) throw new IOException("nested archive limit");
			try (ZipInputStream zip = new ZipInputStream(bytes)) {
				for (ZipEntry entry; (entry = zip.getNextEntry()) != null;) {
					List<String> path = new ArrayList<>(parents); path.add(entry.getName());
					resources.putIfAbsent(entry.getName(), List.copyOf(path));
					if (entry.getName().endsWith(".jar")) indexNested(new ByteArrayInputStream(bounded(zip)), path, depth + 1);
				}
			}
		}
		boolean has(String owner) { return resources.containsKey(owner + ".class"); }
		/** This jar's own packaged classes (internal names): top level, outside META-INF, not module or package info. */
		List<String> ownClasses() {
			List<String> own = new ArrayList<>();
			for (var resource : resources.entrySet()) {
				String name = resource.getKey();
				if (resource.getValue().size() != 1 || !name.endsWith(".class") || name.startsWith("META-INF/") || name.indexOf('/') < 0
						|| name.endsWith("/module-info.class") || name.endsWith("/package-info.class")) continue;
				own.add(name.substring(0, name.length() - ".class".length()));
			}
			return own;
		}
		/** This jar's own classes whose bytes contain {@code needle}, a cheap filter before parsing. */
		List<ClassNode> classesMentioning(String needle) throws IOException {
			byte[] wanted = needle.getBytes(java.nio.charset.StandardCharsets.UTF_8);
			List<ClassNode> found = new ArrayList<>();
			try (JarFile zip = new JarFile(jar.toFile())) {
				for (ZipEntry entry : zip.stream().toList()) {
					String name = entry.getName();
					if (!name.endsWith(".class") || name.startsWith("META-INF/")) continue;
					byte[] bytes;
					try (InputStream in = zip.getInputStream(entry)) { bytes = bounded(in); }
					if (!contains(bytes, wanted)) continue;
					String owner = name.substring(0, name.length() - ".class".length());
					ClassNode node = nodes.get(owner);
					if (node == null) {
						try { node = new ClassNode(); new ClassReader(bytes).accept(node, ClassReader.SKIP_DEBUG | ClassReader.SKIP_FRAMES); }
						catch (RuntimeException malformed) {
							Caught.warn(malformed, "[Forbric/Arbitration] could not parse class %s in %s; it is skipped",
									owner, jar.getFileName());
							node = null;
						}
						nodes.put(owner, node);
					}
					if (node != null) found.add(node);
				}
			}
			return found;
		}
		private static boolean contains(byte[] haystack, byte[] needle) {
			outer:
			for (int i = 0; i <= haystack.length - needle.length; i++) {
				for (int j = 0; j < needle.length; j++) if (haystack[i + j] != needle[j]) continue outer;
				return true;
			}
			return false;
		}
		byte[] read(String resource) throws IOException {
			List<String> path = resources.get(resource); if (path == null) return null;
			try (JarFile zip = new JarFile(jar.toFile()); InputStream in = zip.getInputStream(zip.getEntry(path.getFirst()))) {
				byte[] bytes = bounded(in);
				for (String name : path.subList(1, path.size())) {
					boolean found = false;
					try (ZipInputStream nested = new ZipInputStream(new ByteArrayInputStream(bytes))) {
						for (ZipEntry entry; (entry = nested.getNextEntry()) != null;) if (entry.getName().equals(name)) { bytes = bounded(nested); found = true; break; }
					}
					if (!found) return null;
				}
				return bytes;
			}
		}
		ClassNode node(String owner) {
			if (nodes.containsKey(owner)) return nodes.get(owner);
			ClassNode node = null;
			try {
				byte[] bytes = read(owner + ".class");
				if (bytes != null) {
					ClassNode parsed = new ClassNode();
					new ClassReader(bytes).accept(parsed, ClassReader.SKIP_DEBUG | ClassReader.SKIP_FRAMES);
					node = parsed;
				}
			} catch (IOException | RuntimeException malformed) {
				Caught.warn(malformed, "[Forbric/Arbitration] could not read class %s in %s; its members count as unknown",
						owner, jar.getFileName());
			}
			nodes.put(owner, node); return node;
		}
		Match member(String owner, String name, String descriptor, MemberUse use, Set<String> transformedTargets,
				Inventory callerInventory, Map<Path, Inventory> inventories) {
			ClassNode lookupOwner = node(owner); if (lookupOwner == null) return Match.UNKNOWN;
			if (!use.field() && ((lookupOwner.access & Opcodes.ACC_INTERFACE) != 0) != use.interfaceOwner()) {
				return transformedTargets.contains(owner) ? Match.UNKNOWN : Match.NO;
			}
			String symbolicOwner = use.symbolicOwner() != null ? use.symbolicOwner() : owner;
			Match resolved = memberInHierarchy(symbolicOwner, owner, name, descriptor, use, transformedTargets, new HashSet<>(), callerInventory, inventories);
			if (resolved == Match.YES && !use.merged() && !accessibleClass(lookupOwner.access, owner, use.caller(), this, callerInventory, inventories)) return Match.UNKNOWN;
			return resolved;
		}
		/**
		 * Mixin looks the member up in the target class itself, after the Mixins applied before it. A member only
		 * another Mixin adds is therefore unproved rather than missing.
		 */
		Match mixinMember(String owner, MixinMember member, Map<String, Set<String>> added, String self) {
			ClassNode node = node(owner); if (node == null) return Match.UNKNOWN;
			for (Selector selector : member.alternatives()) {
				if (member.field()) {
					for (FieldNode field : node.fields) if (field.name.equals(selector.name()) && (selector.desc() == null || field.desc.equals(selector.desc()))
							&& (member.isStatic() == null || ((field.access & Opcodes.ACC_STATIC) != 0) == member.isStatic())) return Match.YES;
				} else {
					for (MethodNode method : node.methods) if (method.name.equals(selector.name()) && (selector.desc() == null || method.desc.equals(selector.desc()))
							&& (member.isStatic() == null || ((method.access & Opcodes.ACC_STATIC) != 0) == member.isStatic())) return Match.YES;
				}
			}
			for (Selector selector : member.alternatives()) {
				String key = (member.field() ? "f:" : "m:") + selector.name() + (selector.desc() == null ? "" : (member.field() ? ":" : "") + selector.desc());
				Set<String> by = added.get(key);
				if (by != null && by.stream().anyMatch(mixin -> !mixin.equals(self))) return Match.UNKNOWN;
			}
			return Match.NO;
		}
		private Match memberInHierarchy(String symbolicOwner, String owner, String name, String descriptor, MemberUse use,
				Set<String> transformedTargets, Set<String> visited, Inventory callerInventory, Map<Path, Inventory> inventories) {
			if (!has(owner)) {
				if (visited.contains(owner)) return Match.UNKNOWN;
				return memberInOtherInventories(symbolicOwner, owner, name, descriptor, use, transformedTargets, visited, callerInventory, inventories);
			}
			if (!visited.add(owner)) return Match.UNKNOWN;
			ClassNode node = node(owner);
			if (node == null) return Match.UNKNOWN;
			Integer access = use.field() ? node.fields.stream().filter(f -> f.name.equals(name) && f.desc.equals(descriptor)).map(f -> f.access).findFirst().orElse(null)
					: node.methods.stream().filter(m -> m.name.equals(name) && m.desc.equals(descriptor)).map(m -> m.access).findFirst().orElse(null);
			if (access != null) {
				if (((access & Opcodes.ACC_STATIC) != 0) != use.staticUse()) return transformedTargets.contains(owner) ? Match.UNKNOWN : Match.NO;
				// Access wideners/transformers can legitimately change these flags before linkage. An inaccessible
				// pre-transform member is unproved, never a reason to reject a candidate as necessarily broken.
				if (!use.merged() && !accessible(access, owner, use.caller(), symbolicOwner, name.equals("<init>"), use, this, callerInventory, inventories)
						|| (use.writesField() && (access & Opcodes.ACC_FINAL) != 0)) return Match.UNKNOWN;
				return Match.YES;
			}
			if (name.equals("<init>")) return transformedTargets.contains(owner) ? Match.UNKNOWN : Match.NO;
			boolean unknown = transformedTargets.contains(owner);
			// Static interface methods are not inherited. Fields and virtual/default methods use the
			// superinterface search, but an INVOKESTATIC cannot borrow an interface's static helper.
			List<String> ancestors = new ArrayList<>(!use.field() && use.staticUse() ? List.of() : node.interfaces);
			if (node.superName != null && !node.superName.equals("java/lang/Object")) ancestors.add(node.superName);
			for (String parent : ancestors) {
				Match inherited = memberInHierarchy(symbolicOwner, parent, name, descriptor, use, transformedTargets, visited, callerInventory, inventories);
				if (inherited == Match.YES) return Match.YES;
				unknown |= inherited == Match.UNKNOWN;
			}
			if (!use.field() && !use.staticUse()) {
				if (EntrypointCalls.PUBLIC_OBJECT_METHODS.contains(name + descriptor)) return Match.YES;
				if ((node.access & Opcodes.ACC_INTERFACE) == 0 && "java/lang/Object".equals(node.superName)
						&& EntrypointCalls.PROTECTED_OBJECT_METHODS.contains(name + descriptor)) {
					if (use.merged() || accessible(Opcodes.ACC_PROTECTED, "java/lang/Object", use.caller(), symbolicOwner,
							false, use, this, callerInventory, inventories)) return Match.YES;
					return Match.UNKNOWN;
				}
			}
			return unknown ? Match.UNKNOWN : Match.NO;
		}
		/**
		 * When an ancestor lives in another candidate jar, ask every inventory that ships it. Returns YES only when
		 * every such candidate proves YES, otherwise UNKNOWN — never NO, so cross-jar lookup cannot invent a CONFIRMED failure.
		 */
		private Match memberInOtherInventories(String symbolicOwner, String owner, String name, String descriptor, MemberUse use,
				Set<String> transformedTargets, Set<String> visited, Inventory callerInventory, Map<Path, Inventory> inventories) {
			if (inventories == null) return Match.UNKNOWN;
			boolean any = false;
			for (Inventory other : inventories.values()) {
				if (other == this || !other.has(owner)) continue;
				any = true;
				if (other.memberInHierarchy(symbolicOwner, owner, name, descriptor, use, transformedTargets, new HashSet<>(visited), callerInventory, inventories) != Match.YES) {
					return Match.UNKNOWN;
				}
			}
			return any ? Match.YES : Match.UNKNOWN;
		}
		private static boolean accessibleClass(int access, String owner, String caller, Inventory primary, Inventory secondary,
				Map<Path, Inventory> inventories) {
			if ((access & Opcodes.ACC_PUBLIC) != 0 || owner.equals(caller)) return true;
			if ((access & Opcodes.ACC_PRIVATE) != 0) return sameNest(owner, caller, primary, secondary, inventories);
			return samePackage(owner, caller);
		}
		static boolean accessible(int access, String declaring, String caller, String symbolicOwner, boolean constructor, MemberUse use,
				Inventory primary, Inventory secondary, Map<Path, Inventory> inventories) {
			if ((access & Opcodes.ACC_PUBLIC) != 0 || declaring.equals(caller)) return true;
			if ((access & Opcodes.ACC_PRIVATE) != 0) return sameNest(declaring, caller, primary, secondary, inventories);
			if (samePackage(declaring, caller)) return true;
			if ((access & Opcodes.ACC_PROTECTED) != 0) {
				if (use.staticUse()) return isSubclass(caller, declaring, primary, secondary, inventories);
				if (!use.field() && use.opcode() == Opcodes.INVOKESPECIAL) {
					return constructor ? declaring.equals(superNameOf(caller, primary, secondary, inventories))
							: isSubclass(caller, declaring, primary, secondary, inventories);
				}
				return isSubclass(caller, declaring, primary, secondary, inventories)
						&& (symbolicOwner.equals(caller) || isSubclass(symbolicOwner, caller, primary, secondary, inventories));
			}
			return false;
		}
		private static boolean samePackage(String a, String b) {
			return a.substring(0, Math.max(0, a.lastIndexOf('/'))).equals(b.substring(0, Math.max(0, b.lastIndexOf('/'))));
		}
		private static boolean sameNest(String a, String b, Inventory primary, Inventory secondary, Map<Path, Inventory> inventories) {
			String hostA = nestHostOf(a, primary, secondary, inventories);
			return hostA != null && hostA.equals(nestHostOf(b, primary, secondary, inventories));
		}
		private static String nestHost(ClassNode node) {
			if (node == null) return null;
			if (node.nestHostClass != null) return node.nestHostClass;
			return node.nestMembers != null && !node.nestMembers.isEmpty() ? node.name : null;
		}
		private static String nestHostOf(String type, Inventory primary, Inventory secondary, Map<Path, Inventory> inventories) {
			if (primary != null && primary.has(type)) return nestHost(primary.node(type));
			if (secondary != null && secondary.has(type)) return nestHost(secondary.node(type));
			if (inventories == null) return null;
			String agreed = null;
			for (Inventory inv : inventories.values()) {
				if (!inv.has(type)) continue;
				String host = nestHost(inv.node(type));
				if (host == null) return null;
				if (agreed == null) agreed = host;
				else if (!agreed.equals(host)) return null;
			}
			return agreed;
		}
		static boolean isSubclass(String sub, String ancestor, Inventory primary, Inventory secondary, Map<Path, Inventory> inventories) {
			if ("java/lang/Object".equals(ancestor)) return sub != null && !"java/lang/Object".equals(sub);
			String cur = sub;
			Set<String> seen = new HashSet<>();
			while (cur != null && !cur.equals("java/lang/Object") && seen.add(cur)) {
				String sup = superNameOf(cur, primary, secondary, inventories);
				if (sup == null) return false;
				if (sup.equals(ancestor)) return true;
				cur = sup;
			}
			return false;
		}
		private static String superNameOf(String type, Inventory primary, Inventory secondary, Map<Path, Inventory> inventories) {
			if (primary != null && primary.has(type)) { ClassNode n = primary.node(type); return n == null ? null : n.superName; }
			if (secondary != null && secondary.has(type)) { ClassNode n = secondary.node(type); return n == null ? null : n.superName; }
			if (inventories == null) return null;
			String agreed = null;
			for (Inventory inv : inventories.values()) {
				if (!inv.has(type)) continue;
				ClassNode n = inv.node(type);
				if (n == null || n.superName == null) return null;
				if (agreed == null) agreed = n.superName;
				else if (!agreed.equals(n.superName)) return null;
			}
			return agreed;
		}
		private static byte[] bounded(InputStream stream) throws IOException {
			byte[] bytes = stream.readNBytes(64 * 1024 * 1024 + 1);
			if (bytes.length > 64 * 1024 * 1024) throw new IOException("archive resource exceeds scan limit");
			return bytes;
		}
	}
}
