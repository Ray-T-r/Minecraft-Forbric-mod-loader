package org.example.gauge.mixin;

import java.util.List;

import com.google.common.collect.ImmutableMap;
import fixture.pipbuilder.Named;
import net.minecraft.client.gui.render.GuiRenderer;
import net.minecraft.client.gui.render.pip.PictureInPictureRenderer;
import net.minecraft.client.renderer.feature.FeatureRenderDispatcher;
import net.minecraft.client.renderer.state.gui.GuiRenderState;
import net.minecraft.client.renderer.state.gui.pip.PictureInPictureRenderState;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;
import org.spongepowered.asm.mixin.injection.callback.LocalCapture;

/**
 * Injects at the builder's LAST call, buildOrThrow, capturing the builder as a local the old way (locals =
 * CAPTURE_FAILSOFT), and puts its own renderer into it — after the constructor's list is in, before the map is built.
 */
@Mixin(GuiRenderer.class)
public abstract class GaugeMixin {
	@Inject(method = "<init>", at = @At(value = "INVOKE", target = "Lcom/google/common/collect/ImmutableMap$Builder;buildOrThrow()Lcom/google/common/collect/ImmutableMap;"),
			locals = LocalCapture.CAPTURE_FAILSOFT)
	private void gauge$init(GuiRenderState renderState, FeatureRenderDispatcher dispatcher, List<PictureInPictureRenderer<?>> renderers,
			CallbackInfo ci, ImmutableMap.Builder<Class<? extends PictureInPictureRenderState>, PictureInPictureRenderer<?>> builder) {
		builder.put(Named.GaugeState.class, new Named("gauge", Named.GaugeState.class));
	}
}
