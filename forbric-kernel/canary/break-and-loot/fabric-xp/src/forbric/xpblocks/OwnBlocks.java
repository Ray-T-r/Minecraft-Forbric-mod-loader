package forbric.xpblocks;

import java.util.function.Function;

import net.fabricmc.api.ModInitializer;
import net.minecraft.core.Registry;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.core.registries.Registries;
import net.minecraft.resources.Identifier;
import net.minecraft.resources.ResourceKey;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.state.BlockBehaviour;

/**
 * Three blocks whose own spawnAfterBreak decides their experience, as a Fabric mod writes one against vanilla's contract (a
 * player's break hands it dropXp=true): own_xp pops 7 on it, bypass_xp (an ore of 9) pops 7 on it without handing the break on
 * to the ore, forward_xp (an ore of 4) only forwards it. Natively they drop 7, 7 and 4.
 */
public final class OwnBlocks implements ModInitializer {
	@Override public void onInitialize() {
		register("own_xp", OwnXpBlock::new);
		register("bypass_xp", BypassXpBlock::new);
		register("forward_xp", ForwardXpBlock::new);
	}

	private static void register(String path, Function<BlockBehaviour.Properties, Block> factory) {
		ResourceKey<Block> key = ResourceKey.create(Registries.BLOCK, Identifier.fromNamespaceAndPath("forbricxprelay", path));
		Registry.register(BuiltInRegistries.BLOCK, key, factory.apply(BlockBehaviour.Properties.of().setId(key).noLootTable()));
	}
}
