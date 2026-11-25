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

package net.forbric.kernel.boot;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.objectweb.asm.ClassReader;
import org.objectweb.asm.tree.AbstractInsnNode;
import org.objectweb.asm.tree.ClassNode;
import org.objectweb.asm.tree.MethodInsnNode;
import org.objectweb.asm.tree.MethodNode;

import net.fabricmc.loader.impl.metadata.DependencyOverrides;
import net.fabricmc.loader.impl.metadata.LoaderModMetadata;
import net.fabricmc.loader.impl.metadata.ModMetadataParser;
import net.fabricmc.loader.impl.metadata.VersionOverrides;

import net.forbric.api.DiscoveredMod;
import net.forbric.api.Ecosystem;
import net.forbric.api.Side;

/**
 * Where the dependency overrides have to land in the boot: before the first {@code fabric.mod.json} is read, and in
 * front of what the dependency audit (and the launch dialog it feeds) judges.
 */
class FabricDependencyOverridesBootTest {
	@TempDir
	Path gameDir;

	@Test
	void aRemovedDependencyIsNotReportedMissing() throws IOException {
		Path configDir = Files.createDirectories(gameDir.resolve("config"));
		Files.writeString(configDir.resolve("fabric_loader_dependencies.json"), """
				{"version": 1, "overrides": {"a": {"-depends": {"b": "*"}}}}
				""");
		LoaderModMetadata a = ModMetadataParser.parseMetadata(new ByteArrayInputStream("""
				{"schemaVersion": 1, "id": "a", "version": "1.0.0", "depends": {"b": "*"}}
				""".getBytes(StandardCharsets.UTF_8)), "a.jar", List.of(), new VersionOverrides(),
				new DependencyOverrides(configDir), false);
		DiscoveredMod presence = new DiscoveredMod(Ecosystem.FABRIC, "a", "1.0.0", "a",
				KernelFabricEcosystem.unifiedDependencies(a), List.of(), null, "a.jar");

		String log = capture(() -> DependencyAudit.report(List.of(presence), List.of(), Side.DEDICATED_SERVER));

		assertFalse(log.contains("a (Fabric) requires b"), log);
	}

	/**
	 * Read from the compiled bytecode, as {@code TransformerRegistrationOrderTest} does: the overrides are loaded in
	 * {@code launch} before the duplicate-id pre-scan, the first step that parses a {@code fabric.mod.json}, so every
	 * reader of the boot sees the same overridden metadata.
	 */
	@Test
	void theBootLoadsTheOverridesBeforeTheFirstFabricManifestIsRead() throws Exception {
		Path compiled = Path.of(System.getProperty("user.dir"), "build", "classes", "java", "main",
				"net", "forbric", "kernel", "boot", "KernelBoot.class");
		assertTrue(Files.isRegularFile(compiled), "KernelBoot not found in the compiled src/main classes");
		ClassNode cn = new ClassNode();
		new ClassReader(Files.readAllBytes(compiled)).accept(cn, ClassReader.SKIP_FRAMES | ClassReader.SKIP_DEBUG);
		int load = -1;
		int arbitrate = -1;
		for (MethodNode m : cn.methods) {
			if (!m.name.equals("launch") || m.instructions == null) continue;
			int index = 0;
			for (AbstractInsnNode insn = m.instructions.getFirst(); insn != null; insn = insn.getNext(), index++) {
				if (!(insn instanceof MethodInsnNode call)) continue;
				if (load < 0 && call.owner.equals("net/forbric/kernel/fabric/FabricMetadataOverrides")
						&& call.name.equals("load")) load = index;
				if (arbitrate < 0 && call.owner.equals("net/forbric/kernel/boot/DuplicateModArbiter")
						&& call.name.equals("arbitrate")) arbitrate = index;
			}
		}
		assertTrue(arbitrate >= 0, "launch() no longer calls DuplicateModArbiter.arbitrate; re-anchor this test");
		assertTrue(load >= 0, "launch() never loads the Fabric metadata overrides");
		assertTrue(load < arbitrate, "the overrides are loaded after the first fabric.mod.json was read");
	}

	private static String capture(Runnable body) {
		PrintStream originalOut = System.out;
		PrintStream originalErr = System.err;
		ByteArrayOutputStream buffer = new ByteArrayOutputStream();
		PrintStream sink = new PrintStream(buffer, true, StandardCharsets.UTF_8);
		System.setOut(sink);
		System.setErr(sink);
		try {
			body.run();
		} finally {
			System.setOut(originalOut);
			System.setErr(originalErr);
		}
		return buffer.toString(StandardCharsets.UTF_8);
	}
}
