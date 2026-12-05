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

package net.fabricmc.loader.impl.launch;

import java.util.HashMap;
import java.util.Map;

/**
 * The static hand-off mods use to reach {@link FabricLauncher} — {@code FabricLauncherBase.getLauncher()} — and the
 * base every launcher extends, shaped as Fabric Loader's: abstract, implementing {@link FabricLauncher}, with its
 * static helpers ({@link #getClass}, {@link #getProperties}, {@link #isMixinReady}).
 *
 * <p>Under Fabric the launcher is Knot; here it is the kernel's own ({@code KernelFabricLauncher}), installed by the
 * boot orchestrator before any mod class loads. See {@link FabricLauncher} for why this internal package exists at all.
 *
 * <p>Fabric Loader's protected launcher plumbing — the hand-off of a formatted exception, the uncaught-exception
 * handler, finishing the Mixin bootstrap — is not here: only a launcher subclass calls it while it starts the game, and
 * here that is the kernel's boot.
 */
public abstract class FabricLauncherBase implements FabricLauncher {
	/** The kernel ships only production launches. */
	protected static final boolean IS_DEVELOPMENT = false;

	private static volatile FabricLauncher launcher;
	private static volatile Map<String, Object> properties = new HashMap<>();

	protected FabricLauncherBase() {
	}

	/** Loads and initialises {@code name} with the game's class loader, as Fabric Loader's helper does. */
	public static Class<?> getClass(String name) throws ClassNotFoundException {
		return Class.forName(name, true, getLauncher().getTargetClassLoader());
	}

	@Override
	public final boolean isDevelopment() {
		return IS_DEVELOPMENT;
	}

	/** The launch properties a launcher recorded; the kernel records none. */
	protected static void setProperties(Map<String, Object> map) {
		properties = map;
	}

	/** The launch properties a launcher recorded: empty here, as the kernel's boot keeps its own. */
	public static Map<String, Object> getProperties() {
		return properties;
	}

	/** Installs the kernel's launcher view. Called once by the boot orchestrator. */
	public static void setLauncher(FabricLauncher active) {
		launcher = active;
	}

	/** The active launcher, or {@code null} before the kernel has installed one. */
	public static FabricLauncher getLauncher() {
		return launcher;
	}

	/** Whether Mixin is up: the kernel's Mixin bootstrap has run and its weaver is installed. */
	public static boolean isMixinReady() {
		return net.forbric.kernel.mixin.KernelMixinBootstrap.isInitialized();
	}
}
