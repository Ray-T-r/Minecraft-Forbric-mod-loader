/* Copyright 2026 The Forbric Project. Licensed under the Apache License, Version 2.0. */
package net.forbric.kernel.mixin.weave;

import static org.junit.jupiter.api.Assertions.*;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.stream.Stream;

import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import net.fabricmc.api.EnvType;
import net.forbric.api.Ecosystem;

/**
 * InsertedLambdaArgumentShim on a lambda the carrier made an instance method, at an edge, through the real weave: a
 * streaming-sound hook in miniature. Natively the lambda that starts a stream is static and takes the reel and the deck;
 * on the carrier it captures {@code this} and the cue between them, and posts an event after the native body. The
 * guest's static {@code @Inject} at the lambda's TAIL (bare name, the native shape), beside a second injector that binds
 * as written, is shimmed onto the live lambda and runs after the carrier's event, at the live TAIL: Mixin injects a static
 * callback into an instance method. Before, the shim asked the handler and the lambda to agree on {@code static} and
 * knew no anchor but a call, so the fit check called the binding refused and the pruner took the hook out before Mixin
 * read the mixin; with {@code -Dforbric.insertedLambdaArguments=off} (the control) that is still what happens.
 */
class InsertedLambdaInstanceTailWeaveTest {
	private static final String CONFIG = "instancetail.mixins.json";
	private static final String MOD = "reelhook";
	private static final String TARGET = "net/minecraft/fixture/Speaker";
	private static final String SWITCH = "forbric.insertedLambdaArguments";
	private static final String HEARD = "[InstanceTail] log=[begin, attach tape, start, posted hum, streamed tape on deck]";
	private static final String UNHEARD = "[InstanceTail] log=[begin, attach tape, start, posted hum]";
	private static final String SHIM_LOG = "SpeakerMixin.streamed forwards the uniquely aligned original arguments to the retained lambda$play$4";
	private static final String PRUNED = "[Forbric/GuestInjectorPruner] pruned fixture.instancetail.mixin.SpeakerMixin.streamed";

	@TempDir static Path work;
	private static Path fixture;
	private static WeaveHarness.Result shimmed, off;

	private static final String TAPE = """
			package net.minecraft.fixture;
			import java.util.ArrayList;
			import java.util.List;
			public class Tape { public static final List<String> log=new ArrayList<>(); }
			""";
	private static final String REEL = "package net.minecraft.fixture; public class Reel { public final String name; public Reel(String name){this.name=name;} }";
	private static final String CUE = "package net.minecraft.fixture; public class Cue { public final String name; public Cue(String name){this.name=name;} }";
	private static final String DECK = """
			package net.minecraft.fixture;
			public class Deck {
			 public final String name="deck";
			 public void attach(Reel reel){Tape.log.add("attach "+reel.name);}
			 public void start(){Tape.log.add("start");}
			}
			""";
	private static final String BUS = "package net.minecraft.fixture; public class Bus { public static void post(Cue cue){Tape.log.add(\"posted \"+cue.name);} }";

	/** The carrier's speaker: the lambda captures this and the cue, and posts an event after the native body. */
	private static final String MERGED = """
			package net.minecraft.fixture;
			public class Speaker {
			 public void play(Reel reel, Cue cue){lambda$play$4(reel,cue,new Deck());}
			 private void lambda$play$4(Reel reel, Cue cue, Deck deck){deck.attach(reel);deck.start();Bus.post(cue);}
			 public void run(){play(new Reel("tape"),new Cue("hum"));System.out.println("[InstanceTail] log="+Tape.log);}
			}
			""";

	/** The native speaker: a static lambda of the reel and the deck. */
	private static final String NATIVE = """
			package net.minecraft.fixture;
			public class Speaker {
			 public void play(Reel reel, Cue cue){lambda$play$4(reel,new Deck());}
			 private static void lambda$play$4(Reel reel, Deck deck){deck.attach(reel);deck.start();}
			 public void run(){play(new Reel("tape"),new Cue("hum"));System.out.println("[InstanceTail] log="+Tape.log);}
			}
			""";

	private static final String MIXIN = """
			package fixture.instancetail.mixin;
			import net.minecraft.fixture.Deck;
			import net.minecraft.fixture.Reel;
			import net.minecraft.fixture.Speaker;
			import net.minecraft.fixture.Tape;
			import org.spongepowered.asm.mixin.Mixin;
			import org.spongepowered.asm.mixin.injection.At;
			import org.spongepowered.asm.mixin.injection.Inject;
			import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;
			@Mixin(Speaker.class)
			public class SpeakerMixin {
			 @Inject(method="run",at=@At("HEAD"),remap=false)
			 private void begin(CallbackInfo ci){Tape.log.add("begin");}
			 @Inject(method="lambda$play$4",at=@At("TAIL"),remap=false)
			 private static void streamed(Reel reel,Deck deck,CallbackInfo ci){Tape.log.add("streamed "+reel.name+" on "+deck.name);}
			}
			""";

	@BeforeAll static void weaveBothWays() throws Exception {
		Path json = work.resolve(CONFIG);
		Files.writeString(json, "{\"required\":true,\"package\":\"fixture.instancetail.mixin\",\"mixins\":[\"SpeakerMixin\"],\"injectors\":{\"defaultRequire\":1}}");
		Path mixin = source("mixin/SpeakerMixin.java", MIXIN);
		List<Path> shared = List.of(source("shared/Tape.java", TAPE), source("shared/Reel.java", REEL), source("shared/Cue.java", CUE),
				source("shared/Deck.java", DECK), source("shared/Bus.java", BUS));
		Path nativeFixture = WeaveHarness.fixture(work, "native-instancetail",
				Stream.concat(shared.stream(), Stream.of(source("native/Speaker.java", NATIVE), mixin)).toList(), Map.of(CONFIG, json));
		Path current = WeaveHarness.fixture(work, "instancetail",
				Stream.concat(shared.stream(), Stream.of(source("merged/Speaker.java", MERGED), mixin)).toList(), Map.of(CONFIG, json));
		fixture = NativeWeaveReferences.with(work, current, Map.of(TARGET, NativeWeaveReferences.classes(nativeFixture).get(TARGET)));
		shimmed = run("shimmed", Map.of());
		off = run("off", Map.of(SWITCH, "off"));
	}

	@Test void theStaticHookRunsAtTheInstanceLambdasTailAfterTheCarriersEvent() throws Exception {
		assertTrue(shimmedHolds(shimmed), shimmed.describe());
		WeaveHarness.assertWovenAndVerified(shimmed, TARGET, fixture);
	}

	@Test void switchedOffTheHookIsPrunedAndTheRestApplies() {
		assertTrue(offHolds(off), off.describe());
	}

	/** The switch is the runs' only difference, so each run's predicate must reject the other. */
	@Test void theControlFlipsEveryAssertion() {
		assertTrue(shimmedHolds(shimmed) && !shimmedHolds(off), "the shim predicate does not separate the runs");
		assertTrue(offHolds(off) && !offHolds(shimmed), "the control predicate does not separate the runs");
	}

	private static boolean shimmedHolds(WeaveHarness.Result run) {
		return run.printedLine(HEARD) && run.printed(SHIM_LOG) && !run.printed(PRUNED)
				&& run.findings().stream().noneMatch(WeaveHarness.Finding::confirmedRequired);
	}

	private static boolean offHolds(WeaveHarness.Result run) {
		return run.printedLine(UNHEARD) && !run.printed(SHIM_LOG) && run.printed(PRUNED);
	}

	private static Path source(String name, String text) throws Exception {
		Path file = work.resolve("src").resolve(name);
		Files.createDirectories(file.getParent());
		Files.writeString(file, text);
		return file;
	}

	private static WeaveHarness.Result run(String label, Map<String, String> properties) throws Exception {
		return WeaveHarness.run(work, label, fixture, List.of(new WeaveHarness.Config(CONFIG, MOD, Ecosystem.FABRIC)),
				List.of(), EnvType.CLIENT, "net.minecraft.fixture.Speaker", "run", properties);
	}
}
