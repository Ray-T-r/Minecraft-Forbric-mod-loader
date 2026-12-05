package net.minecraft.core.component;

/** Stand-in: a component type is known by its id, which the trace prints. */
public final class DataComponentType<T> {
	public final String id;

	public DataComponentType(String id) {
		this.id = id;
	}
}
