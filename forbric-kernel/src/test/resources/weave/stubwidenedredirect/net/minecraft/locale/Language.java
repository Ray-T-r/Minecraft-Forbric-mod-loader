package net.minecraft.locale;

import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.util.function.BiConsumer;

public class Language {
	public static void loadFromJson(InputStream stream, BiConsumer<String, String> output) {
		loadFromJson(stream, output, (k, v) -> {});
	}

	public static void loadFromJson(InputStream stream, BiConsumer<String, String> output,
			BiConsumer<String, String> componentOutput) {
		try {
			String raw = new String(stream.readAllBytes(), StandardCharsets.UTF_8);
			for (String line : raw.split("\n")) {
				if (line.isEmpty()) continue;
				int eq = line.indexOf('=');
				if (eq < 0) continue;
				String key = line.substring(0, eq);
				String value = line.substring(eq + 1);
				if (key.startsWith("comp:")) componentOutput.accept(key.substring(5), value);
				else output.accept(key, value);
			}
		} catch (IOException e) {
			throw new UncheckedIOException(e);
		}
	}
}
