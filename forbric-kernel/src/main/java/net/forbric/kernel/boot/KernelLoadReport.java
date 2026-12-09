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

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.atomic.AtomicBoolean;

import net.forbric.api.CompatibilityFinding;
import net.forbric.api.CompatibilityFindings;
import net.forbric.api.ModCatalog;
import net.forbric.kernel.util.Caught;
import net.forbric.kernel.util.ForbricLog;

/**
 * Tells a player which mods did not finish loading, in a file they can find afterwards.
 *
 * <p>Until now the only record of a mod failing was one WARN line somewhere in a ten-thousand-line log. The
 * README's own advice for "the game crashes when it starts" is to remove half your mods and try again — a manual
 * binary search, offered because nothing else was on offer.
 *
 * <p>Forbric loads as much as it can rather than stopping at the first problem, which is a deliberate trade and
 * not in question here. The gap that follows from it is this one: a mod that fails after the pre-launch
 * dependency dialog has been shown produces no user-visible trace at all. This closes that, and only that.
 *
 * <p>Written next to {@code merge-report.txt} and in the same idiom: the system language, best-effort, and never
 * able to fail the boot it reports on. A shutdown hook covers the boot that dies before loading completes, which
 * is exactly the boot whose reader needs this file most.
 */
public final class KernelLoadReport {
	private static final String FILE = "load-report.txt";

	private static volatile Path rundir;
	/** {@code -Dforbric.loadReportRewrite=off}: the first write wins and later failures never reach the file. */
	public static final String REWRITE_PROPERTY = "forbric.loadReportRewrite";

	/** What the file last said (null: nothing written yet); a render equal to it is not written again. */
	private static volatile String lastRendered;
	/** Whether anything was ever reported — the "every mod finished loading" line is said once, and only then. */
	private static final AtomicBoolean reported = new AtomicBoolean();
	/** Whether the end of loading has had its caught-failure summary. Once: the client rewrites the report during play. */
	private static final AtomicBoolean summarised = new AtomicBoolean();
	private static final AtomicBoolean hooked = new AtomicBoolean();
	private static final java.util.concurrent.atomic.AtomicInteger writes = new java.util.concurrent.atomic.AtomicInteger();

	private KernelLoadReport() {
	}

	private static boolean chinese() {
		return "zh".equalsIgnoreCase(Locale.getDefault().getLanguage());
	}

	/** Where to write. Set from the boot, which is the only place that knows the instance directory. */
	public static void setRunDir(Path dir) {
		rundir = dir;
		// The boot that never reaches "loading finished" is the one a player most needs this for. Evidence only:
		// a process going down before loading ended has not seen every mod finish, whatever the list says. One
		// hook however often the directory is set: it reads the directory when it runs.
		if (hooked.compareAndSet(false, true)) {
			Runtime.getRuntime().addShutdownHook(new Thread(KernelLoadReport::writeEvidence, "forbric-load-report"));
		}
	}

	/**
	 * Writes the report whenever what it would say has changed, at the end of loading on a side.
	 *
	 * <p>Called at the end of loading on both sides, and again once the server (integrated or dedicated) is up —
	 * a mixin that fails to apply to a class first loaded at world creation is only known then. A render equal to
	 * the last one written is not written again and says nothing, so a clean boot writes no file and says one
	 * INFO line — a file that appears only when something is wrong is a file whose presence already means
	 * something. A boot whose only findings are suspicions is a clean boot: they are listed as notes when the file
	 * exists for a failure, and are always in {@code compatibility-report.json}. The client's tick calls this again
	 * whenever the finding ledger changed during play: on a singleplayer client nothing else rewrites either file
	 * before the JVM exits, and the Mods screen and the in-game prompt send the player to them. With
	 * {@link #REWRITE_PROPERTY} off, the first write wins.
	 */
	public static void write() {
		writeTo(target(), true);
	}

	/**
	 * The same evidence from a boundary where loading has NOT finished: before the game's main runs, and from the
	 * shutdown hook. It writes the machine report, queues late findings and names whatever already failed, but it
	 * never says "every mod finished loading" and never spends the one-shot that line is guarded by. Said from the
	 * pre-launch boundary, that line was printed before a single mod had initialised and was then suppressed at
	 * the real end of loading, so a log could read "every mod finished loading" above "1 mod(s) did not finish".
	 */
	public static void writeEvidence() {
		writeTo(target(), false);
	}

	private static Path target() {
		Path dir = rundir;
		return dir == null ? null : dir.resolve(".forbric-kernel").resolve(FILE);
	}

	/** The end-of-loading write with its destination explicit (null: log only), so a test can watch a file it owns. */
	static void writeTo(Path file) {
		writeTo(file, true);
	}

	/** @param loadingFinished whether this boundary may report that every mod finished loading */
	static void writeTo(Path file, boolean loadingFinished) {
		try {
			// Attributions held back until the mod's own mixin config plugin could be asked. Settled here rather
			// than where the suppression was decided, because the plugin does not exist yet at that point — and
			// settled before failures() is read, so the first report is already the corrected one.
			net.forbric.kernel.mixin.PluginDeclinedMixins.resolve();
			net.forbric.kernel.mixin.KernelMixinBootstrap.auditPreparedMixins();
			net.forbric.kernel.mixin.MixinCompatibility.warnUnresolvedMixins();
			net.forbric.api.CompatibilityFindings.observeInitializationFailures();
			writeCompatibility(file);
			net.forbric.kernel.ui.CompatibilityDecision.queue();
			// Where loading ends, every failure the kernel carried on from so far, by site and count. The same summary
			// follows at exit; this one is in the log even when the game is killed rather than closed.
			if (loadingFinished && summarised.compareAndSet(false, true)) Caught.logSummary("when loading finished");
			List<ModCatalog.Entry> failures = ModCatalog.failures();
			// The catalogue projection attaches a finding only to a row with the same id, so a confirmed loss owned
			// by the kernel itself or by a config no single mod claims reaches the gate and the prompt and nothing a
			// player reads. Those are listed here in their own section, and they keep the file and the warning.
			List<CompatibilityFinding> unattributed = CompatibilityFindings.unattributed();
			boolean clean = failures.isEmpty() && unattributed.isEmpty();
			if (clean && loadingFinished && reported.compareAndSet(false, true)) {
				ForbricLog.info("[Forbric/Load] every mod finished loading");
			}
			// Mods the player switched off did not fail, so they leave the success line alone. They do keep the
			// file: a jar sitting in mods/ that never loads is exactly what a player forgets they asked for.
			List<String> disabled = DisabledMods.switchedOff();
			// Suspicions alone are a clean boot and keep no file. Its presence is the signal -- push-and-run counts
			// every load-report.txt as a named failure, the gate controls read "no file" as clean -- and fabric-api
			// on its own brings two dozen preflight suspicions to every boot. They are in the machine report always,
			// and in this file as notes beside a real failure, which is when someone is reading it to troubleshoot.
			if (clean && disabled.isEmpty()) {
				if (file != null) Files.deleteIfExists(file);
				lastRendered = null;
				return;
			}
			// Noticed and not proved. Notes, not failures: they mark no mod and never stop the success line.
			List<CompatibilityFinding> suspected = CompatibilityFindings.suspected();
			java.util.Set<String> unsupported = new java.util.HashSet<>();
			for (net.forbric.kernel.discovery.MetadataFailures.Lost lost : net.forbric.kernel.discovery.MetadataFailures.lost()) {
				if (lost.kind() == net.forbric.kernel.discovery.MetadataFailures.Kind.UNSUPPORTED) {
					unsupported.add(String.valueOf(lost.jar().getFileName()));
				}
			}
			String rendered = render(chinese(), failures, unattributed, suspected, disabled, unsupported, RegistrationStop.stopped());
			synchronized (KernelLoadReport.class) {
				if (rendered.equals(lastRendered)) return;
				if (lastRendered != null && !rewriteEnabled()) return;
				if (!disabled.isEmpty()) {
					ForbricLog.info("[Forbric/Load] %s — details in .forbric-kernel/%s", switchedOffLine(false, disabled), FILE);
				}
				if (!failures.isEmpty()) {
					List<String> ids = new ArrayList<>();
					for (ModCatalog.Entry e : failures) ids.add(e.modId());
					ForbricLog.warn("[Forbric/Load] %d mod(s) did not finish loading: %s — details in .forbric-kernel/%s",
							failures.size(), String.join(", ", ids), FILE);
				}
				if (!unattributed.isEmpty()) {
					List<String> keys = new ArrayList<>();
					for (CompatibilityFinding f : unattributed) keys.add(f.key());
					ForbricLog.warn("[Forbric/Load] %d confirmed compatibility finding(s) belong to no installed mod: %s — "
							+ "details in .forbric-kernel/%s", unattributed.size(), String.join(", ", keys), FILE);
				}
				// Only a failure takes the success line away; a file naming switched-off jars alone does not.
				if (!clean) reported.set(true);
				lastRendered = rendered;
				if (file == null) return;
				Files.createDirectories(file.getParent());
				Files.writeString(file, rendered, StandardCharsets.UTF_8);
				writes.incrementAndGet();
			}
		} catch (Throwable t) {
			Caught.warn(t, "[Forbric/Load] could not write the load report");
		}
	}

	/** Machine evidence is always emitted, including a zero-finding census, and never follows a UI waiver. */
	private static synchronized void writeCompatibility(Path report) {
		if (report == null) return;
		Path temporary = null;
		try {
			Files.createDirectories(report.getParent());
			temporary = Files.createTempFile(report.getParent(), ".compatibility-report-", ".json");
			String facts = net.forbric.api.CompatibilityFindings.toJson();
			String policy = net.forbric.kernel.ui.CompatibilityDecision.policy().name();
			Files.writeString(temporary, "{\"policy\":\"" + policy + "\"," + facts.substring(1), StandardCharsets.UTF_8);
			Files.move(temporary, report.resolveSibling("compatibility-report.json"),
					java.nio.file.StandardCopyOption.ATOMIC_MOVE, java.nio.file.StandardCopyOption.REPLACE_EXISTING);
		} catch (Exception failed) {
			// Keep the preceding complete snapshot if this filesystem cannot atomically replace it. Evidence
			// collection checks freshness; publishing half a report could instead fabricate a clean verdict.
			Caught.warn(failed, "[Forbric/Compatibility] could not write compatibility-report.json");
		} finally {
			if (temporary != null) try { Files.deleteIfExists(temporary); } catch (Exception ignored) { Caught.expected(ignored); }
		}
	}

	static boolean rewriteEnabled() {
		return !"off".equalsIgnoreCase(System.getProperty(REWRITE_PROPERTY, "on"));
	}

	/** How many times the file was written; a test seam. */
	static int writes() {
		return writes.get();
	}

	/** Forgets what was written, so a test starts from a fresh boot's state. */
	static void reset() {
		synchronized (KernelLoadReport.class) {
			lastRendered = null;
			reported.set(false);
			writes.set(0);
		}
	}

	/** Package-private so both renderings can be asserted without a locale dance. */
	static String render(boolean zh, List<ModCatalog.Entry> failures) {
		return render(zh, failures, List.of(), List.of());
	}

	/**
	 * @param unattributed confirmed findings no catalogue row can carry; see {@link CompatibilityFindings#unattributed}
	 * @param suspected    findings nobody proved; listed as notes so a player or a bug report can see them without
	 *                     any mod being called broken
	 */
	static String render(boolean zh, List<ModCatalog.Entry> failures, List<CompatibilityFinding> unattributed,
			List<CompatibilityFinding> suspected) {
		return render(zh, failures, unattributed, suspected, List.of());
	}

	/** @param disabled the jars {@link DisabledMods} switched off this boot, by file name */
	static String render(boolean zh, List<ModCatalog.Entry> failures, List<CompatibilityFinding> unattributed,
			List<CompatibilityFinding> suspected, List<String> disabled) {
		return render(zh, failures, unattributed, suspected, disabled, java.util.Set.of());
	}

	/**
	 * @param unsupported the file names of the jars refused as MinecraftForge mods ({@code MetadataFailures}). Their
	 *                    rows say so, and what to get instead, in the report's language through {@code DialogLang}
	 *                    rather than "did not finish loading": none of them started. The general advice below — a
	 *                    wrong Minecraft version, a missing dependency, "their classes did load" — is not true of
	 *                    them, so a report whose every failure is a refusal leaves it out.
	 */
	static String render(boolean zh, List<ModCatalog.Entry> failures, List<CompatibilityFinding> unattributed,
			List<CompatibilityFinding> suspected, List<String> disabled, java.util.Set<String> unsupported) {
		return render(zh, failures, unattributed, suspected, disabled, unsupported, false);
	}

	/**
	 * @param stopped whether this boot stopped on a mod's failure ({@link RegistrationStop#stopped}): since D82 a mod that
	 *                throws while the game loads stops the game as its own loader does, whatever the compatibility policy.
	 *                The advice and the note then say that, and not that Forbric carried on without the mod — which is what
	 *                they said after every stop until lane STOP's review (A-1).
	 */
	static String render(boolean zh, List<ModCatalog.Entry> failures, List<CompatibilityFinding> unattributed,
			List<CompatibilityFinding> suspected, List<String> disabled, java.util.Set<String> unsupported, boolean stopped) {
		net.forbric.kernel.ui.DialogLang lang = zh ? net.forbric.kernel.ui.DialogLang.ZH_CN : net.forbric.kernel.ui.DialogLang.EN;
		StringBuilder sb = new StringBuilder();
		boolean headline = !failures.isEmpty() || (unattributed.isEmpty() && suspected.isEmpty() && disabled.isEmpty());
		if (zh) {
			sb.append("Forbric 加载报告\n");
			sb.append("=================\n\n");
			if (headline) sb.append("这一次启动，有 ").append(failures.size()).append(" 个 mod 没有完成加载。\n\n");
		} else {
			sb.append("Forbric load report\n");
			sb.append("===================\n\n");
			if (headline) sb.append(failures.size()).append(" mod(s) did not finish loading this time.\n\n");
		}
		if (!disabled.isEmpty()) {
			sb.append(switchedOffLine(zh, disabled)).append('\n');
			sb.append(zh ? "它们这次没有加载。想重新启用哪个，就把它那一行从 mods 文件夹旁边的 " + DisabledMods.FILE + " 里删掉。\n\n"
					: "They were not loaded. To turn one back on, delete its line from " + DisabledMods.FILE
							+ ", next to your mods folder.\n\n");
		}

		for (ModCatalog.Entry e : failures) {
			sb.append("  ").append(e.name());
			if (!e.modId().equals(e.name())) sb.append("  (").append(e.modId()).append(')');
			sb.append('\n');
			if (!e.jar().isEmpty()) sb.append("    ").append(e.jar()).append('\n');
			if (unsupported.contains(e.jar())) {
				sb.append("    ").append(lang.get("report.unsupported.what")).append('\n');
				sb.append("    ").append(lang.get("report.unsupported.fix", e.name(), e.jar())).append("\n\n");
				continue;
			}
			String what = e.refused()
					? (zh ? "没有加载" : "not loaded")
					: e.status() == ModCatalog.Status.FAILED
							? (zh ? "没有完成加载" : "did not finish loading")
							: (zh ? "有一部分没有跑起来" : "partly did not run");
			sb.append("    ").append(what);
			if (!e.statusDetail().isEmpty()) sb.append(" — ").append(e.statusDetail());
			sb.append('\n');
			for (DependencyAudit.Unmet dep : DependencyAudit.unmetOf(e.modId())) {
				sb.append("    ").append(unmetLine(zh, dep)).append('\n');
			}
			String kernelType = kernelSubject(e.modId());
			if (kernelType != null) {
				sb.append("    ").append(zh
						? "Forbric 交给这个 mod 的对象（" + kernelType + "）不是它自己的加载器会给的类型 —— 这是 Forbric 的问题，"
								+ "不一定是这个 mod 的错，请把它报告给 Forbric。"
						: "Forbric handed this mod an object of its own (" + kernelType + ") that is not the type the mod's own "
								+ "loader hands it — a Forbric problem, not necessarily this mod's; please report it to Forbric.");
				sb.append('\n');
			}
			// Who else declared they need this one. When the entry above is a library -- and in this project's
			// history most of them are -- the player is not looking at the library, they are looking at the mods
			// that quietly stopped doing anything, and nothing named those anywhere.
			List<String> dependents = Dependents.of(e.modId());
			if (!dependents.isEmpty()) {
				sb.append("    ").append(zh ? "还有 " : "");
				sb.append(zh
						? dependents.size() + " 个 mod 说它们需要这个：" + String.join("、", dependents)
						: dependents.size() + " other mod(s) require this one: " + String.join(", ", dependents));
				sb.append('\n');
			}
			sb.append('\n');
		}

		List<DependencyAudit.Unmet> extraUnmet = new ArrayList<>();
		for (DependencyAudit.Unmet dep : DependencyAudit.unmet()) {
			boolean listed = failures.stream().anyMatch(e -> e.modId().equals(dep.requiredBy()));
			if (!listed) extraUnmet.add(dep);
		}
		if (!extraUnmet.isEmpty()) {
			if (zh) {
				sb.append("未满足的必需依赖\n");
				sb.append("----------------\n");
			} else {
				sb.append("Unmet required dependencies\n");
				sb.append("---------------------------\n");
			}
			for (DependencyAudit.Unmet dep : extraUnmet) {
				String name = dep.requiredByName() == null || dep.requiredByName().isBlank() ? dep.requiredBy() : dep.requiredByName();
				sb.append("  ").append(name);
				if (!name.equals(dep.requiredBy())) sb.append("  (").append(dep.requiredBy()).append(')');
				sb.append('\n');
				sb.append("    ").append(unmetLine(zh, dep)).append('\n');
			}
			sb.append('\n');
		}
		if (!unattributed.isEmpty()) {
			if (zh) {
				sb.append("不属于某一个 mod 的问题\n");
				sb.append("----------------------\n");
				sb.append("Forbric 确认了下面这些问题，但它们不属于你装的任何一个 mod（属于 Forbric 自己，\n");
				sb.append("或者属于一个没有唯一主人的 mixin 配置），所以 Mods 界面上没有对应的那一行。\n\n");
			} else {
				sb.append("Not tied to one mod\n");
				sb.append("-------------------\n");
				sb.append("Forbric confirmed these problems, but they belong to no installed mod (they are Forbric's own,\n");
				sb.append("or a mixin config no single mod claims), so no row on the Mods screen carries them.\n\n");
			}
			for (CompatibilityFinding f : unattributed) finding(sb, f);
			sb.append('\n');
		}
		if (!suspected.isEmpty()) {
			if (zh) {
				sb.append("可能的问题（未确认）\n");
				sb.append("--------------------\n");
				sb.append("下面这些是 Forbric 注意到、但没能证实的情况。它们没有让任何 mod 被标记为出错，\n");
				sb.append("也没有阻止启动；列在这里只是为了排查问题时能看到。\n\n");
			} else {
				sb.append("Possible problems (not confirmed)\n");
				sb.append("---------------------------------\n");
				sb.append("Forbric noticed these but could not prove them. They did not mark any mod as broken and did not\n");
				sb.append("stop anything; they are listed so that they can be seen when something needs troubleshooting.\n\n");
			}
			for (CompatibilityFinding f : suspected) finding(sb, f);
			sb.append('\n');
		}
		// The advice below is about mods that did not finish; with none, it would only send the reader to remove
		// something that is not the problem. A boot that stopped says so whatever the rows: a stop no mod row carries (a
		// NeoForge registration step, say) left only the findings above, which describe the state before the stop.
		if (failures.isEmpty()) {
			if (stopped) {
				sb.append(zh ? "游戏在一个 mod 加载出错时停下了，就像它自己的加载器会做的那样；具体的报错在 logs/latest.log 和 crash-reports\n"
						+ "文件夹里的崩溃报告里。上面这些记录的是停下之前的情况。\n"
						: "The game stopped at a mod's error while it loaded, as that mod's own loader stops it; the error is in\n"
								+ "logs/latest.log and in the crash report in the crash-reports folder. What is listed above is the\n"
								+ "state before it stopped.\n");
				return sb.toString();
			}
			if (!unattributed.isEmpty()) {
				sb.append(zh ? "在 logs/latest.log 里搜上面的编号，那里有具体的报错；证据在 .forbric-kernel/compatibility-report.json。\n"
						: "Search logs/latest.log for the ids above for the actual error; the evidence is in\n"
								+ ".forbric-kernel/compatibility-report.json.\n");
			}
			return sb.toString();
		}
		boolean anyRefused = failures.stream().anyMatch(e -> unsupported.contains(e.jar()));
		if (anyRefused) sb.append(lang.get("report.unsupported.advice")).append("\n\n");
		if (failures.stream().allMatch(e -> unsupported.contains(e.jar()) || e.refused())) return sb.toString();
		// Every mod left to advise about failed on an object of the kernel's: the usual guesses (another Minecraft
		// version, a missing dependency) are about the mod, and send the player after the wrong culprit.
		boolean kernelOnly = failures.stream().filter(e -> !unsupported.contains(e.jar()))
				.allMatch(e -> kernelSubject(e.modId()) != null);

		if (stopped) {
			if (zh) {
				sb.append("怎么办\n");
				sb.append("------\n");
				sb.append("游戏在上面这个 mod 的报错处停下了，就像它自己的加载器（NeoForge 或 Fabric）会做的那样。\n");
				sb.append("具体的报错在 logs/latest.log 里，也在 crash-reports 文件夹里的崩溃报告里。\n");
				if (kernelOnly) {
					sb.append("出错的是 Forbric 交给这个 mod 的对象，不是 mod 本身：请把 logs/latest.log 报告给 Forbric。\n");
					sb.append("在修好之前，把它从 mods 文件夹里拿出来，游戏的其余部分就能启动。\n\n");
				} else {
					sb.append("常见原因是这个 mod 是给别的 Minecraft 版本做的，或者它需要的另一个 mod 没装。\n");
					sb.append("把它从 mods 文件夹里拿出来，游戏的其余部分就能启动。\n\n");
				}
				sb.append("说明\n");
				sb.append("----\n");
				sb.append("mod 在游戏加载时出错，游戏就会停下，不管兼容性怎么选。这份报告记录停下之前的加载结果。\n");
			} else {
				sb.append("What to do\n");
				sb.append("----------\n");
				sb.append("The game stopped at this mod's error, as the mod's own loader (NeoForge or Fabric) stops it.\n");
				sb.append("The error is in logs/latest.log and in the crash report in the crash-reports folder.\n");
				if (kernelOnly) {
					sb.append("It is in an object Forbric handed the mod, not in the mod itself: please report it to Forbric\n");
					sb.append("with logs/latest.log. Until that is fixed, taking the mod out of the mods folder lets the rest\n");
					sb.append("of the game start.\n\n");
				} else {
					sb.append("The usual reasons are that the mod was built for a different Minecraft version, or that\n");
					sb.append("something it needs is not installed. Taking it out of the mods folder lets the rest of the\n");
					sb.append("game start.\n\n");
				}
				sb.append("Note\n");
				sb.append("----\n");
				sb.append("A mod that fails while the game loads stops the game, whatever the compatibility setting. This\n");
				sb.append("records what had loaded before it stopped.\n");
			}
			return sb.toString();
		}
		if (zh) {
			sb.append("怎么办\n");
			sb.append("------\n");
			sb.append("先在 logs/latest.log 里搜上面的 mod 名字，那里有具体的报错。\n");
			if (kernelOnly) {
				sb.append("出错的是 Forbric 交给这个 mod 的对象，不是 mod 本身：请把 logs/latest.log 报告给 Forbric。\n");
				sb.append("在修好之前，把它从 mods 文件夹里拿出来，游戏的其余部分照常能玩。\n\n");
			} else {
				sb.append("常见原因是这个 mod 是给别的 Minecraft 版本做的，或者它需要的另一个 mod 没装。\n");
				sb.append("把它从 mods 文件夹里拿出来，游戏的其余部分照常能玩。\n\n");
			}
			sb.append("说明\n");
			sb.append("----\n");
			sb.append("Forbric 不会因为一个 mod 出问题就停下来，它会把能装的都装上。所以上面这些 mod\n");
			sb.append("其实还有一部分留在游戏里（它们的类已经加载了），只是没有走完自己的初始化。\n");
			sb.append("这份报告记录加载结果，是否继续由兼容性选择决定。\n");
		} else {
			sb.append("What to do\n");
			sb.append("----------\n");
			sb.append("Search logs/latest.log for the names above; the actual error is there.\n");
			if (kernelOnly) {
				sb.append("It is in an object Forbric handed the mod, not in the mod itself: please report it to Forbric\n");
				sb.append("with logs/latest.log. Until that is fixed, taking the mod out of the mods folder leaves the\n");
				sb.append("rest of the game working.\n\n");
			} else {
				sb.append("The usual reasons are that the mod was built for a different Minecraft version, or that\n");
				sb.append("something it needs is not installed. Taking it out of the mods folder leaves the rest of\n");
				sb.append("the game working.\n\n");
			}
			sb.append("Note\n");
			sb.append("----\n");
			sb.append("Forbric does not stop at the first mod that goes wrong; it loads everything it can. So the\n");
			sb.append("mods above are still partly present — their classes did load — they just did not finish\n");
			sb.append("initialising. This records loading results; whether the game continues depends on the compatibility decision.\n");
		}
		return sb.toString();
	}

	/** The one line naming the switched-off jars; English is also what the log says, whatever the system language. */
	static String switchedOffLine(boolean zh, List<String> disabled) {
		return zh ? DisabledMods.FILE + " 里关掉了 " + disabled.size() + " 个 mod：" + String.join("、", disabled)
				: disabled.size() + " mod(s) switched off in " + DisabledMods.FILE + ": " + String.join(", ", disabled);
	}

	/**
	 * The kernel class {@code modId}'s confirmed failure is about, when its evidence says the failure was a kernel object
	 * breaking a native type's contract ({@link KernelTypeMismatch}), else null.
	 */
	static String kernelSubject(String modId) {
		for (CompatibilityFinding f : CompatibilityFindings.all()) {
			if (!f.modId().equals(modId) || f.confidence() != CompatibilityFinding.Confidence.CONFIRMED) continue;
			if (!f.evidence().contains(KernelTypeMismatch.KERNEL_TYPE)) continue;
			String subject = KernelTypeMismatch.subjectIn(f.evidence());
			if (subject != null) return subject;
		}
		return null;
	}

	private static String unmetLine(boolean zh, DependencyAudit.Unmet dep) {
		if (dep.absent()) {
			if (dep.otherSideOnly()) {
				return zh
						? "它声明需要 " + dep.requiredId() + "（" + dep.requiredRange() + "），但它只声明在另一端运行，没有加载"
						: "it declares that it requires " + dep.requiredId() + " (" + dep.requiredRange()
								+ "), which is declared for the other side only";
			}
			return zh
					? "它声明需要 " + dep.requiredId() + "（" + dep.requiredRange() + "），但没有安装"
					: "it declares that it requires " + dep.requiredId() + " (" + dep.requiredRange()
							+ "), which is not installed";
		}
		return zh
				? "它声明需要 " + dep.requiredId() + "（" + dep.requiredRange() + "），但安装的是 " + dep.installedVersion()
				: "it declares that it requires " + dep.requiredId() + " (" + dep.requiredRange() + "), but "
						+ dep.installedVersion() + " is installed";
	}

	/** One finding as a player reads it: who, what, why, and the id a log search or a bug report can quote. */
	private static void finding(StringBuilder sb, CompatibilityFinding f) {
		String name = ModCatalog.everything().stream().filter(e -> e.modId().equals(f.modId()))
				.map(ModCatalog.Entry::name).findFirst().orElse(f.modId());
		sb.append("  ").append(name);
		if (!name.equals(f.modId())) sb.append("  (").append(f.modId()).append(')');
		sb.append('\n');
		sb.append("    ").append(f.feature()).append(" — ").append(f.detail()).append('\n');
		sb.append("    ").append(f.id()).append('\n');
	}
}
