package fixture.stubwidenedredirect;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import net.minecraft.client.resources.language.ClientLanguage;

public final class Probe {
	public static boolean separateEnabled = true;
	public static final Map<String, Map<String, String>> byLanguage = new LinkedHashMap<>();

	public static String run() {
		byLanguage.clear();
		separateEnabled = true;
		ClientLanguage first = ClientLanguage.loadFrom("en_us", List.of("plain=hello\ncomp:rich=gold\n"));
		separateEnabled = false;
		ClientLanguage second = ClientLanguage.loadFrom("fr_fr", List.of("plain=bonjour\ncomp:rich=or\n"));
		return "first[str=" + first.storage + " comp=" + first.components + "] "
				+ "second[str=" + second.storage + " comp=" + second.components + "] "
				+ "saved=" + byLanguage;
	}
}
