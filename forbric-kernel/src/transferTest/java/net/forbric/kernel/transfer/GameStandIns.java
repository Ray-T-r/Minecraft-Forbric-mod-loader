package net.forbric.kernel.transfer;

import java.util.Map;

import org.objectweb.asm.ClassReader;
import org.objectweb.asm.ClassWriter;
import org.objectweb.asm.Opcodes;
import org.objectweb.asm.tree.ClassNode;
import org.objectweb.asm.tree.FieldInsnNode;
import org.objectweb.asm.tree.InsnNode;
import org.objectweb.asm.tree.MethodInsnNode;
import org.objectweb.asm.tree.MethodNode;
import org.objectweb.asm.tree.TypeInsnNode;
import org.objectweb.asm.tree.VarInsnNode;

/**
 * What a scenario loader needs, besides the kernel's own transforms, to bootstrap NeoForge's patched game well enough to
 * make real items, item stacks and both ecosystems' real item lookups, with no FML launch and no mixins:
 *
 * <ul>
 * <li>FML stand-ins. Four methods ask FML's current loader, which a unit test does not have; each gets the answer a
 * dedicated server with no mods would get from it (production, server side, no modded feature flags, no NeoForge
 * registry snapshot to take).</li>
 * <li>Fabric's variant caches. Fabric API's mixins make every Item and Fluid carry its blank-component variant
 * ({@code ItemVariantCache}, {@code FluidVariantCache}); its {@code ItemVariant.of} casts to them. The stand-in adds the
 * interface and a method that asks {@link VariantCaches}, which keeps one variant per object as the mixin does.</li>
 * </ul>
 */
final class GameStandIns {
	private GameStandIns() { }
	/** Internal owner + "." + method name → the body's answer: "true", "server" or "void". */
	private static final Map<String, String> FML = Map.of(
			"net/neoforged/fml/loading/FMLEnvironment.isProduction", "true",
			"net/neoforged/fml/loading/FMLEnvironment.getDist", "server",
			"net/neoforged/neoforge/common/util/flag/FeatureFlagLoader.loadModdedFlags", "void",
			"net/neoforged/neoforge/registries/GameData.vanillaSnapshot", "void");
	/** The class → its Fabric cache interface, getter, variant type and VariantCaches method. */
	private record Cache(String iface, String getter, String variant, String helper) { }
	private static final Map<String, Cache> CACHES = Map.of(
			"net/minecraft/world/item/Item", new Cache("net/fabricmc/fabric/impl/transfer/item/ItemVariantCache",
					"fabric_getCachedItemVariant", "net/fabricmc/fabric/api/transfer/v1/item/ItemVariant", "item"),
			"net/minecraft/world/level/material/Fluid", new Cache("net/fabricmc/fabric/impl/transfer/fluid/FluidVariantCache",
					"fabric_getCachedFluidVariant", "net/fabricmc/fabric/api/transfer/v1/fluid/FluidVariant", "fluid"));

	static boolean targets(String internalName) {
		return CACHES.containsKey(internalName) || FML.keySet().stream().anyMatch(key -> key.startsWith(internalName + "."));
	}

	static byte[] transform(String internalName, byte[] bytes) {
		if (!targets(internalName)) return bytes;
		ClassNode node = new ClassNode();
		new ClassReader(bytes).accept(node, 0);
		for (MethodNode method : node.methods) {
			String answer = FML.get(node.name + "." + method.name);
			if (answer == null) continue;
			method.instructions.clear();
			method.tryCatchBlocks.clear();
			method.localVariables = null;
			switch (answer) {
				case "true" -> { method.instructions.add(new InsnNode(Opcodes.ICONST_1)); method.instructions.add(new InsnNode(Opcodes.IRETURN)); }
				case "server" -> {
					method.instructions.add(new FieldInsnNode(Opcodes.GETSTATIC, "net/neoforged/api/distmarker/Dist", "DEDICATED_SERVER", "Lnet/neoforged/api/distmarker/Dist;"));
					method.instructions.add(new InsnNode(Opcodes.ARETURN));
				}
				default -> method.instructions.add(new InsnNode(Opcodes.RETURN));
			}
		}
		Cache cache = CACHES.get(node.name);
		if (cache != null) {
			node.interfaces.add(cache.iface());
			MethodNode getter = new MethodNode(Opcodes.ACC_PUBLIC, cache.getter(), "()L" + cache.variant() + ";", null, null);
			getter.instructions.add(new VarInsnNode(Opcodes.ALOAD, 0));
			getter.instructions.add(new MethodInsnNode(Opcodes.INVOKESTATIC, "net/forbric/kernel/transfer/VariantCaches", cache.helper(),
					"(Ljava/lang/Object;)Ljava/lang/Object;", false));
			getter.instructions.add(new TypeInsnNode(Opcodes.CHECKCAST, cache.variant()));
			getter.instructions.add(new InsnNode(Opcodes.ARETURN));
			node.methods.add(getter);
		}
		ClassWriter writer = new ClassWriter(ClassWriter.COMPUTE_MAXS);
		node.accept(writer);
		return writer.toByteArray();
	}
}
