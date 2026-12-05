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

package net.forbric.kernel.access;

import java.util.List;
import java.util.Set;
import java.util.function.BiConsumer;

import org.objectweb.asm.ClassReader;
import org.objectweb.asm.ClassVisitor;
import org.objectweb.asm.ClassWriter;
import org.objectweb.asm.Opcodes;

import net.fabricmc.classtweaker.api.ClassTweaker;
import net.fabricmc.classtweaker.api.ClassTweakerReader;

import net.forbric.api.CompatibilityFinding;
import net.forbric.api.CompatibilityFindings;
import net.forbric.kernel.fabric.KernelMappingResolver;
import net.forbric.kernel.transform.ClassTransformer;
import net.forbric.kernel.transform.TransformContext;
import net.forbric.kernel.util.Caught;
import net.forbric.kernel.util.ForbricLog;

/**
 * Applies the Fabric ecosystem's access wideners — today's {@code .classtweaker} files (and the legacy
 * {@code .accesswidener} format the same reader accepts).
 *
 * <p>This is not optional decoration: fabric-api's mixins reach private game members through it. Without it,
 * {@code fabric-registry-sync-v0}'s redirect of the private {@code BuiltInRegistries.createContents()} throws
 * {@code IllegalAccessError} the moment {@code Bootstrap} runs. 33 of fabric-api's 43 modules ship one.
 *
 * <p>Beyond widening, a class tweaker can inject interfaces ({@code transitive-inject-interface}, e.g. adding
 * {@code FabricRegistry} to {@code net.minecraft.core.Registry}) and extend enums — the library's class visitor
 * does all three. Enum extension synthesizes classes, which are handed to {@code generatedSink} for the
 * transforming loader to define on demand.
 *
 * <p>Runs in the {@code ACCESS} phase, i.e. before Mixin: the weaver must see the widened members.
 */
public final class ClassTweakerTransformer implements ClassTransformer {
	private final ClassTweaker tweaker;
	private final Set<String> targets;
	private final BiConsumer<String, byte[]> generatedSink;

	/**
	 * One access-widener file, the jar it came from and the mod that declared it ({@code null} when no mod did, as in
	 * a test); the mod id is whom a file the game cannot use is held against.
	 */
	public record File(String source, String modId, byte[] bytes) {
		public File(String source, byte[] bytes) {
			this(source, null, bytes);
		}
	}

	/** The finding a class tweaker written for another namespace leaves on its mod. */
	static final String FOREIGN_NAMESPACE_FINDING = "access-widener:namespace";

	/** "owner name desc" → the jar whose file named it, for the census. */
	private final java.util.Map<String, String> sources;
	// Transformation can be requested repeatedly (Mixin preview and actual definition). A diagnostic row may
	// already have been resolved by another pass; it must never determine whether bytes get their access flags.
	private final java.util.Set<String> missedMembers = java.util.concurrent.ConcurrentHashMap.newKeySet();

	private ClassTweakerTransformer(ClassTweaker tweaker, BiConsumer<String, byte[]> generatedSink, java.util.Map<String, String> sources) {
		this.tweaker = tweaker;
		this.targets = tweaker.getTargets();
		this.generatedSink = generatedSink;
		this.sources = sources;
	}

	public static ClassTweakerTransformer create(List<byte[]> files, BiConsumer<String, byte[]> generatedSink) {
		List<File> sourced = new java.util.ArrayList<>();
		for (byte[] file : files) sourced.add(new File(null, file));
		return createFrom(sourced, generatedSink);
	}

	/**
	 * Merges every mod's class tweaker into one, or returns {@code null} when none were declared — read, like native
	 * Fabric reads them, against the namespace the game runs in ({@link KernelMappingResolver#RUNTIME_NAMESPACE}).
	 *
	 * @param files        raw {@code .classtweaker}/{@code .accesswidener} contents, in mod order
	 * @param generatedSink receives classes synthesized by enum extension ({@code internalName}, bytes)
	 */
	public static ClassTweakerTransformer createFrom(List<File> files, BiConsumer<String, byte[]> generatedSink) {
		return createFrom(files, generatedSink, KernelMappingResolver.RUNTIME_NAMESPACE);
	}

	/**
	 * As {@link #createFrom(List, BiConsumer)}, against {@code namespace}: a file whose header names another namespace
	 * is left out on its own, and every other file is merged whatever its place in the list.
	 *
	 * <p>The namespace is the game's, never the first file's. Taking the first file's header as the merge's namespace
	 * let one mod whose id sorts early and whose widener was written for {@code intermediary} (a 1.21.x build) turn
	 * off every {@code official} widener behind it, fabric-api's included, and the game then died in Bootstrap on an
	 * access error that named fabric-api. Native Fabric reads each file against its runtime namespace and refuses the
	 * one that disagrees, so the file that cannot apply is the one held against its own mod.
	 */
	public static ClassTweakerTransformer createFrom(List<File> files, BiConsumer<String, byte[]> generatedSink,
			String namespace) {
		if (files.isEmpty()) return null;

		ClassTweaker tweaker = ClassTweaker.newInstance();
		ClassTweakerReader reader = ClassTweakerReader.create(tweaker);
		java.util.Map<String, String> sources = new java.util.HashMap<>();
		int applied = 0;

		for (File sourced : files) {
			byte[] file = sourced.bytes();
			try {
				String fileNamespace = ClassTweakerReader.readHeader(file).getNamespace();

				if (!namespace.equals(fileNamespace)) {
					// Its names are not this game's: applied, it would widen nothing, or the wrong member where a name
					// happens to exist in both namings.
					declineForeignNamespace(sourced, fileNamespace, namespace);
					continue;
				}

				reader.read(file, namespace);
				applied++;
				if (sourced.source() != null) rememberSources(file, sourced.source(), sources);
			} catch (Throwable t) {
				Caught.warn(t, "[Forbric/Access] could not read a class tweaker (from %s)", sourced.source());
			}
		}

		if (applied == 0) return null;

		ForbricLog.info("[Forbric/Access] merged %d class tweaker(s) in namespace '%s' over %d target class(es)",
				applied, namespace, tweaker.getTargets().size());
		return new ClassTweakerTransformer(tweaker, generatedSink, sources);
	}

	/**
	 * Names the file the game cannot use and marks its mod. Where native Fabric stops the launch on this file, the
	 * rest of the pack runs here, so the loss is the mod's own: confirmed (none of the file applies) and not one the
	 * player is asked to quit over, like an injector the kernel had to drop.
	 */
	private static void declineForeignNamespace(File sourced, String fileNamespace, String namespace) {
		String owner = sourced.modId() != null ? sourced.modId() : "an unnamed mod";
		ForbricLog.warn("[Forbric/Access] left out the class tweaker of %s (%s): it is written for namespace '%s' and "
				+ "this game runs in '%s'; native Fabric refuses to start on such a file", owner, sourced.source(),
				fileNamespace, namespace);
		if (sourced.modId() == null) return;
		CompatibilityFindings.record(new CompatibilityFinding(FOREIGN_NAMESPACE_FINDING, sourced.modId(),
				"Access widener", "ClassTweakerTransformer", CompatibilityFinding.Confidence.CONFIRMED, false,
				"Its access widener is written for the '" + fileNamespace + "' namespace and this game runs in '"
						+ namespace + "', so none of it is applied",
				List.of("jar=" + sourced.source(), "namespace=" + fileNamespace, "runtime=" + namespace)));
	}

	/** Reads {@code file} on its own to learn which members it names, so an unmatched one can be attributed. */
	private static void rememberSources(byte[] file, String source, java.util.Map<String, String> sources) {
		try {
			ClassTweaker own = ClassTweaker.newInstance();
			ClassTweakerReader.create(own).read(file);
			for (var e : own.getAllAccessWideners().entrySet()) {
				for (net.fabricmc.classtweaker.utils.EntryTriple t : e.getValue().getAllFieldAccesses().keySet()) {
					sources.putIfAbsent(key(t.getOwner(), t.getName(), t.getDesc()), source);
				}
				for (net.fabricmc.classtweaker.utils.EntryTriple t : e.getValue().getAllMethodAccesses().keySet()) {
					sources.putIfAbsent(key(t.getOwner(), t.getName(), t.getDesc()), source);
				}
			}
		} catch (Throwable t) {
			Caught.warn(t, "[Forbric/Access] could not attribute the entries of a class tweaker from %s; its unmatched "
					+ "entries are reported without a source", source);
		}
	}

	private static String key(String owner, String name, String desc) {
		return owner + " " + name + " " + desc;
	}

	@Override
	public net.forbric.kernel.transform.AnchorSet anchors() {
		return net.forbric.kernel.transform.AnchorSet.scanned("every class an access widener names; an entry that meets no "
				+ "member is counted by AccessCensus, not by the anchor ledger");
	}

	/** The classes some tweaker touches. The kernel runs Mojmap, which is the {@code official} namespace here. */
	public Set<String> targets() {
		return targets;
	}

	@Override
	public byte[] transform(String className, byte[] classBytes, TransformContext context) {
		String internalName = className.replace('.', '/');
		if (!targets.contains(internalName)) return classBytes;

		ClassReader reader = new ClassReader(classBytes);
		// No COMPUTE_FRAMES: widening access flags, injecting an interface and adding enum stubs never change the
		// stack map, and COMPUTE_FRAMES would need to load game classes from inside a class definition.
		ClassWriter writer = new ClassWriter(0);
		ClassVisitor visitor = tweaker.createClassVisitor(Opcodes.ASM9, writer, generatedSink);
		reader.accept(new Census(visitor, internalName), 0);
		AccessCensus.transformed();

		return writer.toByteArray();
	}

	@Override
	public String name() {
		return "class-tweaker";
	}

	/** Replay only previously missed members which now exist; never repeat enum/interface injection. */
	public byte[] replayRestored(String className, byte[] bytes) {
		String owner = className.replace('.', '/');
		if (!targets.contains(owner)) return bytes;
		var widener = tweaker.getAccessWidener(owner);
		if (widener == null) return bytes;
		var node = new org.objectweb.asm.tree.ClassNode();
		new ClassReader(bytes).accept(node, ClassReader.SKIP_CODE | ClassReader.SKIP_DEBUG | ClassReader.SKIP_FRAMES);
		java.util.Set<String> fields = new java.util.HashSet<>(), methods = new java.util.HashSet<>();
		for (var field : node.fields) fields.add(field.name + " " + field.desc);
		for (var method : node.methods) methods.add(method.name + " " + method.desc);
		StringBuilder text = new StringBuilder("accessWidener v2 ").append(tweaker.getNamespace()).append('\n');
		java.util.List<String[]> resolved = new java.util.ArrayList<>();
		for (boolean field : new boolean[] {true, false}) {
			var accesses = field ? widener.getAllFieldAccesses() : widener.getAllMethodAccesses();
			for (var entry : accesses.entrySet()) {
				var member = entry.getKey();
				String kind = field ? "field" : "method";
				String directive = kind + " " + owner + " " + member.getName() + " " + member.getDesc();
				String source = sources.get(key(owner, member.getName(), member.getDesc()));
				if (!(field ? fields : methods).contains(member.getName() + " " + member.getDesc())
						|| !missedMembers.contains(directive)) continue;
				var access = entry.getValue();
				if (access.isAccessible()) text.append("accessible ").append(directive).append('\n');
				if (access.isMutable()) text.append("mutable ").append(directive).append('\n');
				if (access.isExtendable()) text.append("extendable ").append(directive).append('\n');
				resolved.add(new String[] {source, directive});
			}
		}
		if (resolved.isEmpty()) return bytes;
		ClassTweaker subset = ClassTweaker.newInstance();
		ClassTweakerReader.create(subset).read(text.toString().getBytes(java.nio.charset.StandardCharsets.UTF_8), tweaker.getNamespace());
		ClassWriter writer = new ClassWriter(0);
		new ClassReader(bytes).accept(subset.createClassVisitor(Opcodes.ASM9, writer, (n, b) -> {
			throw new IllegalStateException("access-only replay attempted to generate a class: " + n);
		}), 0);
		for (String[] row : resolved) AccessCensus.restored("AW", row[0], row[1]);
		byte[] result = writer.toByteArray();
		return java.util.Arrays.equals(result, bytes) ? bytes : result;
	}

	/** Records the members the class has, and on visitEnd names the widener entries that met none of them. */
	private final class Census extends ClassVisitor {
		private final String internalName;
		private final java.util.Set<String> fields = new java.util.HashSet<>();
		private final java.util.Set<String> methods = new java.util.HashSet<>();
		private final java.util.Set<String> names = new java.util.HashSet<>();
		/** field name → the descriptor(s) this class actually declares it with, for judging a miss. */
		private final java.util.Map<String, java.util.List<String>> fieldDescriptors = new java.util.HashMap<>();

		Census(ClassVisitor delegate, String internalName) {
			super(Opcodes.ASM9, delegate);
			this.internalName = internalName;
		}

		@Override
		public org.objectweb.asm.FieldVisitor visitField(int access, String name, String descriptor, String signature, Object value) {
			fields.add(name + " " + descriptor);
			names.add("field " + name);
			fieldDescriptors.computeIfAbsent(name, k -> new java.util.ArrayList<>()).add(descriptor);
			return super.visitField(access, name, descriptor, signature, value);
		}

		@Override
		public org.objectweb.asm.MethodVisitor visitMethod(int access, String name, String descriptor, String signature, String[] exceptions) {
			methods.add(name + " " + descriptor);
			names.add("method " + name);
			return super.visitMethod(access, name, descriptor, signature, exceptions);
		}

		@Override
		public void visitEnd() {
			net.fabricmc.classtweaker.api.AccessWidener widener = tweaker.getAccessWidener(internalName);
			if (widener != null) {
				for (net.fabricmc.classtweaker.utils.EntryTriple t : widener.getAllFieldAccesses().keySet()) {
					if (!fields.contains(t.getName() + " " + t.getDesc())) unmatched("field", t);
				}
				for (net.fabricmc.classtweaker.utils.EntryTriple t : widener.getAllMethodAccesses().keySet()) {
					if (!methods.contains(t.getName() + " " + t.getDesc())) unmatched("method", t);
				}
			}
			super.visitEnd();
		}

		private void unmatched(String what, net.fabricmc.classtweaker.utils.EntryTriple t) {
			missedMembers.add(what + " " + t.getOwner() + " " + t.getName() + " " + t.getDesc());
			boolean namePresent = names.contains(what + " " + t.getName());
			java.util.List<String> present = "field".equals(what)
					? fieldDescriptors.getOrDefault(t.getName(), java.util.List.of())
					: java.util.List.of();
			AccessCensus.unmatched("AW", sources.get(key(t.getOwner(), t.getName(), t.getDesc())),
					what + " " + t.getOwner() + " " + t.getName() + " " + t.getDesc(),
					AccessCensus.retypedByAnEcosystem(present), namePresent,
					present.isEmpty() ? null : String.join(" / ", present));
		}

	}
}
