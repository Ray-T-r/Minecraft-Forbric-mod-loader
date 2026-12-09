/* Copyright 2026 The Forbric Project. Licensed under the Apache License, Version 2.0. */
package net.forbric.kernel.mixin;

import java.util.List;

import net.forbric.api.CompatibilityFinding;
import net.forbric.api.CompatibilityFindings;
import net.forbric.kernel.util.Caught;
import net.forbric.kernel.util.ForbricLog;

/** One identity from preflight through application; prose is evidence, never the identity. */
public final class MixinCompatibility {
	private static final java.util.Map<String, Boolean> ORIGINAL_REQUIRED = new java.util.concurrent.ConcurrentHashMap<>();
	private record InjectionWarning(String config, String mixin, String handler, String target, String reason) { }
	private static final java.util.Set<InjectionWarning> WARNED_INJECTIONS = java.util.concurrent.ConcurrentHashMap.newKeySet();
	private MixinCompatibility() { }

	/** Every new loader session re-reads its own original declarations. */
	public static void reset() { ORIGINAL_REQUIRED.clear(); WARNED_INJECTIONS.clear(); ForbricMixinLogger.reset(); FinalMixinApplications.reset(); SupersededMixins.reset(); PluginDeclinedMixins.reset(); KernelGuestMixinAdapter.forgetFitAsHanded(); }

	/** Keep the mod's declaration before Forbric relaxes required=true in the bytes handed to Mixin. */
	static void rememberOriginalConfig(String config, byte[] bytes) {
		try {
			var parsed = MixinConfigJson.parse(bytes);
			ORIGINAL_REQUIRED.put(config, Boolean.TRUE.equals(parsed.get(java.util.List.of("required"))));
			Object plugin = parsed.get(java.util.List.of("plugin"));
			if (plugin instanceof String pluginClass && !pluginClass.isBlank()) {
				PluginDeclinedMixins.rememberConfigPlugin(config, pluginClass);
			}
			FinalMixinApplications.config(config, parsed);
		} catch (RuntimeException invalid) {
			// Mixin reports an unreadable config; diagnostics must not prevent that report.
			Caught.warn(invalid, "[Forbric/Mixin] could not read mixin config %s as declared; its original required flag "
					+ "and final injections are not tracked", config);
		}
	}

	static boolean required(String config, boolean current) {
		return config == null ? current : ORIGINAL_REQUIRED.getOrDefault(config, current);
	}

	static String id(String config, String mixin) {
		return "mixin:" + config + ":" + mixin;
	}

	/**
	 * A mixin whose {@code @Mixin} target is a renumbered anonymous class. A separate identity from {@link #id}
	 * because final attachment answers the whole-mixin suspicion and cannot answer this one: the handlers bind to
	 * whatever class carries that name here, so every one of them attaching is exactly what the drift looks like.
	 */
	static String driftId(String config, String mixin) {
		return "mixin-target-drift:" + config + ":" + mixin;
	}

	static void record(String config, String mixin, String detail, CompatibilityFinding.Confidence confidence,
			boolean required, List<String> evidence) {
		recordAs(id(config, mixin), config, mixin, detail, confidence, required, evidence);
	}

	static void recordAs(String id, String config, String mixin, String detail, CompatibilityFinding.Confidence confidence,
			boolean required, List<String> evidence) {
		CompatibilityFindings.record(new CompatibilityFinding(id, owner(config), "Mixin " + mixin, "mixin:" + config,
				confidence, required, detail, evidence));
	}

	static void resolve(String config, String mixin, String reason) {
		resolveAs(id(config, mixin), config, reason);
	}

	static void resolveAs(String id, String config, String reason) {
		CompatibilityFindings.resolve(id, owner(config), reason);
	}

	/**
	 * One injector method the kernel removed from a guest mixin before Mixin read it. CONFIRMED — it never runs —
	 * and not necessary on the prompt's terms, like every other measured kernel removal; the residual loss belongs
	 * in {@code detail}.
	 */
	public static void recordRemovedInjector(String config, String mixin, String name, String desc, String detail,
			List<String> evidence) {
		recordRemovedInjector(config, mixin, name, desc, detail, false, evidence);
	}

	/**
	 * As above, for a removal no kernel repair answers for: an injector Mixin would have rejected outright, whose loss is
	 * {@code required} when the author's own count for it is at least one.
	 */
	public static void recordRemovedInjector(String config, String mixin, String name, String desc, String detail,
			boolean required, List<String> evidence) {
		CompatibilityFindings.record(new CompatibilityFinding(injectorId(config, mixin, name, desc),
				owner(config), "Mixin injection " + name, "mixin:" + config, CompatibilityFinding.Confidence.CONFIRMED,
				required, detail, evidence));
		String target = evidence == null ? "<unknown>" : evidence.stream().filter(e -> e != null && e.startsWith("target="))
				.map(e -> e.substring("target=".length())).findFirst().orElse("<unknown>");
		warnInjection(config, mixin, name + desc, target, "injector removed before application: " + detail
				+ (evidence == null || evidence.isEmpty() ? "" : "; evidence=" + evidence));
	}

	/**
	 * As above, for an injector taken out of a mixin whose config declares {@code plugin}. Mixin asks that plugin whether to
	 * apply the mixin ({@code shouldApplyMixin}, once per {@code @Mixin} target) right after reading the class the injector
	 * was taken out of; a mixin it declines on every target never applies, so the injector going cost the mod nothing.
	 * The row and its warning therefore wait for the plugin's answer ({@link PluginDeclinedMixins}), exactly as a whole
	 * mixin the kernel leaves out does. No plugin, or {@code -Dforbric.pluginDeclinedMixins=off}: recorded at once.
	 *
	 * @param mixinEntry the mixin as its config names it; {@code targets} its {@code @Mixin} targets, dotted
	 */
	public static void recordRemovedInjector(String config, String mixin, String name, String desc, String detail,
			boolean required, List<String> evidence, String plugin, String mixinEntry, List<String> targets) {
		if (PluginDeclinedMixins.defer(injectorId(config, mixin, name, desc), config, plugin, mixinEntry, mixin,
				targets == null ? List.of() : targets, detail, CompatibilityFinding.Confidence.CONFIRMED, required,
				evidence == null ? List.of() : evidence,
				settled -> recordRemovedInjector(config, mixin, name, desc, detail, required, settled))) return;
		recordRemovedInjector(config, mixin, name, desc, detail, required, evidence);
	}

	private static String injectorId(String config, String mixin, String name, String desc) {
		return "mixin-injector:" + config + ":" + mixin + "#" + name + desc;
	}

	/**
	 * A transported source callback or Operation its seam declined at run time, because another mixin changed the
	 * carrier helper or the host's call into it. The game keeps running with the carrier's code as written and only
	 * this handler is lost, at this one site: CONFIRMED (the decline was observed) and not necessary on the prompt's
	 * terms, like a NEVER_RUNS injector, so it marks the mod's row and never asks the player to quit.
	 */
	static void recordDeclinedSeam(String config, String mixin, String name, String desc, String site, String detail,
			List<String> evidence) {
		CompatibilityFindings.record(new CompatibilityFinding("mixin-seam:" + config + ":" + mixin + "#" + name + desc,
				owner(config), "Mixin injection " + name, "mixin:" + config, CompatibilityFinding.Confidence.CONFIRMED,
				false, detail, evidence));
		warnInjection(config, mixin, name + desc, site, detail);
	}

	/** Actual injection misses stay visible in latest.log, including originally optional injectors. */
	static void warnInjection(String config, String mixin, String handler, String target, String reason) {
		// Definitions may be observed again when a deferred replacement is checked. One line per observation,
		// per launch, rather than repeating it every time the same final class is inspected.
		if (!WARNED_INJECTIONS.add(new InjectionWarning(config, mixin, handler, target, reason))) return;
		ForbricLog.warn("[Forbric/Mixin] injection warning: mod=%s config=%s mixin=%s handler=%s target=%s — %s",
				owner(config), config, mixin, handler, target, reason);
	}

	/** Whole-mixin skips have no final handler to observe. Report them after plugins and repairs settle. */
	public static void warnUnresolvedMixins() {
		for (CompatibilityFinding finding : CompatibilityFindings.all()) {
			if (finding.confidence() != CompatibilityFinding.Confidence.CONFIRMED
					|| !finding.id().startsWith("mixin:") || !finding.source().startsWith("mixin:")) continue;
			String config = finding.source().substring("mixin:".length());
			String prefix = "mixin:" + config + ":";
			if (!finding.id().startsWith(prefix)) continue;
			String mixin = finding.id().substring(prefix.length());
			if (SupersededMixins.provedReplacement(mixin) != null) continue;
			String target = finding.evidence().stream().filter(e -> e.startsWith("target="))
					.map(e -> e.substring("target=".length())).findFirst().orElse("<unknown>");
			warnInjection(config, mixin, "<whole mixin>", target, finding.detail() + "; evidence=" + finding.evidence());
		}
	}

	private static String owner(String config) {
		String modId = config == null ? null : MixinConfigOwners.modIdOf(config);
		return modId == null ? "config:" + config : modId;
	}
}
