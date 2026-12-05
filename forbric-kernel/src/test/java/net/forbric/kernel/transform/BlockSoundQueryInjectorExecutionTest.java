/* Copyright 2026 The Forbric Project. Licensed under the Apache License, Version 2.0. */
package net.forbric.kernel.transform;

import static org.junit.jupiter.api.Assertions.*;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import net.fabricmc.api.EnvType;
import net.forbric.kernel.interop.BlockSoundCallbackScope;

/**
 * {@link BlockSoundQueryInjector}'s output, run: NeoForge's native step and fall sounds ask Create's sound-group
 * override, carried in {@link BlockSoundCallbackScope}, for the block's sound type; with no scope the block's own sound type
 * is used.
 *
 * <p>The hook is the kernel's real {@code KernelBlockSoundQuery}, compiled from {@code src/runtime/java} against
 * stand-ins for the five game types it names; the stand-in {@code IBlockExtension} keeps the two
 * {@code BlockState.getSoundType(level, pos, entity)} calls the edit keys on.
 *
 * <p>And the playback: NeoForge's methods play the sound on the entity they are handed, where vanilla's entity played it
 * on itself. Routed through the real {@code KernelBlockSoundPlayback}, that playback runs the playback frames opened for
 * THAT entity — none for another entity the block plays for — and plays what they pass on; a playback on anything but the
 * entity parameter is left as it is, while the queries are still routed.
 */
@ExecutesInjector(BlockSoundQueryInjector.class)
class BlockSoundQueryInjectorExecutionTest {
	private static final Path HOOK_SOURCE = Path.of("src/runtime/java/net/forbric/kernel/runtime/KernelBlockSoundQuery.java");
	private static final String EXTENSION = BlockSoundQueryInjector.TARGET;
	private static final String STATE = "net.minecraft.world.level.block.state.BlockState";

	private static final Map<String, String> STAND_INS = Map.of(
			"net.minecraft.world.level.block.SoundType", "package net.minecraft.world.level.block; public record SoundType(String name) { }",
			"net.minecraft.world.level.LevelReader", "package net.minecraft.world.level; public interface LevelReader { }",
			"net.minecraft.core.BlockPos", "package net.minecraft.core; public record BlockPos(int x, int y, int z) { }",
			"net.minecraft.world.entity.Entity", "package net.minecraft.world.entity; public class Entity { }",
			STATE, """
					package net.minecraft.world.level.block.state;

					import net.minecraft.core.BlockPos;
					import net.minecraft.world.entity.Entity;
					import net.minecraft.world.level.LevelReader;
					import net.minecraft.world.level.block.SoundType;

					public class BlockState {
						public SoundType getSoundType(LevelReader level, BlockPos pos, Entity entity) {
							return new SoundType("metal");
						}
					}
					""",
			EXTENSION, """
					package net.neoforged.neoforge.common.extensions;

					import net.minecraft.core.BlockPos;
					import net.minecraft.world.entity.Entity;
					import net.minecraft.world.level.LevelReader;
					import net.minecraft.world.level.block.SoundType;
					import net.minecraft.world.level.block.state.BlockState;

					public interface IBlockExtension {
						default String playStepSound(BlockState state, LevelReader level, BlockPos pos, Entity entity) {
							SoundType sound = state.getSoundType(level, pos, entity);
							return "step " + sound.name();
						}

						default String playFallSound(BlockState state, LevelReader level, BlockPos pos, Entity entity) {
							SoundType sound = state.getSoundType(level, pos, entity);
							return "fall " + sound.name();
						}
					}
					""",
			"fixture.Block", "package fixture; public class Block implements net.neoforged.neoforge.common.extensions.IBlockExtension { }");

	private static List<String> sounds(ClassLoader loader) throws Throwable {
		Object block = InjectorExecution.construct(loader.loadClass("fixture.Block"));
		Object state = InjectorExecution.construct(loader.loadClass(STATE));
		Class<?> levelType = loader.loadClass("net.minecraft.world.level.LevelReader");
		Object level = java.lang.reflect.Proxy.newProxyInstance(loader, new Class<?>[] {levelType}, (proxy, method, args) -> "level");
		Object pos = InjectorExecution.construct(loader.loadClass("net.minecraft.core.BlockPos"), 1, 64, 2);
		Object entity = InjectorExecution.construct(loader.loadClass("net.minecraft.world.entity.Entity"));
		// Default methods: called through the interface, which is where they are declared.
		Class<?>[] parameters = {state.getClass(), levelType, pos.getClass(), entity.getClass()};
		Class<?> extension = loader.loadClass(EXTENSION);
		return List.of(String.valueOf(extension.getMethod("playStepSound", parameters).invoke(block, state, level, pos, entity)),
				String.valueOf(extension.getMethod("playFallSound", parameters).invoke(block, state, level, pos, entity)));
	}

	private static final Path PLAYBACK_SOURCE = Path.of("src/runtime/java/net/forbric/kernel/runtime/KernelBlockSoundPlayback.java");

	/** Stand-ins for the playback: the native methods play on the entity handed in; a passenger plays through the same default. */
	private static Map<String, String> playbackStandIns(String extension) {
		Map<String, String> sources = new HashMap<>(STAND_INS);
		sources.put("net.minecraft.sounds.SoundEvent", "package net.minecraft.sounds; public record SoundEvent(String name) { }");
		sources.put("net.minecraft.world.level.block.SoundType", """
				package net.minecraft.world.level.block;

				import net.minecraft.sounds.SoundEvent;

				public record SoundType(String name) {
					public SoundEvent getStepSound() {
						return new SoundEvent(name + " step");
					}

					public SoundEvent getFallSound() {
						return new SoundEvent(name + " fall");
					}
				}
				""");
		sources.put("net.minecraft.world.entity.Entity", """
				package net.minecraft.world.entity;

				import java.util.ArrayList;
				import java.util.List;
				import net.minecraft.sounds.SoundEvent;

				public class Entity {
					public static final List<String> PLAYED = new ArrayList<>();
					private final String name;

					public Entity(String name) {
						this.name = name;
					}

					public void playSound(SoundEvent sound, float volume, float pitch) {
						PLAYED.add(name + ": " + sound.name() + " " + volume + " " + pitch);
					}
				}
				""");
		sources.put("net.minecraft.world.entity.LivingEntity", """
				package net.minecraft.world.entity;

				public class LivingEntity extends Entity {
					public LivingEntity(String name) {
						super(name);
					}
				}
				""");
		sources.put(EXTENSION, extension);
		sources.put("net/forbric/kernel/runtime/KernelBlockSoundQuery.java", read(HOOK_SOURCE));
		sources.put("net/forbric/kernel/runtime/KernelBlockSoundPlayback.java", read(PLAYBACK_SOURCE));
		return sources;
	}

	private static final String NATIVE_PLAYBACK = """
			package net.neoforged.neoforge.common.extensions;

			import net.minecraft.core.BlockPos;
			import net.minecraft.world.entity.Entity;
			import net.minecraft.world.entity.LivingEntity;
			import net.minecraft.world.level.LevelReader;
			import net.minecraft.world.level.block.SoundType;
			import net.minecraft.world.level.block.state.BlockState;

			public interface IBlockExtension {
				default void playStepSound(BlockState state, LevelReader level, BlockPos pos, Entity entity, float volume, float pitch) {
					SoundType sound = state.getSoundType(level, pos, entity);
					entity.playSound(sound.getStepSound(), volume, pitch);
				}

				default void playFallSound(BlockState state, LevelReader level, BlockPos pos, LivingEntity entity) {
					SoundType sound = state.getSoundType(level, pos, entity);
					entity.playSound(sound.getFallSound(), 0.5F, 0.75F);
				}
			}
			""";

	private static String read(Path source) {
		try {
			return Files.readString(source);
		} catch (java.io.IOException unreadable) {
			throw new java.io.UncheckedIOException(unreadable);
		}
	}

	/** Steps as {@code stepper} and lands as {@code lander} on one block; what the entities played, in order. */
	@SuppressWarnings("unchecked")
	private static List<String> played(ClassLoader loader, Object stepper, Object lander) throws Throwable {
		Object block = InjectorExecution.construct(loader.loadClass("fixture.Block"));
		Object state = InjectorExecution.construct(loader.loadClass(STATE));
		Class<?> levelType = loader.loadClass("net.minecraft.world.level.LevelReader");
		Object level = java.lang.reflect.Proxy.newProxyInstance(loader, new Class<?>[] {levelType}, (proxy, method, args) -> "level");
		Object pos = InjectorExecution.construct(loader.loadClass("net.minecraft.core.BlockPos"), 1, 64, 2);
		Class<?> entity = loader.loadClass("net.minecraft.world.entity.Entity"), living = loader.loadClass("net.minecraft.world.entity.LivingEntity");
		List<String> sounds = (List<String>) InjectorExecution.getStatic(entity, "PLAYED");
		sounds.clear();
		Class<?> extension = loader.loadClass(EXTENSION);
		extension.getMethod("playStepSound", state.getClass(), levelType, pos.getClass(), entity, float.class, float.class).invoke(block, state, level, pos, stepper, 0.15F, 1.0F);
		extension.getMethod("playFallSound", state.getClass(), levelType, pos.getClass(), living).invoke(block, state, level, pos, lander);
		return List.copyOf(sounds);
	}

	@Test void theNativePlaybackPlaysThroughTheFramesOpenedForItsOwnEntity(@TempDir Path work) throws Throwable {
		assertTrue(Files.isRegularFile(PLAYBACK_SOURCE), "the game-side hook's source is part of the checkout: " + PLAYBACK_SOURCE.toAbsolutePath());
		Map<String, byte[]> original = InjectorExecution.compile(work, playbackStandIns(NATIVE_PLAYBACK));
		String internal = EXTENSION.replace('.', '/');
		byte[] routed = InjectorExecution.transform(new BlockSoundQueryInjector(), EXTENSION, original.get(internal), EnvType.SERVER);
		Map<String, byte[]> classes = new HashMap<>(original);
		classes.put(internal, routed);
		ClassLoader loader = InjectorExecution.load(classes);
		assertEquals("", InjectorExecution.verify(routed, loader));
		Class<?> living = loader.loadClass("net.minecraft.world.entity.LivingEntity");
		Object steve = InjectorExecution.construct(living, "steve"), passenger = InjectorExecution.construct(living, "passenger");
		Class<?> event = loader.loadClass("net.minecraft.sounds.SoundEvent");

		assertEquals(List.of("steve: metal step 0.15 1.0", "steve: metal fall 0.5 0.75"), played(loader, steve, steve), "no frame: the native playback");
		// Two mods' wraps of steve's playback, nested: the outer one renames and hands on, the inner one halves the volume.
		Object outer = BlockSoundCallbackScope.enterPlayback(steve, args -> {
			try {
				Object renamed = InjectorExecution.construct(event, InjectorExecution.invoke(args[1], "name") + " (outer)");
				@SuppressWarnings("unchecked") var next = (java.util.function.Function<Object[], Object>) args[4];
				return next.apply(new Object[] {args[0], renamed, args[2], args[3]});
			} catch (Throwable failed) {
				throw new AssertionError(failed);
			}
		});
		Object inner = BlockSoundCallbackScope.enterPlayback(steve, args -> {
			@SuppressWarnings("unchecked") var next = (java.util.function.Function<Object[], Object>) args[4];
			return next.apply(new Object[] {args[0], args[1], (Float) args[2] / 2, args[3]});
		});
		try {
			assertEquals(List.of("steve: metal step (outer) 0.075 1.0", "steve: metal fall (outer) 0.25 0.75"), played(loader, steve, steve),
					"both of steve's wraps, outermost first, each handing on to the next");
			assertEquals(List.of("passenger: metal step 0.15 1.0", "passenger: metal fall 0.5 0.75"), played(loader, passenger, passenger),
					"a sound the block plays for another entity is not one of steve's");
		} finally {
			BlockSoundCallbackScope.leavePlayback(inner);
			BlockSoundCallbackScope.leavePlayback(outer);
		}
		assertFalse(BlockSoundCallbackScope.playing(steve), "every frame closed again");

		ClassLoader shipped = InjectorExecution.load(original);
		Object shippedSteve = InjectorExecution.construct(shipped.loadClass("net.minecraft.world.entity.LivingEntity"), "steve");
		Object unrouted = BlockSoundCallbackScope.enterPlayback(shippedSteve, args -> {
			throw new AssertionError("asked");
		});
		try {
			assertEquals(List.of("steve: metal step 0.15 1.0", "steve: metal fall 0.5 0.75"), played(shipped, shippedSteve, shippedSteve),
					"premise: as shipped, a wrap of the entity's playback is never asked");
		} finally {
			BlockSoundCallbackScope.leavePlayback(unrouted);
		}
	}

	/** A playback on something other than the entity handed in is not the entity's own: left as it is, the queries still routed. */
	@Test void aPlaybackOnAnotherReceiverIsLeftAsItIs(@TempDir Path work) throws Throwable {
		String elsewhere = NATIVE_PLAYBACK.replace("entity.playSound(sound.getStepSound(), volume, pitch);",
				"new Entity(\"echo\").playSound(sound.getStepSound(), volume, pitch);");
		Map<String, byte[]> original = InjectorExecution.compile(work, playbackStandIns(elsewhere));
		String internal = EXTENSION.replace('.', '/');
		byte[] routed = InjectorExecution.transform(new BlockSoundQueryInjector(), EXTENSION, original.get(internal), EnvType.SERVER);
		org.objectweb.asm.tree.ClassNode node = new org.objectweb.asm.tree.ClassNode();
		new org.objectweb.asm.ClassReader(routed).accept(node, 0);
		Map<String, Integer> owners = new java.util.TreeMap<>();
		for (var method : node.methods) for (var instruction : method.instructions)
			if (instruction instanceof org.objectweb.asm.tree.MethodInsnNode call && call.owner.startsWith("net/forbric/kernel/runtime/")) owners.merge(call.owner, 1, Integer::sum);
		assertEquals(Map.of("net/forbric/kernel/runtime/KernelBlockSoundQuery", 2), owners);
	}

	@Test void createsSoundGroupOverrideIsAskedOnBothNativeSounds(@TempDir Path work) throws Throwable {
		assertTrue(Files.isRegularFile(HOOK_SOURCE), "the game-side hook's source is part of the checkout: " + HOOK_SOURCE.toAbsolutePath());
		Map<String, String> sources = new HashMap<>(STAND_INS);
		sources.put("net/forbric/kernel/runtime/KernelBlockSoundQuery.java", Files.readString(HOOK_SOURCE));
		Map<String, byte[]> original = InjectorExecution.compile(work, sources);
		String internal = EXTENSION.replace('.', '/');
		byte[] routed = InjectorExecution.transform(new BlockSoundQueryInjector(), EXTENSION, original.get(internal), EnvType.CLIENT);
		Map<String, byte[]> classes = new HashMap<>(original);
		classes.put(internal, routed);
		ClassLoader loader = InjectorExecution.load(classes);
		assertEquals("", InjectorExecution.verify(routed, loader));

		assertEquals(List.of("step metal", "fall metal"), sounds(loader), "no Create scope: the block's own sound type");
		Class<?> soundType = loader.loadClass("net.minecraft.world.level.block.SoundType");
		Object previous = BlockSoundCallbackScope.enter(args -> {
			try {
				return InjectorExecution.construct(soundType, "copper casing from " + args[1]);
			} catch (Throwable failed) {
				throw new AssertionError(failed);
			}
		});
		try {
			assertEquals(List.of("step copper casing from BlockPos[x=1, y=64, z=2]", "fall copper casing from BlockPos[x=1, y=64, z=2]"),
					sounds(loader), "Create's override answers for the position it was asked about");
		} finally {
			BlockSoundCallbackScope.leave(previous);
		}

		Object stillPrevious = BlockSoundCallbackScope.enter(args -> {
			throw new AssertionError("asked");
		});
		try {
			assertEquals(List.of("step metal", "fall metal"), sounds(InjectorExecution.load(original)),
					"premise: as shipped, Create's step and landing sound groups are lost");
		} finally {
			BlockSoundCallbackScope.leave(stillPrevious);
		}
	}
}
