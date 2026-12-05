package net.neoforged.neoforge.client.model;

/** Hand-written stand-in: a value record, with the default the carrier's stub passes. */
public record ExtraFaceData(int color) {
	public static final ExtraFaceData DEFAULT = new ExtraFaceData(-1);
}
