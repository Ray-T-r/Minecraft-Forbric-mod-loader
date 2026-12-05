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

package net.forbric.kernel.access;

import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;

import net.forbric.api.ModCatalog;
import net.forbric.kernel.util.ForbricLog;

/**
 * The access directives — MinecraftForge/NeoForge {@code accesstransformer.cfg} lines and Fabric access-widener
 * entries — that named a member their target class does not have.
 *
 * <p>Both transformers apply by visiting a class and widening what they meet; a directive for a member the base
 * renamed or dropped meets nothing and says nothing, and the mod that needed the access dies later on an
 * {@code IllegalAccessError} that names neither the directive nor the mod. Each transformer records such a
 * directive here as it finishes the class, with the jar the directive came from; {@link #report} says how many,
 * names each, and marks the owning jar's rows DEGRADED. A carrier's own directive is named but marks nothing.
 *
 * <p>Only a class that was actually transformed can have unmatched directives: a directive whose class never
 * loaded on this side is not counted, so a client-only entry costs a dedicated server nothing.
 */
public final class AccessCensus {
	/**
	 * One directive that matched nothing: which kind, from which jar, what it named, and whether the member NAME
	 * is there with another descriptor. That distinction is the whole judgement: a name the class does not have
	 * at all is a line the mod's file carries for another Minecraft version — a native loader ignores it just the
	 * same, and a real pack has two dozen (journeymap's SRG-named fields, old overloads) — while a name that IS
	 * there under another descriptor is a member NeoForge re-typed, and only that one costs the mod something
	 * it would have had on its own loader.
	 */
	public record Unmatched(String kind, String source, String directive, boolean retyped, boolean namePresent,
			String presentAs) {
		public Unmatched(String kind, String source, String directive) {
			this(kind, source, directive, false, false, null);
		}

		public Unmatched(String kind, String source, String directive, boolean retyped, boolean namePresent) {
			this(kind, source, directive, retyped, namePresent, null);
		}
	}

	/**
	 * The carrier's own package: a descriptor naming it is a type this Minecraft does not ship. NeoForge's only: the
	 * game base and carrier name no {@code net/minecraftforge/} class at all (0 of their classes, Stage 4 C5), so a
	 * MinecraftForge prefix here could never match a field this instance declares.
	 */
	private static final List<String> CARRIER_TYPES = List.of("Lnet/neoforged/");

	/**
	 * Whether a field the widener missed is one an ECOSYSTEM re-typed, judged from what it is now.
	 *
	 * <p>"The name is there under another descriptor" was the old test, and it is not enough: vanilla itself
	 * re-types fields between versions, and a mod carried forward names the old one. {@code ItemStack.item} is
	 * {@code Holder<Item>} on the merged base AND on both patched bases AND on stock 26.2 — a stale line that a
	 * native loader ignores in exactly the same way — and it was being reported as a merge re-typing that marked
	 * the mod.
	 *
	 * <p>What distinguishes the real case is that the descriptor now names a CARRIER type: NeoForge's own class,
	 * which stock Minecraft does not ship, so no version of the game ever declared it
	 * that way. That is a cost this instance introduced for the mod. Restored members stop counting only after
	 * their actual access rule has visited them.
	 */
	public static boolean retypedByAnEcosystem(List<String> presentDescriptors) {
		for (String descriptor : presentDescriptors) {
			for (String carrier : CARRIER_TYPES) {
				if (descriptor.startsWith(carrier)) return true;
			}
		}
		return false;
	}


	private static final Set<Unmatched> UNMATCHED = new LinkedHashSet<>();
	private static int transformedClasses;
	private static final Set<String> RESTORED = new LinkedHashSet<>();

	private AccessCensus() {
	}

	/** A class one of the access transformers visited. */
	public static void transformed() {
		synchronized (UNMATCHED) {
			transformedClasses++;
		}
	}

	/** Only called after the restored member has been visited by its actual access rule. */
	static void restored(String kind, String source, String directive) {
		String from = source == null ? "?" : source;
		synchronized (UNMATCHED) {
			if (UNMATCHED.removeIf(u -> u.kind().equals(kind) && u.source().equals(from) && u.directive().equals(directive))) {
				RESTORED.add(kind + " " + from + " " + directive);
			}
		}
	}

	public static void unmatched(String kind, String source, String directive) {
		unmatched(kind, source, directive, false, false);
	}

	/**
	 * @param retyped	 judged re-typed by the base: an access-widener FIELD whose name is there under another
	 *					descriptor — a Fabric widener is written against the exact vanilla version and field names
	 *					are never overloaded, so that is a base re-typing and nothing else
	 * @param namePresent the name is there under another descriptor but the case is NOT judged: a method (an
	 *					overload this Minecraft lacks is at least as likely — bagus_lib's Model.animate, YACL's
	 *					Tooltip constructor — and a Forge AT is carried across versions unchanged)
	 */
	public static void unmatched(String kind, String source, String directive, boolean retyped, boolean namePresent) {
		unmatched(kind, source, directive, retyped, namePresent, null);
	}

	/**
	 * @param presentAs what the class declares the member as now, when the name is there — the one thing that
	 *                  turns "matched nothing" into a sentence someone can act on
	 */
	public static void unmatched(String kind, String source, String directive, boolean retyped, boolean namePresent,
			String presentAs) {
		synchronized (UNMATCHED) {
			UNMATCHED.add(new Unmatched(kind, source == null ? "?" : source, directive, retyped,
					namePresent || presentAs != null, presentAs));
		}
	}


	/** One count line always; one WARN per directive; DEGRADED on every row from a mod jar that owns one. */
	public static void report() {
		List<Unmatched> all;
		int transformed;
		int restored;
		synchronized (UNMATCHED) {
			all = new ArrayList<>(UNMATCHED);
			transformed = transformedClasses;
			restored = RESTORED.size();
		}
		ForbricLog.info("[Forbric/Access] replayed %d previously unmatched directive(s) on restored members", restored);
		int at = 0, retyped = 0, unjudged = 0, vanillaLost = 0;
		for (Unmatched u : all) {
			if ("AT".equals(u.kind())) at++;
			if (u.retyped()) retyped++;
			else if (u.namePresent()) unjudged++;
			if (!u.retyped() && namesVanillaMethodTheBaseLacks(u)) vanillaLost++;
		}
		ForbricLog.info("[Forbric/Access] %d directive(s) matched nothing across %d transformed class(es) (%d AT, %d AW): "
				+ "%d re-typed by an ecosystem, %d with the name present under another descriptor this Minecraft ships "
				+ "(an overload it lacks, or the game's own drift — not judged), %d stale on this Minecraft as on a "
				+ "native loader%s", all.size(), transformed,
				at, all.size() - at, retyped, unjudged, all.size() - retyped - unjudged, vanillaLost == 0 ? ""
						: "; " + vanillaLost + " of them name a vanilla method NeoForge's game dropped or re-signed, which a "
								+ "native Fabric loader would widen");
		for (Unmatched u : all) {
			boolean carrier = u.source().startsWith("carrier:");
			if (!u.retyped()) {
				ForbricLog.info("[Forbric/Access] %s directive from %s names a member this Minecraft does not have (%s): %s%s",
						u.kind(), u.source(), namesVanillaMethodTheBaseLacks(u)
								? "NeoForge's game dropped or re-signed vanilla's method, which native Fabric's game declares, so "
										+ "a native Fabric loader widens it and this one cannot"
								: u.namePresent()
								? "the name is there under another descriptor this Minecraft ships, so a native "
										+ "loader ignores the line the same way"
								: "stale, ignored here as on a native loader", u.directive(),
						u.presentAs() == null ? "" : " (it is " + u.presentAs() + " here)");
				continue;
			}
			String now = u.presentAs() == null ? "" : " (it is " + u.presentAs() + " here)";
			ForbricLog.warn("[Forbric/Access] %s directive from %s names a member an ecosystem re-typed%s, so it was "
					+ "not widened: %s%s", u.kind(), u.source(), now, u.directive(),
					carrier ? "" : " — the mod is marked on the Mods screen");
			if (!carrier && !"?".equals(u.source())) {
				net.forbric.kernel.boot.KernelModCatalog.markByJar(u.source(), ModCatalog.Status.DEGRADED, "its access " + ("AT".equals(u.kind())
						? "transformer" : "widener") + " names " + u.directive() + ", which an ecosystem re-typed");
			}
		}
	}

	/**
	 * Whether {@code u} is an access widener's method line naming a method vanilla declares and NeoForge's game does not
	 * (the native-only census's Fabric rows): a Fabric mod's widener is written against vanilla, so on its own loader the
	 * line meets the method — not a stale line a native loader ignores too.
	 */
	static boolean namesVanillaMethodTheBaseLacks(Unmatched u) {
		if (!"AW".equals(u.kind())) return false;
		String[] words = u.directive().strip().split("\\s+");
		return words.length == 4 && "method".equals(words[0])
				&& net.forbric.kernel.mixin.NativeAbsentTargets.vanillaOnly(words[1], words[2], words[3]);
	}

	/** Package-private, for the tests. */
	static List<Unmatched> entries() {
		synchronized (UNMATCHED) {
			return List.copyOf(UNMATCHED);
		}
	}

	static void reset() {
		synchronized (UNMATCHED) {
			UNMATCHED.clear();
			transformedClasses = 0;
			RESTORED.clear();
		}
	}
}
