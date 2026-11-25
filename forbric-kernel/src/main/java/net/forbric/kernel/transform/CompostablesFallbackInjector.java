/* Copyright 2026 The Forbric Project. Licensed under the Apache License, Version 2.0. */
package net.forbric.kernel.transform;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import net.forbric.kernel.util.ByteScan;
import net.forbric.kernel.util.ForbricLog;
import org.objectweb.asm.ClassReader;
import org.objectweb.asm.ClassWriter;
import org.objectweb.asm.Opcodes;
import org.objectweb.asm.tree.AbstractInsnNode;
import org.objectweb.asm.tree.ClassNode;
import org.objectweb.asm.tree.FieldInsnNode;
import org.objectweb.asm.tree.FieldNode;
import org.objectweb.asm.tree.InsnList;
import org.objectweb.asm.tree.InsnNode;
import org.objectweb.asm.tree.MethodInsnNode;
import org.objectweb.asm.tree.MethodNode;
import org.objectweb.asm.tree.TypeInsnNode;
import org.objectweb.asm.tree.VarInsnNode;
import net.forbric.kernel.util.Caught;

/**
 * A Fabric mod's compostables go in a composter again: NeoForge's composter asks vanilla's {@code COMPOSTABLES} map when
 * NeoForge's data map has no answer, through calls shaped the way vanilla made them.
 *
 * <p>Vanilla's {@code ComposterBlock} reads {@code COMPOSTABLES.containsKey(item)} in {@code useItemOn},
 * {@code insertItem} and {@code InputContainer.canPlaceItemThroughFace}, and {@code COMPOSTABLES.getFloat(item)} in
 * {@code addItem}. NeoForge replaced all four with {@code getValue(stack)}, its {@code neoforge:compostables} data map,
 * and in the game nothing reads the vanilla map any more. So fabric-content-registries'
 * {@code CompostableRegistry.add} put items where nobody looked, and BCLib's four {@code @WrapOperation}s on those
 * {@code containsKey}/{@code getFloat} calls (every item with a compostable trait) had nothing to attach to: by hand, by
 * hopper or by dropper, none of them composted.
 *
 * <p>At each of the four {@code getValue} calls — which stays, so NeoForge's answer and anything wrapping it are
 * untouched — the method now also makes the vanilla call, on {@code KernelCompostables.fallback()}, and takes its answer
 * only when the data map did not list the item. The call sits in the method it sat in on vanilla, with vanilla's
 * {@code stack.getItem()} argument, so a guest injector anchored on it binds in its own method as written (BCLib's
 * {@code useItemOn} handler is an instance method and its {@code InputContainer} one targets another class: neither
 * could have been moved into {@code getValue}). The call is made on every query, as vanilla made it, because a wrap
 * that extends the answer (BCLib's traits are never in the map) has to run on a miss. Straight-line code: no branch
 * and no frame is added. Its {@code getItem()} comes before {@code useItemOn}'s {@code awardStat} one, as vanilla's
 * did, so an injector counting {@code getItem} calls in NeoForge's body now counts one more there.
 *
 * <p>The fallback is not the whole vanilla map: {@code bootStrap}'s own {@code add} calls are recorded as they are
 * made, and an entry still holding vanilla's chance is hidden, so a datapack that removes a vanilla item from the data
 * map still keeps it out. A snapshot at the end of {@code bootStrap} would have called anything put in before it
 * vanilla; recording {@code add} from {@code bootStrap} alone does not count BCLib's {@code @Invoker} on the same
 * {@code add}. A mod that reads {@code COMPOSTABLES} itself — fabric-transfer's {@code ComposterWrapper} asks
 * {@code getFloat} before a pipe inserts — would disagree with the block, so a read of the map outside the game's own
 * classes ({@code getFloat} or {@code containsKey} straight on the field) goes to {@code KernelCompostables.effective()},
 * the block's own answer, as it is the block's answer on vanilla; writes still go to the map. Found by the read, not by
 * which mod makes it.
 * What a NeoForge mod still puts in the vanilla map (GlitchCore's {@code registerCompostable} does) is read on a miss
 * too, where NeoForge alone ignores it.
 *
 * <p>A farmer villager has the same split. Vanilla's {@code WorkAtComposter.compostItems} offers the composter what
 * {@code COMPOSTABLE_ITEMS.indexOf(stack.getItem())} finds; NeoForge's asks only
 * {@code stack.getData(NeoForgeDataMaps.COMPOSTABLES)} and its {@code canVillagerCompost}, and reads the list for
 * nothing but a size. fabric-api's {@code VillagerInteractionRegistries.registerCompostable} still swaps in a mutable
 * copy of that list (a {@code @Mutable} accessor) and adds to it, so no farmer composted a Fabric mod's item. The
 * static initialiser now hands the list it sets to {@code KernelCompostables.villagerVanilla}, and right after the
 * data map's answer is cast to {@code Compostable} the method makes vanilla's {@code indexOf} call again, with its
 * {@code stack.getItem()} argument, and passes both to {@code KernelCompostables.orVillager}: an item the list has
 * and the static initialiser's list did not is one a mod added, and a villager may compost it even where the data map
 * says no — the data map's {@code false} is its default for every compostable, not a decision about villagers. Vanilla's
 * own entries stay the data map's to decide, so a datapack that takes the seeds away from villagers still does.
 * Straight-line code again, no new local, so {@code @Local} captures by type still find what they found.
 *
 * <p>All or nothing per class, on the reviewed shape: exactly one {@code getValue} in each of the four methods, no
 * vanilla map call already there, and {@code add} calls in {@code bootStrap}; for the farmer, exactly one
 * {@code getData(COMPOSTABLES)} on a local {@code ItemStack} cast straight to {@code Compostable}, a method that asks
 * {@code canVillagerCompost} and does not already ask the list, and one store of the list in its static initialiser.
 * {@code -Dforbric.composterBridge=off} leaves every class as the base has it.
 */
public final class CompostablesFallbackInjector implements ClassTransformer {
	public static final String PROPERTY = "forbric.composterBridge";
	static final String COMPOSTER = "net.minecraft.world.level.block.ComposterBlock";
	static final String INPUT = "net.minecraft.world.level.block.ComposterBlock$InputContainer";
	static final String COMPOSTER_INTERNAL = "net/minecraft/world/level/block/ComposterBlock";
	static final String RUNTIME = "net/forbric/kernel/runtime/KernelCompostables";
	static final String MAP = "it/unimi/dsi/fastutil/objects/Object2FloatMap";
	static final String MAP_DESC = "L" + MAP + ";";
	static final String ITEM_STACK = "net/minecraft/world/item/ItemStack";
	static final String GET_VALUE_DESC = "(L" + ITEM_STACK + ";)F";
	static final String ADD_DESC = "(FLnet/minecraft/world/level/ItemLike;)V";
	static final String VILLAGER = "net.minecraft.world.entity.ai.behavior.WorkAtComposter";
	static final String LIST = "java/util/List";
	static final String LIST_FIELD = "COMPOSTABLE_ITEMS";
	static final String LIST_DESC = "L" + LIST + ";";
	static final String DATA_MAPS = "net/neoforged/neoforge/registries/datamaps/builtin/NeoForgeDataMaps";
	static final String DATA_MAP_TYPE_DESC = "Lnet/neoforged/neoforge/registries/datamaps/DataMapType;";
	static final String GET_DATA_DESC = "(" + DATA_MAP_TYPE_DESC + ")Ljava/lang/Object;";
	static final String COMPOSTABLE = "net/neoforged/neoforge/registries/datamaps/builtin/Compostable";
	static final String OR_VILLAGER_DESC = "(L" + COMPOSTABLE + ";L" + ITEM_STACK + ";I)L" + COMPOSTABLE + ";";
	private static final String BLOCK_COST = "a Fabric mod's compostables cannot go in a composter";
	private static final String VILLAGER_COST = "a farmer villager does not compost what a Fabric mod registered as villager-compostable";

	/** The three base block methods and the vanilla call each made: true for {@code containsKey}, false for {@code getFloat}. */
	static final Map<String, Boolean> COMPOSTER_SITES = Map.of("useItemOn", true, "insertItem", true, "addItem", false);

	/** One {@code getValue} call and the method whose instruction list holds it. */
	record Site(MethodNode method, MethodInsnNode getValue) {
	}

	/** The farmer's data-map ask: the {@code checkcast Compostable} of its answer and the local holding the stack it asked about. */
	record VillagerSite(MethodNode method, TypeInsnNode cast, int stack) {
	}

	static boolean enabled() {
		return !"off".equalsIgnoreCase(System.getProperty(PROPERTY, "on"));
	}

	@Override public String name() { return "forbric-composter-bridge"; }

	@Override public AnchorSet anchors() {
		if (!enabled()) return AnchorSet.scanned("vanilla's compostables map left unread by the base's composter with -D" + PROPERTY + "=off");
		return AnchorSet.of(
				new AnchorSet.Anchor(COMPOSTER, AnchorSet.Severity.REQUIRED,
						"a Fabric mod's compostables (CompostableRegistry, BCLib traits) cannot go in a composter by hand"),
				new AnchorSet.Anchor(INPUT, AnchorSet.Severity.REQUIRED,
						"a hopper or dropper cannot put a Fabric mod's compostables in a composter"),
				new AnchorSet.Anchor(VILLAGER, AnchorSet.Severity.REQUIRED,
						VILLAGER_COST + " (fabric-api's VillagerInteractionRegistries)"));
	}

	@Override public byte[] transform(String className, byte[] bytes, TransformContext context) {
		if (!enabled() || bytes == null || bytes.length == 0) return bytes;
		boolean block = COMPOSTER.equals(className) || INPUT.equals(className);
		boolean villager = VILLAGER.equals(className);
		if (!block && !villager
				&& (platform(className) || !ByteScan.contains(bytes, COMPOSTABLES_NEEDLE) || !ByteScan.contains(bytes, COMPOSTER_NEEDLE))) return bytes;
		ClassNode node = new ClassNode();
		new ClassReader(bytes).accept(node, 0);
		int edited = COMPOSTER.equals(className) ? repairComposter(node) : INPUT.equals(className) ? repairInput(node)
				: villager ? repairVillager(node) : repairMapReads(node);
		if (edited <= 0) return bytes;
		ClassWriter writer = new ClassWriter(ClassWriter.COMPUTE_MAXS);
		node.accept(writer);
		if (block) {
			ForbricLog.info("[Forbric/Composter] %s asks vanilla's compostables map (entries added or changed after bootstrap) "
					+ "where NeoForge's compostables data map has no answer — %d site(s)", className, edited);
		} else if (villager) {
			ForbricLog.info("[Forbric/Composter] %s asks vanilla's villager-compostable list (items added after its static initialiser) "
					+ "where NeoForge's compostables data map does not let a villager compost the item — %d site(s)", className, edited);
		} else {
			ForbricLog.info("[Forbric/Composter] %s's read(s) of vanilla's compostables map answer with the composter's own decision "
					+ "(NeoForge's data map, then the vanilla map) — %d site(s)", className, edited);
		}
		return writer.toByteArray();
	}

	/** {@code bootStrap}'s {@code add} calls are recorded, and the three block methods ask the fallback. */
	static int repairComposter(ClassNode composter) {
		if (calls(composter, RUNTIME)) return 0;   // already done
		MethodNode bootStrap = method(composter, "bootStrap", "()V");
		if (bootStrap == null) return declined(COMPOSTER, "bootStrap() is missing");
		List<MethodInsnNode> adds = new ArrayList<>();
		for (AbstractInsnNode insn : bootStrap.instructions) {
			if (insn instanceof MethodInsnNode call && call.getOpcode() == Opcodes.INVOKESTATIC && call.owner.equals(COMPOSTER_INTERNAL)
					&& call.name.equals("add") && call.desc.equals(ADD_DESC)) adds.add(call);
		}
		if (adds.isEmpty()) return declined(COMPOSTER, "bootStrap() makes no add(float, ItemLike) call to record");
		List<Site> sites = new ArrayList<>();
		List<Boolean> kinds = new ArrayList<>();
		for (Map.Entry<String, Boolean> wanted : COMPOSTER_SITES.entrySet()) {
			Site site = onlySite(composter, wanted.getKey());
			if (site == null) return declined(COMPOSTER, wanted.getKey() + " does not make exactly one ComposterBlock.getValue call "
					+ "and no vanilla-map call");
			sites.add(site);
			kinds.add(wanted.getValue());
		}
		// bootStrap: `dup2; invokestatic vanilla(FLItemLike;)V` before each add — the add still runs with its own arguments.
		for (MethodInsnNode add : adds) {
			InsnList record = new InsnList();
			record.add(new InsnNode(Opcodes.DUP2));
			record.add(new MethodInsnNode(Opcodes.INVOKESTATIC, RUNTIME, "vanilla", ADD_DESC, false));
			bootStrap.instructions.insertBefore(add, record);
		}
		for (int i = 0; i < sites.size(); i++) relay(sites.get(i), kinds.get(i));
		return sites.size();
	}

	static int repairInput(ClassNode input) {
		if (calls(input, RUNTIME)) return 0;
		Site site = onlySite(input, "canPlaceItemThroughFace");
		if (site == null) return declined(INPUT, "canPlaceItemThroughFace does not make exactly one ComposterBlock.getValue call "
				+ "and no vanilla-map call");
		relay(site, true);
		return 1;
	}

	/**
	 * The farmer: its static initialiser hands vanilla's list to {@code villagerVanilla} as it sets the field, and its one
	 * data-map ask makes vanilla's {@code COMPOSTABLE_ITEMS.indexOf(stack.getItem())} call right after the answer's
	 * {@code checkcast} and lets {@code orVillager} widen that answer.
	 */
	static int repairVillager(ClassNode villager) {
		if (calls(villager, RUNTIME)) return 0;
		FieldNode list = null;
		for (FieldNode field : villager.fields) {
			if (field.name.equals(LIST_FIELD) && field.desc.equals(LIST_DESC) && (field.access & Opcodes.ACC_STATIC) != 0) list = field;
		}
		if (list == null) return declined(VILLAGER, "it has no static List " + LIST_FIELD, VILLAGER_COST);
		MethodNode clinit = method(villager, "<clinit>", "()V");
		List<FieldInsnNode> stores = new ArrayList<>();
		if (clinit != null) {
			for (AbstractInsnNode insn : clinit.instructions) {
				if (insn instanceof FieldInsnNode put && put.getOpcode() == Opcodes.PUTSTATIC && listField(villager, put)) stores.add(put);
			}
		}
		if (stores.size() != 1) return declined(VILLAGER, "its static initialiser does not set " + LIST_FIELD + " exactly once", VILLAGER_COST);
		VillagerSite site = null;
		for (MethodNode method : villager.methods) {
			for (AbstractInsnNode insn : method.instructions) {
				if (!(insn instanceof MethodInsnNode call) || !call.name.equals("getData") || !call.desc.equals(GET_DATA_DESC)
						|| !(previousReal(call) instanceof FieldInsnNode type) || type.getOpcode() != Opcodes.GETSTATIC
						|| !type.owner.equals(DATA_MAPS) || !type.name.equals("COMPOSTABLES") || !type.desc.equals(DATA_MAP_TYPE_DESC)) continue;
				if (site != null) return declined(VILLAGER, "it asks NeoForge's compostables data map more than once", VILLAGER_COST);
				site = villagerSite(method, call, type);
				if (site == null) return declined(VILLAGER, "its data-map ask is not a local ItemStack's getData cast straight to Compostable",
						VILLAGER_COST);
			}
		}
		if (site == null) return declined(VILLAGER, "no method asks NeoForge's compostables data map", VILLAGER_COST);
		if (count(site.method(), COMPOSTABLE, "canVillagerCompost") == 0) {
			return declined(VILLAGER, site.method().name + " does not ask the data map's canVillagerCompost", VILLAGER_COST);
		}
		Boolean asks = asksList(villager, site.method());
		if (asks == null) return declined(VILLAGER, site.method().name + " cannot be analysed", VILLAGER_COST);
		if (asks) return declined(VILLAGER, site.method().name + " already asks " + LIST_FIELD + " about an item", VILLAGER_COST);

		// <clinit>: `dup; invokestatic villagerVanilla(List)V` before the store — the field still gets the list.
		InsnList record = new InsnList();
		record.add(new InsnNode(Opcodes.DUP));
		record.add(new MethodInsnNode(Opcodes.INVOKESTATIC, RUNTIME, "villagerVanilla", "(" + LIST_DESC + ")V", false));
		clinit.instructions.insertBefore(stores.get(0), record);
		// [compostable] aload s [c s] getstatic list [c s l] aload s [c s l s] getItem [c s l item] indexOf [c s i] orVillager [c']
		InsnList widen = new InsnList();
		widen.add(new VarInsnNode(Opcodes.ALOAD, site.stack()));
		widen.add(new FieldInsnNode(Opcodes.GETSTATIC, villager.name, LIST_FIELD, LIST_DESC));
		widen.add(new VarInsnNode(Opcodes.ALOAD, site.stack()));
		widen.add(new MethodInsnNode(Opcodes.INVOKEVIRTUAL, ITEM_STACK, "getItem", "()Lnet/minecraft/world/item/Item;", false));
		widen.add(new MethodInsnNode(Opcodes.INVOKEINTERFACE, LIST, "indexOf", "(Ljava/lang/Object;)I", true));
		widen.add(new MethodInsnNode(Opcodes.INVOKESTATIC, RUNTIME, "orVillager", OR_VILLAGER_DESC, false));
		site.method().instructions.insert(site.cast(), widen);
		return 1;
	}

	/**
	 * {@code aload s; getstatic COMPOSTABLES; invokevirtual ItemStack.getData; checkcast Compostable}, nothing else in
	 * between: the local {@code s} still holds the stack when the cast is done.
	 */
	private static VillagerSite villagerSite(MethodNode method, MethodInsnNode getData, FieldInsnNode type) {
		if (getData.getOpcode() != Opcodes.INVOKEVIRTUAL || !getData.owner.equals(ITEM_STACK)) return null;
		if (!(previousReal(type) instanceof VarInsnNode load) || load.getOpcode() != Opcodes.ALOAD) return null;
		if (!(nextReal(getData) instanceof TypeInsnNode cast) || cast.getOpcode() != Opcodes.CHECKCAST || !cast.desc.equals(COMPOSTABLE)) return null;
		return new VillagerSite(method, cast, load.var);
	}

	/**
	 * Whether {@code method} already hands {@code COMPOSTABLE_ITEMS} an item to look up ({@code indexOf},
	 * {@code lastIndexOf} or {@code contains} called on the field's value); null when its frames cannot be computed.
	 */
	private static Boolean asksList(ClassNode owner, MethodNode method) {
		org.objectweb.asm.tree.analysis.Frame<org.objectweb.asm.tree.analysis.SourceValue>[] frames;
		try {
			frames = new org.objectweb.asm.tree.analysis.Analyzer<>(new org.objectweb.asm.tree.analysis.SourceInterpreter()).analyze(owner.name, method);
		} catch (org.objectweb.asm.tree.analysis.AnalyzerException | RuntimeException unreadable) {
			Caught.expected(unreadable);
			return null;
		}
		for (int i = 0; i < method.instructions.size(); i++) {
			if (!(method.instructions.get(i) instanceof MethodInsnNode call) || frames[i] == null
					|| !(call.owner.equals(LIST) || call.owner.equals("java/util/Collection"))
					|| !(call.name.equals("indexOf") || call.name.equals("lastIndexOf") || call.name.equals("contains"))
					|| !call.desc.startsWith("(Ljava/lang/Object;)")) continue;
			for (AbstractInsnNode source : frames[i].getStack(frames[i].getStackSize() - 2).insns) {
				if (source instanceof FieldInsnNode field && field.getOpcode() == Opcodes.GETSTATIC && listField(owner, field)) return true;
			}
		}
		return false;
	}

	private static boolean listField(ClassNode owner, FieldInsnNode field) {
		return field.owner.equals(owner.name) && field.name.equals(LIST_FIELD) && field.desc.equals(LIST_DESC);
	}

	private static AbstractInsnNode previousReal(AbstractInsnNode insn) {
		AbstractInsnNode at = insn.getPrevious();
		while (at != null && at.getOpcode() < 0) at = at.getPrevious();
		return at;
	}

	private static AbstractInsnNode nextReal(AbstractInsnNode insn) {
		AbstractInsnNode at = insn.getNext();
		while (at != null && at.getOpcode() < 0) at = at.getNext();
		return at;
	}

	private static int count(MethodNode method, String owner, String name) {
		int n = 0;
		for (AbstractInsnNode insn : method.instructions) if (insn instanceof MethodInsnNode call && call.owner.equals(owner) && call.name.equals(name)) n++;
		return n;
	}

	private static final byte[] COMPOSTABLES_NEEDLE = ByteScan.needle("COMPOSTABLES");
	private static final byte[] COMPOSTER_NEEDLE = ByteScan.needle(COMPOSTER_INTERNAL);

	/** The game's own classes, which NeoForge compiled against the data map: their reads of the map are the platform's. */
	static boolean platform(String className) {
		return className.startsWith("net.minecraft.") || className.startsWith("com.mojang.") || className.startsWith("net.neoforged.")
				|| className.startsWith("net.minecraftforge.") || className.startsWith("net.forbric.");
	}

	/**
	 * A mod's reads of vanilla's {@code COMPOSTABLES} — {@code getFloat} or {@code containsKey} called straight on the
	 * field — read the block's own answer instead ({@code KernelCompostables.effective()}). A field read whose value is
	 * stored, duplicated or used for anything else (a {@code put} above all) stays the map.
	 */
	static int repairMapReads(ClassNode owner) {
		if (calls(owner, RUNTIME)) return 0;
		int edited = 0;
		for (MethodNode method : owner.methods) {
			if (method.instructions.size() == 0) continue;
			org.objectweb.asm.tree.analysis.Frame<org.objectweb.asm.tree.analysis.SourceValue>[] frames;
			try {
				frames = new org.objectweb.asm.tree.analysis.Analyzer<>(new org.objectweb.asm.tree.analysis.SourceInterpreter()).analyze(owner.name, method);
			} catch (org.objectweb.asm.tree.analysis.AnalyzerException | RuntimeException unreadable) {
				Caught.expected(unreadable);
				continue;
			}
			List<FieldInsnNode> reads = new ArrayList<>();
			for (int i = 0; i < method.instructions.size(); i++) {
				if (!(method.instructions.get(i) instanceof MethodInsnNode call) || frames[i] == null || !call.owner.equals(MAP)
						|| !(call.name.equals("getFloat") && call.desc.equals("(Ljava/lang/Object;)F")
								|| call.name.equals("containsKey") && call.desc.equals("(Ljava/lang/Object;)Z"))) continue;
				var receiver = frames[i].getStack(frames[i].getStackSize() - 2);
				if (receiver.insns.size() != 1 || !(receiver.insns.iterator().next() instanceof FieldInsnNode field)
						|| field.getOpcode() != Opcodes.GETSTATIC || !field.owner.equals(COMPOSTER_INTERNAL) || !field.name.equals("COMPOSTABLES")
						|| !field.desc.equals(MAP_DESC)) continue;
				AbstractInsnNode next = field.getNext();
				while (next != null && next.getOpcode() < 0) next = next.getNext();
				if (next == null || next.getOpcode() == Opcodes.DUP || next.getOpcode() == Opcodes.ASTORE) continue;
				if (!reads.contains(field)) reads.add(field);
			}
			for (FieldInsnNode read : reads) {
				method.instructions.set(read, new MethodInsnNode(Opcodes.INVOKESTATIC, RUNTIME, "effective", "()" + MAP_DESC, false));
				edited++;
			}
		}
		return edited;
	}

	/**
	 * Around {@code getValue(stack)} — {@code [stack]} before the call — keeps NeoForge's float and adds the vanilla call
	 * on the fallback: {@code [s] dup [s s] getValue [s f] swap [f s] fallback() [f s m] swap [f m s] getItem [f m item]
	 * containsKey|getFloat [f x] orContains|orChance [f']}.
	 */
	static void relay(Site site, boolean containsKey) {
		InsnList after = new InsnList();
		after.add(new InsnNode(Opcodes.SWAP));
		after.add(new MethodInsnNode(Opcodes.INVOKESTATIC, RUNTIME, "fallback", "()" + MAP_DESC, false));
		after.add(new InsnNode(Opcodes.SWAP));
		after.add(new MethodInsnNode(Opcodes.INVOKEVIRTUAL, ITEM_STACK, "getItem", "()Lnet/minecraft/world/item/Item;", false));
		if (containsKey) {
			after.add(new MethodInsnNode(Opcodes.INVOKEINTERFACE, MAP, "containsKey", "(Ljava/lang/Object;)Z", true));
			after.add(new MethodInsnNode(Opcodes.INVOKESTATIC, RUNTIME, "orContains", "(FZ)F", false));
		} else {
			after.add(new MethodInsnNode(Opcodes.INVOKEINTERFACE, MAP, "getFloat", "(Ljava/lang/Object;)F", true));
			after.add(new MethodInsnNode(Opcodes.INVOKESTATIC, RUNTIME, "orChance", "(FF)F", false));
		}
		site.method().instructions.insertBefore(site.getValue(), new InsnNode(Opcodes.DUP));
		site.method().instructions.insert(site.getValue(), after);
	}

	/** The one {@code getValue} call in the one method named {@code name}, when that method makes no vanilla-map call. */
	static Site onlySite(ClassNode owner, String name) {
		MethodNode found = null;
		for (MethodNode method : owner.methods) {
			if (!method.name.equals(name)) continue;
			if (found != null) return null;
			found = method;
		}
		if (found == null) return null;
		MethodInsnNode site = null;
		for (AbstractInsnNode insn : found.instructions) {
			if (!(insn instanceof MethodInsnNode call)) continue;
			if (call.owner.equals(MAP) && (call.name.equals("containsKey") || call.name.equals("getFloat"))) return null;
			if (call.getOpcode() == Opcodes.INVOKESTATIC && call.owner.equals(COMPOSTER_INTERNAL) && call.name.equals("getValue")
					&& call.desc.equals(GET_VALUE_DESC)) {
				if (site != null) return null;
				site = call;
			}
		}
		return site == null ? null : new Site(found, site);
	}

	private static boolean calls(ClassNode node, String owner) {
		for (MethodNode method : node.methods) {
			for (AbstractInsnNode insn : method.instructions) if (insn instanceof MethodInsnNode call && call.owner.equals(owner)) return true;
		}
		return false;
	}

	private static MethodNode method(ClassNode node, String name, String desc) {
		for (MethodNode method : node.methods) if (method.name.equals(name) && method.desc.equals(desc)) return method;
		return null;
	}

	private static int declined(String className, String reason) {
		return declined(className, reason, BLOCK_COST);
	}

	private static int declined(String className, String reason, String cost) {
		ForbricLog.warn("[Forbric/Composter] left %s as the base has it: %s — %s", className, reason, cost);
		return -1;
	}
}
