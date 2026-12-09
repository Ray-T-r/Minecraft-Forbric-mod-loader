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

import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Vanilla anonymous classes ({@code Outer$N}) whose NAME the base kept but whose CLASS it did not.
 *
 * <p>javac numbers anonymous classes per outer class in source order. A NeoForge patch that adds an anonymous
 * class before vanilla's renumbers every later one, and the base has one class per name — so
 * {@code ByteBufCodecs$13} on this base is a different codec from vanilla's, whose body now lives at
 * {@code $12}. A mixin targeting {@code ByteBufCodecs$13} applies cleanly, every anchor resolves, and its
 * injections bind to unrelated code. Nothing else can see that. A reordering can also SWAP two numbers:
 * {@code ItemStack$1} is vanilla's optional item codec and the base's non-empty wrapper, {@code $2} the other way round.
 *
 * <p>Three buckets, derived from vanilla and the raw base (NeoForge's patched game) by
 * {@code MergedBaseAnonymousDriftTest}, which says how in full. A superclass and a method set are not enough to tell
 * which class a name holds: two codecs of one outer class that implement the same interface have the same erased
 * methods. What javac recorded about where the class was written does tell them apart — the method that encloses it
 * and the locals it captures — and, where those are the same too, the members its bodies reference. A class at its
 * own number that still holds vanilla's (that enclosing method and those captures, every vanilla method, whatever a
 * patch added) keeps the name, unless another vanilla class's exact copy is there:
 * <ul>
 *   <li>{@link #RELOCATED}: vanilla's class is at another {@code $M} of the same outer class — the candidates are
 *       listed, several only when nothing javac recorded tells them apart (a body compiled twice).</li>
 *   <li>{@link #RESHAPED}: no class of the outer class holds vanilla's any more (a vanilla method lost, or the
 *       superclass changed).</li>
 *   <li>{@link #CAPTURE_ONLY}: the same class at the same number, only the constructor descriptor or the captured
 *       {@code val$} fields differ. Pinned for the record, never flagged — chat_heads targets {@code ChatComponent$1}
 *       this way (NeoForge dropped one of its captures) and its anchors are exactly where vanilla put them.</li>
 * </ul>
 * The numbers are vanilla's, the ones a mod built against vanilla names. A mod built against NeoForge's game names the
 * base's own numbers, and is never moved or flagged ({@link MixinAnonymousRetarget#compiledAgainstVanillaNumbers}).
 * {@link MixinAnonymousRetarget} moves a vanilla-numbered mixin to a single home; {@link MixinFit} adds a SOFT unresolved
 * anchor for one it cannot move off a target in the first two sets: listed in the reason, PARTIAL at most, never UNFIT
 * — so nothing that works today is dropped, and the adapter names the mod and where vanilla's body went.
 */
public final class MergedBaseAnonymousDrift {
	public static final Map<String, List<String>> RELOCATED = Map.ofEntries(
			Map.entry("net/minecraft/network/codec/ByteBufCodecs$11", List.of("net/minecraft/network/codec/ByteBufCodecs$19")),
			Map.entry("net/minecraft/network/codec/ByteBufCodecs$12", List.of("net/minecraft/network/codec/ByteBufCodecs$11")),
			Map.entry("net/minecraft/network/codec/ByteBufCodecs$13", List.of("net/minecraft/network/codec/ByteBufCodecs$12")),
			Map.entry("net/minecraft/network/codec/ByteBufCodecs$14", List.of("net/minecraft/network/codec/ByteBufCodecs$20")),
			Map.entry("net/minecraft/network/codec/ByteBufCodecs$15", List.of("net/minecraft/network/codec/ByteBufCodecs$21")),
			Map.entry("net/minecraft/network/codec/ByteBufCodecs$16", List.of("net/minecraft/network/codec/ByteBufCodecs$22")),
			Map.entry("net/minecraft/network/codec/ByteBufCodecs$17", List.of("net/minecraft/network/codec/ByteBufCodecs$23")),
			Map.entry("net/minecraft/network/codec/ByteBufCodecs$18", List.of("net/minecraft/network/codec/ByteBufCodecs$24")),
			Map.entry("net/minecraft/network/codec/ByteBufCodecs$19", List.of("net/minecraft/network/codec/ByteBufCodecs$13")),
			Map.entry("net/minecraft/network/codec/ByteBufCodecs$20", List.of("net/minecraft/network/codec/ByteBufCodecs$14")),
			Map.entry("net/minecraft/network/codec/ByteBufCodecs$21", List.of("net/minecraft/network/codec/ByteBufCodecs$15")),
			Map.entry("net/minecraft/network/codec/ByteBufCodecs$22", List.of("net/minecraft/network/codec/ByteBufCodecs$16")),
			Map.entry("net/minecraft/network/codec/ByteBufCodecs$23", List.of("net/minecraft/network/codec/ByteBufCodecs$25")),
			Map.entry("net/minecraft/network/codec/ByteBufCodecs$24", List.of("net/minecraft/network/codec/ByteBufCodecs$26")),
			Map.entry("net/minecraft/network/codec/ByteBufCodecs$25", List.of("net/minecraft/network/codec/ByteBufCodecs$27")),
			Map.entry("net/minecraft/network/codec/ByteBufCodecs$26", List.of("net/minecraft/network/codec/ByteBufCodecs$28")),
			Map.entry("net/minecraft/network/codec/ByteBufCodecs$27", List.of("net/minecraft/network/codec/ByteBufCodecs$29")),
			Map.entry("net/minecraft/network/codec/ByteBufCodecs$28", List.of("net/minecraft/network/codec/ByteBufCodecs$30")),
			Map.entry("net/minecraft/network/codec/ByteBufCodecs$29", List.of("net/minecraft/network/codec/ByteBufCodecs$31")),
			Map.entry("net/minecraft/network/codec/ByteBufCodecs$30", List.of("net/minecraft/network/codec/ByteBufCodecs$32")),
			Map.entry("net/minecraft/network/codec/ByteBufCodecs$31", List.of("net/minecraft/network/codec/ByteBufCodecs$33")),
			Map.entry("net/minecraft/network/codec/ByteBufCodecs$32", List.of("net/minecraft/network/codec/ByteBufCodecs$17")),
			Map.entry("net/minecraft/network/codec/ByteBufCodecs$33", List.of("net/minecraft/network/codec/ByteBufCodecs$18")),
			Map.entry("net/minecraft/server/commands/FunctionCommand$1", List.of("net/minecraft/server/commands/FunctionCommand$2")),
			Map.entry("net/minecraft/server/commands/FunctionCommand$2", List.of("net/minecraft/server/commands/FunctionCommand$3")),
			Map.entry("net/minecraft/server/commands/FunctionCommand$3", List.of("net/minecraft/server/commands/FunctionCommand$4")),
			Map.entry("net/minecraft/server/commands/FunctionCommand$4", List.of("net/minecraft/server/commands/FunctionCommand$5")),
			Map.entry("net/minecraft/server/commands/FunctionCommand$5", List.of("net/minecraft/server/commands/FunctionCommand$1")),
			Map.entry("net/minecraft/util/BoundedFloatFunction$1", List.of("net/minecraft/util/BoundedFloatFunction$2")),
			Map.entry("net/minecraft/util/BoundedFloatFunction$2", List.of("net/minecraft/util/BoundedFloatFunction$1")),
			Map.entry("net/minecraft/world/item/ItemStack$1", List.of("net/minecraft/world/item/ItemStack$2")),
			Map.entry("net/minecraft/world/item/ItemStack$2", List.of("net/minecraft/world/item/ItemStack$1")));

	public static final Set<String> RESHAPED = Set.of(
			"net/minecraft/data/recipes/RecipeProvider$Runner$1");

	public static final Set<String> CAPTURE_ONLY = Set.of(
			"net/minecraft/client/gui/components/ChatComponent$1",
			"net/minecraft/locale/Language$1",
			"net/minecraft/network/protocol/common/custom/CustomPacketPayload$1",
			"net/minecraft/resources/RegistryDataLoader$1",
			"net/minecraft/world/item/Item$TooltipContext$2",
			"net/minecraft/world/level/block/entity/SpawnerBlockEntity$1");

	private static final Map<String, String> VANILLA_BY_HOME = vanillaByHome();

	private static Map<String, String> vanillaByHome() {
		Map<String, String> out = new java.util.HashMap<>();
		for (Map.Entry<String, List<String>> entry : RELOCATED.entrySet()) {
			if (entry.getValue().size() == 1) out.put(entry.getValue().get(0), entry.getKey());
		}
		return Map.copyOf(out);
	}

	private MergedBaseAnonymousDrift() {
	}

	/**
	 * The vanilla anonymous class whose body this base uniquely placed at {@code baseInternalName}, or {@code null} when
	 * {@code baseInternalName} is not the single home of a relocated vanilla class.
	 */
	public static String vanillaNameOf(String baseInternalName) {
		return baseInternalName == null ? null : VANILLA_BY_HOME.get(baseInternalName);
	}

	/** Whether {@code internalName} is a renumbered or reshaped anonymous class. */
	public static boolean drifted(String internalName) {
		return RELOCATED.containsKey(internalName) || RESHAPED.contains(internalName);
	}

	/** One sentence saying what {@code internalName} is on this base, for the mixin log. */
	public static String describe(String internalName) {
		List<String> candidates = RELOCATED.get(internalName);
		if (candidates != null) {
			return "vanilla's body now lives at " + String.join(" or ", candidates);
		}
		return RESHAPED.contains(internalName) ? "the class was reshaped by NeoForge's patches" : "";
	}
}
