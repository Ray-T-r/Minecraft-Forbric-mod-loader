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

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.function.Predicate;

import net.forbric.api.ModCatalog;
import net.forbric.kernel.discovery.EarlyServiceJars;
import net.forbric.kernel.transform.NeoGuestClassProcessors;
import net.forbric.kernel.util.ForbricLog;

/**
 * Which NeoForge startup services a mod's jar lists that genuine FML would run and Forbric does not.
 *
 * <p>FML 11 runs more than mods. Before discovery it loads every early service a jar of {@code mods/} lists — the file
 * locators and readers that add or reinterpret mod files ({@code IModFileCandidateLocator}, {@code IModFileReader},
 * {@code IDependencyLocator}) — and before any game class loads it collects the class processors mods provide
 * ({@code ClassProcessor}, {@code ClassProcessorProvider}) into the transformer that rewrites every class. The kernel
 * replaces both FML's discovery and its transformer, and runs none of these: a mod relying on one got no error and no
 * effect, and nothing said so (SuperAccessTransformer was reported in exactly those words). A GraphicsBootstrapper does
 * run ({@link NeoGraphicsBootstrappers}); a language loader is named where its manifest is read
 * ({@code LanguageProviders}); an early window provider runs only when FML's own config names it, which it does not by
 * default — none of those is listed here.
 *
 * <p>So each NeoForge jar of {@code mods/} that lists one of {@link #UNRUN} gets one WARN naming the services, and its
 * mods are marked {@link ModCatalog.Status#DEGRADED} on the Mods screen and in the reports: part of the mod — the part
 * that runs before mods load — did not run. An early-service jar declares no mod of its own, so the mods it carries are
 * the ones marked. Fabric-owned jars are not looked at: their NeoForge services do not run on Fabric either. The trigger
 * is the service files the jar lists, never which mod it is.
 */
public final class NeoStartupServiceAudit {
	/** The startup services FML 11 runs from a mod's jar that the kernel does not, by binary name. */
	static final List<String> UNRUN = List.of(
			"net.neoforged.neoforgespi.locating.IModFileCandidateLocator",
			"net.neoforged.neoforgespi.locating.IModFileReader",
			"net.neoforged.neoforgespi.locating.IDependencyLocator",
			"net.neoforged.neoforgespi.transformation.ClassProcessor",
			"net.neoforged.neoforgespi.transformation.ClassProcessorProvider");

	/** One jar and the services of {@link #UNRUN} it lists. */
	record Finding(Path jar, List<String> services) {
	}

	private NeoStartupServiceAudit() {
	}

	/**
	 * Reports the jars among {@code topLevelJars} that {@code neoForge} owns and that list a service of {@link #UNRUN}:
	 * a WARN each, and DEGRADED on their mods. Run after the catalogue is published, so the marks land on its rows.
	 *
	 * @return what was found, in jar order
	 */
	public static List<Finding> report(List<Path> topLevelJars, Predicate<Path> neoForge) {
		List<Finding> found = new ArrayList<>();
		for (Path jar : topLevelJars) {
			if (jar == null || !neoForge.test(jar)) continue;
			List<String> services = EarlyServiceJars.listed(jar, UNRUN).stream()
					.filter(spi -> !NeoEarlyLocators.executed(jar, spi)
							&& !NeoEarlyLocators.failed(jar, spi)
							&& !NeoGuestClassProcessors.executed(jar, spi)
							&& !NeoGuestClassProcessors.failed(jar, spi))
					.toList();
			if (services.isEmpty()) continue;
			found.add(new Finding(jar, services));
			List<String> names = EarlyServiceJars.simpleNames(services);
			ForbricLog.warn("[Forbric/StartupServices] %s lists NeoForge startup service(s) %s that Forbric does not run — "
					+ "on NeoForge they run before any mod loads (adding mod files, rewriting classes); here nothing of "
					+ "theirs happens, so whatever its mods expect of them is missing", jar.getFileName(), names);
			for (String rowJar : KernelModCatalog.rowJarsOf(jar)) {
				ModCatalog.markByJar(rowJar, ModCatalog.Status.DEGRADED, "its NeoForge startup service(s) "
						+ String.join(", ", names) + " did not run — Forbric does not run NeoForge's file locators or "
						+ "class processors");
			}
		}
		return List.copyOf(found);
	}
}
