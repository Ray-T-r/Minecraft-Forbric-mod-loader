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

package net.forbric.installer.kernel;

import java.nio.file.Path;
import java.util.List;
import java.util.Locale;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Bilingual (English / Simplified Chinese) user-facing strings for the entire installer.
 *
 * <p>Language selection follows the same rule as the kernel's {@code DialogLang}: {@code -Dforbric.dialogLanguage}
 * wins when set; otherwise any {@code zh} default locale selects Chinese and everything else selects English.
 * Machine-parsed markers — bracket tags ({@code [neoform]}, {@code [neoforge-runtime]}, {@code [vanilla-reference]},
 * {@code [link-check]}, {@code [cleanup]}), {@code RESULT:}/{@code ALSO:} prefixes, {@code == ... ==} dividers, file
 * paths, Maven coordinates and {@link Pins#stamp()} — are preserved unchanged in both languages.
 */
final class InstallerText {
	private static final Pattern LINK_CHECK_SUMMARY = Pattern.compile(
			"^\\[link-check\\] loaded (\\d+) classes \\((\\d+) scanned; (\\d+) references judged, (\\d+) unresolvable"
					+ " through an unread supertype, (\\d+) out of scope\\); dangling references: (\\d+)$");

	private InstallerText() {
	}

	/** True for a Chinese locale, or when {@code -Dforbric.dialogLanguage} names one. */
	static boolean chinese() {
		String forced = System.getProperty("forbric.dialogLanguage", "").trim().toLowerCase(Locale.ROOT);
		if (!forced.isEmpty()) return forced.startsWith("zh");
		return "zh".equals(Locale.getDefault().getLanguage());
	}

	// --- window & GUI (InstallerGui) ------------------------------------------------------------------------------

	/** The window title bar. */
	static String windowTitle() {
		return chinese() ? "Forbric 安装器" : "Forbric Installer";
	}

	/** The installer window's one-line heading. */
	static String title() {
		return chinese() ? "Forbric —— 在同一个游戏里运行 Fabric 和 NeoForge mod"
				: "Forbric — Fabric and NeoForge mods in one game";
	}

	/** Intro paragraph under the heading. */
	static String windowIntro() {
		return chinese()
				? "安装一个常用启动器可以直接启动的版本。选择你的游戏目录并点击“安装”，其余文件会在安装过程中自动下载并在本机完成构建。“已构建产物”请留空，该项仅供开发者使用。"
				: "Installs a version your usual launcher can start. Choose your game "
						+ "directory and press Install: everything else is downloaded and built on this computer while it "
						+ "installs. Leave \"Built artifacts\" empty; it is only for developers.";
	}

	static String fieldGameVersion() {
		return chinese() ? "游戏版本" : "Game version";
	}

	static String fieldLoaderVersion() {
		return chinese() ? "加载器版本" : "Loader version";
	}

	static String fieldGameDirectory() {
		return chinese() ? "游戏目录" : "Game directory";
	}

	static String fieldBuiltArtifacts() {
		return chinese() ? "已构建产物" : "Built artifacts";
	}

	static String fieldBuiltArtifactsLabel() {
		return chinese() ? "已构建产物（请留空）" : "Built artifacts (leave empty)";
	}

	static String fieldBuiltArtifactsTooltip() {
		return chinese()
				? "<html>请留空：安装器会自动下载并构建所需的游戏文件。<br>"
						+ "仅面向已自行构建 NeoForge 修补后游戏本体和 NeoForge 运行时的<br>"
						+ "开发者，用于跳过构建步骤。</html>"
				: "<html>Leave this empty: the installer downloads and builds the game files it needs.<br>"
						+ "Only for developers who already built NeoForge's patched game and the NeoForge<br>"
						+ "runtime for Forbric, to skip that build.</html>";
	}

	static String browseButton() {
		return chinese() ? "浏览…" : "Browse…";
	}

	static String installButton() {
		return chinese() ? "安装" : "Install";
	}

	static String chooseMinecraftDirTitle() {
		return chinese() ? "选择 Minecraft 目录" : "Choose the Minecraft directory";
	}

	static String chooseArtifactsDirTitle() {
		return chinese()
				? "仅限开发者：选择存放已构建的 NeoForge 修补游戏和 NeoForge 运行时的目录"
				: "Developers only: the directory holding NeoForge's patched game and the NeoForge runtime you built";
	}

	static String emptyGameDirectory() {
		return chinese()
				? "游戏目录为空。请选择启动器存放游戏的文件夹（通常名为 .minecraft），然后再次点击“安装”。"
				: "Game directory is empty. Choose the folder your launcher keeps the game in"
						+ " (usually called .minecraft), then press Install again.";
	}

	static String invalidFolderPath(String field, String raw, String reason) {
		return chinese()
				? field + "：“" + raw + "”不是本机可接受的文件夹路径（" + reason + "）。请点击“浏览…”选择文件夹，不要手动输入。"
				: field + ": \"" + raw + "\" is not a folder path this computer accepts ("
						+ reason + "). Choose the folder with Browse… instead of typing it.";
	}

	static String installFailed(String detail) {
		return chinese() ? "安装失败：" + detail : "Install failed: " + detail;
	}

	// --- CLI (Main) -----------------------------------------------------------------------------------------------

	static String noDisplay() {
		return chinese() ? "没有可用的图形界面，且未提供命令行参数" : "no display available, and no arguments given";
	}

	static String unknownOption(String option) {
		return chinese() ? "未知选项：" + option : "unknown option: " + option;
	}

	static String optionNeedsValue(String option) {
		return chinese() ? option + " 需要提供参数值" : option + " needs a value";
	}

	static String dirRequired() {
		return chinese() ? "无窗口模式必须指定 --dir" : "--dir is required when running without a window";
	}

	static String slimOfflineRefused() {
		return chinese()
				? "此安装器未内置核心文件，且 --offline 禁止从发布页下载；请去掉 --offline，或改用内置文件的安装器"
				: "this installer carries no jars and --offline forbids fetching them from the"
						+ " release; drop --offline, or use an installer built with its payload";
	}

	static String cliHeader() {
		return chinese() ? "Forbric 安装器" : "Forbric installer";
	}

	static String cliMinecraftDir(Path dir) {
		return chinese() ? "  Minecraft 目录 : " + dir : "  minecraft dir : " + dir;
	}

	static String cliGameVersion(String mcVersion) {
		return chinese() ? "  游戏版本       : " + mcVersion : "  game version  : " + mcVersion;
	}

	static String cliForbricJars(String source) {
		return chinese() ? "  Forbric 文件   : " + source : "  Forbric jars  : " + source;
	}

	static String sourceBundledOffline() {
		return chinese() ? "内置（离线）" : "bundled (offline)";
	}

	static String sourceGitHubRelease(String description) {
		return chinese() ? "GitHub 发布版 " + description : "GitHub release " + description;
	}

	static String sourceBundledWithFallback(String description) {
		return chinese() ? "内置（回退源：发布版 " + description + "）" : "bundled (release " + description + " as fallback)";
	}

	static String cliInstallFailed(String message) {
		return chinese() ? "安装失败：" + message : "install failed: " + message;
	}

	static List<String> cliUsage() {
		if (chinese()) {
			return List.of(
					"用法: java -jar forbric-kernel-installer.jar [--dir DIR [选项]]",
					"      java -jar forbric-kernel-installer.jar --doctor [--dir DIR] [--jdk PATH]",
					"      不带参数运行时打开图形安装窗口",
					"",
					"  --dir DIR        要安装到的 Minecraft 目录",
					"  --mc " + Pins.MINECRAFT + "        基础游戏版本（默认 " + Pins.MINECRAFT + "）",
					"  --artifacts DIR  仅限开发者：指定已自行构建的 NeoForge 修补游戏和 NeoForge 运行时目录，",
					"                   以跳过构建步骤。普通用户请省略，安装器会自动下载并构建。",
					"  --jdk PATH       指定用于构建游戏产物的 JVM（Java " + JdkLocator.MINIMUM_FEATURE + "+）",
					"  --doctor         仅检查当前环境能否安装，不写入任何文件",
					"  --remote         即使安装器已内置文件，也从发布页下载 Forbric 文件",
					"  --release TAG    安装指定发布版本（会放弃内置的清单校验和锁定）",
					"  --mirror PREFIX  github.com 下载代理前缀（例如 https://ghproxy.example/）",
					"  --offline        不从网络下载 Forbric 自身文件");
		}
		return List.of(
				"usage: java -jar forbric-kernel-installer.jar [--dir DIR [options]]",
				"       java -jar forbric-kernel-installer.jar --doctor [--dir DIR] [--jdk PATH]",
				"       with no arguments, opens the installer window",
				"",
				"  --dir DIR        the Minecraft directory to install into",
				"  --mc " + Pins.MINECRAFT + "        the base version (default " + Pins.MINECRAFT + ")",
				"  --artifacts DIR  developers only: NeoForge's patched game and the NeoForge runtime you",
				"                   built, used instead of building them. Leave it out: the installer",
				"                   downloads and builds everything it needs.",
				"  --jdk PATH       a JVM (Java " + JdkLocator.MINIMUM_FEATURE + "+) to build the game artifacts with",
				"  --doctor         report whether an install would work here, and write nothing",
				"  --remote         take Forbric's jars from the release even if carried here",
				"  --release TAG    install a specific release (discards the compiled-in manifest pin)",
				"  --mirror PREFIX  a relay in front of github.com (e.g. https://ghproxy.example/)",
				"  --offline        never touch the network for Forbric's own jars");
	}

	// --- Doctor & JdkLocator --------------------------------------------------------------------------------------

	static String doctorTitle() {
		return chinese() ? "Forbric 安装器 —— 环境检查" : "Forbric installer — toolchain check";
	}

	static String doctorPlatform(String osName, String osArch) {
		return chinese() ? "运行平台      : " + osName + " " + osArch : "platform      : " + osName + " " + osArch;
	}

	static String doctorThisJvm(Runtime.Version version, String javaHome) {
		return chinese() ? "当前 JVM      : Java " + version + "  (" + javaHome + ")"
				: "this JVM      : Java " + version + "  (" + javaHome + ")";
	}

	static String doctorMinecraftDir(Path mcDir, boolean exists) {
		if (chinese()) {
			return "Minecraft 目录 : " + mcDir + (exists ? "" : "   [未找到]");
		}
		return "minecraft dir : " + mcDir + (exists ? "" : "   [not found]");
	}

	static String doctorBaseVersion(String mcVersion, boolean installed) {
		if (chinese()) {
			return "基础版本 " + mcVersion + "  : " + (installed ? "已安装" : "未安装 —— 安装时将自动从 Mojang 下载");
		}
		return "base " + mcVersion + "     : "
				+ (installed ? "installed" : "not installed — the installer will fetch it from Mojang");
	}

	static String doctorPins(String stamp) {
		return chinese() ? "版本锁定      : " + stamp : "pins          : " + stamp;
	}

	static String doctorLauncherJvmsNone() {
		return chinese() ? "启动器 JVM    : 在 runtime/ 目录下未找到"
				: "launcher JVMs : none found under any runtime/ directory";
	}

	static String doctorLauncherJvmsFound(int count) {
		return chinese() ? "启动器 JVM    : 找到 " + count + " 个" : "launcher JVMs : " + count + " found";
	}

	static String doctorProbeUnusable() {
		return chinese() ? "不可用" : "unusable";
	}

	static String doctorProbeCannotStartChild(String reason) {
		return chinese() ? "无法启动子进程（" + reason + "）" : "cannot start child process (" + reason + ")";
	}

	static String doctorBuildJvm(String line) {
		return chinese() ? "构建用 JVM    : " + line : "build JVM     : " + line;
	}

	static String doctorBuildJvmNone() {
		return chinese() ? "构建用 JVM    : 无可用版本" : "build JVM     : NONE USABLE";
	}

	static String doctorBuildModeInProcess(String reason) {
		return chinese()
				? "构建方式      : 进程内回退（无法启动子进程：" + reason + "）"
				: "build mode    : in-process fallback (cannot start child process: " + reason + ")";
	}

	static String doctorGameArtifacts(Path artifactDir) {
		if (chinese()) {
			return "游戏产物      : " + (artifactDir == null ? "未手动指定（--artifacts），安装时自动构建" : "查找目录 " + artifactDir);
		}
		return "game artifacts: " + (artifactDir == null ? "none supplied (--artifacts), they will be built"
				: "looking in " + artifactDir);
	}

	static String doctorArtifactStateToBuild() {
		return chinese() ? "待构建" : "to build";
	}

	static String doctorArtifactStateMissing() {
		return chinese() ? "缺失" : "missing";
	}

	static String doctorArtifactStateWrong() {
		return chinese() ? "文件错误" : "WRONG FILE";
	}

	static String doctorArtifactStatePresent() {
		return chinese() ? "已就绪" : "present";
	}

	static String doctorDiskCold(int peakMb, int residentMb) {
		return chinese()
				? "磁盘空间      : 峰值约 " + peakMb + " MB，安装完成后占用约 " + residentMb + " MB"
				: "disk          : about " + peakMb + " MB at peak, about " + residentMb + " MB kept afterwards";
	}

	static String doctorDiskSupplied() {
		return chinese()
				? "磁盘空间      : 无需构建 —— 两个游戏产物均已存在"
				: "disk          : nothing to build — both artifacts are already here";
	}

	static String doctorResultRefuseArtifacts() {
		return chinese()
				? "RESULT: 安装将拒绝所提供的游戏产物。"
				: "RESULT: an install would refuse the supplied game artifacts.";
	}

	static String doctorResultNoBuildJvm(String prefix) {
		return chinese()
				? prefix + "本机尚无法构建游戏产物。"
				: prefix + "this machine cannot build the game artifacts yet.";
	}

	static String doctorResultNoLinkCheckJvm(String prefix) {
		return chinese()
				? prefix + "本机没有可用的 Java 来对所提供的游戏产物执行链接检查。"
				: prefix + "this machine has no usable Java to link-check the supplied game artifacts with.";
	}

	static String doctorResultReadyNoBuild() {
		return chinese()
				? "RESULT: 已就绪，可直接安装（无需构建）。"
				: "RESULT: ready to install, with no build needed.";
	}

	static String doctorResultReadyToBuild() {
		return chinese()
				? "RESULT: 已就绪，可以安装；将先在本机构建游戏产物。"
				: "RESULT: ready to install; the game artifacts will be built here first.";
	}

	static String jvmSourceCurrent() {
		return chinese() ? "当前运行安装器的 JVM" : "the JVM running this installer";
	}

	static String jvmSourceLauncher() {
		return chinese() ? "Minecraft 启动器内置运行时" : "the Minecraft launcher's runtime";
	}

	static String jvmSourceSystem() {
		return chinese() ? "系统 Java" : "the system";
	}

	static String jdkExplicitCannotStart(Path explicit, String reason) {
		return chinese()
				? "--jdk " + explicit + " 不可用：无法启动子进程（" + reason + "）"
				: "--jdk " + explicit + " is not usable: cannot start child process (" + reason + ")";
	}

	static String jdkExplicitDidNotRun(Path explicit) {
		return chinese()
				? "--jdk " + explicit + " 不可用：无法运行"
				: "--jdk " + explicit + " is not usable: it did not run";
	}

	static String jdkExplicitTooOld(Path explicit, int feature, int minimum) {
		return chinese()
				? "--jdk " + explicit + " 不可用：它是 Java " + feature + "，需要 Java " + minimum + " 或更新版本"
				: "--jdk " + explicit + " is not usable: it is Java " + feature + ", and Java " + minimum
						+ " or newer is needed";
	}

	static String jdkRejectedOwn(int feature) {
		return chinese() ? "当前安装器的 JVM（Java " + feature + "）" : "this installer's own JVM (Java " + feature + ")";
	}

	static String jdkRejectedCandidate(Path candidate, JdkLocator.ProbeResult probe) {
		if (!probe.started()) {
			return chinese()
					? candidate + "（无法启动子进程：" + probe.startFailure() + "）"
					: candidate + " (cannot start child process: " + probe.startFailure() + ")";
		}
		if (probe.feature() < 0) {
			return chinese() ? candidate + "（无法运行）" : candidate + " (did not run)";
		}
		return candidate + " (Java " + probe.feature() + ")";
	}

	static String jdkNoneFound(int minimum, List<String> rejected) {
		StringBuilder sb = new StringBuilder();
		if (chinese()) {
			sb.append("未找到 Java ").append(minimum).append(" 或更新版本，构建游戏产物需要该版本。");
			if (!rejected.isEmpty()) {
				sb.append("\n已尝试：");
				for (String r : rejected) sb.append("\n  - ").append(r);
			}
			sb.append("\n请先启动一次 Minecraft ").append(Pins.MINECRAFT).append(" 让启动器下载运行时，或通过 --jdk <路径> 指定。");
		} else {
			sb.append("no Java ").append(minimum)
					.append(" or newer was found, and the install needs one to build the game artifacts.");
			if (!rejected.isEmpty()) {
				sb.append("\nTried:");
				for (String r : rejected) sb.append("\n  - ").append(r);
			}
			sb.append("\nStart Minecraft ").append(Pins.MINECRAFT)
					.append(" once so the launcher downloads its runtime, or pass --jdk <path>.");
		}
		return sb.toString();
	}

	// --- Installer flow (Installer) -------------------------------------------------------------------------------

	static String minecraftDir(Path mcDir) {
		return chinese() ? "Minecraft 目录：" + mcDir : "Minecraft directory: " + mcDir;
	}

	static String minecraftLibraries(int count) {
		return chinese() ? "将由内核接管 " + count + " 个 Minecraft 依赖库"
				: count + " Minecraft libraries the kernel will own";
	}

	static String wroteProfile(Path profile) {
		return chinese() ? "已写入版本配置 " + profile : "wrote " + profile;
	}

	static String installed(String versionId) {
		return chinese() ? "安装完成。请在启动器中选择版本“" + versionId + "”。"
				: "Installed. In your launcher, pick the version \"" + versionId + "\".";
	}

	/** The last line of an install: where the mods go, and which ones. */
	static String modsFolder(Path mods, String versionId) {
		return chinese()
				? "Fabric 和 NeoForge 的 mod 都放进 " + mods + "（启动器开启版本隔离时用 versions/" + versionId
						+ "/mods）。Forbric 不再加载 MinecraftForge 版的 mod，请改用它们的 NeoForge 或 Fabric 版本。"
				: "Fabric and NeoForge mods go in " + mods + " (a launcher with per-version isolation uses versions/"
						+ versionId + "/mods instead). Forbric no longer loads MinecraftForge mods: use their NeoForge or "
						+ "Fabric builds.";
	}

	static String stagedBundledJars(int count, Path libraries) {
		return chinese() ? "已部署 " + count + " 个 Forbric 与内核依赖文件到 " + libraries
				: "staged " + count + " Forbric and kernel-dependency jar(s) into " + libraries;
	}

	static String usingSuppliedArtifacts(Path artifactDir) {
		return chinese() ? "已构建产物：直接使用 " + artifactDir + " 中的游戏文件，跳过构建"
				: "Built artifacts: using the game files in " + artifactDir + " instead of building them";
	}

	static String usingArtifactFile(Path file) {
		return chinese() ? "  使用 " + file : "  using " + file;
	}

	static String suppliedArtifactsVerified() {
		return chinese() ? "  所有文件内容校验通过" : "  each file holds what its name says";
	}

	static String linkCheckJvm(String line) {
		return chinese() ? "链接检查 JVM：" + line : "link-check JVM: " + line;
	}

	static String buildJvm(String line) {
		return chinese() ? "构建 JVM：" + line : "build JVM: " + line;
	}

	static String suppliedArtifactsDoNotFit(Path artifactDir, String detail) {
		return chinese()
				? "已构建产物：" + artifactDir + " 中的文件彼此不匹配：各自类型正确，但两者的链接检查失败（可能文件已损坏，或来自不同版本的构建）。\n"
						+ leaveBuiltArtifactsEmpty() + "\n" + detail
				: "Built artifacts: the files in " + artifactDir + " do not fit together: each"
						+ " is the right kind of file, but the link check of the two failed (one may be damaged, or"
						+ " they come from different builds).\n" + GameArtifacts.LEAVE_EMPTY + "\n" + detail;
	}

	static String stagedGameArtifacts(int count) {
		return chinese() ? "已部署 " + count + " 个本机构建的游戏产物"
				: "staged " + count + " game artifact(s) built on this machine";
	}

	static String downloadingBaseVersion(String mcVersion) {
		return chinese() ? "缺少基础版本 " + mcVersion + " —— 正在从 Mojang 下载"
				: "base version " + mcVersion + " is missing — downloading it from Mojang";
	}

	// --- ArtifactBuilder & VanillaReference -----------------------------------------------------------------------

	static String buildingArtifactsIntro1() {
		return chinese()
				? "正在构建游戏产物。首次运行需下载数百 MB 文件并耗时数分钟；"
				: "Building the game artifacts. The first run downloads a few hundred megabytes and takes";
	}

	static String buildingArtifactsIntro2(Path buildDir) {
		return chinese()
				? "构建结果会缓存在 " + buildDir + "，之后无需重复构建。"
				: "several minutes; afterwards it is cached in " + buildDir + ".";
	}

	static String pinsLine(String stamp) {
		return chinese() ? "版本锁定：" + stamp : "pins: " + stamp;
	}

	static String sectionChecking() {
		return chinese() ? "== 检查 ==" : "== checking ==";
	}

	static String gameArtifactsReady() {
		return chinese() ? "游戏产物已就绪：" : "game artifacts ready:";
	}

	static String vanillaReferenceUpToDate(String fileName) {
		return chinese() ? "[vanilla-reference] 已是最新：" + fileName
				: "[vanilla-reference] up-to-date: " + fileName;
	}

	static String vanillaReferenceWrote(String fileName, int classes, int differing, String baseName) {
		return chinese()
				? "[vanilla-reference] 已生成 " + fileName + "：共 " + classes + " 个原版类，其中 " + differing
						+ " 个与 " + baseName + " 不同并保留原版字节码"
				: "[vanilla-reference] wrote " + fileName + ": " + classes + " vanilla classes, "
						+ differing + " of them differ from " + baseName + " and carry their vanilla bytes";
	}

	// --- NeoForgeRuntimeBuilder -----------------------------------------------------------------------------------

	static String neoforgeRuntimeUpToDate(String fileName) {
		return chinese() ? "[neoforge-runtime] 已是最新：" + fileName
				: "[neoforge-runtime] up-to-date: " + fileName;
	}

	static String neoforgeRuntimeFetching(int count) {
		return chinese() ? "[neoforge-runtime] 正在获取 " + count + " 个 NeoForge 运行时依赖 …"
				: "[neoforge-runtime] fetching " + count + " NeoForge runtime artifacts …";
	}

	static String neoforgeRuntimeMerging(int libCount, String fileName) {
		return chinese() ? "[neoforge-runtime] 正在合并 universal 与 " + libCount + " 个依赖库 → " + fileName
				: "[neoforge-runtime] merging universal + " + libCount + " libs → " + fileName;
	}

	static String neoforgeRuntimeWrote(String fileName, long sizeMb) {
		return chinese() ? "[neoforge-runtime] 已生成 " + fileName + "（" + sizeMb + " MB）"
				: "[neoforge-runtime] wrote " + fileName + " (" + sizeMb + " MB)";
	}

	// --- NfrtRunner & NeoFormInProcess ----------------------------------------------------------------------------

	static String neoformUpToDate(String fileName) {
		return chinese() ? "[neoform] 已是最新：" + fileName : "[neoform] up-to-date: " + fileName;
	}

	static String neoformBuilding(String resultId) {
		return chinese() ? "[neoform] 正在构建 NeoForge 修补后的 Minecraft（" + resultId + "）…"
				: "[neoform] building NeoForge's patched Minecraft (" + resultId + ") …";
	}

	static String neoformInProcess(String reason) {
		return chinese() ? "[neoform] 当前系统无法启动子 Java 进程（" + reason + "），改为进程内构建"
				: "[neoform] this system cannot start a child Java (" + reason + "); building in-process";
	}

	static String neoformInProcessStep(int step, int total, String name) {
		return chinese() ? "[neoform] 进程内步骤 " + step + "/" + total + "：" + name + " …"
				: "[neoform] in-process step " + step + "/" + total + ": " + name + " …";
	}

	static String neoformInProcessSha1Mismatch(String fileName, String expected, String actual) {
		return chinese()
				? "进程内构建的 " + fileName + " 校验和不匹配（期望 " + expected + "，实际 " + actual
						+ "）；已拒绝使用该产物，避免装入与锁定版本不一致的游戏底座"
				: "in-process build of " + fileName + " produced SHA-1 " + actual + ", expected " + expected
						+ "; refusing to stage a game base that diverges from the pinned NFRT output";
	}

	static String inProcessToolExitNotAudited(String mainClass) {
		return chinese()
				? "拒绝在进程内运行未经审计的外部工具 " + mainClass + "（该工具未声明不会调用 System.exit，请改用支持启动子进程的宿主环境）"
				: "refusing to run unaudited tool " + mainClass
						+ " in-process (not audited to avoid System.exit; run on a host that allows child processes)";
	}

	static String inProcessToolLinkFailed(String mainClass, Path artifactsDir, String detail) {
		String cacheHint = artifactsDir != null ? artifactsDir.toString() : ".forbric-build/nfrt/artifacts";
		return chinese()
				? "进程内加载工具 " + mainClass + " 失败（" + detail + "）；可尝试删除缓存目录 " + cacheHint + " 后重试"
				: "failed to load/link tool " + mainClass + " in-process (" + detail
						+ "); try deleting cached artifacts in " + cacheHint + " and retrying";
	}

	static String inProcessPreflightFailed(String step, String detail) {
		return chinese()
				? "进程内步骤 " + step + " 预检失败（" + detail + "）；已中止调用，避免外部工具直接退出安装器"
				: "in-process pre-flight check failed for " + step + " (" + detail
						+ "); refusing to invoke external tool";
	}

	static String neoformWrote(String fileName, long sizeMb) {
		return chinese() ? "[neoform] 已生成 " + fileName + "（" + sizeMb + " MB）"
				: "[neoform] wrote " + fileName + " (" + sizeMb + " MB)";
	}

	static String neoformSeeded(String name, String sourceName) {
		return chinese() ? "[neoform] 已从 " + sourceName + " 复用 " + name + "，避免重复下载"
				: "[neoform] seeded " + name + " from " + sourceName + " — NFRT would otherwise download it again";
	}

	static String neoformCouldNotSeed(String name, String reason) {
		return chinese() ? "[neoform] 无法复用 " + name + "（" + reason + "），将由构建流程自行获取"
				: "[neoform] could not seed " + name + " (" + reason + ") — NFRT will fetch it";
	}

	static String neoformDownloadingServer(String mcVersion) {
		return chinese() ? "[neoform] 正在下载 " + mcVersion + " 服务端文件 …"
				: "[neoform] downloading the " + mcVersion + " server jar …";
	}

	// --- LinkCheckTool --------------------------------------------------------------------------------------------

	static String linkCheckLabel(boolean base) {
		if (chinese()) {
			return base ? "正在检查游戏底座与 NeoForge 运行时的链接：指向游戏底座的引用"
					: "正在检查游戏底座与 NeoForge 运行时的链接：指向 NeoForge 运行时的引用";
		}
		return "link-checking the game base and the NeoForge runtime: "
				+ (base ? "references into the game base" : "references into the NeoForge runtime");
	}

	static String linkCheckInProcess(String reason) {
		return chinese() ? "[link-check] 当前系统无法启动子 Java 进程（" + reason + "），改为进程内检查"
				: "[link-check] this system cannot start a child Java (" + reason + "); running in-process";
	}

	static String linkCheckNoSummary(int exitCode) {
		return chinese() ? "[link-check] 未输出摘要行（退出码 " + exitCode + "）"
				: "[link-check] produced no summary line (exit " + exitCode + ")";
	}

	/** Formats the checker's summary line for the log while preserving the {@code [link-check]} tag. */
	static String linkCheckSummaryForLog(String rawSummary, int exitCode) {
		if (!chinese()) return rawSummary;
		Matcher m = LINK_CHECK_SUMMARY.matcher(rawSummary);
		if (m.matches()) {
			return "[link-check] 已加载 " + m.group(1) + " 个类（扫描 " + m.group(2) + " 个，检查 " + m.group(3)
					+ " 处引用，未解析超类 " + m.group(4) + " 处，范围外 " + m.group(5) + " 处）；悬空引用：" + m.group(6);
		}
		if (rawSummary.startsWith("[link-check] produced no summary line")) {
			return linkCheckNoSummary(exitCode);
		}
		return rawSummary;
	}

	// --- MojangDownloader, RemoteSource, Http ---------------------------------------------------------------------

	static String downloadingClientJar(String mcVersion, long sizeBytes) {
		if (chinese()) {
			String sizeText = sizeBytes > 0 ? (sizeBytes / (1024 * 1024)) + " MB" : "大小未知";
			return "正在下载 " + mcVersion + ".jar（" + sizeText + "）…";
		}
		return "downloading " + mcVersion + ".jar ("
				+ (sizeBytes > 0 ? (sizeBytes / (1024 * 1024)) + " MB" : "size unknown") + ") …";
	}

	static String remoteDescribe(String tag, boolean pinned, String mirror) {
		StringBuilder sb = new StringBuilder();
		if (chinese()) {
			sb.append(tag != null ? tag : "最新版");
			sb.append(pinned ? "（清单已校验）" : "（清单未锁定）");
			if (mirror != null) sb.append("，经由 ").append(mirror);
		} else {
			sb.append(tag != null ? tag : "latest");
			sb.append(pinned ? " (manifest pinned)" : " (manifest UNPINNED)");
			if (mirror != null) sb.append(" via ").append(mirror);
		}
		return sb.toString();
	}

	static String remoteFetchingManifest(String url) {
		return chinese() ? "正在获取清单  " + url : "fetching manifest  " + url;
	}

	static String remoteUnpinnedWarning() {
		return chinese()
				? "WARNING: 此安装器未内置清单校验和，仅通过 HTTPS 信任发布页内容。正式发布版安装器会锁定该校验和。"
				: "WARNING: this installer carries no manifest digest, so the release is trusted on"
						+ " HTTPS alone. A release-built installer pins it.";
	}

	static String remoteCached(String coordinate) {
		return chinese() ? "已缓存  " + coordinate : "cached  " + coordinate;
	}

	static String remoteFallbackAfterError(String primary, String reason) {
		return chinese() ? "  " + primary + " 下载失败（" + reason + "），改用发布页资源"
				: "  " + primary + " failed (" + reason + "), trying the release asset";
	}

	static String remoteFallbackWrongBytes(String primary) {
		return chinese() ? "  " + primary + " 返回内容不匹配，改用发布页资源"
				: "  " + primary + " returned the wrong bytes, trying the release asset";
	}

	static String httpConnecting(String name) {
		return chinese() ? "  " + name + "  连接中…" : "  " + name + "  connecting...";
	}

	static String httpRetrying(String name, String brief, int nextAttempt, int totalAttempts) {
		return chinese()
				? "  " + name + "  " + brief + " - 正在重试（" + nextAttempt + "/" + totalAttempts + "）"
				: "  " + name + "  " + brief + " - retrying (" + nextAttempt + "/" + totalAttempts + ")";
	}

	// --- supplied artifacts & older Forbric merged base (GameArtifacts) -------------------------------------------

	static String leaveBuiltArtifactsEmpty() {
		return chinese()
				? "请将“已构建产物”留空（命令行中不要传 --artifacts），安装器会自动下载并构建这些文件。"
				: GameArtifacts.LEAVE_EMPTY;
	}

	static String suppliedMissingFiles(String missingList, Path dir) {
		return chinese()
				? "已构建产物：在 " + dir + " 中找不到 " + missingList + "。"
				: "Built artifacts: cannot find " + missingList + " in " + dir + ".";
	}

	static String suppliedWrongFilesHeader(int count) {
		return chinese()
				? "已构建产物：" + (count == 1 ? "这个文件不是" : "这些文件不是") + " Forbric 所需的游戏文件。"
				: "Built artifacts: " + (count == 1 ? "this file is" : "these files are")
						+ " not the game files Forbric needs.";
	}

	static String suppliedDevelopersHint() {
		return chinese()
				? "开发者提示：该目录需要包含 python3 tools/dev.py prepare 生成的文件"
						+ "（neoforge-patched/patched-mc-neoforge-<mc>.jar 与 neoforge-runtime/neoforge-runtime.jar），"
						+ "或者是之前安装留下的 .forbric-build/out。"
				: "Developers: the directory must hold what python3 tools/dev.py prepare stages "
						+ "(neoforge-patched/patched-mc-neoforge-<mc>.jar and neoforge-runtime/neoforge-runtime.jar), or be an "
						+ "earlier install's .forbric-build/out.";
	}

	/** The problem a supplied merged base gets, in place of the base. */
	static String oldMergedBase() {
		return chinese()
				? "它是 Forbric 0.3.x 或更早版本（或仍带 MinecraftForge 的 0.4.0-dev 开发构建）生成的合并游戏底包，仍带有 "
						+ "MinecraftForge 的补丁。本安装器使用 NeoForge 修补过的 Minecraft，并且会自己构建它。"
				: "It is the merged game base Forbric 0.3.x or earlier (or a 0.4.0-dev build that still had MinecraftForge) "
						+ "built; it still carries MinecraftForge's patches. This installer runs on NeoForge's patched "
						+ "Minecraft, which it builds itself.";
	}

	/** A merged base found where the base was looked for, under the name an older Forbric gave it. */
	static String oldMergedBaseInDirectory(String oldBase) {
		return chinese()
				? "这个目录里有 " + oldBase + "，它是 Forbric 0.3.x 或更早版本（或仍带 MinecraftForge 的 0.4.0-dev 开发构建）"
						+ "生成的合并游戏底包，仍带有 MinecraftForge 的补丁；本安装器使用的是 NeoForge 修补过的 Minecraft。"
				: "This directory holds " + oldBase + ", the merged game base Forbric 0.3.x or earlier (or a 0.4.0-dev "
						+ "build that still had MinecraftForge) built; it still carries MinecraftForge's patches, and this "
						+ "installer runs on NeoForge's patched Minecraft.";
	}

	// --- the clean-up of an older install's files (OldInstallCleanup) ---------------------------------------------
	// Every line starts "[cleanup] " in both languages, the way the build steps' lines carry their tag, so a log can be
	// searched for them whatever language wrote it.

	/** One file removed. */
	static String cleanupRemoved(Path file) {
		return chinese() ? "[cleanup] 已删除 " + file + "（旧版 Forbric 留下的文件，已没有任何版本使用）"
				: "[cleanup] removed " + file + " (an older Forbric's file that no installed version uses)";
	}

	/**
	 * The download cache is about to lose what no input of this install names. Said once, before the files, because it
	 * takes more than an older Forbric's downloads: another Minecraft version's go too (the owner's ruling).
	 */
	static String cleanupDownloads(Path dl) {
		return chinese() ? "[cleanup] 清理下载缓存 " + dl + "：本次安装用不到的文件都会删除，其中也包括为其他 Minecraft 版本缓存的下载；"
				+ "以后哪次安装需要，会重新下载"
				: "[cleanup] clearing the download cache " + dl + " of every file this install does not use, cached downloads"
						+ " for another Minecraft version included; an install that needs one again downloads it again";
	}

	/** A file removed from the download cache: no input of this install names it. */
	static String cleanupRemovedDownload(Path file) {
		return chinese() ? "[cleanup] 已删除 " + file + "（缓存的下载文件，本次安装用不到）"
				: "[cleanup] removed " + file + " (a cached download this install does not use)";
	}

	/** A link the clean-up met and left alone: a symbolic link or a junction, or a directory reached through one. */
	static String cleanupLeftLink(Path link) {
		return chinese() ? "[cleanup] 保留 " + link + "：它是链接（符号链接或目录联接），或经由链接到达；清理从不跟随或删除链接"
				: "[cleanup] left " + link + " in place: it is a link (a symbolic link or a junction), or is reached through"
						+ " one, which the clean-up never follows or removes";
	}

	/** A file that could not be deleted (on Windows, typically one a running game holds open). */
	static String cleanupFailed(Path file, String reason) {
		return chinese() ? "[cleanup] 无法删除 " + file + "（" + reason + "），已保留；安装照常完成"
				: "[cleanup] could not remove " + file + " (" + reason + "); it is left in place and the install carries on";
	}

	/** A version profile that could not be read, so the old libraries are all kept. */
	static String cleanupProfileUnreadable(Path json, String reason) {
		return chinese() ? "[cleanup] 无法读取 " + json + "（" + reason + "），不知道它用到哪些库，所以 libraries/net/forbric 下的旧文件全部保留"
				: "[cleanup] could not read " + json + " (" + reason + "), so what it uses is unknown and every old file in"
						+ " libraries/net/forbric is kept";
	}

	/** A JSON file beside a profile that does not parse: the game's or a mod's, not a profile, so it decides nothing. */
	static String cleanupSkippedJson(Path json, String reason) {
		return chinese() ? "[cleanup] 跳过 " + json + "（" + reason + "）：它不是版本配置文件（只有 versions/<id>/<id>.json 是），不影响保留哪些库"
				: "[cleanup] skipped " + json + " (" + reason + "): it is not a version profile (only versions/<id>/<id>.json"
						+ " is), so it does not decide which libraries are kept";
	}

	/** Something unexpected stopped the clean-up part-way: what it had not reached is left, and the install stands. */
	static String cleanupStopped(String reason) {
		return chinese() ? "[cleanup] 清理中途停止（" + reason + "）：还没处理到的旧文件全部保留；安装照常完成"
				: "[cleanup] the clean-up stopped part-way (" + reason + "): every old file it had not reached yet is left in"
						+ " place, and the install carries on";
	}

	/** The switch is off. */
	static String cleanupOff() {
		return chinese() ? "[cleanup] 已关闭（-D" + OldInstallCleanup.SWITCH + "=off）：旧版 Forbric 的文件全部保留"
				: "[cleanup] off (-D" + OldInstallCleanup.SWITCH + "=off): an older Forbric's files are left in place";
	}

	/**
	 * The last clean-up line: how much went, and how much could not. Not every file counted is an older Forbric's: the
	 * download cache also loses another Minecraft version's cached downloads (owner ruling 6 of Stage 4 C6), which this
	 * install does not use.
	 */
	static String cleanupSummary(int removed, long bytes, int failed) {
		String megabytes = String.format(Locale.ROOT, "%.1f", bytes / (1024.0 * 1024.0));
		if (chinese()) {
			return "[cleanup] 已删除 " + removed + " 个旧版 Forbric 留下或本次安装用不到的文件（" + megabytes + " MB）"
					+ (failed > 0 ? "；" + failed + " 个无法删除，已保留" : "");
		}
		return "[cleanup] removed " + removed + " file(s) an older Forbric left behind or this install does not use ("
				+ megabytes + " MB)"
				+ (failed > 0 ? "; " + failed + " could not be removed and were left in place" : "");
	}
}
