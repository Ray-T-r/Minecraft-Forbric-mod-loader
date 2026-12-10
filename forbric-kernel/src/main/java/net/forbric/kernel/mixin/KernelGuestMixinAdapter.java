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

import java.io.ByteArrayInputStream;
import java.io.InputStreamReader;
import java.io.Reader;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Function;

import com.electronwill.nightconfig.core.UnmodifiableConfig;

import org.objectweb.asm.ClassReader;
import org.objectweb.asm.Opcodes;
import org.objectweb.asm.tree.AnnotationNode;
import org.objectweb.asm.tree.ClassNode;
import org.objectweb.asm.tree.MethodNode;

import net.forbric.api.ModCatalog;
import net.forbric.api.CompatibilityFinding;
import net.forbric.kernel.boot.ArbitratedAwayClasses;
import net.forbric.kernel.util.ByteScan;
import net.forbric.kernel.util.Caught;
import net.forbric.kernel.util.ForbricLog;

/**
 * Derives, per mixin config, which of its guest mixins must not apply to the base — the general form of
 * {@link MergedBaseMixinCompat#SUPPRESSED_MIXINS}'s hand-written entries.
 *
 * <p>A guest Fabric mixin is written against VANILLA bytecode. In the base, NeoForge's patches may have
 * restructured the class the mixin targets — a field the mixin {@code @Shadow}s is
 * never assigned, an {@code @Inject} anchor moved, a param was re-typed. Generic erasure lets many such mixins APPLY
 * with no error and then misbehave at runtime (the archetype: {@code fabric-rendering-v1}'s {@code GuiRendererMixin}
 * reads {@code GuiRenderer.pictureInPictureRenderers}, which NeoForge's constructor never assigns → NPE). Whether a
 * mixin applies cleanly is therefore not a usable signal.
 *
 * <p><b>Provenance is not a usable signal either.</b> This used to drop every mixin whose target matched a
 * hand-curated owned-class/package table. That was wrong at the root: even the merged base of Forbric 0.3.x and
 * earlier was NeoForge's patched Minecraft ({@code MergedBaseBuilder} took NeoForge as the base and spliced Forge
 * in — {@code forge=195 neo=10161 MERGED=611}), so "Forge/NeoForge owns this class" describes ~93% of the jar. Measured over the 163
 * suppressions that rule actually made, 108 targeted a class byte-identical to NeoForge's own jar, and restoring
 * them costs nothing. The table also could not see the failures that matter: fabric-block-api-v1 redirects
 * {@code BlockState.isAir()} inside {@code LevelChunkSection.setBlockState}, which the base calls as
 * {@code isEmpty()} — silently dead, on a class the table never listed.
 *
 * <p>So the question is asked directly instead: {@link MixinFit} resolves every anchor the mixin names — each
 * {@code @Shadow} member, each injector's target method, each {@code @At(target=…)} — against the current target's
 * real bytecode, and reports whether they still exist. See {@link MixinFit.Result#shouldSuppress()} for why a
 * partially-resolving mixin is kept by default rather than dropped.
 *
 * <p>Two exemptions survive. PURE accessor/invoker mixins are always kept: they inject no behaviour, and other code
 * casts the target to the {@code @Accessor} interface they contribute. And whenever a mixin IS dropped, every mixin
 * depending on an interface it contributed is dropped with it — see {@link MixinFit#contributedInterfaces} — because
 * a lone drop converts the mod's {@code (Bar) foo} casts into {@code ClassCastException}s.
 *
 * <p>This runs at the point {@link ForbricMixinService} rewrites a config's JSON, so it needs no separate mod-jar
 * inventory: the config names its mixin package, and each mixin class is a game resource resolvable through the same
 * loader. Hand entries in {@link MergedBaseMixinCompat} stay authoritative for cases this cannot see (a runtime
 * break with no owned target); this removes the need to hand-list the owned-target ones.
 */
public final class KernelGuestMixinAdapter {

	/**
	 * Guest mixins kept although only some of their handlers bound, this boot.
	 *
	 * <p>Each one is already logged on its own line, and a 3-mod gate produces ninety of them on the client and
	 * thirty on the server — every boot, under a gate that reports green. Individually they are informational;
	 * as a number they are the thing {@code MixinFit}'s own javadoc calls worse than either extreme, because the
	 * mod keeps the handlers that bound and silently loses the rest. Ninety lines nobody totals is not a
	 * measurement, so this is the total.
	 *
	 * <p>Counted, not asserted on here: what a healthy number is depends on the mod set. The gate asserts.
	 */
	private static final java.util.Set<String> PARTIAL =
			java.util.Collections.synchronizedSet(new java.util.LinkedHashSet<>());

	/**
	 * The counted ones that still carry an injector Mixin rejects outright: only with
	 * {@code -Dforbric.guestInjectorPruner.refused=off}, which keeps them as they were. Mixin fails each of them, so the
	 * summary must not say "no error" of them.
	 */
	private static final java.util.Set<String> REJECTING =
			java.util.Collections.synchronizedSet(new java.util.LinkedHashSet<>());

	/**
	 * A PARTIAL verdict as the config-time pass read it, kept to be read again on the mixin as Mixin is handed it
	 * ({@link #judgeAsHanded}): the passes that move an injector off a body nothing calls run when Mixin loads the class,
	 * after this verdict, so "never runs" here can be said of an injector that will land on a body that runs.
	 */
	private record Handed(String configName, String pkg, String mixin, Function<String, byte[]> resource, MixinAddedMembers.View added,
			NativeAbsentTargets.Context nativeView, MixinFit.Result kept, Map<String, String> movedTargets) {
	}

	/** Internal mixin name → its config-time PARTIAL verdict, until the mixin is handed to Mixin. */
	private static final Map<String, Handed> HANDED = new java.util.concurrent.ConcurrentHashMap<>();

	/**
	 * Reads a mixin PARTIAL at config time again as it is handed to Mixin, once, after every adapter has had its say: an anchor
	 * the config-time read missed — an injector said never to run, on a body nothing calls — that now lands where the
	 * game runs it is withdrawn from what the boot says of the mixin, with where it landed. A mixin that now fits leaves the
	 * partial count, and its preflight row is resolved; one still partial keeps its row (the final ledger decides each
	 * injector), and the line names what is still missing. Says nothing when nothing changed.
	 */
	static void judgeAsHanded(ClassNode node) {
		if (node == null) return;
		Handed handed = HANDED.remove(node.name);
		if (handed == null) return;
		try {
			byte[] bytes = bytesOf(node);
			MixinFit.Result fit = MixinFit.evaluate(bytes, handed.resource(), net.forbric.kernel.classloading.DelegationPolicy::alwaysGame,
					handed.added(), handed.nativeView(), handed.movedTargets());
			List<String> landed = new ArrayList<>();
			for (String missing : handed.kept().unresolved()) if (!fit.unresolved().contains(missing)) landed.add(missing);
			// An injector still without its anchor can have nothing left to do: the class the pipeline will define for its
			// target already does what it would (MixinEquivalentImplementations). The final ledger proves the same on the
			// class when it is defined, but a side that never defines it (the client never loads the dedicated server's
			// classes) has no definition to wait for, so the proof is made here, on the bytes the pipeline would define.
			Map<String, String> replaced = fit.verdict() == MixinFit.Verdict.FIT ? Map.of() : replacedAsDefined(node);
			boolean answered = !replaced.isEmpty() && MixinFit.evaluate(net.forbric.kernel.transform.GuestInjectorPruner.without(bytes,
					List.copyOf(replaced.keySet())), handed.resource(), net.forbric.kernel.classloading.DelegationPolicy::alwaysGame,
					handed.added(), handed.nativeView(), handed.movedTargets()).verdict() == MixinFit.Verdict.FIT;
			if (landed.isEmpty() && !answered) return;
			String key = handed.configName() + ":" + handed.mixin();
			boolean fits = fit.verdict() == MixinFit.Verdict.FIT || answered;
			if (!landed.isEmpty()) {
				ForbricLog.info("[Forbric/Mixin] guest mixin %s:%s as handed to Mixin — %d anchor(s) the config-time read missed now land "
								+ "where the game runs them, withdrawn: %s; verdict %s→%s%s", MixinConfigOwners.describe(handed.configName()),
						handed.mixin(), landed.size(), String.join(", ", landed), handed.kept().verdict(), fit.verdict(),
						fit.verdict() == MixinFit.Verdict.FIT ? "" : " (" + fit.reason() + ")");
			}
			if (answered) {
				ForbricLog.info("[Forbric/Mixin] guest mixin %s:%s as handed to Mixin — the class the game will define already does what "
								+ "its injector(s) %s would do, verified on the class as the pipeline defines it (%s); verdict %s→FIT",
						MixinConfigOwners.describe(handed.configName()), handed.mixin(), String.join(", ", replaced.keySet()),
						String.join("; ", new LinkedHashSet<>(replaced.values())), fit.verdict());
			}
			if (fits) {
				PARTIAL.remove(key);
				REJECTING.remove(key);
				String reason = answered
						? "every injector whose anchor is missing is replaced by a verified implementation in the class the game will define, "
								+ "proved as the mixin is handed to Mixin"
						: "every anchor lands where the game runs it, as the mixin is handed to Mixin";
				String binary = handed.pkg() + "." + handed.mixin();
				// A config with a plugin writes this row only at the load report, after this; it is answered then.
				FIT_AS_HANDED.put(binary, reason);
				MixinCompatibility.resolveAs(MixinCompatibility.id(handed.configName(), binary), handed.configName(), reason);
			}
		} catch (RuntimeException | LinkageError unreadable) {
			// LinkageError too: the proof reads the targets' pre-Mixin bytes, and this runs inside Mixin's read of the mixin.
			Caught.warn(unreadable, "[Forbric/Mixin] could not read guest mixin %s again as it is handed to Mixin; its config-time verdict stands",
					node.name);
		}
	}

	/** Dotted mixin → why it fits as handed to Mixin ({@link #judgeAsHanded}); read where a held-back row is written. */
	private static final Map<String, String> FIT_AS_HANDED = new java.util.concurrent.ConcurrentHashMap<>();

	/** Why {@code mixinClass} (dotted) fits as it was handed to Mixin, or null when it was not found to. */
	static String fitAsHanded(String mixinClass) {
		return mixinClass == null ? null : FIT_AS_HANDED.get(mixinClass);
	}

	/** A new loader session judges its own mixins ({@link MixinCompatibility#reset}). */
	static void forgetFitAsHanded() {
		FIT_AS_HANDED.clear();
	}

	/**
	 * Each injector of {@code mixin} whose job the class the pipeline will define for every {@code @Mixin} target already
	 * does, as {@code name+desc} → the proof; read off the pre-Mixin bytes of each target
	 * ({@link NativeGameReferences#current}). A proof must hold on every target: an injector replaced on one target and
	 * not on another still does a job on the other.
	 */
	private static Map<String, String> replacedAsDefined(ClassNode mixin) {
		Map<String, String> proved = new LinkedHashMap<>();
		List<String> targets = MixinFit.mixinTargets(mixin);
		if (targets.isEmpty()) return proved;
		Map<String, ClassNode> defined = new LinkedHashMap<>();
		for (String target : targets) {
			ClassNode current = NativeGameReferences.current(target);
			if (current == null) return proved;
			defined.put(target, current);
		}
		String binary = mixin.name.replace('/', '.');
		for (MethodNode method : mixin.methods) {
			if (!injects(method)) continue;
			String fingerprint = MixinEquivalentImplementations.needsFingerprint(binary, method) ? MixinInstructionFingerprint.hash(method) : "";
			String proof = null;
			for (ClassNode current : defined.values()) {
				proof = MixinEquivalentImplementations.proof(binary, method.name, method.desc, fingerprint, current);
				if (proof == null) break;
			}
			if (proof != null) proved.put(method.name + method.desc, proof);
		}
		return proved;
	}

	/** Whether {@code method} carries an injector annotation the final-class ledger counts. */
	private static boolean injects(MethodNode method) {
		for (List<AnnotationNode> annotations : java.util.Arrays.asList(method.visibleAnnotations, method.invisibleAnnotations)) {
			if (annotations == null) continue;
			for (AnnotationNode a : annotations) if (FinalMixinApplications.isInjector(a.desc)) return true;
		}
		return false;
	}

	private static byte[] bytesOf(ClassNode node) {
		org.objectweb.asm.ClassWriter writer = new org.objectweb.asm.ClassWriter(0);
		node.accept(writer);
		return writer.toByteArray();
	}

	private static void handed(String configName, String pkg, String mixin, byte[] preRetargetBytes, Function<String, byte[]> resource,
			MixinAddedMembers.View added, NativeAbsentTargets.Context nativeView, MixinFit.Result kept) {
		if (configName == null || pkg == null || mixin == null || kept == null) return;
		String internalName = pkg.replace('.', '/') + "/" + mixin.replace('.', '/');
		Map<String, String> movedTargets = new LinkedHashMap<>();
		if (preRetargetBytes != null && resource != null) {
			for (String declared : MixinFit.mixinTargets(MixinFit.parse(preRetargetBytes))) {
				String moved = MixinAnonymousRetarget.home(internalName, declared, name -> resource.apply(name + ".class") != null);
				if (moved != null) movedTargets.put(moved, declared);
			}
		}
		HANDED.put(internalName, new Handed(configName, pkg, mixin, resource, added, nativeView, kept, Map.copyOf(movedTargets)));
	}

	/** Records one, keyed so the same mixin evaluated twice counts once. */
	static void notePartial(String configName, String mixin) {
		if (configName == null || mixin == null) return;
		PARTIAL.add(configName + ":" + mixin);
	}

	/** Records one that keeps an injector Mixin rejects outright. */
	private static void notePartial(String configName, String mixin, MixinFit.Result kept) {
		notePartial(configName, mixin);
		if (configName != null && mixin != null && !kept.rejected().isEmpty()) REJECTING.add(configName + ":" + mixin);
	}

	/** Every guest mixin that applied only partially so far, sorted. */
	public static java.util.List<String> partiallyApplied() {
		synchronized (PARTIAL) {
			return PARTIAL.stream().sorted().toList();
		}
	}

	/** The one line a gate greps: the count, and what it costs. */
	public static String partialSummary() {
		int rejecting = REJECTING.size();
		String head = "[Forbric/Mixin] " + PARTIAL.size() + " guest mixin(s) apply only partially on this base — ";
		if (rejecting == 0) return head + "each keeps the handlers that bound and loses the rest, with no error at either end";
		return head + (PARTIAL.size() - rejecting) + " keep the handlers that bound and lose the rest, with no error at either "
				+ "end; " + rejecting + " keep an injector Mixin rejects outright (-D"
				+ net.forbric.kernel.transform.GuestInjectorPruner.REFUSED_PROPERTY + "=off), which fails that mixin when it is applied";
	}

	private static final String ACCESSOR_DESC = "Lorg/spongepowered/asm/mixin/gen/Accessor;";
	private static final String INVOKER_DESC = "Lorg/spongepowered/asm/mixin/gen/Invoker;";

	/** {@code -Dforbric.guestMixinAdapter=off} turns the derived scan off (leaving only the hand list). */
	static final String PROPERTY = "forbric.guestMixinAdapter";
	/** {@code -Dforbric.lateMixinJudgment=off}: a mixin a config's plugin adds is not judged when Mixin reads it ({@link #judgeLate}). */
	public static final String LATE_PROPERTY = "forbric.lateMixinJudgment";

	/** The mixin classes a config listed, which the config-time pass has judged (or will): internal names. */
	private static final java.util.Set<String> JUDGED = java.util.concurrent.ConcurrentHashMap.newKeySet();
	/** A config with a plugin, by package: what the late judgment of a mixin its plugin adds needs. */
	private record LateConfig(String configName, String pkg, String pluginClass, boolean required, Function<String, byte[]> resource,
			int configMinimum, NativeAbsentTargets.Context nativeView) { }
	private static final Map<String, LateConfig> LATE = new java.util.concurrent.ConcurrentHashMap<>();

	/**
	 * Forgets what this boot's passes recorded across configs — which mixins were judged, which configs have a plugin,
	 * which mixins were left out — for tests, whose configs share packages: what one test left out would otherwise
	 * decide what a mixin extending it in the next one is held to ({@link #LEFT_OUT}).
	 */
	public static void resetForTests() {
		JUDGED.clear();
		LATE.clear();
		LEFT_OUT.clear();
	}

	/**
	 * Judges a mixin a config's plugin added from {@code getMixins()} as the config-time pass judges a listed one, when
	 * Mixin first reads it: such a mixin is in no list, so the pass never saw it, and no carrier retarget (MixinRetarget's
	 * moves onto renamed, split, helper-carried or relocated bodies) was ever planned for it. Create's client config adds
	 * its model-baking mixins that way when Fabric's renderer API is absent; its normals wrap on
	 * {@code UnbakedCuboidGeometry.bake} stayed on the stub NeoForge forwards to the builder overload, and never ran.
	 * Only the retarget is taken (a plan MixinRetarget would adopt for a listed mixin); Mixin already selected the mixin,
	 * so nothing is left out. A class of no plugin config's package, or one already judged, is left alone.
	 * {@code -Dforbric.lateMixinJudgment=off} leaves plugin-added mixins unjudged, as before.
	 *
	 * <p>And it is accounted for as a listed one is, apart from being left out: owned by its config in the final-class ledger
	 * ({@link FinalMixinApplications#pluginAdded}), so the final class says which of its injectors did not attach; and a
	 * PARTIAL one without a retarget is counted in the partial summary, has its preflight row and is read again as handed
	 * to Mixin, an UNFIT one has its preflight row. Its rows are written at once: Mixin prepares a mixin the plugin added
	 * with the plugin suppressed and never asks {@code shouldApplyMixin} about it, so there is no answer to wait for, and
	 * asking would let the plugin clear a loss Mixin never gave it the chance to prevent.
	 */
	public static void judgeLate(String internalName, byte[] classBytes) {
		if (!enabled() || "off".equalsIgnoreCase(System.getProperty(LATE_PROPERTY, "on")) || internalName == null || classBytes == null
				|| JUDGED.contains(internalName) || LATE.isEmpty()) return;
		LateConfig config = null;
		for (String p = parentPackage(internalName); p != null && config == null; p = parentPackage(p)) config = LATE.get(p);
		if (config == null || !JUDGED.add(internalName)) return;
		String mixin = internalName.substring(config.pkg().replace('.', '/').length() + 1).replace('/', '.');
		FinalMixinApplications.pluginAdded(internalName.replace('/', '.'), config.configName(), config.required(), config.configMinimum());
		try {
			if (isPureAccessorMixin(classBytes) || isExplicitlyKept(config.configName(), mixin)) return;
			Function<String, byte[]> resource = config.resource();
			MixinAddedMembers.View added = MixinAddedMembers.before(config.configName(), mixin, resource);
			byte[] judged = adaptedSourceProtocols(classBytes, resource);
			judged = ForbricMixinService.absorbedCallbacksAsLoaded(judged, resource);
			judged = MixinDecodeScopeAdapter.asLoaded(ReplacedCallRedirects.asLoaded(MixinPlayerWorldCallbackAdapter.asLoaded(judged, resource),
					resource), resource);
			judged = MixinStructurePlacementAdapter.asLoaded(judged, resource);
			MixinFit.Result fit = MixinFit.evaluate(judged, resource, net.forbric.kernel.classloading.DelegationPolicy::alwaysGame, added,
					config.nativeView());
			if (fit.verdict() != MixinFit.Verdict.PARTIAL && fit.verdict() != MixinFit.Verdict.UNFIT) return;
			ForbricLog.info("[Forbric/Mixin] %s:%s was added by its config's plugin, so it is judged as Mixin reads it — %s (%s)",
					MixinConfigOwners.describe(config.configName()), mixin, fit.verdict(), fit.reason());
			// No plugin to ask (pluginClass null): Mixin never asks it about a mixin it added.
			if (retargeted(config.configName(), config.pkg(), mixin, null, classBytes, config.required(), judged, fit, resource,
					added, config.configMinimum(), new ArrayList<>(), config.nativeView())) return;
			if (fit.verdict() == MixinFit.Verdict.PARTIAL) {
				suspectDrift(config.configName(), config.pkg(), mixin, null, classBytes, config.required(), fit);
				notePartial(config.configName(), mixin, fit);
				preflight(config.configName(), config.pkg(), mixin, null, classBytes, config.required(), fit.reason(), fit.unresolved());
				handed(config.configName(), config.pkg(), mixin, judged, resource, added, config.nativeView(), fit);
			} else {
				// Selected by Mixin already, so not left out: the final class says which of its injectors attached nowhere.
				preflight(config.configName(), config.pkg(), mixin, null, classBytes, config.required(), fit.reason(), fit.unresolved());
			}
		} catch (RuntimeException perMixin) {
			Caught.warn(perMixin, "[Forbric/Mixin] could not judge plugin-added mixin %s; it is left as its plugin added it", internalName);
		}
	}

	/**
	 * What a config's plugin answers from {@code getMixins()}, less every mixin in it that extends a mixin the kernel
	 * left out ({@link #LEFT_OUT}): Mixin applies a mixin that extends another only where that one applied, and rejects
	 * it otherwise with an error that names neither the mod nor why. Each one taken out gets the row a listed one would
	 * ({@link #reportExtends}). Called by {@link net.forbric.kernel.transform.GuestMixinPluginGuard}'s wrapper of
	 * {@code getMixins} with the plugin Mixin built; the answer of a plugin no config with a plugin names, or one that
	 * names nothing left out, comes back as it was.
	 *
	 * <p>A name is read as the config's resources serve it, and when they serve nothing — a plugin that GENERATES the
	 * mixin and hands it out through a bytecode provider of its own, as AsyncParticles' class adjuster does by wrapping
	 * its config's service — as Mixin will read it, through that config's own service ({@link #asMixinReads}).
	 */
	public static List<String> pluginAddedWithoutLeftOutParents(Object plugin, List<String> added) {
		if (added == null || added.isEmpty() || plugin == null || LEFT_OUT.isEmpty() || !enabled()) return added;
		String pluginClass = plugin.getClass().getName();
		List<LateConfig> configs = new ArrayList<>();
		for (LateConfig config : LATE.values()) if (pluginClass.equals(config.pluginClass())) configs.add(config);
		if (configs.isEmpty()) return added;
		// Until nothing changes: a mixin the answer adds may extend another one it adds, taken out a pass earlier.
		List<String> kept = new ArrayList<>(added);
		Map<String, ClassNode> read = new java.util.HashMap<>();
		boolean changed = false;
		for (boolean again = true; again; ) {
			again = false;
			for (java.util.Iterator<String> it = kept.iterator(); it.hasNext(); ) {
				String name = it.next();
				if (name == null) continue;
				for (LateConfig config : configs) {
					String internal = config.pkg().replace('.', '/') + "/" + name.replace('.', '/');
					ClassNode node = read.containsKey(internal) ? read.get(internal) : addedMixin(internal, config, plugin);
					read.put(internal, node);
					String parent = node == null ? null : leftOutAncestor(node.superName, LEFT_OUT::containsKey);
					if (parent == null) continue;
					it.remove();
					again = changed = true;
					LEFT_OUT.put(internal, config.configName());
					JUDGED.add(internal);
					reportExtends(config.configName(), config.pkg(), name, config.pluginClass(),
							MixinFit.mixinTargets(node).stream().map(t -> t.replace('/', '.')).toList(), parent);
					break;
				}
			}
		}
		return changed ? kept : added;
	}

	/** A plugin-added mixin's header as the config's resources serve it, else as Mixin will read it; null when neither can. */
	private static ClassNode addedMixin(String internal, LateConfig config, Object plugin) {
		try {
			byte[] bytes = config.resource().apply(internal + ".class");
			if (bytes == null) return asMixinReads(plugin, internal);
			ClassNode node = new ClassNode();
			new ClassReader(bytes).accept(node, ClassReader.SKIP_CODE | ClassReader.SKIP_DEBUG | ClassReader.SKIP_FRAMES);
			return node;
		} catch (RuntimeException unreadable) {
			Caught.warn(unreadable, "[Forbric/Mixin] could not read plugin-added mixin %s; it is left as its plugin added it",
					internal);
			return null;
		}
	}

	/**
	 * {@code internal}'s header as Mixin will read it for the config whose plugin is {@code plugin}: through that config's
	 * own service, which is where {@code MixinInfo} reads a mixin, and which a plugin that generates its mixins replaces
	 * with a wrapper serving them (the service Mixin reads every other config through cannot see them). Null when no
	 * registered config has this plugin, or its service has no such class.
	 */
	private static ClassNode asMixinReads(Object plugin, String internal) {
		try {
			java.lang.reflect.Field all = org.spongepowered.asm.mixin.transformer.Config.class.getDeclaredField("allConfigs");
			all.setAccessible(true);
			for (Object handle : ((Map<?, ?>) all.get(null)).values()) {
				org.spongepowered.asm.mixin.extensibility.IMixinConfig config =
						((org.spongepowered.asm.mixin.transformer.Config) handle).getConfig();
				if (config == null || config.getPlugin() != plugin) continue;
				java.lang.reflect.Field field = config.getClass().getDeclaredField("service");
				field.setAccessible(true);
				Object service = field.get(config);
				if (!(service instanceof org.spongepowered.asm.service.IMixinService mixinService)) return null;
				return mixinService.getBytecodeProvider().getClassNode(internal.replace('/', '.'), false, ClassReader.SKIP_CODE);
			}
			return null;
		} catch (ClassNotFoundException absent) {
			Caught.expected(absent);
			return null;
		} catch (Throwable unreadable) {
			Caught.warn(unreadable, "[Forbric/Mixin] could not read plugin-added mixin %s as Mixin will; it is left as its "
					+ "plugin added it", internal);
			return null;
		}
	}

	private static String parentPackage(String internalName) {
		int slash = internalName.lastIndexOf('/');
		return slash <= 0 ? null : internalName.substring(0, slash);
	}

	public static boolean enabled() {
		return !"off".equalsIgnoreCase(System.getProperty(PROPERTY, "on"));
	}

	private KernelGuestMixinAdapter() {
	}

	/**
	 * The mixin entries in {@code configJson} (as they appear in its {@code mixins}/{@code client}/{@code server}
	 * arrays) that no longer fit the base, plus anything transitively broken by dropping them.
	 * {@code resource} resolves a resource path ({@code some/pkg/Name.class}) to its bytes, or null. Best-effort:
	 * any parse/scan failure on one entry skips that entry, never the config.
	 */
	public static List<String> unfitMixins(String configName, byte[] configJson, Function<String, byte[]> resource) {
		return unfitMixins(configName, configJson, resource, null);
	}

	/** {@code -Dforbric.mixinFitSided=off} judges every array on both sides again, as before. */
	static final String SIDED_PROPERTY = "forbric.mixinFitSided";

	/**
	 * The entries Mixin will actually prepare on {@code side}: {@code mixins}, plus {@code client} on the client or
	 * {@code server} on a dedicated server ({@code MixinConfig.prepare} switches on the environment side and never
	 * looks at the other array). {@code null} — no side known — is every array.
	 *
	 * <p>Judging the other side's array was not merely noise. A client-only mod's client mixin, unfit on the
	 * game, was recorded as a CONFIRMED required loss on a dedicated server, where Mixin would never have applied
	 * it, and the default STRICT policy stopped the server: fusion (connected textures) in a server's mods folder
	 * was enough. Same rule as {@code CandidateContractScanner}'s.
	 */
	static LinkedHashSet<String> appliedEntries(UnmodifiableConfig config, net.fabricmc.api.EnvType side) {
		LinkedHashSet<String> mixins = new LinkedHashSet<>();
		addMixinEntries(config.get(List.of("mixins")), mixins);
		boolean sided = side != null && !"off".equalsIgnoreCase(System.getProperty(SIDED_PROPERTY, "on"));
		if (!sided || side == net.fabricmc.api.EnvType.CLIENT) addMixinEntries(config.get(List.of("client")), mixins);
		if (!sided || side == net.fabricmc.api.EnvType.SERVER) addMixinEntries(config.get(List.of("server")), mixins);
		return mixins;
	}

	/**
	 * {@link #unfitMixins(String, byte[], Function)} for the entries Mixin prepares on {@code side} only; an entry of
	 * the other side's array is neither judged nor reported — nothing is lost where it never runs.
	 */
	public static List<String> unfitMixins(String configName, byte[] configJson, Function<String, byte[]> resource,
			net.fabricmc.api.EnvType side) {
		return unfitMixins(configName, configJson, resource, side, null, null);
	}

	/**
	 * As above, with {@code raw} serving the base's bytes BEFORE the transform chain and {@code base} naming
	 * the members digest of the jar that serves a class, which is what lets an injector target the owning mod's own
	 * platform lacks too be told from one the base lost ({@link NativeAbsentTargets}). The platform is the config's
	 * owner's ecosystem ({@link MixinConfigOwners#ecosystemOf}), and the owner's declared requirements are what discovery
	 * read from its manifest ({@link net.forbric.api.ModPresence#metadata}), which decide whether it is native to the
	 * game the table describes at all. A config no single mod claims, a null {@code raw} or a null {@code base} asks
	 * nothing, and every such target is a miss as before.
	 */
	public static List<String> unfitMixins(String configName, byte[] configJson, Function<String, byte[]> resource,
			net.fabricmc.api.EnvType side, Function<String, byte[]> raw, Function<String, String> base) {
		return unfitMixins(configName, configJson, resource, side, raw, base, null, null);
	}

	/**
	 * As above, with {@code origin} naming where a resource path is served from (the jar or directory root it is found
	 * in, any string that is equal for two resources of the same jar), or null when unseen. It is what keeps the cast
	 * closure's walk through a mod's plain classes ({@link PlainReach}) in the jar the config's mixins come from: a class
	 * of a library jar the mod nests, or of another mod, is not that mod's consumer of its own lost contract. A null
	 * {@code origin} takes every class the resources serve outside the game and the kernel as the mod's. {@code jars}
	 * indexes the jar an origin names ({@link JarIndex}), or answers null; it lets the walk pass over an instance method
	 * of a class only mixins the kernel leaves out construct.
	 */
	static List<String> unfitMixins(String configName, byte[] configJson, Function<String, byte[]> resource,
			net.fabricmc.api.EnvType side, Function<String, byte[]> raw, Function<String, String> base,
			Function<String, String> origin, Function<String, JarIndex> jars) {
		if (!enabled()) return List.of();

		UnmodifiableConfig config;
		try (Reader reader = new InputStreamReader(new ByteArrayInputStream(configJson), StandardCharsets.UTF_8)) {
			config = MixinConfigJson.parse(reader);
		} catch (RuntimeException | java.io.IOException notAMixinConfig) {
			Caught.warn(notAMixinConfig, "[Forbric/Mixin] could not parse mixin config %s; none of its mixins is checked "
					+ "against the base", configName);
			return List.of();
		}

		String pkg = asString(config.get(List.of("package")));
		if (pkg == null || pkg.isEmpty()) return List.of();
		String pkgPath = pkg.replace('.', '/');
		// Before the lists: a config plugin can add every mixin the config has, and those are known only by its package.
		MixinStubRebind.notePackage(pkgPath, MixinConfigOwners.ecosystemOf(configName), configName);

		LinkedHashSet<String> mixins = appliedEntries(config, side);
		for (String listed : mixins) JUDGED.add(pkgPath + "/" + listed.replace('.', '/'));
		String plugin = asString(config.get(List.of("plugin")));
		if (plugin != null) {
			net.forbric.api.Ecosystem owner = MixinConfigOwners.ecosystemOf(configName);
			Object require = config.get(List.of("injectors", "defaultRequire"));
			LATE.put(pkgPath, new LateConfig(configName, pkg, plugin, Boolean.TRUE.equals(config.get(List.of("required"))), resource,
					require instanceof Number n ? Math.max(0, n.intValue()) : 0,
					raw == null || base == null || owner == null ? NativeAbsentTargets.Context.NONE
							: new NativeAbsentTargets.Context(raw, declaredDefaultRequire(config), owner, base, declaringMod(configName, owner))));
		}
		if (mixins.isEmpty()) return List.of();

		// A config that declares a plugin can have switched a mixin off itself, and the plugin is never asked
		// about an entry this method removes. PluginDeclinedMixins holds the attribution back to ask it later.
		String pluginClass = asString(config.get(List.of("plugin")));
		boolean required = Boolean.TRUE.equals(config.get(List.of("required")));
		// The native game is the owning mod's own: vanilla for a Fabric mod, its patched game for a MinecraftForge or
		// NeoForge one, which declares methods vanilla does not and the base may have lost.
		net.forbric.api.Ecosystem platform = MixinConfigOwners.ecosystemOf(configName);
		NativeAbsentTargets.Context nativeView = raw == null || base == null || platform == null
				? NativeAbsentTargets.Context.NONE
				: new NativeAbsentTargets.Context(raw, declaredDefaultRequire(config), platform, base,
						declaringMod(configName, platform));
		Map<String, byte[]> loaded = new LinkedHashMap<>();
		List<String> suppress = new ArrayList<>();

		net.forbric.api.Ecosystem ecosystem = MixinConfigOwners.ecosystemOf(configName);
		// The mixins the kernel leaves out by name (MergedBaseMixinCompat's hand list, -Dforbric.suppressMixins) never reach
		// Mixin, and reportNamedSuppressions has their row: a verdict line about one, or a place in the PARTIAL count, would
		// describe a mixin that is not there (fabric-loot-api's ReloadableServerRegistriesMixin read PARTIAL, then suppressed).
		MergedBaseMixinCompat.discover(configName, configJson, resource, side);
		List<String> named = ForbricMixinService.suppressedMixinsFor(configName);
		Object defaultRequire = config.get(List.of("injectors", "defaultRequire"));
		int configMinimum = defaultRequire instanceof Number n ? Math.max(0, n.intValue()) : 0;
		for (String mixin : mixins) {
			// Which family's mod wrote it decides what shape it was compiled against (MixinStubRebind).
			MixinStubRebind.noteEcosystem(pkgPath + "/" + mixin.replace('.', '/'), ecosystem, configName);
			byte[] classBytes = resource.apply(pkgPath + "/" + mixin.replace('.', '/') + ".class");
			if (classBytes == null) continue;
			loaded.put(mixin, classBytes);
			if (named.contains(mixin)) continue;
			try {
				if (reportTargetsArbitratedAway(configName, pkg, mixin, pluginClass, classBytes)) continue;
				if (isPureAccessorMixin(classBytes)) {
					// Never suppressed (the cast to its generated interface must keep working), but a member it
					// cannot bind is worth a line here: Mixin's own report is an InvalidAccessorException naming a
					// descriptor and nothing about which mod or why.
					MixinFit.Result accessors = MixinFit.evaluate(classBytes, resource,
							net.forbric.kernel.classloading.DelegationPolicy::alwaysGame);
					if (!accessors.unresolved().isEmpty()) {
						ForbricLog.info("[Forbric/Mixin] guest accessor mixin %s:%s cannot bind — %s (kept; NeoForge's "
								+ "patches re-typed or removed the member, so the generated accessor will throw when called)",
								MixinConfigOwners.describe(configName), mixin, String.join(", ", accessors.unresolved()));
					}
					continue;
				}
				if (isExplicitlyKept(configName, mixin)) continue;
				// A mixin extending one an earlier config's pass left out is rejected by Mixin whatever its own anchors say;
				// one extending a mixin of this config is settled with the rest of the closure, below.
				String leftOutParent = leftOutAncestor(new ClassReader(classBytes).getSuperName(), LEFT_OUT::containsKey);
				if (leftOutParent != null) {
					suppress.add(mixin);
					reportExtends(configName, pkg, mixin, pluginClass, dottedTargets(classBytes), leftOutParent);
					continue;
				}

				// What the mixins Mixin applies first add to the same targets: a @Shadow of one of those members binds,
				// on Fabric and here (moreculling's shadow of the mesh field fabric-renderer-api adds).
				MixinAddedMembers.View added = MixinAddedMembers.before(configName, mixin, resource);
				// Judged as Mixin will receive it: callback anchor adapters run when Mixin loads the class, after this
				// read, so an anchor they move onto the game is not missing (MixinPlayerWorldCallbackAdapter.asLoaded).
				byte[] judged = adaptedSourceProtocols(classBytes,resource);
                judged = ForbricMixinService.absorbedCallbacksAsLoaded(judged, resource);
                judged = MixinDecodeScopeAdapter.asLoaded(ReplacedCallRedirects.asLoaded(
                        MixinPlayerWorldCallbackAdapter.asLoaded(judged, resource), resource), resource);
				// …and a callback on a vanilla method the current class no longer declares (StructureTemplate.placeEntities),
				// which binds nothing as compiled, is judged where the adapter moves it.
				judged = MixinStructurePlacementAdapter.asLoaded(judged, resource);
				MixinFit.Result fit = MixinFit.evaluate(judged, resource,
						net.forbric.kernel.classloading.DelegationPolicy::alwaysGame, added, nativeView);
				List<String> groupFailures = MixinGroupConstraints.failures(MixinFit.parse(judged), resource, added);
				if (!groupFailures.isEmpty()) {
					// Give a proven carrier retarget the same opportunity as other missing anchors.
					if (retargeted(configName, pkg, mixin, pluginClass, classBytes, required, judged, fit,
							resource, added, configMinimum, suppress, nativeView)) continue;
					suppress.add(mixin);
					report(MixinCompatibility.id(configName, pkg + "." + mixin), configName, pkg, mixin, pluginClass, classBytes,
							"guest mixin " + mixin + " has unsatisfiable injection group bounds",
							CompatibilityFinding.Confidence.CONFIRMED, true, groupFailures);
					continue;
				}
				if (judged != classBytes) {
					MixinFit.Result unadapted = MixinFit.evaluate(classBytes, resource,
							net.forbric.kernel.classloading.DelegationPolicy::alwaysGame, added, nativeView);
					if (unadapted.verdict() != fit.verdict() || unadapted.unresolved().size() != fit.unresolved().size()) {
						ForbricLog.info("[Forbric/Mixin] guest mixin %s:%s is judged as its anchor adapter hands it to Mixin — "
								+ "verdict %s→%s (%s)", MixinConfigOwners.describe(configName), mixin, unadapted.verdict(),
								fit.verdict(), fit.reason());
					}
				}
				if (!fit.nativeAbsent().isEmpty()) {
					// Informational, and deliberately nothing more: no finding, no mark on the mod's row. Native Mixin
					// drops this injector on the mod's own platform without a word, so it is no loss of the base's --
					// and Mixin will drop it here the same way, the rest of the mixin applying around it.
					ForbricLog.info("[Forbric/Mixin] guest mixin %s:%s names %s, which %s lacks too; native Mixin drops "
							+ "that injector without a word (nothing requires it to inject), and so will this boot — not a "
							+ "loss of this base", MixinConfigOwners.describe(configName), mixin,
							String.join(", ", fit.nativeAbsent()), NativeAbsentTargets.describe(platform));
				}
				if (!fit.unjudged().isEmpty()) {
					// Informational too: what these injectors bind is decided when Mixin applies the mixin, by the resolver a
					// library registered for the selector's id (MixinSquared's handler-of-handler) -- not judged here, and so
					// neither kept nor left out for it; Mixin binds or skips them as it does natively.
					ForbricLog.info("[Forbric/Mixin] guest mixin %s:%s names %s, which Mixin binds only when it applies the "
							+ "mixin (a dynamic selector a library resolves, or a nested selection) — not judged here, left to "
							+ "Mixin as natively", MixinConfigOwners.describe(configName), mixin, String.join(", ", fit.unjudged()));
				}
				if (!fit.shouldSuppress()) {
					// An injector Mixin rejects outright fails this mixin whichever class its other misses are on, so one kept
					// for a miss on another mod's class answers it first, as a PARTIAL one does below; what is left is judged
					// as it stands.
					MixinFit.Result shown = fit;
					if (!fit.foreign().isEmpty()) {
						shown = answerRejections(configName, pkg, mixin, pluginClass, classBytes, required, judged, fit, resource,
								added, configMinimum, false, nativeView);
						if (shown == null) {
							suppress.add(mixin);
							continue;
						}
					}
					if (!shown.foreign().isEmpty()) {
						// A DIFFERENT thing from the line below, and the reason the two are separated. An anchor
						// that misses on a base class is routine -- 1226 such anchors across every gate log
						// in this repo, on runs that pass. An anchor that misses on ANOTHER MOD's class is not:
						// across those same 1226 there is not one. It means two mods that were built to fit each
						// other no longer do, and the failure that follows names neither of them. Iris 1.11.2
						// beside Sodium 0.9.2-beta.1 is the worked example: its @Redirect wanted a call to
						// RenderRegion.clearAllCachedBatches inside RenderRegionManager.uploadResults, that Sodium
						// stopped making the call, and the client died a render frame later on "Unsupported
						// stride: 36".
						//
						// Says "did not attach", not "will crash". Whether it crashes is not something this layer
						// can establish -- it knows an anchor did not resolve and nothing more.
						//
						// Three records, because three readers need it. The finding stays SUSPECTED: application
						// has not been observed, and only an observed loss may ask the player to continue or quit.
						// ForeignMixinBreaks is the dependency dialog's non-blocking mixin section -- the details a
						// suspicion belongs in -- and the row is what the Mods screen shows. Without the last two
						// the one pointer from "Unsupported stride" back to the pair of mods is gone.
						ForbricLog.warn("[Forbric/Mixin] %s:%s has unresolved preflight anchors on ANOTHER MOD — %s. "
								+ "Both mods are installed and each is within the version range the other declares, "
								+ "so nothing else will report this; one of them probably needs a different version. "
								+ "This is a suspected mismatch; actual application has not been observed yet.",
								MixinConfigOwners.describe(configName), mixin, String.join(", ", shown.foreign()));
						ForeignMixinBreaks.record(configName, mixin, shown.foreign());
						attribute(configName, "its mixin " + mixin + " targets another mod's class that has changed ("
								+ String.join(", ", shown.foreign()) + ")");
						preflight(configName, pkg, mixin, pluginClass, classBytes, required,
								"preflight could not resolve this mixin's anchors on another mod", shown.foreign());
					} else if (shown.verdict() == MixinFit.Verdict.PARTIAL) {
						// Before reporting a PARTIAL, ask whether it is one the base MADE: an injector bound by
						// explicit descriptor to a carrier-added delegating stub whose body moved. If rebinding it to
						// the delegate makes the mixin fit, remember the plan; Mixin receives the rewritten
						// annotation from the bytecode provider.
						if (retargeted(configName, pkg, mixin, pluginClass, classBytes, required, judged, shown, resource, added,
								configMinimum, suppress, nativeView)) continue;
						// An injector Mixin rejects outright would fail the mixin it is kept in: taken out, or the mixin left out.
						MixinFit.Result kept = answerRejections(configName, pkg, mixin, pluginClass, classBytes, required, judged,
								shown, resource, added, configMinimum, false, nativeView);
						if (kept == null) {
							suppress.add(mixin);
							continue;
						}
						if (kept.verdict() == MixinFit.Verdict.FIT) continue;
						String drifted = driftedTarget(kept);
						if (drifted != null) {
							ForbricLog.warn("[Forbric/Mixin] guest mixin %s:%s targets %s, a renumbered anonymous class — on this "
									+ "base that name is a different class (%s); its injections bind to unrelated code",
									MixinConfigOwners.describe(configName), mixin, drifted, MergedBaseAnonymousDrift.describe(drifted));
						}
						suspectDrift(configName, pkg, mixin, pluginClass, classBytes, required, kept);
						notePartial(configName, mixin, kept);
						preflight(configName, pkg, mixin, pluginClass, classBytes, required, kept.reason(), kept.unresolved());
						handed(configName, pkg, mixin, judged, resource, added, nativeView, kept);
						ForbricLog.info("[Forbric/Mixin] guest mixin %s:%s applies only partially on this base "
								+ "— %s (kept; -Dforbric.mixinFit=strict drops these%s)", MixinConfigOwners.describe(configName), mixin,
								kept.reason(), rejectionNote(kept));
					}
					continue;
				}
				// An UNFIT the base MADE is asked the same question first: MoogsStructureLib's HEAD of placeEntities,
				// alone in its mixin, misses only because the carrier replaced that method, and R7 moves it there.
				if (fit.verdict() == MixinFit.Verdict.UNFIT && retargeted(configName, pkg, mixin, pluginClass, classBytes,
						required, judged, fit, resource, added, configMinimum, suppress, nativeView)) continue;
				// UNFIT means "no anchor resolves against the base", which the adapter reads as dead weight.
				// It is not dead weight when the missing member belongs to ANOTHER mod: a cross-mod compatibility mixin
				// targets a member that mod's own mixin adds at runtime. See ForeignMixinTargets for the two Physics
				// Mod cases (Sodium's SpriteCoordinateExpander.transform, Iris' VertexFormat.bindAttributesIris) that
				// this rule was silently deleting — and for why another config merely targeting the same class with
				// unrelated members does not qualify (unless -Dforbric.foreignKeep=class restores the legacy check).
				if (fit.verdict() == MixinFit.Verdict.UNFIT) {
					ClassNode parsedJudged = MixinFit.parse(judged);
					ForeignMixinTargets.Supplied supplied = ForeignMixinTargets.classLevelFallback()
							? (ForeignMixinTargets.claimedByAnotherConfig(configName, MixinFit.mixinTargets(parsedJudged), resource)
									? new ForeignMixinTargets.Supplied(null, null, null, null) : null)
							: ForeignMixinTargets.suppliesMissing(configName, parsedJudged, resource);
					if (supplied != null) {
						// Kept for the other mod's sake -- but not with an injector Mixin rejects outright, which fails it all the
						// same: taken out where it can go alone, or the mixin is left out.
						if (answerRejections(configName, pkg, mixin, pluginClass, classBytes, required, judged, fit, resource, added,
								configMinimum, true, nativeView) == null) {
							suppress.add(mixin);
							continue;
						}
						if (supplied.config() != null) {
							String simpleTarget = supplied.target().substring(supplied.target().lastIndexOf('/') + 1);
							ForbricLog.info("[Forbric/Mixin] keeping guest mixin %s:%s — %s, because %s:%s adds %s.%s "
									+ "(cross-mod compatibility layer, not dead weight)",
									MixinConfigOwners.describe(configName), mixin, fit.reason(),
									MixinConfigOwners.describe(supplied.config()), supplied.mixin(),
									simpleTarget, supplied.member());
						} else {
							ForbricLog.info("[Forbric/Mixin] keeping guest mixin %s:%s — %s, but another loaded mod's mixin "
									+ "targets the same class, so the missing member is that mod's to add (cross-mod "
									+ "compatibility layer, not dead weight)",
									MixinConfigOwners.describe(configName), mixin, fit.reason());
						}
						continue;
					}
				}
				suppress.add(mixin);
				String optional = OptionalMixinDependencies.absent(configName, MixinFit.parse(classBytes), net.forbric.api.ModPresence::isLoaded);
				if (optional != null) {
					ForbricLog.info("[Forbric/Mixin] %s:%s is an optional %s integration; that mod is absent, so the "
							+ "integration is not applicable on this boot", MixinConfigOwners.describe(configName), mixin, optional);
					continue;
				}
				ForbricLog.info("[Forbric/Mixin] auto-suppressing guest mixin %s:%s — %s on this base (%s)",
						MixinConfigOwners.describe(configName), mixin, fit.verdict(), fit.reason());
				report(MixinCompatibility.id(configName, pkg + "." + mixin), configName, pkg, mixin, pluginClass, classBytes,
						"guest mixin " + mixin + " did not fit the game and was left out",
						CompatibilityFinding.Confidence.CONFIRMED, required, List.of(fit.reason(), "kernel suppressed this mixin"));
			} catch (RuntimeException perMixin) {
				Caught.warn(perMixin, "[Forbric/Mixin] could not scan guest mixin %s:%s; it is applied unchecked",
						MixinConfigOwners.describe(configName), mixin);
			}
		}

		closeOverPinnedContracts(configName, pkg, pluginClass, loaded, suppress, resource);
		closeOverCastContracts(configName, pkg, pluginClass, loaded, suppress, named, resource, raw, origin, jars);
		for (String out : suppress) LEFT_OUT.put(pkgPath + "/" + out.replace('.', '/'), configName);
		for (String out : named) LEFT_OUT.put(pkgPath + "/" + out.replace('.', '/'), configName);
		if (!suppress.isEmpty()) {
			ForbricLog.info("[Forbric/Mixin] %s: left out %d of %d mixin(s)", MixinConfigOwners.describe(configName),
					suppress.size(), loaded.size());
		}
		return suppress;
	}

	/**
	 * Takes MixinRetarget's plan for a PARTIAL or UNFIT mixin when it leaves fewer misses and a mixin the adapter keeps
	 * ({@link MixinRetarget#adopt}): remembered for the bytecode provider, announced, and what still misses reported as a
	 * PARTIAL. False when there is none, and the caller goes on with the verdict as it was.
	 */
	private static boolean retargeted(String configName, String pkg, String mixin, String pluginClass, byte[] classBytes,
			boolean required, byte[] judged, MixinFit.Result fit, Function<String, byte[]> resource, MixinAddedMembers.View added,
			int configMinimum, List<String> suppress, NativeAbsentTargets.Context nativeView) {
		MixinRetarget.Adoption adoption = MixinRetarget.adopt(judged, fit, resource, bytes -> MixinFit.evaluate(bytes, resource,
				net.forbric.kernel.classloading.DelegationPolicy::alwaysGame, added, nativeView));
		if (adoption == null) return false;
		List<String> groups = MixinGroupConstraints.failures(MixinFit.parse(adoption.rewritten()), resource, added);
		if (!groups.isEmpty()) {
			suppress.add(mixin);
			report(MixinCompatibility.id(configName, pkg + "." + mixin), configName, pkg, mixin, pluginClass, classBytes,
					"guest mixin " + mixin + " has unsatisfiable injection group bounds after carrier retargeting",
					CompatibilityFinding.Confidence.CONFIRMED, true, groups);
			return true;
		}
		MixinFit.Result after = adoption.after();
		MixinRetarget.remember(adoption.plan());
		ForbricLog.info("[Forbric/Mixin] retargeted guest mixin %s:%s — %s; verdict %s→%s",
				MixinConfigOwners.describe(configName), mixin, adoption.plan().describe(), fit.verdict(), after.verdict());
		if (after.verdict() == MixinFit.Verdict.PARTIAL) {
			// Only the rejections the mixin already had (MixinRetarget.adopt), answered on the rewritten mixin, whose names
			// are the ones the pruner meets once the plan is applied.
			after = answerRejections(configName, pkg, mixin, pluginClass, classBytes, required, adoption.rewritten(), after,
					resource, added, configMinimum, false, nativeView);
			if (after == null) {
				suppress.add(mixin);
				return true;
			}
			if (after.verdict() == MixinFit.Verdict.FIT) return true;
			notePartial(configName, mixin, after);
			suspectDrift(configName, pkg, mixin, pluginClass, classBytes, required, after);
			preflight(configName, pkg, mixin, pluginClass, classBytes, required, after.reason(), after.unresolved());
			handed(configName, pkg, mixin, adoption.rewritten(), resource, added, nativeView, after);
			ForbricLog.info("[Forbric/Mixin] guest mixin %s:%s still applies only partially — %s%s",
					MixinConfigOwners.describe(configName), mixin, after.reason(), rejectionNote(after));
		}
		return true;
	}

	/**
	 * What a kept mixin with an injector Mixin rejects outright ({@link MixinFit.Rejection}) becomes. Kept as it was, the
	 * injector makes Mixin throw "Invalid descriptor" at the point it finds, whatever {@code require} says, which fails
	 * the mixin's application to that class (every injector still to come included) and, in a config that stays
	 * required, the game -- so the PARTIAL verdict's "keeps the handlers that bound and loses the rest" was not true of it.
	 *
	 * <p>So the injector is taken out ({@link net.forbric.kernel.transform.GuestInjectorPruner#rememberRefused}) when it
	 * can go alone -- nothing else in the mixin calls it, it is in no group, no target binds it as written -- and the
	 * mixin without it is one the adapter keeps; the verdict returned is that mixin's. Otherwise the mixin is left out
	 * whole, reported as any mixin that did not fit, and null is returned. A mixin a named kernel repair supersedes
	 * ({@link SupersededMixins}) is always left out whole: the repair does the job of all of it, and pruning would let the
	 * rest apply beside the repair. With {@code -Dforbric.guestInjectorPruner.refused=off} the mixin stays as it was.
	 *
	 * <p>Asked of every mixin the adapter keeps on its verdict: a PARTIAL one, one kept for its misses on another mod's
	 * class, a retargeted one, and an UNFIT one kept because another mod's mixin targets the same class. Not asked of a
	 * mixin kept by name ({@link MergedBaseMixinCompat#KEPT_MIXINS}, {@code -Dforbric.keepMixins}), which is handed to
	 * Mixin unjudged: whoever named it decided, and the entries are measured ones.
	 *
	 * @param judged  the mixin as Mixin will receive it before the pruner, whose handler names the pruner looks for
	 * @param claimed the mixin is kept although UNFIT, because another mod's mixin targets the same class: the pruned
	 *                mixin is kept whatever its verdict
	 * @param nativeView the owning mod's own platform, asked of the pruned mixin as of the original
	 *                ({@link NativeAbsentTargets})
	 */
	private static MixinFit.Result answerRejections(String configName, String pkg, String mixin, String pluginClass,
			byte[] classBytes, boolean required, byte[] judged, MixinFit.Result fit, Function<String, byte[]> resource,
			MixinAddedMembers.View added, int configMinimum, boolean claimed, NativeAbsentTargets.Context nativeView) {
		if (fit.rejected().isEmpty() || !"on".equals(refusedHandling())) return fit;
		String binary = pkg + "." + mixin;
		String superseded = SupersededMixins.replacementFor(binary);
		if (superseded == null && net.forbric.kernel.transform.GuestInjectorPruner.refusedEnabled()) {
			ClassNode node = MixinFit.parse(judged);
			boolean alone = true;
			List<String> handlers = new ArrayList<>();
			for (MixinFit.Rejection r : fit.rejected()) {
				alone &= r.everywhere() && net.forbric.kernel.transform.GuestInjectorPruner.prunable(node, r.handler(), r.desc());
				handlers.add(r.handler() + r.desc());
			}
			MixinFit.Result after = alone ? MixinFit.evaluate(net.forbric.kernel.transform.GuestInjectorPruner.without(judged,
					handlers), resource, net.forbric.kernel.classloading.DelegationPolicy::alwaysGame, added, nativeView) : null;
			if (after != null && (claimed || !after.shouldSuppress()) && after.rejected().isEmpty()) {
				// The plugin, the entry and the targets: what the config's plugin is asked before the loss is put on the mod.
				List<String> targets = dottedTargets(classBytes);
				for (MixinFit.Rejection r : fit.rejected()) {
					MethodNode handler = null;
					for (MethodNode m : node.methods) if (m.name.equals(r.handler()) && m.desc.equals(r.desc())) handler = m;
					net.forbric.kernel.transform.GuestInjectorPruner.rememberRefused(new net.forbric.kernel.transform
							.GuestInjectorPruner.Refused(configName, node.name, r.handler(), r.desc(), r.reason(),
							minimumOf(handler, configMinimum) >= 1, pluginClass, mixin, targets));
				}
				ForbricLog.info("[Forbric/Mixin] guest mixin %s:%s keeps %d injector(s) Mixin would reject outright, failing "
						+ "the mixin with them — %s; the kernel takes them out before Mixin reads the mixin, and the rest "
						+ "applies — verdict %s→%s", MixinConfigOwners.describe(configName), mixin, handlers.size(),
						String.join("; ", fit.rejected().stream().map(MixinFit.Rejection::reason).toList()), fit.verdict(),
						after.verdict());
				return after;
			}
		}
		List<String> reasons = fit.rejected().stream().map(MixinFit.Rejection::reason).toList();
		ForbricLog.info("[Forbric/Mixin] auto-suppressing guest mixin %s:%s — Mixin would reject %s outright and fail the "
				+ "mixin with it (%s)%s", MixinConfigOwners.describe(configName), mixin,
				String.join(", ", fit.rejected().stream().map(MixinFit.Rejection::handler).toList()), String.join("; ", reasons),
				superseded != null ? "; " + superseded : "");
		List<String> evidence = new ArrayList<>(reasons);
		evidence.add("kernel suppressed this mixin: an injector in it Mixin rejects outright");
		if (superseded != null) {
			// The kernel's measured decision, with a named repair doing the whole job: not a loss the player decides on.
			// Left out before Mixin reads the config, so nothing is lost until the target class is defined; the row is a
			// note until the repair is seen in the class the game defines, or shown not to be there.
			String detail = "the kernel leaves out its mixin " + mixin + " on this base";
			evidence.add(SUPERSEDE_PENDING);
			report(MixinCompatibility.id(configName, binary), configName, pkg, mixin, pluginClass, classBytes, detail,
					CompatibilityFinding.Confidence.SUSPECTED, false, evidence);
			SupersededMixins.awaitProofProvisionally(configName, binary, detail, evidence);
		} else {
			report(MixinCompatibility.id(configName, binary), configName, pkg, mixin, pluginClass, classBytes,
					"guest mixin " + mixin + " did not fit the game and was left out",
					CompatibilityFinding.Confidence.CONFIRMED, required, evidence);
		}
		return null;
	}

	/**
	 * {@code -Dforbric.guestInjectorPruner.refused}: {@code on} (the default) answers a rejection as
	 * {@link #answerRejections} says; {@code off} keeps the mixin as it was, in front of Mixin.
	 */
	private static String refusedHandling() {
		return "off".equalsIgnoreCase(System.getProperty(net.forbric.kernel.transform.GuestInjectorPruner.REFUSED_PROPERTY,
				"on")) ? "off" : "on";
	}

	/** What a kept PARTIAL line adds when it still carries an injector Mixin rejects: the switch is off. */
	private static String rejectionNote(MixinFit.Result kept) {
		if (kept.rejected().isEmpty()) return "";
		return "; -D" + net.forbric.kernel.transform.GuestInjectorPruner.REFUSED_PROPERTY + "=off keeps "
				+ String.join(", ", kept.rejected().stream().map(MixinFit.Rejection::handler).toList())
				+ ", which Mixin rejects outright, failing this mixin when it is applied";
	}

	/**
	 * The author's own count for an injector, as InjectionInfo reads it: an explicit {@code require}, else none inside a
	 * {@code @Group}, else the config's {@code defaultRequire} as the mod wrote it.
	 */
	private static int minimumOf(MethodNode handler, int configMinimum) {
		if (handler == null) return configMinimum;
		AnnotationNode injector = MixinFit.injectorOf(handler);
		Object declared = injector == null ? null : MixinFit.value(injector, "require");
		if (declared instanceof Number n && n.intValue() >= 0) return n.intValue();
		return MixinFit.groupOf(handler) != null ? 0 : configMinimum;
	}

	/** A bytecode preflight cannot know which targets, plugins or preceding transforms will actually run. */
	private static void preflight(String config, String pkg, String mixin, String plugin, byte[] bytes,
			boolean required, String detail, List<String> evidence) {
		report(MixinCompatibility.id(config, pkg + "." + mixin), config, pkg, mixin, plugin, bytes, detail,
				CompatibilityFinding.Confidence.SUSPECTED, required, evidence);
	}

	/**
	 * A renumbered anonymous {@code @Mixin} target, on a row of its own.
	 *
	 * <p>On the whole-mixin row it was discharged by the very evidence it is about: the final class is checked for
	 * references to each merged handler, and on a drifted target every handler binds cleanly — to the unrelated
	 * class that carries vanilla's name here. Attachment proves nothing about WHICH class, so this row stays
	 * SUSPECTED unless the mod's own plugin declines the mixin.
	 */
	private static void suspectDrift(String config, String pkg, String mixin, String plugin, byte[] bytes,
			boolean required, MixinFit.Result fit) {
		String drifted = driftedTarget(fit);
		if (drifted == null) return;
		List<String> evidence = fit.unresolved().stream().filter(r -> r.startsWith("@Mixin target ")).toList();
		report(MixinCompatibility.driftId(config, pkg + "." + mixin), config, pkg, mixin, plugin, bytes,
				"its mixin " + mixin + " targets " + drifted.replace('/', '.') + ", a renumbered anonymous class; on this "
						+ "base that name is a different class, so its injections may bind to unrelated code",
				CompatibilityFinding.Confidence.SUSPECTED, required, evidence);
	}

	/** Holds the row back for the mod's config plugin when it has one, and records it now when it does not. */
	private static void report(String id, String config, String pkg, String mixin, String plugin, byte[] bytes,
			String detail, CompatibilityFinding.Confidence confidence, boolean required, List<String> evidence) {
		report(id, config, pkg, mixin, plugin, dottedTargets(bytes), detail, confidence, required, evidence);
	}

	private static void report(String id, String config, String pkg, String mixin, String plugin, List<String> targets,
			String detail, CompatibilityFinding.Confidence confidence, boolean required, List<String> evidence) {
		if (!PluginDeclinedMixins.defer(id, config, plugin, mixin, pkg + "." + mixin, targets, detail,
				confidence, required, evidence)) {
			MixinCompatibility.recordAs(id, config, pkg + "." + mixin, detail, confidence, required, evidence);
		}
	}

	/**
	 * Puts the mixins the kernel leaves out BY NAME in the finding ledger: {@link MergedBaseMixinCompat}'s measured
	 * hand list, the pruner's whole-mixin fallback and {@code -Dforbric.suppressMixins}. Until now each was one log
	 * line, so the report said nothing about a mixin that never runs.
	 *
	 * <p>CONFIRMED, because the entry is gone from the config before Mixin reads it. Not a necessary loss on the
	 * prompt's terms: every entry is a measured decision the kernel ships, or the player's own switch, and a
	 * continue-or-quit question on every launch could change neither. The mod's own declaration is kept in the
	 * evidence, and a config plugin that would not have applied the mixin still clears it.
	 *
	 * @param sources mixin entry → where the suppression came from, as the report should name it
	 */
	static void reportNamedSuppressions(String configName, byte[] configJson, Map<String, String> sources,
			Function<String, byte[]> resource) {
		reportNamedSuppressions(configName, configJson, sources, resource, null);
	}

	/** As above, for a named entry Mixin prepares on {@code side}: one of the other side's array loses nothing here. */
	static void reportNamedSuppressions(String configName, byte[] configJson, Map<String, String> sources,
			Function<String, byte[]> resource, net.fabricmc.api.EnvType side) {
		if (sources.isEmpty()) return;
		UnmodifiableConfig config;
		try (Reader reader = new InputStreamReader(new ByteArrayInputStream(configJson), StandardCharsets.UTF_8)) {
			config = MixinConfigJson.parse(reader);
		} catch (RuntimeException | java.io.IOException notAMixinConfig) {
			Caught.warn(notAMixinConfig, "[Forbric/Mixin] could not parse mixin config %s; its named suppressions are not "
					+ "reported", configName);
			return;
		}
		String pkg = asString(config.get(List.of("package")));
		if (pkg == null || pkg.isEmpty()) return;
		String pluginClass = asString(config.get(List.of("plugin")));
		boolean required = Boolean.TRUE.equals(config.get(List.of("required")));
		java.util.Set<String> applied = appliedEntries(config, side);
		for (Map.Entry<String, String> e : sources.entrySet()) {
			String mixin = e.getKey();
			if (side != null && !applied.contains(mixin)) continue;
			List<String> targets = List.of();
			try {
				byte[] classBytes = resource.apply(pkg.replace('.', '/') + "/" + mixin.replace('.', '/') + ".class");
				if (classBytes != null) targets = dottedTargets(classBytes);
			} catch (RuntimeException unreadable) {
				// No targets means no question for the plugin, which records the row: the removal is certain.
				Caught.warn(unreadable, "[Forbric/Mixin] could not read the targets of %s:%s; its removal is reported "
						+ "without them", MixinConfigOwners.describe(configName), mixin);
			}
			String detail = "the kernel leaves out its mixin " + mixin + " on this base";
			List<String> evidence = new ArrayList<>(List.of("kernel suppressed this mixin by name", "source=" + e.getValue(),
					"config required=" + required));
			// A repair claims this mixin's whole job: nothing is lost before its target class is defined, so the row is
			// a note until the repair is seen, or shown not to be there (SupersededMixins.awaitProofProvisionally).
			boolean superseded = SupersededMixins.replacementFor(pkg + "." + mixin) != null;
			if (superseded) evidence.add(SUPERSEDE_PENDING);
			report(MixinCompatibility.id(configName, pkg + "." + mixin), configName, pkg, mixin, pluginClass, targets,
					detail, superseded ? CompatibilityFinding.Confidence.SUSPECTED : CompatibilityFinding.Confidence.CONFIRMED,
					false, evidence);
			if (superseded) SupersededMixins.awaitProofProvisionally(configName, pkg + "." + mixin, detail, evidence);
		}
	}

	/** The evidence a superseded removal carries while its repair has not been seen yet. */
	static final String SUPERSEDE_PENDING = "a kernel repair claims this mixin's whole job: a loss only once the repair's "
			+ "witness class is defined without it, resolved once it is seen there";

	/** Every {@code @Mixin} target, dotted, in declaration order — the names Mixin asks a config plugin about. */
	private static List<String> dottedTargets(byte[] mixinBytes) {
		return MixinFit.mixinTargets(MixinFit.parse(mixinBytes)).stream().map(t -> t.replace('/', '.')).toList();
	}

	/**
	 * Names a guest mixin whose target class exists only in the build of a duplicated mod the kernel did not load.
	 *
	 * <p>Such a mixin is INERT and silent: Mixin never applies a mixin whose target does not load, and that is not
	 * an error anywhere, so nothing reports it. It is not harmless when the mixin's job is to implant a duck-type
	 * interface — the code that casts to that interface is in another class, it still runs, and it throws
	 * {@code ClassCastException} whenever it is first reached. Iris' {@code MixinFluidRendererImpl} against
	 * sodium's FABRIC {@code FluidRendererImpl} is the worked example: a clean boot, every mod loaded, and a crash
	 * on the first chunk of water the moment shaders went on.
	 *
	 * <p>Only the arbitrated case is reported. A mixin targeting a class from a mod that is simply not installed
	 * is ordinary — that is what a compat mixin is — and {@link ForeignMixinTargets} already covers the case where
	 * another loaded mod contributes the member. What makes this one the kernel's to name is that the class is
	 * missing because the kernel chose between two builds, and the remedy is the kernel's own lever.
	 *
	 * <p>Membership of {@link ArbitratedAwayClasses} is the whole test, and deliberately not "the class does not
	 * resolve as a resource". The losing jar stays readable on the owned classpath — measured: the live boot
	 * still served {@code sodium.fabric.render.FluidRendererImpl}'s bytes while the loaded sodium was the
	 * NeoForge build, so a resource check was silent on the one case this was written for. The registry already
	 * means "only the build that was NOT loaded has this", which is exactly the condition.
	 *
	 * <p>CONFIRMED, since the target never loads. The finding is not {@code required}. Native Mixin only warns about a
	 * missing target class below compatibility level 17004 (fabricloader below 0.19.4, or NeoForge) or in a config
	 * that is not {@code required}; at level 17004 or above in a {@code required} config it ends the launch with an
	 * {@code InvalidMixinException}, as native Fabric Loader 0.19.5 does. The kernel serves every guest config
	 * relaxed ({@code required} false, {@link ForbricMixinService#isRelaxedConfig}), so here the mixin only warns and
	 * stays inert at every level — a documented difference from native at 17004;
	 * {@code -Dforbric.relaxGuestMixins=off} restores the native stop. Whether the build choice itself was
	 * acceptable is the arbitration's finding, not this one.
	 *
	 * @return true when this mixin was reported, so the caller skips the anchor scan that cannot say anything
	 */
	private static boolean reportTargetsArbitratedAway(String configName, String pkg, String mixin, String pluginClass,
			byte[] classBytes) {
		if (!ArbitratedAwayClasses.warningEnabled()) return false;
		for (String target : MixinFit.mixinTargets(MixinFit.parse(classBytes))) {
			ArbitratedAwayClasses.Loss loss = ArbitratedAwayClasses.lost(target.replace('/', '.'));
			if (loss == null) continue;

			String modId = MixinConfigOwners.modIdOf(configName);
			if (loss.kind() == ArbitratedAwayClasses.Kind.INDEPENDENT) {
				// Not the same mod's platform glue: the jar that was not loaded is a different mod that only shares the
				// id, so this mixin was written for a mod that is not running, and no build of its own author fixes that.
				ForbricLog.warn("[Forbric/Mixin] %s:%s cannot apply: %s. It was written for that other mod, which is not "
						+ "running, so it does nothing (native Fabric Loader 0.19.5 would stop the launch for a required config of a "
						+ "mod declaring fabricloader>=0.19.4; Forbric relaxes guest configs and only warns). Only one of two mods sharing an id can run: pick that one with "
						+ "`%s = %s` in forbric-mods.txt, or use a version of %s made for the one that loaded.",
						MixinConfigOwners.describe(configName), mixin, loss.describe(target.replace('/', '.')),
						loss.modId(), loss.loser().toString().toLowerCase(java.util.Locale.ROOT),
						modId == null ? "that mod" : modId);
				report(MixinCompatibility.id(configName, pkg + "." + mixin), configName, pkg, mixin, pluginClass, classBytes,
						"its mixin " + mixin + " targets " + target.replace('/', '.') + ", a class of " + loss.loserJar()
								+ ", a different mod that uses the id " + loss.modId() + "; this instance runs the other mod with that id, "
								+ "so this mixin was written for a mod that is not running",
						CompatibilityFinding.Confidence.CONFIRMED, false,
						List.of("target " + target.replace('/', '.') + " never loads: " + loss.describe(target.replace('/', '.')),
								"two independent mods share the id " + loss.modId() + "; " + loss.loserJar() + " is not loaded"));
				return true;
			}
			ForbricLog.warn("[Forbric/Mixin] %s:%s cannot apply: %s. A mixin whose target never loads does nothing, and "
					+ "if it implants an interface, whatever casts to that interface throws ClassCastException the first time "
					+ "it runs (native Fabric Loader 0.19.5 would stop the launch for a required config of a mod declaring "
					+ "fabricloader>=0.19.4; Forbric relaxes guest configs and only warns). Pick the other build with "
					+ "`%s = %s` in forbric-mods.txt, or install %s's %s build.",
					MixinConfigOwners.describe(configName), mixin, loss.describe(target.replace('/', '.')),
					loss.modId(), loss.loser().toString().toLowerCase(java.util.Locale.ROOT),
					modId == null ? "that mod" : modId,
					loss.winner() == null ? "matching" : loss.winner().toString());
			report(MixinCompatibility.id(configName, pkg + "." + mixin), configName, pkg, mixin, pluginClass, classBytes,
					"its mixin " + mixin + " targets " + target.replace('/', '.') + ", which only " + loss.modId()
							+ "'s " + loss.loser() + " build has, and this instance loaded the other one",
					CompatibilityFinding.Confidence.CONFIRMED, false,
					List.of("target " + target.replace('/', '.') + " never loads: " + loss.describe(target.replace('/', '.')),
							"arbitrated away with " + loss.modId() + "'s " + loss.loser() + " build"));
			return true;
		}
		return false;
	}

	/**
	 * Puts what happened on the owning mod's row — the Mods screen and load-report.txt both read
	 * {@link ModCatalog} — when the config has exactly one owner. A config nobody or more than one mod claims
	 * marks nobody: a confidently wrong name is worse than none. Only for what is not a finding of its own; a
	 * CONFIRMED finding reaches the row through the catalogue's projection.
	 */
	private static void attribute(String configName, String detail) {
		String modId = MixinConfigOwners.modIdOf(configName);
		if (modId != null) ModCatalog.mark(modId, ModCatalog.Status.DEGRADED, detail);
	}

	/** {@code -Dforbric.pinnedContracts=off} keeps a mixin that relies on a pinned mixin's interface; its calls then throw. */
	static final String PINNED_CONTRACTS_PROPERTY = "forbric.pinnedContracts";

	/**
	 * Leaves out every mixin of this config that relies on an interface only a {@link MergedBaseMixinCompat} pin
	 * implements, while that pin is in force and the target does not stand behind the interface by itself. See
	 * {@link MergedBaseMixinCompat.PinnedContract}: the pin is another mod's, dropped by name before this config is
	 * read, so {@link #closeOverCastContracts} never sees it.
	 *
	 * <p>The worked case is owo-lib's {@code MixinCreativeModeInventoryScreenMixin} with the creative pager bridge
	 * switched off: kept, it called the interface default at the tail of every {@code selectTab} and the creative
	 * inventory threw {@code AssertionError} on opening. CONFIRMED, since the kernel removes it; not necessary on its
	 * own account — the pin's row carries that.
	 */
	private static void closeOverPinnedContracts(String configName, String pkg, String pluginClass,
			Map<String, byte[]> loaded, List<String> suppress, Function<String, byte[]> resource) {
		if ("off".equalsIgnoreCase(System.getProperty(PINNED_CONTRACTS_PROPERTY, "on"))) return;
		for (MergedBaseMixinCompat.PinnedContract row : MergedBaseMixinCompat.PINNED_CONTRACTS) {
			List<String> unsupplied = null; // judged at the first mixin that relies on it: almost no config has one
			byte[] named = ByteScan.needle(row.contract());
			for (Map.Entry<String, byte[]> e : loaded.entrySet()) {
				String mixin = e.getKey();
				if (suppress.contains(mixin) || row.pin().equals(configName + ":" + mixin)) continue;
				if (!reliesOn(e.getValue(), row.contract(), named)) continue;
				if (unsupplied == null) {
					unsupplied = MergedBaseMixinCompat.pinInForce(row.pin()) ? unsuppliedOnTarget(row, resource) : List.of();
				}
				if (unsupplied.isEmpty()) break;
				suppress.add(mixin);
				String contract = row.contract().substring(row.contract().lastIndexOf('/') + 1);
				ForbricLog.info("[Forbric/Mixin] auto-suppressing guest mixin %s:%s — it relies on %s, which only the pinned "
						+ "%s implements, and %s does not implement %s itself: kept, its calls would throw AssertionError",
						MixinConfigOwners.describe(configName), mixin, contract, row.pin(),
						row.target().substring(row.target().lastIndexOf('/') + 1), String.join(", ", unsupplied));
				report(MixinCompatibility.id(configName, pkg + "." + mixin), configName, pkg, mixin, pluginClass, e.getValue(),
						"guest mixin " + mixin + " was left out: it relies on " + contract + ", which nothing implements "
								+ "on this base",
						CompatibilityFinding.Confidence.CONFIRMED, false,
						List.of("it implements, casts to or calls through " + row.contract(),
								"only " + row.pin() + " implements it, and the kernel leaves that mixin out",
								row.target().replace('/', '.') + " lacks " + String.join(", ", unsupplied)));
			}
		}
	}

	/**
	 * Whether a mixin implements, casts to or calls through {@code contract}. Each of those names the interface in the
	 * class's constant pool, so the raw bytes are asked first: this runs for every mixin of every config on every boot,
	 * and almost none of them mention it — only those few are parsed.
	 */
	static boolean reliesOn(byte[] mixin, String contract, byte[] named) {
		if (!ByteScan.contains(mixin, named)) return false;
		try {
			return MixinFit.referencesAny(MixinFit.parse(mixin), Set.of(contract));
		} catch (RuntimeException unreadable) {
			Caught.warn(unreadable, "[Forbric/Mixin] could not read a mixin that names %s; taken as not relying on it",
					contract);
			return false;
		}
	}

	/** The target's missing interface methods, as Mixin will see the target; nothing to judge when either is absent. */
	private static List<String> unsuppliedOnTarget(MergedBaseMixinCompat.PinnedContract row, Function<String, byte[]> resource) {
		byte[] target = resource.apply(row.target() + ".class");
		byte[] contract = resource.apply(row.contract() + ".class");
		if (target == null || contract == null) return List.of();
		return MixinFit.unsupplied(MixinFit.parse(contract), MixinFit.parse(target));
	}

	/**
	 * Every mixin the kernel leaves out this boot, by internal name, with the config it is listed in: what a mixin that
	 * extends one of them — listed in a config read later, or added by a config's plugin — is held to
	 * ({@link #leftOutAncestor}).
	 */
	private static final Map<String, String> LEFT_OUT = new java.util.concurrent.ConcurrentHashMap<>();

	/**
	 * Drops what a dropped mixin takes with it, until nothing new is dropped: every mixin that depends on a duck-type
	 * interface it implanted and nothing left implants, and every mixin that extends it.
	 *
	 * <p>Without this, suppressing one half of a cast contract is worse than suppressing neither. Verified live:
	 * {@code fabric-rendering-v1}'s {@code GuiRendererMixin implements GuiRendererExtensions} and is dropped as a
	 * HAZARD (it {@code @Shadow}s the orphaned {@code pictureInPictureRenderers}); its sibling
	 * {@code GameRendererMixin} does {@code checkcast GuiRendererExtensions} and resolves cleanly, so it would be
	 * kept — and would then throw {@code ClassCastException} on a path that works today.
	 *
	 * <p>What is lost is asked per target ({@link MixinFit#lostContracts}): an interface another mixin of the config still
	 * implants on the same target, or on a superclass of it, and supplies, is not lost, and implementing it is not
	 * depending on it. Before, every interface a dropped mixin declared counted as lost and every implementer of it as a
	 * dependent, so an optional compatibility mixin declaring the interface its mod's core mixin implants took the core
	 * mixin with it, and the cascade took everything casting to what the core mixin implanted — AsyncParticles lost 21
	 * of its 73 mixins, and threw {@code ClassCastException} at the first particle tick, out of a plain class.
	 *
	 * <p>That is the other half: a contract that IS lost is cast to in the mod's plain classes too, which the config's
	 * mixins call into. Once the mixins are settled, a kept mixin whose calls run into a method of the mod's own jar that
	 * casts to it or calls through it ({@link PlainReach}) goes as well, on a row naming that method and the calls that
	 * reach it; and what it implanted is then lost too, by the same rules. And Mixin applies a mixin that extends another
	 * mixin only where that one applied, so a mixin whose superclass is left out — here, by an earlier config, or by
	 * name — goes with it.
	 *
	 * <p>Each one is CONFIRMED — the kernel removed it — but not necessary on its own account: it goes only because
	 * the kernel dropped a sibling, and kept alone it would throw or be rejected. The sibling's own row carries the
	 * necessity. A mixin left out by hand ({@code -Dforbric.suppressMixins}) seeds this like one the kernel left out: it
	 * never reaches Mixin either. One a kernel repair stands in for (MergedBaseMixinCompat's list) seeds nothing here;
	 * what that repair keeps alive is its pinned contracts ({@link #closeOverPinnedContracts}).
	 */
	private static void closeOverCastContracts(String configName, String pkg, String pluginClass, Map<String, byte[]> loaded,
			List<String> suppress, List<String> named, Function<String, byte[]> resource, Function<String, byte[]> raw,
			Function<String, String> origin, Function<String, JarIndex> jars) {
		String pkgPath = pkg.replace('.', '/');
		// A mixin left out by hand alone implants nothing, as one the kernel leaves out; one a kernel repair stands in for
		// (MergedBaseMixinCompat) is held to the pinned contracts instead (closeOverPinnedContracts), as before.
		List<String> byHand = new ArrayList<>();
		for (String one : named) if (ForbricMixinService.suppressedByHandOnly(configName, one)) byHand.add(one);
		Map<String, ClassNode> nodes = new LinkedHashMap<>();
		for (Map.Entry<String, byte[]> e : loaded.entrySet()) {
			if (named.contains(e.getKey()) && !byHand.contains(e.getKey())) continue;
			try {
				nodes.put(e.getKey(), MixinFit.parse(e.getValue()));
			} catch (RuntimeException unreadable) {
				Caught.warn(unreadable, "[Forbric/Mixin] could not read guest mixin %s; it is not checked for relying on "
						+ "a suppressed mixin's interfaces", e.getKey());
			}
		}
		PlainReach reach = null;
		for (int round = 0; round <= nodes.size(); round++) {
			java.util.function.Predicate<String> leftOut = internal -> LEFT_OUT.containsKey(internal)
					|| internal.startsWith(pkgPath + "/") && leftOutHere(internal.substring(pkgPath.length() + 1), suppress, named);
			List<String> gone = new ArrayList<>(suppress);
			gone.addAll(byHand);
			List<MixinFit.LostContract> lost = MixinFit.lostContracts(nodes, gone, resource);
			Set<String> contracts = new LinkedHashSet<>();
			for (MixinFit.LostContract one : lost) contracts.add(one.contract());
			List<String> evidence = lost.stream().map(MixinFit.LostContract::describe).toList();

			List<String> added = new ArrayList<>();
			for (Map.Entry<String, ClassNode> e : nodes.entrySet()) {
				String mixin = e.getKey();
				if (gone.contains(mixin)) continue;
				ClassNode node = e.getValue();
				String parent = leftOutAncestor(node.superName, leftOut);
				if (parent != null) {
					added.add(mixin);
					reportExtends(configName, pkg, mixin, pluginClass,
							MixinFit.mixinTargets(node).stream().map(t -> t.replace('/', '.')).toList(), parent);
					continue;
				}
				if (contracts.isEmpty()) continue;
				MixinFit.LostContract partnered = null;
				for (MixinFit.LostContract one : lost) if (one.partners().contains(mixin)) partnered = one;
				if (partnered != null) {
					added.add(mixin);
					ForbricLog.info("[Forbric/Mixin] auto-suppressing guest mixin %s:%s — it implants %s on %s beside %s, which "
							+ "the kernel leaves out, and without that sibling the target lacks %s", configName, mixin,
							partnered.contract().replace('/', '.'), partnered.target().replace('/', '.'), partnered.leftOut(),
							String.join(", ", partnered.unsupplied()));
					report(MixinCompatibility.id(configName, pkg + "." + mixin), configName, pkg, mixin, pluginClass,
							loaded.get(mixin), "guest mixin " + mixin + " was left out with the sibling that supplied the interface "
									+ "it implants", CompatibilityFinding.Confidence.CONFIRMED, false,
							List.of("kernel suppressed this mixin with " + String.join(", ", gone), partnered.describe()));
					continue;
				}
				if (!MixinFit.codeReferencesAny(node, contracts)) continue;
				added.add(mixin);
				ForbricLog.info("[Forbric/Mixin] auto-suppressing guest mixin %s:%s — it casts the target to an "
						+ "interface a suppressed sibling contributes, which would ClassCastException",
						configName, mixin);
				List<String> rows = new ArrayList<>(List.of("kernel suppressed this mixin with " + String.join(", ", gone),
						"it casts to an interface one of them contributes: " + String.join(", ", contracts)));
				rows.addAll(evidence);
				report(MixinCompatibility.id(configName, pkg + "." + mixin), configName, pkg, mixin, pluginClass,
						loaded.get(mixin), "guest mixin " + mixin + " was left out with the sibling whose interface it casts to",
						CompatibilityFinding.Confidence.CONFIRMED, false, rows);
			}
			if (added.isEmpty() && !contracts.isEmpty()) {
				// The mixins themselves are settled; what is left that still reaches the lost contract does so through the
				// mod's own plain classes.
				if (reach == null) reach = new PlainReach(pkgPath, raw != null ? raw : resource, origin, jars);
				for (Map.Entry<String, ClassNode> e : nodes.entrySet()) {
					String mixin = e.getKey();
					if (gone.contains(mixin)) continue;
					PlainReach.Consumer via = reach.consumerOf(e.getValue(), contracts, leftOut);
					if (via == null) continue;
					added.add(mixin);
					ForbricLog.info("[Forbric/Mixin] auto-suppressing guest mixin %s:%s — its code reaches %s.%s, which %s %s, "
							+ "an interface nothing left in the config implants", configName, mixin, via.plain().replace('/', '.'),
							via.method(), via.how(), via.contract().replace('/', '.'));
					List<String> rows = new ArrayList<>(List.of("kernel suppressed this mixin with " + String.join(", ", gone),
							"its code reaches the mod's plain class " + via.plain().replace('/', '.') + ": " + via.describe()));
					rows.addAll(evidence);
					report(MixinCompatibility.id(configName, pkg + "." + mixin), configName, pkg, mixin, pluginClass,
							loaded.get(mixin), "guest mixin " + mixin + " was left out: its code reaches "
									+ via.plain().replace('/', '.') + "." + via.method() + ", which " + via.how()
									+ " an interface a suppressed sibling implanted",
							CompatibilityFinding.Confidence.CONFIRMED, false, rows);
				}
			}
			if (added.isEmpty()) return;
			suppress.addAll(added);
		}
	}

	private static boolean leftOutHere(String entry, List<String> suppress, List<String> named) {
		String dotted = entry.replace('/', '.');
		return suppress.contains(dotted) || named.contains(dotted);
	}

	/**
	 * {@code superName} when {@code leftOut} names it, else null: the mixin this one extends, left out. Only the direct
	 * superclass is asked, and nothing is read: a chain of mixins is followed a link at a time, as each one left out joins
	 * what the next is asked against (the closure's next round, {@link #LEFT_OUT} for a later config or plugin answer).
	 */
	private static String leftOutAncestor(String superName, java.util.function.Predicate<String> leftOut) {
		return superName != null && leftOut.test(superName) ? superName : null;
	}

	/** The row and the line of a mixin left out because the mixin it extends is; {@code targets} dotted. */
	private static void reportExtends(String configName, String pkg, String mixin, String pluginClass, List<String> targets,
			String parent) {
		ForbricLog.info("[Forbric/Mixin] auto-suppressing guest mixin %s:%s — it extends %s, which the kernel leaves out, and "
				+ "Mixin applies a mixin only where the mixin it extends applies", MixinConfigOwners.describe(configName), mixin,
				parent.replace('/', '.'));
		report(MixinCompatibility.id(configName, pkg + "." + mixin), configName, pkg, mixin, pluginClass, targets,
				"guest mixin " + mixin + " was left out with the mixin it extends", CompatibilityFinding.Confidence.CONFIRMED, false,
				List.of("it extends " + parent.replace('/', '.') + ", which the kernel leaves out",
						"Mixin applies a mixin that extends another only where that one applied"));
	}

	/**
	 * What one jar's classes construct: each class's superclass, and for each class the classes whose code constructs it
	 * ({@code new}, or a constructor reference). Read from the jar's raw bytes once, and only when a cast contract is
	 * really lost and a mixin's calls are being followed ({@link PlainReach}).
	 */
	public record JarIndex(Map<String, String> superclasses, Map<String, Set<String>> constructedBy) {
		/**
		 * Whether {@code cls} has at least one construction in the jar, counting its subclasses', and every one is in a
		 * class {@code leftOut} names. False when nothing in the jar constructs it: something outside the jar's code
		 * (reflection, a serializer) may.
		 */
		public boolean onlyConstructedBy(String cls, java.util.function.Predicate<String> leftOut) {
			boolean any = false;
			for (Map.Entry<String, Set<String>> e : constructedBy.entrySet()) {
				if (!extendsOrIs(e.getKey(), cls)) continue;
				for (String by : e.getValue()) {
					if (!leftOut.test(by)) return false;
					any = true;
				}
			}
			return any;
		}

		private boolean extendsOrIs(String cls, String ancestor) {
			for (int hops = 0; cls != null && hops < 64; hops++) {
				if (cls.equals(ancestor)) return true;
				cls = superclasses.get(cls);
			}
			return false;
		}

		/** The index of {@code classes}, class bytes by any key; an entry that cannot be read is left out of it. */
		public static JarIndex of(Iterable<byte[]> classes) {
			Map<String, String> supers = new java.util.HashMap<>();
			Map<String, Set<String>> by = new java.util.HashMap<>();
			for (byte[] bytes : classes) {
				try {
					ClassNode node = new ClassNode();
					new ClassReader(bytes).accept(node, ClassReader.SKIP_DEBUG | ClassReader.SKIP_FRAMES);
					if (node.superName != null) supers.put(node.name, node.superName);
					if (node.methods == null) continue;
					for (MethodNode m : node.methods) {
						if (m.instructions == null) continue;
						for (org.objectweb.asm.tree.AbstractInsnNode insn : m.instructions) {
							if (insn.getOpcode() == Opcodes.NEW) {
								by.computeIfAbsent(((org.objectweb.asm.tree.TypeInsnNode) insn).desc, k -> new LinkedHashSet<>()).add(node.name);
							} else if (insn instanceof org.objectweb.asm.tree.InvokeDynamicInsnNode indy && indy.bsmArgs != null) {
								for (Object arg : indy.bsmArgs) {
									if (arg instanceof org.objectweb.asm.Handle h && h.getTag() == Opcodes.H_NEWINVOKESPECIAL) {
										by.computeIfAbsent(h.getOwner(), k -> new LinkedHashSet<>()).add(node.name);
									}
								}
							}
						}
					}
				} catch (RuntimeException unreadable) {
					Caught.warn(unreadable, "[Forbric/Mixin] could not read a class while indexing what a jar constructs; "
							+ "it is left out of the index");
				}
			}
			return new JarIndex(supers, by);
		}
	}

	/**
	 * What a config's mixins run of the mod's own plain classes, call by call: the methods their code calls, then what
	 * those call, {@value #DEPTH} calls deep, {@value #CLASS_LIMIT} classes read for a config and {@value #METHOD_LIMIT}
	 * methods followed from each mixin. A method's code consumes a lost contract only where it would throw without it — a {@code checkcast} to the
	 * interface, or an {@code invokeinterface} through it — and not in a method that also tests {@code instanceof} it,
	 * which is how a guarded cast compiles. Naming the interface in a descriptor, testing for it, or casting to it in a
	 * method of the same class the mixin never calls is no consumption: the walk follows calls, not class references.
	 *
	 * <p>A plain class here is one the resources serve from the jar the config's mixins come from ({@code origin}), that
	 * is neither in the config's mixin package nor the game's or the kernel's ({@link
	 * net.forbric.kernel.classloading.DelegationPolicy}): a library the mod nests, or another mod, is not this mod's
	 * consumer. A call is followed to the method it resolves to — declared by its owner or inherited from a plain
	 * superclass of it — not to overrides in subclasses, and an interface method is not followed: both may miss a
	 * consumer, which keeps the mixin, as before this walk existed. An instance method of a class whose every
	 * construction in the jar ({@link JarIndex}), its subclasses' included, is in a mixin the kernel leaves out is not
	 * followed either: no instance of it can exist to run it (PlayerAnimationLib: the animation manager only the
	 * left-out entity mixin creates calls through that mixin's interface; a renderer mixin calling the manager gets it
	 * from a getter that answers null). A class nothing in the jar visibly constructs is followed: reflection or a
	 * serializer may. Read only when a contract is really lost, which
	 * after the per-target rule is rare; raw bytes, so nothing of the transform chain runs early. A class that cannot be
	 * read is no consumer.
	 */
	private static final class PlainReach {
		private static final int DEPTH = 4;
		private static final int CLASS_LIMIT = 512;
		private static final int METHOD_LIMIT = 1024;

		/** {@code how} {@code contract} in {@code plain.method}, reached along {@code path} ({@code Class.method} steps). */
		record Consumer(String plain, String method, String contract, String how, List<String> path) {
			String describe() {
				return String.join(" → ", path) + ", where " + plain.replace('/', '.') + "." + method + " " + how + " "
						+ contract.replace('/', '.');
			}
		}

		/** A call: {@code owner.name desc}; {@code instance} unless it is a static one. */
		private record Call(String owner, String name, String desc, boolean instance) {
			String step() {
				return owner.substring(owner.lastIndexOf('/') + 1) + "." + name;
			}
		}

		private final String mixinPackage;
		private final Function<String, byte[]> read;
		private final Function<String, String> origin;
		private final Function<String, JarIndex> jars;
		private final Map<String, JarIndex> indexes = new java.util.HashMap<>();
		private final Map<String, ClassNode> nodes = new java.util.HashMap<>();
		private final Map<String, String> origins = new java.util.HashMap<>();

		PlainReach(String mixinPackage, Function<String, byte[]> read, Function<String, String> origin,
				Function<String, JarIndex> jars) {
			this.mixinPackage = mixinPackage + "/";
			this.read = read;
			this.origin = origin;
			this.jars = jars;
		}

		/** The first method of a plain class that {@code from}'s code calls into and that consumes one of {@code contracts}. */
		Consumer consumerOf(ClassNode from, Set<String> contracts, java.util.function.Predicate<String> leftOut) {
			String home = originOf(from.name);
			JarIndex index = indexOf(home);
			int methodsRead = 0;
			Map<Call, Call> parent = new LinkedHashMap<>();
			Map<Call, String> entry = new java.util.HashMap<>();
			List<Call> frontier = new ArrayList<>();
			if (from.methods == null) return null;
			for (MethodNode m : from.methods) {
				for (Call call : calls(m)) {
					if (!plain(call.owner(), contracts, home) || parent.containsKey(call)) continue;
					parent.put(call, null);
					entry.put(call, from.name.substring(from.name.lastIndexOf('/') + 1) + "." + m.name);
					frontier.add(call);
				}
			}
			for (int depth = 1; depth <= DEPTH && !frontier.isEmpty(); depth++) {
				List<Call> next = new ArrayList<>();
				for (Call call : frontier) {
					if (methodsRead >= METHOD_LIMIT) return null;
					if (call.instance() && index != null && index.onlyConstructedBy(call.owner(), leftOut)) continue;
					Resolved resolved = resolve(call, contracts, home);
					if (resolved == null) continue;
					methodsRead++;
					String[] how = consumes(resolved.method(), contracts);
					if (how != null) {
						List<String> path = new ArrayList<>();
						Call root = call;
						for (Call c = call; c != null; c = parent.get(c)) {
							path.add(0, c.step());
							root = c;
						}
						path.add(0, entry.get(root));
						return new Consumer(resolved.owner(), resolved.method().name, how[1], how[0], path);
					}
					if (depth == DEPTH) continue;
					for (Call onward : calls(resolved.method())) {
						if (!plain(onward.owner(), contracts, home) || parent.containsKey(onward)) continue;
						parent.put(onward, call);
						next.add(onward);
					}
				}
				frontier = next;
			}
			return null;
		}

		private record Resolved(String owner, MethodNode method) { }

		/** The method {@code call} runs: declared with a body by its owner, or by the nearest plain superclass; else null. */
		private Resolved resolve(Call call, Set<String> contracts, String home) {
			String cls = call.owner();
			for (int hops = 0; cls != null && hops < 16 && plain(cls, contracts, home); hops++) {
				ClassNode node = node(cls);
				if (node == null || (node.access & Opcodes.ACC_INTERFACE) != 0) return null;
				if (node.methods != null) {
					for (MethodNode m : node.methods) {
						if (!m.name.equals(call.name()) || !m.desc.equals(call.desc())) continue;
						return m.instructions == null || m.instructions.size() == 0 ? null : new Resolved(cls, m);
					}
				}
				if ("<init>".equals(call.name())) return null;
				cls = node.superName;
			}
			return null;
		}

		/** {@code {how, contract}} where {@code m} would throw without one of {@code contracts}, or null. */
		private static String[] consumes(MethodNode m, Set<String> contracts) {
			Set<String> tested = new LinkedHashSet<>();
			for (org.objectweb.asm.tree.AbstractInsnNode insn : m.instructions) {
				if (insn.getOpcode() == Opcodes.INSTANCEOF) tested.add(((org.objectweb.asm.tree.TypeInsnNode) insn).desc);
			}
			for (org.objectweb.asm.tree.AbstractInsnNode insn : m.instructions) {
				if (insn.getOpcode() == Opcodes.CHECKCAST) {
					String to = ((org.objectweb.asm.tree.TypeInsnNode) insn).desc;
					if (contracts.contains(to) && !tested.contains(to)) return new String[] {"casts to", to};
				} else if (insn.getOpcode() == Opcodes.INVOKEINTERFACE) {
					String through = ((org.objectweb.asm.tree.MethodInsnNode) insn).owner;
					if (contracts.contains(through) && !tested.contains(through)) return new String[] {"calls through", through};
				}
			}
			return null;
		}

		/** Every method {@code m}'s code calls, or hands out as a method reference. */
		private static List<Call> calls(MethodNode m) {
			List<Call> out = new ArrayList<>();
			if (m.instructions == null) return out;
			for (org.objectweb.asm.tree.AbstractInsnNode insn : m.instructions) {
				if (insn instanceof org.objectweb.asm.tree.MethodInsnNode mi) {
					out.add(new Call(mi.owner, mi.name, mi.desc, mi.getOpcode() != Opcodes.INVOKESTATIC));
				}
				else if (insn instanceof org.objectweb.asm.tree.InvokeDynamicInsnNode indy && indy.bsmArgs != null) {
					for (Object arg : indy.bsmArgs) {
						if (arg instanceof org.objectweb.asm.Handle h && h.getTag() >= Opcodes.H_INVOKEVIRTUAL) {
							out.add(new Call(h.getOwner(), h.getName(), h.getDesc(), h.getTag() != Opcodes.H_INVOKESTATIC));
						}
					}
				}
			}
			return out;
		}

		private boolean plain(String cls, Set<String> contracts, String home) {
			if (cls == null || cls.startsWith(mixinPackage) || contracts.contains(cls) || cls.startsWith("[")) return false;
			String dotted = cls.replace('/', '.');
			if (net.forbric.kernel.classloading.DelegationPolicy.alwaysGame(dotted)
					|| net.forbric.kernel.classloading.DelegationPolicy.alwaysParent(dotted)) return false;
			return home == null || home.equals(originOf(cls));
		}

		/** The index of the jar {@code home} names, read once; null when there is none. */
		private JarIndex indexOf(String home) {
			if (home == null || jars == null) return null;
			if (indexes.containsKey(home)) return indexes.get(home);
			JarIndex index = null;
			try {
				index = jars.apply(home);
			} catch (RuntimeException unreadable) {
				Caught.warn(unreadable, "[Forbric/Mixin] could not index %s; every instance call into it is followed", home);
			}
			indexes.put(home, index);
			return index;
		}

		/** Where {@code cls} is served from, or null when unseen or no {@code origin} was given. */
		private String originOf(String cls) {
			if (origin == null) return null;
			if (origins.containsKey(cls)) return origins.get(cls);
			String where = null;
			try {
				where = origin.apply(cls + ".class");
			} catch (RuntimeException unseen) {
				Caught.warn(unseen, "[Forbric/Mixin] could not tell where %s is served from; it is not followed for a lost cast "
						+ "contract", cls);
			}
			origins.put(cls, where);
			return where;
		}

		private ClassNode node(String cls) {
			if (nodes.containsKey(cls)) return nodes.get(cls);
			ClassNode node = null;
			if (nodes.size() < CLASS_LIMIT) {
				try {
					byte[] bytes = read.apply(cls + ".class");
					if (bytes != null) node = MixinFit.parse(bytes);
				} catch (RuntimeException unreadable) {
					Caught.warn(unreadable, "[Forbric/Mixin] could not read %s; it is not followed for a lost cast contract", cls);
				}
			}
			nodes.put(cls, node);
			return node;
		}
	}

    private static byte[] adaptedSourceProtocols(byte[] bytes,Function<String,byte[]> resource) {
        ClassNode node=MixinFit.parse(bytes);
        int changed=FabricRegistryInitializationMixinAdapter.adapt(node,n->{byte[] b=resource.apply(n+".class");return b==null?null:MixinFit.parse(b);});
        changed+=FabricRegistryLoaderMixinAdapter.adapt(node,n->{byte[] b=resource.apply(n+".class");return b==null?null:MixinFit.parse(b);});
        changed+=FabricCreativePagerMixinAdapter.adapt(node,n->{byte[] b=resource.apply(n+".class");return b==null?null:MixinFit.parse(b);});
        if(changed==0)return bytes;
        org.objectweb.asm.ClassWriter writer=new org.objectweb.asm.ClassWriter(0);node.accept(writer);return writer.toByteArray();
    }

	/** The drifted anonymous target a PARTIAL verdict names, or null. */
	private static String driftedTarget(MixinFit.Result fit) {
		for (String reason : fit.unresolved()) {
			if (!reason.startsWith("@Mixin target ")) continue;
			for (String name : MergedBaseAnonymousDrift.RELOCATED.keySet()) if (reason.contains(name.substring(name.lastIndexOf('/') + 1) + " is not")) return name;
			for (String name : MergedBaseAnonymousDrift.RESHAPED) if (reason.contains(name.substring(name.lastIndexOf('/') + 1) + " is not")) return name;
		}
		return null;
	}

	/**
	 * A mixin whose only members are {@code @Accessor}/{@code @Invoker} methods and which declares no fields. Such a
	 * mixin injects no behaviour; keeping it registered lets code that casts the target to its generated interface
	 * keep working, so it is never suppressed.
	 */
	private static boolean isPureAccessorMixin(byte[] classBytes) {
		ClassNode node = new ClassNode();
		new ClassReader(classBytes).accept(node, ClassReader.SKIP_CODE | ClassReader.SKIP_DEBUG | ClassReader.SKIP_FRAMES);
		if (node.fields != null && !node.fields.isEmpty()) return false;

		boolean sawAccessor = false;
		if (node.methods != null) {
			for (MethodNode m : node.methods) {
				if (m.name.startsWith("<")) continue;
				if ((m.access & Opcodes.ACC_SYNTHETIC) != 0) continue;
				if (!hasAnnotation(m.visibleAnnotations, ACCESSOR_DESC) && !hasAnnotation(m.invisibleAnnotations, ACCESSOR_DESC)
						&& !hasAnnotation(m.visibleAnnotations, INVOKER_DESC)
						&& !hasAnnotation(m.invisibleAnnotations, INVOKER_DESC)) {
					return false;
				}
				sawAccessor = true;
			}
		}
		return sawAccessor;
	}

	/**
	 * Whether {@code configName:mixin} is on the never-auto-suppress list — {@link MergedBaseMixinCompat#KEPT_MIXINS}
	 * plus anything named by {@code -Dforbric.keepMixins} (csv of {@code <config>:<MixinEntry>}).
	 *
	 * <p>These are mixins that target an owned class but ALSO contribute a duck-type interface the mod casts the
	 * target to, so suppressing them converts a dropped feature into a {@code ClassCastException}. See
	 * {@link MergedBaseMixinCompat#KEPT_MIXINS} for why this is a measured hand list and not the obvious
	 * "keep everything that implements an interface" rule.
	 */
	private static boolean isExplicitlyKept(String configName, String mixin) {
		String entry = configName + ":" + mixin;


		String csv = System.getProperty("forbric.keepMixins");
		if (csv == null || csv.isEmpty()) return false;

		for (String raw : csv.split(",")) {
			if (entry.equals(raw.trim())) return true;
		}
		return false;
	}

	private static boolean hasAnnotation(List<AnnotationNode> annotations, String desc) {
		if (annotations == null) return false;
		for (AnnotationNode a : annotations) {
			if (desc.equals(a.desc)) return true;
		}
		return false;
	}

	private static void addMixinEntries(Object value, Set<String> out) {
		if (!(value instanceof List<?> list)) return;
		for (Object element : list) {
			if (element instanceof String s && !s.isBlank()) out.add(s.trim());
		}
	}

	private static String asString(Object value) {
		return value == null ? null : value.toString();
	}

	/**
	 * What discovery read from the manifest of the one mod that declares {@code configName} — the same mod, of the same
	 * platform, not another one answering to its id as an alias — or null when that is not known.
	 */
	static net.forbric.api.DiscoveredMod declaringMod(String configName, net.forbric.api.Ecosystem platform) {
		String modId = MixinConfigOwners.modIdOf(configName);
		net.forbric.api.DiscoveredMod mod = modId == null ? null : net.forbric.api.ModPresence.metadata(modId);
		return mod != null && modId.equals(mod.getId()) && mod.getEcosystem() == platform ? mod : null;
	}

	/**
	 * How many injections the config's {@code injectors.defaultRequire} makes native Mixin require of an injector that
	 * names no {@code require} of its own and is in no {@code @Group} — read here, from the bytes the mod shipped, because
	 * the relaxation rewrites it to 0 before Mixin sees it. 0 when the config does not say, Mixin's default.
	 *
	 * <p>Any value the mod wrote below 0 is 0 too, not an unknown. Mixin fails an injector only on a count above 0 that
	 * finds no target ({@code TargetSelectors.validate}) or on fewer injections than the count
	 * ({@code InjectionInfo.postInject}), so the {@code "defaultRequire": -1} mods write to say "my injectors may find
	 * nothing" requires exactly nothing — and {@code MixinConfig.InjectorOptions.mergeFrom} replaces only a 0 with the
	 * parent's, so that -1 stands in a child config as well. Read as an unknown, it made every compatibility injector
	 * aimed at another mod's added method a loss the base never caused, and marked the mod DEGRADED when that mod was
	 * not installed.
	 *
	 * <p>{@link NativeAbsentTargets#UNKNOWN_DEFAULT_REQUIRE} only when the count cannot be known: a value that is not a
	 * number, or a 0 — written or by omission — in a config with a {@code parent}, which may supply another. An unknown
	 * requirement never counts as none.
	 */
	static int declaredDefaultRequire(UnmodifiableConfig config) {
		Object declared;
		try {
			declared = config.get(List.of("injectors", "defaultRequire"));
		} catch (RuntimeException notAnObject) {
			Caught.expected(notAnObject);
			return NativeAbsentTargets.UNKNOWN_DEFAULT_REQUIRE;
		}
		if (declared != null && !(declared instanceof Number)) return NativeAbsentTargets.UNKNOWN_DEFAULT_REQUIRE;
		int value = declared == null ? 0 : ((Number) declared).intValue();
		if (value == 0 && config.get(List.of("parent")) != null) return NativeAbsentTargets.UNKNOWN_DEFAULT_REQUIRE;
		return Math.max(0, value);
	}
}
