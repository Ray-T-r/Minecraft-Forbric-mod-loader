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

import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.jar.JarFile;
import java.util.zip.ZipEntry;

import net.forbric.api.DiscoveredMod;
import net.forbric.api.Ecosystem;
import net.forbric.api.UnifiedDependency;
import net.forbric.kernel.discovery.ForbricModDiscoverer;
import net.forbric.kernel.fabric.FabricModMetadataParser;
import net.forbric.kernel.fabric.KernelModMetadata;
import net.fabricmc.loader.api.metadata.ModDependency;
import net.forbric.kernel.util.Caught;
import net.forbric.kernel.util.ForbricLog;

/**
 * Explains, to somebody who has never read this code, what happened when two modpacks were merged into one
 * instance: which mods existed twice, which copy is running, who depends on them, and the one line to change if
 * something looks missing.
 *
 * <p>The kernel's arbitration is correct but invisible — a player who merges a Fabric pack and a NeoForge pack sees
 * only that one copy of Sodium is running and has no way to know that was a decision, let alone how to revisit it.
 * A log line scrolls past; a file in the instance folder does not.
 *
 * <p><b>Language follows the system.</b> The report and its one-line log summary are written in Chinese when the
 * default locale's language is Chinese, English otherwise. Only this user-facing text is translated — code,
 * comments and logs elsewhere stay English, matching the rest of the tree.
 *
 * <p>Written to {@code <rundir>/.forbric-kernel/merge-report.txt} on every boot that has duplicates. Entirely
 * best-effort, following {@code KernelLifecycle.logRegisteredContent}'s rule: a diagnostic must never be able to
 * fail the window it reports on.
 */
public final class MergeReport {
	private static final String FILE = "merge-report.txt";

	private MergeReport() {
	}

	private static boolean chinese() {
		return "zh".equalsIgnoreCase(Locale.getDefault().getLanguage());
	}

	/** The commented header of {@code forbric-mods.txt}, in the system language. */
	static List<String> overrideTemplateHeader() {
		if (chinese()) {
			return List.of(
					"# 这个整合包里有些 mod 装了两份(Fabric 版和 NeoForge 版各一份)。",
					"# 每个 mod 只会启用一份 —— 两份同时跑会互相覆盖类、重复施加 mixin。",
					"#",
					"# 下面列出了所有这样的 mod,以及内核当前选用的那一份。",
					"# 想换成另一边,把那一行前面的 # 去掉,并把等号后面改成想要的加载器。",
					"#   可填:fabric / neoforge(Forbric 已不再加载 MinecraftForge mod)",
					"#",
					"# 详细说明(谁依赖谁、出问题怎么办)见 .forbric-kernel/" + FILE,
					"");
		}
		return List.of(
				"# Some mods in this instance are installed twice — once built for Fabric, once for NeoForge.",
				"# Only one copy of each can run: two would shadow each other's classes and apply their mixins twice.",
				"#",
				"# Every such mod is listed below with the copy the kernel chose.",
				"# To use the other one, remove the leading # and set the loader you want.",
				"#   values: fabric / neoforge (Forbric no longer loads MinecraftForge mods)",
				"#",
				"# The full explanation (who depends on what, what to do if something is missing) is in",
				"# .forbric-kernel/" + FILE,
				"");
	}

	/**
	 * Writes the report. No-op when nothing was duplicated — an instance with one modpack has nothing to explain.
	 *
	 * @param rundir  the instance directory ({@code mods/}'s parent)
	 * @param modsDir scanned again here rather than threaded through arbitration: this is a diagnostic, and
	 *                re-reading ~100 manifests costs milliseconds while keeping it decoupled from the decision path
	 */
	public static void write(Path rundir, Path modsDir, DuplicateModArbiter.Decision decision) {
		if (rundir == null || decision.crossEcosystemIds().isEmpty()) return;
		try {
			Map<String, List<Entry>> byId = scan(modsDir);
			List<String> ids = decision.crossEcosystemIds().stream()
					.filter(id -> decision.ownerByModId().containsKey(id))
					.sorted().toList();
			if (ids.isEmpty()) return;
			int independentCount = countIndependent(ids, decision, byId);
			String text = render(decision, byId, ids, independentCount);

			Path dir = rundir.resolve(".forbric-kernel");
			Files.createDirectories(dir);
			Files.writeString(dir.resolve(FILE), text, StandardCharsets.UTF_8);

			Path reportPath = dir.resolve(FILE);
			Path overridePath = rundir.resolve(DuplicateModArbiter.OVERRIDE_FILE);
			if (independentCount == 0) {
				ForbricLog.info(chinese()
						? "[Forbric/DupeId] %d 个 mod 装了两份,已各选一份;说明见 %s,改用另一份见 %s"
						: "[Forbric/DupeId] %d mod(s) were installed twice and one copy of each is running; see %s, "
								+ "and %s to switch",
						ids.size(), reportPath, overridePath);
			} else if (independentCount == ids.size()) {
				ForbricLog.info(chinese()
						? "[Forbric/DupeId] %d 个 mod id 被两个独立实现共用,已各选一个;说明见 %s,改用另一个见 %s"
						: "[Forbric/DupeId] %d mod id(s) are shared by two independent implementations and one of each "
								+ "is running; see %s, and %s to switch",
						ids.size(), reportPath, overridePath);
			} else {
				ForbricLog.info(chinese()
						? "[Forbric/DupeId] %d 个 mod id 同时存在 Fabric 和 NeoForge 版本(含 %d 对共用 id 的独立实现),已各选一份;说明见 %s,改用另一份见 %s"
						: "[Forbric/DupeId] %d mod id(s) exist in both Fabric and NeoForge builds (including %d shared "
								+ "by two independent implementations) and one of each is running; see %s, and %s to switch",
						ids.size(), independentCount, reportPath, overridePath);
			}
		} catch (Throwable t) {
			Caught.warn(t, "[Forbric/DupeId] could not write the merge report");
		}
	}

	/** One jar's declaration of one mod id. */
	private record Entry(Path jar, Ecosystem ecosystem, Set<String> dependsOn) {
	}

	private static Set<Path> independentLosers(DuplicateModArbiter.Decision decision) {
		Set<Path> losers = new LinkedHashSet<>();
		for (Path loser : decision.independent().keySet()) losers.add(loser.toAbsolutePath().normalize());
		return losers;
	}

	private static boolean isIndependentId(Path winner, List<Entry> claimants,
			DuplicateModArbiter.Decision decision, Set<Path> independentLosers) {
		if (independentLosers.isEmpty()) return false;
		Path winnerNorm = winner.toAbsolutePath().normalize();
		boolean sawOtherClaimant = false;
		for (Entry claimant : claimants) {
			Path p = claimant.jar().toAbsolutePath().normalize();
			if (p.equals(winnerNorm)) continue;
			sawOtherClaimant = true;
			if (independentLosers.contains(p)) return true;
		}
		if (!sawOtherClaimant) {
			for (Path win : decision.independent().values()) {
				if (win.toAbsolutePath().normalize().equals(winnerNorm)) return true;
			}
		}
		return false;
	}

	private static int countIndependent(List<String> ids, DuplicateModArbiter.Decision decision,
			Map<String, List<Entry>> byId) {
		Set<Path> independentLosers = independentLosers(decision);
		if (independentLosers.isEmpty()) return 0;
		int count = 0;
		for (String id : ids) {
			Path winner = decision.ownerByModId().get(id);
			if (winner != null && isIndependentId(winner, byId.getOrDefault(id, List.of()), decision, independentLosers)) {
				count++;
			}
		}
		return count;
	}

	private static String render(DuplicateModArbiter.Decision decision, Map<String, List<Entry>> byId,
			List<String> ids, int independentCount) {
		boolean zh = chinese();
		Set<Path> independentLosers = independentLosers(decision);
		StringBuilder b = new StringBuilder();
		b.append(zh ? "Forbric 合并报告\n" : "Forbric merge report\n");
		b.append("=".repeat(60)).append("\n\n");
		if (independentCount == 0) {
			b.append(zh
					? "这个实例里有 " + ids.size() + " 个 mod 装了两份。每个只会跑一份。\n"
							+ "两份同时跑会互相覆盖类、重复施加 mixin、重复注册内容,所以内核必须选一份。\n\n"
					: "This instance has " + ids.size() + " mod(s) installed twice. "
							+ "Only one copy of each runs.\nTwo copies would shadow each other's classes, apply their "
							+ "mixins twice and register their content twice, so the kernel has to pick one.\n\n");
		} else if (independentCount == ids.size()) {
			b.append(zh
					? "这个实例里有 " + ids.size() + " 个 mod id 被两个独立实现共用(没有任何共享类)。每个 id 只会启用其中一个。\n"
							+ "两个声明相同 id 的 mod 不能同时注册,所以内核必须选一个。\n\n"
					: "This instance has " + ids.size() + " mod id(s) shared by two independent implementations "
							+ "(no shared classes). Only one of each runs.\nTwo mods claiming the same id cannot both "
							+ "be registered, so the kernel has to pick one.\n\n");
		} else {
			b.append(zh
					? "这个实例里有 " + ids.size() + " 个 mod id 同时存在 Fabric 和 NeoForge 版本(其中 " + independentCount
							+ " 个是共用 id 的两个独立实现)。每个只会跑一份。\n"
							+ "两份声明相同 id 的 mod 不能同时运行,所以内核必须选一份。\n\n"
					: "This instance has " + ids.size() + " mod id(s) claimed by both Fabric and NeoForge (including "
							+ independentCount + " shared by two independent implementations). Only one copy of each "
							+ "runs.\nTwo copies claiming the same id cannot both run, so the kernel has to pick one.\n\n");
		}

		for (String id : ids) {
			Path winner = decision.ownerByModId().get(id);
			if (winner == null) continue;
			List<Entry> claimants = byId.getOrDefault(id, List.of());
			boolean independent = isIndependentId(winner, claimants, decision, independentLosers);

			b.append(zh ? "■ " : "* ").append(id).append('\n');
			b.append(zh ? "    使用:  " : "    using:    ").append(winner.getFileName()).append('\n');
			for (Entry claimant : claimants) {
				if (claimant.jar().toAbsolutePath().equals(winner.toAbsolutePath())) continue;
				b.append(zh ? "    未使用:" : "    not used: ").append(claimant.jar().getFileName())
						.append(" (").append(claimant.ecosystem().name().toLowerCase(Locale.ROOT)).append(")\n");
			}
			if (independent) {
				b.append(zh
						? "    说明:  共用 id「" + id + "」的两个独立实现(没有任何共享类),并非同一个 mod 的两份构建;为未启用实现编写的 mod 将找不到它的类\n"
						: "    note:     two independent implementations sharing the id \"" + id
								+ "\" (no shared classes), not two builds of one mod; mods made for the unused one will not find its classes\n");
			}

			List<String> dependents = dependentsOf(id, byId);
			if (!dependents.isEmpty()) {
				b.append(zh ? "    依赖它的 mod:" : "    depended on by: ").append(String.join(", ", dependents))
						.append('\n');
			}
			b.append('\n');
		}

		b.append(zh ? "如果某个功能不见了\n" : "If something is missing\n");
		b.append("-".repeat(60)).append("\n");
		b.append(zh
				? "把对应的一行加进实例目录下的 " + DuplicateModArbiter.OVERRIDE_FILE + ",例如:\n"
						+ "    sodium = neoforge\n"
						+ "然后重启游戏。命令行 -Dforbric.modOwner=sodium=neoforge 效果相同且优先级更高。\n\n"
				: "Add the matching line to " + DuplicateModArbiter.OVERRIDE_FILE + " in the instance folder, e.g.\n"
						+ "    sodium = neoforge\n"
						+ "then restart. The command line -Dforbric.modOwner=sodium=neoforge does the same and "
						+ "takes precedence.\n\n");

		b.append(zh ? "内核帮不上忙的一种情况\n" : "The one case the kernel cannot fix\n");
		b.append("-".repeat(60)).append("\n");
		if (independentCount < ids.size()) {
			b.append(zh
					? "同一个 mod 的两份构建,绝大部分类是一样的,所以没被选中那一侧的依赖方通常照常工作。\n"
							+ "但如果两侧各有 mod 直接用到了对方专有的类,一次只能满足一边 —— 这时只能用上面的\n"
							+ "方式钉住其中一个,另一边的那个功能会失效。日志里出现 \"served ... from a superseded\n"
							+ "jar\" 时,就是碰到了这种边界。\n"
					: "Two builds of one mod share nearly all their classes, so a dependent on the losing side normally\n"
							+ "keeps working. If mods on BOTH sides use their own side's platform-only classes, only one\n"
							+ "can be satisfied — pin whichever matters more, and expect the other's feature to be off.\n"
							+ "A \"served ... from a superseded jar\" line in the log means you have reached that edge.\n");
		}
		if (independentCount > 0) {
			if (independentCount < ids.size()) b.append('\n');
			b.append(zh
					? "对于上面标为「共用 id 的两个独立实现」的配对:两者没有任何共享类,不能互相替代,\n"
							+ "内核也不会按需借用未启用那一侧的类。为未启用实现编写的附属 mod 将找不到它的类;\n"
							+ "请用上面的 " + DuplicateModArbiter.OVERRIDE_FILE + " 选择要运行哪一个。\n"
					: "For any pair noted above as two independent implementations sharing one mod id: they share no\n"
							+ "classes, so neither can stand in for the other and its classes are never served on demand.\n"
							+ "Mods made for the unused implementation will not find its classes; pick which one to run\n"
							+ "in " + DuplicateModArbiter.OVERRIDE_FILE + " above.\n");
		}
		return b.toString();
	}

	/** Mod ids that declare a dependency on {@code id}, using whichever manifest each jar carries. */
	private static List<String> dependentsOf(String id, Map<String, List<Entry>> byId) {
		Set<String> dependents = new LinkedHashSet<>();
		for (Map.Entry<String, List<Entry>> e : byId.entrySet()) {
			if (e.getKey().equals(id)) continue;
			for (Entry entry : e.getValue()) {
				if (entry.dependsOn().contains(id)) {
					dependents.add(e.getKey());
					break;
				}
			}
		}
		return new ArrayList<>(dependents);
	}

	/** mod id -> every jar declaring it, with what that jar depends on. Uses the kernel's own manifest parsers. */
	private static Map<String, List<Entry>> scan(Path modsDir) {
		Map<String, List<Entry>> byId = new LinkedHashMap<>();
		if (modsDir == null || !Files.isDirectory(modsDir)) return byId;

		ForbricModDiscoverer discoverer = new ForbricModDiscoverer();
		List<Path> jars;
		try (var entries = Files.list(modsDir)) {
			jars = entries.filter(p -> p.getFileName().toString().endsWith(".jar"))
					.filter(Files::isRegularFile).sorted().toList();
		} catch (Exception e) {
			Caught.warn(e, "[Forbric/DupeId] could not list %s; the merge report names no jar from it", modsDir);
			return byId;
		}

		for (Path jar : jars) {
			// A library has no mod to name, and a refused jar loads none: discovery yields nothing of it.
			if (!(MultiLoaderArbiter.claimOf(jar) instanceof JarClaim.Owned owned)) continue;
			Ecosystem owner = owned.ecosystem();
			if (owner == Ecosystem.FABRIC) {
				addFabric(byId, jar, owner);
			} else {
				addForgeFamily(byId, jar, owner, discoverer);
			}
		}
		return byId;
	}

	private static void addFabric(Map<String, List<Entry>> byId, Path jar, Ecosystem owner) {
		try (JarFile zip = new JarFile(jar.toFile())) {
			ZipEntry manifest = zip.getEntry(ForbricModDiscoverer.FABRIC_MANIFEST);
			if (manifest == null) return;
			try (InputStream in = zip.getInputStream(manifest)) {
				KernelModMetadata metadata = FabricModMetadataParser.read(in);
				if (metadata == null || metadata.getId() == null) return;
				Set<String> deps = new LinkedHashSet<>();
				for (ModDependency dep : metadata.getDependencies()) {
					if (dep.getKind().isPositive()) deps.add(dep.getModId());
				}
				byId.computeIfAbsent(metadata.getId(), k -> new ArrayList<>())
						.add(new Entry(jar, owner, deps));
			}
		} catch (Throwable ignored) {
			// A jar the report cannot read simply does not appear in it.
			Caught.warn(ignored, "[Forbric/DupeId] could not read %s for the merge report; it does not appear in it",
					jar.getFileName());
		}
	}

	private static void addForgeFamily(Map<String, List<Entry>> byId, Path jar,
			Ecosystem owner, ForbricModDiscoverer discoverer) {
		try {
			for (DiscoveredMod mod : discoverer.discoverJar(jar)) {
				if (!mod.getEcosystem().isForgeFamily() || mod.getId() == null) continue;
				Set<String> deps = new LinkedHashSet<>();
				for (UnifiedDependency dep : mod.getDependencies()) deps.add(dep.getModId());
				byId.computeIfAbsent(mod.getId(), k -> new ArrayList<>()).add(new Entry(jar, owner, deps));
			}
		} catch (Throwable ignored) {
			// Same: unreadable means absent from the report, never a failed boot.
			Caught.warn(ignored, "[Forbric/DupeId] could not read %s for the merge report; it does not appear in it",
					jar.getFileName());
		}
	}
}
