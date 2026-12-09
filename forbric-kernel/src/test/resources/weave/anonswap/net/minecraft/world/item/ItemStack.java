package net.minecraft.world.item;

/**
 * Hand-written stand-in, not game code: an outer class whose two anonymous codecs the base numbers the other way round.
 *
 * <p>{@code MergedBaseAnonymousDrift.RELOCATED} records that vanilla's {@code ItemStack$1} -- the optional codec, written
 * in {@code createOptionalStreamCodec} around the patch codec it captures -- is at {@code $2} on NeoForge's base, and
 * vanilla's {@code $2} -- the wrapper a static field holds -- at {@code $1}; that is the only reason this name is used.
 * The layout is the BASE's: javac numbers the initializer's class {@code $1} and the method's {@code $2}, in source
 * order. Both classes have one method of the same name and descriptor, so nothing but where each was written and what
 * it captures tells them apart.
 */
public class ItemStack {
	public interface Codec {
		String encode(String input);
	}

	/** {@code $1}: the wrapper, vanilla's {@code $2}. It calls the optional codec once. */
	public static final Codec STREAM_CODEC = new Codec() {
		@Override
		public String encode(String input) {
			return "wrapper(" + OPTIONAL_STREAM_CODEC.encode(input) + ")";
		}
	};

	public static final Codec OPTIONAL_STREAM_CODEC = createOptionalStreamCodec(input -> "patch(" + input + ")");

	/** {@code $2}: vanilla's {@code $1}. Two calls of the codec it captures; a mod's {@code ordinal = 1} is the second. */
	static Codec createOptionalStreamCodec(Codec patchCodec) {
		return new Codec() {
			@Override
			public String encode(String input) {
				return patchCodec.encode("item") + "+" + patchCodec.encode(input);
			}
		};
	}
}
