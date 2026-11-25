package fixture.stubrebindwrap.mixin;

import com.llamalad7.mixinextras.injector.wrapmethod.WrapMethod;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import net.minecraft.world.entity.LivingEntity;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;

/**
 * A wrap written against vanilla, where randomTeleport(DDDZ)Z is the one method of that name and carries the body: it
 * records vanilla's arguments and hands the call on with x moved by ten (Iris' shape: it calls its original).
 */
@Mixin(LivingEntity.class)
public abstract class TeleportWrapMixin {
	@Shadow @Final public StringBuilder trace;

	@WrapMethod(method = "randomTeleport")
	private boolean stubrebindwrap$teleport(double x, double y, double z, boolean broadcast, Operation<Boolean> original) {
		trace.append("wrap(").append(x).append(',').append(y).append(',').append(z).append(',').append(broadcast).append(");");
		return original.call(x + 10, y, z, broadcast);
	}
}
