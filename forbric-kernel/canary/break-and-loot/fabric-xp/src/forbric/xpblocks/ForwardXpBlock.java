package forbric.xpblocks;

import net.minecraft.core.BlockPos;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.util.valueproviders.ConstantInt;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.level.block.DropExperienceBlock;
import net.minecraft.world.level.block.state.BlockState;

/** An ore of 4 whose own override only forwards dropXp to the ore: the ore's 4. */
public class ForwardXpBlock extends DropExperienceBlock {
	public ForwardXpBlock(Properties properties) {
		super(ConstantInt.of(4), properties);
	}

	@Override protected void spawnAfterBreak(BlockState state, ServerLevel level, BlockPos pos, ItemStack tool, boolean dropXp) {
		super.spawnAfterBreak(state, level, pos, tool, dropXp);
	}
}
