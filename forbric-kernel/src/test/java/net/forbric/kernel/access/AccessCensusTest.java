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

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.StringReader;
import java.nio.charset.StandardCharsets;
import java.util.List;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.objectweb.asm.ClassWriter;
import org.objectweb.asm.MethodVisitor;
import org.objectweb.asm.Opcodes;

import net.fabricmc.api.EnvType;
import net.forbric.api.Ecosystem;
import net.forbric.api.ModCatalog;
import net.forbric.kernel.transform.TransformContext;

/** Directives that meet no member: counted per kind with the jar they came from, named, and marked by jar. */
@org.junit.jupiter.api.parallel.ResourceLock("ModCatalog")
class AccessCensusTest {
	private static final String OWNER = "com/example/Target";
	private static final TransformContext CTX = new TransformContext(EnvType.CLIENT, false, "intermediary");
	private List<ModCatalog.Entry> previous;

	@BeforeEach
	void fresh() {
		previous = ModCatalog.everything();
		AccessCensus.reset();
	}

	@AfterEach
	void restore() {
		AccessCensus.reset();
		ModCatalog.publish(previous);
	}

	@Test
	void anAtLineNamingAMissingMemberIsCountedWithItsJar() throws Exception {
		List<AtDirective> directives = AccessTransformerParser.parse(new StringReader(
				"public com.example.Target secret\n"		  // exists
				+ "public com.example.Target nope\n"		  // missing field: stale
				+ "public com.example.Target gone()V\n"	   // missing method: stale
				+ "public com.example.Target hidden(I)V\n"	// hidden exists as ()V: re-typed
				+ "public com.example.Target *\n"), "x.jar"); // wildcard: always matches
		new AccessTransformer(directives).transform("com.example.Target", sampleClass(), CTX);
		List<AccessCensus.Unmatched> entries = AccessCensus.entries();
		assertEquals(3, entries.size(), entries.toString());
		for (AccessCensus.Unmatched u : entries) {
			assertEquals("AT", u.kind());
			assertEquals("x.jar", u.source());
		}
		assertTrue(entries.get(0).directive().contains("nope") && !entries.get(0).retyped(), entries.toString());
		assertTrue(entries.get(1).directive().contains("gone()V") && !entries.get(1).retyped(), entries.toString());
		assertTrue(entries.get(2).directive().contains("hidden(I)V") && !entries.get(2).retyped() && entries.get(2).namePresent(),
				"an AT method present under another descriptor is reported but not judged: " + entries);
	}

	@Test
	void anAccessWidenerEntryNamingAMissingMemberIsCountedWithItsJar() throws Exception {
		String widener = "accessWidener\tv2\tintermediary\n"
				+ "accessible\tfield\tcom/example/Target\tsecret\tI\n"
				+ "accessible\tfield\tcom/example/Target\tsecret\tJ\n"	  // an int here: vanilla's own drift, not ours
				+ "accessible\tfield\tcom/example/Target\tlazy\tLjava/util/function/Supplier;\n"  // an ecosystem re-typed it
				+ "accessible\tfield\tcom/example/Target\titem\tLnet/minecraft/world/item/Item;\n"  // vanilla did
				+ "accessible\tfield\tcom/example/Target\tmissing\tI\n"
				+ "accessible\tmethod\tcom/example/Target\thidden\t(I)V\n"  // name present: not judged
				+ "accessible\tmethod\tcom/example/Target\tgone\t()V\n";
		ClassTweakerTransformer tweaker = ClassTweakerTransformer.createFrom(
				List.of(new ClassTweakerTransformer.File("y.jar", widener.getBytes(StandardCharsets.UTF_8))), (n, b) -> { });
		tweaker.transform("com.example.Target", sampleClass(), CTX);
		List<AccessCensus.Unmatched> entries = AccessCensus.entries();
		assertEquals(6, entries.size(), entries.toString());
		for (AccessCensus.Unmatched u : entries) {
			assertEquals("AW", u.kind());
			assertEquals("y.jar", u.source());
		}
		assertTrue(entries.stream().anyMatch(u -> u.directive().contains("missing") && !u.retyped()), entries.toString());
		assertTrue(entries.stream().anyMatch(u -> u.directive().contains("gone") && !u.retyped()), entries.toString());
		// The distinction that matters: a field vanilla itself re-typed between versions is a stale line a native
		// loader ignores the same way, while one an ecosystem re-typed is a cost this instance introduced.
		assertTrue(entries.stream().anyMatch(u -> u.directive().contains("secret J") && !u.retyped()
						&& "I".equals(u.presentAs())),
				"a field this Minecraft simply declares differently is not an ecosystem re-typing: " + entries);
		assertTrue(entries.stream().anyMatch(u -> u.directive().contains("lazy Ljava/util/function/Supplier;")
						&& u.retyped()),
				"a field whose descriptor names a carrier type is: " + entries);
		assertTrue(entries.stream().anyMatch(u -> u.directive().contains("item Lnet/minecraft/world/item/Item;")
						&& !u.retyped() && "Lnet/minecraft/core/Holder;".equals(u.presentAs())),
				"one object type for another, both vanilla, is the game's own drift and marks nobody: " + entries);
		assertTrue(entries.stream().anyMatch(u -> u.directive().contains("hidden (I)V") && !u.retyped() && u.namePresent()),
				"a widener METHOD present under another descriptor is not judged: " + entries);
	}

	@Test
	void reportMarksTheOwningJarAndNotACarrier() throws Exception {
		ModCatalog.publish(List.of(
				new ModCatalog.Entry(Ecosystem.NEOFORGE, "xmod", "X", "1", "", List.of(), "x.jar", "", ""),
				new ModCatalog.Entry(Ecosystem.NEOFORGE, "other", "Other", "1", "", List.of(), "other.jar", "", "")));
		AccessCensus.unmatched("AW", "x.jar", "field com/example/Target nope J", true, true);
		AccessCensus.unmatched("AW", "carrier:neoforge-runtime.jar", "field com/example/Target alsoNope J", true, true);
		AccessCensus.unmatched("AT", "other.jar", "public com/example/Target stale", false, false);
		AccessCensus.unmatched("AT", "other.jar", "public com/example/Target overload(I)V", false, true);
		AccessCensus.report();
		assertEquals(1, ModCatalog.failures().size(), "the carrier's own directive marks nobody, a stale one marks "
				+ "nobody");
		ModCatalog.Entry xmod = ModCatalog.failures().get(0);
		assertEquals("xmod", xmod.modId());
		assertEquals(ModCatalog.Status.DEGRADED, xmod.status());
		assertTrue(xmod.statusDetail().contains("nope"), xmod.statusDetail());
	}

	@Test
	void aClassEveryDirectiveMatchesCountsNothing() throws Exception {
		List<AtDirective> directives = AccessTransformerParser.parse(new StringReader("public com.example.Target secret\n"), "x.jar");
		new AccessTransformer(directives).transform("com.example.Target", sampleClass(), CTX);
		assertTrue(AccessCensus.entries().isEmpty());
	}

	@Test
	void aFormerRepairNameDoesNotHideAnUnrestoredAccessRule() {
		ModCatalog.publish(List.of(new ModCatalog.Entry(Ecosystem.FABRIC, "owner", "Owner", "1", "",
				List.of(), "owner.jar", "", "")));
		String directive = "field net/minecraft/world/level/chunk/ChunkGenerator featuresPerStep Ljava/util/function/Supplier;";
		AccessCensus.unmatched("AW", "owner.jar", directive, true, true);
		AccessCensus.report();
		assertEquals(1, ModCatalog.failures().size());
		assertTrue(ModCatalog.failures().getFirst().statusDetail().contains(directive));
		AccessCensus.restored("AW", "owner.jar", directive);
		assertTrue(AccessCensus.entries().isEmpty(), "only a replayed access rule can clear the miss");
	}

	private static byte[] sampleClass() {
		ClassWriter cw = new ClassWriter(0);
		cw.visit(Opcodes.V17, Opcodes.ACC_PUBLIC | Opcodes.ACC_FINAL, OWNER, null, "java/lang/Object", null);
		cw.visitField(Opcodes.ACC_PRIVATE | Opcodes.ACC_FINAL, "secret", "I", null, null).visitEnd();
		// A field an ECOSYSTEM re-typed: its descriptor names a class stock Minecraft does not ship (here NeoForge's
		// Lazy), so no version of the game ever declared it that way and the miss is a cost this instance introduced.
		cw.visitField(Opcodes.ACC_PRIVATE | Opcodes.ACC_FINAL, "lazy",
				"Lnet/neoforged/neoforge/common/util/Lazy;", null, null).visitEnd();
		// VANILLA's own drift, and the shape that made the old rule wrong: ItemStack.item became a Holder<Item>
		// in the game itself, on every base, so a mod carried forward names the old type and a native loader
		// ignores the line in exactly the same way. Both descriptors are object types, so only the carrier-package
		// test tells this apart from the row above.
		cw.visitField(Opcodes.ACC_PRIVATE | Opcodes.ACC_FINAL, "item", "Lnet/minecraft/core/Holder;", null, null)
				.visitEnd();
		MethodVisitor mv = cw.visitMethod(Opcodes.ACC_PRIVATE | Opcodes.ACC_FINAL, "hidden", "()V", null, null);
		mv.visitCode();
		mv.visitInsn(Opcodes.RETURN);
		mv.visitMaxs(0, 1);
		mv.visitEnd();
		cw.visitEnd();
		return cw.toByteArray();
	}

	/**
	 * A field the widener missed counts as re-typed by an ecosystem only when it now names the carrier's own package. On
	 * NeoForge's base that is NeoForge's alone: neither the base nor the carrier names a {@code net/minecraftforge/} class,
	 * so such a descriptor is no type this instance introduced (and a stale widener naming one is the mod's own drift).
	 */
	@Test
	void onlyNeoForgesOwnPackageCountsAsAnEcosystemReTyping() {
		assertTrue(AccessCensus.retypedByAnEcosystem(List.of("Lnet/neoforged/neoforge/common/util/Lazy;")));
		assertEquals(false, AccessCensus.retypedByAnEcosystem(List.of("Ljava/util/function/Supplier;")),
				"vanilla re-types fields between versions too: not an ecosystem's doing");
		assertEquals(false, AccessCensus.retypedByAnEcosystem(List.of("Lnet/minecraftforge/common/util/ClearableLazy;")),
				"no class of this instance is MinecraftForge's");
	}

	/**
	 * A Fabric widener's method line naming a method vanilla declares and NeoForge's game does not (a fabric row of the
	 * native-only census: vanilla's six-argument item-group constructor) is told apart from a line stale on every loader:
	 * its own loader widens it. Not a field line, not a transformer line, not a method the census does not list.
	 */
	@Test
	void aWidenerLineNamingAVanillaMethodTheBaseLacksIsNotStaleOnANativeLoader() {
		String tab = "net/minecraft/world/item/CreativeModeTab";
		String vanilla = "(Lnet/minecraft/world/item/CreativeModeTab$Row;ILnet/minecraft/world/item/CreativeModeTab$Type;"
				+ "Lnet/minecraft/network/chat/Component;Ljava/util/function/Supplier;"
				+ "Lnet/minecraft/world/item/CreativeModeTab$DisplayItemsGenerator;)V";
		assertTrue(AccessCensus.namesVanillaMethodTheBaseLacks(new AccessCensus.Unmatched("AW", "groups.jar",
				"method " + tab + " <init> " + vanilla, false, true)));
		assertEquals(false, AccessCensus.namesVanillaMethodTheBaseLacks(new AccessCensus.Unmatched("AW", "groups.jar",
				"method " + tab + " <init> (I)V", false, true)), "a method vanilla does not declare either");
		assertEquals(false, AccessCensus.namesVanillaMethodTheBaseLacks(new AccessCensus.Unmatched("AW", "groups.jar",
				"field " + tab + " <init> " + vanilla, false, true)), "a field line");
		assertEquals(false, AccessCensus.namesVanillaMethodTheBaseLacks(new AccessCensus.Unmatched("AT", "groups.jar",
				"method " + tab + " <init> " + vanilla, false, true)), "a NeoForge mod's transformer is written against NeoForge's game");
	}
}
