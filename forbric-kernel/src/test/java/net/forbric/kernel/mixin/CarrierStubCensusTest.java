package net.forbric.kernel.mixin;

import static org.junit.jupiter.api.Assertions.*;

import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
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
import org.objectweb.asm.tree.ClassNode;
import org.objectweb.asm.tree.MethodNode;

/**
 * Re-derives {@code carrier-stubs.txt} — every method of the base, as Mixin sees it after the vanilla twins
 * ({@link TestFixtures#twinnedBase()}), that is a pure delegating stub to a same-name overload
 * the CARRIER added (vanilla has the stub's signature and not the overload's), and one that works an argument out first
 * where the carrier only pointed vanilla's own calls of that signature at the overload — and asserts the shipped table
 * equals it.
 * MixinStubRebind moves an injector only along a row here: where vanilla has both overloads itself, a mod that chose the
 * short one meant it. Each row also says what NeoForge's OWN patched class (the raw base, before the twins) has at the
 * stub's signature ({@link MixinStubRebind.Shape}) — whether a NeoForge mod was compiled against code there or against the
 * same stub. Only a twin can make the two differ: AxeItem's evaluateNewBlockState is vanilla's signature delegating to
 * NeoForge's widened overload in the twinned class, and that overload alone, a body, in NeoForge's own.
 */
class CarrierStubCensusTest {
	private static final Path BASE = TestFixtures.stagedBase();
	private static final Path MC = TestFixtures.minecraftDir();
	/** NeoForge's patched game, the reference a NeoForge mod was compiled against (on the genuine base, the base itself). */
	private static final Path NEO = TestFixtures.stagedBase();
	private static final Path VANILLA = MC.resolve("versions/26.2/26.2.jar");
	private static final Path NEO_RUNTIME = TestFixtures.stagedRoot().resolve(TestFixtures.NEO_CARRIER_JAR);
	private static final Path KERNEL_MAIN = mainClasses();
    private static Path mainClasses(){
        try{return Path.of(MixinStubRebind.class.getProtectionDomain().getCodeSource().getLocation().toURI());}
        catch(Exception invalid){throw new IllegalStateException("The census needs the actual compiled kernel",invalid);}
    }
	private static final Path KERNEL_RUNTIME = Path.of(System.getProperty("forbric.test.runtimeClasses", "build/classes/java/runtime"));

	@Test void theShippedTableIsExactlyWhatTheArtifactsSay() throws Exception {
		TestFixtures.requireFile(Fixture.STAGED, BASE, "the base and the vanilla jar required");
		Path twinned = TestFixtures.twinnedBase();
		TestFixtures.require(Fixture.MC_LIBRARIES, Files.isRegularFile(VANILLA), "staged base and vanilla jar required");
		// The rows themselves need only the base and vanilla; each row's neo= column needs NeoForge's patched game.
		boolean carriers = Files.isRegularFile(NEO);
		Map<String, ClassNode> vanilla = read(VANILLA, true);
		// Who calls what, by name and descriptor whatever the owner: in vanilla, and in the patched game the kernel runs.
		Map<String, Set<String>> vanillaCalls = callers(List.of(VANILLA));
		Map<String, Set<String>> mergedCalls = null;   // read on the first stub that works an argument out
		TreeSet<String> rows = new TreeSet<>();
		try (ZipFile zip = new ZipFile(twinned.toFile()); ZipFile neo = carriers ? new ZipFile(NEO.toFile()) : null) {
			for (ZipEntry entry : Collections.list(zip.entries())) {
				if (!entry.getName().endsWith(".class") || !entry.getName().startsWith("net/minecraft/")) continue;
				ClassNode merged = new ClassNode();
				new ClassReader(zip.getInputStream(entry).readAllBytes()).accept(merged, ClassReader.SKIP_DEBUG | ClassReader.SKIP_FRAMES);
				ClassNode original = vanilla.get(merged.name);
				if (original == null) continue;
				for (MethodNode stub : merged.methods) {
					// A compiler's generic bridge forwards to its typed overload too, and is no carrier's doing.
					if ((stub.access & (org.objectweb.asm.Opcodes.ACC_BRIDGE | org.objectweb.asm.Opcodes.ACC_SYNTHETIC)) != 0) continue;
					MixinStubRebind.Delegation delegation = MixinStubRebind.delegation(merged, stub);
					if (delegation == null) continue;
					// A stub that works an argument out heads a row only where the carrier pointed vanilla's own calls at
					// the body and nothing else: every caller of the body in the patched game is a method that calls the
					// stub's signature in vanilla. There a mod's injector runs exactly where it runs on vanilla; left on
					// the stub, nothing reaches it (see MixinStubRebind.Delegation).
					if (delegation.computed()) {
						if (mergedCalls == null) {
							TestFixtures.require(Fixture.GAME_SIDE, Files.isDirectory(KERNEL_RUNTIME), "the patched game's callers include the kernel's");
							mergedCalls = callers(List.of(twinned, NEO_RUNTIME, KERNEL_MAIN, KERNEL_RUNTIME));
						}
						String self = merged.name + "#" + stub.name + stub.desc;
						Set<String> fromVanilla = vanillaCalls.getOrDefault(stub.name + stub.desc, Set.of());
						Set<String> fromMerged = new java.util.HashSet<>(mergedCalls.getOrDefault(
								delegation.delegate().name + delegation.delegate().desc, Set.of()));
						fromMerged.remove(self);
						if (fromMerged.isEmpty() || !fromVanilla.containsAll(fromMerged)) continue;
					}
					String delegate = delegation.delegate().desc;
					if (!declares(original, stub.name, stub.desc) || declares(original, delegation.delegate().name, delegate)) continue;
					String row = merged.name + "#" + stub.name + stub.desc + " -> " + delegate;
					rows.add(!carriers ? row : row
							+ " neo=" + MixinStubRebind.Shape.of(entry(neo, merged.name), stub.name, stub.desc, delegate).token);
				}
			}
		}
		List<String> shipped = new ArrayList<>();
		try (InputStream in = MixinStubRebind.class.getResourceAsStream(MixinStubRebind.TABLE)) {
			assertNotNull(in, MixinStubRebind.TABLE + " is missing");
			for (String line : new String(in.readAllBytes(), StandardCharsets.UTF_8).split("\n")) {
				if (!line.isBlank() && !line.startsWith("#")) shipped.add(line.trim());
			}
		}
		if (!carriers) {
			assertEquals(rows, new TreeSet<>(shipped.stream().map(line -> line.replaceAll(" neo=\\S+", "")).toList()),
					"carrier-stubs.txt's rows must equal what the staged base and vanilla say");
			TestFixtures.require(Fixture.STAGED, carriers, "NeoForge's patched game jar required for the neo= column");
		}
		if (System.getenv("FORBRIC_WRITE_CARRIER_STUBS") != null) {
			Path out = Path.of("src/main/resources" + MixinStubRebind.TABLE);
			Files.writeString(out, "# Generated by CarrierStubCensusTest (FORBRIC_WRITE_CARRIER_STUBS=1): delegating stubs of the base (after\n"
					+ "# the vanilla twins) to a same-name overload the carrier added. MixinStubRebind moves an injector only along these\n"
					+ "# rows: a Fabric mod's on every row; a NeoForge (neo=) mod's only where NeoForge's own patched class\n"
					+ "# ran that selector on code - body (vanilla's signature is the body there, first of its name), descriptor-body\n"
					+ "# (a body, declared after another overload: a descriptor selector only), overload-body (only the widened\n"
					+ "# overload is there: a name-only selector only). stub (the carrier keeps the same stub) and absent never move.\n"
					+ String.join("\n", rows) + "\n");
		}
		assertEquals(rows, new TreeSet<>(shipped), "carrier-stubs.txt must equal what the staged base, vanilla and NeoForge's "
				+ "patched game say; regenerate with FORBRIC_WRITE_CARRIER_STUBS=1 after a base rebuild");
		// NeoForge added the overloads, so a Fabric mod (compiled against vanilla's bodies) moves and a NeoForge mod does not.
		assertRow(rows, "net/minecraft/client/resources/model/ModelManager#loadModels(", "neo=stub");
		assertRow(rows, "net/minecraft/client/resources/model/ModelManager#discoverModelDependencies(", "neo=stub");
		assertRow(rows, "net/minecraft/world/level/ServerExplosion#hurtEntities(", "neo=stub");
		assertRow(rows, "net/minecraft/client/multiplayer/ClientLevel#addBreakingBlockEffect(", "neo=stub");
		assertRow(rows, "net/minecraft/world/entity/player/Player#getDestroySpeed(", "neo=stub");
		// The one row a twin makes: VanillaMemberTwinInjector gives AxeItem vanilla's evaluateNewBlockState back as a stub
		// over NeoForge's widened overload, which NeoForge's own class has alone, as a body. A NeoForge mod's name-only
		// selector ran there; read post-twin it would say stub, and such a selector would bind the twin.
		assertRow(rows, "net/minecraft/world/item/AxeItem#evaluateNewBlockState(", "neo=overload-body");
		// No constructor heads a row: a twin constructor forwards with this(…), which delegation() reads as a construction,
		// so MixinStubRebind moves no injector off one (VanillaMemberTwinInjector's census twin of LootPool's five-argument
		// constructor among them). A Fabric injector on vanilla's constructor binds the twin itself, after NeoForge's body ran.
		assertTrue(rows.stream().noneMatch(r -> r.contains("#<init>(")), rows.toString());
		// MinecraftForge's stubs are not NeoForge's: NeoForge kept PackDetector's and MultiPartModel's signatures as bodies.
		for (String gone : List.of("net/minecraft/server/packs/repository/PackDetector#detectPackResources(",
				"net/minecraft/client/renderer/block/dispatch/multipart/MultiPartModel#collectParts(")) {
			assertTrue(rows.stream().noneMatch(r -> r.startsWith(gone)), gone);
		}
		// Stubs that work an argument out, which nothing in the game calls: LiquidBounce's sweep-attack sound, and
		// ViaFabricPlus' old fluid physics and collision bounce, hang on the vanilla signature.
		assertRow(rows, "net/minecraft/world/entity/player/Player#doSweepAttack(", "neo=stub");
		assertRow(rows, "net/minecraft/world/entity/EntityFluidInteraction#update(", "neo=stub");
		assertRow(rows, "net/minecraft/world/entity/Entity#restituteMovementAfterCollisions(", "neo=stub");
		// The rows gate-m46 and gate-m9 G1 rebind end to end.
		for (String gated : List.of("net/minecraft/world/entity/LivingEntity#randomTeleport(", "net/minecraft/locale/Language#loadFromJson(",
				"net/minecraft/locale/Language#parseTranslations(", "net/minecraft/client/resources/language/ClientLanguage#appendFrom(",
				"net/minecraft/world/entity/LivingEntity#canGlide(", "net/minecraft/world/SimpleContainer#setItem(",
				"net/minecraft/world/level/block/entity/BaseContainerBlockEntity#setItem(")) {
			assertTrue(rows.stream().anyMatch(r -> r.startsWith(gated)), gated);
		}
		// Not one whose body NeoForge's own code calls besides: its registry snapshot calls MappedRegistry.register(int, …)
		// directly, and fabric-registry-sync's add-entry callback stays on register(ResourceKey, …), where it fires on Fabric.
		assertTrue(rows.stream().noneMatch(r -> r.startsWith("net/minecraft/core/MappedRegistry#register(")), rows.toString());
	}

	private static void assertRow(TreeSet<String> rows, String head, String columns) {
		List<String> matching = rows.stream().filter(r -> r.startsWith(head)).toList();
		assertEquals(1, matching.size(), head + ": " + matching);
		assertTrue(matching.getFirst().endsWith(" " + columns), matching.getFirst());
	}

	private static ClassNode entry(ZipFile jar, String name) throws Exception {
		ZipEntry entry = jar.getEntry(name + ".class");
		if (entry == null) return null;
		ClassNode node = new ClassNode();
		new ClassReader(jar.getInputStream(entry).readAllBytes()).accept(node, ClassReader.SKIP_DEBUG | ClassReader.SKIP_FRAMES);
		return node;
	}

	/**
	 * Every method of {@code code} (jars or class directories) that calls a method or takes a handle to it, by the
	 * callee's {@code name + descriptor} — whatever the owner, so a call through any type counts.
	 */
	private static Map<String, Set<String>> callers(List<Path> code) throws Exception {
		Map<String, Set<String>> out = new HashMap<>();
		for (Path source : code) {
			List<byte[]> classes = new ArrayList<>();
			if (Files.isDirectory(source)) {
				try (java.util.stream.Stream<Path> files = Files.walk(source)) {
					for (Path f : files.filter(p -> p.toString().endsWith(".class")).toList()) classes.add(Files.readAllBytes(f));
				}
			} else {
				try (ZipFile zip = new ZipFile(source.toFile())) {
					for (ZipEntry entry : Collections.list(zip.entries())) {
						if (entry.getName().endsWith(".class") && !entry.getName().startsWith("META-INF/")) {
							classes.add(zip.getInputStream(entry).readAllBytes());
						}
					}
				}
			}
			for (byte[] bytes : classes) {
				ClassNode node = new ClassNode();
				new ClassReader(bytes).accept(node, ClassReader.SKIP_DEBUG | ClassReader.SKIP_FRAMES);
				for (MethodNode method : node.methods) {
					if (method.instructions == null) continue;
					String caller = node.name + "#" + method.name + method.desc;
					for (org.objectweb.asm.tree.AbstractInsnNode insn : method.instructions) {
						List<org.objectweb.asm.Handle> handles = new ArrayList<>();
						if (insn instanceof org.objectweb.asm.tree.MethodInsnNode call) {
							out.computeIfAbsent(call.name + call.desc, k -> new java.util.HashSet<>()).add(caller);
						} else if (insn instanceof org.objectweb.asm.tree.InvokeDynamicInsnNode indy) {
							for (Object argument : indy.bsmArgs) if (argument instanceof org.objectweb.asm.Handle h) handles.add(h);
						} else if (insn instanceof org.objectweb.asm.tree.LdcInsnNode ldc && ldc.cst instanceof org.objectweb.asm.Handle h) {
							handles.add(h);
						}
						for (org.objectweb.asm.Handle h : handles) {
							out.computeIfAbsent(h.getName() + h.getDesc(), k -> new java.util.HashSet<>()).add(caller);
						}
					}
				}
			}
		}
		return out;
	}

	private static boolean declares(ClassNode node, String name, String desc) {
		for (MethodNode m : node.methods) if (m.name.equals(name) && m.desc.equals(desc)) return true;
		return false;
	}

	private static Map<String, ClassNode> read(Path jar, boolean skipCode) throws Exception {
		Map<String, ClassNode> out = new HashMap<>();
		try (ZipFile zip = new ZipFile(jar.toFile())) {
			for (ZipEntry entry : Collections.list(zip.entries())) {
				if (!entry.getName().endsWith(".class") || !entry.getName().startsWith("net/minecraft/")) continue;
				ClassNode node = new ClassNode();
				new ClassReader(zip.getInputStream(entry).readAllBytes()).accept(node, skipCode ? ClassReader.SKIP_CODE : 0);
				out.put(node.name, node);
			}
		}
		return out;
	}
}
