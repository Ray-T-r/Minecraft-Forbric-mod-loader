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
import static org.junit.jupiter.api.Assertions.assertNull;

import java.util.ArrayList;
import java.util.List;

import net.forbric.api.Ecosystem;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.objectweb.asm.Opcodes;
import org.objectweb.asm.tree.AnnotationNode;
import org.objectweb.asm.tree.ClassNode;

/**
 * Holds the anonymous-class retarget to "only where the table is unambiguous".
 *
 * <p>Polymer is the case that paid for it. Its {@code ByteBufCodecsHolderMixin} targets
 * {@code ByteBufCodecs$30}, which on this base is a carrier's codec — vanilla's body, the one the mixin was
 * compiled against, is at {@code $32}. Left alone the mixin was auto-suppressed as UNFIT, Polymer's payload
 * plumbing went with it, and the client was disconnected at world join on a Netty stack that named neither the
 * class number nor the merge.
 *
 * <p>The refusals are the half worth pinning: a name with two possible homes must not be moved, because a wrong
 * home applies cleanly to unrelated code and reports nothing at all.
 */
class MixinAnonymousRetargetTest {
	private static final String PRESENT_EVERYWHERE = "net.minecraft.network.codec.ByteBufCodecs$32";

	@AfterEach
	void forgetEcosystems() {
		MixinStubRebind.forget();
	}

	/**
	 * ItemStack's two codecs swapped numbers on this base: vanilla's {@code $1}, the optional codec written in
	 * {@code createOptionalStreamCodec} around the {@code patchCodec} it captures, is at {@code $2}, and the non-empty
	 * wrapper vanilla compiled at {@code $2} is at {@code $1}. The same erased methods, so only that tells them apart.
	 */
	@Test
	void aSwappedPairIsMovedEachToTheOthersNumber() {
		ClassNode optional = mixinTargeting("net/minecraft/world/item/ItemStack$1", Ecosystem.FABRIC);
		assertEquals(1, MixinAnonymousRetarget.retarget(optional, name -> true));
		assertEquals(List.of("net/minecraft/world/item/ItemStack$2"), targetsOf(optional));

		ClassNode wrapper = mixinTargeting("net/minecraft/world/item/ItemStack$2", Ecosystem.FABRIC);
		assertEquals(1, MixinAnonymousRetarget.retarget(wrapper, name -> true));
		assertEquals(List.of("net/minecraft/world/item/ItemStack$1"), targetsOf(wrapper));
	}

	/**
	 * {@code $28} is {@code idMapper}'s codec, capturing {@code byId} and {@code toId}; {@code $29} and {@code $30} both
	 * have its erased methods, and only {@code $30} was written in {@code idMapper} with those captures.
	 */
	@Test
	void aCodecItsMethodsAloneCannotPlaceIsMovedByWhereItWasWritten() {
		ClassNode mixin = mixinTargeting("net/minecraft/network/codec/ByteBufCodecs$28", Ecosystem.FABRIC);

		assertEquals(1, MixinAnonymousRetarget.retarget(mixin, name -> true));
		assertEquals(List.of("net/minecraft/network/codec/ByteBufCodecs$30"), targetsOf(mixin));
	}

	/**
	 * A NeoForge mod's mixin was compiled against this base, NeoForge's own game: its {@code ByteBufCodecs$30} is this
	 * base's {@code $30}, the class it means. Moving it to where VANILLA's {@code $30} went would put it on another codec.
	 */
	@Test
	void aMixinCompiledAgainstThisBaseKeepsItsNumber() {
		ClassNode mixin = mixinTargeting("net/minecraft/network/codec/ByteBufCodecs$30", Ecosystem.NEOFORGE);

		assertEquals(0, MixinAnonymousRetarget.retarget(mixin, name -> true));
		assertEquals(List.of("net/minecraft/network/codec/ByteBufCodecs$30"), targetsOf(mixin));
	}

	/** Which numbering a mixin was compiled against is not known when its mod is not: a wrong home is worse than none. */
	@Test
	void aMixinOfNoKnownEcosystemIsNotMoved() {
		ClassNode mixin = mixinTargeting("net/minecraft/network/codec/ByteBufCodecs$30", null);

		assertEquals(0, MixinAnonymousRetarget.retarget(mixin, name -> true));
		assertEquals(List.of("net/minecraft/network/codec/ByteBufCodecs$30"), targetsOf(mixin));
	}

	@Test
	void aTargetWithOneHomeIsMovedThere() {
		ClassNode mixin = mixinTargeting("net/minecraft/network/codec/ByteBufCodecs$30");

		assertEquals(1, MixinAnonymousRetarget.retarget(mixin, name -> true));
		assertEquals(List.of("net/minecraft/network/codec/ByteBufCodecs$32"), targetsOf(mixin));
	}

	/**
	 * A body javac compiled twice, which nothing it recorded tells apart, has two homes; either choice would be a coin
	 * flip. No row of this base's table is like that any more — {@code $28} once was, before where a class was written
	 * and what it captures were part of its identity — so the rule is held on a row of its own.
	 */
	@Test
	void aTargetWithTwoHomesIsLeftWhereItIs() {
		assertNull(MixinAnonymousRetarget.onlyHome(List.of("a/Outer$2", "a/Outer$3"), name -> true));
		assertEquals("a/Outer$2", MixinAnonymousRetarget.onlyHome(List.of("a/Outer$2"), name -> true));
		assertNull(MixinAnonymousRetarget.onlyHome(null, name -> true));
	}

	/** A home this base does not carry is never written in — the rule can only move to a class that is here. */
	@Test
	void aHomeThatIsNotOnThisBaseIsNeverInvented() {
		ClassNode mixin = mixinTargeting("net/minecraft/network/codec/ByteBufCodecs$30");

		assertEquals(0, MixinAnonymousRetarget.retarget(mixin, name -> false));
		assertEquals(List.of("net/minecraft/network/codec/ByteBufCodecs$30"), targetsOf(mixin));
	}

	@Test
	void anUndriftedTargetIsUntouched() {
		ClassNode mixin = mixinTargeting("net/minecraft/client/Minecraft");

		assertEquals(0, MixinAnonymousRetarget.retarget(mixin, name -> true));
		assertEquals(List.of("net/minecraft/client/Minecraft"), targetsOf(mixin));
	}

	@Test
	void theSwitchLeavesEveryTargetAsCompiled() {
		String previous = System.getProperty(MixinAnonymousRetarget.PROPERTY);
		System.setProperty(MixinAnonymousRetarget.PROPERTY, "off");
		try {
			ClassNode mixin = mixinTargeting("net/minecraft/network/codec/ByteBufCodecs$30");
			assertEquals(0, MixinAnonymousRetarget.retarget(mixin, name -> true));
			assertNull(MixinAnonymousRetarget.home("com/example/SomeMixin", "net/minecraft/network/codec/ByteBufCodecs$30", name -> true));
		} finally {
			if (previous == null) System.clearProperty(MixinAnonymousRetarget.PROPERTY);
			else System.setProperty(MixinAnonymousRetarget.PROPERTY, previous);
		}
	}

	/** The resolver {@link MixinFit} shares, so the verdict and the rewrite cannot disagree. */
	@Test
	void theHomeResolverAnswersTheSameQuestionTheRewriteAsks() {
		MixinStubRebind.noteEcosystem("com/example/FabricMixin", Ecosystem.FABRIC);
		MixinStubRebind.noteEcosystem("com/example/NeoForgeMixin", Ecosystem.NEOFORGE);
		assertEquals(PRESENT_EVERYWHERE.replace('.', '/'),
				MixinAnonymousRetarget.home("com/example/FabricMixin", "net/minecraft/network/codec/ByteBufCodecs$30", name -> true));
		assertEquals("net/minecraft/world/item/ItemStack$2",
				MixinAnonymousRetarget.home("com/example/FabricMixin", "net/minecraft/world/item/ItemStack$1", name -> true));
		assertNull(MixinAnonymousRetarget.home("com/example/NeoForgeMixin", "net/minecraft/network/codec/ByteBufCodecs$30", name -> true));
		assertNull(MixinAnonymousRetarget.home("com/example/UnknownMixin", "net/minecraft/network/codec/ByteBufCodecs$30", name -> true));
		assertNull(MixinAnonymousRetarget.home("com/example/FabricMixin", "net/minecraft/client/gui/components/ChatComponent$1", name -> true));
	}

	/**
	 * After a Fabric mixin moves from vanilla's {@code ItemStack$1} to this base's {@code ItemStack$2}, any downstream
	 * adapter asking how vanilla compiled {@code ItemStack$2} must get vanilla's {@code $1}, not vanilla's {@code $2}.
	 */
	@Test
	void nativeOwnerMapsAMovedBaseTargetBackToItsVanillaNameOnlyForFabric() {
		MixinStubRebind.noteEcosystem("com/example/FabricMixin", Ecosystem.FABRIC);
		MixinStubRebind.noteEcosystem("com/example/NeoForgeMixin", Ecosystem.NEOFORGE);
		assertEquals("net/minecraft/world/item/ItemStack$1",
				MixinAnonymousRetarget.nativeOwner("com/example/FabricMixin", "net/minecraft/world/item/ItemStack$2"));
		assertEquals("net/minecraft/network/codec/ByteBufCodecs$28",
				MixinAnonymousRetarget.nativeOwner("com/example/FabricMixin", "net/minecraft/network/codec/ByteBufCodecs$30"));
		assertEquals("net/minecraft/world/item/ItemStack$2",
				MixinAnonymousRetarget.nativeOwner("com/example/NeoForgeMixin", "net/minecraft/world/item/ItemStack$2"));
		assertEquals("net/minecraft/world/item/ItemStack$2",
				MixinAnonymousRetarget.nativeOwner("com/example/UnknownMixin", "net/minecraft/world/item/ItemStack$2"));
		assertEquals("net/minecraft/client/Minecraft",
				MixinAnonymousRetarget.nativeOwner("com/example/FabricMixin", "net/minecraft/client/Minecraft"));
	}

	/**
	 * {@link NativeOccurrences#adapt} runs after {@link MixinAnonymousRetarget#retarget}, so it sees the moved base target
	 * ({@code ItemStack$2}). Its native-body presence check must ask {@link NativeGameReferences} under the vanilla name
	 * ({@code ItemStack$1}) for a Fabric mixin — otherwise a relocated class whose new number vanilla does not have would be
	 * skipped — while leaving a NeoForge mixin on its own base number.
	 */
	@Test
	void nativeOccurrencesChecksTheVanillaNameForARetargetedFabricMixin() {
		ClassNode fabric = mixinWithInvoke("com/example/FabricNativeOccMixin", "net/minecraft/world/item/ItemStack$2", Ecosystem.FABRIC);
		ClassNode fabricWritten = mixinWithInvoke("com/example/FabricNativeOccMixin", "net/minecraft/world/item/ItemStack$1", Ecosystem.FABRIC);
		assertEquals(1, NativeOccurrences.adapt(fabric, fabricWritten,
				(eco, owner) -> eco == Ecosystem.FABRIC && "net/minecraft/world/item/ItemStack$1".equals(owner)),
				"must query vanilla ItemStack$1, not base ItemStack$2");

		ClassNode neoforge = mixinWithInvoke("com/example/NeoNativeOccMixin", "net/minecraft/world/item/ItemStack$2", Ecosystem.NEOFORGE);
		ClassNode neoforgeWritten = mixinWithInvoke("com/example/NeoNativeOccMixin", "net/minecraft/world/item/ItemStack$2", Ecosystem.NEOFORGE);
		assertEquals(1, NativeOccurrences.adapt(neoforge, neoforgeWritten,
				(eco, owner) -> eco == Ecosystem.NEOFORGE && "net/minecraft/world/item/ItemStack$2".equals(owner)),
				"NeoForge keeps its own base number");
	}

	private static ClassNode mixinWithInvoke(String mixinName, String target, Ecosystem ecosystem) {
		ClassNode mixin = new ClassNode();
		mixin.name = mixinName;
		mixin.superName = "java/lang/Object";
		MixinStubRebind.noteEcosystem(mixin.name, ecosystem);
		mixin.version = Opcodes.V21;
		AnnotationNode targetAnnotation = new AnnotationNode("Lorg/spongepowered/asm/mixin/Mixin;");
		targetAnnotation.values = new ArrayList<>(List.of("targets", new ArrayList<>(List.of(target))));
		mixin.invisibleAnnotations = new ArrayList<>(List.of(targetAnnotation));
		org.objectweb.asm.tree.MethodNode handler = new org.objectweb.asm.tree.MethodNode(
				Opcodes.ACC_PRIVATE, "onEncode", "(Lorg/spongepowered/asm/mixin/injection/callback/CallbackInfo;)V", null, null);
		AnnotationNode at = new AnnotationNode("Lorg/spongepowered/asm/mixin/injection/At;");
		at.values = new ArrayList<>(List.of("value", "INVOKE", "target", "Lnet/example/Helper;step(Ljava/lang/Object;)Ljava/lang/Object;"));
		AnnotationNode inject = new AnnotationNode("Lorg/spongepowered/asm/mixin/injection/Inject;");
		inject.values = new ArrayList<>(List.of("method", new ArrayList<>(List.of("encode")), "at", new ArrayList<>(List.of(at))));
		handler.visibleAnnotations = new ArrayList<>(List.of(inject));
		mixin.methods.add(handler);
		return mixin;
	}

	private static ClassNode mixinTargeting(String target) {
		return mixinTargeting(target, Ecosystem.FABRIC);
	}

	/** A mixin as a mod of {@code ecosystem} declared it, or one whose mod is not known when that is null. */
	private static ClassNode mixinTargeting(String target, Ecosystem ecosystem) {
		ClassNode mixin = new ClassNode();
		mixin.name = "com/example/SomeMixin";
		MixinStubRebind.noteEcosystem(mixin.name, ecosystem);
		mixin.version = Opcodes.V21;
		AnnotationNode annotation = new AnnotationNode("Lorg/spongepowered/asm/mixin/Mixin;");
		annotation.values = new ArrayList<>(List.of("targets", new ArrayList<>(List.of(target))));
		mixin.invisibleAnnotations = new ArrayList<>(List.of(annotation));
		return mixin;
	}

	@SuppressWarnings("unchecked")
	private static List<String> targetsOf(ClassNode mixin) {
		AnnotationNode annotation = mixin.invisibleAnnotations.get(0);
		for (int i = 0; i + 1 < annotation.values.size(); i += 2) {
			if ("targets".equals(annotation.values.get(i))) return (List<String>) annotation.values.get(i + 1);
		}
		return List.of();
	}
}
