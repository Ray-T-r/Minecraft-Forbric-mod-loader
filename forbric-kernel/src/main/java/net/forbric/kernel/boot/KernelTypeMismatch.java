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

import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.UndeclaredThrowableException;
import java.util.ArrayList;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Whether a mod's failure is a kernel object breaking a native type's contract rather than the mod's own error.
 *
 * <p>The kernel stands its own classes in for the loader's in many places — a {@code KernelModFileInfo} where NeoForge
 * hands out a {@code ModFileInfo}, say. When a mod's code meets one that does not honour what the native type promises,
 * the failure is a {@code ClassCastException} whose SUBJECT (the object that would not cast) is the kernel's, or an
 * {@code IncompatibleClassChangeError} — an {@code AbstractMethodError}, a {@code NoSuchMethodError} — about a kernel class
 * that lacks what the mod calls, or one of those thrown from the kernel's own code. None of that is the mod being built
 * for another version or missing a dependency, which is what every report used to guess for every failure, and taking the
 * mod out is not the fix. Better ModList is the case that showed it: its bundled Mod Menu casts
 * {@code IModFile.getModFileInfo()} to {@code ModFileInfo}, and its load report said "built for a different Minecraft
 * version".
 *
 * <p>Structural only: the subject's package (or the throwing frame's) is the kernel's, {@code net.forbric.}. A kernel type
 * as the cast's TARGET is the mod handing the kernel the wrong thing and is not counted; neither is any other exception.
 */
final class KernelTypeMismatch {
	/** The kernel's own namespace: a subject or a throwing frame in it is the kernel's. */
	static final String KERNEL = "net.forbric.";
	/** The evidence item a kernel-typed failure carries; the reports key on it. */
	static final String KERNEL_TYPE = "kernelType=true";
	/** The evidence item naming the kernel class at the heart of it. */
	static final String SUBJECT = "kernelSubject=";
	private static final int MOST_CHARS = 600;

	/**
	 * The subject of a contract error's message, by the JVM's own wordings: the object that would not cast, the receiver
	 * that lacks an implementation, the class that does not implement an interface, the owner of a member that is not
	 * there.
	 */
	private static final Pattern[] SUBJECTS = {
			Pattern.compile("^class (\\S+) cannot be cast to "),
			Pattern.compile("^(\\S+) cannot be cast to "),
			Pattern.compile("^Receiver class (\\S+) does not define or inherit "),
			Pattern.compile("^[Cc]lass (\\S+) does not implement the requested interface "),
			Pattern.compile("^Found (?:class|interface) (\\S+), but "),
			Pattern.compile("^Class (\\S+) does not have member "),
			Pattern.compile("^'[^']*?\\s(\\S+)\\.[^.\\s(']+(?:\\(|')"),
	};

	/** A contract error named in a line of text: the simple name, then its message. */
	private static final Pattern IN_TEXT = Pattern.compile(
			"(?:ClassCastException|IncompatibleClassChangeError|AbstractMethodError|NoSuchMethodError|NoSuchFieldError): (.+)$");

	private KernelTypeMismatch() {
	}

	/**
	 * The kernel class at the heart of {@code thrown}, or null: the subject of a contract error in its cause chain when
	 * that subject is the kernel's, else the class of the first non-JDK frame such an error was thrown in when that is the
	 * kernel's.
	 */
	static String subject(Throwable thrown) {
		int depth = 0;
		for (Throwable t = thrown; t != null && depth < 16; t = t.getCause(), depth++) {
			if (!(t instanceof ClassCastException || t instanceof IncompatibleClassChangeError)) continue;
			String subject = subjectOf(t.getMessage());
			if (subject != null && subject.startsWith(KERNEL)) return subject;
			String frame = thrownIn(t);
			if (frame != null && frame.startsWith(KERNEL)) return frame;
		}
		return null;
	}

	/**
	 * The kernel class a contract error in {@code text} (a crash report, a rendered trace) names as its subject, or null.
	 * Only the message counts here: a crash report's frames are mostly the kernel's own boot, whoever threw.
	 */
	static String subjectInText(String text) {
		if (text == null) return null;
		for (String line : text.split("\n")) {
			Matcher m = IN_TEXT.matcher(line.strip());
			if (!m.find()) continue;
			String subject = subjectOf(m.group(1));
			if (subject != null && subject.startsWith(KERNEL)) return subject;
		}
		return null;
	}

	/**
	 * What a failure site keeps of {@code thrown} for the reports: {@code cause=} and the unwrapped exception, then
	 * {@link #KERNEL_TYPE} and the {@link #SUBJECT} when it is kernel-typed.
	 */
	static List<String> evidence(Throwable thrown) {
		List<String> out = new ArrayList<>();
		if (thrown == null) return out;
		Throwable real = unwrap(thrown);
		String cause = String.valueOf(real).replace('\n', ' ').replace('\r', ' ');
		out.add("cause=" + (cause.length() > MOST_CHARS ? cause.substring(0, MOST_CHARS) + "…" : cause));
		String subject = subject(real);
		if (subject != null) {
			out.add(KERNEL_TYPE);
			out.add(SUBJECT + subject);
		}
		return out;
	}

	/** The subject {@link #SUBJECT} names among {@code evidence}, or null. */
	static String subjectIn(List<String> evidence) {
		for (String item : evidence) if (item.startsWith(SUBJECT)) return item.substring(SUBJECT.length());
		return null;
	}

	static String subjectOf(String message) {
		if (message == null) return null;
		String line = message.strip();
		for (Pattern p : SUBJECTS) {
			Matcher m = p.matcher(line);
			if (m.find()) return m.group(1);
		}
		return null;
	}

	/** The class of the first frame of {@code t} outside the JDK, which throws on its callers' behalf. */
	private static String thrownIn(Throwable t) {
		for (StackTraceElement frame : t.getStackTrace()) {
			String owner = frame.getClassName();
			if (owner.startsWith("java.") || owner.startsWith("javax.") || owner.startsWith("jdk.") || owner.startsWith("sun.")) {
				continue;
			}
			return owner;
		}
		return null;
	}

	/** What reflection or a static initialiser wrapped. */
	private static Throwable unwrap(Throwable thrown) {
		Throwable t = thrown;
		int depth = 0;
		while ((t instanceof InvocationTargetException || t instanceof UndeclaredThrowableException
				|| t instanceof ExceptionInInitializerError) && t.getCause() != null && depth++ < 16) {
			t = t.getCause();
		}
		return t;
	}
}
