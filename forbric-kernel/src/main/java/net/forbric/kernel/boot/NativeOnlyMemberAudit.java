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

import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;

import org.objectweb.asm.ClassReader;
import org.objectweb.asm.Handle;
import org.objectweb.asm.tree.AbstractInsnNode;
import org.objectweb.asm.tree.AnnotationNode;
import org.objectweb.asm.tree.ClassNode;
import org.objectweb.asm.tree.InvokeDynamicInsnNode;
import org.objectweb.asm.tree.LdcInsnNode;
import org.objectweb.asm.tree.MethodInsnNode;
import org.objectweb.asm.tree.MethodNode;

import net.forbric.api.ModCatalog;
import net.forbric.kernel.mixin.NativeAbsentTargets;
import net.forbric.kernel.transform.VanillaMemberTwinInjector;
import net.forbric.kernel.util.Caught;
import net.forbric.kernel.util.ForbricLog;

/**
 * Names every installed Fabric jar, and its mod, that calls a vanilla method NeoForge's game does not declare and no
 * vanilla twin gives back — at boot, statically, so the finding is in {@code load-report.txt} before the call fails to
 * link whenever it first runs (a {@code new CreativeModeTab(…)} with vanilla's six arguments in an item-group library,
 * say: NeoForge declares only a thirteen-argument constructor and a builder's).
 *
 * <p>A Fabric mod is compiled against vanilla, so a method vanilla declares is one it may call; the native-only census
 * ({@link NativeAbsentTargets#vanillaOnly}) lists the ones the base's class lacks, and the vanilla twins
 * ({@link VanillaMemberTwinInjector#twinsMethod}) give some of them back. What is left is read from each class's constant
 * pool — a method reference names exactly the owner, name and descriptor the call links against — and confirmed against
 * the base this launch runs, so a table derived from another base never names a call that links here. A call made only
 * from code Fabric's {@code @Environment} strips on this side (a client-only class on a dedicated server) never runs,
 * and is not named. Only Fabric jars: a NeoForge mod is compiled against NeoForge's game, which lacks the same methods
 * for it too.
 *
 * <p>Never throws, never refuses a jar; {@code -Dforbric.nativeOnlyMemberAudit=off}. Scanned while the jar names are in
 * hand, reported after the catalog is published so the rows reach load-report.txt.
 */
public final class NativeOnlyMemberAudit {
	static final String SWITCH = "forbric.nativeOnlyMemberAudit";
	private static final String ENVIRONMENT = "Lnet/fabricmc/api/Environment;";

	/** jar file name → the vanilla methods it calls that this game lacks, {@code owner#name descriptor}. */
	private static final Map<String, Set<String>> HITS = new LinkedHashMap<>();
	/** member → how the base declares its name now (descriptors), for the report. */
	private static final Map<String, List<String>> PRESENT_AS = new HashMap<>();
	private static int scannedJars;

	private NativeOnlyMemberAudit() {
	}

	static boolean enabled() {
		return !"off".equalsIgnoreCase(System.getProperty(SWITCH, "on"));
	}

	/**
	 * Every class of every jar in {@code fabricJars}, confirmed against {@code base} (NeoForge's patched game; null trusts
	 * the census alone), on {@code side} ({@code CLIENT} or {@code SERVER}, Fabric's {@code EnvType} name; null for code of
	 * either side). A jar that cannot be read is skipped, never refused.
	 */
	public static void scan(List<Path> fabricJars, Path base, String side) {
		if (!enabled()) return;
		try (BaseClasses classes = new BaseClasses(base)) {
			for (Path jar : fabricJars) {
				String name = jar.getFileName().toString();
				synchronized (HITS) {
					scannedJars++;
				}
				try (ZipFile zip = new ZipFile(jar.toFile())) {
					for (ZipEntry entry : zip.stream().toList()) {
						if (!entry.getName().endsWith(".class")) continue;
						try (InputStream in = zip.getInputStream(entry)) {
							note(name, in.readAllBytes(), classes, side);
						}
					}
				} catch (IOException unreadable) {
					Caught.warn(unreadable, "[Forbric/NativeOnly] could not read %s; it is not audited", name);
				}
			}
		}
	}

	/**
	 * Records {@code jarName} for every call {@code classBytes} makes of a vanilla method this game lacks, from code that
	 * is there on {@code side} (null: either side).
	 */
	static void note(String jarName, byte[] classBytes, BaseClasses base, String side) {
		if (jarName == null || classBytes == null) return;
		Map<String, List<String>> lost = new LinkedHashMap<>();
		try {
			for (String member : methodReferences(classBytes)) {
				int hash = member.indexOf('#'), paren = member.indexOf('(', hash);
				String owner = member.substring(0, hash), name = member.substring(hash + 1, paren), desc = member.substring(paren);
				if (!NativeAbsentTargets.vanillaOnly(owner, name, desc) || VanillaMemberTwinInjector.twinsMethod(owner, name, desc)) continue;
				List<String> present = base.sameNamed(owner, name, desc);
				if (present != null) lost.put(member, present);   // null: this launch's base declares it, the call links
			}
			if (!lost.isEmpty() && side != null) lost.keySet().retainAll(calledOn(classBytes, side));
		} catch (RuntimeException unreadable) {
			Caught.warn(unreadable, "[Forbric/NativeOnly] could not parse a class in %s; it is not audited", jarName);
			return;
		}
		if (lost.isEmpty()) return;
		synchronized (HITS) {
			HITS.computeIfAbsent(jarName, j -> new LinkedHashSet<>()).addAll(lost.keySet());
			PRESENT_AS.putAll(lost);
		}
	}

	/**
	 * The methods a class's code calls or takes a handle to on {@code side}, as {@code owner#name descriptor}: none when
	 * the class is {@code @Environment} of the other side, and nothing from a method that is.
	 */
	static Set<String> calledOn(byte[] classBytes, String side) {
		ClassNode node = new ClassNode();
		new ClassReader(classBytes).accept(node, ClassReader.SKIP_DEBUG | ClassReader.SKIP_FRAMES);
		Set<String> out = new LinkedHashSet<>();
		if (otherSide(node.invisibleAnnotations, side) || otherSide(node.visibleAnnotations, side)) return out;
		for (MethodNode method : node.methods) {
			if (method.instructions == null || otherSide(method.invisibleAnnotations, side) || otherSide(method.visibleAnnotations, side)) {
				continue;
			}
			for (AbstractInsnNode insn = method.instructions.getFirst(); insn != null; insn = insn.getNext()) {
				if (insn instanceof MethodInsnNode call) out.add(call.owner + "#" + call.name + call.desc);
				else if (insn instanceof LdcInsnNode ldc && ldc.cst instanceof Handle handle) out.add(key(handle));
				else if (insn instanceof InvokeDynamicInsnNode indy) {
					out.add(key(indy.bsm));
					for (Object argument : indy.bsmArgs) if (argument instanceof Handle handle) out.add(key(handle));
				}
			}
		}
		return out;
	}

	private static String key(Handle handle) {
		return handle.getOwner() + "#" + handle.getName() + handle.getDesc();
	}

	/** Whether {@code annotations} hold Fabric's {@code @Environment} naming a side other than {@code side}. */
	private static boolean otherSide(List<AnnotationNode> annotations, String side) {
		if (annotations == null) return false;
		for (AnnotationNode annotation : annotations) {
			if (!ENVIRONMENT.equals(annotation.desc) || annotation.values == null) continue;
			for (int i = 0; i + 1 < annotation.values.size(); i += 2) {
				if ("value".equals(annotation.values.get(i)) && annotation.values.get(i + 1) instanceof String[] value
						&& value.length == 2 && !side.equals(value[1])) {
					return true;
				}
			}
		}
		return false;
	}

	/** Every {@code CONSTANT_Methodref} and {@code CONSTANT_InterfaceMethodref} of a class, as {@code owner#name descriptor}. */
	static Set<String> methodReferences(byte[] classBytes) {
		Set<String> out = new LinkedHashSet<>();
		ClassReader reader = new ClassReader(classBytes);
		char[] buf = new char[reader.getMaxStringLength()];
		for (int i = 1; i < reader.getItemCount(); i++) {
			int offset = reader.getItem(i);
			if (offset == 0) continue;
			int tag = reader.readByte(offset - 1);
			if (tag != 10 && tag != 11) continue;   // CONSTANT_Methodref, CONSTANT_InterfaceMethodref
			String owner = reader.readClass(offset, buf);
			int nameAndType = reader.getItem(reader.readUnsignedShort(offset + 2));
			if (owner == null || nameAndType == 0) continue;
			out.add(owner + "#" + reader.readUTF8(nameAndType, buf) + reader.readUTF8(nameAndType + 2, buf));
		}
		return out;
	}

	/** One count line always; one WARN per call a jar makes; DEGRADED on every catalog entry from that jar. */
	public static void report() {
		if (!enabled()) return;
		Map<String, Set<String>> hits;
		Map<String, List<String>> presentAs;
		int scanned;
		synchronized (HITS) {
			hits = new LinkedHashMap<>();
			for (var e : HITS.entrySet()) hits.put(e.getKey(), Set.copyOf(e.getValue()));
			presentAs = Map.copyOf(PRESENT_AS);
			scanned = scannedJars;
		}
		ForbricLog.info("[Forbric/NativeOnly] scanned %d Fabric jar(s): %d call a vanilla method NeoForge's game does not "
				+ "declare and no twin gives back", scanned, hits.size());
		for (var e : hits.entrySet()) {
			List<String> members = new ArrayList<>(e.getValue());
			members.sort(null);
			for (String member : members) {
				List<String> now = presentAs.getOrDefault(member, List.of());
				int hash = member.indexOf('#');
				ForbricLog.warn("[Forbric/NativeOnly] %s calls vanilla's %s.%s, which NeoForge's game %s — the call cannot "
						+ "link when it runs; the mod is marked on the Mods screen", e.getKey(),
						member.substring(0, hash).replace('/', '.'), member.substring(hash + 1), now.isEmpty()
								? "does not declare" : "declares only as " + String.join(", ", now));
			}
			String first = members.getFirst();
			List<String> now = presentAs.getOrDefault(first, List.of());
			int hash = first.indexOf('#'), paren = first.indexOf('(', hash);
			String owner = simple(first.substring(0, hash)), name = first.substring(hash + 1, paren);
			List<String> instead = new ArrayList<>();
			for (String desc : now) instead.add(owner + "." + name + parameters(desc));
			ModCatalog.markByJar(e.getKey(), ModCatalog.Status.DEGRADED, "calls vanilla's " + owner + "." + name
					+ parameters(first.substring(paren)) + ", which NeoForge's game " + (instead.isEmpty() ? "does not have"
							: "has only as " + String.join(" or ", instead))
					+ (members.size() > 1 ? " (and " + (members.size() - 1) + " more such call(s))" : "")
					+ " — a NoSuchMethodError when that call runs");
		}
	}

	/** A class's name without its package: {@code CreativeModeTab$Row}. */
	private static String simple(String internalName) {
		return internalName.substring(internalName.lastIndexOf('/') + 1);
	}

	/** A method descriptor's parameters as a reader writes them: {@code (CreativeModeTab$Row, int, Supplier)}. */
	static String parameters(String desc) {
		List<String> out = new ArrayList<>();
		for (org.objectweb.asm.Type type : org.objectweb.asm.Type.getArgumentTypes(desc)) {
			String name = type.getClassName();
			out.add(name.substring(name.lastIndexOf('.') + 1));
		}
		return "(" + String.join(", ", out) + ")";
	}

	/** Package-private, for the test. */
	static Map<String, Set<String>> hits() {
		synchronized (HITS) {
			Map<String, Set<String>> out = new LinkedHashMap<>();
			for (var e : HITS.entrySet()) out.put(e.getKey(), Set.copyOf(e.getValue()));
			return out;
		}
	}

	/** Test seam. */
	static void reset() {
		synchronized (HITS) {
			HITS.clear();
			PRESENT_AS.clear();
			scannedJars = 0;
		}
	}

	/**
	 * The base's classes, read on demand: whether one lacks a method, and what it declares under that name instead.
	 * Without a base (or one that cannot be read) the census is taken as it is.
	 */
	static final class BaseClasses implements AutoCloseable {
		private final ZipFile zip;
		private final Map<String, ClassNode> read = new HashMap<>();

		BaseClasses(Path base) {
			ZipFile opened = null;
			if (base != null) {
				try {
					opened = new ZipFile(base.toFile());
				} catch (IOException unreadable) {
					Caught.warn(unreadable, "[Forbric/NativeOnly] could not read the game jar %s; calls are judged by the "
							+ "native-only census alone", base.getFileName());
				}
			}
			this.zip = opened;
		}

		/**
		 * Null when the base's {@code owner} declares {@code name desc}; else the descriptors it declares {@code name}
		 * with (empty for none, or when there is no base to ask).
		 */
		synchronized List<String> sameNamed(String owner, String name, String desc) {
			if (zip == null) return List.of();
			ClassNode node = read.computeIfAbsent(owner, this::load);
			if (node == null) return List.of();
			List<String> out = new ArrayList<>();
			for (MethodNode m : node.methods) {
				if (!m.name.equals(name)) continue;
				if (m.desc.equals(desc)) return null;
				out.add(m.desc);
			}
			return out;
		}

		private ClassNode load(String owner) {
			ZipEntry entry = zip.getEntry(owner + ".class");
			if (entry == null) return null;
			try (InputStream in = zip.getInputStream(entry)) {
				ClassNode node = new ClassNode();
				new ClassReader(in.readAllBytes()).accept(node, ClassReader.SKIP_CODE | ClassReader.SKIP_DEBUG | ClassReader.SKIP_FRAMES);
				return node;
			} catch (IOException | RuntimeException unreadable) {
				Caught.warn(unreadable, "[Forbric/NativeOnly] could not read %s from the game jar; calls of it are judged by "
						+ "the native-only census alone", owner);
				return null;
			}
		}

		@Override
		public void close() {
			if (zip == null) return;
			try {
				zip.close();
			} catch (IOException unclosable) {
				Caught.warn(unclosable, "[Forbric/NativeOnly] could not close the game jar after the audit read it");
			}
		}
	}
}
