/* Copyright 2026 The Forbric Project. Licensed under the Apache License, Version 2.0. */
package net.forbric.kernel.transform;

import static org.junit.jupiter.api.Assertions.*;

import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;

import net.forbric.kernel.TestFixtures;
import net.forbric.kernel.TestFixtures.Fixture;
import org.junit.jupiter.api.Test;
import org.objectweb.asm.ClassReader;
import org.objectweb.asm.Opcodes;
import org.objectweb.asm.Type;
import org.objectweb.asm.tree.ClassNode;
import org.objectweb.asm.tree.MethodNode;

/**
 * Re-derives {@code vanilla-delegate-twins.txt} from the vanilla jar and the staged base and asserts the shipped table
 * equals it. A row is a vanilla method M the base's class does not declare (a lambda, an accessor, a bridge or a member
 * of an anonymous class is no API a mod calls), where the base's class declares exactly one method of M's name, its
 * staticness and its return type whose parameters are M's followed by more, every one of those an {@code Optional},
 * {@code OptionalInt}, {@code OptionalLong} or {@code OptionalDouble} — the one kind of appended parameter that has a
 * value meaning "not given": its {@code empty()}. Neither may be abstract or native: the twin is a body that calls the
 * other. {@link VanillaMemberTwinInjector} adds each row's M back as a stub that forwards to that overload.
 *
 * <p>The re-signed members whose appended parameters have no such value (a {@code boolean}, an {@code int}, a type of
 * the carrier's) are printed, not tabled: a default for them would be a guess at NeoForge's semantics. A mod calling one
 * is named by {@code NativeOnlyMemberAudit} instead.
 *
 * <p>Regenerate with {@code FORBRIC_WRITE_VANILLA_DELEGATE_TWINS=1} after a base rebuild.
 */
class VanillaDelegateTwinCensusTest {
	private static final Path BASE = TestFixtures.stagedBase();
	private static final Path VANILLA = TestFixtures.vanillaJar();
	private static final String NATIVE_ONLY = "/net/forbric/kernel/mixin/native-only-methods.txt";
	private static final Set<String> EMPTYABLE = Set.of("Ljava/util/Optional;", "Ljava/util/OptionalInt;",
			"Ljava/util/OptionalLong;", "Ljava/util/OptionalDouble;");

	@Test
	void theShippedTableIsExactlyWhatTheArtifactsSay() throws Exception {
		TestFixtures.requireFile(Fixture.STAGED, BASE, "the base is not staged: " + BASE);
		TestFixtures.require(Fixture.MC_LIBRARIES, Files.isRegularFile(VANILLA), "no vanilla 26.2 jar at " + VANILLA);
		Map<String, ClassNode> vanilla = read(VANILLA), base = read(BASE);

		TreeSet<String> rows = new TreeSet<>();
		List<String> unprovable = new ArrayList<>();
		for (ClassNode original : vanilla.values()) {
			ClassNode merged = base.get(original.name);
			if (merged == null || anonymous(original.name)) continue;
			for (MethodNode method : original.methods) {
				if (!candidate(method) || declares(merged, method.name, method.desc)) continue;
				List<MethodNode> extended = new ArrayList<>();
				for (MethodNode live : merged.methods) if (extendsWithParameters(method, live)) extended.add(live);
				if (extended.size() != 1) continue;
				MethodNode live = extended.getFirst();
				String member = original.name + "#" + method.name + method.desc;
				if (!appendsOnlyEmptyables(method.desc, live.desc) || !candidate(live)) {
					String builderSpec = "<init>".equals(method.name) ? builderSpec(merged, method, base) : null;
					if (builderSpec != null) {
						rows.add(member + " -> builder " + builderSpec + accessWords(method.access));
					} else {
						unprovable.add(member + " -> " + live.desc);
					}
					continue;
				}
				rows.add(member + " -> " + live.desc + accessWords(method.access));
			}
		}
		System.out.println("[census] re-signed by appending parameters with no empty value — not twinned:\n  "
				+ String.join("\n  ", unprovable));

		// Every row is a member the base lost and Fabric's own game has: a fabric row of the native-only census.
		Set<String> nativeOnly = fabricRows();
		for (String row : rows) {
			String member = row.substring(0, row.indexOf(" -> "));
			assertTrue(nativeOnly.contains(member), member + " is a fabric row of native-only-methods.txt");
			for (VanillaMemberTwinInjector.Row hand : VanillaMemberTwinInjector.ROWS) {
				assertNotEquals(hand.owner() + "#" + hand.name() + hand.desc(), member, "a hand-written row already adds it");
			}
		}

		List<String> shipped = new ArrayList<>();
		try (InputStream in = VanillaMemberTwinInjector.class.getResourceAsStream(VanillaMemberTwinInjector.CENSUS)) {
			assertNotNull(in, VanillaMemberTwinInjector.CENSUS + " is missing");
			for (String line : new String(in.readAllBytes(), StandardCharsets.UTF_8).split("\n")) {
				if (!line.isBlank() && !line.startsWith("#")) shipped.add(line.strip());
			}
		} finally {
			if (System.getenv("FORBRIC_WRITE_VANILLA_DELEGATE_TWINS") != null) {
				Files.writeString(Path.of("src/main/resources" + VanillaMemberTwinInjector.CENSUS),
						"# Generated by VanillaDelegateTwinCensusTest (FORBRIC_WRITE_VANILLA_DELEGATE_TWINS=1): vanilla methods the\n"
						+ "# base's class does not declare, where it declares exactly one method of that name, staticness and return\n"
						+ "# type taking vanilla's parameters followed by Optional, OptionalInt, OptionalLong or OptionalDouble ones\n"
						+ "# only. VanillaMemberTwinInjector adds vanilla's method back as a stub forwarding to that overload with\n"
						+ "# each appended parameter's empty() (a constructor with this(...)), where the class lacks it.\n"
						+ "# <owner>#<name><vanilla descriptor> -> <overload descriptor> [vanilla's access words]\n"
						+ String.join("\n", rows) + "\n");
			}
		}
		assertEquals(rows, new TreeSet<>(shipped), "vanilla-delegate-twins.txt must equal what the staged base and vanilla say; "
				+ "regenerate with FORBRIC_WRITE_VANILLA_DELEGATE_TWINS=1 after a base rebuild");
		// Today's one: NeoForge appended Optional<String> name to LootPool's private constructor.
		assertTrue(rows.stream().anyMatch(r -> r.startsWith("net/minecraft/world/level/storage/loot/LootPool#<init>(")
				&& r.endsWith("Ljava/util/Optional;)V private")), rows.toString());
	}

	/** A member a mod names: not a lambda, an accessor or a bridge, and with a body to forward from or to. */
	private static boolean candidate(MethodNode method) {
		return (method.access & (Opcodes.ACC_SYNTHETIC | Opcodes.ACC_BRIDGE | Opcodes.ACC_ABSTRACT | Opcodes.ACC_NATIVE)) == 0
				&& !method.name.startsWith("lambda$") && !method.name.startsWith("access$");
	}

	/** Same name, staticness and return type, and {@code method}'s parameters followed by at least one more. */
	private static boolean extendsWithParameters(MethodNode method, MethodNode live) {
		if (!live.name.equals(method.name) || ((live.access ^ method.access) & Opcodes.ACC_STATIC) != 0) return false;
		if (!Type.getReturnType(live.desc).equals(Type.getReturnType(method.desc))) return false;
		Type[] own = Type.getArgumentTypes(method.desc), wider = Type.getArgumentTypes(live.desc);
		if (wider.length <= own.length) return false;
		for (int i = 0; i < own.length; i++) if (!own[i].equals(wider[i])) return false;
		return true;
	}

	/**
	 * When {@code merged} declares {@code <init>(L<owner>$Builder;)V}, checks whether {@code <owner>$Builder} has a
	 * unique constructor matching a prefix of {@code method}'s parameters and a unique non-private, non-static fluent
	 * setter returning {@code Builder} for each remaining parameter.
	 */
	private static String builderSpec(ClassNode merged, MethodNode method, Map<String, ClassNode> base) {
		String builderOwner = merged.name + "$Builder";
		if (!declares(merged, "<init>", "(L" + builderOwner + ";)V")) return null;
		ClassNode builder = base.get(builderOwner);
		if (builder == null) return null;
		Type[] own = Type.getArgumentTypes(method.desc);
		MethodNode matchedCtor = null;
		int prefixLen = -1;
		for (MethodNode ctor : builder.methods) {
			if (!"<init>".equals(ctor.name) || (ctor.access & Opcodes.ACC_PRIVATE) != 0) continue;
			Type[] bArgs = Type.getArgumentTypes(ctor.desc);
			if (bArgs.length > own.length) continue;
			boolean prefix = true;
			for (int i = 0; i < bArgs.length; i++) {
				if (!bArgs[i].equals(own[i])) { prefix = false; break; }
			}
			if (!prefix) continue;
			if (bArgs.length > prefixLen) {
				matchedCtor = ctor;
				prefixLen = bArgs.length;
			} else if (bArgs.length == prefixLen) {
				return null; // ambiguous builder constructor
			}
		}
		if (matchedCtor == null) return null;
		String builderDesc = "L" + builderOwner + ";";
		List<String> setters = new ArrayList<>();
		for (int i = prefixLen; i < own.length; i++) {
			String wantDesc = "(" + own[i].getDescriptor() + ")" + builderDesc;
			String found = null;
			for (MethodNode m : builder.methods) {
				if ((m.access & (Opcodes.ACC_PRIVATE | Opcodes.ACC_STATIC | Opcodes.ACC_SYNTHETIC | Opcodes.ACC_BRIDGE)) != 0) continue;
				if (!wantDesc.equals(m.desc)) continue;
				if (found != null) return null; // ambiguous fluent setter for this parameter type
				found = m.name;
			}
			if (found == null) return null;
			setters.add(found);
		}
		return builderOwner + matchedCtor.desc + (setters.isEmpty() ? "" : "!" + String.join(",", setters));
	}

	private static boolean appendsOnlyEmptyables(String desc, String live) {
		Type[] own = Type.getArgumentTypes(desc), wider = Type.getArgumentTypes(live);
		for (int i = own.length; i < wider.length; i++) if (!EMPTYABLE.contains(wider[i].getDescriptor())) return false;
		return true;
	}

	private static String accessWords(int access) {
		StringBuilder out = new StringBuilder();
		if ((access & Opcodes.ACC_PUBLIC) != 0) out.append(" public");
		if ((access & Opcodes.ACC_PROTECTED) != 0) out.append(" protected");
		if ((access & Opcodes.ACC_PRIVATE) != 0) out.append(" private");
		if ((access & Opcodes.ACC_STATIC) != 0) out.append(" static");
		if ((access & Opcodes.ACC_FINAL) != 0) out.append(" final");
		if ((access & Opcodes.ACC_SYNCHRONIZED) != 0) out.append(" synchronized");
		if ((access & Opcodes.ACC_VARARGS) != 0) out.append(" varargs");
		return out.toString();
	}

	/** An anonymous class: javac names it by a number after its host's {@code $}. */
	private static boolean anonymous(String internalName) {
		String simple = internalName.substring(internalName.lastIndexOf('$') + 1);
		return internalName.indexOf('$') >= 0 && !simple.isEmpty() && simple.chars().allMatch(Character::isDigit);
	}

	private static boolean declares(ClassNode node, String name, String desc) {
		for (MethodNode m : node.methods) if (m.name.equals(name) && m.desc.equals(desc)) return true;
		return false;
	}

	private static Set<String> fabricRows() throws Exception {
		Set<String> out = new HashSet<>();
		try (InputStream in = VanillaDelegateTwinCensusTest.class.getResourceAsStream(NATIVE_ONLY)) {
			assertNotNull(in, NATIVE_ONLY + " is missing");
			for (String line : new String(in.readAllBytes(), StandardCharsets.UTF_8).split("\n")) {
				if (line.startsWith("fabric ") && line.indexOf('#') > 0) out.add(line.substring("fabric ".length()).strip());
			}
		}
		return out;
	}

	/** Every class of {@code jar} in vanilla's packages, without code. */
	private static Map<String, ClassNode> read(Path jar) throws Exception {
		Map<String, ClassNode> out = new HashMap<>();
		try (ZipFile zip = new ZipFile(jar.toFile())) {
			for (ZipEntry entry : Collections.list(zip.entries())) {
				String name = entry.getName();
				if (!name.endsWith(".class") || !(name.startsWith("net/minecraft/") || name.startsWith("com/mojang/"))) continue;
				ClassNode node = new ClassNode();
				try (InputStream in = zip.getInputStream(entry)) {
					new ClassReader(in.readAllBytes()).accept(node, ClassReader.SKIP_CODE | ClassReader.SKIP_DEBUG | ClassReader.SKIP_FRAMES);
				}
				out.put(node.name, node);
			}
		}
		return out;
	}
}
