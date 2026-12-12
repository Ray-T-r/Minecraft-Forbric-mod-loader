/* Copyright 2026 The Forbric Project. Licensed under the Apache License, Version 2.0. */
package net.forbric.kernel.mixin;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.BiConsumer;
import java.util.function.Function;

import org.objectweb.asm.Opcodes;
import org.objectweb.asm.Type;
import org.objectweb.asm.tree.AbstractInsnNode;
import org.objectweb.asm.tree.AnnotationNode;
import org.objectweb.asm.tree.ClassNode;
import org.objectweb.asm.tree.FieldInsnNode;
import org.objectweb.asm.tree.FrameNode;
import org.objectweb.asm.tree.InsnList;
import org.objectweb.asm.tree.InsnNode;
import org.objectweb.asm.tree.InvokeDynamicInsnNode;
import org.objectweb.asm.tree.JumpInsnNode;
import org.objectweb.asm.tree.LabelNode;
import org.objectweb.asm.tree.LdcInsnNode;
import org.objectweb.asm.tree.LocalVariableNode;
import org.objectweb.asm.tree.MethodInsnNode;
import org.objectweb.asm.tree.MethodNode;
import org.objectweb.asm.tree.TypeInsnNode;
import org.objectweb.asm.tree.VarInsnNode;

import net.forbric.api.CompatibilityFinding;
import net.forbric.api.Ecosystem;
import net.forbric.kernel.util.Caught;
import net.forbric.kernel.util.ForbricLog;

/**
 * Moves a mod's injector off a carrier-added delegating stub onto the method that carries the body, when the mod was
 * compiled against a class where that signature was the body.
 *
 * <p>Mixin binds a selector without a descriptor to the FIRST declared method of that name (the selector's default
 * quantifier is one match; {@code TargetSelectors} stops there), and one with a descriptor to exactly that method. A
 * carrier that widened a vanilla method usually kept vanilla's signature in place as a stub —
 * {@code Player.getDestroySpeed(BlockState)} is {@code return getDestroySpeed(state, null)} on NeoForge's base — and
 * put the body in the new overload after it. A Fabric mod was compiled against vanilla, where that one method IS the
 * body, so its injector lands on the stub: an anchor inside the body is simply missing, and a {@code HEAD} or
 * {@code RETURN} injection runs only when something calls the stub. Nothing on NeoForge's base calls
 * {@code getDestroySpeed(BlockState)}: architectury's and Collective's break-speed events never fired.
 *
 * <p>The injector's selector moves to the delegate. A handler that captures the target's arguments is wrapped: the
 * outer takes the delegate's parameters and hands the original the stub's, read off the stub's own delegation call —
 * each stub parameter must reach the call unchanged, or nothing moves. Kept exactly:
 * <ul>
 *   <li>only along a row of {@code carrier-stubs.txt}: the stub's signature is vanilla's and the overload is the
 *       carrier's. Vanilla keeps stub-and-overload pairs of its own ({@code Minecraft.disconnect(Screen, boolean)}
 *       forwarding to the three-argument one) and a mod that chose the short one there meant it;</li>
 *   <li>only for a mod whose own platform ran that selector on code. A Fabric mod was compiled against vanilla, so
 *       it moves along every row. A NeoForge mod moves only where NeoForge's own patched class has vanilla's
 *       signature as the body (or, for a name-only selector, only the widened overload) — the row's {@code neo=}
 *       column. On NeoForge's own base that is only where a vanilla twin made the stub (AxeItem's
 *       {@code evaluateNewBlockState}); a NeoForge mod on NeoForge's own stubs gets what it gets natively. (While
 *       Forbric loaded MinecraftForge mods a {@code forge=} column moved theirs: fusion's sprite capture on
 *       {@code ModelManager.loadModels} sat on a forwarding stub nothing calls.)
 *       {@code -Dforbric.mixinStubRebind.forgeFamily=off} moves Fabric mods' injectors only;</li>
 *   <li>only a PURE stub: loads, constants, fields, lambdas and method references (a constant when they capture
 *       nothing — NeoForge's {@code Language.loadFromJson(InputStream, BiConsumer)} passes a no-op component consumer;
 *       {@code EntityFluidInteraction.update(Entity, boolean)} wraps its flag in the {@code Predicate} its body takes)
 *       and argument construction — objects, and calls whose result is an argument: what vanilla's body computed
 *       inline and the carrier now computes first, {@code Player.doSweepAttack}'s
 *       {@code target.getBoundingBox().inflate(1, 0.25, 1)} or {@code Entity.restituteMovementAfterCollisions}'
 *       {@code getOnPosLegacy()} — then one call to a same-name overload of the same class and static-ness, returning
 *       its result unchanged; the overload must have a body (an interface default forwarding to an abstract overload
 *       is no stub). A call whose result is not passed on is the stub doing something else, and makes it none;</li>
 *   <li>every {@code INVOKE}/{@code FIELD}/{@code NEW} anchor absent from the stub and present in the delegate
 *       ({@code HEAD}, {@code RETURN} and {@code TAIL} are equivalent on both: the stub returns what the delegate
 *       returns);</li>
 *   <li>{@code @Inject} capturing nothing or exactly the stub's arguments, no locals capture — a captured argument the
 *       stub does not pass on as itself only when the handler's code never loads it, and the outer hands it its type's
 *       zero: subtle-effects' fluid-height hook captures {@code EntityFluidInteraction.update(Entity, boolean)}'s flag,
 *       which the stub wraps in the {@code Predicate} the body takes, and never reads it; left on the stub, its
 *       {@code accumulateCurrent} anchor was missing ({@code -Dforbric.mixinStubRebind.unreadArgs=off} keeps such a
 *       handler on the stub); a MixinExtras
 *       {@code @Local} by a name the delegate's local variable table has in that type, or by its type alone (no name,
 *       ordinal, index or argsOnly) when, at every {@code INVOKE}/{@code FIELD} anchor in the delegate, exactly one
 *       local slot is of that type as Mixin's own walk down the method types it, the table names it there and that
 *       walk still holds it — MixinExtras then picks that one and nothing else. fusion's overlay-model hook takes the {@code ModelDiscovery} of
 *       {@code ModelManager.discoverModelDependencies} that way: the body is NeoForge's four-argument overload, where
 *       {@code result} is the only one ({@code -Dforbric.mixinStubRebind.typedLocal=off} leaves these where they
 *       are); an argsOnly {@code @Local} (by type, or type and ordinal) when the stub argument it picks is passed
 *       through as the delegate argument the same rule picks; a {@code @Share} in the mixin's own namespace only when
 *       every handler sharing that key on the stub moves to the same body, since MixinExtras allocates one value per
 *       target method. owo's lang hooks (a de-nesting wrap on {@code JsonObject.entrySet}, a rich-text wrap on
 *       {@code GsonHelper.convertToString} and a skip on {@code BiConsumer.accept}) pass three flags between them that
 *       way on {@code Language.loadFromJson}, whose body is NeoForge's three-argument overload; left on the stub,
 *       none of them attached and NeoForge rejected owo's nested keys, dropping every owo-based mod's whole lang file
 *       ({@code -Dforbric.mixinStubRebind.shared=off} leaves these where they are). No {@code @Group}, and never more
 *       anchors in the body than the injector's {@code allow};</li>
 *   <li>the {@code @At}-driven kinds only when every parameter past the injector's own contract — the value it
 *       modifies, or the receiver and arguments of the call it replaces or wraps — is a capture of the stub's LEADING
 *       arguments that the stub passes to the delegate at the same positions. Mixin lets any of these kinds take a
 *       prefix of the target's arguments after its own, and the rule used to read every one of them as part of the
 *       call: torrential's {@code @ModifyReturnValue} on {@code FuelValues.vanillaBurnTimes(Provider, FeatureFlagSet,
 *       int)} captures all three, the stub feeds the first two into a {@code Builder}, and moving it to
 *       {@code (Builder, int)} made MixinExtras reject the handler and the whole required mixin with it. It now
 *       stays where it binds. By default that is no stub any more: NativeConstructorFacadeRestorer gives the method
 *       its native body back, so nothing moves and the handler attaches where the mod's own platform runs it (the
 *       final-application ledger reads that shape, not this table). With
 *       {@code -Dforbric.nativeConstructorFacades=off} it stays on the base's stub and is reported SUSPECTED: it then
 *       runs only where something calls the stub. NeoForge's dedicated server builds its fuel without calling it; the kernel's fuel bridge
 *       ({@code KernelFabricFuel.throughVanillaReturnHooks}) now calls it there, so this one runs on both sides unless
 *       {@code -Dforbric.fabricFuel.returnHooks=off} ({@code -Dforbric.mixinStubRebind.stubFinding=off} drops the
 *       finding); puzzleslib's {@code getDestroySpeed(float, BlockState)} still moves,
 *       because the stub passes its {@code BlockState} straight through as the delegate's first argument. When the
 *       contract's size cannot be told, nothing moves;</li>
 *   <li>a {@code @ModifyVariable} only by one {@code name} (never {@code ordinal}/{@code index}, which count locals by
 *       type across a body the carrier widened), at {@code LOAD}/{@code STORE} with no slice, when the stub has no
 *       local of that name and the delegate's table has it in one slot of the handler's type, accessed while live more
 *       times than the {@code @At}'s ordinal. torrential's Conduit Power mining bonus names {@code speed} in
 *       {@code Player.getDestroySpeed}; the carrier's stub has no {@code speed}, the body is the overload the game calls,
 *       and the bonus silently never applied. One discriminated by {@code ordinal} alone moves only with the slot it
 *       reads pinned as its {@code index}: the native method's ordinal-picked local and exactly one non-added local of
 *       the delegate holding the same values ({@link #ordinalLocalPinned}) — puzzleslib's explosion hook spares entities
 *       in vanilla's {@code hurtEntities()}, where on NeoForge's overload the same ordinal would pick the blocks. An
 *       {@code argsOnly} one at {@code HEAD}, by its ordinal among the arguments of its type, moves when the stub hands
 *       that argument to the delegate unchanged as the one the same ordinal picks there ({@link #headArgumentMoved}):
 *       architectury's tooltip position modifiers on vanilla's {@code tooltip}.
 *       {@code -Dforbric.mixinStubRebind.modifyVariable=off} leaves these where they are;</li>
 *   <li>a MixinExtras {@code @WrapMethod} — the wrap of the whole method vanilla's signature named — only off a stub
 *       that works nothing out (every stub argument reaches the body unchanged, the body's others are constants), with
 *       a handler of the stub's arguments, its {@code Operation} and {@code @Share}s ({@link #wrapPlan}). The outer takes
 *       the body's arguments and hands the handler the stub's with an {@code Operation} that passes the body's others on
 *       as the call passed them. A handler that never loads its {@code Operation} replaces the method, so it runs only for
 *       calls that pass what the stub passes, compared at run time, and moves only where each such constant can be
 *       compared: Sodium's side-face baking on {@code ItemModelGenerator.bakeSideFaces}, a stub nothing calls, never ran,
 *       and now runs for every vanilla-equivalent call while NeoForge's calls with face data of their own keep its body.
 *       {@code -Dforbric.mixinStubRebind.wrapMethod=off} leaves these where they are.</li>
 * </ul>
 * {@code -Dforbric.mixinStubRebind=off} leaves every selector as compiled.
 */
public final class MixinStubRebind {
	public static final String PROPERTY = "forbric.mixinStubRebind";
	/** {@code -Dforbric.mixinStubRebind.modifyVariable=off}: no {@code @ModifyVariable} moves; everything else still does. */
	public static final String MODIFY_VARIABLE_PROPERTY = "forbric.mixinStubRebind.modifyVariable";
	/**
	 * {@code -Dforbric.mixinStubRebind.captures=off}: the {@code @At}-driven kinds move (here and in MixinRetarget's R1)
	 * as they did before trailing captures were told apart — an A/B switch; with it torrential's fuel hook fails again.
	 */
	public static final String CAPTURES_PROPERTY = "forbric.mixinStubRebind.captures";
	/**
	 * {@code -Dforbric.mixinStubRebind.sugarBoundary=off}: any parameter annotation ends a handler's call part (here and
	 * in MixinRetarget's R1), and one in that part keeps the injector on the stub, as before.
	 */
	public static final String SUGAR_BOUNDARY_PROPERTY = "forbric.mixinStubRebind.sugarBoundary";
	/** {@code -Dforbric.mixinStubRebind.stubFinding=off}: a handler its captures keep on a stub is not reported. */
	public static final String STUB_FINDING_PROPERTY = "forbric.mixinStubRebind.stubFinding";
	/**
	 * {@code -Dforbric.mixinStubRebind.forgeFamily=off}: only Fabric mods' injectors move, as before the carrier column.
	 * It gates NeoForge mods' moves only now; the name stays (D31), a rename is later naming work.
	 */
	public static final String FORGE_FAMILY_PROPERTY = "forbric.mixinStubRebind.forgeFamily";
	/** {@code -Dforbric.mixinStubRebind.typedLocal=off}: a handler with a by-type-only {@code @Local} stays on the stub. */
	public static final String TYPED_LOCAL_PROPERTY = "forbric.mixinStubRebind.typedLocal";
	/** {@code -Dforbric.mixinStubRebind.shared=off}: a handler with a {@code @Share} or an argsOnly {@code @Local} stays on the stub. */
	public static final String SHARED_PROPERTY = "forbric.mixinStubRebind.shared";
	/** {@code -Dforbric.mixinStubRebind.allow=off}: an injector moves whatever its {@code allow} says, as before (A/B only). */
	public static final String ALLOW_PROPERTY = "forbric.mixinStubRebind.allow";
	/** {@code -Dforbric.mixinStubRebind.cancellable=off}: a handler with a {@code @Cancellable} callback stays on the stub. */
	public static final String CANCELLABLE_PROPERTY = "forbric.mixinStubRebind.cancellable";
	/** {@code -Dforbric.mixinStubRebind.slice=off}: a {@code @ModifyVariable} with a slice stays on the stub. */
	public static final String SLICE_PROPERTY = "forbric.mixinStubRebind.slice";
	/**
	 * {@code -Dforbric.mixinStubRebind.unreadArgs=off}: an {@code @Inject} capturing a stub argument the body is not
	 * handed stays on the stub even when the handler never reads it, as before.
	 */
	public static final String UNREAD_ARGS_PROPERTY = "forbric.mixinStubRebind.unreadArgs";
	/** {@code -Dforbric.mixinStubRebind.wrapMethod=off}: no {@code @WrapMethod} moves off a stub, as before. */
	public static final String WRAP_METHOD_PROPERTY = "forbric.mixinStubRebind.wrapMethod";
	/**
	 * {@code -Dforbric.mixinStubRebind.widened=off}: an injector on a stub whose {@code @At} call was widened in the
	 * delegate stays on the stub, as before.
	 */
	public static final String WIDENED_PROPERTY = "forbric.mixinStubRebind.widened";
	/**
	 * {@code -Dforbric.mixinStubRebind.renamed=off}: renamed+widened pure forwarding stubs (e.g.
	 * {@code scanDirectory -> scanDirectoryWithModifier}) are not rebound.
	 */
	public static final String RENAMED_PROPERTY = "forbric.mixinStubRebind.renamed";

	private static boolean cancellableEnabled() {
		return !"off".equalsIgnoreCase(System.getProperty(CANCELLABLE_PROPERTY, "on"));
	}

	private static boolean sliceEnabled() {
		return !"off".equalsIgnoreCase(System.getProperty(SLICE_PROPERTY, "on"));
	}

	private static boolean unreadArgsEnabled() {
		return !"off".equalsIgnoreCase(System.getProperty(UNREAD_ARGS_PROPERTY, "on"));
	}

	private static boolean wrapMethodEnabled() {
		return !"off".equalsIgnoreCase(System.getProperty(WRAP_METHOD_PROPERTY, "on"));
	}

	static boolean widenedEnabled() {
		return !"off".equalsIgnoreCase(System.getProperty(WIDENED_PROPERTY, "on"));
	}

	static boolean renamedEnabled() {
		return !"off".equalsIgnoreCase(net.forbric.kernel.util.ForbricSwitches.get(RENAMED_PROPERTY, "on"));
	}

	/** Table key for {@code stub -> delegate}: {@code owner#stubNameDesc -> [delegateName]delegateDesc}. */
	static String stubRowKey(String owner, MethodNode stub, MethodNode delegate) {
		return owner + "#" + stub.name + stub.desc + " -> "
				+ (delegate.name.equals(stub.name) ? delegate.desc : delegate.name + delegate.desc);
	}

	private static final String INJECT = "Lorg/spongepowered/asm/mixin/injection/Inject;";
	private static final String CALLBACK_INFO = "Lorg/spongepowered/asm/mixin/injection/callback/CallbackInfo;";
	private static final String CALLBACK_INFO_RETURNABLE = "Lorg/spongepowered/asm/mixin/injection/callback/CallbackInfoReturnable;";
	private static final String LOCAL = "Lcom/llamalad7/mixinextras/sugar/Local;";
	private static final String SHARE = "Lcom/llamalad7/mixinextras/sugar/Share;";
	private static final String CANCELLABLE = "Lcom/llamalad7/mixinextras/sugar/Cancellable;";
	private static final String REDIRECT = "Lorg/spongepowered/asm/mixin/injection/Redirect;";
	private static final String GROUP = "Lorg/spongepowered/asm/mixin/injection/Group;";
	private static final String DEFINITION = "Lcom/llamalad7/mixinextras/expression/Definition;";
	private static final String MODIFY_VARIABLE = "Lorg/spongepowered/asm/mixin/injection/ModifyVariable;";
	private static final String MODIFY_ARG = "Lorg/spongepowered/asm/mixin/injection/ModifyArg;";
	private static final String MODIFY_ARGS = "Lorg/spongepowered/asm/mixin/injection/ModifyArgs;";
	private static final String WRAP_OPERATION = "Lcom/llamalad7/mixinextras/injector/wrapoperation/WrapOperation;";
	private static final String OPERATION = "Lcom/llamalad7/mixinextras/injector/wrapoperation/Operation;";
	private static final String WRAP_METHOD = "Lcom/llamalad7/mixinextras/injector/wrapmethod/WrapMethod;";
	/** Kinds whose own contract is ONE value: the one they modify, or {@code @ModifyArgs}' {@code Args}. */
	private static final Set<String> ONE_VALUE = Set.of(
			"Lcom/llamalad7/mixinextras/injector/ModifyReturnValue;",
			"Lcom/llamalad7/mixinextras/injector/ModifyExpressionValue;",
			"Lorg/spongepowered/asm/mixin/injection/ModifyConstant;",
			MODIFY_VARIABLE,
			MODIFY_ARGS);
	/** Kinds whose own contract is the receiver and arguments of the access they replace or guard. */
	private static final Set<String> CALL_SHAPED = Set.of(
			REDIRECT,
			"Lcom/llamalad7/mixinextras/injector/WrapWithCondition;",
			"Lcom/llamalad7/mixinextras/injector/v2/WrapWithCondition;",
			WRAP_OPERATION);
	private static final Set<String> LOCAL_POINTS = Set.of("LOAD", "STORE");
	private static final Set<String> CALL_POINTS = Set.of("INVOKE", "INVOKE_ASSIGN", "INVOKE_STRING", "FIELD", "NEW");
	private static final Set<String> EDGE_POINTS = Set.of("HEAD", "RETURN", "TAIL");

	/** The shipped table of carrier-added stubs; CarrierStubCensusTest pins it to the staged artifacts. */
	static final String TABLE = "/net/forbric/kernel/mixin/carrier-stubs.txt";
	/** {@code owner#stubNameDesc -> delegateDesc} → what each Forge family was compiled against there. */
	private static volatile Map<String, Row> carrierStubs;

	/** Mixin class (internal name) → the ecosystem of the mod whose config declares it; filled as configs are read. */
	private static final Map<String, Ecosystem> ECOSYSTEMS = new ConcurrentHashMap<>();
	/** Mixin class (internal name) → the config that declares it, so a finding can name the mod. */
	private static final Map<String, String> CONFIGS = new ConcurrentHashMap<>();
	/**
	 * A config's mixin package (internal name) → the ecosystem of the mod that owns the config, and → the config. Mixin
	 * takes every mixin of a config from its package, the ones a config plugin adds from {@code getMixins()} too, and those
	 * are in no list the kernel reads; the package is how they are known to be the config's.
	 */
	private static final Map<String, Ecosystem> PACKAGE_ECOSYSTEMS = new ConcurrentHashMap<>();
	private static final Map<String, String> PACKAGE_CONFIGS = new ConcurrentHashMap<>();
	/** Packages two configs of different ecosystems (or, for {@link #PACKAGE_CONFIGS}, any two configs) declare. */
	private static final java.util.Set<String> SHARED_PACKAGES = ConcurrentHashMap.newKeySet();
	private static final java.util.Set<String> SHARED_CONFIG_PACKAGES = ConcurrentHashMap.newKeySet();

	private MixinStubRebind() {
	}

	static boolean enabled() {
		return !"off".equalsIgnoreCase(System.getProperty(PROPERTY, "on"));
	}

	static boolean modifyVariableEnabled() {
		return !"off".equalsIgnoreCase(System.getProperty(MODIFY_VARIABLE_PROPERTY, "on"));
	}

	static boolean capturesGuarded() {
		return !"off".equalsIgnoreCase(System.getProperty(CAPTURES_PROPERTY, "on"));
	}

	static boolean forgeFamilyEnabled() {
		return !"off".equalsIgnoreCase(System.getProperty(FORGE_FAMILY_PROPERTY, "on"));
	}

	static boolean typedLocalEnabled() {
		return !"off".equalsIgnoreCase(System.getProperty(TYPED_LOCAL_PROPERTY, "on"));
	}

	static boolean sharedEnabled() {
		return !"off".equalsIgnoreCase(System.getProperty(SHARED_PROPERTY, "on"));
	}

    /** The config that declares {@code internalName}, or, for a mixin its config's plugin added, the one config of its package. */
    public static String configOf(String internalName){
        if(internalName==null)return null;
        String direct=CONFIGS.get(internalName);
        if(direct!=null)return direct;
        for(String p=parent(internalName);p!=null;p=parent(p)){
            if(SHARED_CONFIG_PACKAGES.contains(p))return null;
            String config=PACKAGE_CONFIGS.get(p);
            if(config!=null)return config;
        }
        return null;
    }

	/** Records which family's mod declared {@code mixinInternalName}; null when the config's owner is ambiguous. */
	public static void noteEcosystem(String mixinInternalName, Ecosystem ecosystem) {
		if (mixinInternalName != null && ecosystem != null) ECOSYSTEMS.put(mixinInternalName, ecosystem);
	}

	/**
	 * Records the package a config takes its mixins from, with the ecosystem of the mod that owns it: a mixin the config's
	 * plugin adds is found in no list, only in that package.
	 */
	public static void notePackage(String packageInternalName, Ecosystem ecosystem, String configName) {
		if (packageInternalName == null || packageInternalName.isEmpty()) return;
		if (ecosystem != null) {
			Ecosystem other = PACKAGE_ECOSYSTEMS.putIfAbsent(packageInternalName, ecosystem);
			if (other != null && other != ecosystem) SHARED_PACKAGES.add(packageInternalName);
		} else {
			// A config whose owner is ambiguous takes its mixins from here too: whatever this package holds may be its, so
			// the package answers no family — the walk up stops here instead of reaching an outer config's.
			SHARED_PACKAGES.add(packageInternalName);
		}
		if (configName != null) {
			String other = PACKAGE_CONFIGS.putIfAbsent(packageInternalName, configName);
			if (other != null && !other.equals(configName)) SHARED_CONFIG_PACKAGES.add(packageInternalName);
		}
	}

	/**
	 * Which family's mod declared {@code mixinInternalName}: as its config listed it, else as the config whose package
	 * holds it (the innermost one) — which is where Mixin took a plugin-added mixin from. Null when not recorded or the
	 * owner is ambiguous: a listed mixin of an ambiguous config, or a package (or the package a walk passes) that an
	 * ambiguous config or two families' configs take mixins from.
	 */
	static Ecosystem ecosystemOf(String mixinInternalName) {
		if (mixinInternalName == null) return null;
		Ecosystem direct = ECOSYSTEMS.get(mixinInternalName);
		if (direct != null) return direct;
		// Listed by a config, but no family recorded: that config's owner is ambiguous, and ambiguity is answered with
		// silence. Only a mixin no config lists — one a plugin added — is placed by its package.
		if (CONFIGS.containsKey(mixinInternalName)) return null;
		for (String p = parent(mixinInternalName); p != null; p = parent(p)) {
			if (SHARED_PACKAGES.contains(p)) return null;
			Ecosystem ecosystem = PACKAGE_ECOSYSTEMS.get(p);
			if (ecosystem != null) return ecosystem;
		}
		return null;
	}

	private static String parent(String internalName) {
		int slash = internalName.lastIndexOf('/');
		return slash <= 0 ? null : internalName.substring(0, slash);
	}

	/** {@link #noteEcosystem}, and the config that declared it, which is how a finding about it names the mod. */
	public static void noteEcosystem(String mixinInternalName, Ecosystem ecosystem, String configName) {
		noteEcosystem(mixinInternalName, ecosystem);
		if (mixinInternalName != null && configName != null) CONFIGS.put(mixinInternalName, configName);
	}

	/** Test seam. */
	static void forget() {
		ECOSYSTEMS.clear();
		CONFIGS.clear();
		PACKAGE_ECOSYSTEMS.clear();
		PACKAGE_CONFIGS.clear();
		SHARED_PACKAGES.clear();
		SHARED_CONFIG_PACKAGES.clear();
	}

	/** Moves every eligible injector of {@code mixin}; returns how many. {@code targets} must return nodes WITH code. */
	public static int adapt(ClassNode mixin, Function<String, ClassNode> targets) {
		if (!enabled() || mixin == null || mixin.methods == null || targets == null) return 0;
		Ecosystem ecosystem = ECOSYSTEMS.get(mixin.name);
		if (ecosystem == null) return 0;   // no known owner: nothing says what it was compiled against
		List<String> targetNames = MixinOverloadPin.targetsOf(mixin);
		if (targetNames.size() != 1) return 0;   // one target: a selector means one method
		ClassNode target = targets.apply(targetNames.getFirst());
		if (target == null || target.methods == null) return 0;
		int moved = 0;
		for (Map.Entry<MethodNode, Plan> planned : plans(mixin, target, targets, ecosystem,
				(handler, stub, delegate) -> staysOnStub(mixin, handler, target, stub, delegate)).entrySet()) {
			if (planned.getValue() == null) continue;
			MethodNode handler = planned.getKey();
			MethodNode outer = move(mixin, handler, target, ecosystem, planned.getValue());
			// The outer takes the handler's place: Mixin applies a class's injectors in declaration order, and at one point
			// (two HEADs) that order is the order they run in. Appended, a moved HEAD callback ran after the argument
			// modifiers declared below it, which natively read what it had just recorded.
			if (outer != handler) mixin.methods.add(Math.max(0, mixin.methods.indexOf(handler)), outer);
			moved++;
		}
		return moved;
	}

	/**
	 * The body an injector of {@code mixin} bound to a carrier stub will move to, or null when it will not move: every
	 * check {@link #adapt} makes — the handler's own, and its {@code @Share} group's — and nothing changed. MixinFit asks
	 * this so its verdict and the rebind cannot disagree.
	 */
	public static MethodNode destination(ClassNode mixin, MethodNode handler, ClassNode target) {
		return destination(mixin, handler, target, target == null ? null : name -> name.equals(target.name) ? target : null);
	}

	/**
	 * As {@link #destination(ClassNode, MethodNode, ClassNode)}, with {@code targets} resolving owners of widened calls
	 * inside the delegate (with code), as {@link #adapt} passes it.
	 */
	public static MethodNode destination(ClassNode mixin, MethodNode handler, ClassNode target,
			Function<String, ClassNode> targets) {
		if (!enabled() || mixin == null || mixin.methods == null || handler == null || target == null || target.methods == null) return null;
		Ecosystem ecosystem = ECOSYSTEMS.get(mixin.name);
		if (ecosystem == null) return null;
		if (MixinOverloadPin.targetsOf(mixin).size() != 1) return null;   // adapt moves nothing in a mixin of several targets
		Plan plan = plans(mixin, target, targets, ecosystem, null).get(handler);
		return plan == null ? null : plan.delegation().delegate();
	}

	/**
	 * Every handler's plan, with every {@code @Share} group that cannot move whole dropped. MixinExtras gives each key
	 * one value per target method (in the mixin's own namespace), so handlers sharing a key in the method Mixin bound them
	 * to must all land in the same body, or each would get a value of its own: owo's three lang hooks pass the "skip the
	 * next key" and "rich translations" flags between them that way.
	 *
	 * @param capturesLost told {@code (handler, stub, delegate)} for a handler that would have moved but for its trailing
	 *                     captures of the stub's arguments; {@code null} when the caller only wants the answer
	 */
	private static Map<MethodNode, Plan> plans(ClassNode mixin, ClassNode target, Function<String, ClassNode> targets,
			Ecosystem ecosystem, CapturesLost capturesLost) {
		Map<MethodNode, Plan> plans = new java.util.LinkedHashMap<>();
		// The level Mixin weaves this mixin at, which decides where it looks for a @ModifyVariable's points.
		int level = KernelMixinBootstrap.wovenLevel(configOf(mixin.name));
		for (MethodNode handler : new ArrayList<>(mixin.methods)) {
			if (handler.name.contains(MixinHandlerShim.INNER_SUFFIX)) continue;
			plans.put(handler, plan(handler, target, targets, ecosystem, level, capturesLost == null ? null
					: (stub, delegate) -> capturesLost.accept(handler, stub, delegate)));
		}
		for (boolean dropped = true; dropped; ) {   // dropping one sharer can leave another group incomplete
			dropped = false;
			for (Map.Entry<MethodNode, Plan> entry : plans.entrySet()) {
				Plan plan = entry.getValue();
				if (plan == null || plan.shares().isEmpty()) continue;
				for (MethodNode other : plans.keySet()) {
					if (other == entry.getKey() || java.util.Collections.disjoint(shareKeys(other), plan.shares())) continue;
					if (!mayBind(other, target, plan.stub())) continue;   // a key is shared within one target method only
					Plan theirs = plans.get(other);
					if (theirs == null || theirs.delegation().delegate() != plan.delegation().delegate()) {
						entry.setValue(null);
						dropped = true;
						break;
					}
				}
			}
		}
		return plans;
	}

	/** The keys {@code handler} shares in its mixin's own namespace. */
	static Set<String> shareKeys(MethodNode handler) {
		Set<String> keys = new java.util.HashSet<>();
		for (int i = 0; i < Type.getArgumentTypes(handler.desc).length; i++) {
			AnnotationNode share = sugar(handler, i, SHARE);
			if (share != null && MixinFit.value(share, "namespace") == null && MixinFit.value(share, "value") instanceof String key) keys.add(key);
		}
		return keys;
	}

	/**
	 * Whether {@code handler} may be injected into {@code method}: any selector of any annotation on it that names
	 * target methods — not only the injectors MixinFit reads; MixinExtras' {@code @ModifyReceiver} or a library's own
	 * injector shares values too — binds it as Mixin binds selectors ({@link MixinTargetSelectors}: any spelling, a
	 * wildcard or a pattern included), or cannot be read (a {@code @Desc} target, a selector Mixin would refuse). Left on
	 * the stub, such a sharer would keep a value of its own while the rest of its group moved. A MixinExtras
	 * {@code @Definition}'s {@code method} names a member its expression calls, never a target method.
	 */
	static boolean mayBind(MethodNode handler, ClassNode target, MethodNode method) {
		List<AnnotationNode> annotations = new ArrayList<>();
		if (handler.visibleAnnotations != null) annotations.addAll(handler.visibleAnnotations);
		if (handler.invisibleAnnotations != null) annotations.addAll(handler.invisibleAnnotations);
		for (AnnotationNode annotation : annotations) {
			if (DEFINITION.equals(annotation.desc)) continue;
			Object selectors = MixinFit.value(annotation, "method");
			if (selectors == null && MixinFit.value(annotation, "target") != null) return true;   // @Desc: not read here
			List<String> written = MixinFit.stringList(selectors);
			if (written.isEmpty()) continue;
			List<MethodNode> bound = MixinTargetSelectors.bound(written, target, (handler.access & Opcodes.ACC_STATIC) != 0);
			if (bound == null || bound.contains(method)) return true;
		}
		return false;
	}

	/** The owners (internal names) that head any row of carrier-stubs.txt. */
	private static volatile Set<String> stubOwners;

	/** Whether any row of carrier-stubs.txt is headed by a method of {@code owner}: most classes head none. */
	public static boolean ownsCarrierStub(String owner) {
		Set<String> owners = stubOwners;
		if (owners == null) {
			Set<String> collected = new java.util.HashSet<>();
			for (String row : carrierStubs().keySet()) collected.add(row.substring(0, row.indexOf('#')));
			stubOwners = owners = Set.copyOf(collected);
		}
		return owners.contains(owner);
	}

	/** Whether {@code method} of {@code target} heads a row of carrier-stubs.txt — cheap, for callers deciding whether to look closer. */
	public static boolean isCarrierStub(ClassNode target, MethodNode method) {
		if (target == null || method == null) return false;
		String head = target.name + "#" + method.name + method.desc + " -> ";
		for (String row : carrierStubs().keySet()) if (row.startsWith(head)) return true;
		return false;
	}

	/**
	 * Whether {@code method} of {@code target} heads a carrier-stubs.txt row where a mod of {@code ecosystem} was compiled
	 * against code, by either selector form: an injector of that mod attached only there runs just for callers of the
	 * old signature, which on NeoForge's base are often none (FinalMixinApplications reports it).
	 */
	public static boolean isStubOverBody(ClassNode target, MethodNode method, Ecosystem ecosystem) {
		if (target == null || method == null || ecosystem == null) return false;
		String head = target.name + "#" + method.name + method.desc + " -> ";
		for (Map.Entry<String, Row> row : carrierStubs().entrySet()) {
			if (row.getKey().startsWith(head)) return row.getValue().ranOnCode(ecosystem);
		}
		return false;
	}

	/**
	 * What one move needs: the injector, the stub it is bound to, where that forwards, whether it captures the stub's
	 * arguments, and the {@code @Share} keys it holds in its mixin's namespace.
	 */
	/**
	 * @param pins for a handler parameter whose by-type {@code @Local} the delegate decides only beside the arguments the
	 *             carrier added: the slot it reads there, written into the annotation as its {@code index}
	 */
	/**
	 * @param variableIndex for a {@code @ModifyVariable} discriminated by ordinal alone, the delegate slot that holds the
	 *                      native local it picks (written as its {@code index}, the ordinal dropped), {@link #ORDINAL_KEPT}
	 *                      when it moves with its ordinal; -1 otherwise
	 * @param unread     the stub's arguments a capturing {@code @Inject} never reads and the body is not handed: the outer
	 *                   passes their type's zero
	 * @param wrapsMethod a {@code @WrapMethod}, moved through {@link #wrapShim}
	 * @param guard      for a {@code @WrapMethod} that never calls its original, each body argument the stub fills with a
	 *                   constant (by its position) and that constant: the handler runs only for calls that pass it
	 * @param widened    each {@code @At} node whose target was widened inside the delegate, mapped to its widened target
	 */
	private record Plan(AnnotationNode injector, MethodNode stub, Delegation delegation, boolean captures, List<String> shares,
			Map<Integer, Integer> pins, int variableIndex, int level, List<Integer> unread, boolean wrapsMethod,
			Map<Integer, AbstractInsnNode> guard, Map<AnnotationNode, String> widened) {
	}

	/** {@link #ordinalLocalPinned}'s answer for a {@code @ModifyVariable} that moves keeping its ordinal, unpinned. */
	static final int ORDINAL_KEPT = -2;

	/** Told which handler its captures keep on which stub, and the body it would have moved to. */
	@FunctionalInterface
	private interface CapturesLost {
		void accept(MethodNode handler, MethodNode stub, MethodNode delegate);
	}

	/** The handler to carry the injector after {@code plan}'s move: the same one, or a new outer. */
	private static MethodNode move(ClassNode mixin, MethodNode handler, ClassNode target, Ecosystem ecosystem, Plan plan) {
		AnnotationNode injector = plan.injector();
		MethodNode stub = plan.stub();
		Delegation delegation = plan.delegation();
		MethodNode delegate = delegation.delegate();
		Type[] stubParams = Type.getArgumentTypes(stub.desc);
		boolean captures = plan.captures();
		String selector = delegate.name + delegate.desc;
		for (Map.Entry<Integer, Integer> pin : plan.pins().entrySet()) {
			AnnotationNode local = local(handler, pin.getKey());
			if (local == null) continue;
			if (local.values == null) local.values = new ArrayList<>();
			local.values.add("index");
			local.values.add(pin.getValue());
			ForbricLog.info("[Forbric/Mixin] %s: %s's @Local %s on %s.%s%s reads slot %d — the one of its type there that is not an "
					+ "argument the carrier added", mixin.name.replace('/', '.'), handler.name,
					Type.getArgumentTypes(handler.desc)[pin.getKey()].getClassName(), target.name.replace('/', '.'), delegate.name,
					delegate.desc, pin.getValue());
		}
		List<String[]> widenedMoves = new ArrayList<>();
		for (Map.Entry<AnnotationNode, String> widened : plan.widened().entrySet()) {
			AnnotationNode at = widened.getKey();
			String moved = widened.getValue();
			if (at.values == null) continue;
			for (int i = 0; i + 1 < at.values.size(); i += 2) {
				if ("target".equals(at.values.get(i)) && at.values.get(i + 1) instanceof String named) {
					at.values.set(i + 1, moved);
					widenedMoves.add(new String[] {named, moved});
					break;
				}
			}
		}
		MethodNode carrier = handler;
		if (plan.wrapsMethod()) {
			carrier = wrapShim(mixin, handler, injector, delegate, delegation.positions(), stubParams.length, plan.guard());
		} else if (captures) {
			carrier = shim(mixin, handler, injector, delegate, delegation.positions(), stubParams.length);
		} else if (REDIRECT.equals(injector.desc) && widenedMoves.size() == 1) {
			carrier = MixinAtWidenedCall.redirectWrapper(mixin, handler, injector, widenedMoves.getFirst()[0],
					widenedMoves.getFirst()[1]);
		} else if (WRAP_OPERATION.equals(injector.desc) && widenedMoves.size() == 1) {
			carrier = MixinWrapOperationShim.wrapWidenedConstruction(mixin, handler, injector, widenedMoves.getFirst()[0],
					widenedMoves.getFirst()[1]);
		}
		for (int i = 0; i + 1 < injector.values.size(); i += 2) {
			if ("method".equals(injector.values.get(i))) injector.values.set(i + 1, new ArrayList<>(List.of(selector)));
		}
		if (plan.variableIndex() == ORDINAL_KEPT) {
			ForbricLog.info("[Forbric/Mixin] %s: %s keeps its ordinal on %s.%s%s — woven at %d, below 0.10.0, where Mixin finds its "
					+ "points in the whole method and picks the local with its 0.9.2 walk; no argument the carrier added has its "
					+ "type and the delegate's locals of that type hold the native method's, so Mixin picks there as it does natively",
					mixin.name.replace('/', '.'), handler.name, target.name.replace('/', '.'), delegate.name, delegate.desc,
					plan.level());
		}
		if (plan.variableIndex() >= 0) {
			for (int i = 0; i + 1 < injector.values.size(); i += 2)
				if ("ordinal".equals(injector.values.get(i))) { injector.values.remove(i + 1); injector.values.remove(i); break; }
			injector.values.add("index");
			injector.values.add(plan.variableIndex());
			ForbricLog.info("[Forbric/Mixin] %s: %s's @ModifyVariable on %s.%s%s takes slot %d — the local its ordinal picks in the method "
					+ "it was written for, holding the same value there; counted by type on the body, the carrier's added argument "
					+ "would come first", mixin.name.replace('/', '.'), handler.name, target.name.replace('/', '.'), delegate.name, delegate.desc,
					plan.variableIndex());
		}
		StringBuilder shape = new StringBuilder();
		if (captures) shape.append("; the handler still receives the stub's arguments");
		for (int unread : plan.unread()) {
			shape.append("; the handler never reads the stub's argument ").append(unread).append(" (")
					.append(stubParams[unread].getClassName()).append("), which the body is not handed, and is passed its type's zero");
		}
		if (plan.wrapsMethod()) {
			shape.append("; the wrap is handed the stub's arguments and an original that passes the body's other arguments on");
			if (!plan.guard().isEmpty()) {
				shape.append(" — it never calls that original, so it runs only for calls that pass the body what the stub passes "
						+ "(argument").append(plan.guard().size() == 1 ? " " : "s ")
						.append(String.join(", ", plan.guard().keySet().stream().sorted().map(String::valueOf).toList()))
						.append("), and any other call runs the body as it is");
			}
		}
		for (String[] widenedMove : widenedMoves) {
			shape.append("; @At target ").append(widenedMove[0]).append(" pointed at the widened call ").append(widenedMove[1]);
			if (REDIRECT.equals(injector.desc)) {
				shape.append(MixinAtWidenedCall.redirectable(widenedMove[1]) != null
						? " through a wrapper"
						: " with the appended parameters forwarded into the widened call");
			}
		}
		ForbricLog.info("[Forbric/Mixin] %s: %s now targets %s.%s%s — Mixin bound its selector to the carrier-added stub %s, "
				+ "which only forwards to it%s%s", mixin.name.replace('/', '.'), carrier.name, target.name.replace('/', '.'),
				delegate.name, delegate.desc, stub.desc, shape,
				ecosystem == Ecosystem.FABRIC ? "" : "; a " + ecosystem.displayName() + " mod, and " + ecosystem.displayName()
						+ "'s own class runs that selector on the body");
		return carrier;
	}

	/**
	 * @param capturesLost told {@code (stub, delegate)} when the handler would have moved but for its trailing captures
	 *                     of the stub's arguments; {@code null} when the caller only wants the answer
	 */
	private static Plan plan(MethodNode handler, ClassNode target, Function<String, ClassNode> targets, Ecosystem ecosystem,
			int level, BiConsumer<MethodNode, MethodNode> capturesLost) {
		List<AnnotationNode> annotations = new ArrayList<>();
		if (handler.visibleAnnotations != null) annotations.addAll(handler.visibleAnnotations);
		if (handler.invisibleAnnotations != null) annotations.addAll(handler.invisibleAnnotations);
		if (annotations.stream().anyMatch(a -> GROUP.equals(a.desc))) return null;
		AnnotationNode injector = MixinFit.injectorOf(handler);
		if (injector == null) return null;
		boolean inject = INJECT.equals(injector.desc);
		boolean variable = MODIFY_VARIABLE.equals(injector.desc);
		boolean wrapsMethod = WRAP_METHOD.equals(injector.desc);
		if (variable && !modifyVariableEnabled()) return null;
		if (wrapsMethod && !wrapMethodEnabled()) return null;
		if (!inject && !variable && !wrapsMethod && !MixinRetarget.AT_DRIVEN.contains(injector.desc)) return null;
		if (MixinFit.value(injector, "locals") != null) return null;
		// A slice only on a @ModifyVariable whose local is pinned by value (ordinalLocalPinned proves the slice too).
		if (MixinFit.value(injector, "slice") != null && !variable) return null;
		// One selector, of the two forms a row is about: a name alone (bound to the first declared overload) or with its
		// descriptor. Which it is, and the method it binds, are read as Mixin reads them, however it is spelled.
		List<String> selectors = MixinFit.stringList(MixinFit.value(injector, "method"));
		if (selectors.size() != 1) return null;
		MixinTargetSelectors.Pinned pinned = MixinTargetSelectors.pinned(selectors.getFirst(), target);
		if (pinned == null || pinned.name() == null) return null;
		MethodNode stub = MixinTargetSelectors.one(handler, target);
		if (stub == null) return null;
		Delegation delegation = delegation(target, stub);
		if (delegation == null) return null;
		MethodNode delegate = delegation.delegate();
		// Only where the carrier added the overload: when vanilla has both, a Fabric mod that chose the short one meant it.
		if (!delegate.name.equals(stub.name) && !renamedEnabled()) return null;
		Row row = carrierStubs().get(stubRowKey(target.name, stub, delegate));
		// And only where the mod's own platform ran this selector on code: a NeoForge mod on NeoForge's stub was
		// compiled against the stub and gets exactly that.
		if (row == null || !row.moves(ecosystem, pinned.desc() == null)) return null;
		if (wrapsMethod) return wrapPlan(handler, injector, target, stub, delegation, level);

		List<AnnotationNode> points = MixinFit.atNodes(injector);
		if (points.isEmpty()) return null;
		int variableIndex = -1;
		Map<AnnotationNode, String> widened = new java.util.IdentityHashMap<>();
		if (variable) {
			if (!namedLocalMoved(injector, handler, stub, delegate) && !headArgumentMoved(injector, handler, stub, delegation)) {
				variableIndex = ordinalLocalPinned(injector, handler, target, stub, delegation, ecosystem, level);
				if (variableIndex < 0 && variableIndex != ORDINAL_KEPT) return null;
			}
		} else {
			for (AnnotationNode at : points) {
				String value = MixinFit.asString(MixinFit.value(at, "value"));
				if (EDGE_POINTS.contains(value)) continue;
				String member = MixinFit.asString(MixinFit.value(at, "target"));
				if (!CALL_POINTS.contains(value) || member == null) return null;
				if (MixinFit.containsMember(stub, member) || "NEW".equals(value) && constructs(stub, member)) return null;
				if (!MixinFit.containsMember(delegate, member)) {
					if (!widenedEnabled()) return null;
					String moved = MixinAtWidenedCall.decideOnBody(handler, injector, delegate, value, member, targets);
					if (moved == null) return null;
					widened.put(at, moved);
				}
			}
			if ((REDIRECT.equals(injector.desc) || WRAP_OPERATION.equals(injector.desc)) && widened.size() > 1) return null;
		}

		Type[] params = Type.getArgumentTypes(handler.desc);
		Type[] stubParams = Type.getArgumentTypes(stub.desc);
		// Where the handler's call-shaped part ends and its trailing (sugar) parameters begin.
		int plain;
		boolean lost = false;
		if (inject) {
			int callback = -1;
			for (int i = 0; i < params.length; i++) {
				String d = params[i].getDescriptor();
				if (CALLBACK_INFO.equals(d) || CALLBACK_INFO_RETURNABLE.equals(d)) { callback = i; break; }
			}
			if (callback != 0 && callback != stubParams.length) return null;
			if (callback == stubParams.length && !Arrays.equals(Arrays.copyOf(params, callback), stubParams)) return null;
			plain = callback + 1;
		} else {
			plain = params.length;
			for (int i = 0; i < params.length; i++) if (trailingSugar(handler, i)) { plain = i; break; }
			// Past the injector's own contract, un-annotated parameters are captures of the target's arguments: they
			// must still be the delegate's, in the same places, carrying what the stub was handed.
			int own = capturesGuarded() ? intrinsicArity(injector, params, plain, delegate, widened) : plain;
			if (own < 0 || own > plain) return null;
			// Decided last: everything below must also hold for "only its captures kept it here" to be true.
			lost = !capturesSurvive(injector, params, own, plain, stub, delegation);
		}
		for (int i = 0; i < plain; i++) if (trailingSugar(handler, i)) return null;
		List<String> shares = new ArrayList<>();
		Map<Integer, Integer> pins = new java.util.HashMap<>();
		for (int i = plain; i < params.length; i++) {
			AnnotationNode share = sugar(handler, i, SHARE);
			if (share != null) {
				// Only the default namespace, which is the mixin class itself: an explicit one can be shared with injectors
				// this cannot see. Whether every sharer moves too is decided over the whole mixin (plans).
				String key = MixinFit.asString(MixinFit.value(share, "value"));
				if (!sharedEnabled() || key == null || MixinFit.value(share, "namespace") != null) return null;
				// A @Redirect that shares state with its siblings replaces the call as part of a takeover set up elsewhere
				// in the method; on the current body that call could be a carrier's own pipeline. It moves only where the
				// delegate makes each call it replaces exactly as often as the mod's own platform made it at that
				// signature (replacesOnlyNativeCalls): the takeover then meets the calls it met natively, and none a
				// carrier added. fabric-renderer-api's SectionCompilerMixin hands every block of a chunk section to the
				// FRAPI renderer that way: vanilla's compile tessellates once, and so does NeoForge's overload, whose extra
				// geometry is drawn by calls of its own the redirect does not name.
				if (REDIRECT.equals(injector.desc) && !replacesOnlyNativeCalls(points, target, stub, delegate, ecosystem, widened)) return null;
				shares.add(key);
				continue;
			}
			if (sugar(handler, i, CANCELLABLE) != null) {
				// MixinExtras' @Cancellable: a callback for the target method. On the delegate, cancelling returns from it and
				// the pure stub returns at once with what it returned, as cancelling the stub would have.
				if (!cancellableEnabled()) return null;
				continue;
			}
			AnnotationNode local = local(handler, i);
			if (local == null) return null;   // a trailing capture of the stub's arguments, or other sugar
			List<String> names = MixinFit.stringList(MixinFit.value(local, "name"));
			if (Boolean.TRUE.equals(MixinFit.value(local, "argsOnly"))) {
				if (!sharedEnabled() || !names.isEmpty() || MixinFit.value(local, "index") != null
						|| !argumentSurvives(params[i], MixinFit.value(local, "ordinal"), stub, delegation)) return null;
				continue;
			}
			if (names.isEmpty() && byTypeOnly(local)) {
				if (!typedLocalEnabled()) return null;
				if (theOnlyLocalOfItsType(target, delegate, params[i], points, widened)) continue;
				// A value the stub hands the delegate from constants alone is never one of vanilla's locals. Decided beside
				// those, the one slot left is pinned (architectury's explosion hook takes the entity list by type in
				// hurtEntities, where NeoForge's body also takes the affected blocks, handed List.of() by the stub).
				int slot = onlyLocalOfItsType(target, delegate, params[i], points, addedArgumentSlots(stub, delegation), widened);
				if (slot < 0) return null;
				pins.put(i, slot);
				continue;
			}
			if (names.size() != 1 || MixinFit.value(local, "argsOnly") != null || !hasLocal(delegate, names.getFirst(), params[i])) return null;
		}
		if (!withinAllow(injector, handler, points, delegate, widened)) return null;
		if (lost) {
			if (capturesLost != null) capturesLost.accept(stub, delegate);
			return null;
		}

		boolean captures = inject && plain - 1 == stubParams.length && stubParams.length > 0;
		List<Integer> unread = new ArrayList<>();
		if (captures) {
			// A captured argument the body is not handed as itself (EntityFluidInteraction.update wraps its flag in the
			// Predicate the body takes) keeps the handler on the stub only when the handler reads it: one that never loads
			// it is handed its type's zero, and nothing it does can tell.
			for (int i = 0; i < stubParams.length; i++) {
				if (delegation.positions()[i] >= 0) continue;
				if (!unreadArgsEnabled() || !neverReads(handler, i)) return null;
				unread.add(i);
			}
		}
		return new Plan(injector, stub, delegation, captures, List.copyOf(shares), Map.copyOf(pins), variableIndex, level,
				List.copyOf(unread), false, Map.of(), java.util.Collections.unmodifiableMap(widened));
	}

	/** Whether {@code method} constructs the {@code @At(NEW)} constructor descriptor {@code member}. */
	private static boolean constructs(MethodNode method, String member) {
		if (method == null || method.instructions == null || member == null || !member.startsWith("(")) return false;
		Type ctor;
		try {
			ctor = Type.getMethodType(member);
		} catch (RuntimeException malformed) {
			Caught.expected(malformed);
			return false;
		}
		if (ctor.getReturnType().getSort() != Type.OBJECT) return false;
		String type = ctor.getReturnType().getInternalName();
		String initDesc = Type.getMethodDescriptor(Type.VOID_TYPE, ctor.getArgumentTypes());
		for (AbstractInsnNode insn : method.instructions) {
			if (insn instanceof MethodInsnNode call && call.getOpcode() == Opcodes.INVOKESPECIAL
					&& call.name.equals("<init>") && call.owner.equals(type) && call.desc.equals(initDesc)) {
				return true;
			}
		}
		return false;
	}

	/** Whether {@code handler}'s code never loads, stores or increments its {@code parameter}: proved on its bytecode. */
	private static boolean neverReads(MethodNode handler, int parameter) {
		if (handler.instructions == null || handler.instructions.size() == 0) return false;
		int slot = MixinCallbackProofs.slots(handler)[parameter];
		if (!MixinCallbackProofs.unread(handler, slot)) return false;
		return Type.getArgumentTypes(handler.desc)[parameter].getSize() == 1 || MixinCallbackProofs.unread(handler, slot + 1);
	}

	/**
	 * The move of a MixinExtras {@code @WrapMethod} bound to a stub: the wrap of the whole method vanilla's signature
	 * named. Taken only when the call it was written for is known on the body: a PURE stub, nothing worked out — every
	 * stub argument reaches the body unchanged and the body's other arguments are constants the stub passes — and a handler
	 * of the stub's arguments, its {@code Operation} and nothing after but {@code @Share}s in the mixin's own namespace
	 * ({@code @Local} and the rest read the stub's frame, which a wrap of the body does not have).
	 *
	 * <p>A handler that never loads its {@code Operation} replaces the method outright: it cannot hand the body the
	 * arguments the carrier added, so it may stand only for calls that pass what the stub passes. It moves only when every
	 * such constant can be compared ({@link #comparableConstants}), and the outer checks them before it calls the handler
	 * (Sodium's side-face baking on {@code ItemModelGenerator.bakeSideFaces}, whose stub passes
	 * {@code ExtraFaceData.DEFAULT}: NeoForge's own calls with other face data keep NeoForge's body). One that loads it
	 * hands the call on, with the carrier's arguments as the call passed them, and moves without a guard, as an
	 * {@code @Inject} moves (Iris' weather toggle on {@code WeatherEffectRenderer.render}).
	 */
	private static Plan wrapPlan(MethodNode handler, AnnotationNode injector, ClassNode target, MethodNode stub,
			Delegation delegation, int level) {
		if (delegation.computed() || delegation.sources() == null) return null;
		for (int position : delegation.positions()) if (position < 0) return null;
		for (int source : delegation.sources()) if (source < 0 && source != CONSTANT) return null;
		if (((handler.access & Opcodes.ACC_STATIC) != 0) != ((stub.access & Opcodes.ACC_STATIC) != 0)) return null;
		Type[] params = Type.getArgumentTypes(handler.desc);
		Type[] stubParams = Type.getArgumentTypes(stub.desc);
		int operation = stubParams.length;
		if (params.length <= operation || !Arrays.equals(Arrays.copyOf(params, operation), stubParams)
				|| !OPERATION.equals(params[operation].getDescriptor())
				|| !Type.getReturnType(handler.desc).equals(Type.getReturnType(stub.desc))) return null;
		for (int i = 0; i <= operation; i++) if (trailingSugar(handler, i)) return null;
		List<String> shares = new ArrayList<>();
		for (int i = operation + 1; i < params.length; i++) {
			AnnotationNode share = sugar(handler, i, SHARE);
			String key = share == null ? null : MixinFit.asString(MixinFit.value(share, "value"));
			if (!sharedEnabled() || key == null || MixinFit.value(share, "namespace") != null) return null;
			shares.add(key);
		}
		Map<Integer, AbstractInsnNode> guard = Map.of();
		if (handler.instructions == null || handler.instructions.size() == 0
				|| MixinCallbackProofs.unread(handler, MixinCallbackProofs.slots(handler)[operation])) {
			guard = comparableConstants(target, stub, delegation);
			if (guard == null) return null;
		}
		return new Plan(injector, stub, delegation, false, List.copyOf(shares), Map.of(), -1, level, List.of(), true, guard, Map.of());
	}

	/**
	 * For each body argument {@code stub} fills with a constant, by its position, the one instruction that pushes it — a
	 * {@code null}, a numeric or string literal, a class literal or a static field, which the outer can compare a call's
	 * argument with — or null when a constant is anything else (a lambda, a factory call, a construction) or the stub
	 * cannot be read.
	 */
	static Map<Integer, AbstractInsnNode> comparableConstants(ClassNode target, MethodNode stub, Delegation delegation) {
		MethodNode delegate = delegation.delegate();
		int[] sources = delegation.sources();
		if (sources == null) return null;
		org.objectweb.asm.tree.analysis.Frame<org.objectweb.asm.tree.analysis.SourceValue>[] frames = MixinCallbackProofs.sources(target.name, stub);
		if (frames == null) return null;
		int at = -1;
		for (int i = 0; i < stub.instructions.size(); i++) {
			if (stub.instructions.get(i) instanceof MethodInsnNode call && call.owner.equals(target.name)
					&& call.name.equals(delegate.name) && call.desc.equals(delegate.desc)) {
				if (at >= 0) return null;
				at = i;
			}
		}
		if (at < 0 || frames[at] == null) return null;
		org.objectweb.asm.tree.analysis.Frame<org.objectweb.asm.tree.analysis.SourceValue> frame = frames[at];
		int receiver = (stub.access & Opcodes.ACC_STATIC) != 0 ? 0 : 1;
		if (frame.getStackSize() < receiver + sources.length) return null;
		int base = frame.getStackSize() - sources.length;
		Map<Integer, AbstractInsnNode> constants = new java.util.TreeMap<>();
		for (int j = 0; j < sources.length; j++) {
			if (sources[j] != CONSTANT) continue;
			java.util.Set<AbstractInsnNode> pushed = frame.getStack(base + j).insns;
			if (pushed.size() != 1) return null;
			AbstractInsnNode insn = pushed.iterator().next();
			if (!comparable(insn)) return null;
			constants.put(j, insn);
		}
		return constants;
	}

	private static boolean comparable(AbstractInsnNode insn) {
		int op = insn.getOpcode();
		if (op >= Opcodes.ACONST_NULL && op <= Opcodes.DCONST_1 || op == Opcodes.BIPUSH || op == Opcodes.SIPUSH) return true;
		if (insn instanceof FieldInsnNode && op == Opcodes.GETSTATIC) return true;
		if (insn instanceof LdcInsnNode ldc) {
			return ldc.cst instanceof Number || ldc.cst instanceof String
					|| ldc.cst instanceof Type type && (type.getSort() == Type.OBJECT || type.getSort() == Type.ARRAY);
		}
		return false;
	}

	/**
	 * Whether a {@code @Redirect}'s points name calls the delegate makes exactly as often as the method its selector bound
	 * on the mod's own platform did — that platform's body at the stub's signature, read in its native reference — and at
	 * least once, with no ordinal picking among them. A carrier that added a call of that member (its own pipeline) or
	 * split one makes the counts differ, and the redirect stays where Mixin bound it. No reference, nothing moves.
	 */
	static boolean replacesOnlyNativeCalls(List<AnnotationNode> points, ClassNode target, MethodNode stub, MethodNode delegate,
			Ecosystem ecosystem) {
		return replacesOnlyNativeCalls(points, target, stub, delegate, ecosystem, Map.of());
	}

	private static boolean replacesOnlyNativeCalls(List<AnnotationNode> points, ClassNode target, MethodNode stub, MethodNode delegate,
			Ecosystem ecosystem, Map<AnnotationNode, String> widened) {
		ClassNode reference = ecosystem == null ? null : NativeGameReferences.reference(ecosystem, target.name);
		MethodNode was = reference == null ? null : reference.methods.stream()
				.filter(m -> m.name.equals(stub.name) && m.desc.equals(stub.desc)).findFirst().orElse(null);
		if (was == null || points.isEmpty()) return false;
		for (AnnotationNode at : points) {
			if (MixinFit.value(at, "ordinal") != null) return false;
			String value = MixinFit.asString(MixinFit.value(at, "value")), member = MixinFit.asString(MixinFit.value(at, "target"));
			List<AbstractInsnNode> natively = anchors(was, value, member);
			List<AbstractInsnNode> merged = anchors(delegate, value, widened.getOrDefault(at, member));
			if (natively == null || merged == null || natively.isEmpty() || natively.size() != merged.size()) return false;
		}
		return true;
	}

	/**
	 * Whether an {@code argsOnly} {@code @Local} of {@code type} — the {@code ordinal}-th argument of that type, or the
	 * only one — reads the same value on the delegate: the stub's argument it picks there is passed through unchanged as
	 * the argument the same rule picks on the delegate. owo's lang hook takes the {@code InputStream}, first on both.
	 */
	static boolean argumentSurvives(Type type, Object ordinal, MethodNode stub, Delegation delegation) {
		int from = pick(Type.getArgumentTypes(stub.desc), type, ordinal);
		int to = pick(Type.getArgumentTypes(delegation.delegate().desc), type, ordinal);
		return from >= 0 && to >= 0 && delegation.positions()[from] == to;
	}

	/** Which argument an argsOnly {@code @Local} of {@code type} picks: the {@code ordinal}-th of that type, or the only one; -1 otherwise. */
	private static int pick(Type[] arguments, Type type, Object ordinal) {
		List<Integer> ofType = new ArrayList<>();
		for (int i = 0; i < arguments.length; i++) if (arguments[i].equals(type)) ofType.add(i);
		if (ordinal == null) return ofType.size() == 1 ? ofType.getFirst() : -1;
		return ordinal instanceof Integer n && n >= 0 && n < ofType.size() ? ofType.get(n) : -1;
	}

	/**
	 * Whether the delegate stays within the injector's {@code allow}: the body can hold an anchor more often than
	 * vanilla's method did (NeoForge's {@code Language.loadFromJson} calls {@code BiConsumer.accept} three times where
	 * vanilla called it once), and past {@code allow} Mixin fails the injection outright. Each point is counted from
	 * above: a {@code LOAD}/{@code STORE} by every access of its named slot ({@link #localAccesses}), an
	 * {@code INVOKE_STRING} by every call of its member, whatever constant it is passed.
	 */
	private static boolean withinAllow(AnnotationNode injector, MethodNode handler, List<AnnotationNode> points, MethodNode delegate,
			Map<AnnotationNode, String> widened) {
		if ("off".equalsIgnoreCase(System.getProperty(ALLOW_PROPERTY, "on"))) return true;
		if (!(MixinFit.value(injector, "allow") instanceof Integer allow) || allow < 0) return true;
		int matches = 0;
		for (AnnotationNode at : points) {
			String value = MixinFit.asString(MixinFit.value(at, "value"));
			int found;
			if ("HEAD".equals(value) || "TAIL".equals(value)) {
				found = 1;
			} else if ("RETURN".equals(value)) {
				found = 0;
				for (AbstractInsnNode insn : delegate.instructions) {
					if (insn.getOpcode() >= Opcodes.IRETURN && insn.getOpcode() <= Opcodes.RETURN) found++;
				}
			} else if (LOCAL_POINTS.contains(value)) {
				found = localAccesses(injector, handler, delegate, "STORE".equals(value));
				if (found < 0) return false;
			} else {
				String point = "INVOKE_STRING".equals(value) ? "INVOKE" : value;
				String member = MixinFit.asString(MixinFit.value(at, "target"));
				List<AbstractInsnNode> hits = anchors(delegate, point, widened.getOrDefault(at, member));
				// A point this cannot count: the bound cannot be shown to hold. (No NEW gets here: plan finds none in a body.)
				if (hits == null) return false;
				found = hits.size();
			}
			if (MixinFit.value(at, "ordinal") instanceof Integer ordinal) found = found > ordinal ? 1 : 0;
			matches += found;
		}
		return matches <= allow;
	}

	/**
	 * How often a {@code @ModifyVariable}'s one named local is loaded (or stored) in {@code body}: every access of the
	 * one slot the table gives that name, which is all its discriminator can match there; -1 when no one slot is named.
	 */
	private static int localAccesses(AnnotationNode injector, MethodNode handler, MethodNode body, boolean store) {
		List<String> names = MixinFit.stringList(MixinFit.value(injector, "name"));
		Type[] params = Type.getArgumentTypes(handler.desc);
		if (names.size() != 1 || params.length == 0 || body.localVariables == null || body.instructions == null) return -1;
		int slot = -1;
		for (LocalVariableNode local : body.localVariables) {
			if (!local.name.equals(names.getFirst())) continue;
			if (slot >= 0 && slot != local.index) return -1;
			slot = local.index;
		}
		if (slot < 0) return -1;
		int opcode = params[0].getOpcode(store ? Opcodes.ISTORE : Opcodes.ILOAD), found = 0;
		for (AbstractInsnNode insn : body.instructions) {
			if (insn instanceof VarInsnNode access && access.getOpcode() == opcode && access.var == slot) found++;
		}
		return found;
	}

	/** The instructions an {@code INVOKE}/{@code INVOKE_ASSIGN} or {@code FIELD} point names in {@code body}; null for other points. */
	private static List<AbstractInsnNode> anchors(MethodNode body, String value, String member) {
		boolean call = "INVOKE".equals(value) || "INVOKE_ASSIGN".equals(value);
		if (!call && !"FIELD".equals(value) || member == null || body.instructions == null) return null;
		MixinFit.Member want = MixinFit.parseMember(member);
		if (want == null) return null;
		List<AbstractInsnNode> found = new ArrayList<>();
		for (AbstractInsnNode insn : body.instructions) {
			String name, owner, desc;
			if (call && insn instanceof MethodInsnNode invoke) {
				name = invoke.name; owner = invoke.owner; desc = invoke.desc;
			} else if (!call && insn instanceof FieldInsnNode field) {
				name = field.name; owner = field.owner; desc = field.desc;
			} else {
				continue;
			}
			if (name.equals(want.name()) && (want.owner() == null || owner.equals(want.owner())) && (want.desc() == null || desc.equals(want.desc()))) {
				found.add(insn);
			}
		}
		return found;
	}

	/**
	 * A SUSPECTED finding for a handler that stays on a carrier-added stub only because the body does not receive the
	 * stub's arguments it captures.
	 *
	 * <p>It binds there -- that is why it stays -- but it now runs only where something calls the stub. The game's own
	 * code can call the body directly, and then the handler silently never runs: torrential's
	 * {@code FuelValuesMixin} stays on {@code FuelValues.vanillaBurnTimes(Provider, FeatureFlagSet, int)}; the client
	 * reaches it through {@code ClientPacketListener}, the dedicated server builds its fuel through NeoForge's
	 * {@code DataMapHooks.populateFuelValues} and never did. That one case is bridged -- the kernel now hands the
	 * server's table through the stub ({@code KernelFabricFuel.throughVanillaReturnHooks}, off with
	 * {@code -Dforbric.fabricFuel.returnHooks=off}) -- but the finding is about the stub, and says so for every handler
	 * it keeps. The old outcome was a visible "did not finish loading"; this keeps the quiet one from being silent.
	 */
	private static void staysOnStub(ClassNode mixin, MethodNode handler, ClassNode target, MethodNode stub,
			MethodNode delegate) {
		if ("off".equalsIgnoreCase(System.getProperty(STUB_FINDING_PROPERTY, "on"))) return;
		String config = CONFIGS.get(mixin.name);
		String dotted = mixin.name.replace('/', '.');
		String owner = target.name.replace('/', '.');
		String detail = handler.name + " stays on " + owner + "." + stub.name + stub.desc + ", a stub the base "
				+ "added that only forwards to " + delegate.name + delegate.desc + ": the handler captures stub "
				+ "arguments the body is not handed, so it cannot move. It runs only where the game calls the stub; "
				+ "code that calls the body directly skips it (a side that never calls the stub never runs it)";
		ForbricLog.info("[Forbric/Mixin] %s: %s", dotted, detail);
		MixinCompatibility.recordAs("mixin-stub-bound:" + config + ":" + dotted + "#" + handler.name + handler.desc,
				config, dotted, detail, CompatibilityFinding.Confidence.SUSPECTED, false,
				List.of("stub=" + owner + "." + stub.name + stub.desc, "body=" + owner + "." + delegate.name + delegate.desc,
						"handler=" + handler.name + handler.desc));
	}

	/** The outer handler for an {@code @Inject} that captured the stub's arguments: delegate parameters in, the original called. */
	private static MethodNode shim(ClassNode mixin, MethodNode handler, AnnotationNode injector, MethodNode delegate, int[] positions, int stubCount) {
		boolean handlerStatic = (handler.access & Opcodes.ACC_STATIC) != 0;
		Type[] params = Type.getArgumentTypes(handler.desc);
		Type[] delegateParams = Type.getArgumentTypes(delegate.desc);
		List<Type> outerParams = new ArrayList<>(Arrays.asList(delegateParams));
		outerParams.addAll(Arrays.asList(params).subList(stubCount, params.length));   // callback and sugar
		MethodNode outer = new MethodNode(Opcodes.ASM9, handler.access, handler.name,
				Type.getMethodDescriptor(Type.getReturnType(handler.desc), outerParams.toArray(Type[]::new)), null, null);
		outer.visibleAnnotations = handler.visibleAnnotations == null ? null : new ArrayList<>(handler.visibleAnnotations);
		outer.invisibleAnnotations = handler.invisibleAnnotations == null ? null : new ArrayList<>(handler.invisibleAnnotations);
		int shift = delegateParams.length - stubCount;
		outer.visibleParameterAnnotations = shifted(handler.visibleParameterAnnotations, stubCount, shift, outerParams.size());
		outer.invisibleParameterAnnotations = shifted(handler.invisibleParameterAnnotations, stubCount, shift, outerParams.size());
		int[] slots = new int[outerParams.size()];
		int slot = handlerStatic ? 0 : 1;
		for (int i = 0; i < outerParams.size(); i++) { slots[i] = slot; slot += outerParams.get(i).getSize(); }
		if (!handlerStatic) outer.instructions.add(new VarInsnNode(Opcodes.ALOAD, 0));
		for (int i = 0; i < stubCount; i++) {
			// An argument the body is not handed: plan proved the handler never reads it.
			if (positions[i] < 0) zero(outer.instructions, params[i]);
			else outer.instructions.add(new VarInsnNode(outerParams.get(positions[i]).getOpcode(Opcodes.ILOAD), slots[positions[i]]));
		}
		for (int i = delegateParams.length; i < outerParams.size(); i++) {
			outer.instructions.add(new VarInsnNode(outerParams.get(i).getOpcode(Opcodes.ILOAD), slots[i]));
		}
		// The body aside under a name of this mixin's own: two mixins on one target whose handlers share a name (Balm's and
		// Architectury's ServerPlayer openMenu) would otherwise add one method twice, and Mixin fails the second mixin.
		String inner = MixinHandlerShim.asideName(mixin.name, handler.name, MixinHandlerShim.INNER_SUFFIX);
		outer.instructions.add(MixinHandlerShim.callOwn(mixin, handlerStatic, inner,
				handler.desc));
		outer.instructions.add(new InsnNode(Type.getReturnType(handler.desc).getOpcode(Opcodes.IRETURN)));
		outer.maxLocals = slot;
		outer.maxStack = slot + 2 + stubCount * 2;
		handler.name = inner;
		handler.visibleAnnotations = without(handler.visibleAnnotations, injector.desc);
		handler.invisibleAnnotations = without(handler.invisibleAnnotations, injector.desc);
		handler.visibleParameterAnnotations = null;
		handler.invisibleParameterAnnotations = null;
		return outer;
	}

	private static final String RUNTIME_OPERATIONS = "net/forbric/kernel/runtime/KernelWrapOperations";

	/**
	 * The outer handler for a {@code @WrapMethod} moved off a stub: the delegate's parameters, its {@code Operation} and the
	 * handler's {@code @Share}s in. The handler is handed the stub's arguments, read off the delegate's where the stub passes
	 * them, and an {@code Operation} of the stub's shape ({@code KernelWrapOperations.reordered}): what the handler passes it
	 * goes to the body in the stub's places, and the body's other arguments are the ones this call passed. So
	 * {@code original.call(...)} runs the body once per call the handler makes, with what it changed.
	 *
	 * <p>With a {@code guard} the outer first compares each of those other arguments with the constant the stub passes
	 * there; on any difference the call is the carrier's own, and the outer runs the body through the real
	 * {@code Operation} with this call's arguments, without the handler.
	 */
	private static MethodNode wrapShim(ClassNode mixin, MethodNode handler, AnnotationNode injector, MethodNode delegate,
			int[] positions, int stubCount, Map<Integer, AbstractInsnNode> guard) {
		boolean handlerStatic = (handler.access & Opcodes.ACC_STATIC) != 0;
		Type[] params = Type.getArgumentTypes(handler.desc);
		Type[] delegateParams = Type.getArgumentTypes(delegate.desc);
		Type returns = Type.getReturnType(handler.desc);
		List<Type> outerParams = new ArrayList<>(Arrays.asList(delegateParams));
		outerParams.addAll(Arrays.asList(params).subList(stubCount, params.length));   // the Operation, then any @Share
		MethodNode outer = new MethodNode(Opcodes.ASM9, handler.access, handler.name,
				Type.getMethodDescriptor(returns, outerParams.toArray(Type[]::new)), null, null);
		outer.visibleAnnotations = handler.visibleAnnotations == null ? null : new ArrayList<>(handler.visibleAnnotations);
		outer.invisibleAnnotations = handler.invisibleAnnotations == null ? null : new ArrayList<>(handler.invisibleAnnotations);
		int shift = delegateParams.length - stubCount;
		outer.visibleParameterAnnotations = shifted(handler.visibleParameterAnnotations, stubCount, shift, outerParams.size());
		outer.invisibleParameterAnnotations = shifted(handler.invisibleParameterAnnotations, stubCount, shift, outerParams.size());
		int[] slots = new int[outerParams.size()];
		int slot = handlerStatic ? 0 : 1;
		for (int i = 0; i < outerParams.size(); i++) { slots[i] = slot; slot += outerParams.get(i).getSize(); }
		int operation = slots[delegateParams.length];
		InsnList code = outer.instructions;

		LabelNode asItIs = guard.isEmpty() ? null : new LabelNode();
		for (Map.Entry<Integer, AbstractInsnNode> constant : guard.entrySet()) {
			Type type = delegateParams[constant.getKey()];
			code.add(new VarInsnNode(type.getOpcode(Opcodes.ILOAD), slots[constant.getKey()]));
			code.add(constant.getValue().clone(Map.of()));
			switch (type.getSort()) {
				case Type.BOOLEAN, Type.CHAR, Type.BYTE, Type.SHORT, Type.INT -> code.add(new JumpInsnNode(Opcodes.IF_ICMPNE, asItIs));
				case Type.LONG -> { code.add(new InsnNode(Opcodes.LCMP)); code.add(new JumpInsnNode(Opcodes.IFNE, asItIs)); }
				case Type.FLOAT -> { code.add(new InsnNode(Opcodes.FCMPL)); code.add(new JumpInsnNode(Opcodes.IFNE, asItIs)); }
				case Type.DOUBLE -> { code.add(new InsnNode(Opcodes.DCMPL)); code.add(new JumpInsnNode(Opcodes.IFNE, asItIs)); }
				default -> {
					code.add(new MethodInsnNode(Opcodes.INVOKESTATIC, "java/util/Objects", "equals",
							"(Ljava/lang/Object;Ljava/lang/Object;)Z", false));
					code.add(new JumpInsnNode(Opcodes.IFEQ, asItIs));
				}
			}
		}

		// handler(stub's arguments, KernelWrapOperations.reordered(original, no receiver, "positions", this call's arguments), shares…)
		if (!handlerStatic) code.add(new VarInsnNode(Opcodes.ALOAD, 0));
		for (int i = 0; i < stubCount; i++) {
			code.add(new VarInsnNode(outerParams.get(positions[i]).getOpcode(Opcodes.ILOAD), slots[positions[i]]));
		}
		code.add(new VarInsnNode(Opcodes.ALOAD, operation));
		code.add(new InsnNode(Opcodes.ICONST_0));
		code.add(new LdcInsnNode(String.join(",", Arrays.stream(positions).mapToObj(Integer::toString).toList())));
		java.util.BitSet mapped = new java.util.BitSet();
		for (int position : positions) mapped.set(position);
		arguments(code, delegateParams, slots, mapped);
		code.add(new MethodInsnNode(Opcodes.INVOKESTATIC, RUNTIME_OPERATIONS, "reordered",
				"(" + OPERATION + "ZLjava/lang/String;[Ljava/lang/Object;)" + OPERATION, false));
		for (int i = delegateParams.length + 1; i < outerParams.size(); i++) {
			code.add(new VarInsnNode(outerParams.get(i).getOpcode(Opcodes.ILOAD), slots[i]));
		}
		String inner = MixinHandlerShim.asideName(mixin.name, handler.name, MixinHandlerShim.INNER_SUFFIX);
		code.add(MixinHandlerShim.callOwn(mixin, handlerStatic, inner, handler.desc));
		code.add(new InsnNode(returns.getOpcode(Opcodes.IRETURN)));

		if (asItIs != null) {
			// The carrier's own call: the body (or the next wrap inward) as the call made it, without the handler.
			code.add(asItIs);
			code.add(new FrameNode(Opcodes.F_SAME, 0, null, 0, null));
			code.add(new VarInsnNode(Opcodes.ALOAD, operation));
			arguments(code, delegateParams, slots, new java.util.BitSet());
			code.add(new MethodInsnNode(Opcodes.INVOKEINTERFACE, OPERATION.substring(1, OPERATION.length() - 1), "call",
					"([Ljava/lang/Object;)Ljava/lang/Object;", true));
			if (returns.getSort() == Type.VOID) {
				code.add(new InsnNode(Opcodes.POP));
			} else {
				unbox(code, returns);
			}
			code.add(new InsnNode(returns.getOpcode(Opcodes.IRETURN)));
		}
		outer.maxLocals = slot;
		outer.maxStack = 8 + slot * 2;
		handler.name = inner;
		handler.visibleAnnotations = without(handler.visibleAnnotations, injector.desc);
		handler.invisibleAnnotations = without(handler.invisibleAnnotations, injector.desc);
		handler.visibleParameterAnnotations = null;
		handler.invisibleParameterAnnotations = null;
		return outer;
	}

	/** A new {@code Object[]} of {@code types.length} holding each argument not in {@code skipped}, boxed, in its place. */
	private static void arguments(InsnList code, Type[] types, int[] slots, java.util.BitSet skipped) {
		pushInt(code, types.length);
		code.add(new TypeInsnNode(Opcodes.ANEWARRAY, "java/lang/Object"));
		for (int j = 0; j < types.length; j++) {
			if (skipped.get(j)) continue;
			code.add(new InsnNode(Opcodes.DUP));
			pushInt(code, j);
			code.add(new VarInsnNode(types[j].getOpcode(Opcodes.ILOAD), slots[j]));
			String wrapper = wrapper(types[j]);
			if (wrapper != null) {
				code.add(new MethodInsnNode(Opcodes.INVOKESTATIC, wrapper, "valueOf", "(" + types[j].getDescriptor() + ")L" + wrapper + ";", false));
			}
			code.add(new InsnNode(Opcodes.AASTORE));
		}
	}

	/** The {@code Object} on the stack as {@code type}: cast, and unboxed for a primitive. */
	private static void unbox(InsnList code, Type type) {
		String wrapper = wrapper(type);
		if (wrapper == null) {
			code.add(new TypeInsnNode(Opcodes.CHECKCAST, type.getSort() == Type.ARRAY ? type.getDescriptor() : type.getInternalName()));
			return;
		}
		code.add(new TypeInsnNode(Opcodes.CHECKCAST, wrapper));
		code.add(new MethodInsnNode(Opcodes.INVOKEVIRTUAL, wrapper, type.getClassName() + "Value", "()" + type.getDescriptor(), false));
	}

	/** Pushes the zero (or null) of {@code type}. */
	private static void zero(InsnList code, Type type) {
		code.add(new InsnNode(switch (type.getSort()) {
			case Type.BOOLEAN, Type.CHAR, Type.BYTE, Type.SHORT, Type.INT -> Opcodes.ICONST_0;
			case Type.LONG -> Opcodes.LCONST_0;
			case Type.FLOAT -> Opcodes.FCONST_0;
			case Type.DOUBLE -> Opcodes.DCONST_0;
			default -> Opcodes.ACONST_NULL;
		}));
	}

	private static String wrapper(Type type) {
		return switch (type.getSort()) {
			case Type.BOOLEAN -> "java/lang/Boolean";
			case Type.BYTE -> "java/lang/Byte";
			case Type.CHAR -> "java/lang/Character";
			case Type.SHORT -> "java/lang/Short";
			case Type.INT -> "java/lang/Integer";
			case Type.LONG -> "java/lang/Long";
			case Type.FLOAT -> "java/lang/Float";
			case Type.DOUBLE -> "java/lang/Double";
			default -> null;
		};
	}

	private static void pushInt(InsnList code, int value) {
		if (value >= -1 && value <= 5) code.add(new InsnNode(Opcodes.ICONST_0 + value));
		else if (value >= Byte.MIN_VALUE && value <= Byte.MAX_VALUE) code.add(new org.objectweb.asm.tree.IntInsnNode(Opcodes.BIPUSH, value));
		else code.add(new org.objectweb.asm.tree.IntInsnNode(Opcodes.SIPUSH, value));
	}

	/**
	 * How many of an {@code @At}-driven handler's leading parameters its injector's own contract fills, before any
	 * capture of the target method's arguments; -1 when that cannot be told. One for the value kinds; for
	 * {@code @ModifyArg} one, or all of the call's arguments (this Mixin lets it capture nothing); for the call-shaped
	 * kinds the receiver (when the access has one) and arguments of the access the {@code @At} names in {@code body},
	 * plus the {@code Operation} of a {@code @WrapOperation}. {@code plain} is where the handler's annotated (sugar)
	 * parameters begin.
	 */
	static int intrinsicArity(AnnotationNode injector, Type[] params, int plain, MethodNode body) {
		return intrinsicArity(injector, params, plain, body, Map.of());
	}

	private static int intrinsicArity(AnnotationNode injector, Type[] params, int plain, MethodNode body,
			Map<AnnotationNode, String> widened) {
		if (injector == null) return -1;
		if (ONE_VALUE.contains(injector.desc)) return plain >= 1 ? 1 : -1;
		List<AnnotationNode> points = MixinFit.atNodes(injector);
		if (points.size() != 1) return -1;
		AnnotationNode at = points.getFirst();
		String value = MixinFit.asString(MixinFit.value(at, "value"));
		String target = MixinFit.asString(MixinFit.value(at, "target"));
		if (MODIFY_ARG.equals(injector.desc)) {
			if (plain == 1) return 1;
			MixinFit.Member member = target == null ? null : MixinFit.parseMember(target);
			if (member == null || member.desc() == null || !member.desc().startsWith("(")) return -1;
			Type[] call = Type.getArgumentTypes(member.desc());
			return call.length == plain && Arrays.equals(call, Arrays.copyOf(params, plain)) ? plain : -1;
		}
		if (!CALL_SHAPED.contains(injector.desc) || target == null || value == null) return -1;
		int own = accessShape(value, target, at, body, widened.get(at));
		if (own < 0) return -1;
		if (WRAP_OPERATION.equals(injector.desc)) {
			if (own >= plain || !OPERATION.equals(params[own].getDescriptor())) return -1;
			own++;
		}
		return own;
	}

	/** Receiver plus arguments of the access {@code target} names in {@code body}; -1 when absent or not one shape. */
	private static int accessShape(String value, String target, AnnotationNode at, MethodNode body, String widenedTarget) {
		if (body == null || body.instructions == null) return -1;
		if ("NEW".equals(value)) {
			if (!target.startsWith("(")) return -1;   // a class-name NEW: which constructor is not written down
			try {
				return Type.getArgumentTypes(target).length;
			} catch (RuntimeException malformed) {
				Caught.expected(malformed);
				return -1;
			}
		}
		MixinFit.Member member = MixinFit.parseMember(widenedTarget != null ? widenedTarget : target);
		MixinFit.Member original = MixinFit.parseMember(target);
		if (member == null || original == null) return -1;
		boolean field = "FIELD".equals(value);
		if (field && MixinFit.value(at, "args") != null) return -1;   // array element access: another handler shape
		if (!field && !CALL_POINTS.contains(value)) return -1;
		int shape = -1;
		for (AbstractInsnNode insn : body.instructions) {
			int one;
			if (!field && insn instanceof MethodInsnNode call) {
				if (member.desc() == null || !call.name.equals(member.name()) || !call.desc.equals(member.desc())
						|| member.owner() != null && !call.owner.equals(member.owner())) continue;
				// Before redirectWrapper runs, the handler's own call-shaped parameters match the original (short) call.
				String argsDesc = widenedTarget != null && original.desc() != null ? original.desc() : call.desc;
				one = (call.getOpcode() == Opcodes.INVOKESTATIC ? 0 : 1) + Type.getArgumentTypes(argsDesc).length;
			} else if (field && insn instanceof FieldInsnNode access) {
				if (!access.name.equals(member.name()) || member.desc() != null && !access.desc.equals(member.desc())
						|| member.owner() != null && !access.owner.equals(member.owner())) continue;
				one = switch (access.getOpcode()) {
					case Opcodes.GETSTATIC -> 0;
					case Opcodes.GETFIELD, Opcodes.PUTSTATIC -> 1;
					default -> 2;   // PUTFIELD: the receiver and the value
				};
			} else {
				continue;
			}
			if (shape >= 0 && shape != one) return -1;   // a read and a write of one field: no single handler shape
			shape = one;
		}
		return shape;
	}

	/**
	 * Whether the handler's parameters {@code own..plain} — captures of the target's leading arguments — bind to the
	 * same values on the delegate: each is the stub's argument at that position, the stub passes it through as the
	 * delegate's argument at the SAME position, and the delegate declares the same type there. {@code @ModifyArgs}
	 * takes all of the target's arguments or none, and the move changes how many there are.
	 */
	static boolean capturesSurvive(AnnotationNode injector, Type[] params, int own, int plain, MethodNode stub, Delegation delegation) {
		int captured = plain - own;
		if (captured == 0) return true;
		if (captured < 0 || MODIFY_ARGS.equals(injector.desc) || delegation == null) return false;
		Type[] stubParams = Type.getArgumentTypes(stub.desc);
		Type[] delegateParams = Type.getArgumentTypes(delegation.delegate().desc);
		if (captured > stubParams.length || captured > delegateParams.length) return false;
		for (int i = 0; i < captured; i++) {
			if (!params[own + i].equals(stubParams[i]) || delegation.positions()[i] != i || !delegateParams[i].equals(stubParams[i])) return false;
		}
		return true;
	}

	/**
	 * The delegate slot that holds the local a {@code @ModifyVariable} discriminated by {@code ordinal} alone picks in the
	 * method the mod was compiled against, or -1.
	 *
	 * <p>Mixin counts that ordinal over every slot of the handler's type in the local variable table at the point, method
	 * arguments included. On the delegate the carrier's added arguments come first, so the same ordinal picks another
	 * value: NeoForge's {@code ServerExplosion.hurtEntities(List)} takes the exploded blocks ahead of the entity list a
	 * mod's {@code @ModifyVariable(ordinal = 0)} on vanilla's {@code hurtEntities()} modifies. The local is pinned by
	 * what it holds instead: one {@code LOAD}/{@code STORE} point, no shift or target; in the native method the
	 * ordinal picks the same slot at every point; the delegate, its added arguments ({@link #addedArgumentSlots}) aside,
	 * has exactly one slot of that type whose stored values are the native slot's, each the same expression over the
	 * method's own values ({@link NativeCallInlining.Conditions}), stored and accessed as often. A value joined on two
	 * paths ({@code cond ? 1 : 0}, a flag set on either branch) compares as each path's value under the conditions that
	 * reach it ({@code storedDecided}).
	 *
	 * <p>A slice is kept, and judged in both methods: each of its {@code from}/{@code to} points an {@code INVOKE} or
	 * {@code FIELD} of one member, found exactly once in the native method and once in the delegate (and not in the stub),
	 * so it cuts both at the same statement; the slot is picked, and its stores and accesses compared, inside that cut.
	 * puzzleslib's effect-tooltip hook forces vanilla's "show the tooltip" flag in {@code EffectsInInventory.extractText}
	 * from {@code clipText} on; NeoForge's overload holds the same flag, one slot further on, behind the added argument.
	 * {@code -Dforbric.mixinStubRebind.slice=off} leaves a sliced one on the stub.
	 *
	 * <p>All of the above is how Mixin finds and picks from 0.10.0 on. Woven at {@code level} below 0.10.0 (Fabric Loader
	 * gives that to a mod with no {@code fabricloader} floor), Mixin finds a {@code LOAD}/{@code STORE} point in the whole
	 * method, slice or not, and picks the ordinal with its 0.9.2 local walk at each point, so the native ordinal can pick
	 * different locals at different points. Where that is the native pick by construction, the injector keeps its
	 * ordinal ({@link #ORDINAL_KEPT}): no argument the carrier added has the handler's type, and the delegate's other locals
	 * of that type are the native method's, slot for slot in order, each stored the same values and accessed as often across
	 * the whole method; Mixin then discriminates it on the delegate at that level as it does natively. Otherwise (an added
	 * argument of that type, as in {@code hurtEntities}) it is pinned as above over the whole method, the slice set aside
	 * as Mixin sets it aside, and the single native slot is still read with the newer walk's model. That model is not
	 * proved to be the 0.9.2 walk at every point (that walk reads Mixin's class metadata and frames, which this judgement
	 * does not have); MixinStubRebindOrdinalWeaveTest shows the two agreeing on that shape at 0.9.2.
	 */
	static int ordinalLocalPinned(AnnotationNode injector, MethodNode handler, ClassNode target, MethodNode stub, Delegation delegation,
			Ecosystem ecosystem, int level) {
		if (MixinFit.value(injector, "name") != null || MixinFit.value(injector, "index") != null
				|| Boolean.TRUE.equals(MixinFit.value(injector, "argsOnly"))) return -1;
		if (!(MixinFit.value(injector, "ordinal") instanceof Integer ordinal) || ordinal < 0) return -1;
		Type[] params = Type.getArgumentTypes(handler.desc);
		if (params.length == 0 || !params[0].equals(Type.getReturnType(handler.desc))) return -1;
		Type type = params[0];
		List<AnnotationNode> points = MixinFit.atNodes(injector);
		if (points.size() != 1) return -1;
		AnnotationNode at = points.getFirst();
		String value = MixinFit.asString(MixinFit.value(at, "value"));
		if (!LOCAL_POINTS.contains(value) || MixinFit.value(at, "slice") != null || MixinFit.value(at, "shift") != null
				|| MixinFit.value(at, "target") != null || MixinFit.value(at, "ordinal") != null) return -1;
		ClassNode reference = ecosystem == null ? null : NativeGameReferences.reference(ecosystem, target.name);
		MethodNode was = reference == null ? null : reference.methods.stream()
				.filter(m -> m.name.equals(stub.name) && m.desc.equals(stub.desc)).findFirst().orElse(null);
		MethodNode delegate = delegation.delegate();
		if (was == null || was.localVariables == null || delegate.localVariables == null) return -1;
		Object slice = MixinFit.value(injector, "slice");
		if (slice != null && !sliceEnabled()) return -1;
		if (level < org.spongepowered.asm.mixin.FabricUtil.COMPATIBILITY_0_10_0) {
			if (sameLocalsOfType(reference, was, target, delegate, stub, delegation, type)) return ORDINAL_KEPT;
			slice = null;   // Mixin looks in the whole method at this level, natively and on the delegate alike
		}
		Cut nativeCut = Cut.of(slice, was), mergedCut = Cut.of(slice, delegate);
		if (nativeCut == null || mergedCut == null || slice != null && Cut.of(slice, stub) != Cut.ABSENT) return -1;
		int opcode = type.getOpcode("STORE".equals(value) ? Opcodes.ISTORE : Opcodes.ILOAD);
		// The native slot: the ordinal-th of that type among the table's live entries at each access of it, `this` aside.
		int nativeSlot = -1;
		for (AbstractInsnNode insn : was.instructions) {
			if (!nativeCut.contains(was, insn)) continue;
			if (!(insn instanceof VarInsnNode access) || access.getOpcode() != opcode) continue;
			List<Integer> live = liveSlots(was, insn, type, "STORE".equals(value));
			if (!live.contains(access.var)) continue;
			int picked = ordinal < live.size() ? live.get(ordinal) : -1;
			if (picked != access.var) continue;
			if (nativeSlot >= 0 && nativeSlot != picked) return -1;
			nativeSlot = picked;
		}
		if (nativeSlot < 0) return -1;
		NativeCallInlining.Conditions nativeValues = NativeCallInlining.Conditions.of(reference.name, was, Integer.MAX_VALUE);
		NativeCallInlining.Conditions mergedValues = NativeCallInlining.Conditions.of(target.name, delegate, Integer.MAX_VALUE);
		if (nativeValues == null || mergedValues == null) return -1;
		List<String> wanted = stored(was, nativeSlot, type, nativeValues, nativeCut);
		int wantedAccesses = accesses(was, nativeSlot, opcode, nativeCut);
		if (wanted == null || wanted.isEmpty()) return -1;
		java.util.BitSet added = addedArgumentSlots(stub, delegation);
		int base = (delegate.access & Opcodes.ACC_STATIC) != 0 ? 0 : 1, found = -1;
		java.util.Set<Integer> slots = new java.util.TreeSet<>();
		for (LocalVariableNode local : delegate.localVariables) if (local.desc.equals(type.getDescriptor()) && local.index >= base && !added.get(local.index)) slots.add(local.index);
		for (int slot : slots) {
			if (!wanted.equals(stored(delegate, slot, type, mergedValues, mergedCut)) || accesses(delegate, slot, opcode, mergedCut) != wantedAccesses) continue;
			if (found >= 0) return -1;
			found = slot;
		}
		return found;
	}

	/**
	 * Where a {@code @Slice} cuts a method: from its {@code from} point to its {@code to} point, both inclusive, as Mixin
	 * cuts it; the whole method without one. Only points this can find again in another method are read — an
	 * {@code INVOKE} or {@code FIELD} of one member, without ordinal or shift, found exactly once.
	 */
	record Cut(AbstractInsnNode from, AbstractInsnNode to) {
		/** A slice whose points are not in the method at all (the stub, for a body the slice is about). */
		static final Cut ABSENT = new Cut(null, null);
		private static final Cut WHOLE = new Cut(null, null);

		/** The cut {@code slice} makes in {@code method}: {@link #WHOLE} without one, {@link #ABSENT}, or null when unreadable. */
		static Cut of(Object slice, MethodNode method) {
			if (slice == null) return WHOLE;
			// Mixin 0.17.4 declares slice as an array: one element is the slice, as the single value older Mixins declare.
			if (slice instanceof List<?> one && one.size() == 1) slice = one.get(0);
			if (!(slice instanceof AnnotationNode node) || MixinFit.value(node, "id") != null) return null;
			Object from = MixinFit.value(node, "from"), to = MixinFit.value(node, "to");
			if (from == null && to == null) return WHOLE;
			AbstractInsnNode start = null, end = null;
			int absent = 0;
			for (Object point : java.util.Arrays.asList(from, to)) {
				if (point == null) continue;
				if (!(point instanceof AnnotationNode at)) return null;
				String kind = MixinFit.asString(MixinFit.value(at, "value"));
				String member = MixinFit.asString(MixinFit.value(at, "target"));
				if (member == null || !("INVOKE".equals(kind) || "FIELD".equals(kind)) || MixinFit.value(at, "ordinal") != null
						|| MixinFit.value(at, "shift") != null || MixinFit.value(at, "by") != null) return null;
				List<AbstractInsnNode> hits = anchors(method, kind, member);
				if (hits == null || hits.size() > 1) return null;
				if (hits.isEmpty()) { absent++; continue; }
				if (point == from) start = hits.getFirst();
				else end = hits.getFirst();
			}
			if (absent > 0) return absent == (from == null ? 0 : 1) + (to == null ? 0 : 1) ? ABSENT : null;
			return new Cut(start, end);
		}

		boolean contains(MethodNode method, AbstractInsnNode insn) {
			if (this == WHOLE) return true;
			if (this == ABSENT) return false;
			int at = method.instructions.indexOf(insn);
			return (from == null || method.instructions.indexOf(from) <= at) && (to == null || at <= method.instructions.indexOf(to));
		}
	}

	/**
	 * Whether {@code delegate}'s locals of {@code type} are {@code was}'s, so that an ordinal counted over them picks the same
	 * value in both at any point and by any of Mixin's walks: no argument the carrier added is of that type, and the other
	 * slots of that type, `this` aside, pair up in slot order, each pair stored the same expressions, loaded and stored as
	 * often, and named by as many table entries, across the whole method.
	 */
	private static boolean sameLocalsOfType(ClassNode reference, MethodNode was, ClassNode target, MethodNode delegate, MethodNode stub,
			Delegation delegation, Type type) {
		Type[] params = Type.getArgumentTypes(delegate.desc);
		if (delegation.sources() == null || delegation.sources().length != params.length) return false;
		for (int i = 0; i < params.length; i++) if (delegation.sources()[i] == CONSTANT && params[i].equals(type)) return false;
		java.util.BitSet added = addedArgumentSlots(stub, delegation);
		List<Integer> natives = slotsOfType(was, type, new java.util.BitSet()), merged = slotsOfType(delegate, type, added);
		if (natives.isEmpty() || natives.size() != merged.size()) return false;
		NativeCallInlining.Conditions nativeValues = NativeCallInlining.Conditions.of(reference.name, was, Integer.MAX_VALUE);
		NativeCallInlining.Conditions mergedValues = NativeCallInlining.Conditions.of(target.name, delegate, Integer.MAX_VALUE);
		if (nativeValues == null || mergedValues == null) return false;
		int load = type.getOpcode(Opcodes.ILOAD), store = type.getOpcode(Opcodes.ISTORE);
		for (int i = 0; i < natives.size(); i++) {
			int n = natives.get(i), m = merged.get(i);
			List<String> stores = stored(was, n, type, nativeValues, Cut.WHOLE);
			if (stores == null || !stores.equals(stored(delegate, m, type, mergedValues, Cut.WHOLE))) return false;
			if (accesses(was, n, load, Cut.WHOLE) != accesses(delegate, m, load, Cut.WHOLE)
					|| accesses(was, n, store, Cut.WHOLE) != accesses(delegate, m, store, Cut.WHOLE)
					|| entries(was, n, type) != entries(delegate, m, type)) return false;
		}
		return true;
	}

	/** The slots the table gives {@code type}, `this` and {@code excluded} aside, in order. */
	private static List<Integer> slotsOfType(MethodNode method, Type type, java.util.BitSet excluded) {
		java.util.Set<Integer> out = new java.util.TreeSet<>();
		int base = (method.access & Opcodes.ACC_STATIC) != 0 ? 0 : 1;
		for (LocalVariableNode local : method.localVariables)
			if (local.index >= base && local.desc.equals(type.getDescriptor()) && !excluded.get(local.index)) out.add(local.index);
		return new ArrayList<>(out);
	}

	private static int entries(MethodNode method, int slot, Type type) {
		int n = 0;
		for (LocalVariableNode local : method.localVariables) if (local.index == slot && local.desc.equals(type.getDescriptor())) n++;
		return n;
	}

	/** The slots of {@code type} the table names live at {@code insn} (just after it, for a store), `this` aside, in order. */
	private static List<Integer> liveSlots(MethodNode method, AbstractInsnNode insn, Type type, boolean store) {
		AbstractInsnNode live = insn;
		if (store) {
			live = insn.getNext();
			while (live != null && live.getOpcode() < 0) live = live.getNext();
		}
		java.util.Set<Integer> out = new java.util.TreeSet<>();
		if (live == null) return List.of();
		int where = method.instructions.indexOf(live), base = (method.access & Opcodes.ACC_STATIC) != 0 ? 0 : 1;
		for (LocalVariableNode local : method.localVariables)
			if (local.index >= base && local.desc.equals(type.getDescriptor()) && method.instructions.indexOf(local.start) <= where
					&& where < method.instructions.indexOf(local.end)) out.add(local.index);
		return new ArrayList<>(out);
	}

	/** The expressions stored into {@code slot} inside {@code cut}, in order; null when one cannot be read. */
	private static List<String> stored(MethodNode method, int slot, Type type, NativeCallInlining.Conditions values, Cut cut) {
		List<String> out = new ArrayList<>();
		int opcode = type.getOpcode(Opcodes.ISTORE);
		for (AbstractInsnNode insn : method.instructions) {
			if (!(insn instanceof VarInsnNode store) || store.getOpcode() != opcode || store.var != slot || !cut.contains(method, insn)) continue;
			String expression = values.storedDecided(store);
			if (expression == null || expression.contains("?") || UNRESOLVED_JOIN.matcher(expression).find()) return null;
			out.add(expression);
		}
		return out;
	}

	/** A join {@code storedDecided} could not write out: one inside an operand rather than a stored value or a local's. */
	private static final java.util.regex.Pattern UNRESOLVED_JOIN = java.util.regex.Pattern.compile("\\bjoin(?!\\[)");

	private static int accesses(MethodNode method, int slot, int opcode, Cut cut) {
		int n = 0;
		for (AbstractInsnNode insn : method.instructions)
			if (insn instanceof VarInsnNode access && access.getOpcode() == opcode && access.var == slot && cut.contains(method, insn)) n++;
		return n;
	}

	/**
	 * Whether a {@code @ModifyVariable} that changes one of the target's arguments where the method begins picks the same
	 * argument on the delegate: {@code argsOnly}, one {@code @At("HEAD")} (no slice, shift or target), discriminated by its
	 * {@code ordinal} among the arguments of the handler's type, or by being the only one — no {@code name} or
	 * {@code index}, which read local tables and slots the carrier renumbered — and the stub argument that picks is handed
	 * to the delegate unchanged, as the argument the same rule picks there ({@link #argumentSurvives}).
	 *
	 * <p>On the stub the modifier runs before the forwarding call and changes what the delegate receives, so a caller of the
	 * stub sees it on the delegate as well; but a caller of the delegate itself — the game's own — never reaches it.
	 * architectury's tooltip position event changes vanilla's {@code tooltip(Font, List, int, int, ClientTooltipPositioner,
	 * Identifier)} x and y that way at its head, beside the HEAD callback that fires the event and fills the position the
	 * modifiers read; that callback moved to the body, the modifiers stayed on the stub, and the deferred tooltip — drawn
	 * through the body directly — never moved. Moved too, the three run in the one head in their native order.
	 */
	static boolean headArgumentMoved(AnnotationNode injector, MethodNode handler, MethodNode stub, Delegation delegation) {
		if (!Boolean.TRUE.equals(MixinFit.value(injector, "argsOnly")) || MixinFit.value(injector, "index") != null
				|| !MixinFit.stringList(MixinFit.value(injector, "name")).isEmpty() || MixinFit.value(injector, "slice") != null) return false;
		Type[] params = Type.getArgumentTypes(handler.desc);
		if (params.length == 0 || !params[0].equals(Type.getReturnType(handler.desc))) return false;
		List<AnnotationNode> points = MixinFit.atNodes(injector);
		if (points.size() != 1) return false;
		AnnotationNode at = points.getFirst();
		if (!"HEAD".equals(MixinFit.asString(MixinFit.value(at, "value"))) || MixinFit.value(at, "slice") != null
				|| MixinFit.value(at, "shift") != null || MixinFit.value(at, "target") != null) return false;
		Object ordinal = MixinFit.value(injector, "ordinal");
		if (ordinal != null && !(ordinal instanceof Integer n && n >= 0)) return false;
		return argumentSurvives(params[0], ordinal, stub, delegation);
	}

	/**
	 * Whether a {@code @ModifyVariable}'s one named local is in the delegate and not the stub, provably, and reached by
	 * its {@code @At}: one name and no {@code ordinal}/{@code index}/{@code argsOnly} discriminator; the stub declares
	 * no local of that name; every entry of that name in the delegate's table is one slot of the handler's type; and
	 * the delegate loads or stores that slot, while the name is live, more times than the {@code @At}'s ordinal.
	 */
	private static boolean namedLocalMoved(AnnotationNode injector, MethodNode handler, MethodNode stub, MethodNode delegate) {
		List<String> names = MixinFit.stringList(MixinFit.value(injector, "name"));
		if (names.size() != 1 || MixinFit.value(injector, "index") != null || MixinFit.value(injector, "ordinal") != null
				|| Boolean.TRUE.equals(MixinFit.value(injector, "argsOnly")) || MixinFit.value(injector, "slice") != null) return false;
		Type[] params = Type.getArgumentTypes(handler.desc);
		if (params.length == 0 || !params[0].equals(Type.getReturnType(handler.desc))) return false;
		String name = names.getFirst();
		if (stub.localVariables != null && stub.localVariables.stream().anyMatch(local -> local.name.equals(name))) return false;
		if (delegate.localVariables == null) return false;
		List<LocalVariableNode> entries = delegate.localVariables.stream().filter(local -> local.name.equals(name)).toList();
		if (entries.isEmpty()) return false;
		int slot = entries.getFirst().index;
		for (LocalVariableNode entry : entries) if (entry.index != slot || !entry.desc.equals(params[0].getDescriptor())) return false;

		List<AnnotationNode> points = MixinFit.atNodes(injector);
		if (points.size() != 1) return false;
		AnnotationNode at = points.getFirst();
		String value = MixinFit.asString(MixinFit.value(at, "value"));
		if (!LOCAL_POINTS.contains(value) || MixinFit.value(at, "slice") != null || MixinFit.value(at, "shift") != null
				|| MixinFit.value(at, "target") != null) return false;
		Object ordinal = MixinFit.value(at, "ordinal");
		if (ordinal != null && !(ordinal instanceof Integer)) return false;
		boolean store = "STORE".equals(value);
		int opcode = params[0].getOpcode(store ? Opcodes.ISTORE : Opcodes.ILOAD);
		int accesses = 0;
		for (AbstractInsnNode insn : delegate.instructions) {
			if (!(insn instanceof VarInsnNode access) || access.getOpcode() != opcode || access.var != slot) continue;
			// A store starts the variable: the name is live from the next instruction, not at the store itself.
			AbstractInsnNode live = insn;
			if (store) {
				live = insn.getNext();
				while (live != null && live.getOpcode() < 0) live = live.getNext();
			}
			if (live == null) continue;
			int where = delegate.instructions.indexOf(live);
			for (LocalVariableNode entry : entries) {
				if (delegate.instructions.indexOf(entry.start) <= where && where < delegate.instructions.indexOf(entry.end)) {
					accesses++;
					break;
				}
			}
		}
		int wanted = ordinal instanceof Integer n ? n : -1;
		return wanted < 0 ? accesses > 0 : accesses > wanted;
	}

	/**
	 * What a NeoForge mod was compiled against where a row's stub now stands: how NeoForge's OWN patched class (the raw
	 * base, before the vanilla twins) binds the two selectors that land on the stub — vanilla's name alone, and vanilla's
	 * descriptor. CarrierStubCensusTest reads it off the raw base with {@link #of}.
	 */
	enum Shape {
		/** Vanilla's signature is a body there, the first of its name: both selectors ran on code. */
		BODY("body", true, true),
		/** A body, but another overload of that name is declared before it: only the descriptor ran on code. */
		DESCRIPTOR_BODY("descriptor-body", false, true),
		/**
		 * Vanilla's signature is gone there and the widened overload, first of its name, is a body: only the name ran on
		 * code. MinecraftForge widened {@code ServerExplosion.hurtEntities} and kept no stub; NeoForge kept one.
		 */
		OVERLOAD_BODY("overload-body", true, false),
		/** The carrier keeps a forwarding stub there itself: the mod was compiled against the stub-first shape. */
		STUB("stub", false, false),
		/** Nothing there a selector of vanilla's could have landed on. */
		ABSENT("absent", false, false);

		final String token;
		private final boolean byName, byDescriptor;

		Shape(String token, boolean byName, boolean byDescriptor) {
			this.token = token;
			this.byName = byName;
			this.byDescriptor = byDescriptor;
		}

		/** Whether a selector of that form ran on code on this platform. */
		boolean ranOnCode(boolean byName) {
			return byName ? this.byName : byDescriptor;
		}

		static Shape parse(String token) {
			for (Shape shape : values()) if (shape.token.equals(token)) return shape;
			return null;
		}

		/** How {@code platform} (a carrier's own patched class, with code) holds vanilla's {@code name+stubDesc}. */
		static Shape of(ClassNode platform, String name, String stubDesc, String delegateDesc) {
			if (platform == null || platform.methods == null) return ABSENT;
			MethodNode first = null, stub = null, overload = null;
			for (MethodNode m : platform.methods) {
				if (!m.name.equals(name)) continue;
				if (first == null) first = m;
				if (m.desc.equals(stubDesc)) stub = m;
				if (m.desc.equals(delegateDesc)) overload = m;
			}
			if (stub != null) {
				if (stub.instructions == null || stub.instructions.size() == 0) return ABSENT;   // abstract: nothing ran there
				if (delegation(platform, stub) != null) return STUB;
				return first == stub ? BODY : DESCRIPTOR_BODY;
			}
			if (overload != null && first == overload && overload.instructions != null && overload.instructions.size() > 0) {
				return delegation(platform, overload) != null ? STUB : OVERLOAD_BODY;
			}
			return ABSENT;
		}
	}

	/** One row's column: what a NeoForge mod was compiled against at that stub. */
	record Row(Shape neo) {
		/** Whether a mod of {@code ecosystem} with a name-only ({@code byName}) or descriptor selector moves along this row. */
		boolean moves(Ecosystem ecosystem, boolean byName) {
			if (ecosystem == Ecosystem.FABRIC) return true;   // compiled against vanilla, where the row's signature is the body
			if (!forgeFamilyEnabled()) return false;
			Shape shape = ecosystem == Ecosystem.NEOFORGE ? neo : null;
			return shape != null && shape.ranOnCode(byName);
		}

		/** Whether a selector of either form ran on code on {@code ecosystem}'s own platform, whatever the switches say. */
		boolean ranOnCode(Ecosystem ecosystem) {
			if (ecosystem == Ecosystem.FABRIC) return true;
			Shape shape = ecosystem == Ecosystem.NEOFORGE ? neo : null;
			return shape != null && (shape.ranOnCode(true) || shape.ranOnCode(false));
		}
	}

	/** The rows by {@code owner#stubNameDesc -> delegateDesc}; a row without columns moves Fabric mods only. */
	static Map<String, Row> carrierStubs() {
		Map<String, Row> rows = carrierStubs;
		if (rows != null) return rows;
		Map<String, Row> loaded = new java.util.HashMap<>();
		try (java.io.InputStream in = MixinStubRebind.class.getResourceAsStream(TABLE)) {
			if (in != null) {
				for (String line : new String(in.readAllBytes(), java.nio.charset.StandardCharsets.UTF_8).split("\n")) {
					if (line.isBlank() || line.startsWith("#")) continue;
					String[] parts = line.trim().split(" ");
					if (parts.length < 3 || !"->".equals(parts[1])) continue;
					Shape neo = Shape.STUB;
					for (int i = 3; i < parts.length; i++) {
						// Other tokens are ignored: a forge= column from a table written while MinecraftForge mods loaded moves nobody.
						if (parts[i].startsWith("neo=")) neo = java.util.Objects.requireNonNullElse(Shape.parse(parts[i].substring(4)), Shape.STUB);
					}
					loaded.put(parts[0] + " -> " + parts[2], new Row(neo));
				}
			}
		} catch (java.io.IOException unreadable) {
			Caught.warn(unreadable, "[Forbric/Mixin] could not read %s; no injector moves off a stub", TABLE);
		}
		carrierStubs = Map.copyOf(loaded);
		return carrierStubs;
	}

	/**
	 * The target method Mixin binds one {@code selector} to, for a caller holding the selector rather than its handler: read
	 * as Mixin reads it ({@link MixinTargetSelectors#single}) — a bare name binds the first declared method of that name,
	 * a descriptor the one it names, however the selector is written (owner prefix, dotted owner, whitespace), and an owner
	 * other than {@code target} binds nothing. Null for a pattern or quantifier. A caller holding the handler asks
	 * {@link MixinTargetSelectors#one} instead, which also reads an array of spellings as the one method it binds.
	 */
	static MethodNode bound(ClassNode target, String selector) {
		return MixinTargetSelectors.single(selector, target);
	}

	/**
	 * A stub's delegate, and for each stub parameter the delegate position it reaches unchanged (-1: not directly).
	 * {@code computed}: the stub works an argument out — a call, a field of an object, a lambda over what it captures —
	 * rather than only loading, constructing and forwarding. Such a stub heads a row of {@code carrier-stubs.txt} only
	 * where nothing in the game calls it (CarrierStubCensusTest): an injector there never runs. One the game
	 * still calls runs its injectors for every caller it has, and the delegate may have callers of its own the stub
	 * never stood for — NeoForge's registry snapshot calls {@code MappedRegistry.register(int, …)} directly, where
	 * fabric-registry-sync's add-entry callback on {@code register(ResourceKey, …)} has no business firing.
	 */
	/**
	 * @param sources for each argument of the delegate, what the stub hands it: the stub's argument of that index, or
	 *                {@link #CONSTANT} — a value built from constants alone (a literal, {@code null}, a static field, a
	 *                zero-argument static factory such as {@code List.of()}, a lambda capturing nothing, a construction from
	 *                such values) — or {@link #COMPUTED}, anything worked out from the stub's arguments or fields; null when
	 *                not recorded
	 */
	record Delegation(MethodNode delegate, int[] positions, boolean computed, int[] sources) {
		Delegation(MethodNode delegate, int[] positions, boolean computed) {
			this(delegate, positions, computed, null);
		}
	}

	/** {@link Delegation#sources}: a value of constants alone. */
	static final int CONSTANT = -3;
	/** {@link Delegation#sources}: a value worked out from the stub's arguments, its receiver or its fields. */
	static final int COMPUTED = -1;

	/**
	 * The one same-name overload {@code stub} forwards to, with the argument mapping, when {@code stub} is nothing else:
	 * loads, constants, fields, lambdas, and calls and constructions whose results are arguments, feeding one call,
	 * whose result is returned unchanged. Null otherwise — a call whose result goes nowhere does something besides
	 * forwarding, except javac's null check of a bound method reference's receiver ({@link #nullCheckOfCopy}).
	 */
	static Delegation delegation(ClassNode owner, MethodNode stub) {
		if (stub.instructions == null || stub.instructions.size() == 0) return null;
		if ((stub.access & (Opcodes.ACC_BRIDGE | Opcodes.ACC_SYNTHETIC)) != 0) return null;   // a compiler's bridge, not a carrier's stub
		boolean isStatic = (stub.access & Opcodes.ACC_STATIC) != 0;
		Type[] stubParams = Type.getArgumentTypes(stub.desc);
		int[] paramBySlot = new int[256];
		Arrays.fill(paramBySlot, -1);
		int slot = isStatic ? 0 : 1;
		for (int i = 0; i < stubParams.length; i++) { if (slot < 256) paramBySlot[slot] = i; slot += stubParams[i].getSize(); }
		List<Integer> stack = new ArrayList<>();   // each entry: the stub parameter it is, -1 synthesized, -2 this
		boolean computed = false;
		MethodInsnNode call = null;
		MethodNode found = null;
		int[] mapping = null, sources = null;
		AbstractInsnNode after = null;
		for (AbstractInsnNode insn = stub.instructions.getFirst(); insn != null; insn = insn.getNext()) {
			int op = insn.getOpcode();
			if (op < 0) continue;
			if (call != null) { after = insn; break; }
			if (insn instanceof VarInsnNode load && op >= Opcodes.ILOAD && op <= Opcodes.ALOAD) {
				stack.add(load.var < 256 ? paramBySlot[load.var] : -1);
				if (!isStatic && load.var == 0) stack.set(stack.size() - 1, -2);
			} else if (insn instanceof LdcInsnNode || (op >= Opcodes.ACONST_NULL && op <= Opcodes.DCONST_1) || op == Opcodes.BIPUSH || op == Opcodes.SIPUSH) {
				stack.add(CONSTANT);
			} else if (insn instanceof FieldInsnNode get && op == Opcodes.GETSTATIC) {
				stack.add(CONSTANT);
			} else if (insn instanceof TypeInsnNode type && op == Opcodes.NEW) {
				stack.add(CONSTANT);   // stays one only if its constructor is handed constants alone
			} else if (insn instanceof InvokeDynamicInsnNode indy
					&& "java/lang/invoke/LambdaMetafactory".equals(indy.bsm.getOwner())
					&& ("metafactory".equals(indy.bsm.getName()) || "altMetafactory".equals(indy.bsm.getName()))) {
				// A lambda or method reference: a constant when it captures nothing, else built from what it captures
				// (EntityFluidInteraction.update(Entity, boolean) wraps its flag in the Predicate the body takes).
				int captured = Type.getArgumentTypes(indy.desc).length;
				if (stack.size() < captured) return null;
				for (int k = 0; k < captured; k++) stack.removeLast();
				stack.add(captured > 0 ? COMPUTED : CONSTANT);
				computed |= captured > 0;
			} else if (insn instanceof FieldInsnNode get && op == Opcodes.GETFIELD) {
				if (stack.isEmpty()) return null;
				stack.set(stack.size() - 1, -1);
				computed = true;
			} else if (op == Opcodes.DUP) {
				if (stack.isEmpty()) return null;
				AbstractInsnNode checked = nullCheckOfCopy(insn);
				if (checked != null) { insn = checked; continue; }   // the stack as it was: the value it checked is still on top
				stack.add(stack.getLast());
			} else if (op == Opcodes.CHECKCAST) {
				if (stack.isEmpty()) return null;
				stack.set(stack.size() - 1, -1);
			} else if (insn instanceof MethodInsnNode m) {
				Type[] args = Type.getArgumentTypes(m.desc);
				if (m.name.equals("<init>") && op == Opcodes.INVOKESPECIAL) {
					if (stack.size() < args.length + 1) return null;
					boolean constants = true;
					for (int k = 0; k <= args.length; k++) constants &= stack.removeLast() == CONSTANT;   // the args and the dup'd instance
					// The NEW's own entry is still below: a construction from anything but constants is computed.
					if (!constants && !stack.isEmpty() && stack.getLast() == CONSTANT) stack.set(stack.size() - 1, COMPUTED);
					continue;
				}
				boolean sameNameWidened = m.owner.equals(owner.name) && m.name.equals(stub.name) && !m.desc.equals(stub.desc)
						&& (op == Opcodes.INVOKESTATIC) == isStatic;
				boolean renamedWidened = !sameNameWidened && m.owner.equals(owner.name) && !m.name.equals("<init>")
						&& !m.name.equals(stub.name) && !m.desc.equals(stub.desc)
						&& (op == Opcodes.INVOKESTATIC) == isStatic
						&& Type.getArgumentTypes(m.desc).length > stubParams.length
						&& isTailForwardCall(m, stub, insn);
				boolean delegationCall = sameNameWidened || renamedWidened;
				if (!delegationCall) {
					// Argument construction: a call whose result is an argument of the forward — a zero-argument static
					// factory, or what vanilla's body computed inline and the carrier now computes first
					// (Player.doSweepAttack's target.getBoundingBox().inflate(1, 0.25, 1), Entity's getOnPosLegacy()).
					// A call whose result is not passed on (void, or popped) is the stub doing something else: no stub. The
					// one popped call read past is javac's null check of a copy (the DUP branch, nullCheckOfCopy).
					if (Type.getReturnType(m.desc).getSort() == Type.VOID) return null;
					if (m.owner.equals(owner.name) && m.name.equals(stub.name)) return null;   // another overload of its own
					int consumed = args.length + (op == Opcodes.INVOKESTATIC ? 0 : 1);
					if (stack.size() < consumed) return null;
					for (int k = 0; k < consumed; k++) stack.removeLast();
					stack.add(consumed > 0 ? COMPUTED : CONSTANT);
					computed |= consumed > 0;   // a zero-argument static factory is a constant
					continue;
				}
				int receiver = isStatic ? 0 : 1;
				if (stack.size() != args.length + receiver) return null;
				if (!isStatic && stack.getFirst() != -2) return null;
				int[] positions = new int[stubParams.length];
				Arrays.fill(positions, -1);
				sources = new int[args.length];
				for (int j = 0; j < args.length; j++) {
					int source = stack.get(receiver + j);
					sources[j] = source >= 0 || source == CONSTANT ? source : COMPUTED;
					if (source >= 0) {
						if (positions[source] >= 0) return null;   // one stub argument passed twice: ambiguous
						positions[source] = j;
					}
				}
				call = m;
				stack.clear();
				MethodNode delegate = null;
				for (MethodNode candidate : owner.methods) if (candidate.name.equals(m.name) && candidate.desc.equals(m.desc)) delegate = candidate;
				if (delegate == null || (delegate.access & Opcodes.ACC_STATIC) != (stub.access & Opcodes.ACC_STATIC)) return null;
				if ((delegate.access & (Opcodes.ACC_ABSTRACT | Opcodes.ACC_NATIVE)) != 0 || delegate.instructions == null
						|| delegate.instructions.size() == 0) return null;   // nothing there to inject into
				if (!Type.getReturnType(delegate.desc).equals(Type.getReturnType(stub.desc))) return null;
				mapping = positions;
				found = delegate;
			} else {
				return null;
			}
		}
		if (call == null || after == null || after.getOpcode() < Opcodes.IRETURN || after.getOpcode() > Opcodes.RETURN) return null;
		for (AbstractInsnNode insn = after.getNext(); insn != null; insn = insn.getNext()) if (insn.getOpcode() >= 0) return null;
		return new Delegation(found, mapping, computed, sources);
	}

	/** True when {@code callInsn} is immediately followed (ignoring non-opcode nodes) by the method's sole return. */
	private static boolean isTailForwardCall(MethodInsnNode m, MethodNode stub, AbstractInsnNode callInsn) {
		if (!Type.getReturnType(m.desc).equals(Type.getReturnType(stub.desc))) return false;
		AbstractInsnNode next = callInsn.getNext();
		while (next != null && next.getOpcode() < 0) next = next.getNext();
		if (next == null || next.getOpcode() != Type.getReturnType(stub.desc).getOpcode(Opcodes.IRETURN)) return false;
		for (AbstractInsnNode rest = next.getNext(); rest != null; rest = rest.getNext()) {
			if (rest.getOpcode() >= 0) return false;
		}
		return true;
	}

	/**
	 * The {@code pop} closing javac's null check of a bound method reference's receiver (JLS 15.13.3) that {@code dup}
	 * opens — {@code dup; invokestatic Objects.requireNonNull(Object)Object; pop}, or {@code dup; invokevirtual
	 * Object.getClass(); pop} as javac wrote it before 9 — with labels, line numbers and frames between skipped; null
	 * otherwise. The three leave the stack as it was (or throw), so {@link #delegation} reads past them: the one popped
	 * call that is no work of the stub's own. Any other call whose result is dropped still is.
	 */
	static AbstractInsnNode nullCheckOfCopy(AbstractInsnNode dup) {
		AbstractInsnNode check = dup.getNext();
		while (check != null && check.getOpcode() < 0) check = check.getNext();
		if (!(check instanceof MethodInsnNode m)) return null;
		boolean requireNonNull = m.getOpcode() == Opcodes.INVOKESTATIC && "java/util/Objects".equals(m.owner)
				&& "requireNonNull".equals(m.name) && "(Ljava/lang/Object;)Ljava/lang/Object;".equals(m.desc);
		boolean getClass = m.getOpcode() == Opcodes.INVOKEVIRTUAL && "java/lang/Object".equals(m.owner)
				&& "getClass".equals(m.name) && "()Ljava/lang/Class;".equals(m.desc);
		if (!requireNonNull && !getClass) return null;
		AbstractInsnNode pop = check.getNext();
		while (pop != null && pop.getOpcode() < 0) pop = pop.getNext();
		return pop != null && pop.getOpcode() == Opcodes.POP ? pop : null;
	}

	/** A {@code @Local} that names nothing — no ordinal or index, not limited to the arguments: MixinExtras' implicit mode. */
	private static boolean byTypeOnly(AnnotationNode local) {
		return MixinFit.value(local, "ordinal") == null && MixinFit.value(local, "index") == null
				&& !Boolean.TRUE.equals(MixinFit.value(local, "argsOnly"));
	}

	/**
	 * Whether a by-type-only {@code @Local} of {@code type} is decided on {@code delegate}: at every {@code INVOKE} or
	 * {@code FIELD} anchor of {@code points}, exactly one local slot past {@code this} can hold that type there as
	 * MixinExtras counts ({@link #typedAbove}) — its implicit mode fails the injection on none or on two — the
	 * delegate's local variable table names that slot there, and Mixin still holds it there
	 * ({@link #loadedOrStoredSinceAFrame}).
	 */
	static boolean theOnlyLocalOfItsType(ClassNode owner, MethodNode delegate, Type type, List<AnnotationNode> points) {
		return theOnlyLocalOfItsType(owner, delegate, type, points, Map.of());
	}

	private static boolean theOnlyLocalOfItsType(ClassNode owner, MethodNode delegate, Type type, List<AnnotationNode> points,
			Map<AnnotationNode, String> widened) {
		return onlyLocalOfItsType(owner, delegate, type, points, new java.util.BitSet(), widened) >= 0;
	}

	/**
	 * The delegate's parameter slots that hold a value vanilla's body cannot have held in a local: the stub hands them a
	 * value of constants alone ({@link #CONSTANT} — architectury's case, NeoForge's {@code hurtEntities()} passing
	 * {@code List.of()} as the affected blocks). A value the stub works out from its own arguments or fields
	 * ({@link #COMPUTED}) is not set aside: that is what vanilla's body computed inline, often into a local the carrier
	 * hoisted into the stub (the stub-purity rule allows exactly that), and a by-type {@code @Local} may have read that
	 * very local natively — setting it aside would pin the other one.
	 */
	static java.util.BitSet addedArgumentSlots(MethodNode stub, Delegation delegation) {
		MethodNode delegate = delegation.delegate();
		Type[] params = Type.getArgumentTypes(delegate.desc);
		java.util.BitSet slots = new java.util.BitSet();
		if (delegation.sources() == null || delegation.sources().length != params.length) return slots;
		int slot = (delegate.access & Opcodes.ACC_STATIC) != 0 ? 0 : 1;
		for (int i = 0; i < params.length; i++) {
			if (delegation.sources()[i] == CONSTANT) slots.set(slot);
			slot += params[i].getSize();
		}
		return slots;
	}

	/**
	 * The one slot a by-type {@code @Local} of {@code type} reads on {@code delegate} at every anchor of {@code points}, the
	 * slots in {@code excluded} aside — as {@link #theOnlyLocalOfItsType} decides it — or -1. With nothing excluded it
	 * is MixinExtras' own implicit pick; with a slot excluded it is the pick an explicit {@code index} has to make.
	 */
	static int onlyLocalOfItsType(ClassNode owner, MethodNode delegate, Type type, List<AnnotationNode> points, java.util.BitSet excluded) {
		return onlyLocalOfItsType(owner, delegate, type, points, excluded, Map.of());
	}

	private static int onlyLocalOfItsType(ClassNode owner, MethodNode delegate, Type type, List<AnnotationNode> points,
			java.util.BitSet excluded, Map<AnnotationNode, String> widened) {
		if (delegate.localVariables == null || delegate.instructions == null) return -1;
		if (type.getSort() != Type.OBJECT && type.getSort() != Type.ARRAY) return -1;
		List<AbstractInsnNode> anchors = new ArrayList<>();
		for (AnnotationNode at : points) {
			String value = MixinFit.asString(MixinFit.value(at, "value"));
			String member = MixinFit.asString(MixinFit.value(at, "target"));
			if (!"INVOKE".equals(value) && !"FIELD".equals(value) || member == null) return -1;
			// BEFORE and AFTER one call or field access leave the locals as they are; BY walks past other instructions.
			if (MixinFit.value(at, "shift") instanceof String[] shift && !"BEFORE".equals(shift[1]) && !"AFTER".equals(shift[1])) return -1;
			List<AbstractInsnNode> found = anchors(delegate, value, widened.getOrDefault(at, member));
			if (found == null || found.isEmpty()) return -1;
			anchors.addAll(found);
		}
		org.objectweb.asm.tree.analysis.Frame<org.objectweb.asm.tree.analysis.BasicValue>[] frames;
		try {
			frames = new org.objectweb.asm.tree.analysis.Analyzer<>(new TypedValues(type)).analyze(owner.name, delegate);
		} catch (org.objectweb.asm.tree.analysis.AnalyzerException | RuntimeException unanalysable) {
			Caught.expected(unanalysable);
			return -1;
		}
		int base = (delegate.access & Opcodes.ACC_STATIC) != 0 ? 0 : 1;   // Mixin's baseArgIndex: never `this`
		int decided = -1;
		for (AbstractInsnNode anchor : anchors) {
			int at = delegate.instructions.indexOf(anchor);
			if (frames[at] == null) return -1;   // unreachable: nothing to prove it by
			java.util.BitSet candidates = typedAbove(delegate, frames, type, at);
			candidates.clear(0, base);
			candidates.andNot(excluded);
			if (candidates.cardinality() != 1) return -1;   // none, or two: MixinExtras would refuse the injection
			int slot = candidates.nextSetBit(0);
			// An explicit index is one slot at every anchor; MixinExtras' implicit pick may differ from anchor to anchor.
			if (!excluded.isEmpty() && decided >= 0 && slot != decided) return -1;
			decided = slot;
			boolean named = false;
			for (LocalVariableNode local : delegate.localVariables) {
				if (local.index == slot && local.desc.equals(type.getDescriptor()) && delegate.instructions.indexOf(local.start) <= at
						&& at < delegate.instructions.indexOf(local.end)) named = true;
			}
			if (!named || !loadedOrStoredSinceAFrame(delegate, slot, anchor)) return -1;
		}
		return decided;
	}

	/**
	 * Whether Mixin's walk down the method still holds {@code slot} at {@code anchor}: some access to it comes before the
	 * anchor, and no frame in between can drop it. Mixin sizes each frame by the type the class file gives it (its
	 * {@code ClassInfo.FrameData}): a {@code SAME} frame keeps the locals, an {@code APPEND} one adds to them, a
	 * {@code FULL} one lists them — but a {@code CHOP} is sized as removing at least the method's arguments' worth, so
	 * the {@code CHOP} a loop's exit leaves can drop every local past them (Player.doSweepAttack's {@code serverLevel}
	 * right after its entity loop), and MixinExtras then finds none; only an access after it is sure to bring the slot
	 * back. A frame stands wherever one must — a jump, switch or handler target — so a target whose frame was not read
	 * (MixinFit's read skips frames) is a frame of unknown type, which may drop it. An argument's slot is never lost: no
	 * frame is sized below them. C2ME's watchdog report takes the dump's {@code StringBuilder} that way inside the thread
	 * loop, whose head is an {@code APPEND} frame: Mixin keeps the builder there, natively and on the current body.
	 */
	private static boolean loadedOrStoredSinceAFrame(MethodNode method, int slot, AbstractInsnNode anchor) {
		if (slot < (Type.getArgumentsAndReturnSizes(method.desc) >> 2) - ((method.access & Opcodes.ACC_STATIC) != 0 ? 1 : 0)) return true;
		Set<org.objectweb.asm.tree.LabelNode> targets = new java.util.HashSet<>();
		for (AbstractInsnNode insn : method.instructions) {
			if (insn instanceof org.objectweb.asm.tree.JumpInsnNode jump) targets.add(jump.label);
			if (insn instanceof org.objectweb.asm.tree.TableSwitchInsnNode table) { targets.add(table.dflt); targets.addAll(table.labels); }
			if (insn instanceof org.objectweb.asm.tree.LookupSwitchInsnNode lookup) { targets.add(lookup.dflt); targets.addAll(lookup.labels); }
		}
		if (method.tryCatchBlocks != null) for (var block : method.tryCatchBlocks) targets.add(block.handler);
		for (AbstractInsnNode insn = anchor.getPrevious(); insn != null; insn = insn.getPrevious()) {
			if (insn instanceof VarInsnNode access && access.var == slot) return true;
			if (insn instanceof org.objectweb.asm.tree.FrameNode frame) {
				if (!keeps(frame, slot)) return false;
			} else if (insn instanceof org.objectweb.asm.tree.LabelNode label && targets.contains(label)) {
				// Its frame follows it, and was judged on the way here; a target without one is a frame of unknown type.
				AbstractInsnNode next = label.getNext();
				while (next instanceof org.objectweb.asm.tree.LabelNode || next instanceof org.objectweb.asm.tree.LineNumberNode) next = next.getNext();
				if (!(next instanceof org.objectweb.asm.tree.FrameNode)) return false;
			}
		}
		return false;
	}

	/** Whether a frame of this type, as Mixin sizes it, keeps a reference local in {@code slot} that was held before it. */
	private static boolean keeps(org.objectweb.asm.tree.FrameNode frame, int slot) {
		switch (frame.type) {
			case Opcodes.F_SAME, Opcodes.F_SAME1, Opcodes.F_APPEND:
				return true;
			case Opcodes.F_FULL, Opcodes.F_NEW: {
				int at = 0;
				for (Object type : frame.local == null ? List.<Object>of() : frame.local) {
					if (at == slot) return type instanceof String;
					at += type == Opcodes.LONG || type == Opcodes.DOUBLE ? 2 : 1;
				}
				return false;
			}
			default:
				return false;
		}
	}

	/**
	 * Every slot that can be of {@code type} to MixinExtras at instruction {@code at}. It types each slot by Mixin's
	 * {@code Locals.getLocalsAt}, which reads the method top to bottom, not along its branches: a slot keeps the table
	 * entry it was last stored or loaded under, and a frame that drops it can keep it as a zombie a later access revives. So
	 * a {@code List x = new ArrayList()} is a {@code List}, not the {@code ArrayList} the data flow sees, and one declared
	 * in a block, a loop, a catch or a switch case above the anchor still is after the join the data flow calls dead.
	 * Counted, then: every slot the table declares that type in anywhere above {@code at}, and every slot the data flow
	 * gives exactly that type anywhere above it (a temp the table never names, which Mixin types by its own analysis).
	 */
	private static java.util.BitSet typedAbove(MethodNode method, org.objectweb.asm.tree.analysis.Frame<org.objectweb.asm.tree.analysis.BasicValue>[] frames,
			Type type, int at) {
		java.util.BitSet typed = new java.util.BitSet();
		for (LocalVariableNode local : method.localVariables) {
			if (local.desc.equals(type.getDescriptor()) && method.instructions.indexOf(local.start) <= at) typed.set(local.index);
		}
		for (int i = 0; i <= at; i++) {
			if (frames[i] == null) continue;
			for (int s = 0; s < frames[i].getLocals(); s++) {
				org.objectweb.asm.tree.analysis.BasicValue held = frames[i].getLocal(s);
				if (held != null && (type.equals(held.getType()) || held.equals(TypedValues.PERHAPS))) typed.set(s);
			}
		}
		return typed;
	}

	/**
	 * ASM's {@code BasicInterpreter}, keeping each reference's declared type: a slot is a candidate for a by-type
	 * {@code @Local} when it holds that type — or, after two paths meet with different references and one of them was
	 * that type, perhaps holds it, which counts too.
	 */
	private static final class TypedValues extends org.objectweb.asm.tree.analysis.BasicInterpreter {
		/** Its own type, so no real value compares equal to it and a frame merge cannot drop it. */
		static final org.objectweb.asm.tree.analysis.BasicValue PERHAPS =
				new org.objectweb.asm.tree.analysis.BasicValue(Type.getObjectType("net/forbric/kernel/mixin/PerhapsTheWantedType"));
		private final Type wanted;

		TypedValues(Type wanted) {
			super(Opcodes.ASM9);
			this.wanted = wanted;
		}

		@Override
		public org.objectweb.asm.tree.analysis.BasicValue newValue(Type type) {
			if (type != null && (type.getSort() == Type.OBJECT || type.getSort() == Type.ARRAY)) {
				return new org.objectweb.asm.tree.analysis.BasicValue(type);
			}
			return super.newValue(type);
		}

		@Override
		public org.objectweb.asm.tree.analysis.BasicValue binaryOperation(AbstractInsnNode insn, org.objectweb.asm.tree.analysis.BasicValue array,
				org.objectweb.asm.tree.analysis.BasicValue index) throws org.objectweb.asm.tree.analysis.AnalyzerException {
			if (insn.getOpcode() == Opcodes.AALOAD && array.getType() != null && array.getType().getSort() == Type.ARRAY) {
				return newValue(Type.getType(array.getType().getDescriptor().substring(1)));   // an element of a T[] is a T
			}
			return super.binaryOperation(insn, array, index);
		}

		@Override
		public org.objectweb.asm.tree.analysis.BasicValue merge(org.objectweb.asm.tree.analysis.BasicValue a,
				org.objectweb.asm.tree.analysis.BasicValue b) {
			if (a.equals(b)) return a;
			if (a.isReference() && b.isReference()) {
				return a.equals(PERHAPS) || b.equals(PERHAPS) || wanted.equals(a.getType()) || wanted.equals(b.getType())
						? PERHAPS : org.objectweb.asm.tree.analysis.BasicValue.REFERENCE_VALUE;
			}
			return org.objectweb.asm.tree.analysis.BasicValue.UNINITIALIZED_VALUE;
		}
	}

	private static boolean hasLocal(MethodNode method, String name, Type type) {
		if (method.localVariables == null) return false;
		for (LocalVariableNode local : method.localVariables) if (local.name.equals(name) && local.desc.equals(type.getDescriptor())) return true;
		return false;
	}

	private static AnnotationNode local(MethodNode handler, int parameter) {
		return sugar(handler, parameter, LOCAL);
	}

	/** The annotation {@code desc} on {@code handler}'s {@code parameter}, visible or not; null when absent. */
	static AnnotationNode sugar(MethodNode handler, int parameter, String desc) {
		for (List<AnnotationNode>[] all : List.of(nonNull(handler.visibleParameterAnnotations), nonNull(handler.invisibleParameterAnnotations))) {
			if (parameter < all.length && all[parameter] != null) for (AnnotationNode a : all[parameter]) if (desc.equals(a.desc)) return a;
		}
		return null;
	}

	/**
	 * Whether a handler's trailing part — what MixinExtras fills from the target, not the call — begins at
	 * {@code parameter}: a MixinExtras sugar parameter ({@code @Local}, {@code @Share}, …).
	 *
	 * <p>Any annotation used to count. A {@code @Coerce} receiver is part of the call's shape, and Kotlin (and some Java
	 * mods) put an invisible {@code @NotNull} on every handler parameter; with the call's part ending at parameter 0,
	 * the injector's own contract read as longer than the handler, and both this rebind and R1 left such an injector on
	 * the stub, where its anchors miss. {@code -Dforbric.mixinStubRebind.sugarBoundary=off} counts any annotation again.
	 */
	static boolean trailingSugar(MethodNode handler, int parameter) {
		if ("off".equalsIgnoreCase(System.getProperty(SUGAR_BOUNDARY_PROPERTY, "on"))) return annotated(handler, parameter);
		return MixinFit.sugar(handler, parameter);
	}

	static boolean annotated(MethodNode handler, int parameter) {
		for (List<AnnotationNode>[] all : List.of(nonNull(handler.visibleParameterAnnotations), nonNull(handler.invisibleParameterAnnotations))) {
			if (parameter < all.length && all[parameter] != null && !all[parameter].isEmpty()) return true;
		}
		return false;
	}

	@SuppressWarnings("unchecked")
	private static List<AnnotationNode>[] nonNull(List<AnnotationNode>[] annotations) {
		return annotations == null ? new List[0] : annotations;
	}

	@SuppressWarnings("unchecked")
	private static List<AnnotationNode>[] shifted(List<AnnotationNode>[] original, int from, int shift, int size) {
		if (original == null) return null;
		List<AnnotationNode>[] moved = new List[size];
		for (int i = from; i < original.length; i++) if (original[i] != null && i + shift < size) moved[i + shift] = new ArrayList<>(original[i]);
		return moved;
	}

	private static List<AnnotationNode> without(List<AnnotationNode> annotations, String desc) {
		if (annotations == null) return null;
		List<AnnotationNode> kept = new ArrayList<>();
		for (AnnotationNode a : annotations) if (!desc.equals(a.desc)) kept.add(a);
		return kept;
	}
}
