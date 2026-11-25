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
import java.util.Set;

import org.objectweb.asm.Type;

import net.forbric.kernel.discovery.ModFileScanner;
import net.neoforged.fml.loading.modscan.ModAnnotation;
import net.neoforged.neoforgespi.language.IModFileInfo;
import net.neoforged.neoforgespi.language.ModFileScanData;

/**
 * Turns the kernel's own annotation scan into NeoForge's {@code ModFileScanData} — the index FML hands to mods,
 * and the only way several of them find their own extensions.
 *
 * <p>The scanning itself is pure bytecode work and stays on the boot side in {@code ModFileScanner}. Only this
 * last step needs game types, and doing it from up there took three {@code Class.forName} calls, two constructor
 * lookups written out by exact parameter list, and two {@code getMethod} calls — six independent strings holding
 * up an index whose ONLY failure mode is silence. Nothing throws when an index comes out wrong or empty; the mods
 * reading it simply find nothing. JEI is the loud exception, and only by accident: its {@code ForgePluginFinder}
 * turns an empty result into {@code IllegalArgumentException: plugins must not be empty} out of its own
 * {@code @Mod} constructor. Jade, Sophisticated Core and Sodium's third-party config hooks fail silently, which
 * is worse.
 *
 * <p>So these two constructors being checked by javac is the whole point of this file. If a future NeoForge
 * reorders {@code AnnotationData}'s five components, this stops compiling. Before, it kept working and every mod
 *'s plugin list went quietly empty.
 */
public final class KernelScanData {
	private KernelScanData() {
	}

	/**
	 * Builds the index from the boot side's scan.
	 *
	 * <p>The parameter types cross the boot/game seam safely for a reason worth stating: {@code ModFileScanner}'s
	 * records live in {@code net.forbric.kernel.discovery} and {@link Type} in {@code org.objectweb.asm}, and
	 * {@code DelegationPolicy} pins BOTH to the parent. So each is exactly one class in the JVM and the two sides
	 * are naming the same thing. A type that were game-side, or loadable from either side, could not be written
	 * into this signature at all.
	 */
	public static Object build(List<ModFileScanner.Found> found, List<ModFileScanner.ClassEntry> classes) {
		ModFileScanData scanData = new ModFileScanData();

		Set<ModFileScanData.AnnotationData> annotations = scanData.getAnnotations();
		for (ModFileScanner.Found f : found) {
			annotations.add(new ModFileScanData.AnnotationData(
					Type.getType(f.annotationDesc()),
					f.target(),
					Type.getObjectType(f.ownerInternalName()),
					f.memberName(),
					// NeoForge's own scanner stores an enum member as ModAnnotation.EnumHolder, not as a String.
					// A mod reading one gets a ClassCastException out of its own code, which is a stack naming the
					// mod; the two ecosystems disagree on the wrapper, so each builder makes its own.
					ModFileScanner.wrapEnums(f.values(), (desc, value) -> new ModAnnotation.EnumHolder(desc, value))));
		}

		Set<ModFileScanData.ClassData> classSet = scanData.getClasses();
		for (ModFileScanner.ClassEntry c : classes) {
			classSet.add(new ModFileScanData.ClassData(c.name(), c.parent(), c.interfaces()));
		}

		return scanData;
	}

	/**
	 * {@code data}, listing {@code owner} as the file info it belongs to if it lists none yet.
	 *
	 * <p>FML's {@code Scanner.scan} adds the file's {@code ModFileInfo} to every index it builds before it visits a
	 * single class, the real index and the empty one alike, and it is the only caller of {@code addModFileInfo} in
	 * the whole carrier ({@code javap} on {@code neoforge-runtime.jar}). Its readers are mods: one mapping an
	 * annotation back to the mod that carries it reads {@code getIModInfoData()} and then {@code getMods()}, and on
	 * the empty list {@link #build} used to leave it took {@code getFirst()} out of its own {@code @Mod} constructor.
	 *
	 * <p>{@link #build} cannot do it: an index is built once per jar and shared by both lists that hold a file for it
	 * ({@code ModFileScanner.scanShared}), by whichever asks first, and that reader's file info is not known there. So
	 * each hand-out names its own owner, and the first one stays, as a native jar's one {@code ModFile} has one: the
	 * seeded {@code LoadingModList}'s file does the same through the carrier's own methods, and both lock the index
	 * itself, so two readers racing on one jar list one owner. Either owner's {@code getMods()} is the jar's
	 * {@code [[mods]]} in file order.
	 */
	public static ModFileScanData ownedBy(ModFileScanData data, IModFileInfo owner) {
		if (owner == null) return data;
		synchronized (data) {
			if (data.getIModInfoData().isEmpty()) data.addModFileInfo(owner);
		}
		return data;
	}
}
