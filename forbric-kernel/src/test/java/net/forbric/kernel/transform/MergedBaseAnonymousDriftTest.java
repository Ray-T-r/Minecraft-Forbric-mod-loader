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

package net.forbric.kernel.transform;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.regex.Pattern;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;

import net.forbric.kernel.TestFixtures;
import net.forbric.kernel.TestFixtures.Fixture;
import org.junit.jupiter.api.Test;
import org.objectweb.asm.ClassReader;
import org.objectweb.asm.tree.AbstractInsnNode;
import org.objectweb.asm.tree.ClassNode;
import org.objectweb.asm.tree.FieldInsnNode;
import org.objectweb.asm.tree.FieldNode;
import org.objectweb.asm.tree.MethodInsnNode;
import org.objectweb.asm.tree.MethodNode;

import net.forbric.kernel.mixin.MergedBaseAnonymousDrift;

/**
 * Derives the three anonymous-drift buckets from stock 26.2 and the staged base and asserts they EQUAL the
 * pinned constants, and holds the pinned table to what the bytecode of each home says, whatever rule derived it.
 *
 * <p>Which class an anonymous {@code Outer$N} is takes more than its methods. Two codecs of one outer class that
 * implement the same interface have the same erased method set, so a superclass and a method set cannot tell
 * vanilla's {@code ItemStack$1} (the optional codec, built in {@code createOptionalStreamCodec} around the
 * {@code patchCodec} it captures) from {@code $2} (the non-empty wrapper of a static field) — and NeoForge's base
 * swapped those two numbers. What javac records about where the class was written tells them apart: the method
 * that encloses it and the locals it captures. Four kinds of class are told apart that way, from the strongest
 * evidence to the weakest:
 * <ol>
 *   <li>a TWIN: the same superclass, methods, enclosing method, constructor, captures and member references in its
 *       bodies — vanilla's class as javac compiled it. A twin at the class's own number keeps it; an unclaimed twin
 *       at ONE other number is where it went (FunctionCommand's five executors rotated by one, each still an exact
 *       copy, which nothing weaker sees: four of them share a superclass, a method and an enclosing method);</li>
 *   <li>a class that HOLDS vanilla's: the same superclass and enclosing method name, every vanilla method and every
 *       captured name, with whatever a patch added (NeoForge gives {@code MappedRegistry$3} data-map accessors and
 *       {@code ByteBufCodecs$31} a holder-set codec of its own). The class at the same number keeps the name when it
 *       holds it and no other vanilla class's twin is there; otherwise the unclaimed siblings that hold it, narrowed
 *       to the same captures and methods, then to the same member references;</li>
 *   <li>a class that has lost a capture, nothing else: the same number with every method and the same enclosing
 *       method, when nothing holds it better ({@code ChatComponent$1}, from which NeoForge dropped
 *       {@code messageHeight}).</li>
 * </ol>
 */
class MergedBaseAnonymousDriftTest {
	private static final Path MERGED = TestFixtures.stagedBase();
	private static final Pattern ANONYMOUS = Pattern.compile("^(net/minecraft/|com/mojang/).*\\$\\d+\\.class$");
	private static final Pattern ANONYMOUS_NAME = Pattern.compile("^.*\\$\\d+(\\$.*)?$");

	/**
	 * What javac wrote down about one anonymous class.
	 *
	 * @param enclosingMethod the name of the method it was written in ({@code EnclosingMethod}), empty in an initializer
	 * @param captures        its {@code val$}/{@code this$} fields, {@code name:descriptor}
	 * @param references      the members its non-constructor bodies reference, sorted, its own and other anonymous
	 *                        classes' names written as placeholders (they are what renumbering changes)
	 */
	record Shape(String superName, Set<String> methods, String ctorDesc, Set<String> captures, String enclosingMethod,
			List<String> references) {
		Set<String> captureNames() {
			Set<String> names = new TreeSet<>();
			for (String capture : captures) names.add(capture.substring(0, capture.indexOf(':')));
			return names;
		}

		/** Vanilla's class exactly as javac compiled it. */
		boolean twinOf(Shape vanilla) {
			return equals(vanilla);
		}

		/** Vanilla's class, with whatever a patch added to it. */
		boolean holds(Shape vanilla) {
			return holdsBarCaptures(vanilla) && captureNames().containsAll(vanilla.captureNames());
		}

		/** Vanilla's class with a capture a patch took away — only ever asked of the class at the same number. */
		boolean holdsBarCaptures(Shape vanilla) {
			return superName.equals(vanilla.superName) && methods.containsAll(vanilla.methods)
					&& enclosingMethod.equals(vanilla.enclosingMethod);
		}
	}

	private static Map<String, Shape> vanillaShapes;
	private static Map<String, Shape> mergedShapes;

	/** Both jars, read once; each test asks for them, so each one skips on its own where they are absent. */
	private static synchronized void read() throws IOException {
		Path vanilla = TestFixtures.vanillaJar();
		TestFixtures.requireFile(Fixture.STAGED, MERGED, "staged base absent");
		TestFixtures.require(Fixture.MC_LIBRARIES, Files.isRegularFile(vanilla), "stock 26.2 absent: " + vanilla);
		if (mergedShapes != null) return;
		vanillaShapes = shapes(vanilla);
		assertTrue(vanillaShapes.size() > 500, "this does not look like a full vanilla jar (" + vanillaShapes.size() + " anonymous classes)");
		mergedShapes = shapes(MERGED);
	}

	@Test
	void theThreeBucketsAreExactlyThePinnedConstants() throws IOException {
		read();
		Map<String, List<String>> relocated = new TreeMap<>();
		Set<String> reshaped = new TreeSet<>(), captureOnly = new TreeSet<>();
		Set<String> missing = new TreeSet<>();
		for (String name : vanillaShapes.keySet()) if (!mergedShapes.containsKey(name)) missing.add(name);
		assertEquals(Set.of(), missing, "vanilla anonymous classes absent from the staged base");

		List<String> names = new ArrayList<>(new TreeSet<>(vanillaShapes.keySet()));
		// 1. A twin at its own number: nothing moved. The number is claimed, and no other vanilla class goes there.
		Set<String> claimed = new HashSet<>();
		Set<String> settled = new HashSet<>();
		for (String name : names) {
			if (mergedShapes.get(name).twinOf(vanillaShapes.get(name))) {
				claimed.add(name);
				settled.add(name);
			}
		}
		// 2. A twin at another number, unclaimed: the class went there. Several twins of one class — a body javac
		// compiled twice — are listed, and the table's reader declines them.
		Set<String> claimedByTwins = new HashSet<>();
		for (String name : names) {
			if (settled.contains(name)) continue;
			List<String> twins = new ArrayList<>();
			for (String sibling : siblings(name)) {
				if (!claimed.contains(sibling) && mergedShapes.get(sibling).twinOf(vanillaShapes.get(name))) twins.add(sibling);
			}
			if (twins.isEmpty()) continue;
			relocated.put(name, twins);
			settled.add(name);
			if (twins.size() == 1) claimedByTwins.add(twins.get(0));
		}
		claimed.addAll(claimedByTwins);
		for (String name : names) {
			if (settled.contains(name)) continue;
			Shape v = vanillaShapes.get(name), m = mergedShapes.get(name);
			// 3. The class at its own number still holds vanilla's, and no other vanilla class's twin is there: the
			// name kept its class, perhaps with a patch's additions.
			if (!claimed.contains(name) && m.holds(v)) {
				if (!v.ctorDesc().equals(m.ctorDesc()) || !v.captures().equals(m.captures())) captureOnly.add(name);
				continue;
			}
			// …or an unclaimed sibling holds it: the class moved there.
			List<String> candidates = new ArrayList<>();
			for (String sibling : siblings(name)) {
				if (!sibling.equals(name) && !claimed.contains(sibling) && mergedShapes.get(sibling).holds(v)) candidates.add(sibling);
			}
			candidates = narrowed(candidates, s -> s.captures().equals(v.captures()) && s.methods().equals(v.methods()));
			candidates = narrowed(candidates, s -> s.references().equals(v.references()));
			if (!candidates.isEmpty()) {
				relocated.put(name, candidates);
				continue;
			}
			// 4. Nothing holds it, and the class at its own number lost only a capture: still the class vanilla
			// compiled there.
			if (!claimed.contains(name) && m.holdsBarCaptures(v)) {
				captureOnly.add(name);
				continue;
			}
			reshaped.add(name);
		}
		assertEquals(new TreeMap<>(MergedBaseAnonymousDrift.RELOCATED), relocated, "RELOCATED: vanilla $N whose body lives at another $M");
		assertEquals(new TreeSet<>(MergedBaseAnonymousDrift.RESHAPED), reshaped, "RESHAPED: vanilla $N whose body exists nowhere in the outer class");
		assertEquals(new TreeSet<>(MergedBaseAnonymousDrift.CAPTURE_ONLY), captureOnly, "CAPTURE_ONLY: same class, different constructor or captures — never flagged");
	}

	/**
	 * Whatever rule derived the table, the class it sends a mixin to — the one home it names, or the same number when
	 * it names none — was written in the method vanilla's class was written in, and captures every local vanilla's
	 * captured. The one allowance is a class the table keeps at its number because a patch took a capture away
	 * ({@link MergedBaseAnonymousDrift#CAPTURE_ONLY}), and only while no sibling carries both.
	 */
	@Test
	void everyHomeWasWrittenWhereVanillasClassWasAndCapturesWhatItCaptured() throws IOException {
		read();
		List<String> wrong = new ArrayList<>();
		for (String name : new TreeSet<>(vanillaShapes.keySet())) {
			if (MergedBaseAnonymousDrift.RESHAPED.contains(name)) continue;
			List<String> homes = MergedBaseAnonymousDrift.RELOCATED.get(name);
			if (homes != null && homes.size() != 1) continue;
			String home = homes == null ? name : homes.get(0);
			Shape v = vanillaShapes.get(name), h = mergedShapes.get(home);
			if (h != null && carries(h, v)) continue;
			if (homes == null && MergedBaseAnonymousDrift.CAPTURE_ONLY.contains(name)
					&& siblings(name).stream().noneMatch(s -> carries(mergedShapes.get(s), v))) continue;
			wrong.add(name + " -> " + home + " (vanilla: " + describe(v) + "; there: " + (h == null ? "absent" : describe(h)) + ")");
		}
		assertEquals(List.of(), wrong, "homes that are not the class vanilla compiled");
	}

	/** Several homes for one name are a coin flip the reader declines; only classes nothing can tell apart may share a row. */
	@Test
	void aRelocatedRowListsOnlyCandidatesNothingTellsApart() throws IOException {
		read();
		List<String> distinguishable = new ArrayList<>();
		for (Map.Entry<String, List<String>> row : new TreeMap<>(MergedBaseAnonymousDrift.RELOCATED).entrySet()) {
			Set<Shape> shapes = new HashSet<>();
			for (String candidate : row.getValue()) shapes.add(mergedShapes.get(candidate));
			if (shapes.size() > 1) distinguishable.add(row.getKey() + " -> " + row.getValue());
		}
		assertEquals(List.of(), distinguishable, "RELOCATED rows whose candidates differ in what javac recorded about them");
	}

	/**
	 * A vanilla class whose own number holds something else, while exactly one sibling — that no vanilla class keeps
	 * as its own twin — is its exact twin, went to that sibling, and the table must say so.
	 */
	@Test
	void aClassWhoseOnlyTwinIsElsewhereIsSentThere() throws IOException {
		read();
		Set<String> keptByTwins = new HashSet<>();
		for (String name : vanillaShapes.keySet()) if (mergedShapes.get(name).twinOf(vanillaShapes.get(name))) keptByTwins.add(name);
		List<String> wrong = new ArrayList<>();
		for (String name : new TreeSet<>(vanillaShapes.keySet())) {
			if (keptByTwins.contains(name)) continue;
			List<String> twins = new ArrayList<>();
			for (String sibling : siblings(name)) {
				if (!keptByTwins.contains(sibling) && mergedShapes.get(sibling).twinOf(vanillaShapes.get(name))) twins.add(sibling);
			}
			if (twins.size() != 1) continue;
			if (!twins.equals(MergedBaseAnonymousDrift.RELOCATED.get(name))) {
				wrong.add(name + " -> " + twins.get(0) + " (table: " + MergedBaseAnonymousDrift.RELOCATED.get(name) + ")");
			}
		}
		assertEquals(List.of(), wrong, "classes the table does not send to their one exact twin");
	}

	/** One home holds one class: never two vanilla classes', nor that of a class the table keeps at that number. */
	@Test
	void noHomeIsGivenTwice() throws IOException {
		read();
		Map<String, String> owner = new TreeMap<>();
		List<String> twice = new ArrayList<>();
		for (String name : new TreeSet<>(vanillaShapes.keySet())) {
			if (MergedBaseAnonymousDrift.RESHAPED.contains(name)) continue;
			List<String> homes = MergedBaseAnonymousDrift.RELOCATED.get(name);
			if (homes != null && homes.size() != 1) continue;
			String home = homes == null ? name : homes.get(0);
			String other = owner.putIfAbsent(home, name);
			if (other != null) twice.add(home + " is home to both " + other + " and " + name);
		}
		assertEquals(List.of(), twice);
	}

	private static boolean carries(Shape there, Shape vanilla) {
		return there.enclosingMethod().equals(vanilla.enclosingMethod()) && there.captureNames().containsAll(vanilla.captureNames());
	}

	private static String describe(Shape shape) {
		return "in " + (shape.enclosingMethod().isEmpty() ? "an initializer" : shape.enclosingMethod()) + ", captures "
				+ shape.captureNames();
	}

	private static List<String> narrowed(List<String> candidates, java.util.function.Predicate<Shape> closer) {
		if (candidates.size() < 2) return candidates;
		List<String> narrower = new ArrayList<>();
		for (String candidate : candidates) if (closer.test(mergedShapes.get(candidate))) narrower.add(candidate);
		return narrower.isEmpty() ? candidates : narrower;
	}

	/** The base's anonymous classes of {@code name}'s outer class, {@code name} included, sorted. */
	private static List<String> siblings(String name) {
		String outer = name.substring(0, name.lastIndexOf('$') + 1);
		List<String> out = new ArrayList<>();
		for (String other : mergedShapes.keySet()) {
			if (other.startsWith(outer) && other.substring(outer.length()).chars().allMatch(Character::isDigit)) out.add(other);
		}
		Collections.sort(out);
		return out;
	}

	private static Map<String, Shape> shapes(Path jar) throws IOException {
		Map<String, Shape> out = new HashMap<>();
		try (ZipFile zip = new ZipFile(jar.toFile())) {
			for (ZipEntry entry : zip.stream().toList()) {
				if (!ANONYMOUS.matcher(entry.getName()).matches()) continue;
				ClassNode node;
				try (InputStream in = zip.getInputStream(entry)) {
					node = new ClassNode();
					new ClassReader(in.readAllBytes()).accept(node, ClassReader.SKIP_DEBUG | ClassReader.SKIP_FRAMES);
				}
				Set<String> methods = new TreeSet<>();
				List<String> references = new ArrayList<>();
				String ctor = "";
				for (MethodNode m : node.methods) {
					if ("<init>".equals(m.name)) {
						ctor = m.desc;
						continue;
					}
					if (!"<clinit>".equals(m.name)) methods.add(m.name + m.desc);
					for (AbstractInsnNode insn : m.instructions) {
						if (insn instanceof MethodInsnNode call) references.add(owner(call.owner, node.name) + "." + call.name + call.desc);
						else if (insn instanceof FieldInsnNode field) references.add(owner(field.owner, node.name) + "." + field.name + ":" + field.desc);
					}
				}
				Collections.sort(references);
				Set<String> captures = new TreeSet<>();
				for (FieldNode f : node.fields) if (f.name.startsWith("val$") || f.name.startsWith("this$")) captures.add(f.name + ":" + f.desc);
				out.put(node.name, new Shape(node.superName, methods, ctor, captures,
						node.outerMethod == null ? "" : node.outerMethod, List.copyOf(references)));
			}
		}
		return out;
	}

	/** The class itself and every anonymous class are written as what renumbering cannot change. */
	private static String owner(String owner, String self) {
		if (owner.equals(self)) return "<self>";
		return ANONYMOUS_NAME.matcher(owner).matches() ? "<anonymous>" : owner;
	}
}
