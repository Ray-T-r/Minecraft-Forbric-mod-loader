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

package net.forbric.kernel.mixin;

import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Consumer;

import net.forbric.api.CompatibilityFinding;
import net.forbric.kernel.util.Caught;
import net.forbric.kernel.util.ForbricLog;

/**
 * Keeps a suppression off the mod's row when the mod's own mixin config plugin did not want that mixin either.
 *
 * <p>A config plugin ({@code IMixinConfigPlugin}) is how a mod says "apply this mixin only when …". The common
 * case is a compatibility mixin gated on another mod being installed — {@code mixinconstraints}'
 * {@code @IfModLoaded}, which Flashback uses for its Bobby, Sodium and Iris compat classes. On Fabric the plugin
 * is asked first and answers {@code false}, so the mixin is never prepared and nothing is lost.
 *
 * <p>Here the order is inverted, for a reason worth keeping: {@link KernelGuestMixinAdapter} rewrites the config
 * JSON to remove a mixin it has judged {@code UNFIT} <em>before</em> Mixin reads it, because a mixin that fails
 * to APPLY costs its target class every other mod's mixins too. So the plugin is never asked about the entry
 * that was removed, and the mod got marked DEGRADED for losing a mixin it had itself switched off. Flashback's
 * {@code compat.bobby.MixinIntegratedServer} is the worked example: {@code @IfModLoaded("bobby")}, bobby not
 * installed, every anchor resolving against Bobby's classes and therefore none of them resolving here — UNFIT
 * for exactly the reason the mod already knew about.
 *
 * <p>What this class changes is the REPORT, never what applies. The suppression still happens, at the same
 * moment, for the same reason. The attribution is held back and settled later, by asking the plugin the same
 * question Mixin would have: {@code shouldApplyMixin(target, mixin)}, once per target as Mixin asks it. Only a
 * clear {@code false} for every target clears the mod.
 * No plugin instance, a plugin that throws (the guard turns that into {@code true}), anything other than
 * {@code false} — all attribute exactly as before. Guessing in the mod's favour is how a report starts lying.
 *
 * <p>The instance is the one Mixin built, captured by {@link GuestMixinPluginGuard} when it wraps {@code onLoad}.
 * Constructing a second one would be a side effect nobody asked for, and would answer for a plugin that had not
 * been initialised.
 *
 * <p>The same holds for ONE injector the kernel takes out of such a mixin because Mixin would reject it outright
 * ({@code GuestInjectorPruner.pruneRefused}): the pruning happens as Mixin reads the class, before Mixin asks the
 * plugin, so a mixin the plugin then declines lost nothing by it ({@link MixinCompatibility#recordRemovedInjector}).
 *
 * <p>{@code -Dforbric.pluginDeclinedMixins=off} attributes everything, which is how the claim in each skipped
 * line can be checked against the Mods screen.
 */
public final class PluginDeclinedMixins {
	static final String PROPERTY = "forbric.pluginDeclinedMixins";

	/**
	 * One held-back attribution: everything needed to either ask the plugin or mark the mod.
	 *
	 * <p>Every {@code @Mixin} target, not the first: Mixin asks the plugin once PER TARGET and applies the mixin
	 * to each one it accepts, so a plugin that declines one target and accepts another still wanted the mixin.
	 *
	 * <p>{@code recorder}, when not null, is how the row is written instead of {@link MixinCompatibility#recordAs}: a row
	 * with its own shape and log line (an injector the pruner took out, {@link MixinCompatibility#recordRemovedInjector}),
	 * handed the evidence as settled.
	 */
	record Pending(String id, String configName, String pluginClass, String mixinEntry, String mixinClass,
			List<String> targets, String detail, CompatibilityFinding.Confidence confidence, boolean required,
			List<String> evidence, Consumer<List<String>> recorder) {
	}

	private static final List<Pending> PENDING = java.util.Collections.synchronizedList(new ArrayList<>());
	/** Dotted plugin class name → the instance Mixin built. */
	private static final Map<String, Object> PLUGINS = new ConcurrentHashMap<>();
	/** The rows a plugin's decline cleared, so a mixin Mixin reads twice says so once. */
	private static final java.util.Set<String> CLEARED = ConcurrentHashMap.newKeySet();
	/** Mixin config name → its declared plugin class name, when the config declares one. */
	private static final Map<String, String> CONFIG_PLUGINS = new ConcurrentHashMap<>();

	private PluginDeclinedMixins() {
	}

	/** Remembers the plugin class declared by {@code configName}, read from its original JSON. */
	static void rememberConfigPlugin(String configName, String pluginClass) {
		if (configName != null && pluginClass != null && !pluginClass.isBlank()) {
			CONFIG_PLUGINS.put(configName, pluginClass.trim());
		}
	}

	/** Whether {@code configName}'s captured plugin explicitly declines {@code mixinClass} for every target in {@code targets}. */
	static boolean declinesAll(String configName, String mixinClass, List<String> targets) {
		if (!enabled() || configName == null || mixinClass == null || targets == null || targets.isEmpty()) return false;
		String pluginClass = CONFIG_PLUGINS.get(configName);
		if (pluginClass == null) return false;
		Object plugin = PLUGINS.get(pluginClass);
		if (plugin == null) return false;
		for (String target : targets) {
			if (!Boolean.FALSE.equals(askThePlugin(plugin, pluginClass, mixinClass, target))) return false;
		}
		return true;
	}

	static boolean enabled() {
		return !"off".equalsIgnoreCase(System.getProperty(PROPERTY, "on"));
	}

	/**
	 * Remembers the plugin Mixin just built. Called from the {@code onLoad} wrapper
	 * {@link GuestMixinPluginGuard} generates, which is the one method every plugin declares and Mixin calls
	 * exactly once, right after construction and before it asks anything.
	 */
	public static void rememberPlugin(Object plugin) {
		if (plugin == null) return;
		PLUGINS.put(plugin.getClass().getName(), plugin);
	}

	/**
	 * Holds an attribution back until the plugin can be asked, or marks the mod now when it cannot be.
	 *
	 * @return true when the attribution was deferred
	 */
	static boolean defer(String configName, String pluginClass, String mixinEntry, String mixinClass, String target,
			String detail) {
		return defer(configName, pluginClass, mixinEntry, mixinClass, target == null ? List.of() : List.of(target),
				detail, CompatibilityFinding.Confidence.CONFIRMED, true, List.of("kernel suppressed the mixin"));
	}

	/** @param targets every {@code @Mixin} target, dotted, in declaration order */
	static boolean defer(String configName, String pluginClass, String mixinEntry, String mixinClass,
			List<String> targets, String detail, CompatibilityFinding.Confidence confidence, boolean required,
			List<String> evidence) {
		return defer(MixinCompatibility.id(configName, mixinClass), configName, pluginClass, mixinEntry, mixinClass,
				targets, detail, confidence, required, evidence);
	}

	/** The same, for a row with its own identity rather than the whole-mixin one ({@link MixinCompatibility#driftId}). */
	static boolean defer(String id, String configName, String pluginClass, String mixinEntry, String mixinClass,
			List<String> targets, String detail, CompatibilityFinding.Confidence confidence, boolean required,
			List<String> evidence) {
		return defer(id, configName, pluginClass, mixinEntry, mixinClass, targets, detail, confidence, required, evidence, null);
	}

	/** The same, for a row {@code recorder} writes when the plugin does not clear it ({@link Pending#recorder}). */
	static boolean defer(String id, String configName, String pluginClass, String mixinEntry, String mixinClass,
			List<String> targets, String detail, CompatibilityFinding.Confidence confidence, boolean required,
			List<String> evidence, Consumer<List<String>> recorder) {
		if (!enabled() || pluginClass == null || pluginClass.isEmpty()) return false;
		PENDING.add(new Pending(id, configName, pluginClass, mixinEntry, mixinClass, List.copyOf(targets), detail,
				confidence, required, evidence, recorder));
		return true;
	}

	/**
	 * Settles every held-back attribution. Idempotent, and safe to call from any of the load report's writers:
	 * each pending entry is removed before it is settled, so a second call has nothing to do.
	 */
	public static void resolve() {
		List<Pending> batch;
		synchronized (PENDING) {
			if (PENDING.isEmpty()) return;
			batch = new ArrayList<>(PENDING);
			PENDING.clear();
		}

		for (Pending p : batch) {
			try {
				settle(p);
			} catch (Throwable t) {
				// The load report calls this; one bad entry must not cost the whole file. Mark and move on.
				Caught.warn(t, "[Forbric/Mixin] could not settle the attribution for %s; recorded as first reported",
						p.mixinClass());
				record(p, p.evidence());
			}
		}
	}

	/**
	 * One held-back attribution: cleared only by a clear {@code false} for EVERY target, marked on anything else.
	 *
	 * <p>The kernel removed the mixin from all of its targets, so one declined target says nothing about the
	 * others — a plugin that answers by {@code targetClassName} can decline A and accept B, and then the mod lost
	 * the mixin on B. No targets at all means there was no question to ask, which attributes like no answer.
	 */
	private static void settle(Pending p) {
		List<String> declined = new ArrayList<>();
		List<String> wanted = new ArrayList<>();
		for (String target : p.targets()) {
			if (Boolean.FALSE.equals(askThePlugin(p, target))) declined.add(target);
			else wanted.add(target);
		}
		if (!declined.isEmpty() && wanted.isEmpty()) {
			MixinCompatibility.resolveAs(p.id(), p.configName(), "the mod's own plugin disabled this mixin");
			if (CLEARED.add(p.id())) ForbricLog.info("[Forbric/Mixin] not marking %s for %s:%s — the mod's own config plugin %s does not "
					+ "apply that mixin on this instance either, so leaving it out cost the mod nothing",
					String.valueOf(MixinConfigOwners.modIdOf(p.configName())),
					MixinConfigOwners.describe(p.configName()), p.mixinEntry(), p.pluginClass());
			return;
		}
		List<String> evidence = p.evidence();
		if (!declined.isEmpty()) {
			evidence = new ArrayList<>(evidence);
			evidence.add("the mod's own plugin declines it for " + String.join(", ", declined));
			evidence.add("the mod's own plugin applies it, or gives no answer, for " + String.join(", ", wanted));
		}
		record(p, evidence);
		// A repair proved before this row could be written resolved nothing then; it answers the row now.
		String proved = p.id().equals(MixinCompatibility.id(p.configName(), p.mixinClass()))
				? SupersededMixins.provedReplacement(p.mixinClass()) : null;
		if (proved != null) {
			MixinCompatibility.resolveAs(p.id(), p.configName(), proved);
			return;
		}
		// The row is written here, at the load report, and the target is often defined before that — when the
		// final-class check had no row to discharge. The whole-mixin suspicion it already answered is answered
		// now; any other identity (a drifted target) is not something attachment speaks to.
		if (p.confidence() == CompatibilityFinding.Confidence.SUSPECTED
				&& p.id().equals(MixinCompatibility.id(p.configName(), p.mixinClass()))
				&& FinalMixinApplications.discharged(p.mixinClass())) {
			MixinCompatibility.resolveAs(p.id(), p.configName(), FinalMixinApplications.DISCHARGE);
			return;
		}
		// …and so did the mixin's verdict as it was handed to Mixin, which on a side that never defines the target is the
		// only answer the suspicion will get.
		String fit = p.confidence() == CompatibilityFinding.Confidence.SUSPECTED
				&& p.id().equals(MixinCompatibility.id(p.configName(), p.mixinClass()))
				? KernelGuestMixinAdapter.fitAsHanded(p.mixinClass()) : null;
		if (fit != null) MixinCompatibility.resolveAs(p.id(), p.configName(), fit);
	}

	/** Writes the held-back row as it would have been written at once, with {@code evidence} as settled. */
	private static void record(Pending p, List<String> evidence) {
		if (p.recorder() != null) {
			p.recorder().accept(evidence);
			return;
		}
		MixinCompatibility.recordAs(p.id(), p.configName(), p.mixinClass(), p.detail(), p.confidence(), p.required(),
				evidence);
	}

	/**
	 * {@code shouldApplyMixin} on the live plugin, or null when there is no answer to be had.
	 *
	 * <p>Reflective on purpose: the plugin is a guest class loaded by the game loader, and the kernel is not
	 * compiled against Mixin's extensibility interface from here. Any failure answers null, which attributes.
	 */
	private static Boolean askThePlugin(Pending p, String target) {
		Object plugin = PLUGINS.get(p.pluginClass());
		return askThePlugin(plugin, p.pluginClass(), p.mixinClass(), target);
	}

	private static Boolean askThePlugin(Object plugin, String pluginClass, String mixinClass, String target) {
		if (plugin == null) return null;
		try {
			Method m = plugin.getClass().getMethod("shouldApplyMixin", String.class, String.class);
			Object answer = m.invoke(plugin, target, mixinClass);
			return answer instanceof Boolean b ? b : null;
		} catch (Throwable noAnswer) {
			Caught.warn(noAnswer, "[Forbric/Mixin] could not ask %s about %s; the decline stays attributed",
					pluginClass, mixinClass);
			return null;
		}
	}

	/** How many attributions are still waiting on a plugin; a test and diagnostics seam. */
	static int pending() {
		return PENDING.size();
	}

	/** Test seam: forget every captured plugin and pending attribution. */
	static void reset() {
		PENDING.clear();
		PLUGINS.clear();
		CLEARED.clear();
		CONFIG_PLUGINS.clear();
	}
}
