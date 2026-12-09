package forbric.xpblocks;

import net.minecraft.core.BlockPos;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.util.valueproviders.ConstantInt;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.level.block.DropExperienceBlock;
import net.minecraft.world.level.block.state.BlockState;

/** An ore of 9 whose own override pops 7 on dropXp and never hands the break on to the ore: natively 7, never the ore's 9. */
public class BypassXpBlock extends DropExperienceBlock {
	public BypassXpBlock(Properties properties) {
		super(ConstantInt.of(9), properties);
	}

	@Override protected void spawnAfterBreak(BlockState state, ServerLevel level, BlockPos pos, ItemStack tool, boolean dropXp) {
		if (dropXp) popExperience(level, pos, 7);
	}
}
