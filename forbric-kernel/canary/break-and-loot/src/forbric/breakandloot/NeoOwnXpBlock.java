package forbric.breakandloot;

import net.minecraft.core.BlockPos;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.state.BlockState;

/** A NeoForge mod's block of the Fabric own_xp shape: NeoForge's game hands it dropXp=false, so natively it drops nothing. */
public class NeoOwnXpBlock extends Block {
	public NeoOwnXpBlock(Properties properties) {
		super(properties);
	}

	@Override protected void spawnAfterBreak(BlockState state, ServerLevel level, BlockPos pos, ItemStack tool, boolean dropXp) {
		super.spawnAfterBreak(state, level, pos, tool, dropXp);
		if (dropXp) popExperience(level, pos, 7);
	}
}
