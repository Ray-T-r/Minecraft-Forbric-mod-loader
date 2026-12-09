/* Copyright 2026 The Forbric Project. Licensed under the Apache License, Version 2.0. */
package net.forbric.kernel.mixin.weave;

import static org.junit.jupiter.api.Assertions.*;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import net.fabricmc.api.EnvType;
import net.forbric.api.Ecosystem;
import net.forbric.kernel.mixin.NativeOccurrences;

/**
 * NativeOccurrencePoint through the real Mixin and MixinExtras, where a "carrier" computes a value of the native body earlier
 * than the native body does — in a static hook of its own, called before the checks that decide whether the value is needed —
 * and at the native place only reads the hook's result back through a getter. The shape of NeoForge's spawn-group size in a
 * periodic spawner: the native body asks {@code 1 + dice.nextInt(grade.level().id() + 1)} once every check passed; the carrier
 * posts an event carrying that size before the checks and reads {@code event.count()} where the native expression was. A
 * guest's {@code @Inject} on the {@code level()} call inside the native expression finds that call nowhere in the current
 * method (the hook makes it, before the checks, for every player), so without this mechanism it attaches nowhere.
 *
 * <ul>
 * <li>{@code tick} — the injector only wants the moment (target arguments and the callback, nothing else): it runs at the
 * read of the hook's result, once per spawn group, as often as natively, and never for a player a check turned away. Where the
 * carrier's own event allows the spawn past the native checks, the injector runs with the spawn the carrier makes.</li>
 * <li>{@code tick} with a {@code @Local} — the same point, a handler that also reads a local: left as Mixin applies it.</li>
 * <li>{@code tickDropped} — the carrier no longer makes one of the native checks before the read: left as Mixin applies it.</li>
 * <li>{@code tickForeign} — the carrier's hook computes its count without the call: left as Mixin applies it.</li>
 * <li>{@code tickUnrelated} — the carrier's hook makes the call, but does not compute the getter's field from it: left as
 * Mixin applies it.</li>
 * <li>{@code tickGrouped} — a {@code @Group(min=1, max=1)} pairing the vanilla anchor with the carrier's getter: the vanilla
 * alternative is left as Mixin applies it so only the carrier alternative runs, once per spawn group, with no group failure.</li>
 * </ul>
 * The run with {@code -Dforbric.nativeOccurrences.hoisted=off} is the control: the injector attaches nowhere, its mod's
 * confirmed, required loss.
 */
class NativeOccurrencePointHoistedWeaveTest {
	private static final String CONFIG = "hoisted.mixins.json";
	private static final String MOD = "hoistedhooks";
	private static final String OWNER = "fixture/hoisted/Spawner";
	private static final String NATIVE = "T=2 S=7 L=2 D=2 F=2 U=2 G=2 TA=0 SA=0 GA=0";
	private static final String MAPPED = "T=2 S=7 L=0 D=0 F=0 U=0 G=2 TA=1 SA=2 GA=1";
	private static final String UNMAPPED = "T=0 S=7 L=0 D=0 F=0 U=0 G=2 TA=0 SA=2 GA=1";
	private static final String MAPPED_LOG = "point in fixture.hoisted.Spawner.tick has no occurrence left";

	@TempDir static Path work;
	private static Path fixture;
	private static WeaveHarness.Result nativeRun, on, off;

	private static final String PARTS = """
			package fixture.hoisted;
			import java.util.List;
			public class Parts {
			 public static class Dice { public int nextInt(int bound){ return bound - 1; } public float nextFloat(){ return 0.5f; } }
			 public static class Spot { public final int y; public Spot(int y){ this.y = y; } }
			 public static class Player { public final boolean spectator, forced; public final int grade, rest; public final Spot spot = new Spot(70);
			  public Player(boolean spectator, int grade, int rest, boolean forced){ this.spectator = spectator; this.grade = grade; this.rest = rest; this.forced = forced; }
			  public boolean spectator(){ return spectator; } public Spot spot(){ return spot; } public int rest(){ return rest; } }
			 public static class Level { private final int id; public Level(int id){ this.id = id; } public int id(){ return id; } }
			 public static class Grade { private final int value; public Grade(int value){ this.value = value; }
			  public boolean harderThan(float f){ return value > f; } public Level level(){ return new Level(value); } }
			 public static class Marker { }
			 public static class World { public final List<Player> players; public final Dice dice = new Dice(); public int spawned;
			  public World(List<Player> players){ this.players = players; }
			  public Dice dice(){ return dice; } public List<Player> players(){ return players; } public boolean skylight(){ return true; }
			  public boolean open(Spot spot){ return spot.y > 60; } public Grade gradeAt(Player player, Spot spot){ return new Grade(player.grade); }
			  public void spawn(Player player, Grade grade, Marker marker){ spawned++; } }
			}
			""";

	/** The carrier's hook: it computes the group size natively computed later, and posts it in an event of its own. */
	private static final String HOOKS = """
			package fixture.hoisted;
			import fixture.hoisted.Parts.*;
			public class Hooks {
			 public enum Result { ALLOW, DEFAULT, DENY }
			 public static class Event { private final Player player; private final int count; private Result result = Result.DEFAULT;
			  public Event(Player player, int count){ this.player = player; this.count = count; }
			  public int count(){ return count; } public Result result(){ return result; } public void setResult(Result r){ result = r; }
			  public boolean shouldSpawn(World world, Spot spot){ return result == Result.ALLOW || result == Result.DEFAULT && (!world.skylight() || world.open(spot)); } }
			 public static Event fire(Player player, World world, Spot spot){
			  Level level = world.gradeAt(player, spot).level();
			  Event event = new Event(player, 1 + world.dice().nextInt(level.id() + 1));
			  post(event); return event; }
			 public static Event fireForeign(Player player, World world, Spot spot){
			  Event event = new Event(player, 1 + world.dice().nextInt(player.grade + 1));
			  post(event); return event; }
			 public static Event fireUnrelated(Player player, World world, Spot spot){
			  world.gradeAt(player, spot).level();
			  Event event = new Event(player, 1 + world.dice().nextInt(player.grade + 1));
			  post(event); return event; }
			 static void post(Event event){ if (event.player.forced) event.setResult(Result.ALLOW); }
			}
			""";

	private static final String NATIVE_BODY = """
			  if (!enabled) return;
			  Dice dice = world.dice();
			  for (Player player : world.players()) {
			   if (player.spectator()) continue;
			   Spot spot = player.spot();
			   if (world.skylight() && !world.open(spot)) continue;
			   Grade grade = world.gradeAt(player, spot);
			   if (!grade.harderThan(dice.nextFloat() * 3.0f)) continue;
			   int rest = player.rest();
			   if (dice.nextInt(rest) < 72000) continue;
			   Marker marker = null;
			   int count = 1 + dice.nextInt(grade.level().id() + 1);
			   for (int i = 0; i < count; i++) world.spawn(player, grade, marker);
			  }
			""";

	private static final String NATIVE_SPAWNER = """
			package fixture.hoisted;
			import fixture.hoisted.Parts.*;
			public class Spawner {
			 public static int T, L, D, F, U, G;
			 public void tick(World world, boolean enabled) {
			""" + NATIVE_BODY + """
			 }
			 public void tickDropped(World world, boolean enabled) {
			""" + NATIVE_BODY + """
			 }
			 public void tickForeign(World world, boolean enabled) {
			""" + NATIVE_BODY + """
			 }
			 public void tickUnrelated(World world, boolean enabled) {
			""" + NATIVE_BODY + """
			 }
			 public void tickGrouped(World world, boolean enabled) {
			""" + NATIVE_BODY + """
			 }
			 public static String probe(){ return Probe.run(); }
			}
			""";

	/** The carrier's bodies: the size read back from its event, its own decision able to skip the native checks. */
	private static final String MERGED_SPAWNER = """
			package fixture.hoisted;
			import fixture.hoisted.Parts.*;
			public class Spawner {
			 public static int T, L, D, F, U, G;
			 public void tick(World world, boolean enabled) {
			  if (!enabled) return;
			  Dice dice = world.dice();
			  for (Player player : world.players()) {
			   if (player.spectator()) continue;
			   Spot spot = player.spot();
			   Hooks.Event event = Hooks.fire(player, world, spot);
			   boolean allow = event.result() == Hooks.Result.ALLOW;
			   if (!event.shouldSpawn(world, spot)) continue;
			   Grade grade = world.gradeAt(player, spot);
			   if (!allow && !grade.harderThan(dice.nextFloat() * 3.0f)) continue;
			   int rest = player.rest();
			   if (!allow && dice.nextInt(rest) < 72000) continue;
			   Marker marker = null;
			   int count = event.count();
			   for (int i = 0; i < count; i++) world.spawn(player, grade, marker);
			  }
			 }
			 public void tickDropped(World world, boolean enabled) {
			  if (!enabled) return;
			  Dice dice = world.dice();
			  for (Player player : world.players()) {
			   if (player.spectator()) continue;
			   Spot spot = player.spot();
			   Hooks.Event event = Hooks.fire(player, world, spot);
			   boolean allow = event.result() == Hooks.Result.ALLOW;
			   if (!event.shouldSpawn(world, spot)) continue;
			   Grade grade = world.gradeAt(player, spot);
			   int rest = player.rest();
			   if (!allow && dice.nextInt(rest) < 72000) continue;
			   Marker marker = null;
			   int count = event.count();
			   for (int i = 0; i < count; i++) world.spawn(player, grade, marker);
			  }
			 }
			 public void tickForeign(World world, boolean enabled) {
			  if (!enabled) return;
			  Dice dice = world.dice();
			  for (Player player : world.players()) {
			   if (player.spectator()) continue;
			   Spot spot = player.spot();
			   Hooks.Event event = Hooks.fireForeign(player, world, spot);
			   boolean allow = event.result() == Hooks.Result.ALLOW;
			   if (!event.shouldSpawn(world, spot)) continue;
			   Grade grade = world.gradeAt(player, spot);
			   if (!allow && !grade.harderThan(dice.nextFloat() * 3.0f)) continue;
			   int rest = player.rest();
			   if (!allow && dice.nextInt(rest) < 72000) continue;
			   Marker marker = null;
			   int count = event.count();
			   for (int i = 0; i < count; i++) world.spawn(player, grade, marker);
			  }
			 }
			 public void tickUnrelated(World world, boolean enabled) {
			  if (!enabled) return;
			  Dice dice = world.dice();
			  for (Player player : world.players()) {
			   if (player.spectator()) continue;
			   Spot spot = player.spot();
			   Hooks.Event event = Hooks.fireUnrelated(player, world, spot);
			   boolean allow = event.result() == Hooks.Result.ALLOW;
			   if (!event.shouldSpawn(world, spot)) continue;
			   Grade grade = world.gradeAt(player, spot);
			   if (!allow && !grade.harderThan(dice.nextFloat() * 3.0f)) continue;
			   int rest = player.rest();
			   if (!allow && dice.nextInt(rest) < 72000) continue;
			   Marker marker = null;
			   int count = event.count();
			   for (int i = 0; i < count; i++) world.spawn(player, grade, marker);
			  }
			 }
			 public void tickGrouped(World world, boolean enabled) {
			  if (!enabled) return;
			  Dice dice = world.dice();
			  for (Player player : world.players()) {
			   if (player.spectator()) continue;
			   Spot spot = player.spot();
			   Hooks.Event event = Hooks.fire(player, world, spot);
			   boolean allow = event.result() == Hooks.Result.ALLOW;
			   if (!event.shouldSpawn(world, spot)) continue;
			   Grade grade = world.gradeAt(player, spot);
			   if (!allow && !grade.harderThan(dice.nextFloat() * 3.0f)) continue;
			   int rest = player.rest();
			   if (!allow && dice.nextInt(rest) < 72000) continue;
			   Marker marker = null;
			   int count = event.count();
			   for (int i = 0; i < count; i++) world.spawn(player, grade, marker);
			  }
			 }
			 public static String probe(){ return Probe.run(); }
			}
			""";

	/**
	 * Four players: two pass every check (grades 2 and 3: groups of 3 and 4), one is turned away by the grade check, one is a
	 * spectator. Then one player every native check turns away, whom the carrier's event allows.
	 */
	private static final String PROBE = """
			package fixture.hoisted;
			import fixture.hoisted.Parts.*;
			import java.util.List;
			public class Probe {
			 static World world(){ return new World(List.of(new Player(false, 2, 100000, false), new Player(false, 1, 100000, false),
			   new Player(true, 3, 100000, false), new Player(false, 3, 100000, false))); }
			 public static String run(){
			  Spawner spawner = new Spawner();
			  Spawner.T = 0; Spawner.L = 0; World w = world(); spawner.tick(w, true); int t = Spawner.T, s = w.spawned, l = Spawner.L;
			  spawner.tick(world(), false);
			  Spawner.D = 0; spawner.tickDropped(world(), true); int d = Spawner.D;
			  Spawner.F = 0; spawner.tickForeign(world(), true); int f = Spawner.F;
			  Spawner.U = 0; spawner.tickUnrelated(world(), true); int u = Spawner.U;
			  Spawner.G = 0; spawner.tickGrouped(world(), true); int g = Spawner.G;
			  Spawner.T = 0; World allowed = new World(List.of(new Player(false, 1, 10, true))); spawner.tick(allowed, true);
			  Spawner.G = 0; spawner.tickGrouped(new World(List.of(new Player(false, 1, 10, true))), true); int ga = Spawner.G;
			  return "T=" + t + " S=" + s + " L=" + l + " D=" + d + " F=" + f + " U=" + u + " G=" + g + " TA=" + Spawner.T + " SA=" + allowed.spawned + " GA=" + ga;
			 }
			}
			""";

	private static final String MIXIN = """
			package fixture.hoisted.mixin;
			import fixture.hoisted.Spawner;
			import fixture.hoisted.Parts.*;
			import org.spongepowered.asm.mixin.Mixin;
			import org.spongepowered.asm.mixin.injection.*;
			import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;
			import com.llamalad7.mixinextras.sugar.Local;
			@Mixin(Spawner.class)
			public class SpawnerMixin {
			 @Inject(method = "tick", at = @At(value = "INVOKE", target = "Lfixture/hoisted/Parts$Grade;level()Lfixture/hoisted/Parts$Level;"))
			 private void cooled(World world, boolean enabled, CallbackInfo ci) { Spawner.T++; }
			 @Inject(method = "tick", at = @At(value = "INVOKE", target = "Lfixture/hoisted/Parts$Grade;level()Lfixture/hoisted/Parts$Level;"))
			 private void graded(World world, boolean enabled, CallbackInfo ci, @Local Grade grade) { Spawner.L++; }
			 @Inject(method = "tickDropped", at = @At(value = "INVOKE", target = "Lfixture/hoisted/Parts$Grade;level()Lfixture/hoisted/Parts$Level;"))
			 private void dropped(World world, boolean enabled, CallbackInfo ci) { Spawner.D++; }
			 @Inject(method = "tickForeign", at = @At(value = "INVOKE", target = "Lfixture/hoisted/Parts$Grade;level()Lfixture/hoisted/Parts$Level;"))
			 private void foreign(World world, boolean enabled, CallbackInfo ci) { Spawner.F++; }
			 @Inject(method = "tickUnrelated", at = @At(value = "INVOKE", target = "Lfixture/hoisted/Parts$Grade;level()Lfixture/hoisted/Parts$Level;"))
			 private void unrelated(World world, boolean enabled, CallbackInfo ci) { Spawner.U++; }
			}
			""";

	private static final String GROUPED_MIXIN = """
			package fixture.hoisted.mixin;
			import fixture.hoisted.Spawner;
			import fixture.hoisted.Parts.*;
			import org.spongepowered.asm.mixin.Mixin;
			import org.spongepowered.asm.mixin.injection.*;
			import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;
			@Mixin(Spawner.class)
			public class GroupedSpawnerMixin {
			 @Group(name = "size", min = 1, max = 1)
			 @Inject(method = "tickGrouped", at = @At(value = "INVOKE", target = "Lfixture/hoisted/Parts$Grade;level()Lfixture/hoisted/Parts$Level;"))
			 private void groupedVanilla(World world, boolean enabled, CallbackInfo ci) { Spawner.G++; }
			 @Group(name = "size", min = 1, max = 1)
			 @Inject(method = "tickGrouped", at = @At(value = "INVOKE", target = "Lfixture/hoisted/Hooks$Event;count()I"))
			 private void groupedCarrier(World world, boolean enabled, CallbackInfo ci) { Spawner.G++; }
			}
			""";

	@BeforeAll static void weaveEachWay() throws Exception {
		Path json = source(CONFIG, "{\"required\":true,\"compatibilityLevel\":\"JAVA_21\",\"package\":\"fixture.hoisted.mixin\","
				+ "\"mixins\":[\"SpawnerMixin\",\"GroupedSpawnerMixin\"],\"injectors\":{\"defaultRequire\":1},\"mixinextras\":{\"minVersion\":\"0.5.4\"}}");
		List<Path> common = List.of(source("src/common/Parts.java", PARTS), source("src/common/Hooks.java", HOOKS),
				source("src/common/Probe.java", PROBE), source("src/mixin/SpawnerMixin.java", MIXIN),
				source("src/mixin/GroupedSpawnerMixin.java", GROUPED_MIXIN));
		Path nativeJar = WeaveHarness.fixture(work, "hoisted-native", with(common, source("src/native/Spawner.java", NATIVE_SPAWNER)),
				Map.of(CONFIG, json), List.of("-g"));
		Path merged = WeaveHarness.fixture(work, "hoisted-merged", with(common, source("src/merged/Spawner.java", MERGED_SPAWNER)),
				Map.of(CONFIG, json), List.of("-g"));
		fixture = NativeWeaveReferences.with(work, merged, Map.of(OWNER, NativeWeaveReferences.classes(nativeJar).get(OWNER)));
		nativeRun = run("native", nativeJar, Map.of());
		on = run("on", fixture, Map.of());
		off = run("off", fixture, Map.of(NativeOccurrences.HOISTED_PROPERTY, "off"));
	}

	@Test void natively_eachInjectorRunsOncePerSpawnGroup() {
		assertTrue(nativeRun.printed(WeaveHarnessMain.DONE + " " + NATIVE), nativeRun.describe());
	}

	/**
	 * The moment-only injector runs at the read of the carrier's result, once per spawn group: as often as natively, never for
	 * the player the grade check or the spectator check turned away, and with the spawn the carrier's own event allows.
	 */
	@Test void theMomentInjectorRunsWhereTheCarrierReadsTheHoistedValue() throws Exception {
		assertTrue(on.printed(WeaveHarnessMain.DONE + " " + MAPPED), on.describe());
		assertTrue(on.printed(MAPPED_LOG), on.describe());
		assertTrue(unattached(on, "cooled").isEmpty(), on.describe());
		WeaveHarness.assertWovenAndVerified(on, OWNER, fixture);
	}

	/** A handler that reads a local, a check the carrier dropped, a hook without the call or unrelated to the getter's field: left as Mixin applies it. */
	@Test void everyOtherShapeIsLeftAsWritten() {
		assertFalse(on.printed("point in fixture.hoisted.Spawner.tickDropped has no occurrence left"), on.describe());
		assertFalse(on.printed("point in fixture.hoisted.Spawner.tickForeign has no occurrence left"), on.describe());
		assertFalse(on.printed("point in fixture.hoisted.Spawner.tickUnrelated has no occurrence left"), on.describe());
		for (String handler : List.of("graded", "dropped", "foreign", "unrelated"))
			assertTrue(on.output().lines().anyMatch(line -> line.contains("SpawnerMixin handler=" + handler + "(") && line.contains("did not attach")),
					handler + "\n" + on.describe());
	}

	/**
	 * A handler in a {@code @Group} is one of the mod's own alternatives: missing where another alternative hits is normal,
	 * and moving it onto the getter would attach both and break the group's {@code max=1}.
	 */
	@Test void aGroupAlternativeIsLeftAsWritten() {
		assertFalse(on.printed("point in fixture.hoisted.Spawner.tickGrouped has no occurrence left"), on.describe());
		assertFalse(on.printed("InvalidInjectionException"), on.describe());
		assertTrue(on.printed(WeaveHarnessMain.DONE + " " + MAPPED), on.describe());
		assertTrue(off.printed(WeaveHarnessMain.DONE + " " + UNMAPPED), off.describe());
	}

	/** Switched off, the injector attaches nowhere: the mod's confirmed, required loss. */
	@Test void switchedOffTheInjectorAttachesNowhere() {
		assertTrue(off.printed(WeaveHarnessMain.DONE + " " + UNMAPPED), off.describe());
		assertFalse(off.printed(MAPPED_LOG), off.describe());
		assertEquals(1, unattached(off, "cooled").size(), off.describe());
	}

	/** The final audit's rows for {@code handler}'s injector, which did not attach. */
	private static List<WeaveHarness.Finding> unattached(WeaveHarness.Result run, String handler) {
		return run.findings().stream().filter(f -> f.id().startsWith("mixin-injector:") && f.modId().equals(MOD) && f.confirmedRequired()
				&& f.id().contains("#" + handler + "(")).toList();
	}

	private static List<Path> with(List<Path> common, Path spawner) {
		List<Path> out = new java.util.ArrayList<>(common);
		out.add(spawner);
		return out;
	}

	private static Path source(String name, String text) throws Exception {
		Path file = work.resolve(name);
		Files.createDirectories(file.getParent());
		Files.writeString(file, text);
		return file;
	}

	private static WeaveHarness.Result run(String label, Path jar, Map<String, String> properties) throws Exception {
		return WeaveHarness.run(work, label, jar, CONFIG, MOD, Ecosystem.FABRIC, EnvType.CLIENT, OWNER.replace('/', '.'), "probe", properties);
	}
}
