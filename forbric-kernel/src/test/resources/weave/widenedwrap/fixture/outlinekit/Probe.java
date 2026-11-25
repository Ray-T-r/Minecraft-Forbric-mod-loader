package fixture.outlinekit;

import net.minecraft.client.renderer.OutlineExtractor;
import net.minecraft.core.BlockPos;

/** Extracts one plain and one detailed outline and reports what each was built with and how often the wrap ran. */
public class Probe {
	public static int wraps;

	public String probe() {
		wraps = 0;
		OutlineExtractor extractor = new OutlineExtractor();
		String plain = String.valueOf(extractor.extractOutline(new BlockPos(1, 2, 3), false));
		String detailed = String.valueOf(extractor.extractOutline(new BlockPos(4, 5, 6), true));
		return "plain=" + plain + " detailed=" + detailed + " wraps=" + wraps;
	}
}
