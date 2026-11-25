package net.forbric.kernel.transform;

import static org.junit.jupiter.api.Assertions.*;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.zip.ZipFile;
import net.forbric.kernel.TestFixtures;
import net.forbric.kernel.TestFixtures.Fixture;
import org.junit.jupiter.api.Test;
import org.objectweb.asm.ClassReader;
import org.objectweb.asm.ClassWriter;
import org.objectweb.asm.Opcodes;
import org.objectweb.asm.Type;
import org.objectweb.asm.tree.*;

class CompatibilityPromptTickInjectorTest {
	private static final String OWNER = "net/forbric/kernel/runtime/KernelCompatibilityPrompts";

	@Test void installsOneClientTickCallbackAndIsIdempotent() {
		ClassWriter writer = new ClassWriter(0);
		writer.visit(Opcodes.V21, Opcodes.ACC_PUBLIC, "net/minecraft/client/Minecraft", null, "java/lang/Object", null);
		var tick = writer.visitMethod(Opcodes.ACC_PUBLIC, "tick", "()V", null, null);
		tick.visitCode(); tick.visitInsn(Opcodes.RETURN); tick.visitMaxs(0, 1); tick.visitEnd(); writer.visitEnd();
		CompatibilityPromptTickInjector injector = new CompatibilityPromptTickInjector();
		byte[] out = injector.transform("net.minecraft.client.Minecraft", writer.toByteArray(), null);
		assertEquals(1, calls(parse(out), OWNER, "tick"));
		assertSame(out, injector.transform("net.minecraft.client.Minecraft", out, null));
		assertSame(out, injector.transform("net.minecraft.server.MinecraftServer", out, null));
	}

	@Test void bootChecksAfterItsEvidenceAndResetsBeforeReadingMods() throws Exception {
		ClassNode boot = parse(Files.readAllBytes(Path.of("build/classes/java/main/net/forbric/kernel/boot/KernelBoot.class")));
		MethodNode launch = boot.methods.stream().filter(m -> m.name.equals("launch")).findFirst().orElseThrow();
		int reset = -1, report = -1, decision = -1, step = 0;
		for (AbstractInsnNode instruction : launch.instructions) {
			if (instruction instanceof MethodInsnNode call) {
				if (call.owner.equals("net/forbric/api/CompatibilityFindings") && call.name.equals("reset")) reset = step;
				// The pre-launch boundary writes the evidence (settle, observe, machine report, queue) without claiming
				// that loading finished; KernelLoadReportTest pins that it never calls the end-of-loading write().
				if (call.owner.equals("net/forbric/kernel/boot/KernelLoadReport") && call.name.equals("writeEvidence")) report = step;
				if (call.owner.equals("net/forbric/kernel/ui/CompatibilityDecision") && call.name.equals("requireContinuation")) decision = step;
			}
			step++;
		}
		assertTrue(reset >= 0 && report > reset && decision > report, "collect and settle before asking the player");
		assertEquals(1, calls(boot, "net/forbric/kernel/mixin/MixinCompatibility", "reset"));
		assertTrue(net.forbric.kernel.boot.KernelRuntimeClasses.all().containsKey(OWNER.replace('/', '.')));
	}

	/**
	 * The launch's first decision moves a question no window could ask into the game even when the launcher asked for a
	 * world at once -- only because the game's quick play will wait for it. The boot tells the decision whether it will,
	 * by the transformer's own test, before it decides.
	 */
	@Test void bootLooksWhetherTheQuickPlayCanWaitBeforeItDecides() throws Exception {
		ClassNode boot = parse(Files.readAllBytes(Path.of("build/classes/java/main/net/forbric/kernel/boot/KernelBoot.class")));
		MethodNode launch = boot.methods.stream().filter(m -> m.name.equals("launch")).findFirst().orElseThrow();
		int looked = -1, noted = -1, decision = -1, step = 0;
		for (AbstractInsnNode instruction : launch.instructions) {
			if (instruction instanceof MethodInsnNode call) {
				if (call.owner.equals(Type.getInternalName(CompatibilityPromptTickInjector.class)) && call.name.equals("holdsQuickPlay")) looked = step;
				if (call.owner.equals("net/forbric/kernel/ui/CompatibilityDecision") && call.name.equals("noteQuickPlayWaits")) noted = step;
				if (call.owner.equals("net/forbric/kernel/ui/CompatibilityDecision") && call.name.equals("requireContinuation")) decision = step;
			}
			step++;
		}
		assertTrue(looked >= 0 && noted > looked && decision > noted, "looked " + looked + ", noted " + noted + ", decided " + decision);
	}

	@Test void gameUiCallsExistOnTheActualMinecraft262Base() throws Exception {
		Path game = TestFixtures.stagedBase();
		TestFixtures.requireFile(Fixture.STAGED, game, "staged game absent");
		try (ZipFile zip = new ZipFile(game.toFile())) {
			ClassNode minecraft = parse(zip.getInputStream(zip.getEntry("net/minecraft/client/Minecraft.class")).readAllBytes());
			for (String method : java.util.List.of("disconnectWithSavingScreen", "stop", "tick")) {
				assertTrue(minecraft.methods.stream().anyMatch(m -> m.name.equals(method) && m.desc.equals("()V")), method);
			}
			ClassNode gui = parse(zip.getInputStream(zip.getEntry("net/minecraft/client/gui/Gui.class")).readAllBytes());
			assertTrue(gui.methods.stream().anyMatch(m -> m.name.equals("setScreen") && m.desc.equals("(Lnet/minecraft/client/gui/screens/Screen;)V")));
			ClassNode confirm = parse(zip.getInputStream(zip.getEntry("net/minecraft/client/gui/screens/ConfirmScreen.class")).readAllBytes());
			assertTrue(confirm.methods.stream().anyMatch(m -> m.name.equals("<init>") && m.desc.equals(
					"(Lit/unimi/dsi/fastutil/booleans/BooleanConsumer;Lnet/minecraft/network/chat/Component;Lnet/minecraft/network/chat/Component;Lnet/minecraft/network/chat/Component;Lnet/minecraft/network/chat/Component;)V")));
			// The launcher's quick play: the game's initial screens call the one entry the transformer guards, and the boot's
			// look at the class finds it, so a launch that opens a world at once is asked in the game rather than refused.
			String connect = "(Lnet/minecraft/client/Minecraft;Lnet/minecraft/client/main/GameConfig$QuickPlayVariant;Lcom/mojang/realmsclient/client/RealmsClient;)V";
			assertTrue(gui.methods.stream().anyMatch(m -> java.util.stream.StreamSupport.stream(m.instructions.spliterator(), false)
					.anyMatch(i -> i instanceof MethodInsnNode call && call.getOpcode() == Opcodes.INVOKESTATIC
							&& call.owner.equals("net/minecraft/client/quickplay/QuickPlay") && call.name.equals("connect") && call.desc.equals(connect))),
					"Gui starts the launcher's quick play through QuickPlay.connect");
			byte[] quickPlay = zip.getInputStream(zip.getEntry("net/minecraft/client/quickplay/QuickPlay.class")).readAllBytes();
			assertTrue(CompatibilityPromptTickInjector.holdsQuickPlay(parse(quickPlay)));
			byte[] held = new CompatibilityPromptTickInjector().transform(CompatibilityPromptTickInjector.QUICK_PLAY, quickPlay, null);
			assertNotSame(quickPlay, held);
			assertEquals(1, calls(parse(held), OWNER, "connectWhenAnswered"));
		}
	}

	private static ClassNode parse(byte[] bytes) {
		ClassNode node = new ClassNode(); new ClassReader(bytes).accept(node, 0); return node;
	}
	private static int calls(ClassNode node, String owner, String name) {
		int count = 0;
		for (MethodNode method : node.methods) for (AbstractInsnNode instruction : method.instructions) {
			if (instruction instanceof MethodInsnNode call && call.owner.equals(owner) && call.name.equals(name)) count++;
		}
		return count;
	}
}
