/* Copyright 2026 The Forbric Project. Licensed under the Apache License, Version 2.0. */
package net.forbric.kernel.interop;

import static org.junit.jupiter.api.Assertions.*;

import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;

import org.junit.jupiter.api.Test;
import org.objectweb.asm.ClassReader;
import org.objectweb.asm.ClassWriter;
import org.objectweb.asm.Opcodes;
import org.objectweb.asm.tree.AbstractInsnNode;
import org.objectweb.asm.tree.ClassNode;
import org.objectweb.asm.tree.InsnNode;
import org.objectweb.asm.tree.MethodInsnNode;
import org.objectweb.asm.tree.MethodNode;
import org.objectweb.asm.tree.analysis.Analyzer;
import org.objectweb.asm.tree.analysis.BasicVerifier;

/**
 * A connection's channel declarations are each sent once per phase: a {@code minecraft:register} naming only channels the
 * side already declared on that connection in the current phase is left out, whichever ecosystem sends it; the first
 * declaration, one carrying any new channel, an unregister and a new phase all go out as before.
 *
 * <p>And on the receiving side, what a Fabric receiver is handed of the peer's declarations: a retraction arriving in a
 * new phase, before the peer has declared anything there, of channels it declared for the phase before, is the close of
 * that phase and not the peer's word about this one; an id with an empty path is no channel.
 */
class ChannelDeclarationsOnceTest {
	private static Set<String> set(String... ids) {
		return new LinkedHashSet<>(List.of(ids));
	}

	@Test void aRepeatedDeclarationIsLeftOutAndOnlyThat() {
		Object connection = new Object();
		assertFalse(PayloadInterop.repeatsWhatWasDeclared(connection, "CONFIGURATION", true, set("c:version", "fabric:sync")), "the first goes out");
		assertTrue(PayloadInterop.repeatsWhatWasDeclared(connection, "CONFIGURATION", true, set("fabric:sync", "c:version")), "the same again does not");
		assertTrue(PayloadInterop.repeatsWhatWasDeclared(connection, "CONFIGURATION", true, set("c:version")), "a part of it neither");
		assertFalse(PayloadInterop.repeatsWhatWasDeclared(connection, "CONFIGURATION", true, set("c:version", "forge:login")),
				"one new channel and it goes out, whole");
		assertTrue(PayloadInterop.repeatsWhatWasDeclared(connection, "CONFIGURATION", true, set("forge:login")));
		assertFalse(PayloadInterop.repeatsWhatWasDeclared(connection, "CONFIGURATION", false, set("forge:login")), "an unregister goes out");
		assertFalse(PayloadInterop.repeatsWhatWasDeclared(connection, "CONFIGURATION", true, set("forge:login")),
				"and what it took away is declared again when asked");
		assertFalse(PayloadInterop.repeatsWhatWasDeclared(connection, "PLAY", true, set("c:version")), "a new phase starts afresh");
		assertFalse(PayloadInterop.repeatsWhatWasDeclared(new Object(), "PLAY", true, set("c:version")), "another connection has its own record");
		assertFalse(PayloadInterop.repeatsWhatWasDeclared(connection, "PLAY", true, set()), "an empty declaration is not judged");
	}

	@Test void aRetractionClosesThePhaseBeforeUntilThePeerDeclaresInThisOne() {
		Object connection = new Object();
		assertEquals(Set.of(), PayloadInterop.closingAnEarlierPhase(connection, "CONFIGURATION", true, set("mod:setup", "c:version", "mod:gone")));
		assertEquals(Set.of(), PayloadInterop.closingAnEarlierPhase(connection, "CONFIGURATION", false, set("mod:gone")),
				"a retraction in the phase it was declared in closes nothing");
		assertEquals(set("mod:setup", "c:version"),
				PayloadInterop.closingAnEarlierPhase(connection, "PLAY", false, set("mod:setup", "c:version", "mod:gone", "mod:live")),
				"in the next phase, before any declaration there: what the peer still had declared for the phase before, only that");
		assertEquals(Set.of(), PayloadInterop.closingAnEarlierPhase(connection, "PLAY", false, set("mod:setup")), "a phase is closed once");

		Object declaredInPlay = new Object();
		PayloadInterop.closingAnEarlierPhase(declaredInPlay, "CONFIGURATION", true, set("mod:setup"));
		assertEquals(Set.of(), PayloadInterop.closingAnEarlierPhase(declaredInPlay, "PLAY", true, set("mod:play")));
		assertEquals(Set.of(), PayloadInterop.closingAnEarlierPhase(declaredInPlay, "PLAY", false, set("mod:setup")),
				"once the peer has declared in this phase, its retractions are about this phase");

		assertEquals(Set.of(), PayloadInterop.closingAnEarlierPhase(new Object(), "PLAY", false, set("mod:setup")),
				"a connection heard in no phase before closes nothing");
		Object again = new Object();
		PayloadInterop.closingAnEarlierPhase(again, "PLAY", true, set("mod:play"));
		PayloadInterop.closingAnEarlierPhase(again, "CONFIGURATION", false, set());
		assertEquals(set("mod:play"), PayloadInterop.closingAnEarlierPhase(again, "CONFIGURATION", false, set("mod:play")),
				"whichever phase comes next: a reconfiguration closes play the same way");
	}

	@Test void anIdWithAnEmptyPathIsNoChannel() {
		assertTrue(PayloadInterop.emptyPath("minecraft:"));
		assertTrue(PayloadInterop.emptyPath("mod:"));
		assertFalse(PayloadInterop.emptyPath("c:version"));
		assertFalse(PayloadInterop.emptyPath("minecraft:register"));
		assertFalse(PayloadInterop.emptyPath("plain"));
	}

	/** A declaration of any class, read and built again through its record components alone. */
	private record Roll(String kind, List<String> names, int serial) {
	}

	private record Pair(List<String> first, Set<String> second) {
	}

	@Test void aDeclarationIsBuiltAgainWithTheChannelsKeptAndNothingElseChanged() {
		Roll roll = new Roll("leave", List.of("mod:a", "minecraft:", "mod:b"), 7);
		assertEquals(roll.names(), PayloadInterop.channelsOf(roll));
		assertEquals(new Roll("leave", List.of("mod:a", "mod:b"), 7), PayloadInterop.withChannels(roll, List.<Object>of("mod:a", "mod:b")));
		assertNull(PayloadInterop.channelsOf("not a record"), "no record, no channels to read");
		assertNull(PayloadInterop.withChannels(new Pair(List.of("x"), Set.of("y")), List.<Object>of()),
				"two collections: which one is the channels is not known");
	}

	/** The send's head asks before anything else, and goes on as shipped when the answer is no. */
	@Test void theSendAsksFirstAndGoesOnAsShipped() throws Exception {
		ClassNode connection = new ClassNode();
		connection.visit(Opcodes.V21, Opcodes.ACC_PUBLIC, "net/minecraft/network/Connection", null, "java/lang/Object", null);
		MethodNode send = (MethodNode) connection.visitMethod(Opcodes.ACC_PRIVATE, "sendPacket",
				"(Lnet/minecraft/network/protocol/Packet;Lio/netty/channel/ChannelFutureListener;Z)V", null, null);
		send.instructions.add(new InsnNode(Opcodes.RETURN));
		send.maxLocals = 4;
		ClassWriter plain = new ClassWriter(ClassWriter.COMPUTE_FRAMES) {
			@Override protected String getCommonSuperClass(String a, String b) { return "java/lang/Object"; }
		};
		connection.accept(plain);
		ClassNode read = new ClassNode();
		new ClassReader(plain.toByteArray()).accept(read, ClassReader.EXPAND_FRAMES);
		MethodNode method = read.methods.stream().filter(m -> m.name.equals("sendPacket")).findFirst().orElseThrow();
		assertTrue(net.forbric.kernel.transform.CommonNetworkInteropInjectorAccess.dropRepeatedDeclarations(read, method));
		AbstractInsnNode first = method.instructions.getFirst();
		while (first.getOpcode() < 0) first = first.getNext();
		first = first.getNext().getNext();
		assertTrue(first instanceof MethodInsnNode call && call.name.equals("declarationAlreadyMade"), "the hook is the first call");
		method.maxStack = Math.max(method.maxStack, 2);   // the transformer raises it to the hook's two operands
		new Analyzer<>(new BasicVerifier()).analyze(read.name, method);
		assertFalse(net.forbric.kernel.transform.CommonNetworkInteropInjectorAccess.dropRepeatedDeclarations(read, method), "once only");
	}
}
