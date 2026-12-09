package net.minecraft.client.resources.language;

import java.io.ByteArrayInputStream;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import net.minecraft.locale.Language;

public class ClientLanguage {
	public final Map<String, String> storage;
	public final Map<String, String> components;

	private ClientLanguage(Map<String, String> storage, Map<String, String> components) {
		this.storage = storage;
		this.components = components;
	}

	public static ClientLanguage loadFrom(String languageCode, List<String> entries) {
		Map<String, String> storage = new LinkedHashMap<>();
		Map<String, String> components = new LinkedHashMap<>();
		appendFrom(languageCode, entries, storage, components);
		return new ClientLanguage(storage, components);
	}

	private static void appendFrom(String languageCode, List<String> resources, Map<String, String> storage) {
		appendFrom(languageCode, resources, storage, new LinkedHashMap<>());
	}

	private static void appendFrom(String languageCode, List<String> resources, Map<String, String> storage,
			Map<String, String> components) {
		for (String payload : resources) {
			InputStream stream = new ByteArrayInputStream(payload.getBytes(StandardCharsets.UTF_8));
			Language.loadFromJson(stream, storage::put, components::put);
		}
	}
}
