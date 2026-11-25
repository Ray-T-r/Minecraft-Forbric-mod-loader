/* Copyright 2026 The Forbric Project. Licensed under the Apache License, Version 2.0. */
package net.forbric.kernel.mixin;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Function;

import org.objectweb.asm.Opcodes;
import org.objectweb.asm.Type;
import org.objectweb.asm.tree.ClassNode;
import org.objectweb.asm.tree.MethodNode;

import net.forbric.api.Ecosystem;

/**
 * The shapes a lambda had in the game a Fabric mod was compiled against that the class in front of Mixin no longer gives
 * it: the evidence {@link MixinHandlerShim}, {@link MixinOverloadPin}, {@link MixinFit} and
 * {@link InsertedLambdaArgumentShim} need before they treat a handler that does not fit a live lambda as one written for
 * it all the same.
 *
 * <p>Mixin's {@code method = "lambda$addSkyPass$0"} carries no descriptor, so a handler written for vanilla's lambda binds
 * whatever this base declares under that name. Where a carrier patch changed the lambda's captures, the handler takes the
 * other parameters and Mixin rejects it — "Invalid descriptor", and with a required mixin the whole class goes. The repairs
 * that hand such a handler what it asked for must know the mod really was written for a shape the name used to have, or
 * they would wrap every handler Mixin accepts by its own looser rules (two earlier versions did, eighteen handlers on one
 * pack). This class is where that knowledge comes from.
 *
 * <p>The source is the native reference. {@code NativeGameReferences}' FABRIC class is vanilla's, the game a Fabric mod is
 * compiled against. When it declares {@code N} with descriptor {@code Dv}, and the current class declares {@code N} but
 * never with {@code Dv}, the mod's {@code N} meant {@code Dv}. Three look-alikes are left out on purpose. If the current
 * class declares {@code Dv} under another lambda of the same enclosing method, a patch inserted a lambda and javac
 * renumbered the rest: vanilla's lambda is still there under another name, and the one now called {@code N} is a different
 * lambda, which no handler may be mapped onto; MixinRetarget moves the selector to vanilla's lambda instead, along
 * {@code lambda-renumbers.txt} ({@link #renumbered}). If every current {@code N} takes {@code Dv}'s parameters in another order, the
 * lambda's captures were reordered, not reshaped: {@code lambda-permutations.txt} is the evidence for that, proven by local
 * variable names, and MixinHandlerShim asks it first. And if every current {@code N} takes {@code Dv}'s parameters in their
 * order with others inserted, a carrier patch added captures: that is InsertedLambdaArgumentShim's case, which it proves
 * from the same reference itself and maps by an order-preserving embedding that keeps repeated types apart —
 * Screenshot.grab's {@code lambda$grab$3} gains a {@code ScreenshotEvent} between the file and the consumer. Left in, the
 * type-only wrap would claim it first.
 *
 * <p>On NeoForge's base {@code LevelRenderer}'s only {@code lambda$addSkyPass$0} is NeoForge's
 * {@code (SkyRenderState, Matrix4fc, GpuBufferSlice)}, vanilla's {@code (GpuBufferSlice, SkyRenderState)} is in the
 * reference, and Apoli's sky-skip is shimmed (LambdaShapeEvidenceStagedTest). Until Stage 4 a second source counted: the
 * merged base could carry a name twice, one body per carrier, and the duplicate-lambda pruner dropped the orphaned one and
 * recorded its descriptor; NeoForge's base carries no name twice (NeoForgeBaseStructureCensusStagedTest), so that pruner
 * and its record were deleted. {@code -Dforbric.lambdaShapeEvidence=off} leaves the reference out, and with it all
 * evidence.
 */
public final class LambdaShapeEvidence {
	/** {@code off}: no lambda shape is evidence. */
	static final String PROPERTY = "forbric.lambdaShapeEvidence";

	private LambdaShapeEvidence() {
	}

	/** One shape the mod may have been written for, known from the native reference. */
	public record Shape(String descriptor) {
	}

	static boolean referenceEnabled() {
		return !"off".equalsIgnoreCase(System.getProperty(PROPERTY, "on"));
	}

	/**
	 * The shapes of lambda {@code name} that {@code current} — the class as Mixin will see it — no longer has, as the native
	 * reference knows them. Distinct by descriptor; empty for anything else.
	 *
	 * <p>Every bare selector of every handler that does not bind as compiled asks this, so what it costs for the names it
	 * can say nothing about is checked first, before the reference is read (which re-reads, re-hashes and re-parses the
	 * class each time): a name that is not a lambda's, or a lambda the class does not declare.
	 */
	public static List<Shape> vanished(ClassNode current, String name) {
		return vanished(current, name, owner -> NativeGameReferences.reference(Ecosystem.FABRIC, owner));
	}

	/** {@link #vanished(ClassNode, String)} with {@code fabricReference} reading the class a Fabric mod was compiled against. */
	static List<Shape> vanished(ClassNode current, String name, Function<String, ClassNode> fabricReference) {
		if (current == null || name == null || !name.startsWith("lambda$")) return List.of();
		Map<String, Shape> shapes = new LinkedHashMap<>();
		if (referenceEnabled() && declares(current, name)) {
			for (String reshaped : reshaped(current, fabricReference.apply(current.name), name)) {
				shapes.putIfAbsent(reshaped, new Shape(reshaped));
			}
		}
		return List.copyOf(shapes.values());
	}

	private static boolean declares(ClassNode current, String name) {
		if (current.methods == null) return false;
		for (MethodNode m : current.methods) if (m.name.equals(name)) return true;
		return false;
	}

	/** {@link #vanished}'s descriptors. */
	public static List<String> descriptors(ClassNode current, String name) {
		List<String> out = new ArrayList<>();
		for (Shape shape : vanished(current, name)) out.add(shape.descriptor());
		return out;
	}

	/**
	 * The descriptors {@code reference} declares lambda {@code name} with that {@code current} does not, though it declares
	 * {@code name}: not renumbered (the descriptor under another lambda of the enclosing method), and not only reordered
	 * or only widened (every current descriptor of the name a permutation of it, or it with parameters inserted). Empty
	 * when either class is missing.
	 */
	static List<String> reshaped(ClassNode current, ClassNode reference, String name) {
		if (current == null || reference == null || current.methods == null || reference.methods == null
				|| !name.startsWith("lambda$")) return List.of();
		List<String> live = new ArrayList<>();
		for (MethodNode m : current.methods) if (m.name.equals(name)) live.add(m.desc);
		if (live.isEmpty()) return List.of();
		String enclosing = name.substring(0, name.lastIndexOf('$') + 1);
		List<String> out = new ArrayList<>();
		for (MethodNode written : reference.methods) {
			if (!written.name.equals(name) || live.contains(written.desc) || out.contains(written.desc)) continue;
			boolean renumbered = false;
			for (MethodNode m : current.methods) renumbered |= m.name.startsWith(enclosing) && m.desc.equals(written.desc);
			if (renumbered) continue;
			if (live.stream().allMatch(desc -> reordering(desc, written.desc) || insertion(desc, written.desc))) continue;
			out.add(written.desc);
		}
		return out;
	}

	/** Same return type, and the same parameter types in another order. */
	static boolean reordering(String one, String other) {
		if (one.equals(other) || !Type.getReturnType(one).equals(Type.getReturnType(other))) return false;
		String[] a = sortedParameters(one), b = sortedParameters(other);
		return Arrays.equals(a, b);
	}

	/** Same return type, and {@code narrower}'s parameter types in their order among more of {@code wider}'s. */
	static boolean insertion(String wider, String narrower) {
		if (!Type.getReturnType(wider).equals(Type.getReturnType(narrower))) return false;
		Type[] w = Type.getArgumentTypes(wider), n = Type.getArgumentTypes(narrower);
		if (w.length <= n.length) return false;
		int at = 0;
		for (Type type : w) if (at < n.length && type.equals(n[at])) at++;
		return at == n.length;
	}

	private static String[] sortedParameters(String desc) {
		Type[] types = Type.getArgumentTypes(desc);
		String[] out = new String[types.length];
		for (int i = 0; i < types.length; i++) out[i] = types[i].getDescriptor();
		Arrays.sort(out);
		return out;
	}

	// ---------------------------------------------------------------------------------------------------------------
	// Renumbered lambdas
	// ---------------------------------------------------------------------------------------------------------------

	/** The shipped census of renumbered lambdas; LambdaRenumberCensusTest pins it to the staged artifacts. */
	static final String RENUMBERS = "/net/forbric/kernel/mixin/lambda-renumbers.txt";

	/**
	 * One row of {@link #RENUMBERS}: vanilla's lambda {@code name} of {@code owner}, with descriptor {@code desc}, is the
	 * base's {@code renumbered}.
	 */
	record Renumber(String owner, String name, String desc, String renumbered) {
		/** {@code <owner>#<lambda><vanilla descriptor> -> <lambda the base declares it as>}, as the census writes it; null when not that. */
		static Renumber parse(String line) {
			int hash = line.indexOf('#'), arrow = line.indexOf(" -> ");
			int paren = hash < 0 ? -1 : line.indexOf('(', hash);
			if (hash <= 0 || paren < 0 || arrow < paren) return null;
			String name = line.substring(hash + 1, paren), desc = line.substring(paren, arrow).trim(), renumbered = line.substring(arrow + 4).trim();
			if (!lambdaNumber(name) || !lambdaNumber(renumbered) || renumbered.equals(name)
					|| !enclosing(renumbered).equals(enclosing(name)) || desc.indexOf(')') < 0) return null;
			return new Renumber(line.substring(0, hash), name, desc, renumbered);
		}
	}

	private static volatile List<Renumber> renumbers;

	static List<Renumber> renumbers() {
		List<Renumber> loaded = renumbers;
		if (loaded != null) return loaded;
		List<Renumber> read = new ArrayList<>();
		try (java.io.InputStream in = LambdaShapeEvidence.class.getResourceAsStream(RENUMBERS)) {
			if (in != null) {
				for (String line : new String(in.readAllBytes(), java.nio.charset.StandardCharsets.UTF_8).split("\n")) {
					if (line.isBlank() || line.startsWith("#")) continue;
					Renumber row = Renumber.parse(line.trim());
					if (row != null) read.add(row);
				}
			}
		} catch (java.io.IOException unreadable) {
			net.forbric.kernel.util.Caught.warn(unreadable, "[Forbric/Mixin] could not read %s; no selector follows a renumbered lambda",
					RENUMBERS);
		}
		renumbers = List.copyOf(read);
		return renumbers;
	}

	/**
	 * The row for vanilla's lambda {@code name} of {@code owner}: with {@code desc} when the selector pins one, else the
	 * one vanilla declares under that name (javac gives a name one descriptor). Null when no row names it.
	 */
	static Renumber renumber(String owner, String name, String desc) {
		if (owner == null || name == null || !name.startsWith("lambda$")) return null;
		for (Renumber row : renumbers()) {
			if (row.owner().equals(owner) && row.name().equals(name) && (desc == null || row.desc().equals(desc))) return row;
		}
		return null;
	}

	/**
	 * The lambda of {@code current} that carries the body {@code reference} — the class as a Fabric mod was compiled
	 * against it — declares as lambda {@code name} with {@code desc}, where a carrier patch inserted a lambda of its own
	 * into the same method and javac numbered vanilla's lambdas on from it: NeoForge's {@code MushroomCow.shear} creates
	 * its {@code canLivingConvert(..., timer -> {})} first, so the empty {@code static lambda$shear$0(Integer)} is
	 * NeoForge's and vanilla's {@code lambda$shear$0(ServerLevel, ItemStack, Cow)} is {@code lambda$shear$1}.
	 *
	 * <p>Null unless all of it holds: {@code current}'s own {@code name} with {@code desc}, if it has one, is not that body
	 * ({@link #sameBody}); exactly one other lambda of the enclosing method, with {@code desc} and the reference lambda's
	 * static-ness, is; no other lambda of the reference's enclosing method of that shape is made into it too (vanilla's own
	 * lambda of that number, unmoved, or a body two of vanilla's share: goldenpotions' {@code CreativeModeTabs} lambdas
	 * were a guess of that kind); and {@code current} still creates it. LambdaRenumberCensusTest writes
	 * {@code lambda-renumbers.txt} from this over the staged jars; MixinRetarget asks it again on the live class.
	 */
	static MethodNode renumbered(ClassNode current, ClassNode reference, String name, String desc) {
		if (current == null || reference == null || current.methods == null || reference.methods == null || desc == null
				|| !lambdaNumber(name)) return null;
		MethodNode written = declared(reference, name, desc);
		if (written == null || !bodied(written)) return null;
		boolean isStatic = (written.access & Opcodes.ACC_STATIC) != 0;
		MethodNode same = declared(current, name, desc);
		if (same != null && sameBody(same, written)) return null;
		String enclosing = enclosing(name);
		MethodNode found = null;
		for (MethodNode m : current.methods) {
			if (m.name.equals(name) || !inFamily(m.name, enclosing) || !m.desc.equals(desc)
					|| ((m.access & Opcodes.ACC_STATIC) != 0) != isStatic || !bodied(m) || !sameBody(m, written)) continue;
			if (found != null) return null;
			found = m;
		}
		if (found == null) return null;
		for (MethodNode other : reference.methods) {
			if (other == written || !inFamily(other.name, enclosing) || !other.desc.equals(desc)
					|| ((other.access & Opcodes.ACC_STATIC) != 0) != isStatic || !bodied(other)) continue;
			if (sameBody(found, other)) return null;
		}
		return CarrierRenames.called(current, found) ? found : null;
	}

	/**
	 * Whether {@code current} carries the whole body of the lambda {@code reference}: it makes every call and field access
	 * {@code reference} makes, at least as often (a carrier may add one, as NeoForge's conversion event in front of the
	 * mooshroom's), they are at least two (one shared call is a coincidence, not a body), and they are at least half of
	 * what {@code current} makes (the carrier added less than it kept).
	 */
	static boolean sameBody(MethodNode current, MethodNode reference) {
		Map<String, Integer> mine = members(current), theirs = members(reference);
		int kept = 0, total = 0;
		for (Map.Entry<String, Integer> member : theirs.entrySet()) {
			if (mine.getOrDefault(member.getKey(), 0) < member.getValue()) return false;
			kept += member.getValue();
		}
		for (int count : mine.values()) total += count;
		return kept >= 2 && 2 * kept >= total;
	}

	/**
	 * Whether {@code anchor} at {@code ordinal} (-1 for every match) binds in {@code renumbered} only to calls and field
	 * accesses vanilla's lambda {@code written} makes, and no more often: the injector then binds where it bound on the
	 * mod's own game, not to a call the carrier added ({@link CarrierRenames#carries(Map, MethodNode, String, int)}).
	 */
	static boolean carries(MethodNode written, MethodNode renumbered, String anchor, int ordinal) {
		return written != null && renumbered != null && CarrierRenames.carries(members(written), renumbered, anchor, ordinal);
	}

	/** {@code method}'s calls and field accesses, as {@code @At} targets, with how often it makes each. */
	static Map<String, Integer> members(MethodNode method) {
		Map<String, Integer> out = new LinkedHashMap<>();
		if (method.instructions == null) return out;
		for (org.objectweb.asm.tree.AbstractInsnNode insn : method.instructions) {
			String member = CarrierHelpers.member(insn);
			if (member != null) out.merge(member, 1, Integer::sum);
		}
		return out;
	}

	/** {@code lambda$<method>$} of a lambda name. */
	static String enclosing(String name) {
		return name.substring(0, name.lastIndexOf('$') + 1);
	}

	/** A javac lambda name: {@code lambda$<method>$<number>}. */
	private static boolean lambdaNumber(String name) {
		if (name == null || !name.startsWith("lambda$")) return false;
		int last = name.lastIndexOf('$');
		if (last <= "lambda$".length() - 1 || last == name.length() - 1) return false;
		for (int i = last + 1; i < name.length(); i++) if (!Character.isDigit(name.charAt(i))) return false;
		return true;
	}

	private static boolean inFamily(String name, String enclosing) {
		return name.startsWith(enclosing) && lambdaNumber(name) && enclosing(name).equals(enclosing);
	}

	static MethodNode declared(ClassNode owner, String name, String desc) {
		if (owner == null || owner.methods == null) return null;
		for (MethodNode m : owner.methods) if (m.name.equals(name) && m.desc.equals(desc)) return m;
		return null;
	}

	private static boolean bodied(MethodNode method) {
		return (method.access & (Opcodes.ACC_ABSTRACT | Opcodes.ACC_NATIVE | Opcodes.ACC_BRIDGE)) == 0
				&& method.instructions != null && method.instructions.size() > 0;
	}
}
