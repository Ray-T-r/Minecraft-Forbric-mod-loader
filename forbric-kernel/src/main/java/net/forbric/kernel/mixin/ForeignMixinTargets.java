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
import java.util.IdentityHashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Function;

import com.electronwill.nightconfig.core.UnmodifiableConfig;
import org.objectweb.asm.Opcodes;
import org.objectweb.asm.tree.AnnotationNode;
import org.objectweb.asm.tree.ClassNode;
import org.objectweb.asm.tree.MethodNode;

import net.forbric.kernel.util.Caught;
import net.forbric.kernel.util.ForbricLog;

/**
 * Which base classes a mixin config OTHER than the one being judged also targets.
 *
 * <p>{@link MixinFit} resolves a guest mixin's anchors against the BASE, and {@link KernelGuestMixinAdapter}
 * drops the mixin when none of them resolve ({@link MixinFit.Verdict#UNFIT}) on the reasoning that it "was going to
 * be dead weight". That reasoning has one blind spot, and it is exactly the inter-mod compatibility layer: a mixin
 * may deliberately target a member that <em>another mod's mixin adds at runtime</em>, which is not in the game
 * base and never will be.
 *
 * <p>Measured, with Physics Mod on a Sodium + Iris instance — the two mixins it needs to integrate with them are the
 * two the adapter dropped:
 * <ul>
 *   <li>{@code physicsmod.mixins.json:sodium.MixinVertexTransform} injects
 *       {@code SpriteCoordinateExpander.transform}, which <b>Sodium</b> adds via its own
 *       {@code SpriteCoordinateExpanderMixin} (that mixin also makes the class implement {@code VertexBufferWriter}).
 *   <li>{@code physicsmod.mixins.json:liquid.MixinProgramManager} injects {@code VertexFormat.bindAttributesIris},
 *       which <b>Iris</b> adds via its {@code MixinVertexFormat}.
 * </ul>
 * Neither member exists in the game base, so every anchor failed to resolve, both were auto-suppressed, and
 * Physics Mod lost its Sodium and Iris rendering integration silently — no error, just no effects.
 *
 * <p>So the adapter asks this class first ({@link #suppliesMissing}): does some other registered config's mixin
 * actually add a member to that target that satisfies one of this mixin's anchors (an injector selector, an
 * {@code @Overwrite}, or an {@code @Accessor}/{@code @Invoker})? Asking only whether another config targets the same
 * class ({@link #claimedByAnotherConfig}, kept as the {@code -Dforbric.foreignKeep=class} fallback) was too coarse:
 * an UNFIT mixin whose target happened to be mixed into by any unrelated mod flipped from suppressed ({@code CONFIRMED},
 * {@code DEGRADED}) to kept ({@code SUSPECTED}, {@code OK}) purely based on which other mods were installed.
 *
 * <p>The member index lives in {@link MixinAddedMembers} and is built once, lazily — only when needed — reading each
 * config's mixin classes through the same resolver the adapter already uses.
 */
public final class ForeignMixinTargets {
	/** {@code -Dforbric.foreignKeep=class} falls back to the legacy class-level {@link #claimedByAnotherConfig} rule. */
	public static final String PROPERTY = "forbric.foreignKeep";
	private static final String OVERWRITE_DESC = "Lorg/spongepowered/asm/mixin/Overwrite;";

	private static volatile Map<String, Set<String>> index;

	/**
	 * A member another registered config's mixin adds to {@code target} that satisfies an anchor of the asking mixin.
	 *
	 * @param target internal name of the target class
	 * @param member the added member ({@code name + desc} for a method, {@code name + ":" + desc} for a field)
	 * @param config the registered config whose mixin adds it
	 * @param mixin  the entry name of that mixin inside {@code config}
	 */
	public record Supplied(String target, String member, String config, String mixin) {
	}

	private ForeignMixinTargets() {
	}

	static boolean classLevelFallback() {
		return "class".equalsIgnoreCase(System.getProperty(PROPERTY, "member"));
	}

	/** Forgets the built indexes. For tests, which register different config sets in one JVM. */
	static void reset() {
		index = null;
		MixinAddedMembers.reset();
	}

	/**
	 * Whether another registered config's mixin (applied on this side) adds a member to one of {@code mixin}'s targets
	 * that satisfies an anchor of {@code mixin} — regardless of priority or registration order, since Mixin runs every
	 * mixin's {@code MAIN} pass before {@code PREINJECT} and {@code INJECT}.
	 *
	 * <p>Checks injector {@code method} selectors (matched by {@link MixinTargetSelectors}: bare names, descriptors,
	 * owner prefixes, patterns and quantifiers), {@code @Overwrite} methods (own name or aliases, exact descriptor),
	 * and {@code @Accessor}/{@code @Invoker} members (exact or unique case-insensitive name, exact descriptor). Does
	 * not match {@code @Shadow} (which is order-sensitive and already handled by {@link MixinAddedMembers#before} in
	 * {@link MixinFit}).
	 *
	 * @return the first foreign-added member that satisfies an anchor of {@code mixin}, or {@code null} when none does
	 */
	public static Supplied suppliesMissing(String configName, ClassNode mixin, Function<String, byte[]> resource) {
		if (mixin == null || resource == null) return null;
		List<String> declaredTargets = MixinFit.mixinTargets(mixin);
		if (declaredTargets.isEmpty() || mixin.methods == null || mixin.methods.isEmpty()) return null;

		Set<String> targets = new LinkedHashSet<>();
		for (String declared : declaredTargets) {
			targets.add(declared);
			String moved = MixinAnonymousRetarget.home(mixin.name, declared, name -> resource.apply(name + ".class") != null);
			if (moved != null) targets.add(moved);
		}

		for (String target : targets) {
			List<MixinAddedMembers.Added> added = MixinAddedMembers.addedByOtherConfigs(configName, target, resource);
			if (added.isEmpty()) continue;
			Supplied match = matchAnchors(mixin, target, added);
			if (match != null) return match;
		}
		return null;
	}

	private static Supplied matchAnchors(ClassNode mixin, String target, List<MixinAddedMembers.Added> added) {
		ClassNode syntheticTarget = null;
		Map<MethodNode, MixinAddedMembers.Added> methodOwners = null;

		for (MethodNode m : mixin.methods) {
			if (m.name.startsWith("<")) continue;

			AnnotationNode overwrite = MixinFit.annotation(m, OVERWRITE_DESC);
			if (overwrite != null) {
				for (String name : MixinFit.memberNames(m.name, overwrite, false)) {
					for (MixinAddedMembers.Added a : added) {
						if (!a.field() && a.name().equals(name) && a.desc().equals(m.desc)) {
							return new Supplied(target, a.name() + a.desc(), a.by().config(), a.by().entry());
						}
					}
				}
				continue;
			}

			MixinFit.Member accessor = MixinFit.accessorTarget(m);
			if (accessor != null) {
				MixinAddedMembers.Added match = matchAccessor(added, true, accessor.name(), accessor.desc());
				if (match != null) {
					return new Supplied(target, match.name() + ":" + match.desc(), match.by().config(), match.by().entry());
				}
				continue;
			}

			MixinFit.Member invoker = MixinFit.invokerTarget(m);
			if (invoker != null) {
				MixinAddedMembers.Added match = matchAccessor(added, false, invoker.name(), invoker.desc());
				if (match != null) {
					return new Supplied(target, match.name() + match.desc(), match.by().config(), match.by().entry());
				}
				continue;
			}

			AnnotationNode injector = MixinFit.injectorOf(m);
			if (injector == null) continue;
			List<String> selectors = MixinFit.stringList(MixinFit.value(injector, "method"));
			if (selectors.isEmpty()) continue;

			if (syntheticTarget == null) {
				syntheticTarget = new ClassNode();
				syntheticTarget.name = target;
				syntheticTarget.methods = new ArrayList<>();
				methodOwners = new IdentityHashMap<>();
				for (MixinAddedMembers.Added a : added) {
					if (a.field()) continue;
					MethodNode syntheticMethod = new MethodNode(0, a.name(), a.desc(), null, null);
					syntheticTarget.methods.add(syntheticMethod);
					methodOwners.put(syntheticMethod, a);
				}
			}
			if (syntheticTarget.methods.isEmpty()) continue;

			boolean staticHandler = (m.access & Opcodes.ACC_STATIC) != 0;
			for (String selector : selectors) {
				if (selector == null || selector.isBlank() || MixinTargetSelectors.unmodelled(selector)) continue;
				List<MethodNode> bound = MixinTargetSelectors.bound(List.of(selector), syntheticTarget, staticHandler);
				if (bound != null && !bound.isEmpty()) {
					MixinAddedMembers.Added match = methodOwners.get(bound.getFirst());
					return new Supplied(target, match.name() + match.desc(), match.by().config(), match.by().entry());
				}
			}
		}
		return null;
	}

	/** Matches an {@code @Accessor}/{@code @Invoker} target as {@link MixinFit} does: exact name, else unique ignoring case. */
	private static MixinAddedMembers.Added matchAccessor(List<MixinAddedMembers.Added> added, boolean field,
			String name, String desc) {
		MixinAddedMembers.Added ignoreCase = null;
		int ignoreCaseCount = 0;
		for (MixinAddedMembers.Added a : added) {
			if (a.field() != field || !a.desc().equals(desc)) continue;
			if (a.name().equals(name)) return a;
			if (a.name().equalsIgnoreCase(name)) {
				ignoreCase = a;
				ignoreCaseCount++;
			}
		}
		return ignoreCaseCount == 1 ? ignoreCase : null;
	}

	/**
	 * Whether any config other than {@code configName} mixes into one of {@code targets} (internal names).
	 * Kept as the {@code -Dforbric.foreignKeep=class} fallback; the default member-level check is
	 * {@link #suppliesMissing}.
	 *
	 * @param resource resolves a resource path — a config name, or {@code some/pkg/Name.class} — to its bytes
	 */
	public static boolean claimedByAnotherConfig(String configName, List<String> targets,
			Function<String, byte[]> resource) {
		if (targets == null || targets.isEmpty()) return false;

		Map<String, Set<String>> byTarget = index(resource);
		for (String target : targets) {
			Set<String> owners = byTarget.get(target);
			if (owners == null) continue;
			for (String owner : owners) {
				if (!owner.equals(configName)) return true;
			}
		}
		return false;
	}

	private static Map<String, Set<String>> index(Function<String, byte[]> resource) {
		Map<String, Set<String>> built = index;
		if (built != null) return built;

		synchronized (ForeignMixinTargets.class) {
			if (index != null) return index;

			Map<String, Set<String>> byTarget = new LinkedHashMap<>();
			int configs = 0;
			for (String config : ForbricMixinService.registeredConfigNames()) {
				byte[] json = resource.apply(config);
				if (json == null) continue;
				configs++;
				for (String target : targetsOf(config, json, resource)) {
					byTarget.computeIfAbsent(target, k -> new LinkedHashSet<>()).add(config);
				}
			}

			ForbricLog.debug("[Forbric/Mixin] indexed %d mixin config(s) covering %d target class(es) — used to tell a "
					+ "cross-mod compatibility mixin from genuine dead weight", configs, byTarget.size());
			index = byTarget;
			return byTarget;
		}
	}

	/** A mixin a registered config declares for this side: its class as its jar has it, the config, and its entry there. */
	public record Registered(ClassNode mixin, String config, String entry) {
	}

	/**
	 * Every mixin, as its jar has it, that a registered config declares for this side: what {@link NativeCallInlining}
	 * reads as the other mixins a call it would put back may belong to, before their configs are planned. Each config is
	 * read through {@code configJson} — the JSON as Mixin was served it, so a mixin the kernel already dropped is not
	 * listed — and each mixin class through {@code resource}. Best-effort, as the index: an unreadable config or mixin is
	 * skipped. Whether a listed mixin is still applied (a config served later may drop it) is the caller's to ask.
	 */
	public static List<Registered> registeredMixins(Function<String, byte[]> configJson, Function<String, byte[]> resource) {
		List<Registered> mixins = new ArrayList<>();
		for (String config : ForbricMixinService.registeredConfigNames()) {
			byte[] json = configJson.apply(config);
			if (json != null) mixinsOf(config, json, resource, (entry, mixin) -> mixins.add(new Registered(mixin, config, entry)));
		}
		return mixins;
	}

	/** The entries one config's JSON declares for this side (empty when it is not a mixin config). */
	public static Set<String> declaredEntries(String name, byte[] configJson) {
		UnmodifiableConfig config = parse(name, configJson);
		return config == null ? Set.of() : KernelGuestMixinAdapter.appliedEntries(config, ForbricMixinService.side());
	}

	/** Every class the mixins declared by one config's JSON target. Best-effort: an unreadable entry is skipped. */
	private static List<String> targetsOf(String name, byte[] configJson, Function<String, byte[]> resource) {
		List<String> targets = new ArrayList<>();
		mixinsOf(name, configJson, resource, (entry, mixin) -> targets.addAll(MixinFit.mixinTargets(mixin)));
		return targets;
	}

	private static UnmodifiableConfig parse(String name, byte[] configJson) {
		try (Reader reader = new InputStreamReader(new ByteArrayInputStream(configJson), StandardCharsets.UTF_8)) {
			return MixinConfigJson.parse(reader);
		} catch (RuntimeException | java.io.IOException notAMixinConfig) {
			Caught.warn(notAMixinConfig, "[Forbric/Mixin] could not parse mixin config %s; its targets are not indexed", name);
			return null;
		}
	}

	/** Each mixin one config's JSON declares for this side, parsed, handed to {@code into} with its entry. */
	private static void mixinsOf(String name, byte[] configJson, Function<String, byte[]> resource,
			java.util.function.BiConsumer<String, ClassNode> into) {
		UnmodifiableConfig config = parse(name, configJson);
		if (config == null) return;

		Object pkg = config.get(List.of("package"));
		if (pkg == null) return;
		String pkgPath = pkg.toString().replace('.', '/');
		if (pkgPath.isEmpty()) return;

		// Only what Mixin prepares on this side: a claim from another config's client array cannot keep a mixin
		// alive on a dedicated server, where that claimer is never applied either.
		Set<String> entries = KernelGuestMixinAdapter.appliedEntries(config, ForbricMixinService.side());

		for (String mixin : entries) {
			byte[] bytes = resource.apply(pkgPath + "/" + mixin.replace('.', '/') + ".class");
			if (bytes == null) continue;
			try {
				into.accept(mixin, MixinFit.parse(bytes));
			} catch (RuntimeException unreadable) {
				// One unparseable mixin must not cost the whole config's contribution to the index.
				Caught.warn(unreadable, "[Forbric/Mixin] could not read the targets of mixin %s.%s in %s; it is not indexed",
						pkg, mixin, name);
			}
		}
	}

}
