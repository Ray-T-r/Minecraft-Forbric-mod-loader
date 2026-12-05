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
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.IdentityHashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Predicate;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;

import org.objectweb.asm.ClassReader;
import org.objectweb.asm.ClassVisitor;
import org.objectweb.asm.Handle;
import org.objectweb.asm.Label;
import org.objectweb.asm.MethodVisitor;
import org.objectweb.asm.Opcodes;
import org.objectweb.asm.Type;

import net.forbric.api.CompatibilityFinding;
import net.forbric.api.CompatibilityFindings;
import net.forbric.api.ModCatalog;
import net.forbric.kernel.util.ByteScan;
import net.forbric.kernel.util.Caught;
import net.forbric.kernel.util.ForbricLog;

/**
 * Names the mods compiled against a NeoForge (or a MinecraftForge port layer) this instance does not carry: suspected
 * from what a jar names, confirmed when a call into a missing class is seen failing.
 *
 * <p>A mod built for another loader version links fine at load and dies at the first call into a class that is
 * not there — a {@code NoClassDefFoundError} inside a deferred task, a listener, a render pass — and the report
 * names the class, not the mod. This reads every class's constant pool for the Forge-family classes it names and
 * resolves each against the carrier, the game base and every installed jar (a Fabric port of a Forge library
 * legitimately ships {@code net.minecraftforge.*} classes for its dependants); what resolves nowhere is dangling, and
 * the methods that name it are kept as the evidence.
 *
 * <h2>A name is not a failure</h2>
 *
 * <p>The carrier is genuine NeoForge, so a class missing here is missing on native NeoForge too: the jar runs there as
 * it runs here, and whether anything is lost depends on whether the code naming the class ever runs. Often it does not.
 * CrashAssistant names {@code ExitVMBypass} only in the cases of a switch over game versions this one never takes, and
 * Create: Adapted names its missing classes in datagen. The report used to mark every row of such a jar DEGRADED before
 * any mod had constructed, so the Mods screen and load-report.txt said "partly did not run" about mods that ran whole.
 * So {@link #report} marks nothing: each row of the jar gets a SUSPECTED finding, {@code abi-link:<jar>}, which the load
 * report lists as a note. {@link #observed} confirms it: a linkage error whose missing class the jar names, caught by a
 * failure funnel — every {@link Caught} failure ({@link Caught#onFailure}), a {@code @Mod} constructor, an
 * {@code @EventBusSubscriber}, a setup listener or deferred task, a Fabric entrypoint, the crash report. Then the jar's
 * rows are DEGRADED with the reason this audit always gave, and the finding is CONFIRMED (not required: the mod is still
 * there). A class several jars name goes to the jars whose naming code is among the failure's frames, and to all of them
 * when none is.
 *
 * <h2>MinecraftForge</h2>
 *
 * <p>Forbric carries no MinecraftForge. A {@code net.minecraftforge.*} name is judged only where something here (a port
 * layer) provides other classes of its package: a class that layer lacks is a version mismatch with it. A package
 * nothing here provides is a platform that is absent, not a version that is wrong — a multi-platform library's Forge
 * branch reached behind a class-exists check (mixinconstraints' {@code ForgeAbstractionsImpl}) is not a finding.
 *
 * <p>A jar that carries a MinecraftForge half ({@code META-INF/mods.toml}) is not judged for its
 * {@code net.minecraftforge.*} references at all: nothing on Forbric loads that half — a universal jar's is set aside, a
 * refused jar is not loaded at all. The skip is per jar, not per half: a universal jar's halves can share classes, so
 * which half a class belongs to is not decidable from the jar, and a {@code net.minecraftforge.*} reference in the
 * NeoForge or Fabric half of such a jar goes unjudged too. Its {@code net.neoforged.*} references are still judged.
 *
 * <p>Loader-bootstrap packages are out of scope: the kernel REPLACES FML's loading layer, so
 * {@code fml/loading}, {@code fml/relauncher} and the {@code locating} SPIs are absent here by design and a mod
 * naming them (CustomSkinLoader's six references) is not compiled against the wrong Forge.
 *
 * <p>Never throws, never refuses a jar; {@code -Dforbric.abiAudit=off}. Scanned at boot while the jar names are
 * in hand, reported after the catalog is published so the rows reach load-report.txt; a failure observed before that is
 * held and applied by the report.
 */
public final class AbiLinkAudit {
	static final String SWITCH = "forbric.abiAudit";

	/** What is judged: everything under either family's root… */
	static final String[] FAMILIES = { "net/neoforged/", "net/minecraftforge/" };
	/** …except the loading layer the kernel replaces. */
	static final String[] OUT_OF_SCOPE = { "net/neoforged/fml/loading/", "net/minecraftforge/fml/loading/",
			"net/minecraftforge/fml/relauncher/", "net/neoforged/neoforgespi/locating/", "net/minecraftforge/forgespi/locating/" };
	/** The root no carrier here provides: judged only in a package something installed provides; see the class comment. */
	static final String MINECRAFTFORGE_ROOT = "net/minecraftforge/";
	/** The id of a jar's finding: {@code abi-link:<jar file name>}. */
	static final String FINDING = "abi-link:";
	private static final byte[][] NEEDLES = { ByteScan.needle("net/neoforged/"), ByteScan.needle("net/minecraftforge/") };
	/** How many naming sites a finding keeps per missing class, and how many classes its evidence lists. */
	private static final int MOST_SITES = 8;
	private static final int MOST_CLASSES = 10;
	/** A dotted or slashed class name in an exception's message. */
	private static final Pattern CLASS_NAME = Pattern.compile("[A-Za-z_$][\\w$]*(?:[./][A-Za-z_$][\\w$]*)+");
	/** The exceptions a missing class surfaces as, as a rendered trace names them. */
	private static final Pattern LINKAGE_IN_TEXT = Pattern.compile("(?:NoClassDefFoundError|ClassNotFoundException|TypeNotPresentException)");
	/** A rendered stack frame's class: {@code \tat forbric/a.b.C.m(C.java:1)}, module prefix dropped. */
	private static final Pattern FRAME = Pattern.compile("^\\s*at (?:[^\\s(]*/)?([\\w$.]+)\\.[\\w$<>]+\\(");

	/**
	 * One jar with dangling references: which family, the classes (internal names) that resolve nowhere, and for each the
	 * code that names it ({@code a.b.C#method}, or {@code a.b.C} when only its class header or constant pool does).
	 */
	public record Finding(String jar, String family, List<String> missing, Map<String, List<String>> namedBy) {
		public Finding {
			missing = List.copyOf(missing);
			namedBy = namedBy == null ? Map.of() : Collections.unmodifiableMap(new LinkedHashMap<>(namedBy));
		}

		public Finding(String jar, String family, List<String> missing) {
			this(jar, family, missing, Map.of());
		}
	}

	/** jar file name → its finding. */
	private static final Map<String, Finding> FINDINGS = new LinkedHashMap<>();
	/** missing class (internal name) → the jars naming it. */
	private static final Map<String, List<String>> NAMING_JARS = new HashMap<>();
	/** jar → the missing classes a failure was seen naming, in the order they were seen. */
	private static final Map<String, Set<String>> CONFIRMED = new LinkedHashMap<>();
	private static final AtomicBoolean LISTENING = new AtomicBoolean();
	private static boolean reported;
	private static int scannedJars;
	private static long scanNanos;

	private AbiLinkAudit() {
	}

	static boolean enabled() {
		return !"off".equalsIgnoreCase(System.getProperty(SWITCH, "on"));
	}

	/** Scans {@code jars}, resolving against {@code jars} themselves plus {@code alsoAgainst} (carriers, base). */
	public static void scan(List<Path> jars, List<Path> alsoAgainst) {
		if (!enabled()) return;
		if (LISTENING.compareAndSet(false, true)) Caught.onFailure(AbiLinkAudit::observed);
		long start = System.nanoTime();
		List<Path> universe = new ArrayList<>(alsoAgainst);
		for (Path jar : jars) if (!universe.contains(jar)) universe.add(jar);
		Set<String> present = classesOf(universe);
		List<Finding> findings = audit(jars, present, MultiLoaderArbiter::carriesMinecraftForgeHalf);
		synchronized (FINDINGS) {
			for (Finding f : findings) {
				FINDINGS.put(f.jar(), f);
				for (String missing : f.missing()) {
					List<String> naming = NAMING_JARS.computeIfAbsent(missing, k -> new ArrayList<>());
					if (!naming.contains(f.jar())) naming.add(f.jar());
				}
			}
			scannedJars += jars.size();
			scanNanos += System.nanoTime() - start;
		}
	}

	/** Every {@code .class} entry name (without the extension) across {@code jars}. */
	static Set<String> classesOf(List<Path> jars) {
		Set<String> present = new HashSet<>();
		for (Path jar : jars) {
			try (ZipFile zip = new ZipFile(jar.toFile())) {
				for (ZipEntry entry : zip.stream().toList()) {
					String name = entry.getName();
					if (name.endsWith(".class")) present.add(name.substring(0, name.length() - 6));
				}
			} catch (IOException unreadable) {
				Caught.warn(unreadable, "[Forbric/AbiAudit] could not list %s; its classes count as absent to the audit",
						jar.getFileName());
			}
		}
		return present;
	}

	/** The findings over {@code jars}, given the set of classes that exist, no jar carrying a MinecraftForge half. */
	static List<Finding> audit(List<Path> jars, Set<String> present) {
		return audit(jars, present, jar -> false);
	}

	/**
	 * The findings over {@code jars}, given the set of classes that exist; a jar {@code minecraftForgeHalf} answers true
	 * for is not judged for its {@code net/minecraftforge/} references, and no jar for one whose package nothing in
	 * {@code present} provides. Pure; the test's entry point.
	 */
	static List<Finding> audit(List<Path> jars, Set<String> present, Predicate<Path> minecraftForgeHalf) {
		Set<String> forgePackages = new HashSet<>();
		for (String name : present) if (name.startsWith(MINECRAFTFORGE_ROOT)) forgePackages.add(packageOf(name));
		List<Finding> out = new ArrayList<>();
		for (Path jar : jars) {
			boolean setAside = minecraftForgeHalf.test(jar);
			Set<String> missing = new LinkedHashSet<>();
			Map<String, Set<String>> namedBy = new LinkedHashMap<>();
			try (ZipFile zip = new ZipFile(jar.toFile())) {
				for (ZipEntry entry : zip.stream().toList()) {
					if (!entry.getName().endsWith(".class")) continue;
					byte[] bytes;
					try (InputStream in = zip.getInputStream(entry)) {
						bytes = in.readAllBytes();
					}
					if (!ByteScan.containsAny(bytes, NEEDLES)) continue;
					Set<String> here = new LinkedHashSet<>();
					for (String named : namedClasses(bytes)) {
						if (named.startsWith(MINECRAFTFORGE_ROOT) && (setAside || !forgePackages.contains(packageOf(named)))) continue;
						if (inScope(named) && !present.contains(named)) here.add(named);
					}
					if (here.isEmpty()) continue;
					missing.addAll(here);
					Sites.namers(bytes, here, namedBy);
				}
			} catch (IOException | RuntimeException unreadable) {
				Caught.warn(unreadable, "[Forbric/AbiAudit] could not read %s; it is not audited", jar.getFileName());
				continue;
			}
			if (missing.isEmpty()) continue;
			Map<String, List<String>> sites = new LinkedHashMap<>();
			for (String m : missing) sites.put(m, List.copyOf(namedBy.getOrDefault(m, Set.of())));
			out.add(new Finding(jar.getFileName().toString(), familyOf(missing.iterator().next()), List.copyOf(missing), sites));
		}
		return out;
	}

	/** Whether {@code internal} is a Forge-family class this audit judges. */
	static boolean inScope(String internal) {
		boolean family = false;
		for (String root : FAMILIES) family |= internal.startsWith(root);
		if (!family) return false;
		for (String skip : OUT_OF_SCOPE) if (internal.startsWith(skip)) return false;
		return true;
	}

	private static String packageOf(String internal) {
		int slash = internal.lastIndexOf('/');
		return slash < 0 ? "" : internal.substring(0, slash);
	}

	/** How a finding names the family of {@code internal}: the carrier's, or a MinecraftForge port layer's. */
	private static String familyOf(String internal) {
		return internal.startsWith("net/neoforged/") ? "NeoForge" : "MinecraftForge port layer";
	}

	/** Every CONSTANT_Class in the constant pool, array descriptors reduced to their element class. */
	static Set<String> namedClasses(byte[] classBytes) {
		Set<String> out = new LinkedHashSet<>();
		ClassReader reader = new ClassReader(classBytes);
		char[] buf = new char[reader.getMaxStringLength()];
		for (int i = 1; i < reader.getItemCount(); i++) {
			int offset = reader.getItem(i);
			if (offset == 0 || reader.readByte(offset - 1) != 7) continue; // CONSTANT_Class
			String name = reader.readUTF8(offset, buf);
			if (name == null) continue;
			name = element(name);
			if (name != null) out.add(name);
		}
		return out;
	}

	/** An internal name, an array descriptor's element class, or null for an array of primitives. */
	private static String element(String name) {
		if (!name.startsWith("[")) return name;
		int l = name.indexOf('L');
		return l < 0 || !name.endsWith(";") ? null : name.substring(l + 1, name.length() - 1);
	}

	/**
	 * Reading a class for where it names what is missing. Its own class, so that loading {@link AbiLinkAudit} — which every
	 * failure funnel does to call {@link #observed}, the game side's included — never needs ASM: verifying an anonymous
	 * {@code ClassVisitor} passed to {@code ClassReader.accept} loads both, and a loader that defines the kernel's classes
	 * without ASM beside them (NeoSetupPhaseStopStagedTest's) then fails the failure path itself.
	 */
	static final class Sites {
		private Sites() {
		}

		/**
		 * Where the class in {@code classBytes} names each of {@code wanted}: {@code a.b.C#method} for a method's instruction,
		 * {@code a.b.C} for its header (superclass, interfaces) or a constant-pool entry no instruction reads.
		 */
		static void namers(byte[] classBytes, Set<String> wanted, Map<String, Set<String>> into) {
			ClassReader reader = new ClassReader(classBytes);
			String owner = reader.getClassName().replace('/', '.');
			Set<String> found = new HashSet<>();
			java.util.function.BiConsumer<String, String> saw = (internal, site) -> {
				String name = internal == null ? null : element(internal);
				if (name == null || !wanted.contains(name)) return;
				found.add(name);
				Set<String> sites = into.computeIfAbsent(name, k -> new LinkedHashSet<>());
				if (sites.size() < MOST_SITES) sites.add(site);
			};
			saw.accept(reader.getSuperName(), owner);
			for (String i : reader.getInterfaces()) saw.accept(i, owner);
			reader.accept(new ClassVisitor(Opcodes.ASM9) {
				@Override
				public MethodVisitor visitMethod(int access, String name, String descriptor, String signature, String[] exceptions) {
					String site = owner + "#" + name;
					return new MethodVisitor(Opcodes.ASM9) {
						@Override
						public void visitTypeInsn(int opcode, String type) {
							saw.accept(type, site);
						}

						@Override
						public void visitFieldInsn(int opcode, String fieldOwner, String fieldName, String fieldDescriptor) {
							saw.accept(fieldOwner, site);
						}

						@Override
						public void visitMethodInsn(int opcode, String methodOwner, String methodName, String methodDescriptor,
								boolean isInterface) {
							saw.accept(methodOwner, site);
						}

						@Override
						public void visitLdcInsn(Object value) {
							if (value instanceof Type type && type.getSort() == Type.OBJECT) saw.accept(type.getInternalName(), site);
							if (value instanceof Type type && type.getSort() == Type.ARRAY) saw.accept(type.getDescriptor(), site);
						}

						@Override
						public void visitMultiANewArrayInsn(String arrayDescriptor, int dimensions) {
							saw.accept(arrayDescriptor, site);
						}

						@Override
						public void visitTryCatchBlock(Label start, Label end, Label handler, String type) {
							saw.accept(type, site);
						}

						@Override
						public void visitInvokeDynamicInsn(String indyName, String indyDescriptor, Handle bootstrap,
								Object... arguments) {
							saw.accept(bootstrap.getOwner(), site);
							for (Object argument : arguments) {
								if (argument instanceof Handle handle) saw.accept(handle.getOwner(), site);
								if (argument instanceof Type type && type.getSort() == Type.OBJECT) saw.accept(type.getInternalName(), site);
							}
						}
					};
				}
			}, ClassReader.SKIP_DEBUG | ClassReader.SKIP_FRAMES);
			for (String name : wanted) if (!found.contains(name)) saw.accept(name, owner);
		}
	}

	/**
	 * One summary line always; for each jar with dangling references one SUSPECTED finding per row of the jar and one INFO
	 * line — or, for a jar a failure was already seen confirming, what {@link #observed} does.
	 */
	public static void report() {
		if (!enabled()) return;
		List<Finding> findings;
		Map<String, List<String>> confirmed = new LinkedHashMap<>();
		int scanned;
		long nanos;
		synchronized (FINDINGS) {
			reported = true;
			findings = List.copyOf(FINDINGS.values());
			for (Map.Entry<String, Set<String>> e : CONFIRMED.entrySet()) confirmed.put(e.getKey(), List.copyOf(e.getValue()));
			scanned = scannedJars;
			nanos = scanNanos;
		}
		for (Finding f : findings) {
			List<String> seen = confirmed.getOrDefault(f.jar(), List.of());
			if (!seen.isEmpty()) {
				for (String missing : seen) confirm(f, missing);
				continue;
			}
			List<String> shown = f.missing().subList(0, Math.min(5, f.missing().size()));
			ForbricLog.info("[Forbric/AbiAudit] %s names %d class(es) this instance lacks: %s%s — absent on native NeoForge "
					+ "too, so nothing is marked unless a call into one is seen failing", f.jar(), f.missing().size(),
					dotted(shown), f.missing().size() > shown.size() ? ", …" : "");
			record(f, CompatibilityFinding.Confidence.SUSPECTED, suspicion(f), evidence(f));
		}
		ForbricLog.info("[Forbric/AbiAudit] scanned %d jar(s) in %d ms: %d with dangling Forge-family references", scanned,
				nanos / 1_000_000, findings.size());
	}

	/**
	 * A failure, caught somewhere: if a linkage error in it (its causes and suppressed ones included) names a class a
	 * scanned jar names and this instance lacks, that jar's call into it failed, and its rows and finding say so.
	 */
	public static void observed(Throwable thrown) {
		if (thrown == null || !enabled()) return;
		try {
			Set<String> named = new LinkedHashSet<>();
			Set<String> frames = new HashSet<>();
			collect(thrown, named, frames, Collections.newSetFromMap(new IdentityHashMap<>()), 0);
			confirm(named, frames);
		} catch (RuntimeException unreadable) {
			Caught.warn(unreadable, "[Forbric/AbiAudit] could not read a caught failure for the classes it names; no mod is "
					+ "marked for it");
		}
	}

	/**
	 * {@link #observed(Throwable)} for a rendered trace (a crash report): the classes named on the lines that name a
	 * missing-class exception, the frames on its {@code at} lines. Whether anything was newly confirmed.
	 */
	public static boolean observedInText(String trace) {
		if (trace == null || !enabled()) return false;
		Set<String> named = new LinkedHashSet<>();
		Set<String> frames = new HashSet<>();
		for (String line : trace.split("\n")) {
			Matcher frame = FRAME.matcher(line);
			if (frame.find()) {
				frames.add(frame.group(1));
				continue;
			}
			Matcher linkage = LINKAGE_IN_TEXT.matcher(line);
			if (linkage.find()) names(line.substring(linkage.end()), named);
		}
		return confirm(named, frames);
	}

	/**
	 * The jars that name a class {@code line} names after a missing-class exception, each with that class (dotted):
	 * what a crash report's line points at. Pure.
	 */
	public static Map<String, String> jarsMissingNamedIn(String line) {
		Map<String, String> out = new LinkedHashMap<>();
		if (line == null || !enabled()) return out;
		Matcher linkage = LINKAGE_IN_TEXT.matcher(line);
		if (!linkage.find()) return out;
		Set<String> named = new LinkedHashSet<>();
		names(line.substring(linkage.end()), named);
		synchronized (FINDINGS) {
			for (String cls : named) {
				for (String jar : NAMING_JARS.getOrDefault(cls, List.of())) out.putIfAbsent(jar, cls.replace('/', '.'));
			}
		}
		return out;
	}

	/** The missing-class names in {@code t} and the classes of its frames, through causes and suppressed ones. */
	private static void collect(Throwable t, Set<String> named, Set<String> frames, Set<Throwable> seen, int depth) {
		if (t == null || depth > 16 || seen.size() > 64 || !seen.add(t)) return;
		if (t instanceof LinkageError || t instanceof ClassNotFoundException || t instanceof TypeNotPresentException) {
			names(t.getMessage(), named);
			if (t instanceof TypeNotPresentException absent) names(absent.typeName(), named);
		}
		for (StackTraceElement frame : t.getStackTrace()) frames.add(frame.getClassName());
		collect(t.getCause(), named, frames, seen, depth + 1);
		for (Throwable suppressed : t.getSuppressed()) collect(suppressed, named, frames, seen, depth + 1);
		for (Throwable issue : issueCauses(t)) collect(issue, named, frames, seen, depth + 1);
	}

	/**
	 * The causes an exception carries as a list of issues rather than as its cause: NeoForge's
	 * {@code ModLoadingException} (what a mod's setup listener's throw arrives as) holds each in an issue's
	 * {@code cause()}, and has no cause of its own. Read by shape — a public {@code getIssues()} whose elements have a
	 * public {@code cause()} — so nothing here names a loader type.
	 */
	private static List<Throwable> issueCauses(Throwable t) {
		java.lang.reflect.Method getIssues = null;
		for (java.lang.reflect.Method m : t.getClass().getMethods()) {
			if (m.getName().equals("getIssues") && m.getParameterCount() == 0 && List.class.isAssignableFrom(m.getReturnType())) {
				getIssues = m;
				break;
			}
		}
		if (getIssues == null) return List.of();
		List<Throwable> out = new ArrayList<>();
		try {
			for (Object issue : (List<?>) getIssues.invoke(t)) {
				if (issue == null) continue;
				java.lang.reflect.Method cause = issue.getClass().getMethod("cause");
				if (cause.invoke(issue) instanceof Throwable thrown) out.add(thrown);
			}
		} catch (ReflectiveOperationException | RuntimeException notThatShape) {
			// An exception with a getIssues() of some other shape: it carries no issue causes this can read.
			Caught.expected(notThatShape);
		}
		return out;
	}

	/** Every class name in {@code text}, as an internal name. */
	private static void names(String text, Set<String> into) {
		if (text == null) return;
		Matcher m = CLASS_NAME.matcher(text);
		while (m.find()) into.add(m.group().replace('.', '/'));
	}

	/**
	 * Confirms, for each of {@code named} some scanned jar names, the jars whose naming code is among {@code frames} —
	 * all of them when none is. Applied now once the report has run, else held for it. Whether anything was new.
	 */
	private static boolean confirm(Set<String> named, Set<String> frames) {
		List<Finding> apply = new ArrayList<>();
		List<String> classes = new ArrayList<>();
		synchronized (FINDINGS) {
			for (String cls : named) {
				List<String> jars = NAMING_JARS.get(cls);
				if (jars == null) continue;
				List<String> byFrame = new ArrayList<>();
				for (String jar : jars) {
					for (String site : FINDINGS.get(jar).namedBy().getOrDefault(cls, List.of())) {
						int hash = site.indexOf('#');
						if (frames.contains(hash < 0 ? site : site.substring(0, hash))) {
							byFrame.add(jar);
							break;
						}
					}
				}
				for (String jar : byFrame.isEmpty() ? jars : byFrame) {
					if (!CONFIRMED.computeIfAbsent(jar, k -> new LinkedHashSet<>()).add(cls)) continue;
					if (!reported) continue;
					apply.add(FINDINGS.get(jar));
					classes.add(cls);
				}
			}
		}
		for (int i = 0; i < apply.size(); i++) confirm(apply.get(i), classes.get(i));
		return !apply.isEmpty();
	}

	/** {@code missing}, which {@code f}'s jar names, was seen failing: the line, the rows, the finding. */
	private static void confirm(Finding f, String missing) {
		String family = familyOf(missing);
		ForbricLog.warn("[Forbric/AbiAudit] %s was compiled against a different %s than this instance carries — a call into "
				+ "%s, which it names and this instance lacks, failed", f.jar(), family, missing.replace('/', '.'));
		String detail = "compiled against a different " + family + " — " + missing.replace('/', '.') + " is not in this instance";
		KernelModCatalog.markByJar(f.jar(), ModCatalog.Status.DEGRADED, detail);
		List<String> evidence = new ArrayList<>(evidence(f));
		evidence.add("observed: a call into " + missing.replace('/', '.') + " failed");
		record(f, CompatibilityFinding.Confidence.CONFIRMED, detail, evidence);
	}

	/** The suspicion's text: what is missing, and that it is a name rather than a failure. */
	private static String suspicion(Finding f) {
		List<String> shown = f.missing().subList(0, Math.min(3, f.missing().size()));
		return "names " + f.missing().size() + " class(es) this instance lacks (" + dotted(shown)
				+ (f.missing().size() > shown.size() ? ", …" : "") + ") — absent on native NeoForge too; nothing is marked "
				+ "unless a call into one is seen failing";
	}

	/** Each missing class with the code that names it, the first {@value #MOST_CLASSES} of them. */
	private static List<String> evidence(Finding f) {
		List<String> out = new ArrayList<>();
		out.add("jar=" + f.jar());
		for (String missing : f.missing().subList(0, Math.min(MOST_CLASSES, f.missing().size()))) {
			List<String> sites = f.namedBy().getOrDefault(missing, List.of());
			out.add("missing " + missing.replace('/', '.') + (sites.isEmpty() ? "" : ", named by " + String.join(", ", sites)));
		}
		if (f.missing().size() > MOST_CLASSES) out.add("and " + (f.missing().size() - MOST_CLASSES) + " more missing class(es)");
		return out;
	}

	/**
	 * The finding, once per row from the jar (for an early-service jar, the rows of the mods it carries,
	 * {@link KernelModCatalog#rowJarsOf(String)}); under the jar's name when no row comes from it.
	 */
	private static void record(Finding f, CompatibilityFinding.Confidence confidence, String detail, List<String> evidence) {
		List<String> owners = new ArrayList<>();
		List<String> rowJars = KernelModCatalog.rowJarsOf(f.jar());
		for (ModCatalog.Entry e : ModCatalog.everything()) {
			if (rowJars.contains(e.jar()) && !owners.contains(e.modId())) owners.add(e.modId());
		}
		if (owners.isEmpty()) owners.add(f.jar());
		for (String modId : owners) {
			CompatibilityFindings.record(new CompatibilityFinding(FINDING + f.jar(), modId, "Compile target", "AbiLinkAudit",
					confidence, false, detail, evidence));
		}
	}

	private static String dotted(List<String> internals) {
		return String.join(", ", internals).replace('/', '.');
	}

	/** Package-private, for the test. */
	static void reset() {
		synchronized (FINDINGS) {
			FINDINGS.clear();
			NAMING_JARS.clear();
			CONFIRMED.clear();
			reported = false;
			scannedJars = 0;
			scanNanos = 0;
		}
	}
}
