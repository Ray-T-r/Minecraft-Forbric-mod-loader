/* Copyright 2026 The Forbric Project. Licensed under the Apache License, Version 2.0. */
package net.forbric.kernel.boot;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;

import org.junit.jupiter.api.Test;

import net.forbric.kernel.ExpectCaught;

/**
 * The seeding is best-effort about a carrier class that is not there or does not link: that is an answer. An error
 * that is no answer -- a stack overflow or a Mixin error out of the weaver the class load went through -- is not
 * something to carry on from: Mixin is left unable to weave, and a boot that goes on dies later on an error that names
 * none of it.
 */
class PassiveSeederFatalErrorTest {
	@Test void anErrorOutOfTheClassLoadEndsTheSeeding() {
		StackOverflowError overflow = new StackOverflowError();
		assertSame(overflow, assertThrows(StackOverflowError.class, () -> PassiveSeeder.seedNeoForgeModList(throwing(overflow))));
	}

	@ExpectCaught("could not seed empty ModList")
	@Test void aClassThatDoesNotLinkIsStillAnAnswer() {
		assertDoesNotThrow(() -> PassiveSeeder.seedNeoForgeModList(throwing(new NoClassDefFoundError("net/neoforged/fml/Absent"))));
	}

	@Test void anAbsentClassIsStillAnAnswer() {
		assertDoesNotThrow(() -> PassiveSeeder.seedNeoForgeModList(new ClassLoader(null) { }));
	}

	private static ClassLoader throwing(Error error) {
		return new ClassLoader(null) {
			@Override protected Class<?> loadClass(String name, boolean resolve) {
				throw error;
			}
		};
	}
}
