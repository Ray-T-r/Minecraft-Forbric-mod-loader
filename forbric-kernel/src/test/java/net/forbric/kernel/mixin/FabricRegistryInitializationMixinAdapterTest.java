package net.forbric.kernel.mixin;
import static org.junit.jupiter.api.Assertions.*;
import java.nio.file.*;
import java.util.List;
import java.util.zip.ZipFile;
import net.forbric.kernel.TestFixtures;
import net.forbric.kernel.TestFixtures.Fixture;
import net.forbric.kernel.transform.LifecycleHookInjector;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.parallel.ResourceLock;
import org.objectweb.asm.Opcodes;
import org.objectweb.asm.Type;
import org.objectweb.asm.tree.*;
import org.objectweb.asm.tree.analysis.*;

@ResourceLock("system-properties")
class FabricRegistryInitializationMixinAdapterTest {
	private static final String START_SERVER =
			"Lnet/fabricmc/loader/impl/game/minecraft/Hooks;startServer(Ljava/io/File;Ljava/lang/Object;)V";

	@AfterEach
	void clear() {
		System.clearProperty(LifecycleHookInjector.FABRIC_HOOKS_SWITCH);
	}
	private ClassNode mixin(String suffix) throws Exception {
		Path path=Path.of("build/compat-inputs/player-loading/api/fabric-registry-sync-v0-7.1.1+c7bd5b8e9e.jar");TestFixtures.require(Fixture.THIRD_PARTY,Files.isRegularFile(path),path+" absent");
		try(ZipFile zip=new ZipFile(path.toFile())){return MixinFit.parse(zip.getInputStream(zip.getEntry("net/fabricmc/fabric/mixin/registry/sync/"+suffix+".class")).readAllBytes());}
	}
	@Test void bootstrapKeepsEveryNativeTrackerButDoesNotRedirectTheFreeze() throws Exception {
		ClassNode mixin=mixin("BootstrapMixin");
		String before=MixinInstructionFingerprint.hash(StagedFabricMixinFixture.method(mixin,"afterInitialize"));
		assertEquals(1,FabricRegistryInitializationMixinAdapter.adapt(mixin));
		assertEquals(before,MixinInstructionFingerprint.hash(StagedFabricMixinFixture.method(mixin,"afterInitialize")));
		assertEquals("TAIL",MixinFit.value(StagedFabricMixinFixture.at(mixin,"afterInitialize"),"value"));
		assertNull(MixinFit.injectorOf(StagedFabricMixinFixture.method(mixin,"delayRegistryFreeze")));
		assertEquals(0,FabricRegistryInitializationMixinAdapter.adapt(mixin));
	}
	@Test void clientAndServerRetainPostFreezeWorkAndClientUnmap() throws Exception {
		for(String name:new String[]{"MainMixin","client/MinecraftMixin"}){
			ClassNode mixin=mixin(name);assertEquals(1,FabricRegistryInitializationMixinAdapter.adapt(mixin));
			MethodNode after=StagedFabricMixinFixture.method(mixin,"afterModInit");boolean tracker=false;
			for(var i:after.instructions)if(i instanceof MethodInsnNode c){assertFalse(c.name.equals("bootStrap"));tracker|=c.name.equals("postFreeze");}
			assertTrue(tracker);new Analyzer<>(new BasicVerifier()).analyze(mixin.name,after);
			if(name.startsWith("client"))assertNotNull(MixinFit.injectorOf(StagedFabricMixinFixture.method(mixin,"disconnectAfter")));
			else {
				AnnotationNode at = StagedFabricMixinFixture.at(mixin, "afterModInit");
				assertEquals("INVOKE", MixinFit.value(at, "value"));
				assertEquals(START_SERVER, MixinFit.value(at, "target"));
				assertArrayEquals(new String[] { "Lorg/spongepowered/asm/mixin/injection/At$Shift;", "AFTER" },
						(String[]) MixinFit.value(at, "shift"));
			}
			assertEquals(0,FabricRegistryInitializationMixinAdapter.adapt(mixin));
		}
	}

	@Test void serverPostFreezeMovesAfterHooksStartServerAndRespectsFabricHooksOff() {
		ClassNode on = syntheticServerPostFreezeMixin();
		assertEquals(1, FabricRegistryInitializationMixinAdapter.adapt(on));
		AnnotationNode atOn = StagedFabricMixinFixture.at(on, "afterModInit");
		assertEquals("INVOKE", MixinFit.value(atOn, "value"));
		assertEquals(START_SERVER, MixinFit.value(atOn, "target"));
		assertArrayEquals(new String[] { "Lorg/spongepowered/asm/mixin/injection/At$Shift;", "AFTER" },
				(String[]) MixinFit.value(atOn, "shift"));

		System.setProperty(LifecycleHookInjector.FABRIC_HOOKS_SWITCH, "off");
		ClassNode off = syntheticServerPostFreezeMixin();
		assertEquals(1, FabricRegistryInitializationMixinAdapter.adapt(off));
		AnnotationNode atOff = StagedFabricMixinFixture.at(off, "afterModInit");
		assertEquals("INVOKE", MixinFit.value(atOff, "value"));
		assertEquals("Lnet/minecraft/util/Util;startTimerHackThread()V", MixinFit.value(atOff, "target"));
		assertNull(MixinFit.value(atOff, "shift"));

		System.clearProperty(LifecycleHookInjector.FABRIC_HOOKS_SWITCH);
		ClassNode noMarkerMain = syntheticServerMain(false);
		ClassNode kept = syntheticServerPostFreezeMixin();
		assertEquals(1, FabricRegistryInitializationMixinAdapter.adapt(kept, name -> "net/minecraft/server/Main".equals(name) ? noMarkerMain : null));
		assertEquals("Lnet/minecraft/util/Util;startTimerHackThread()V",
				MixinFit.value(StagedFabricMixinFixture.at(kept, "afterModInit"), "target"),
				"must keep original @At when target Main code carries no Hooks.startServer marker");

		ClassNode hookedMain = syntheticServerMain(true);
		ClassNode moved = syntheticServerPostFreezeMixin();
		assertEquals(1, FabricRegistryInitializationMixinAdapter.adapt(moved, name -> "net/minecraft/server/Main".equals(name) ? hookedMain : null));
		assertEquals(START_SERVER, MixinFit.value(StagedFabricMixinFixture.at(moved, "afterModInit"), "target"),
				"must retarget @At after Hooks.startServer when target Main carries the marker");
	}

	private static ClassNode syntheticServerMain(boolean withHooksStartServer) {
		ClassNode main = new ClassNode();
		main.visit(Opcodes.V21, Opcodes.ACC_PUBLIC, "net/minecraft/server/Main", null, "java/lang/Object", null);
		MethodNode m = new MethodNode(Opcodes.ACC_PUBLIC | Opcodes.ACC_STATIC, "main", "([Ljava/lang/String;)V", null, null);
		m.instructions.add(new MethodInsnNode(Opcodes.INVOKESTATIC, "net/minecraft/util/Util", "startTimerHackThread", "()V", false));
		if (withHooksStartServer) {
			m.instructions.add(new InsnNode(Opcodes.ACONST_NULL));
			m.instructions.add(new InsnNode(Opcodes.ACONST_NULL));
			m.instructions.add(new MethodInsnNode(Opcodes.INVOKESTATIC,
					LifecycleHookInjector.FABRIC_HOOKS, "startServer", LifecycleHookInjector.FABRIC_HOOK_DESC, false));
		}
		m.instructions.add(new InsnNode(Opcodes.RETURN));
		main.methods.add(m);
		return main;
	}

	private static ClassNode syntheticServerPostFreezeMixin() {
		ClassNode node = new ClassNode();
		node.visit(Opcodes.V21, Opcodes.ACC_PUBLIC, "example/mixin/ServerMainMixin", null, "java/lang/Object", null);
		AnnotationNode mixinAnn = new AnnotationNode("Lorg/spongepowered/asm/mixin/Mixin;");
		mixinAnn.values = new java.util.ArrayList<>(List.of("value", List.of(Type.getObjectType("net/minecraft/server/Main"))));
		node.invisibleAnnotations = new java.util.ArrayList<>(List.of(mixinAnn));
		MethodNode m = new MethodNode(Opcodes.ACC_PRIVATE | Opcodes.ACC_STATIC, "afterModInit",
				"(Lorg/spongepowered/asm/mixin/injection/callback/CallbackInfo;)V", null, null);
		AnnotationNode at = new AnnotationNode("Lorg/spongepowered/asm/mixin/injection/At;");
		at.values = new java.util.ArrayList<>(List.of("value", "INVOKE", "target", "Lnet/minecraft/util/Util;startTimerHackThread()V"));
		AnnotationNode inject = new AnnotationNode("Lorg/spongepowered/asm/mixin/injection/Inject;");
		inject.values = new java.util.ArrayList<>(List.of("method", List.of("main([Ljava/lang/String;)V"), "at", List.of(at)));
		m.visibleAnnotations = new java.util.ArrayList<>(List.of(inject));
		m.instructions.add(new MethodInsnNode(Opcodes.INVOKESTATIC, "net/minecraft/core/registries/BuiltInRegistries", "bootStrap", "()V", false));
		m.instructions.add(new MethodInsnNode(Opcodes.INVOKESTATIC, "example/Tracker", "postFreeze", "()V", false));
		m.instructions.add(new InsnNode(Opcodes.RETURN));
		node.methods.add(m);
		return node;
	}
}
