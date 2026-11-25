/* Copyright 2026 The Forbric Project. Licensed under the Apache License, Version 2.0. */
package net.forbric.kernel.boot;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.api.parallel.ResourceLock;
import org.objectweb.asm.ClassReader;
import org.objectweb.asm.tree.ClassNode;
import org.objectweb.asm.tree.MethodNode;

import net.forbric.kernel.GateLogContract;

/**
 * A source callback refused because a body its composite lookup was proved over has changed (another mod's mixin on a
 * helper of the lookup) is a hand-over where the host's own fallback asks the same question: the fallback then does the
 * branch. That is said as such, not warned about; a refusal with no fallback to take over still warns, and both name
 * what changed. Whether the callback is permitted is the same answer either way.
 */
@ResourceLock("DefinedMethodContracts")
class KernelCompositeCallbacksTest {
	/** The composite record the lookup returns. */
	record Probe(int value) { }

	/** The certified caller: a source callback's outer, in its final host. */
	static final class Caller {
		static boolean ask(Object record, String key) {
			return KernelCompositeCallbacks.permits(record, key);
		}
	}

	/** A helper body of the lookup the proof was made over. */
	static final class Helper {
		static int help() {
			return 1;
		}
	}

	@BeforeEach @AfterEach void reset() { DefinedMethodContracts.resetForTests(); }

	@Test void aChangedHelperWithTheHostsFallbackTakingOverIsAHandOverNotAWarning() throws Exception {
		String key = plan("changed-with-fallback");
		KernelCompositeCallbacks.noteFallback(key, Caller.class.getName());
		String[] out = new String[1];
		boolean permitted = GateLogContract.capture(() -> Caller.ask(new Probe(1), key), out);
		assertFalse(permitted, "the callback stays refused");
		assertFalse(KernelCompositeCallbacks.owns(key, Caller.class), "and the fallback, asking the same question, takes over");
		assertEquals(0, lines(out[0], "[Forbric/WARN]"), out[0]);
		assertEquals(1, lines(out[0], "[Forbric/INFO]"), out[0]);
		assertTrue(out[0].contains(Helper.class.getName() + ".help"), "it names what changed: " + out[0]);
	}

	@Test void aChangedHelperWithNoFallbackIsStillAWarningThatNamesIt() throws Exception {
		String key = plan("changed-without-fallback");
		String[] out = new String[1];
		boolean permitted = GateLogContract.capture(() -> Caller.ask(new Probe(1), key), out);
		assertFalse(permitted);
		assertFalse(KernelCompositeCallbacks.owns(key, Caller.class));
		assertEquals(1, lines(out[0], "[Forbric/WARN]"), out[0]);
		assertTrue(out[0].contains("composite lookup final contract is unavailable or changed"), out[0]);
		assertTrue(out[0].contains(Helper.class.getName() + ".help"), "it names what changed: " + out[0]);
	}

	/** A refusal that is not a changed contract (here: not asked from a certified caller) is no hand-over. */
	@Test void aRefusalForAnotherReasonIsStillAWarning() throws Exception {
		String key = plan("uncertified-caller");
		KernelCompositeCallbacks.noteFallback(key, Caller.class.getName());
		String[] out = new String[1];
		boolean permitted = GateLogContract.capture(() -> KernelCompositeCallbacks.permits(new Probe(1), key), out);
		assertFalse(permitted);
		assertEquals(1, lines(out[0], "[Forbric/WARN]"), out[0]);
	}

	@Test void anUnchangedContractIsPermittedAndSaysNothing() throws Exception {
		String key = plan(null);
		String[] out = new String[1];
		assertTrue(GateLogContract.capture(() -> Caller.ask(new Probe(1), key), out));
		assertTrue(KernelCompositeCallbacks.owns(key, Caller.class));
		assertEquals("", out[0].strip());
	}

	/**
	 * gate-m52's lithium phase (lithium's hopper mixin changes a helper of the lookup) reads the hand-over as one, and its
	 * positive phase, where nothing may be refused, still sees either line.
	 */
	@Test void gateM52ReadsTheHandOverAsAHandOver(@TempDir Path scratch) throws Exception {
		Path gate = Path.of("run/gate-m52-hopper-fabric-storage.sh");
		String warned = gateCheck(gate, "lithium: the refused callback is not warned about");
		String handed = gateCheck(gate, "lithium: the refused callback is handed to the host's fallback");
		String refused = gateCheck(gate, "positive: fabric-transfer's callbacks were never refused");

		String handOver = plan("gate-hand-over");
		KernelCompositeCallbacks.noteFallback(handOver, Caller.class.getName());
		String[] out = new String[1];
		GateLogContract.capture(() -> Caller.ask(new Probe(1), handOver), out);
		assertEquals(0, GateLogContract.count(scratch, warned, out[0]), out[0]);
		assertEquals(1, GateLogContract.count(scratch, handed, out[0]), out[0]);
		assertEquals(1, GateLogContract.count(scratch, refused, out[0]), out[0]);

		String alone = plan("gate-no-fallback");
		GateLogContract.capture(() -> Caller.ask(new Probe(1), alone), out);
		assertEquals(1, GateLogContract.count(scratch, warned, out[0]), out[0]);
		assertEquals(0, GateLogContract.count(scratch, handed, out[0]), out[0]);
		assertEquals(1, GateLogContract.count(scratch, refused, out[0]), out[0]);
	}

	/** The pattern of the gate's {@code check}/{@code check_absent} called {@code what}, as bash hands it to grep. */
	private static String gateCheck(Path gate, String what) throws Exception {
		Pattern line = Pattern.compile("^\\s*check(?:_absent)?\\s+\"" + Pattern.quote(what) + "\"\\s+'([^']*)'\\s+\"\\$RESULTS/[a-z-]+\\.log\"\\s*$");
		String found = null;
		for (String text : Files.readAllLines(gate)) {
			Matcher m = line.matcher(text);
			if (!m.find()) continue;
			assertNull(found, gate + " names \"" + what + "\" twice");
			found = m.group(1);
		}
		assertNotNull(found, gate + " has no check named \"" + what + "\"");
		return found;
	}

	/**
	 * A plan over {@link Probe}'s accessor and {@link Helper#help}, certified for {@link Caller#ask}, every class observed
	 * as defined. {@code changed}: the fingerprint the proof saw for the helper, which is then not the defined one.
	 */
	private static String plan(String changed) throws Exception {
		for (Class<?> type : List.of(Probe.class, Caller.class, Helper.class)) {
			DefinedMethodContracts.observe(type.getClassLoader(), type.getName(), bytes(type));
		}
		var value = contract(Probe.class, "value");
		var help = contract(Helper.class, "help");
		if (changed != null) help = new DefinedMethodContracts.MethodContract(help.owner(), help.name(), help.descriptor(), changed);
		String key = KernelCompositeCallbacks.register(Probe.class.getName(), List.of(value), List.of(help));
		var ask = contract(Caller.class, "ask");
		KernelCompositeCallbacks.certify(key, ask, ask, List.of());
		return key;
	}

	private static DefinedMethodContracts.MethodContract contract(Class<?> owner, String name) throws Exception {
		ClassNode node = new ClassNode();
		new ClassReader(bytes(owner)).accept(node, ClassReader.SKIP_DEBUG | ClassReader.SKIP_FRAMES);
		for (MethodNode method : node.methods) {
			if (method.name.equals(name)) {
				return new DefinedMethodContracts.MethodContract(owner.getName(), name, method.desc, DefinedMethodContracts.fingerprint(method));
			}
		}
		throw new AssertionError(name);
	}

	private static byte[] bytes(Class<?> type) throws Exception {
		try (InputStream in = type.getClassLoader().getResourceAsStream(type.getName().replace('.', '/') + ".class")) {
			return in.readAllBytes();
		}
	}

	private static int lines(String text, String marker) {
		return (int) text.lines().filter(line -> line.contains(marker)).count();
	}
}
