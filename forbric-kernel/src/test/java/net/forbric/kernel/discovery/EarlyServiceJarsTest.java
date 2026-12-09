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

package net.forbric.kernel.discovery;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.objectweb.asm.ClassReader;
import org.objectweb.asm.Opcodes;
import org.objectweb.asm.Type;
import org.objectweb.asm.tree.AbstractInsnNode;
import org.objectweb.asm.tree.ClassNode;
import org.objectweb.asm.tree.LdcInsnNode;
import org.objectweb.asm.tree.MethodInsnNode;
import org.objectweb.asm.tree.MethodNode;

import net.forbric.kernel.TestFixtures;
import net.forbric.kernel.TestFixtures.Fixture;

/** Which jars of {@code mods/} FML takes as early-service jars: its own list and its own walk, read from its bytecode. */
class EarlyServiceJarsTest {
	private static final Path NEO_RUNTIME = TestFixtures.stagedRoot().resolve(TestFixtures.NEO_CARRIER_JAR).normalize();
	private static final String DISCOVERY = "net/neoforged/fml/loading/EarlyServiceDiscovery";

	@TempDir Path root;

	@BeforeEach @AfterEach void reset() {
		EarlyServiceJars.reset();
	}

	/** The services are the ones the carrier's {@code EarlyServiceDiscovery.SERVICES} holds, in its order. */
	@Test void theServicesAreTheCarriersOwnList() throws Exception {
		ClassNode discovery = node(TestFixtures.requireEntry(Fixture.STAGED, NEO_RUNTIME, DISCOVERY + ".class"));
		List<String> listed = new ArrayList<>();
		for (AbstractInsnNode insn : method(discovery, "<clinit>").instructions) {
			if (insn instanceof LdcInsnNode ldc && ldc.cst instanceof Type type && type.getSort() == Type.OBJECT
					&& !type.getInternalName().equals(DISCOVERY)) {
				listed.add(type.getClassName());
			}
		}
		assertEquals(EarlyServiceJars.SERVICES, listed);
	}

	/** FML walks {@code mods/} to depth one, and only its {@code .jar} files. */
	@Test void theWalkIsTheCarriersDepthOneJarWalk() throws Exception {
		ClassNode discovery = node(TestFixtures.requireEntry(Fixture.STAGED, NEO_RUNTIME, DISCOVERY + ".class"));
		Integer depth = null;
		AbstractInsnNode previousInt = null;
		for (MethodNode method : discovery.methods) {
			for (AbstractInsnNode insn : method.instructions) {
				if (insn.getOpcode() >= Opcodes.ICONST_0 && insn.getOpcode() <= Opcodes.ICONST_5) previousInt = insn;
				if (insn instanceof MethodInsnNode call && call.owner.equals("java/nio/file/Files")
						&& call.name.equals("walkFileTree") && call.desc.contains(";I")) {
					assertNotNull(previousInt, "a constant depth");
					depth = previousInt.getOpcode() - Opcodes.ICONST_0;
				}
			}
		}
		assertEquals(Integer.valueOf(1), depth, "depth one: a jar nested in another is never an early-service jar");
		ClassNode visitor = node(TestFixtures.requireEntry(Fixture.STAGED, NEO_RUNTIME, DISCOVERY + "$1.class"));
		assertTrue(constants(visitor).contains(".jar"), "only .jar files: " + constants(visitor));
	}

	/** Every loader plug-in SPI a bundle is refused for exists on the carrier: a service 26.2 has not got refuses nothing. */
	@Test void everyPluginServiceIsOneTheCarrierHas() throws Exception {
		for (String spi : LoaderPluginJudge.PLUGIN_SERVICES) {
			assertNotNull(TestFixtures.requireEntry(Fixture.STAGED, NEO_RUNTIME, spi.replace('.', '/') + ".class"), spi);
		}
	}

	@Test void onlyJarsDirectlyInModsListingAnEarlyServiceAreLocated() throws Exception {
		Path mods = Files.createDirectories(root.resolve("mods"));
		Path service = write(mods.resolve("window.jar"), Map.of(
				"META-INF/services/net.neoforged.neoforgespi.earlywindow.GraphicsBootstrapper", "a.Boot\n"));
		Path locator = write(mods.resolve("locator.jar"), Map.of(
				"META-INF/services/net.neoforged.neoforgespi.locating.IDependencyLocator", "a.Locator\n",
				"META-INF/services/net.neoforged.neoforgespi.language.IModLanguageLoader", "a.Language\n"));
		Path language = write(mods.resolve("language.jar"), Map.of(
				"META-INF/services/net.neoforged.neoforgespi.language.IModLanguageLoader", "a.Language\n"));
		Path plain = write(mods.resolve("plain.jar"), Map.of("a/A.txt", "a"));
		Path deeper = write(Files.createDirectories(mods.resolve("sub")).resolve("deeper.jar"), Map.of(
				"META-INF/services/net.neoforged.neoforgespi.earlywindow.GraphicsBootstrapper", "a.Boot\n"));
		Path notAJar = write(mods.resolve("window.zip"), Map.of(
				"META-INF/services/net.neoforged.neoforgespi.earlywindow.GraphicsBootstrapper", "a.Boot\n"));

		Map<Path, List<String>> located = EarlyServiceJars.locate(mods);

		assertEquals(List.of(locator.toAbsolutePath().normalize(), service.toAbsolutePath().normalize()),
				new ArrayList<>(located.keySet()));
		assertEquals(List.of("net.neoforged.neoforgespi.locating.IDependencyLocator"), EarlyServiceJars.services(locator),
				"a language loader is not one of FML's early services");
		assertTrue(EarlyServiceJars.located(service));
		for (Path not : List.of(language, plain, deeper, notAJar)) assertFalse(EarlyServiceJars.located(not), not.toString());
		assertEquals(located, EarlyServiceJars.locate(mods), "a second walk answers the same");
	}

	/** A located jar's NeoForge manifest yields no mod; the same manifest in a jar FML does not locate does. */
	@Test void discoveryReadsNoModFromALocatedJar() throws Exception {
		Path mods = Files.createDirectories(root.resolve("mods"));
		String toml = "modLoader=\"javafml\"\nloaderVersion=\"[1,)\"\nlicense=\"MIT\"\n[[mods]]\nmodId=\"wrapper_dummy\"\nversion=\"1\"\n";
		Path located = write(mods.resolve("wrapper.jar"), Map.of("META-INF/neoforge.mods.toml", toml,
				"META-INF/services/net.neoforged.neoforgespi.earlywindow.GraphicsBootstrapper", "a.Boot\n"));
		ForbricModDiscoverer discoverer = new ForbricModDiscoverer();
		assertEquals(1, discoverer.discoverJar(located).size(), "not located yet: read like any jar");
		EarlyServiceJars.locate(mods);
		assertEquals(List.of(), discoverer.discoverJar(located), "located: genuine FML reads its manifest alone");
	}

	private static Path write(Path jar, Map<String, String> entries) throws Exception {
		ByteArrayOutputStream bytes = new ByteArrayOutputStream();
		try (ZipOutputStream zip = new ZipOutputStream(bytes)) {
			for (var entry : new TreeMap<>(entries).entrySet()) {
				zip.putNextEntry(new ZipEntry(entry.getKey()));
				zip.write(entry.getValue().getBytes(StandardCharsets.UTF_8));
				zip.closeEntry();
			}
		}
		return Files.write(jar, bytes.toByteArray());
	}

	private static ClassNode node(byte[] bytes) {
		ClassNode node = new ClassNode();
		new ClassReader(bytes).accept(node, 0);
		return node;
	}

	private static MethodNode method(ClassNode owner, String name) {
		return owner.methods.stream().filter(m -> m.name.equals(name)).findFirst().orElseThrow();
	}

	private static List<Object> constants(ClassNode owner) {
		List<Object> constants = new ArrayList<>();
		for (MethodNode method : owner.methods) {
			for (AbstractInsnNode insn : method.instructions) if (insn instanceof LdcInsnNode ldc) constants.add(ldc.cst);
		}
		return constants;
	}
}
