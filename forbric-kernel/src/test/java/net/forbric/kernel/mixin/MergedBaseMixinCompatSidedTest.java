/* Copyright 2026 The Forbric Project. Licensed under the Apache License, Version 2.0. */
package net.forbric.kernel.mixin;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.parallel.ResourceLock;

import net.fabricmc.api.EnvType;

/**
 * A mixin config's {@code client} array is prepared by Mixin on a client only, and its {@code server} array on a dedicated
 * server only. Nothing the kernel does to judge a config reads the other side's entries: reading one runs it through the
 * class pipeline of a side it is not for, where a class marked for the other environment is reported as loaded on the
 * wrong side (or, strict, refused) although nothing loads it.
 */
@ResourceLock("system-properties")
class MergedBaseMixinCompatSidedTest {
	private static final byte[] CONFIG = """
			{"package":"sided.pkg","mixins":["Common"],"client":["ClientOnly"],"server":["ServerOnly"]}
			""".getBytes(StandardCharsets.UTF_8);

	@Test void aDedicatedServerReadsNoClientEntry() {
		List<String> asked = judge("sided-server.mixins.json", EnvType.SERVER);
		assertTrue(asked.contains("sided/pkg/Common.class"), asked.toString());
		assertTrue(asked.contains("sided/pkg/ServerOnly.class"), asked.toString());
		assertFalse(asked.contains("sided/pkg/ClientOnly.class"), "the client array is not this side's: " + asked);
	}

	@Test void aClientReadsNoServerEntry() {
		List<String> asked = judge("sided-client.mixins.json", EnvType.CLIENT);
		assertTrue(asked.contains("sided/pkg/ClientOnly.class"), asked.toString());
		assertFalse(asked.contains("sided/pkg/ServerOnly.class"), "the server array is not this side's: " + asked);
	}

	@Test void withNoSideKnownEveryEntryIsRead() {
		List<String> asked = judge("sided-unknown.mixins.json", null);
		assertTrue(asked.containsAll(List.of("sided/pkg/Common.class", "sided/pkg/ClientOnly.class", "sided/pkg/ServerOnly.class")),
				asked.toString());
	}

	/** The paths the config's judgement asked for, every one of them answered "not there". */
	private static List<String> judge(String config, EnvType side) {
		List<String> asked = new CopyOnWriteArrayList<>();
		KernelGuestMixinAdapter.unfitMixins(config, CONFIG, path -> {
			asked.add(path);
			return null;
		}, side);
		return asked;
	}
}
