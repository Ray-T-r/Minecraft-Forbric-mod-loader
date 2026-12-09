package net.forbric.kernel.transfer;

import java.lang.reflect.InvocationTargetException;
import java.net.URL;
import java.net.URLClassLoader;
import java.util.ArrayList;
import java.util.List;

import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import net.forbric.kernel.transform.AnchorSet;
import net.forbric.kernel.transform.ClassTransformer;
import net.forbric.kernel.transform.TransferCapabilityFallback;
import net.forbric.kernel.transform.TransferTransactionHooks;

/**
 * Item-held stores (tanks, cells, batteries, backpacks) between Fabric and NeoForge, on the real game and the real
 * engines: ItemTransferScenarios, in a loader that bootstraps NeoForge's patched Minecraft (GameStandIns) and applies
 * the kernel's transfer transforms as KernelBoot registers them when both transfer APIs are installed. Before the item
 * bridge, every consumer below found nothing on the other ecosystem's item: only placed block entities crossed.
 */
class ItemTransferBridgeTest {
	private static GameLoader sharedGame;

	@BeforeAll static void openGame() throws Exception {
		sharedGame = new GameLoader(TransferTestClasspath.urls(false));
	}

	@AfterAll static void closeGame() throws Exception {
		if (sharedGame != null) {
			sharedGame.close();
			sharedGame = null;
		}
	}

	@Test void aNeoForgeConsumerReadsSimulatesDrainsAndFillsAFabricCell() throws Exception { scenario("neoForgeConsumerOfAFabricCell"); }
	@Test void drainingOneCellOfAStackExchangesOneAndConservesEveryCellAndDroplet() throws Exception { scenario("neoForgeConsumerExchangesOneCellOfAStack"); }
	@Test void aFabricConsumerReadsAndDrainsANeoForgeTankItem() throws Exception { scenario("fabricConsumerOfANeoForgeTank"); }
	@Test void fabricsGenericItemFallbacksNeverSpeakForANeoForgeItem() throws Exception { scenario("fabricsGenericFallbacksNeverSpeakForANeoForgeItem"); }
	@Test void batteriesChargeAndDrainAcrossTeamRebornEnergyAndNeoForge() throws Exception { scenario("energyCrossesInBatteriesBothWays"); }
	@Test void itemsCrossIntoContainerItemsBothWays() throws Exception { scenario("itemsCrossInContainersBothWays"); }
	@Test void aStoreNeitherEcosystemHasIsAbsentWithoutRecursion() throws Exception { scenario("aStoreNeitherSideHasIsAbsentBothWays"); }
	@Test void anUnslottedFabricItemStorageIsReportedNotExposed() throws Exception { scenario("anUnslottedFabricItemStorageIsReportedNotExposed"); }
	@Test void vanillaBottlesAndWaterPotionsDeclineSilentlyWithoutCombinedStorageIssue() throws Exception { scenario("vanillaBottlesAndWaterPotionsDeclineSilently"); }
	@Test void aProviderRequeryingWithAFreshStackDoesNotRecurse() throws Exception { scenario("aProviderRequeryingWithAFreshStackDoesNotRecurse"); }
	@Test void energyQueryWithoutRebornReturnsNullBeforeAllocatingSite() throws Exception { isolatedScenario("energyQueryWithoutRebornReturnsNullBeforeAllocatingSite"); }

	private void scenario(String method) throws Exception {
		invoke(sharedGame, method);
	}

	private void isolatedScenario(String method) throws Exception {
		try (GameLoader game = new GameLoader(TransferTestClasspath.urls(false))) {
			invoke(game, method);
		}
	}

	private static void invoke(GameLoader game, String method) throws Exception {
		try { Class.forName(ItemTransferScenarios.class.getName(), true, game).getMethod(method).invoke(null); }
		catch (InvocationTargetException failure) {
			if (failure.getCause() instanceof Error error) throw error;
			if (failure.getCause() instanceof Exception exception) throw exception;
			throw failure;
		}
	}

	/**
	 * The capability fallbacks KernelBoot registers when both transfer APIs are installed, by name, whichever this kernel
	 * has: a kernel without the item fallback runs the same scenarios, and they show what it does without.
	 */
	private static List<ClassTransformer> capabilityFallbacks() throws ReflectiveOperationException {
		List<ClassTransformer> out = new ArrayList<>(List.of(new TransferCapabilityFallback()));
		try { out.add((ClassTransformer) Class.forName("net.forbric.kernel.transform.TransferItemCapabilityFallback").getConstructor().newInstance()); }
		catch (ClassNotFoundException absent) { /* this kernel has no item fallback */ }
		return out;
	}

	/** The scenario's game: the transfer test classpath, with the kernel's transfer transforms and the game stand-ins applied. */
	private static final class GameLoader extends URLClassLoader {
		private final TransferTransactionHooks hooks = TransferTestClasspath.hooks(this);
		private final List<ClassTransformer> fallbacks;
		GameLoader(URL[] urls) throws ReflectiveOperationException {
			super(urls, ClassLoader.getPlatformClassLoader());
			fallbacks = capabilityFallbacks();
		}
		private boolean fallbackTarget(String name) {
			for (ClassTransformer fallback : fallbacks) for (AnchorSet.Anchor anchor : fallback.anchors().anchors()) if (anchor.binaryName().equals(name)) return true;
			return false;
		}
		@Override protected Class<?> findClass(String name) throws ClassNotFoundException {
			String internal = name.replace('.', '/');
			if (!hooks.targets(name) && !fallbackTarget(name) && !GameStandIns.targets(internal)) return super.findClass(name);
			URL resource = findResource(internal + ".class");
			if (resource == null) throw new ClassNotFoundException(name);
			try (var in = resource.openStream()) {
				byte[] bytes = in.readAllBytes();
				if (hooks.targets(name)) bytes = hooks.transform(name, bytes, null);
				for (ClassTransformer fallback : fallbacks) bytes = fallback.transform(name, bytes, null);
				bytes = GameStandIns.transform(internal, bytes);
				return defineClass(name, bytes, 0, bytes.length);
			} catch (Exception failure) { throw new ClassNotFoundException(name, failure); }
		}
	}
}
