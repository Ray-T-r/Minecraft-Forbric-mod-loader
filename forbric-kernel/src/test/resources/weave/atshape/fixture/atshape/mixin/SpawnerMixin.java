package fixture.atshape.mixin;

import fixture.atshape.Spawner;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Redirect;
import org.spongepowered.asm.mixin.injection.Slice;

/**
 * Written exactly as a mod writes a @Redirect, compiled against the Mixin the kernel runs (0.17.4), whose
 * {@code Redirect.at()} and {@code slice()} are arrays: the class file carries {@code at=[@At(...)]} the way
 * architectury-fabric's MixinNaturalSpawner does, and {@code slice=[@Slice(...)]}.
 */
@Mixin(Spawner.class)
public abstract class SpawnerMixin {
	@Redirect(method = "spawn", at = @At(value = "INVOKE", target = "Lfixture/atshape/Spawner;limit()I"))
	private int raiseLimit(Spawner self) {
		return 64;
	}

	@Redirect(method = "pair", at = {@At(value = "INVOKE", target = "Lfixture/atshape/Spawner;left()I"),
			@At(value = "INVOKE", target = "Lfixture/atshape/Spawner;right()I")})
	private int both(Spawner self) {
		return 7;
	}

	@Redirect(method = "sliced", at = @At(value = "INVOKE", target = "Lfixture/atshape/Spawner;limit()I"),
			slice = @Slice(from = @At(value = "INVOKE", target = "Lfixture/atshape/Spawner;marker()V")))
	private int afterMarker(Spawner self) {
		return 64;
	}
}
