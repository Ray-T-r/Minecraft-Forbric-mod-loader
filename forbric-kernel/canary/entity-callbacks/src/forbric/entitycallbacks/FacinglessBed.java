package forbric.entitycallbacks;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.level.BlockGetter;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.LevelReader;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.state.BlockState;
/** A NeoForge custom bed with {@code isBed == true} and no {@code HorizontalDirectionalBlock.FACING} property. */
public final class FacinglessBed extends Block {
 public FacinglessBed(Properties properties){super(properties);}
 @Override public boolean isBed(BlockState state,BlockGetter level,BlockPos pos,LivingEntity entity){return true;}
 @Override public Direction getBedDirection(BlockState state,LevelReader level,BlockPos pos){return Direction.NORTH;}
 @Override public void setBedOccupied(BlockState state,Level level,BlockPos pos,LivingEntity entity,boolean occupied){}
}
