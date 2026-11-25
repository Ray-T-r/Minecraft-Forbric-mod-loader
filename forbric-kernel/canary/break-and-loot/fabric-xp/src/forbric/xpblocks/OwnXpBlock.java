package forbric.xpblocks;

import net.minecraft.core.BlockPos;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.state.BlockState;

/** Its own 7, popped where its game hands it dropXp=true. */
public class OwnXpBlock extends Block {
	public OwnXpBlock(Properties properties) {
		super(properties);
	}

	@Override protected void spawnAfterBreak(BlockState state, ServerLevel level, BlockPos pos, ItemStack tool, boolean dropXp) {
		super.spawnAfterBreak(state, level, pos, tool, dropXp);
		if (dropXp) popExperience(level, pos, 7);
	}
}
