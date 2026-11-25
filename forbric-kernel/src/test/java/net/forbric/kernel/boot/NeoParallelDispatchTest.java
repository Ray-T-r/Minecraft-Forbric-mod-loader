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

package net.forbric.kernel.boot;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotSame;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Function;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * {@link NeoParallelDispatch} runs a NeoForge phase the way {@code ModLoader.dispatchParallelTask} does: on the executor
 * it is handed, mods with nothing between them at the same time, a mod only after the mods it waits for, and every mod's
 * throw handed back to the caller instead of ending the phase.
 */
class NeoParallelDispatchTest {
	private static final Function<String, String> ID = Function.identity();
	private ExecutorService pool;

	/** The switch that keeps a phase parallel while Fabric's registry window is open. */
	private static final String SERIAL_SWITCH = "forbric.registryWindowSerialPhases";

	@BeforeEach
	void pool() {
		pool = Executors.newFixedThreadPool(4, r -> {
			Thread t = new Thread(r, "modloading-worker-0");
			t.setDaemon(true);
			return t;
		});
		// No Fabric mod installed unless a test says so: the built-in registries are NeoForge's, frozen.
		FabricRegistryWindow.resetForTests(() -> false);
	}

	@AfterEach
	void stop() {
		pool.shutdownNow();
		FabricRegistryWindow.resetForTests(null);
		System.clearProperty(SERIAL_SWITCH);
	}

	/** {@code after} as {@link ModConstructionOrder#edges} gives it: each id to the ids that come after it. */
	private static Map<String, Set<String>> after(String... pairs) {
		Map<String, Set<String>> after = new LinkedHashMap<>();
		for (int i = 0; i < pairs.length; i += 2) {
			after.computeIfAbsent(pairs[i], k -> new java.util.LinkedHashSet<>()).add(pairs[i + 1]);
		}
		return after;
	}

	@Test
	void everyModRunsOnTheExecutorAndTheCallerWaitsForAll() {
		Map<String, Thread> ranOn = new ConcurrentHashMap<>();
		List<Throwable> failures = NeoParallelDispatch.run(pool, List.of("a", "b", "c"), ID, Map.of(),
				id -> ranOn.put(id, Thread.currentThread()));

		assertEquals(Set.of("a", "b", "c"), ranOn.keySet(), "run returns only after every mod has run");
		for (Thread t : ranOn.values()) {
			assertNotSame(Thread.currentThread(), t, "not on the caller's thread");
			assertEquals("modloading-worker-0", t.getName(), "on the executor's worker");
		}
		assertEquals(Arrays.asListOfNulls(3), failures, "nothing threw");
	}

	/** Two mods with nothing between them are running at the same moment: each waits for the other to have started. */
	@Test
	void modsWithNothingBetweenThemRunAtTheSameTime() {
		CountDownLatch both = new CountDownLatch(2);
		Map<String, Boolean> sawTheOther = new ConcurrentHashMap<>();
		NeoParallelDispatch.run(pool, List.of("a", "b"), ID, Map.of(), id -> {
			both.countDown();
			sawTheOther.put(id, both.await(10, TimeUnit.SECONDS));
		});
		assertEquals(Map.of("a", true, "b", true), sawTheOther,
				"one after another, the first would wait out the latch alone: native NeoForge runs them in parallel");
	}

	/**
	 * How many of the bodies were running at once, at most: each one, once started, gives the other up to a second to
	 * start too before it ends, so two that may overlap do.
	 */
	private int mostAtOnce(List<String> ids, Map<String, Set<String>> after, Map<String, Thread> ranOn) {
		AtomicInteger running = new AtomicInteger();
		AtomicInteger most = new AtomicInteger();
		CountDownLatch all = new CountDownLatch(ids.size());
		NeoParallelDispatch.run(pool, ids, ID, after, id -> {
			ranOn.put(id, Thread.currentThread());
			most.accumulateAndGet(running.incrementAndGet(), Math::max);
			all.countDown();
			all.await(1, TimeUnit.SECONDS);
			most.accumulateAndGet(running.get(), Math::max);
			running.decrementAndGet();
		});
		return most.get();
	}

	/**
	 * While Fabric's registry window is open — Fabric mods installed, Fabric's registry freeze point not reached — any
	 * body may write into a built-in registry ({@code KernelFabricRegistryWindow.admit} reopens it on whatever thread
	 * asks), and {@code MappedRegistry} is not safe for two writers at once (its next id is {@code byId.size()}). So a
	 * phase that starts then runs its mods one after another: still on the executor's workers, still in the given order.
	 * Measured: two NeoForge constructors each waking a Fabric class that writes 50 000 entries into
	 * {@code minecraft:custom_stat} at the same time left 26 665 duplicate ids and 12 931 missing entries, and the server
	 * stopped on a holder with no value.
	 */
	@Test
	void whileFabricsRegistryWindowIsOpenModsWithNothingBetweenThemRunOneAfterAnother() {
		FabricRegistryWindow.resetForTests(() -> true);
		Map<String, Thread> ranOn = new ConcurrentHashMap<>();
		assertEquals(1, mostAtOnce(List.of("a", "b"), Map.of(), ranOn),
				"two bodies running at once could both write one built-in registry");
		assertEquals(Set.of("a", "b"), ranOn.keySet());
		for (Thread t : ranOn.values()) {
			assertNotSame(Thread.currentThread(), t, "still not on the caller's thread");
			assertEquals("modloading-worker-0", t.getName(), "still on the executor's worker");
		}
	}

	@Test
	void whileTheWindowIsOpenTheModsRunInTheGivenOrder() {
		FabricRegistryWindow.resetForTests(() -> true);
		List<String> order = Collections.synchronizedList(new ArrayList<>());
		// lib before dep; mid has nothing to do with either and is listed between them.
		NeoParallelDispatch.run(pool, List.of("lib", "mid", "dep"), ID, after("lib", "dep"), id -> {
			if (id.equals("lib")) Thread.sleep(100);
			order.add(id);
		});
		assertEquals(List.of("lib", "mid", "dep"), order, "the dependency order the phase was handed");
	}

	/** Fabric's registry freeze point closes the window: the phases after it (setup, IMC, load complete) are parallel again. */
	@Test
	void afterFabricsRegistryFreezePointThePhaseIsParallelAgain() {
		FabricRegistryWindow.resetForTests(() -> true);
		FabricRegistryWindow.close();
		assertEquals(2, mostAtOnce(List.of("a", "b"), Map.of(), new ConcurrentHashMap<>()));
	}

	@Test
	void theSwitchKeepsThePhaseParallelWhileTheWindowIsOpen() {
		FabricRegistryWindow.resetForTests(() -> true);
		System.setProperty(SERIAL_SWITCH, "off");
		assertEquals(2, mostAtOnce(List.of("a", "b"), Map.of(), new ConcurrentHashMap<>()));
	}

	/** With no Fabric mod installed there is no window: a NeoForge-only game keeps NeoForge's parallel phases. */
	@Test
	void withoutFabricModsThePhaseStaysParallel() {
		assertEquals(2, mostAtOnce(List.of("a", "b"), Map.of(), new ConcurrentHashMap<>()));
	}

	@Test
	void aModStartsOnlyAfterTheModsItWaitsFor() {
		List<String> finished = Collections.synchronizedList(new ArrayList<>());
		Map<String, List<String>> doneBefore = new ConcurrentHashMap<>();
		// lib before dep; mid has nothing to do with either.
		NeoParallelDispatch.run(pool, List.of("lib", "mid", "dep"), ID, after("lib", "dep"), id -> {
			doneBefore.put(id, List.copyOf(finished));
			if (id.equals("lib")) Thread.sleep(200);
			finished.add(id);
		});
		assertTrue(doneBefore.get("dep").contains("lib"), "dep started after lib finished: " + doneBefore);
	}

	/** An edge through a mod this phase does not run (a Fabric mod, say) still orders the two it connects. */
	@Test
	void anEdgeThroughAModNotDispatchedIsFollowedThroughIt() {
		assertEquals(Map.of("lib", Set.of(), "dep", Set.of("lib")),
				NeoParallelDispatch.waitsFor(List.of("lib", "dep"), after("lib", "fabric", "fabric", "dep")));

		List<String> finished = Collections.synchronizedList(new ArrayList<>());
		Map<String, List<String>> doneBefore = new ConcurrentHashMap<>();
		NeoParallelDispatch.run(pool, List.of("lib", "dep"), ID, after("lib", "fabric", "fabric", "dep"), id -> {
			doneBefore.put(id, List.copyOf(finished));
			if (id.equals("lib")) Thread.sleep(200);
			finished.add(id);
		});
		assertEquals(List.of("lib"), doneBefore.get("dep"));
	}

	/** A declared cycle cannot hang the phase: a mod never waits for one listed after it. */
	@Test
	void aCycleDoesNotDeadlock() {
		Set<String> ran = ConcurrentHashMap.newKeySet();
		NeoParallelDispatch.run(pool, List.of("x", "y"), ID, after("x", "y", "y", "x"), ran::add);
		assertEquals(Set.of("x", "y"), ran);
	}

	@Test
	void aThrowIsHandedBackAndTheOthersStillRun() {
		IllegalStateException boom = new IllegalStateException("a mod's own failure");
		Set<String> ran = ConcurrentHashMap.newKeySet();
		List<Throwable> failures = NeoParallelDispatch.run(pool, List.of("lib", "dep", "free"), ID, after("lib", "dep"),
				id -> {
					ran.add(id);
					if (id.equals("lib")) throw boom;
				});
		assertSame(boom, failures.get(0), "the mod's own throw, unwrapped, at its index");
		assertNull(failures.get(1));
		assertNull(failures.get(2));
		assertEquals(Set.of("lib", "dep", "free"), ran,
				"what a failure means is the caller's business: the dispatch runs the dependent as before");
	}

	/**
	 * A mod's own code can throw {@link RejectedExecutionException} (a task submitted to an executor it shut down). That is
	 * the mod's failure, handed back at its index like any other; it must not be taken for the pool refusing the work,
	 * which would end the whole phase for every mod and name none of them (review THR wave 2d, F1).
	 */
	@Test
	void aModsOwnRejectedExecutionExceptionIsHandedBackAsItsFailure() {
		RejectedExecutionException modsOwn = new RejectedExecutionException("thrown by the mod's own code");
		List<Throwable> failures = NeoParallelDispatch.run(pool, List.of("lib", "free"), ID, Map.of(), id -> {
			if (id.equals("lib")) throw modsOwn;
		});
		assertSame(modsOwn, failures.get(0), "the mod's own throw comes back as its failure");
		assertNull(failures.get(1));
	}

	/** The pool refusing the work is not a mod's failure: no body began, and the caller gets the refusal. */
	@Test
	void aPoolThatRefusesTheWorkIsThrownToTheCaller() {
		pool.shutdownNow();
		Set<String> ran = ConcurrentHashMap.newKeySet();
		assertThrows(RejectedExecutionException.class,
				() -> NeoParallelDispatch.run(pool, List.of("lib", "free"), ID, Map.of(), ran::add));
		assertEquals(Set.of(), ran, "no body ran");
	}

	/** A checked throw comes back as itself too, not wrapped. */
	@Test
	void aCheckedThrowComesBackUnwrapped() {
		java.io.IOException boom = new java.io.IOException("a mod's own failure");
		List<Throwable> failures = NeoParallelDispatch.run(pool, List.of("a"), ID, Map.of(), id -> {
			throw boom;
		});
		assertSame(boom, failures.get(0));
	}

	/**
	 * Two {@code @Mod} classes of one mod run one after another in the given order, and a mod waiting for that mod waits
	 * for both, as one FMLModContainer constructs its classes in one task.
	 */
	@Test
	void theClassesOfOneModRunInOrderAndADependentWaitsForAllOfThem() {
		record Item(String id, String name) {}
		List<String> finished = Collections.synchronizedList(new ArrayList<>());
		Map<String, List<String>> doneBefore = new ConcurrentHashMap<>();
		NeoParallelDispatch.run(pool, List.of(new Item("lib", "lib#1"), new Item("lib", "lib#2"), new Item("dep", "dep")),
				Item::id, after("lib", "dep"), item -> {
					doneBefore.put(item.name(), List.copyOf(finished));
					if (item.name().equals("lib#1")) Thread.sleep(150);
					finished.add(item.name());
				});
		assertEquals(List.of("lib#1"), doneBefore.get("lib#2"), "the second class after the first");
		assertEquals(List.of("lib#1", "lib#2"), doneBefore.get("dep"), "the dependent after both");
	}

	@Test
	void withNoOrderTheModsRunOneAfterAnotherInTheGivenOrder() {
		List<String> order = Collections.synchronizedList(new ArrayList<>());
		NeoParallelDispatch.run(pool, List.of("c", "a", "b"), ID, null, id -> {
			if (id.equals("c")) Thread.sleep(100);
			order.add(id);
		});
		assertEquals(List.of("c", "a", "b"), order, "-Dforbric.modOrder=name keeps the file-name order it asks for");
	}

	@Test
	void noExecutorRunsHereInOrder() {
		List<Thread> threads = new ArrayList<>();
		List<String> order = new ArrayList<>();
		NeoParallelDispatch.run(null, List.of("b", "a"), ID, Map.of(), id -> {
			threads.add(Thread.currentThread());
			order.add(id);
		});
		assertEquals(List.of("b", "a"), order);
		assertEquals(List.of(Thread.currentThread(), Thread.currentThread()), threads);
	}

	@Test
	void aCarrierWithoutModWorkManagerReportsNoExecutor() {
		assertNull(NeoParallelDispatch.parallelExecutor(NeoParallelDispatchTest.class.getClassLoader()),
				"net.neoforged.fml.ModWorkManager is not on the test classpath, so this must fail soft");
	}

	private static final class Arrays {
		static List<Throwable> asListOfNulls(int n) {
			List<Throwable> out = new ArrayList<>();
			for (int i = 0; i < n; i++) out.add(null);
			return out;
		}
	}
}
