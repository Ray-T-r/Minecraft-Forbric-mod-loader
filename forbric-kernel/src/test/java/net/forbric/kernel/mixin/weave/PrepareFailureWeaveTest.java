package net.forbric.kernel.mixin.weave;

import static org.junit.jupiter.api.Assertions.*;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import net.fabricmc.api.EnvType;
import net.forbric.api.Ecosystem;

/**
 * A mixin in a relaxed ({@code required=false}) config whose prepare/validation fails (superclass not in the target's
 * hierarchy, the exact structural shape of asyncparticles' generated mixin) is swallowed by {@code MixinConfig} without
 * invoking {@code IMixinErrorHandler}. The ledger must still record a {@code CONFIRMED} finding for it while leaving a
 * healthy sibling mixin and a plugin-declined mixin clean.
 */
class PrepareFailureWeaveTest {
	private static final String CONFIG = "prepfail.mixins.json";
	private static final String MOD = "prepfail";
	private static final String BAD_MIXIN = "fixture.prepfail.mixin.BadParentMixin";
	private static final String GOOD_MIXIN = "fixture.prepfail.mixin.GoodMixin";
	private static final String DECLINED_MIXIN = "fixture.prepfail.mixin.DeclinedMixin";

	@TempDir static Path work;
	private static WeaveHarness.Result run;

	@BeforeAll static void weave() throws Exception {
		Path src = Files.createDirectories(work.resolve("src"));
		Path target = write(src, "fixture/prepfail/Target.java", """
				package fixture.prepfail;
				public class Target {
					public String run() {
						return "base";
					}
				}
				""");
		Path other = write(src, "fixture/prepfail/Other.java", """
				package fixture.prepfail;
				public class Other {
				}
				""");
		Path unrelatedMixin = write(src, "fixture/prepfail/mixin/UnrelatedParentMixin.java", """
				package fixture.prepfail.mixin;
				import org.spongepowered.asm.mixin.Mixin;
				import fixture.prepfail.Other;
				@Mixin(Other.class)
				public class UnrelatedParentMixin {
				}
				""");
		Path badMixin = write(src, "fixture/prepfail/mixin/BadParentMixin.java", """
				package fixture.prepfail.mixin;
				import org.spongepowered.asm.mixin.Mixin;
				import org.spongepowered.asm.mixin.injection.At;
				import org.spongepowered.asm.mixin.injection.Inject;
				import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;
				import fixture.prepfail.Target;
				@Mixin(Target.class)
				public class BadParentMixin extends UnrelatedParentMixin {
					@Inject(method = "run", at = @At("HEAD"))
					private void onRun(CallbackInfoReturnable<String> cir) {
					}
				}
				""");
		Path goodMixin = write(src, "fixture/prepfail/mixin/GoodMixin.java", """
				package fixture.prepfail.mixin;
				import org.spongepowered.asm.mixin.Mixin;
				import org.spongepowered.asm.mixin.injection.At;
				import org.spongepowered.asm.mixin.injection.Inject;
				import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;
				import fixture.prepfail.Target;
				@Mixin(Target.class)
				public class GoodMixin {
					@Inject(method = "run", at = @At("HEAD"))
					private void onGood(CallbackInfoReturnable<String> cir) {
						System.out.println("[PrepFail] good mixin ran");
					}
				}
				""");
		Path declinedMixin = write(src, "fixture/prepfail/mixin/DeclinedMixin.java", """
				package fixture.prepfail.mixin;
				import org.spongepowered.asm.mixin.Mixin;
				import org.spongepowered.asm.mixin.injection.At;
				import org.spongepowered.asm.mixin.injection.Inject;
				import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;
				import fixture.prepfail.Target;
				@Mixin(Target.class)
				public class DeclinedMixin {
					@Inject(method = "run", at = @At("HEAD"))
					private void onDeclined(CallbackInfoReturnable<String> cir) {
					}
				}
				""");
		Path plugin = write(src, "fixture/prepfail/mixin/PrepFailPlugin.java", """
				package fixture.prepfail.mixin;
				import java.util.List;
				import java.util.Set;
				import org.objectweb.asm.tree.ClassNode;
				import org.spongepowered.asm.mixin.extensibility.IMixinConfigPlugin;
				import org.spongepowered.asm.mixin.extensibility.IMixinInfo;
				public class PrepFailPlugin implements IMixinConfigPlugin {
					@Override public void onLoad(String mixinPackage) {}
					@Override public String getRefMapperConfig() { return null; }
					@Override public boolean shouldApplyMixin(String targetClassName, String mixinClassName) {
						return !mixinClassName.endsWith(".DeclinedMixin");
					}
					@Override public void acceptTargets(Set<String> myTargets, Set<String> otherTargets) {}
					@Override public List<String> getMixins() { return null; }
					@Override public void preApply(String targetClassName, ClassNode targetClass, String mixinClassName, IMixinInfo mixinInfo) {}
					@Override public void postApply(String targetClassName, ClassNode targetClass, String mixinClassName, IMixinInfo mixinInfo) {}
				}
				""");
		Path config = work.resolve(CONFIG);
		Files.writeString(config, """
				{
				  "required": false,
				  "minVersion": "0.8",
				  "package": "fixture.prepfail.mixin",
				  "plugin": "fixture.prepfail.mixin.PrepFailPlugin",
				  "mixins": [
				    "UnrelatedParentMixin",
				    "BadParentMixin",
				    "GoodMixin",
				    "DeclinedMixin"
				  ],
				  "injectors": { "defaultRequire": 1 }
				}
				""", StandardCharsets.UTF_8);
		Path fixture = WeaveHarness.fixture(work, "prepfail",
				List.of(target, other, unrelatedMixin, badMixin, goodMixin, declinedMixin, plugin),
				Map.of(CONFIG, config));
		run = WeaveHarness.run(work, "prepfail", fixture, CONFIG, MOD, Ecosystem.FABRIC, EnvType.SERVER,
				"fixture.prepfail.Target", "run", Map.of());
	}

	@Test void prepareFailureInRelaxedConfigIsRecordedAsConfirmedFinding() {
		assertTrue(run.printed("[PrepFail] good mixin ran"), "premise: healthy sibling still ran\n" + run.describe());
		assertTrue(run.printed("was not found in the hierarchy of target class"),
				"premise: Mixin rejected BadParentMixin during prepare/validate\n" + run.describe());
		String expectedId = "mixin:" + CONFIG + ":" + BAD_MIXIN;
		List<WeaveHarness.Finding> bad = run.findings().stream()
				.filter(f -> f.id().equals(expectedId))
				.toList();
		assertEquals(1, bad.size(), "prepare failure must be recorded under " + expectedId + "; got " + run.findings() + "\n" + run.describe());
		assertEquals("CONFIRMED", bad.getFirst().confidence(), bad.toString());
		assertEquals(MOD, bad.getFirst().modId(), bad.toString());
		assertTrue(bad.getFirst().detail().contains("InvalidMixinException"), bad.getFirst().detail());
	}

	@Test void healthySiblingAndPluginDeclinedMixinProduceNoPrepareFailureFinding() {
		assertTrue(run.findings().stream().noneMatch(f -> f.id().equals("mixin:" + CONFIG + ":" + GOOD_MIXIN)),
				"healthy sibling must not be flagged: " + run.findings());
		assertTrue(run.findings().stream().noneMatch(f -> f.id().equals("mixin:" + CONFIG + ":" + DECLINED_MIXIN)),
				"plugin-declined mixin must not be flagged as a prepare failure: " + run.findings());
	}

	private static Path write(Path root, String relative, String content) throws Exception {
		Path file = root.resolve(relative);
		Files.createDirectories(file.getParent());
		Files.writeString(file, content, StandardCharsets.UTF_8);
		return file;
	}
}
