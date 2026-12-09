package fixture.stubwidenedredirect.mixin;

import java.io.InputStream;
import java.util.LinkedHashMap;
import java.util.function.BiConsumer;

import fixture.stubwidenedredirect.Probe;
import net.minecraft.client.resources.language.ClientLanguage;
import net.minecraft.locale.Language;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Redirect;

@Mixin(ClientLanguage.class)
public abstract class LangLoaderMixin {
	@Redirect(
			method = "appendFrom(Ljava/lang/String;Ljava/util/List;Ljava/util/Map;)V",
			at = @At(value = "INVOKE", target = "Lnet/minecraft/locale/Language;loadFromJson(Ljava/io/InputStream;Ljava/util/function/BiConsumer;)V"))
	private static void onAppendFrom$saveSeparately(InputStream stream, BiConsumer<String, String> entryConsumer, String languageCode) {
		String prefix = languageCode + ":";
		if (Probe.separateEnabled) {
			BiConsumer<String, String> combined = entryConsumer.andThen((k, v) ->
					Probe.byLanguage.computeIfAbsent(languageCode, c -> new LinkedHashMap<>()).put(prefix + k, v));
			Language.loadFromJson(stream, combined);
		} else {
			Language.loadFromJson(stream, entryConsumer);
		}
	}
}
