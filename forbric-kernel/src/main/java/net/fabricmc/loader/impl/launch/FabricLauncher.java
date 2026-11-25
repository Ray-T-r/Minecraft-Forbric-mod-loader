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

import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Path;
import java.util.Collection;
import java.util.List;
import java.util.jar.Manifest;

import net.fabricmc.api.EnvType;

/**
 * Fabric Loader's INTERNAL launcher, as mods link against it: what {@code FabricLauncherBase.getLauncher()} returns.
 *
 * <p>The kernel implements no {@code net.fabricmc.loader.impl} machinery — the Fabric ecosystem is served natively,
 * and this package is Fabric's private plumbing. But a mod that unpacks its real payload at {@code preLaunch} has no
 * public API for putting that payload on the classpath, so it reaches in here anyway: CustomSkinLoader adds
 * {@code CustomSkinLoader-Common.jar} with {@code addToClassPath}, and OneConfig, having added the Mod Menu API
 * stand-in it unpacked, loads its own compatibility class into the game's loader with {@code loadIntoTarget}.
 *
 * <p>The interface is Fabric Loader 0.19's, member for member, because a mod compiled against Fabric Loader links
 * against all of it: the surface used to be only the four methods someone had seen called, and the fifth a mod called
 * ({@code loadIntoTarget}) was a {@code NoSuchMethodError} that OneConfig swallowed, losing every other mod's config
 * screen in its own. The one member left out is {@code getMappingConfiguration()}: it returns a type the kernel does not
 * carry, and no mod calls it, so it still fails by name at the call ({@code FabricLoaderApiSurfaceTest} holds the
 * difference to exactly that). Implemented by {@code KernelFabricLauncher}.
 */
public interface FabricLauncher {
	/**
	 * Adds a jar to the running mod classpath.
	 *
	 * @param path         the jar
	 * @param allowedPrefixes packages the caller wants restricted to this jar; the kernel's single sovereign loader
	 *                        has no per-jar package filter, so these are accepted and ignored
	 */
	void addToClassPath(Path path, String... allowedPrefixes);

	/** Restricts which packages {@code path} may serve; accepted and ignored, as {@code allowedPrefixes} above. */
	void setAllowedPrefixes(Path path, String... prefixes);

	/** Which parent-classpath entries game classes may come from; the kernel's delegation table decides that. */
	void setValidParentClassPath(Collection<Path> paths);

	/** Client or dedicated server. */
	EnvType getEnvironmentType();

	/** Whether the game's class loader has already defined {@code name} (binary name). */
	boolean isClassLoaded(String name);

	/**
	 * Loads {@code name} through the game's class loader, so a mod class is defined there — through the whole class
	 * pipeline — and not by whichever loader the caller happens to be in. Not initialised.
	 */
	Class<?> loadIntoTarget(String name) throws ClassNotFoundException;

	/** A resource of the running classpath. */
	InputStream getResourceAsStream(String name);

	/** The loader this instance defines mod and game classes with. */
	ClassLoader getTargetClassLoader();

	/**
	 * The bytes of class {@code name}: as they are in their jar, or with {@code runTransformers} as they are before
	 * Mixin weaves them — what Mixin's own bytecode provider is handed. Null when no jar has the class.
	 */
	byte[] getClassByteArray(String name, boolean runTransformers) throws IOException;

	/** The manifest of the jar or directory at {@code originPath}, or null when it has none. */
	Manifest getManifest(Path originPath);

	/** Whether this is a development launch. Always false: the kernel ships only production launches. */
	boolean isDevelopment();

	/** The game's main class. */
	String getEntrypoint();

	/** The jars and directories classes are loaded from. */
	List<Path> getClassPath();
}
