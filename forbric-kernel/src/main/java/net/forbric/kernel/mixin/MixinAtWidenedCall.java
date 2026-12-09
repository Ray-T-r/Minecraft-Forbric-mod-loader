/*
 * Copyright 2026 The Forbric Project
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

package net.forbric.kernel.mixin;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Deque;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.function.Function;

import org.objectweb.asm.Opcodes;
import org.objectweb.asm.Type;
import org.objectweb.asm.tree.AbstractInsnNode;
import org.objectweb.asm.tree.AnnotationNode;
import org.objectweb.asm.tree.ClassNode;
import org.objectweb.asm.tree.FrameNode;
import org.objectweb.asm.tree.IincInsnNode;
import org.objectweb.asm.tree.InsnNode;
import org.objectweb.asm.tree.MethodInsnNode;
import org.objectweb.asm.tree.MethodNode;
import org.objectweb.asm.tree.LocalVariableNode;
import org.objectweb.asm.tree.TypeInsnNode;
import org.objectweb.asm.tree.VarInsnNode;

import net.forbric.kernel.util.Caught;
import net.forbric.kernel.util.ForbricLog;

/**
 * Re-points an {@code @At} whose call the surviving carrier gave extra parameters.
 *
 * <p>A carrier routinely extends a vanilla method rather than replacing it, and its base may keep vanilla's
 * beside it or drop it. {@code CustomPacketPayload.codec} is vanilla's {@code (FallbackProvider, List)}; NeoForge's takes
 * {@code (FallbackProvider, List, ConnectionProtocol, PacketFlow)}, and that is the one every call site in this
 * base uses — vanilla's is still DECLARED, so nothing looks wrong, and nothing calls it. A mixin compiled against
 * vanilla names the short descriptor, its injection point matches nothing, and Mixin reports only that an anchor
 * did not resolve.
 *
 * <p>What that costs is not a missing feature. Polymer patches the payload codec exactly there — it is how every
 * Polymer payload becomes encodable — and with the point unmatched its {@code polymer:hello} went out with
 * vanilla's unknown-id fallback codec. The client was disconnected at world join on
 * {@code HelloS2CPayload cannot be cast to DiscardedPayload}: a Netty stack naming the mod and the game, and
 * nothing about a method signature that grew two parameters.
 *
 * <h2>Which handler contracts survive appended arguments</h2>
 *
 * <p>Moving a point is only safe when the handler's signature does not describe the CALL. {@code @Inject} takes
 * the enclosing method's parameters and {@code @ModifyExpressionValue} takes the value the call returned, so
 * neither cares how many arguments the call has. {@code @WrapOperation}, {@code @Redirect} and the
 * {@code @ModifyArg} family mirror the call's own arguments, and pointing one of those at a longer call makes
 * Mixin reject the handler outright — which is exactly what happened to fabric-networking's own
 * {@code @WrapOperation} on this same method the first time this rule was written without the restriction.
 *
 * <p>A single-argument {@code @ModifyArg} is also safe when it declares an explicit original argument index
 * and both its parameter and return type equal that argument. Appending parameters cannot change that index.
 * A handler receiving the entire argument list or relying on an inferred index remains untouched. Its other
 * parameters may be named, unique {@code @Local}s of the method, or MixinExtras {@code @Share} references: a value the
 * method's handlers share, which is neither an argument of the call nor a local of the method, so it says nothing about
 * the call either (ModernFix's language-map {@code @ModifyArg} on the client language constructor NeoForge widened).
 *
 * <p>The move itself is a prefix, and only a prefix: same owner, same name, same return type, and the parameters
 * the mixin named must be the FIRST ones of the call it lands on. It fires only when the named call is nowhere in
 * the bodies the injector selects and exactly ONE widened call is; two and it declines, because picking between
 * overloads is how an injection lands silently in the wrong place.
 *
 * <p>Two widened calls can still be one: when the carrier appended its parameters to two overloads of the owner, the
 * longer overload's widened form starts with the shorter one's parameters too. NeoForge's block outline state keeps
 * vanilla's {@code (BlockPos, boolean, boolean, VoxelShape)} and its seven-argument form beside each with a
 * {@code List} of custom renderers appended, and the extractor builds only the two widened forms: by prefix alone both
 * are the four-argument one widened. The owner's declarations settle it, where the owner can be read — a widened form
 * that is also the widening of a longer overload the owner declares (itself the named one widened) is that overload's,
 * and of several widened forms only the others remain. One widened form is never discarded this way: it is moved to as
 * before.
 *
 * <p>The same holds for a construction. NeoForge builds {@code BlockParticleOption} with the block position appended
 * in {@code Entity.spawnSprintParticle} and {@code LivingEntity.checkFallDamage}; fabric-particles'
 * {@code @ModifyExpressionValue} names vanilla's {@code NEW (ParticleType, BlockState)} there, so it attached nowhere
 * and a mob's landing dust and sprint dust never learned the ground block. An {@code @At(NEW)} whose target is a
 * constructor descriptor moves the same way — only for the argument-blind injectors, pairing each {@code NEW} with
 * its own {@code <init>} ({@code -Dforbric.mixinAtWidenNew=off} for this part alone).
 *
 * <h2>A wrap of a widened construction</h2>
 *
 * <p>A {@code @WrapOperation} of NEW mirrors the construction's arguments, so its point moves only with a wrapper, built
 * as {@link MixinWrapOperationShim} builds one for a call it binds (that shim wraps the {@code INVOKE} points; this one
 * the constructions, whose point it already moves): the handler keeps its name and annotation on a method that takes
 * the widened construction's arguments, and the original, set aside, is handed the arguments it was written for and an
 * {@code Operation} that appends the call site's own appended values. So the construction the handler asks for carries
 * whatever the carrier appended — NeoForge's custom outline renderers reach the state a highlight library wraps — and a
 * handler that builds its own instance instead does what it does natively, without them. Only for a handler of the
 * named construction's shape (its arguments, unannotated, then the {@code Operation}; returning the constructed type;
 * static exactly when the selected methods are), one point, no slice and no ordinal.
 * {@code -Dforbric.mixinAtWidenWrap=off} leaves these as compiled.
 *
 * <h2>One decision, two readers</h2>
 *
 * <p>{@link MixinFit} judges a mixin at config-read time, before this rewrite runs, and counted an {@code @At(INVOKE)}
 * as resolved whenever a widened call existed — for ANY injector. The rewrite moved only the argument-blind kinds and a
 * fixed-index {@code @ModifyArg}, never a handler in a {@code @Group}. So creativecore's {@code require=1}
 * {@code @Redirect} of {@code RegistryFriendlyByteBuf.decorator(RegistryAccess)}, which NeoForge's configuration
 * listener calls with a {@code ConnectionType} appended, read FIT: no "applies only partially" line, no preflight row,
 * and nothing warned before its miss took the class down. {@link #wouldMove} is the rewrite's own decision, and both
 * the rewrite and the verdict ask it — now including the static-call redirects the next section moves.
 *
 * <h2>A redirect of a widened static call</h2>
 *
 * <p>A {@code @Redirect} mirrors the call and REPLACES it, which is why the rule above leaves it alone: on the game
 * base the call it would replace is the carrier's extended one, and what the carrier does with its appended arguments
 * is then gone at that call. For an instance call that also skips every override of the carrier's method
 * (fabric-renderer-api's {@code hasMaterialFlag} redirects would have overridden every NeoForge model's context-aware
 * flag), so an instance call never moves. A static call has no override to skip, but its appended arguments can still be
 * the carrier's mechanism — NeoForge's four-argument {@code CustomPacketPayload.codec} is where its payload registry
 * joins the codec, and a Fabric redirect there would take NeoForge's payloads off the wire — so a static call moves only
 * along a reviewed row of {@link #REDIRECTABLE}, each with why replacing the carrier's call is the replacement vanilla's
 * was.
 *
 * <p>The handler is renamed aside and a method of its name and annotation takes the widened call's arguments and hands
 * the original the ones it was written for, in place, followed by whatever of the target's own arguments it captured.
 * creativecore's {@code ServerConfigurationPacketListenerImplMixin} and its client twin redirect
 * {@code RegistryFriendlyByteBuf.decorator(RegistryAccess)} to build their own {@code CreativeByteBuf} for the play
 * phase; NeoForge appends the {@code ConnectionType} it records on the buffer, and with the point unmatched the required
 * redirect stopped a strict launch that native Fabric runs. Only {@code @At(INVOKE)}, only when every widened call in
 * the selected bodies is an {@code invokestatic} of one widened descriptor, and only for a handler that takes the named
 * call's arguments first and returns its type. {@code -Dforbric.mixinAtWidenRedirect=off} leaves these where they are.
 *
 * <p>{@code -Dforbric.mixinAtWiden=off} leaves every injection point as compiled.
 */
public final class MixinAtWidenedCall {
	public static final String PROPERTY = "forbric.mixinAtWiden";
	private static final String AT_DESC = "Lorg/spongepowered/asm/mixin/injection/At;";
	private static final Set<String> CALL_SITES = Set.of("INVOKE", "INVOKE_ASSIGN");

	/**
	 * The injectors whose handler signature is independent of the call's arguments.
	 *
	 * <p>A deliberate allow-list rather than a deny-list: a new MixinExtras injector that mirrors the call would
	 * otherwise be moved the day it appears, and the failure mode is a mixin that stops applying at all.
	 */
	private static final Set<String> ARGUMENT_BLIND = Set.of(
			"Lorg/spongepowered/asm/mixin/injection/Inject;",
			"Lcom/llamalad7/mixinextras/injector/ModifyExpressionValue;");

	/**
	 * A handler in a callback group is left alone, whatever its injector.
	 *
	 * <p>{@code @Group(min=1, max=1)} is how a mod writes "exactly one of these alternatives should match here" —
	 * the alternatives are the shapes different game versions have, and the ones that do not match are SUPPOSED
	 * not to match. Widening one of them makes two match and the group's own check fails the whole mixin class.
	 * Iris is the case that paid for it: its {@code MixinLevelRenderer} has a {@code max=1} group on
	 * {@code addMainPass}, and moving one member's point took shaders down with an
	 * {@code InvalidInjectionException} that named the group and not the move.
	 */
	private static final String GROUP_DESC = "Lorg/spongepowered/asm/mixin/injection/Group;";
	private static final String MODIFY_ARG = "Lorg/spongepowered/asm/mixin/injection/ModifyArg;";
	private static final String REDIRECT = "Lorg/spongepowered/asm/mixin/injection/Redirect;";
	private static final String WRAP_OPERATION = MixinWrapOperationShim.WRAP_OPERATION;
	private static final Type OPERATION = Type.getObjectType(MixinWrapOperationShim.OPERATION);
	private static final String SHARE = "Lcom/llamalad7/mixinextras/sugar/Share;";
	/** The reference types a {@code @Share} parameter is declared as ({@code LocalRef}, {@code LocalIntRef}, …). */
	private static final String SHARED_REFERENCE = "com/llamalad7/mixinextras/sugar/ref/Local";
	/**
	 * The suffix a redirect handler moves to, under the wrapper that takes the widened call's arguments, before the mixin's
	 * mark ({@link MixinHandlerShim#asideName}).
	 */
	static final String REDIRECT_SUFFIX = "$forbricwidened";

	private MixinAtWidenedCall() {
	}

	public static boolean enabled() {
		return !"off".equalsIgnoreCase(System.getProperty(PROPERTY, "on"));
	}

	/** {@code -Dforbric.mixinAtWidenNew=off} leaves {@code @At(NEW)} points as compiled; INVOKE widening goes on. */
	public static final String NEW_PROPERTY = "forbric.mixinAtWidenNew";

	static boolean newEnabled() {
		return enabled() && !"off".equalsIgnoreCase(System.getProperty(NEW_PROPERTY, "on"));
	}

	/** {@code -Dforbric.mixinAtWidenWrap=off} leaves a {@code @WrapOperation} of a widened construction as compiled. */
	public static final String WRAP_PROPERTY = "forbric.mixinAtWidenWrap";

	static boolean wrapEnabled() {
		return newEnabled() && !"off".equalsIgnoreCase(System.getProperty(WRAP_PROPERTY, "on"));
	}

	/** {@code -Dforbric.mixinAtWidenRedirect=off} leaves a redirect of a widened static call as compiled. */
	public static final String REDIRECT_PROPERTY = "forbric.mixinAtWidenRedirect";

	/**
	 * {@code -Dforbric.mixinAtWidenRedirect.shortForm=off} leaves a redirect of a widened static call whose short form is a
	 * constant-appending carrier stub (outside {@link #REDIRECTABLE}) as compiled.
	 */
	public static final String SHORT_FORM_REDIRECT_PROPERTY = "forbric.mixinAtWidenRedirect.shortForm";

	/**
	 * A widened static call a {@code @Redirect} of its vanilla form may follow.
	 *
	 * @param member  the widened call, as an {@code @At} target
	 * @param because why the mod's replacement of vanilla's call is a sound replacement of the carrier's
	 */
	public record Redirectable(String member, String because) {
	}

	/** Reviewed: replacing the carrier's call here costs exactly what replacing vanilla's does natively. */
	public static final List<Redirectable> REDIRECTABLE = List.of(
			new Redirectable("Lnet/minecraft/network/RegistryFriendlyByteBuf;decorator(Lnet/minecraft/core/RegistryAccess;"
					+ "Lnet/neoforged/neoforge/network/connection/ConnectionType;)Ljava/util/function/Function;",
					"the appended ConnectionType only becomes the type recorded on each buffer the function builds; the "
							+ "vanilla-form decorator the base keeps builds the same buffer typed OTHER, which is "
							+ "what a buffer a mod builds through vanilla's constructor carries, what every vanilla client's "
							+ "connection carries, and what the play buffers creativecore's own PlayerListMixin wrap builds "
							+ "already carry on this base. The cost: NeoForge's connection-aware codecs read that type off "
							+ "the buffer (IngredientCodecs, ByteBufCodecs' HolderSet codec, NeoForgeStreamCodecs"
							+ ".connectionAware), so on these play buffers they write and read vanilla's wire format — a "
							+ "custom ingredient goes as its item list. Two Forbric ends with creativecore agree, both "
							+ "sides typing OTHER as the inbound buffers already did; NetworkRegistry and NetworkFilters "
							+ "read the type off the connection, not the buffer, and are unchanged"));

	/** The reviewed row for a widened call, or null. */
	static Redirectable redirectable(String member) {
		for (Redirectable row : REDIRECTABLE) if (row.member().equals(member)) return row;
		return null;
	}

	static boolean redirectEnabled() {
		return enabled() && !"off".equalsIgnoreCase(System.getProperty(REDIRECT_PROPERTY, "on"));
	}

	static boolean shortFormRedirectEnabled() {
		return redirectEnabled() && !"off".equalsIgnoreCase(System.getProperty(SHORT_FORM_REDIRECT_PROPERTY, "on"));
	}

	/** Whether an injector of this kind ignores the arguments of the call or construction it anchors on. */
	static boolean argumentBlind(String injectorDesc) {
		return ARGUMENT_BLIND.contains(injectorDesc);
	}

	/**
	 * The one construction inside {@code body} that is the {@code @At(NEW)} target {@code (args)Ltype;} with the
	 * carrier's extra constructor parameters, as a NEW target; {@code null} when the named constructor is built there,
	 * nothing widened is, or more than one widened form is. Each {@code NEW} is paired with its own {@code <init>}
	 * by nesting depth (as Mixin's BeforeNew does), so {@code new Outer(new T(a, b, c))} is judged by T's.
	 */
	public static String widenedNewIn(MethodNode body, String target) {
		return widenedNewIn(body, target, null);
	}

	/**
	 * As {@link #widenedNewIn(MethodNode, String)}, with several widened forms told apart by the constructors the type
	 * declares, read through {@code owners} ({@link #ownForms}); {@code owners} null or not knowing the type leaves them
	 * ambiguous.
	 */
	public static String widenedNewIn(MethodNode body, String target, Function<String, ClassNode> owners) {
		if (!newEnabled() || body == null || body.instructions == null || target == null || !target.startsWith("(")) return null;
		Type method;
		try {
			method = Type.getMethodType(target);
		} catch (RuntimeException malformed) {
			Caught.expected(malformed);
			return null;
		}
		if (method.getReturnType().getSort() != Type.OBJECT) return null;
		String type = method.getReturnType().getInternalName();
		String named = Type.getMethodDescriptor(Type.VOID_TYPE, method.getArgumentTypes());
		Set<String> widened = new LinkedHashSet<>();
		for (AbstractInsnNode insn : body.instructions) {
			if (!(insn instanceof TypeInsnNode created) || created.getOpcode() != Opcodes.NEW || !created.desc.equals(type)) continue;
			MethodInsnNode init = null;
			int depth = 0;
			for (AbstractInsnNode next = insn.getNext(); next != null; next = next.getNext()) {
				if (next.getOpcode() == Opcodes.NEW) depth++;
				if (next instanceof MethodInsnNode call && call.getOpcode() == Opcodes.INVOKESPECIAL && call.name.equals("<init>")) {
					if (depth == 0) { init = call; break; }
					depth--;
				}
			}
			if (init == null || !init.owner.equals(type)) return null;
			if (init.desc.equals(named)) return null;
			if (widens(named, init.desc)) widened.add(init.desc);
		}
		widened = ownForms(widened, named, owners, type, "<init>");
		if (widened.size() != 1) return null;
		String desc = widened.iterator().next();
		return Type.getMethodDescriptor(Type.getObjectType(type), Type.getArgumentTypes(desc));
	}

	/**
	 * Of several widened forms of {@code named}, the ones that are not the widening of a longer overload {@code owner}
	 * declares: a form that starts with the parameters of a declared {@code name} which itself starts with
	 * {@code named}'s is that overload's, appended to as the named one was. One form, or no owner to read, is returned
	 * as it is: this only tells apart forms the prefix rule cannot, it never discards the only candidate.
	 */
	static Set<String> ownForms(Set<String> widened, String named, Function<String, ClassNode> owners, String owner, String name) {
		if (widened.size() < 2 || owners == null) return widened;
		Set<String> declared = declaredForms(owners, owner, name);
		Set<String> own = new LinkedHashSet<>();
		for (String form : widened) {
			boolean longer = false;
			for (String overload : declared) {
				if (!overload.equals(form) && widens(named, overload) && widens(overload, form)) {
					longer = true;
					break;
				}
			}
			if (!longer) own.add(form);
		}
		return own;
	}

	/**
	 * The descriptors of {@code name} that {@code owner} declares — a method's also where a supertype declares it, a
	 * constructor only where the class itself does — as {@code owners} reads them. The JDK's own types are not read: the
	 * carrier widens no method of theirs.
	 */
	private static Set<String> declaredForms(Function<String, ClassNode> owners, String owner, String name) {
		Set<String> forms = new LinkedHashSet<>();
		Deque<String> pending = new ArrayDeque<>();
		pending.add(owner);
		Set<String> seen = new HashSet<>();
		while (!pending.isEmpty()) {
			String next = pending.poll();
			if (next.startsWith("java/") || !seen.add(next)) continue;
			ClassNode declaring = owners.apply(next);
			if (declaring == null) continue;
			if (declaring.methods != null) {
				for (MethodNode method : declaring.methods) if (method.name.equals(name)) forms.add(method.desc);
			}
			if ("<init>".equals(name)) break;
			if (declaring.superName != null) pending.add(declaring.superName);
			if (declaring.interfaces != null) pending.addAll(declaring.interfaces);
		}
		return forms;
	}

	/** One {@code @At} member target, split into the parts this rule reasons about. */
	record Member(String owner, String name, String descriptor) {
		String render() {
			return "L" + owner + ";" + name + descriptor;
		}
	}

	/**
	 * Parses the {@code Lowner;name(args)Ret} form Mixin compiles an {@code @At} target into.
	 *
	 * @return the parts, or {@code null} when this is not a method member (a field target has no {@code (})
	 */
	static Member parse(String target) {
		if (target == null) return null;
		int parenthesis = target.indexOf('(');
		if (parenthesis < 0) return null;

		String head = target.substring(0, parenthesis);
		String descriptor = target.substring(parenthesis);
		int separator = head.indexOf(';');
		String owner;
		String name;
		if (head.startsWith("L") && separator > 0) {
			owner = head.substring(1, separator);
			name = head.substring(separator + 1);
		} else {
			separator = head.lastIndexOf('.');
			if (separator < 0) return null;
			owner = head.substring(0, separator).replace('.', '/');
			name = head.substring(separator + 1);
		}
		return owner.isEmpty() || name.isEmpty() ? null : new Member(owner, name, descriptor);
	}

	/** Whether {@code call} is {@code named} with parameters appended. */
	static boolean widens(String named, String call) {
		if (named.equals(call)) return false;
		if (!Type.getReturnType(named).equals(Type.getReturnType(call))) return false;

		Type[] wanted = Type.getArgumentTypes(named);
		Type[] actual = Type.getArgumentTypes(call);
		if (actual.length <= wanted.length) return false;
		for (int i = 0; i < wanted.length; i++) {
			if (!wanted[i].equals(actual[i])) return false;
		}
		return true;
	}

	/**
	 * The one call inside {@code body} that is {@code target} with the carrier's extra parameters, or {@code null}.
	 *
	 * <p>Judged on the CALL SITES, not on what the owner declares, and that distinction is the rule. The game
	 * base, with VanillaMemberTwinInjector's twin, declares vanilla's two-argument {@code CustomPacketPayload.codec}
	 * beside NeoForge's four-argument one, and nothing calls the short one — a declaration-based check would answer "it is right there" about a
	 * method no instruction in this base reaches.
	 */
	public static String widenedIn(MethodNode body, String target) {
		return widenedIn(body, target, null);
	}

	/**
	 * As {@link #widenedIn(MethodNode, String)}, with several widened calls told apart by the overloads the owner
	 * declares, read through {@code owners} ({@link #ownForms}); {@code owners} null or not knowing the owner leaves them
	 * ambiguous.
	 */
	public static String widenedIn(MethodNode body, String target, Function<String, ClassNode> owners) {
		if (!enabled() || body == null || body.instructions == null) return null;
		Member member = parse(target);
		if (member == null) return null;

		Set<String> candidates = new LinkedHashSet<>();
		for (AbstractInsnNode insn : body.instructions) {
			if (!(insn instanceof MethodInsnNode call)) continue;
			if (!call.owner.equals(member.owner()) || !call.name.equals(member.name())) continue;
			// The named call is really here: the point resolves on its own and must not be moved.
			if (call.desc.equals(member.descriptor())) return null;
			if (widens(member.descriptor(), call.desc)) candidates.add(call.desc);
		}
		candidates = ownForms(candidates, member.descriptor(), owners, member.owner(), member.name());
		if (candidates.size() != 1) return null;
		return new Member(member.owner(), member.name(), candidates.iterator().next()).render();
	}

	/**
	 * Rewrites every eligible {@code @At(INVOKE…)} in {@code mixin} whose named call the carrier widened.
	 *
	 * @param targets resolves an internal class name to its base node WITH instructions
	 * @return how many injection points were moved
	 */
	public static int widen(ClassNode mixin, Function<String, ClassNode> targets) {
		if (!enabled() || mixin == null || mixin.methods == null || targets == null) return 0;

		List<MethodNode> declared = new ArrayList<>();
		for (String targetName : MixinOverloadPin.targetsOf(mixin)) {
			ClassNode target = targets.apply(targetName);
			if (target != null && target.methods != null) declared.addAll(target.methods);
		}
		if (declared.isEmpty()) return 0;

		int widened = 0;
		List<MethodNode> wrappers = new ArrayList<>();
		for (MethodNode method : new ArrayList<>(mixin.methods)) {
			for (AnnotationNode injector : annotationsOf(method)) {
				List<MethodNode> bodies = movable(method, injector, declared);
				if (bodies == null) continue;
				List<String[]> moves = new ArrayList<>();
				widened += widenOne(mixin.name, method, injector, injector, bodies, targets, moves);
				// A redirect's handler mirrors the call, so the call it now names needs a handler of that shape.
				if (REDIRECT.equals(injector.desc) && moves.size() == 1) wrappers.add(redirectWrapper(mixin, method, injector,
						moves.getFirst()[0], moves.getFirst()[1]));
				// …and so does a wrap's: the construction it now names needs the wrapper that appends the carrier's arguments.
				if (WRAP_OPERATION.equals(injector.desc) && moves.size() == 1) wrappers.add(MixinWrapOperationShim.wrapWidenedConstruction(
						mixin, method, injector, moves.getFirst()[0], moves.getFirst()[1]));
			}
		}
		mixin.methods.addAll(wrappers);
		return widened;
	}

	/**
	 * The handler renamed aside, and in its place a method of its name, access and injector annotation shaped for the
	 * widened static call: it takes the call's arguments, then the target arguments (or sugar) the handler captured, and
	 * hands the original the named call's arguments and those captures.
	 *
	 * <p>For a reviewed {@link #REDIRECTABLE} row, the carrier's appended arguments are dropped and the original handler
	 * runs unchanged. Otherwise (a short-form constant-appending stub whose short form the handler calls directly), the
	 * aside handler is extended with the appended parameters at its end — body locals shifted and frames updated — and
	 * every direct {@code invokestatic} of the short form inside it forwards those appended parameters into the widened
	 * call.
	 */
	static MethodNode redirectWrapper(ClassNode mixin, MethodNode handler, AnnotationNode injector, String named,
			String moved) {
		Member ownMember = parse(named);
		Member wideMember = parse(moved);
		boolean forwardAppended = redirectable(moved) == null;
		Type[] own = Type.getArgumentTypes(ownMember.descriptor());
		Type[] wide = Type.getArgumentTypes(wideMember.descriptor());
		Type[] params = Type.getArgumentTypes(handler.desc);
		Type[] outerParams = new Type[wide.length + params.length - own.length];
		System.arraycopy(wide, 0, outerParams, 0, wide.length);
		System.arraycopy(params, own.length, outerParams, wide.length, params.length - own.length);
		Type returned = Type.getReturnType(handler.desc);
		boolean isStatic = (handler.access & Opcodes.ACC_STATIC) != 0;
		MethodNode outer = new MethodNode(Opcodes.ASM9, handler.access, handler.name,
				Type.getMethodDescriptor(returned, outerParams), null,
				handler.exceptions == null ? null : handler.exceptions.toArray(new String[0]));
		boolean visible = handler.visibleAnnotations != null && handler.visibleAnnotations.remove(injector);
		if (!visible && handler.invisibleAnnotations != null) handler.invisibleAnnotations.remove(injector);
		if (visible) outer.visibleAnnotations = new ArrayList<>(List.of(injector));
		else outer.invisibleAnnotations = new ArrayList<>(List.of(injector));
		outer.visibleParameterAnnotations = shiftedParamAnnotations(handler.visibleParameterAnnotations, own.length,
				wide.length - own.length, outerParams.length);
		outer.invisibleParameterAnnotations = shiftedParamAnnotations(handler.invisibleParameterAnnotations, own.length,
				wide.length - own.length, outerParams.length);
		handler.visibleParameterAnnotations = null;
		handler.invisibleParameterAnnotations = null;
		handler.visibleAnnotableParameterCount = 0;
		handler.invisibleAnnotableParameterCount = 0;

		if (forwardAppended) {
			rewriteShortFormCalls(mixin.name, handler, ownMember, wideMember);
		}

		int[] slots = new int[outerParams.length + 1];
		int slot = isStatic ? 0 : 1;
		for (int i = 0; i < outerParams.length; i++) {
			slots[i] = slot;
			slot += outerParams[i].getSize();
		}
		int stack = 0;
		if (!isStatic) {
			outer.instructions.add(new VarInsnNode(Opcodes.ALOAD, 0));
			stack++;
		}
		for (int i = 0; i < outerParams.length; i++) {
			if (i >= own.length && i < wide.length) continue;    // the carrier's appended arguments
			outer.instructions.add(new VarInsnNode(outerParams[i].getOpcode(Opcodes.ILOAD), slots[i]));
			stack += outerParams[i].getSize();
		}
		if (forwardAppended) {
			for (int i = own.length; i < wide.length; i++) {
				outer.instructions.add(new VarInsnNode(outerParams[i].getOpcode(Opcodes.ILOAD), slots[i]));
				stack += outerParams[i].getSize();
			}
		}
		String aside = MixinHandlerShim.asideName(mixin.name, handler.name, REDIRECT_SUFFIX);
		outer.instructions.add(MixinHandlerShim.callOwn(mixin, isStatic, aside, handler.desc));
		outer.instructions.add(new InsnNode(returned.getOpcode(Opcodes.IRETURN)));
		outer.maxLocals = slot;
		outer.maxStack = Math.max(stack, returned.getSize());
		handler.name = aside;
		return outer;
	}

	@SuppressWarnings("unchecked")
	private static List<AnnotationNode>[] shiftedParamAnnotations(List<AnnotationNode>[] original, int ownCount, int shift, int size) {
		if (original == null) return null;
		List<AnnotationNode>[] moved = new List[size];
		for (int i = 0; i < original.length; i++) {
			if (original[i] == null) continue;
			int dest = i < ownCount ? i : i + shift;
			if (dest < size) moved[dest] = new ArrayList<>(original[i]);
		}
		return moved;
	}

	/**
	 * Extends {@code handler} with {@code wide}'s appended arguments at its end, shifts body local slots past its original
	 * parameters, updates frames and local variable table entries, and rewrites every direct {@code invokestatic} to
	 * {@code own} to push those appended arguments and call {@code wide}.
	 */
	private static void rewriteShortFormCalls(String mixinName, MethodNode handler, Member own, Member wide) {
		boolean isStatic = (handler.access & Opcodes.ACC_STATIC) != 0;
		Type[] ownArgs = Type.getArgumentTypes(own.descriptor());
		Type[] wideArgs = Type.getArgumentTypes(wide.descriptor());
		Type[] params = Type.getArgumentTypes(handler.desc);
		Type[] appended = Arrays.copyOfRange(wideArgs, ownArgs.length, wideArgs.length);

		int oldEnd = isStatic ? 0 : 1;
		for (Type t : params) oldEnd += t.getSize();
		int[] appendedSlots = new int[appended.length];
		int delta = 0;
		for (int i = 0; i < appended.length; i++) {
			appendedSlots[i] = oldEnd + delta;
			delta += appended[i].getSize();
		}

		List<Object> appendedFrames = new ArrayList<>(appended.length);
		for (Type t : appended) appendedFrames.add(frameType(t));

		List<Object> oldLocals = new ArrayList<>();
		if (!isStatic) oldLocals.add(mixinName);
		for (Type t : params) oldLocals.add(frameType(t));

		List<MethodInsnNode> shortCalls = new ArrayList<>();
		for (AbstractInsnNode insn : handler.instructions) {
			if (insn instanceof VarInsnNode v && v.var >= oldEnd) {
				v.var += delta;
			} else if (insn instanceof IincInsnNode inc && inc.var >= oldEnd) {
				inc.var += delta;
			} else if (insn instanceof FrameNode frame) {
				oldLocals = updateFrame(frame, oldLocals, oldEnd, appendedFrames);
			} else if (insn instanceof MethodInsnNode call && call.getOpcode() == Opcodes.INVOKESTATIC
					&& call.owner.equals(own.owner()) && call.name.equals(own.name()) && call.desc.equals(own.descriptor())) {
				shortCalls.add(call);
			}
		}

		for (MethodInsnNode call : shortCalls) {
			for (int i = 0; i < appended.length; i++) {
				handler.instructions.insertBefore(call, new VarInsnNode(appended[i].getOpcode(Opcodes.ILOAD), appendedSlots[i]));
			}
			call.desc = wide.descriptor();
		}

		if (handler.localVariables != null) {
			for (LocalVariableNode lv : handler.localVariables) {
				if (lv.index >= oldEnd) lv.index += delta;
			}
		}

		Type[] newParams = new Type[params.length + appended.length];
		System.arraycopy(params, 0, newParams, 0, params.length);
		System.arraycopy(appended, 0, newParams, params.length, appended.length);
		handler.desc = Type.getMethodDescriptor(Type.getReturnType(handler.desc), newParams);
		handler.signature = null;
		handler.parameters = null;
		handler.visibleLocalVariableAnnotations = null;
		handler.invisibleLocalVariableAnnotations = null;
		handler.maxLocals = Math.max(handler.maxLocals + delta, oldEnd + delta);
		handler.maxStack = handler.maxStack + delta;
	}

	private static List<Object> updateFrame(FrameNode frame, List<Object> oldLocals, int oldEnd, List<Object> appendedFrames) {
		switch (frame.type) {
			case Opcodes.F_SAME, Opcodes.F_SAME1 -> {
				return oldLocals;
			}
			case Opcodes.F_APPEND -> {
				boolean wasBelowParams = frameSlots(oldLocals) < oldEnd;
				List<Object> next = new ArrayList<>(oldLocals);
				if (frame.local != null) next.addAll(frame.local);
				if (wasBelowParams) {
					frame.type = Opcodes.F_FULL;
					frame.local = insertAppendedFrameTypes(next, oldEnd, appendedFrames);
					frame.stack = new ArrayList<>();
				}
				return next;
			}
			case Opcodes.F_CHOP -> {
				boolean wasBelowParams = frameSlots(oldLocals) < oldEnd;
				int count = frame.local == null ? 0 : frame.local.size();
				int remaining = Math.max(0, oldLocals.size() - count);
				List<Object> next = new ArrayList<>(oldLocals.subList(0, remaining));
				if (wasBelowParams || frameSlots(next) < oldEnd) {
					frame.type = Opcodes.F_FULL;
					frame.local = insertAppendedFrameTypes(next, oldEnd, appendedFrames);
					frame.stack = new ArrayList<>();
				}
				return next;
			}
			case Opcodes.F_FULL, Opcodes.F_NEW -> {
				List<Object> next = frame.local == null ? new ArrayList<>() : new ArrayList<>(frame.local);
				frame.local = insertAppendedFrameTypes(next, oldEnd, appendedFrames);
				return next;
			}
			default -> {
				return oldLocals;
			}
		}
	}

	private static List<Object> insertAppendedFrameTypes(List<Object> oldLocals, int oldEnd, List<Object> appendedFrames) {
		List<Object> out = new ArrayList<>(oldLocals.size() + appendedFrames.size());
		int slot = 0;
		int idx = 0;
		while (idx < oldLocals.size() && slot < oldEnd) {
			Object entry = oldLocals.get(idx++);
			out.add(entry);
			slot += entry == Opcodes.LONG || entry == Opcodes.DOUBLE ? 2 : 1;
		}
		while (slot < oldEnd) {
			out.add(Opcodes.TOP);
			slot++;
		}
		out.addAll(appendedFrames);
		while (idx < oldLocals.size()) out.add(oldLocals.get(idx++));
		return out;
	}

	private static int frameSlots(List<Object> locals) {
		int slots = 0;
		for (Object entry : locals) slots += entry == Opcodes.LONG || entry == Opcodes.DOUBLE ? 2 : 1;
		return slots;
	}

	private static Object frameType(Type type) {
		return switch (type.getSort()) {
			case Type.BOOLEAN, Type.BYTE, Type.CHAR, Type.SHORT, Type.INT -> Opcodes.INTEGER;
			case Type.FLOAT -> Opcodes.FLOAT;
			case Type.LONG -> Opcodes.LONG;
			case Type.DOUBLE -> Opcodes.DOUBLE;
			case Type.ARRAY -> type.getDescriptor();
			default -> type.getInternalName();
		};
	}

	/**
	 * Where {@link #widen} will point one {@code @At(atValue, target)} of {@code handler}'s {@code injector}, or null
	 * when it leaves that point as compiled. The rewrite's own decision, for {@link MixinFit}: the verdict and the move
	 * cannot disagree. {@code declared} is the target class's methods WITH instructions.
	 */
	public static String wouldMove(MethodNode handler, AnnotationNode injector, List<MethodNode> declared, String atValue,
			String target) {
		return wouldMove(handler, injector, declared, atValue, target, null);
	}

	/**
	 * As above, with {@code owners} reading a called or constructed type's declarations, as {@link #widen}'s
	 * {@code targets} does, to tell apart widened forms of two overloads ({@link #ownForms}).
	 */
	public static String wouldMove(MethodNode handler, AnnotationNode injector, List<MethodNode> declared, String atValue,
			String target, Function<String, ClassNode> owners) {
		if (!enabled() || handler == null || injector == null || declared == null || atValue == null || target == null) return null;
		List<MethodNode> bodies = movable(handler, injector, declared);
		return bodies == null ? null : decide(handler, injector, bodies, atValue, target, owners);
	}

	/**
	 * Where {@link #widen} would point one {@code @At(atValue, target)} of {@code handler}'s {@code injector} if it were
	 * bound to {@code body}, or null when it leaves that point as compiled. Shared by {@link MixinStubRebind} (and
	 * {@link MixinFit} when a stub rebind lands on {@code body}) so stub rebind and call widening make one decision.
	 */
	static String decideOnBody(MethodNode handler, AnnotationNode injector, MethodNode body, String atValue,
			String target, Function<String, ClassNode> owners) {
		if (!enabled() || handler == null || injector == null || body == null || atValue == null || target == null) return null;
		return eligible(handler, injector) ? decide(handler, injector, List.of(body), atValue, target, owners) : null;
	}

	/**
	 * The bodies an injector's points may move within, or null when none of its points moves: a handler in a
	 * {@code @Group} (the group is the mod's own statement that some of these points are meant to miss), an injector
	 * whose handler describes the call, or a selector naming nothing.
	 */
	private static List<MethodNode> movable(MethodNode handler, AnnotationNode injector, List<MethodNode> declared) {
		if (!eligible(handler, injector)) return null;
		List<MethodNode> bodies = selected(injector, declared);
		return bodies.isEmpty() ? null : bodies;
	}

	private static boolean eligible(MethodNode handler, AnnotationNode injector) {
		if (!annotationsOf(handler).contains(injector) || inGroup(handler)) return false;
		return ARGUMENT_BLIND.contains(injector.desc) || MODIFY_ARG.equals(injector.desc)
				|| (REDIRECT.equals(injector.desc) && redirectEnabled())
				|| (WRAP_OPERATION.equals(injector.desc) && wrapEnabled());
	}

	/** Whether {@code handler} is one alternative of a callback {@code @Group}, which no point of it moves out of. */
	static boolean inGroup(MethodNode handler) {
		for (AnnotationNode annotation : annotationsOf(handler)) {
			if (GROUP_DESC.equals(annotation.desc)) return true;
		}
		return false;
	}

	/**
	 * Both lists together: {@code @Group} and {@code @Inject} are on the same handler but a compiler may put them in
	 * different retention buckets, and checking one list at a time would miss the group half the time.
	 */
	private static List<AnnotationNode> annotationsOf(MethodNode handler) {
		List<AnnotationNode> annotations = new ArrayList<>();
		if (handler.visibleAnnotations != null) annotations.addAll(handler.visibleAnnotations);
		if (handler.invisibleAnnotations != null) annotations.addAll(handler.invisibleAnnotations);
		return annotations;
	}

	/** The moved target for one point of an injector that {@link #movable} allowed, or null. */
	private static String decide(MethodNode handler, AnnotationNode injector, List<MethodNode> bodies, String atValue,
			String target, Function<String, ClassNode> owners) {
		boolean blind = ARGUMENT_BLIND.contains(injector.desc);
		if (CALL_SITES.contains(atValue)) {
			// A wrap of a call the carrier widened or reordered is MixinWrapOperationShim's, which binds it with a wrapper.
			if (WRAP_OPERATION.equals(injector.desc)) return null;
			String moved = widenedAcross(bodies, target, owners);
			if (moved == null) return null;
			if (REDIRECT.equals(injector.desc)) {
				return "INVOKE".equals(atValue) && staticRedirect(handler, bodies, target, moved, owners) ? moved : null;
			}
			return blind || singleArgumentAtFixedIndex(handler, injector, target, moved, bodies) ? moved : null;
		}
		if ("NEW".equals(atValue) && target.startsWith("(")) {
			if (blind) return widenedNewAcross(bodies, target, owners);
			if (WRAP_OPERATION.equals(injector.desc) && wrapEnabled() && wrapsConstruction(handler, injector, bodies, target)) {
				return widenedNewAcross(bodies, target, owners);
			}
		}
		return null;
	}

	/**
	 * A {@code @WrapOperation} the construction wrapper can serve: one point, no slice and no ordinal; a handler that takes
	 * the named construction's arguments, unannotated, then the {@code Operation}, and returns the constructed type; and
	 * static exactly when every selected method is, as the shim's call wrapper requires.
	 */
	private static boolean wrapsConstruction(MethodNode handler, AnnotationNode injector, List<MethodNode> bodies, String target) {
		if (handler.name.contains(MixinHandlerShim.INNER_SUFFIX) || MixinFit.value(injector, "slice") != null) return false;
		List<AnnotationNode> points = MixinFit.atNodes(injector);
		if (points.size() != 1 || MixinFit.value(points.getFirst(), "ordinal") instanceof Number n && n.intValue() >= 0) return false;
		Type[] wanted;
		Type constructed;
		try {
			wanted = Type.getArgumentTypes(target);
			constructed = Type.getReturnType(target);
		} catch (RuntimeException malformed) {
			Caught.expected(malformed);
			return false;
		}
		Type[] params = Type.getArgumentTypes(handler.desc);
		if (!Type.getReturnType(handler.desc).equals(constructed) || params.length < wanted.length + 1
				|| !params[wanted.length].equals(OPERATION)) return false;
		for (int i = 0; i < wanted.length; i++) if (!params[i].equals(wanted[i])) return false;
		for (int i = 0; i <= wanted.length; i++) if (!parameterAnnotations(handler, i).isEmpty()) return false;
		boolean handlerStatic = (handler.access & Opcodes.ACC_STATIC) != 0;
		for (MethodNode body : bodies) if (handlerStatic != ((body.access & Opcodes.ACC_STATIC) != 0)) return false;
		return true;
	}

	/** Every annotation on {@code handler}'s parameter {@code parameter}, both retentions. */
	private static List<AnnotationNode> parameterAnnotations(MethodNode handler, int parameter) {
		List<AnnotationNode> found = new ArrayList<>();
		for (List<AnnotationNode>[] retention : List.of(nonNull(handler.visibleParameterAnnotations),
				nonNull(handler.invisibleParameterAnnotations))) {
			if (parameter < retention.length && retention[parameter] != null) found.addAll(retention[parameter]);
		}
		return found;
	}

	@SuppressWarnings("unchecked")
	private static List<AnnotationNode>[] nonNull(List<AnnotationNode>[] annotations) {
		return annotations == null ? new List[0] : annotations;
	}

	/**
	 * Whether {@code handler}'s parameter {@code parameter} is a MixinExtras {@code @Share} and nothing else: a reference
	 * the target method's handlers share, made by MixinExtras in that method — no argument of the call and no local of the
	 * method, so nothing a widened call changes.
	 */
	private static boolean sharedOnly(MethodNode handler, int parameter, Type type) {
		List<AnnotationNode> annotations = parameterAnnotations(handler, parameter);
		return annotations.size() == 1 && SHARE.equals(annotations.getFirst().desc) && type.getSort() == Type.OBJECT
				&& type.getInternalName().startsWith(SHARED_REFERENCE);
	}

	/**
	 * A redirect of {@code named} the wrapper can serve at {@code moved}: every widened call in the bodies an
	 * {@code invokestatic}, a handler that takes the named call's arguments first and returns its type, and either a
	 * reviewed {@link #REDIRECTABLE} row or a short-form constant-appending carrier stub that {@code handler} calls
	 * directly ({@link #shortFormRedirect}).
	 */
	private static boolean staticRedirect(MethodNode handler, List<MethodNode> bodies, String named, String moved,
			Function<String, ClassNode> owners) {
		Member call = parse(moved), own = parse(named);
		if (call == null || own == null) return false;
		int calls = 0;
		for (MethodNode body : bodies) {
			if (body.instructions == null) continue;
			for (AbstractInsnNode insn : body.instructions) {
				if (!(insn instanceof MethodInsnNode site) || !site.owner.equals(call.owner()) || !site.name.equals(call.name())
						|| !site.desc.equals(call.descriptor())) continue;
				if (site.getOpcode() != Opcodes.INVOKESTATIC) return false;
				calls++;
			}
		}
		if (calls == 0 || !Type.getReturnType(handler.desc).equals(Type.getReturnType(own.descriptor()))) return false;
		Type[] wanted = Type.getArgumentTypes(own.descriptor());
		Type[] params = Type.getArgumentTypes(handler.desc);
		if (params.length < wanted.length) return false;
		for (int i = 0; i < wanted.length; i++) if (!params[i].equals(wanted[i])) return false;
		if (redirectable(moved) != null) return true;
		return shortFormRedirect(handler, own, call, owners);
	}

	/**
	 * Whether {@code own} is a pure constant-appending static stub forwarding to {@code wide} (its own arguments in place,
	 * every appended argument a {@link MixinStubRebind#CONSTANT}), and {@code handler} calls {@code own} directly via
	 * {@code invokestatic} with no two-slot value straddling its parameter/local boundary.
	 */
	private static boolean shortFormRedirect(MethodNode handler, Member own, Member wide, Function<String, ClassNode> owners) {
		if (!shortFormRedirectEnabled() || owners == null || handler.instructions == null || handler.instructions.size() == 0) {
			return false;
		}
		ClassNode owner = owners.apply(own.owner());
		if (owner == null || owner.methods == null) return false;
		MethodNode shortMethod = null;
		for (MethodNode m : owner.methods) {
			if ((m.access & Opcodes.ACC_STATIC) != 0 && m.name.equals(own.name()) && m.desc.equals(own.descriptor())) {
				shortMethod = m;
				break;
			}
		}
		if (shortMethod == null) return false;
		MixinStubRebind.Delegation del = MixinStubRebind.delegation(owner, shortMethod);
		if (del == null || del.computed() || del.sources() == null) return false;
		if (!del.delegate().name.equals(wide.name()) || !del.delegate().desc.equals(wide.descriptor())) return false;
		Type[] ownArgs = Type.getArgumentTypes(own.descriptor());
		Type[] wideArgs = Type.getArgumentTypes(wide.descriptor());
		if (del.positions().length != ownArgs.length || del.sources().length != wideArgs.length) return false;
		for (int i = 0; i < ownArgs.length; i++) {
			if (del.positions()[i] != i || del.sources()[i] != i) return false;
		}
		for (int j = ownArgs.length; j < wideArgs.length; j++) {
			if (del.sources()[j] != MixinStubRebind.CONSTANT) return false;
		}

		boolean isStatic = (handler.access & Opcodes.ACC_STATIC) != 0;
		Type[] params = Type.getArgumentTypes(handler.desc);
		int oldEnd = isStatic ? 0 : 1;
		for (Type t : params) oldEnd += t.getSize();
		List<Object> oldLocals = new ArrayList<>();
		if (!isStatic) oldLocals.add("java/lang/Object");
		for (Type t : params) oldLocals.add(frameType(t));

		int directCalls = 0;
		for (AbstractInsnNode insn : handler.instructions) {
			if (insn instanceof MethodInsnNode call && call.getOpcode() == Opcodes.INVOKESTATIC
					&& call.owner.equals(own.owner()) && call.name.equals(own.name()) && call.desc.equals(own.descriptor())) {
				directCalls++;
			} else if (insn instanceof VarInsnNode v && oldEnd > 0 && v.var == oldEnd - 1 && isTwoSlotVar(v.getOpcode())) {
				return false;
			} else if (insn instanceof FrameNode frame) {
				oldLocals = advanceFrame(frame, oldLocals);
				if (straddlesBoundary(oldLocals, oldEnd)) return false;
			}
		}
		return directCalls > 0;
	}

	private static boolean isTwoSlotVar(int opcode) {
		return opcode == Opcodes.LLOAD || opcode == Opcodes.DLOAD || opcode == Opcodes.LSTORE || opcode == Opcodes.DSTORE;
	}

	private static List<Object> advanceFrame(FrameNode frame, List<Object> oldLocals) {
		return switch (frame.type) {
			case Opcodes.F_APPEND -> {
				List<Object> next = new ArrayList<>(oldLocals);
				if (frame.local != null) next.addAll(frame.local);
				yield next;
			}
			case Opcodes.F_CHOP -> {
				int count = frame.local == null ? 0 : frame.local.size();
				yield new ArrayList<>(oldLocals.subList(0, Math.max(0, oldLocals.size() - count)));
			}
			case Opcodes.F_FULL, Opcodes.F_NEW -> frame.local == null ? new ArrayList<>() : new ArrayList<>(frame.local);
			default -> oldLocals;
		};
	}

	private static boolean straddlesBoundary(List<Object> locals, int boundary) {
		int slot = 0;
		for (Object entry : locals) {
			int width = entry == Opcodes.LONG || entry == Opcodes.DOUBLE ? 2 : 1;
			if (slot < boundary && slot + width > boundary) return true;
			slot += width;
		}
		return false;
	}

	/** A fixed prefix argument keeps its index/type when the carrier appends arguments. A full-arguments
	 * handler or inferred index does not have this proof and is left unchanged. */
	private static boolean singleArgumentAtFixedIndex(MethodNode handler, AnnotationNode injector, String target,
			String moved, List<MethodNode> bodies) {
		Object rawIndex = MixinFit.value(injector, "index");
		if (!(rawIndex instanceof Integer index) || index < 0) return false;
		Member member = parse(target);
		if (member == null) return false;
		Type[] parameters = Type.getArgumentTypes(member.descriptor());
		Type[] captured = Type.getArgumentTypes(handler.desc);
		if (index >= parameters.length || captured.length == 0 || !captured[0].equals(parameters[index])
				|| !Type.getReturnType(handler.desc).equals(parameters[index])) return false;
		if (captured.length == 1) return true;
		// Sugar locals belong to the enclosing method, not the widened call's argument list. Keep them only
		// when every additional parameter is an explicitly named/indexed, unique in-scope local at every site, or a
		// shared reference, which belongs to no site at all.
		Member wide = parse(moved);
		for (int parameter = 1; parameter < captured.length; parameter++) {
			if (sharedOnly(handler, parameter, captured[parameter])) continue;
			AnnotationNode local = explicitLocal(handler, parameter);
			if (local == null) return false;
			for (MethodNode body : bodies) for (AbstractInsnNode instruction : body.instructions) {
				if (!(instruction instanceof MethodInsnNode call) || !call.owner.equals(wide.owner())
						|| !call.name.equals(wide.name()) || !call.desc.equals(wide.descriptor())) continue;
				if (!uniqueLocal(body, instruction, captured[parameter], local)) return false;
			}
		}
		return true;
	}

	private static AnnotationNode explicitLocal(MethodNode method, int parameter) {
		AnnotationNode found = null;
		for (var annotations : List.of(method.visibleParameterAnnotations == null ? new List<?>[0] : method.visibleParameterAnnotations,
				method.invisibleParameterAnnotations == null ? new List<?>[0] : method.invisibleParameterAnnotations)) {
			if (parameter >= annotations.length || annotations[parameter] == null) continue;
			for (Object value : annotations[parameter]) {
				AnnotationNode annotation = (AnnotationNode) value;
				if (!annotation.desc.equals("Lcom/llamalad7/mixinextras/sugar/Local;") || found != null) return null;
				found = annotation;
			}
		}
		if (found == null || Boolean.TRUE.equals(MixinFit.value(found, "argsOnly"))
				|| MixinFit.value(found, "ordinal") instanceof Number n && n.intValue() >= 0) return null;
		return found;
	}

	private static boolean uniqueLocal(MethodNode body, AbstractInsnNode site, Type type, AnnotationNode annotation) {
		Object names = MixinFit.value(annotation, "name"), slot = MixinFit.value(annotation, "index");
		List<?> selectedNames = names instanceof List<?> values ? values : List.of();
		boolean indexed = slot instanceof Number n && n.intValue() >= 0;
		if (!indexed && selectedNames.isEmpty() || body.localVariables == null) return false;
		int position = body.instructions.indexOf(site), matches = 0;
		for (LocalVariableNode local : body.localVariables) {
			if (!local.desc.equals(type.getDescriptor()) || body.instructions.indexOf(local.start) > position
					|| body.instructions.indexOf(local.end) <= position) continue;
			if (indexed && local.index != ((Number) slot).intValue()) continue;
			if (!selectedNames.isEmpty() && !selectedNames.contains(local.name)) continue;
			matches++;
		}
		return matches == 1;
	}

	/** The target methods this injector's {@code method} selectors name, matched exactly as written. */
	private static List<MethodNode> selected(AnnotationNode injector, List<MethodNode> declared) {
		Set<String> selectors = new LinkedHashSet<>();
		collectSelectors(injector, selectors);
		if (selectors.isEmpty()) return List.of();

		List<MethodNode> bodies = new ArrayList<>();
		for (MethodNode body : declared) {
			for (String selector : selectors) {
				if (selector.equals(body.name) || selector.equals(body.name + body.desc)) {
					bodies.add(body);
					break;
				}
			}
		}
		return bodies;
	}

	private static void collectSelectors(AnnotationNode annotation, Set<String> out) {
		if (annotation == null || annotation.values == null) return;
		for (int i = 0; i + 1 < annotation.values.size(); i += 2) {
			if ("method".equals(annotation.values.get(i)) && annotation.values.get(i + 1) instanceof List<?> entries) {
				for (Object entry : entries) {
					if (entry instanceof String selector) out.add(selector);
				}
			}
		}
	}

	/** Walks the injector's values — {@code @At} sits nested inside it, sometimes in a list. */
	private static int widenOne(String mixinName, MethodNode handler, AnnotationNode injector, AnnotationNode annotation,
			List<MethodNode> bodies, Function<String, ClassNode> owners, List<String[]> moves) {
		if (annotation == null || annotation.values == null) return 0;

		int widened = 0;
		boolean isAt = AT_DESC.equals(annotation.desc);
		String atValue = null;
		if (isAt) {
			for (int i = 0; i + 1 < annotation.values.size(); i += 2) {
				if ("value".equals(annotation.values.get(i)) && annotation.values.get(i + 1) instanceof String v) {
					atValue = v;
				}
			}
		}
		for (int i = 0; i + 1 < annotation.values.size(); i += 2) {
			Object name = annotation.values.get(i);
			Object value = annotation.values.get(i + 1);
			if (isAt && "target".equals(name) && value instanceof String target && CALL_SITES.contains(atValue)) {
				String moved = decide(handler, injector, bodies, atValue, target, owners);
				if (moved != null) {
					annotation.values.set(i + 1, moved);
					widened++;
					moves.add(new String[] {target, moved});
					if (REDIRECT.equals(injector.desc)) {
						if (redirectable(moved) != null) {
							ForbricLog.info("[Forbric/Mixin] %s: @Redirect %s names the vanilla signature of a static call, and "
									+ "nothing in the method it selects calls that — pointed at %s, the same call with the "
									+ "parameters the surviving carrier appended; %s takes them and hands its original the "
									+ "arguments it was written for, replacing the call as it replaces vanilla's",
									mixinName.replace('/', '.'), target, moved, handler.name);
						} else {
							ForbricLog.info("[Forbric/Mixin] %s: @Redirect %s names a constant-appending stub of a widened static "
									+ "call — pointed at %s; %s takes the appended parameters and forwards them into the "
									+ "widened call wherever the original called the short form",
									mixinName.replace('/', '.'), target, moved, handler.name);
						}
					} else {
						ForbricLog.info("[Forbric/Mixin] %s: injection point %s names the vanilla signature, and nothing "
								+ "in the method it selects calls that — pointed at %s, the same call with the "
								+ "parameters the surviving carrier appended", mixinName.replace('/', '.'), target, moved);
					}
				}
			} else if (isAt && "target".equals(name) && value instanceof String target && "NEW".equals(atValue)) {
				String moved = decide(handler, injector, bodies, atValue, target, owners);
				if (moved != null) {
					annotation.values.set(i + 1, moved);
					widened++;
					moves.add(new String[] {target, moved});
					// A wrap's move is told with its wrapper (MixinWrapOperationShim.wrapWidenedConstruction).
					if (!WRAP_OPERATION.equals(injector.desc)) {
						ForbricLog.info("[Forbric/Mixin] %s: injection point NEW %s names the vanilla constructor, and nothing "
								+ "in the method it selects constructs that — pointed at %s, the same construction with the "
								+ "arguments the surviving carrier appended", mixinName.replace('/', '.'), target, moved);
					}
				}
			} else if (value instanceof AnnotationNode nested) {
				widened += widenOne(mixinName, handler, injector, nested, bodies, owners, moves);
			} else if (value instanceof List<?> list) {
				for (Object item : new ArrayList<>(list)) {
					if (item instanceof AnnotationNode nested) {
						widened += widenOne(mixinName, handler, injector, nested, bodies, owners, moves);
					}
				}
			}
		}
		return widened;
	}

	/**
	 * The one widened form across every selected body, or {@code null} if any body calls the named one as written. The
	 * bodies' forms are told apart as one body's are ({@link #ownForms}).
	 */
	private static String widenedAcross(List<MethodNode> bodies, String target, Function<String, ClassNode> owners) {
		Set<String> moved = new LinkedHashSet<>();
		for (MethodNode body : bodies) {
			String one = widenedIn(body, target, owners);
			if (one == null && callsExactly(body, target)) return null;
			if (one != null) moved.add(parse(one).descriptor());
		}
		if (moved.isEmpty()) return null;
		Member member = parse(target);
		moved = ownForms(moved, member.descriptor(), owners, member.owner(), member.name());
		return moved.size() == 1 ? new Member(member.owner(), member.name(), moved.iterator().next()).render() : null;
	}

	/** The one widened construction across every selected body, or {@code null} if any body builds the named one. */
	private static String widenedNewAcross(List<MethodNode> bodies, String target, Function<String, ClassNode> owners) {
		Set<String> moved = new LinkedHashSet<>();
		Type method = Type.getMethodType(target);
		String type = method.getReturnType().getInternalName();
		String named = Type.getMethodDescriptor(Type.VOID_TYPE, method.getArgumentTypes());
		for (MethodNode body : bodies) {
			if (body.instructions != null) for (AbstractInsnNode insn : body.instructions) {
				if (insn instanceof MethodInsnNode call && call.getOpcode() == Opcodes.INVOKESPECIAL && call.name.equals("<init>")
						&& call.owner.equals(type) && call.desc.equals(named)) return null;
			}
			String one = widenedNewIn(body, target, owners);
			if (one != null) moved.add(Type.getMethodDescriptor(Type.VOID_TYPE, Type.getArgumentTypes(one)));
		}
		moved = ownForms(moved, named, owners, type, "<init>");
		return moved.size() == 1 ? Type.getMethodDescriptor(Type.getObjectType(type), Type.getArgumentTypes(moved.iterator().next())) : null;
	}

	private static boolean callsExactly(MethodNode body, String target) {
		Member member = parse(target);
		if (member == null || body.instructions == null) return false;
		for (AbstractInsnNode insn : body.instructions) {
			if (insn instanceof MethodInsnNode call && call.owner.equals(member.owner())
					&& call.name.equals(member.name()) && call.desc.equals(member.descriptor())) {
				return true;
			}
		}
		return false;
	}
}
