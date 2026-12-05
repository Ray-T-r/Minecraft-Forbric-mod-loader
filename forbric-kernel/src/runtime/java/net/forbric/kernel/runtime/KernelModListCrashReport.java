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

package net.forbric.kernel.runtime;

import java.util.List;
import java.util.Locale;
import java.util.StringJoiner;

import net.forbric.api.ModCatalog;
import net.forbric.kernel.util.Caught;

/**
 * The "Mod List" section of a crash report, when NeoForge's own answer names no mod.
 *
 * <p>NeoForge registers that section in {@code ModList}'s constructor and builds it from {@code ModList.modFiles}: one line
 * per mod file, alphabetical by the file's first mod's name, {@code file|name|id|version|Manifest: signature}. The kernel
 * leaves {@code modFiles} empty on purpose (it is what NeoForge builds its mod resource packs from, and the kernel serves
 * those itself), so every crash report a Forbric instance wrote said {@code Mod List:} over a blank line, and the one place
 * a player or a mod author looks first to see what was installed said nothing.
 *
 * <p>Called from the end of that supplier ({@code ModListCrashReportInjector}) with what NeoForge built. When NeoForge's own
 * list names something it is kept; otherwise the section lists every mod this instance runs, from {@link ModCatalog}: every
 * ecosystem, nested jars included (NeoForge lists those as files of their own too), in NeoForge's columns and order. Where
 * NeoForge prints a file's signature, which the kernel never checks, each line says which loader runs the mod and what
 * became of it ({@code OK}, {@code DEGRADED}, {@code FAILED}). {@code modFiles} itself is not touched.
 */
public final class KernelModListCrashReport {
	/** NeoForge's own row, {@code ModList.fileToLine}, with the last column changed: file, name, id, version, then ours. */
	static final String LINE = "%-50.50s|%-30.30s|%-30.30s|%-20.20s|%s";

	private KernelModListCrashReport() {
	}

	/**
	 * The section: {@code nativeAnswer} when it lists any mod, or when there is nothing to list; otherwise the catalogue in
	 * the frame NeoForge's own answer has (a new line, then one tab-indented row per mod). Never throws: it runs while a crash
	 * report is being written.
	 */
	public static String render(String nativeAnswer) {
		if (nativeAnswer != null && !nativeAnswer.isBlank()) return nativeAnswer;
		try {
			List<ModCatalog.Entry> mods = ModCatalog.everything();
			if (mods.isEmpty()) return nativeAnswer;
			StringJoiner rows = new StringJoiner("\n\t\t", "\t\t", "");
			for (ModCatalog.Entry mod : mods) {
				rows.add(String.format(Locale.ENGLISH, LINE, mod.jar(), mod.name(), mod.modId(), mod.version(),
						mod.loaderName() + " " + mod.status()));
			}
			return "\n" + rows;
		} catch (Throwable failure) {
			Caught.warn(failure, "[Forbric/CrashReport] could not list this instance's mods in the crash report's Mod List "
					+ "section; it shows NeoForge's own answer, which names none");
			return nativeAnswer;
		}
	}
}
