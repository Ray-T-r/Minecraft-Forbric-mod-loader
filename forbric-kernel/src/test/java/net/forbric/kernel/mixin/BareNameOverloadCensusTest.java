/* Copyright 2026 The Forbric Project. Licensed under the Apache License, Version 2.0. */
package net.forbric.kernel.mixin;

import static org.junit.jupiter.api.Assertions.*;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeSet;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;

import org.junit.jupiter.api.Test;
import org.objectweb.asm.ClassReader;
import org.objectweb.asm.tree.AbstractInsnNode;
import org.objectweb.asm.tree.ClassNode;
import org.objectweb.asm.tree.MethodInsnNode;
import org.objectweb.asm.tree.MethodNode;

import net.forbric.kernel.TestFixtures;
import net.forbric.kernel.TestFixtures.Fixture;

/**
 * Staged census on the twinned base against vanilla 26.2: pins the non-constructor, non-lambda methods where the base
 * declares a carrier wrapper overload FIRST (calling vanilla's overload) and vanilla's first-declared overload SECOND
 * ({@code FIRST_CALLS_VANILLA}). A bare-name Fabric injector whose anchor lives in vanilla's body hits this shape.
 */
class BareNameOverloadCensusTest {
	private static final Path BASE = TestFixtures.stagedBase();
	private static final Path VANILLA = TestFixtures.minecraftDir().resolve("versions/26.2/26.2.jar");

	private static final TreeSet<String> EXPECTED_FIRST_CALLS_VANILLA = new TreeSet<>(List.of(
			"net/minecraft/client/gui/font/TextRenderable#renderType "
					+ "first=(Lnet/minecraft/client/gui/Font$DisplayMode;Z)Lnet/minecraft/client/renderer/rendertype/RenderType; "
					+ "vanilla=(Lnet/minecraft/client/gui/Font$DisplayMode;)Lnet/minecraft/client/renderer/rendertype/RenderType;",
			"net/minecraft/client/renderer/block/BlockModelRenderState#submitSpecialRenderer "
					+ "first=(Lcom/mojang/blaze3d/vertex/PoseStack;Lnet/minecraft/client/renderer/SubmitNodeCollector;III)V "
					+ "vanilla=(Lnet/minecraft/client/renderer/special/SpecialModelRenderer;Lcom/mojang/blaze3d/vertex/PoseStack;Lnet/minecraft/client/renderer/SubmitNodeCollector;III)V",
			"net/minecraft/server/MinecraftServer#handleCustomClickAction "
					+ "first=(Lnet/minecraft/resources/Identifier;Ljava/util/Optional;Lnet/minecraft/server/level/ServerPlayer;Lcom/mojang/authlib/GameProfile;)V "
					+ "vanilla=(Lnet/minecraft/resources/Identifier;Ljava/util/Optional;)V",
			"net/minecraft/world/level/material/FlowingFluid#canConvertToSource "
					+ "first=(Lnet/minecraft/world/level/material/FluidState;Lnet/minecraft/server/level/ServerLevel;Lnet/minecraft/core/BlockPos;)Z "
					+ "vanilla=(Lnet/minecraft/server/level/ServerLevel;)Z"
	));

	@Test void theFourFirstCallsVanillaOverloadsOnTheTwinnedBaseArePinned() throws Exception {
		TestFixtures.requireFile(Fixture.STAGED, BASE, "the staged base required");
		Path twinned = TestFixtures.twinnedBase();
		TestFixtures.require(Fixture.MC_LIBRARIES, Files.isRegularFile(VANILLA), "vanilla 26.2 jar required");

		Map<String, ClassNode> vanilla = read(VANILLA, true);
		TreeSet<String> found = new TreeSet<>();
		try (ZipFile zip = new ZipFile(twinned.toFile())) {
			for (ZipEntry entry : Collections.list(zip.entries())) {
				if (!entry.getName().endsWith(".class") || (!entry.getName().startsWith("net/minecraft/")
						&& !entry.getName().startsWith("com/mojang/"))) continue;
				ClassNode base = new ClassNode();
				new ClassReader(zip.getInputStream(entry).readAllBytes()).accept(base, ClassReader.SKIP_DEBUG | ClassReader.SKIP_FRAMES);
				ClassNode original = vanilla.get(base.name);
				if (original == null) continue;
				Map<String, List<MethodNode>> byBase = group(base.methods);
				Map<String, List<MethodNode>> byVanilla = group(original.methods);
				for (var e : byBase.entrySet()) {
					String name = e.getKey();
					if (name.startsWith("<") || name.startsWith("lambda$")) continue;
					List<MethodNode> bl = e.getValue();
					List<MethodNode> vl = byVanilla.get(name);
					if (vl == null || bl.size() < 2) continue;
					MethodNode first = bl.getFirst();
					MethodNode vanillaFirst = vl.getFirst();
					if (first.desc.equals(vanillaFirst.desc)) continue;
					MethodNode vanillaInBase = null;
					for (MethodNode m : bl) if (m.desc.equals(vanillaFirst.desc)) { vanillaInBase = m; break; }
					if (vanillaInBase == null) continue;
					if (calls(first, base.name, name, vanillaFirst.desc)) {
						found.add(base.name + "#" + name + " first=" + first.desc + " vanilla=" + vanillaFirst.desc);
					}
				}
			}
		}
		assertEquals(EXPECTED_FIRST_CALLS_VANILLA, found);
	}

	private static Map<String, List<MethodNode>> group(List<MethodNode> methods) {
		Map<String, List<MethodNode>> map = new LinkedHashMap<>();
		for (MethodNode m : methods) map.computeIfAbsent(m.name, k -> new ArrayList<>()).add(m);
		return map;
	}

	private static boolean calls(MethodNode m, String owner, String name, String desc) {
		if (m.instructions == null) return false;
		for (AbstractInsnNode insn : m.instructions) {
			if (insn instanceof MethodInsnNode call && call.owner.equals(owner) && call.name.equals(name) && call.desc.equals(desc)) {
				return true;
			}
		}
		return false;
	}

	private static Map<String, ClassNode> read(Path jar, boolean skipCode) throws Exception {
		Map<String, ClassNode> out = new HashMap<>();
		try (ZipFile zip = new ZipFile(jar.toFile())) {
			for (ZipEntry entry : Collections.list(zip.entries())) {
				if (!entry.getName().endsWith(".class") || (!entry.getName().startsWith("net/minecraft/")
						&& !entry.getName().startsWith("com/mojang/"))) continue;
				ClassNode node = new ClassNode();
				new ClassReader(zip.getInputStream(entry).readAllBytes()).accept(node, skipCode ? ClassReader.SKIP_CODE : 0);
				out.put(node.name, node);
			}
		}
		return out;
	}
}
