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

package net.forbric.kernel.metadata.forge;

import java.io.InputStream;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;

import net.forbric.kernel.util.Caught;
import net.forbric.kernel.util.ForbricLog;

/**
 * What version of each ecosystem this instance actually provides, and whether the mods believe it is enough.
 *
 * <p>WHY THIS EXISTS. A genuine NeoForge refuses to launch when a mod's {@code versionRange} on {@code neoforge}
 * is not satisfied, and says so by name. The kernel parses those ranges — {@code ForgeMetadataMapper} translates
 * every one of them into a Fabric predicate — and then nothing ever evaluates them, so an under-provisioned mod
 * loads and fails later, somewhere else, in a shape that names neither the mod nor the version.
 *
 * <p>Measured cost of not having this: JEI 30.14.0.87 declares {@code neoforge [26.2.0.16-beta,)} and the carrier
 * was {@code 26.2.0.7-beta}. It loaded. Nine releases of drift later, {@code NeoForgeGuiPlugin} died on
 * {@code NoClassDefFoundError: net/neoforged/neoforge/common/extensions/TooltipFlagExtension} — an interface that
 * genuinely does not exist in .7, where those methods are inlined on {@code TooltipFlag} instead. Tracing that
 * back to a version range took a disassembler. One warning line would have said it.
 *
 * <p>That warning is also what the carrier bump was decided on: the NeoForge carrier moved to
 * {@code 26.2.0.38-beta}, which does ship {@code TooltipFlagExtension}, and is now {@code 26.2.0.88} — the first
 * release line rather than a beta. This audit reports nothing for the merged pack at either. Two things follow. Silence here is now the assertion (gate-m9-client pins the set to empty), and
 * this class has done its job precisely when it has nothing to say — so resist deleting it as unused. And the
 * example above is history, not the current state; do not read the version out of it.
 *
 * <p>It WARNS rather than rejects, deliberately. Rejecting is what a genuine loader does and would be the more
 * faithful choice, but it is also a decision to eject mods from a running pack, and that belongs to whoever
 * assembled the pack — not to a diagnostic. The warning names the mod, the requirement and the reality; acting on
 * it is a separate call.
 */
public final class EcosystemVersions {
	/**
	 * {@code -Dforbric.rootPlatformRange=load} loads root mods whose declared {@code minecraft}/{@code neoforge}/
	 * {@code java} range excludes this instance with a warning instead of refusing them.
	 */
	public static final String ROOT_PLATFORM_RANGE_SWITCH = "forbric.rootPlatformRange";

	/** The ecosystem mod ids a carrier can claim, and the only ones a range is checked against. */
	private static final List<String> ECOSYSTEMS = List.of("neoforge", "forge", "minecraft");

	private static final Map<String, String> PROVIDED = new LinkedHashMap<>();
	private static volatile boolean platformMismatch;

	/** One NeoForge jar whose mandatory platform version constraint excludes this instance. */
	public record Mismatch(List<String> modIds, String displayName, String reason) {
	}

	private EcosystemVersions() {
	}

	/** Whether root mods outside the running platform version range are refused (the default) rather than loaded. */
	public static boolean refusesRootPlatformRange() {
		return !"load".equalsIgnoreCase(System.getProperty(ROOT_PLATFORM_RANGE_SWITCH, "refuse").trim());
	}

	/** Notes that at least one loaded mod violated a platform version constraint this boot. */
	public static void recordMismatch() {
		platformMismatch = true;
	}

	/** Whether any loaded mod violated a platform version constraint this boot. */
	public static boolean hasMismatches() {
		return platformMismatch;
	}

	/** Forgets what was recorded. Called at the start of a boot and by tests. */
	public static void reset() {
		synchronized (PROVIDED) {
			PROVIDED.clear();
		}
		platformMismatch = false;
	}

	/** The version this instance provides for {@code modId}, or {@code null} if no carrier claimed it. */
	public static String provided(String modId) {
		synchronized (PROVIDED) {
			return PROVIDED.get(modId);
		}
	}

	/** Records the running Minecraft version when not already recorded from a carrier manifest. */
	public static void recordMinecraft(String minecraftVersion) {
		String version = usableVersion(minecraftVersion);
		if (version == null) return;
		synchronized (PROVIDED) {
			PROVIDED.putIfAbsent("minecraft", version);
		}
	}

	/**
	 * Records the ecosystem versions the runtime carrier declares, by reading its own
	 * {@code neoforge.mods.toml} (or a {@code mods.toml}) — the same file a genuine loader reports its version from.
	 *
	 * <p>Best-effort: an unreadable carrier simply contributes nothing, and an ecosystem with no recorded version
	 * is never audited rather than being audited against a guess.
	 */
	public static void record(List<Path> runtimeJars) {
		record(runtimeJars, null);
	}

	/**
	 * As {@link #record(List)}, also recording {@code minecraftVersion} as the version this instance provides for
	 * {@code minecraft} so a NeoForge mod's {@code minecraft} {@code versionRange} is checked beside {@code neoforge}.
	 */
	public static void record(List<Path> runtimeJars, String minecraftVersion) {
		if (runtimeJars != null) {
			for (Path jar : runtimeJars) {
				for (String manifest : List.of("META-INF/neoforge.mods.toml", "META-INF/mods.toml")) {
					readInto(jar, manifest);
				}
			}
		}
		recordMinecraft(minecraftVersion);
		synchronized (PROVIDED) {
			if (!PROVIDED.isEmpty()) {
				ForbricLog.info("[Forbric/Versions] this instance provides %s — a mod's versionRange is checked "
						+ "against these, so an under-provisioned mod says so at load instead of failing later "
						+ "somewhere that names neither it nor the version", PROVIDED);
			}
		}
	}

	/**
	 * The version to audit against, or {@code null} for one we must not audit against.
	 *
	 * <p>A carrier's {@code mods.toml} can still hold the Gradle placeholder its build was meant to substitute —
	 * the MinecraftForge carrier's says {@code ${global.forgeVersion}} verbatim. Recording that produces confident
	 * nonsense: the first run of this audit compared {@code shogi_api}'s honest {@code forge [63.0.2,)} against the
	 * literal string and accused it of requiring something newer than we provide. An unresolved placeholder is not
	 * a low version, it is an ABSENT one, and the only correct thing to do with it is decline to judge.
	 */
	private static String usableVersion(String raw) {
		if (raw == null) return null;

		String version = raw.trim();
		if (version.isEmpty() || version.contains("${")) return null;
		return version;
	}

	private static void readInto(Path jar, String manifestPath) {
		// No file is nothing to read, not a failure to read one.
		if (!java.nio.file.Files.isRegularFile(jar)) return;
		try (ZipFile zip = new ZipFile(jar.toFile())) {
			ZipEntry entry = zip.getEntry(manifestPath);
			if (entry == null) return;

			ForgeModsToml toml;
			try (InputStream in = zip.getInputStream(entry)) {
				toml = ModsTomlParser.parse(in);
			}
			for (ForgeModEntry mod : toml.getMods()) {
				if (!ECOSYSTEMS.contains(mod.getModId())) continue;

				String version = usableVersion(mod.getVersion());
				if (version == null) continue;
				synchronized (PROVIDED) {
					PROVIDED.putIfAbsent(mod.getModId(), version);
				}
			}
		} catch (Throwable unreadable) {
			Caught.warn(unreadable, "[Forbric/Versions] could not read %s from %s; the ecosystem versions it provides are "
					+ "unknown", manifestPath, jar.getFileName());
		}
	}

	/**
	 * Returns the first unmet mandatory platform version requirement in {@code toml} (checked against
	 * {@link #provided(String)}), or {@code null} when every declared platform range includes this instance.
	 */
	public static Mismatch unmet(ForgeModsToml toml) {
		if (toml == null) return null;
		List<String> modIds = new ArrayList<>();
		String displayName = "";
		List<String> reasons = new ArrayList<>();
		for (ForgeModEntry mod : toml.getMods()) {
			if (mod.getModId() != null && !mod.getModId().isBlank() && !modIds.contains(mod.getModId())) {
				modIds.add(mod.getModId());
			}
			if (displayName.isEmpty() && mod.getDisplayName() != null && !mod.getDisplayName().isBlank()) {
				displayName = mod.getDisplayName();
			}
			for (ForgeDependency dep : mod.getDependencies()) {
				if (!dep.isMandatory()) continue;
				String have = provided(dep.getModId());
				if (have == null) continue;
				if (ForgeVersionRange.satisfies(dep.getVersionRange(), have)) continue;
				String reason = dep.getModId() + " " + dep.getVersionRange() + " does not include " + have;
				if (!reasons.contains(reason)) reasons.add(reason);
			}
		}
		return reasons.isEmpty() ? null : new Mismatch(List.copyOf(modIds), displayName, String.join(", ", reasons));
	}

	/**
	 * Checks {@code META-INF/neoforge.mods.toml} in {@code jar} for any mandatory platform version constraint
	 * excluding this instance. Unreadable jars return {@code null} (the discovery pass reports those).
	 */
	public static Mismatch unmetJar(Path jar) {
		if (jar == null || !java.nio.file.Files.isRegularFile(jar)) return null;
		try (ZipFile zip = new ZipFile(jar.toFile())) {
			ZipEntry entry = zip.getEntry("META-INF/neoforge.mods.toml");
			if (entry == null) return null;
			try (InputStream in = zip.getInputStream(entry)) {
				return unmet(ModsTomlParser.parse(in));
			}
		} catch (Exception unreadable) {
			Caught.expected(unreadable);
			return null;
		}
	}

	/**
	 * Warns for each MANDATORY dependency in {@code toml} that names an ecosystem this instance provides at a
	 * version outside the declared range. Optional dependencies are left alone: a mod that declares one has already
	 * said it can do without.
	 */
	public static void audit(ForgeModsToml toml, String source) {
		if (toml == null) return;

		for (ForgeModEntry mod : toml.getMods()) {
			for (ForgeDependency dep : mod.getDependencies()) {
				if (!dep.isMandatory()) continue;

				String have = provided(dep.getModId());
				if (have == null) continue; // not an ecosystem we claim to provide — not ours to judge
				if (ForgeVersionRange.satisfies(dep.getVersionRange(), have)) continue;

				recordMismatch();
				ForbricLog.warn("[Forbric/Versions] %s requires %s %s but this instance provides %s (%s) — it is "
						+ "being loaded anyway, and a genuine loader would have refused; expect it to fail on "
						+ "whatever the newer version added", mod.getModId(), dep.getModId(),
						dep.getVersionRange(), have, source);
			}
		}
	}
}
