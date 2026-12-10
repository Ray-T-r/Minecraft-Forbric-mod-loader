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

import java.util.List;
import java.util.Set;

import org.objectweb.asm.tree.AnnotationNode;
import org.objectweb.asm.tree.ClassNode;
import org.objectweb.asm.tree.MethodNode;

import net.forbric.kernel.util.ForbricLog;

/**
 * Gives a guest mixin's single-point injectors one canonical {@code at}/{@code slice} shape before the kernel's own
 * (early) analyses and Mixin read them.
 *
 * <p>{@code @Redirect}, {@code @ModifyArg}, {@code @ModifyArgs} and {@code @ModifyVariable} declared {@code At at()}
 * and {@code Slice slice()} — one value each — up to sponge-mixin 0.17.3; from 0.17.4 (Fabric Loader 0.19.4+) both are
 * arrays. A class file therefore carries either {@code at=@At(...)} or {@code at=[@At(...)]} (and the same for
 * {@code slice}), depending on the Mixin the mod was compiled against. Mixin reads both, and MixinExtras 0.5.5
 * reads both (0.5.4 cast the array to one {@code AnnotationNode} and killed the target class). A one-element array
 * and its element mean the same thing, so a one-element array is unwrapped to the element — the single shape every
 * older mod already has; an array of two or more is left alone: Mixin 0.17.4 + MixinExtras 0.5.5 run it natively.
 * {@code -Dforbric.mixinAtShape=off} leaves every shape as compiled.
 */
public final class MixinAtShape {
	public static final String PROPERTY = "forbric.mixinAtShape";
	static final String AT_DESC = "Lorg/spongepowered/asm/mixin/injection/At;";
	static final String SLICE_DESC = "Lorg/spongepowered/asm/mixin/injection/Slice;";
	/** The injectors whose {@code at} (and {@code slice}) is one value up to Mixin 0.17.3 and an array from 0.17.4. */
	static final Set<String> SINGLE_AT = Set.of(
			"Lorg/spongepowered/asm/mixin/injection/Redirect;",
			"Lorg/spongepowered/asm/mixin/injection/ModifyArg;",
			"Lorg/spongepowered/asm/mixin/injection/ModifyArgs;",
			"Lorg/spongepowered/asm/mixin/injection/ModifyVariable;");

	private MixinAtShape() {
	}

	public static boolean enabled() {
		return !"off".equalsIgnoreCase(System.getProperty(PROPERTY, "on"));
	}

	/** Unwraps every one-element {@code at}/{@code slice} array on a single-point injector of {@code mixin}; returns how many. */
	public static int normalise(ClassNode mixin) {
		if (!enabled() || mixin == null || mixin.methods == null) return 0;
		int unwrapped = 0;
		for (MethodNode m : mixin.methods) {
			unwrapped += normalise(m.visibleAnnotations, mixin.name);
			unwrapped += normalise(m.invisibleAnnotations, mixin.name);
		}
		return unwrapped;
	}

	private static int normalise(List<AnnotationNode> annotations, String mixinName) {
		if (annotations == null) return 0;
		int unwrapped = 0;
		for (AnnotationNode injector : annotations) {
			if (!SINGLE_AT.contains(injector.desc) || injector.values == null) continue;
			for (int i = 0; i + 1 < injector.values.size(); i += 2) {
				Object key = injector.values.get(i);
				String element = "at".equals(key) ? AT_DESC : "slice".equals(key) ? SLICE_DESC : null;
				if (element == null) continue;
				if (injector.values.get(i + 1) instanceof List<?> list && list.size() == 1
						&& list.get(0) instanceof AnnotationNode single && element.equals(single.desc)) {
					injector.values.set(i + 1, single);
					unwrapped++;
					ForbricLog.info("[Forbric/Mixin] %s: @%s.%s was compiled as a one-element array (the Mixin 0.17.4 "
							+ "shape); unwrapped to the single value older Mixins declare, before the kernel's analyses read it",
							mixinName.replace('/', '.'),
							injector.desc.substring(injector.desc.lastIndexOf('/') + 1, injector.desc.length() - 1), key);
				}
			}
		}
		return unwrapped;
	}
}
