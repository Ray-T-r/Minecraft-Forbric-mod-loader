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

package net.forbric.kernel.mixin;

import static org.junit.jupiter.api.Assertions.assertEquals;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.function.Function;

import net.forbric.api.Ecosystem;
import net.forbric.kernel.TestFixtures;
import net.forbric.kernel.TestFixtures.Fixture;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.objectweb.asm.Opcodes;
import org.objectweb.asm.tree.AnnotationNode;
import org.objectweb.asm.tree.ClassNode;
import org.objectweb.asm.tree.MethodNode;

/**
 * Released mixins aimed at anonymous classes the staged base numbers differently, judged and moved against that base.
 *
 * <p>The mixins are Polymer's, as better_leads 1.2.2 bundles polymer-core 0.17.1. {@code ItemStackPacketCodecMixin} was
 * compiled against vanilla's {@code ItemStack$1}, the optional item codec: a {@code @ModifyArg} on its second
 * {@code StreamCodec.encode} call and a {@code @ModifyReturnValue} on its second return. On this base that codec is
 * {@code $2}, and {@code $1} is the non-empty wrapper, with one call and one return — the same erased methods.
 */
class MixinAnonymousRetargetStagedTest {
	private static final Path BETTER_LEADS = Path.of(System.getProperty("user.dir"), "build", "compat-inputs", "mix80", "mods",
			"better_leads-1.2.2+26.2.jar");
	private static final String CODEC_MIXIN = "eu/pb4/polymer/core/mixin/item/packet/ItemStackPacketCodecMixin";
	private static final String EMPTY_MIXIN = "eu/pb4/polymer/core/mixin/other/ByteBufCodecsHolderSetMixin";

	@AfterEach
	void forgetEcosystems() {
		MixinStubRebind.forget();
	}

	@Test
	void polymersItemCodecMixinFitsTheCodecItWasCompiledAgainstAndIsMovedThere() throws Exception {
		Function<String, byte[]> base = MixinFitStagedTest.rawResolver();
		byte[] bytes = polymer(CODEC_MIXIN);
		MixinStubRebind.noteEcosystem(CODEC_MIXIN, Ecosystem.FABRIC);

		MixinFit.Result fit = MixinFit.evaluate(bytes, base);
		assertEquals(MixinFit.Verdict.FIT, fit.verdict(), fit.unresolved().toString());

		ClassNode mixin = MixinFit.parse(bytes);
		int moved = MixinAnonymousRetarget.retarget(mixin, name -> base.apply(name.replace('.', '/') + ".class") != null);

		// Where it is applied, every injector finds its point: the second encode call and the second return are there,
		// as they are in vanilla's $1 on Fabric. On the wrapper this base compiled at $1 neither is.
		ClassNode applied = MixinFit.parse(base.apply(targetsOf(mixin).get(0) + ".class"));
		List<String> missing = new ArrayList<>();
		int injectors = 0;
		for (MethodNode handler : mixin.methods) {
			AnnotationNode injector = MixinFit.injectorOf(handler);
			if (injector == null || !(value(injector, "method") instanceof List<?> selectors)) continue;
			injectors++;
			String selector = (String) selectors.get(0);
			MethodNode bound = applied.methods.stream()
					.filter(m -> selector.equals(m.name + m.desc) && (m.access & Opcodes.ACC_BRIDGE) == 0).findFirst().orElse(null);
			if (!MixinFit.findsAPoint(injector, bound)) missing.add(handler.name + " in " + selector);
		}
		assertEquals(3, injectors, "the released mixin's three injectors");
		assertEquals(List.of(), missing, "injectors with no point where the mixin is applied");
		assertEquals(1, moved);
		assertEquals(List.of("net/minecraft/world/item/ItemStack$2"), targetsOf(mixin));
	}

	private static Object value(AnnotationNode annotation, String key) {
		if (annotation.values == null) return null;
		for (int i = 0; i + 1 < annotation.values.size(); i += 2) if (key.equals(annotation.values.get(i))) return annotation.values.get(i + 1);
		return null;
	}

	/** Only its constructor: nothing lands anywhere, so nothing is reported about where. */
	@Test
	void polymersEmptyHolderSetMixinFits() throws Exception {
		Function<String, byte[]> base = MixinFitStagedTest.rawResolver();
		byte[] bytes = polymer(EMPTY_MIXIN);
		MixinStubRebind.noteEcosystem(EMPTY_MIXIN, Ecosystem.FABRIC);

		MixinFit.Result fit = MixinFit.evaluate(bytes, base);
		assertEquals(MixinFit.Verdict.FIT, fit.verdict(), fit.unresolved().toString());
	}

	private static byte[] polymer(String mixin) throws Exception {
		TestFixtures.requireFile(Fixture.THIRD_PARTY, BETTER_LEADS, "better_leads 1.2.2 absent");
		byte[] bytes = MixinFitStagedTest.readFromNestedJar(BETTER_LEADS, "polymer-core-", mixin + ".class");
		TestFixtures.require(Fixture.THIRD_PARTY, bytes != null, mixin + " absent from the nested polymer-core of " + BETTER_LEADS);
		return bytes;
	}

	@SuppressWarnings("unchecked")
	private static List<String> targetsOf(ClassNode mixin) {
		for (AnnotationNode annotation : mixin.invisibleAnnotations) {
			if (!"Lorg/spongepowered/asm/mixin/Mixin;".equals(annotation.desc)) continue;
			for (int i = 0; i + 1 < annotation.values.size(); i += 2) {
				if ("targets".equals(annotation.values.get(i))) return (List<String>) annotation.values.get(i + 1);
			}
		}
		return List.of();
	}
}
