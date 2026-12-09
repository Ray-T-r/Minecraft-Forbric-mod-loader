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
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;

import org.spongepowered.asm.logging.Level;
import org.spongepowered.asm.logging.LoggerAdapterAbstract;
import org.spongepowered.asm.mixin.extensibility.IMixinConfig;
import org.spongepowered.asm.mixin.extensibility.IMixinInfo;
import org.spongepowered.asm.mixin.transformer.throwables.InvalidMixinException;

import net.forbric.kernel.util.ForbricLog;

/**
 * Routes Mixin's logging into the kernel's logger, so mixin apply failures land in the same server log the gates
 * grep. {@code LoggerAdapterAbstract} supplies the level-specific overloads; only the sinks are implemented here.
 *
 * <p>Mixin formats with {@code {}} placeholders (slf4j style) while {@link ForbricLog} uses {@code String.format},
 * so the message is rendered here rather than passed through as a format string.
 */
final class ForbricMixinLogger extends LoggerAdapterAbstract {
	ForbricMixinLogger(String name) {
		super(name);
	}

	@Override
	public String getType() {
		return "Forbric Mixin Logger";
	}

	@Override
	public void catching(Level level, Throwable t) {
		log(level, "Caught " + t.getClass().getName(), t);
	}

	@Override
	public <T extends Throwable> T throwing(T t) {
		catching(Level.WARN, t);
		return t;
	}

	@Override
	public void log(Level level, String message, Object... params) {
		String rendered = format(message, params);
		Throwable trailing = trailingThrowable(params);

		if (trailing != null) {
			log(level, rendered, trailing);
			return;
		}

		switch (level) {
			case FATAL, ERROR -> ForbricLog.error(prefix(rendered));
			case WARN -> ForbricLog.warn(prefix(rendered));
			case INFO -> ForbricLog.info(prefix(rendered));
			default -> ForbricLog.debug(prefix(rendered));
		}
	}

	/** A prepare/validation failure Mixin logged at ERROR/FATAL while carrying an {@link IMixinInfo}. */
	record PrepareError(String config, String mixin, String exceptionType, String message, String detail) { }

	/** A generic ERROR/FATAL with a throwable that carried no {@link IMixinInfo} (MixinConfig's {@code catch (Exception)}). */
	record GenericError(String rendered, String exceptionType, String detail) { }

	private static final Map<String, PrepareError> PREPARE_ERRORS = new ConcurrentHashMap<>();
	private static final List<GenericError> GENERIC_ERRORS = new CopyOnWriteArrayList<>();

	static void reset() {
		PREPARE_ERRORS.clear();
		GENERIC_ERRORS.clear();
	}

	static List<PrepareError> prepareErrors() {
		return List.copyOf(PREPARE_ERRORS.values());
	}

	static PrepareError prepareError(String config, String mixin) {
		return config == null || mixin == null ? null : PREPARE_ERRORS.get(config + ":" + mixin);
	}

	/** Best matching generic ERROR for {@code config}:{@code mixin}, or null when none mentions it. */
	static GenericError genericErrorFor(String config, String mixin) {
		if (GENERIC_ERRORS.isEmpty() || mixin == null) return null;
		String simple = mixin.substring(mixin.lastIndexOf('.') + 1);
		for (GenericError err : GENERIC_ERRORS) {
			if (containsToken(err.rendered(), mixin) || containsToken(err.detail(), mixin)
					|| (config != null && err.rendered().contains(config) && containsToken(err.rendered(), simple))) {
				return err;
			}
		}
		return null;
	}

	private static boolean containsToken(String text, String token) {
		if (text == null || token == null || token.isEmpty()) return false;
		int idx = 0;
		while ((idx = text.indexOf(token, idx)) >= 0) {
			boolean leftOk = idx == 0 || !Character.isJavaIdentifierPart(text.charAt(idx - 1));
			int end = idx + token.length();
			boolean rightOk = end == text.length() || !Character.isJavaIdentifierPart(text.charAt(end));
			if (leftOk && rightOk) return true;
			idx = end;
		}
		return false;
	}

	@Override
	public void log(Level level, String message, Throwable t) {
		String rendered = prefix(message);
		if ((level == Level.ERROR || level == Level.FATAL) && t != null) {
			captureError(rendered, t);
		}

		if (supersededFailure(level, t)) {
			ForbricLog.debug(rendered + ": " + t);
			return;
		}

		switch (level) {
			case FATAL, ERROR -> ForbricLog.error(rendered, t);
			case WARN -> ForbricLog.warn(rendered, t);
			// Mixin logs a great deal at INFO/DEBUG with throwables during normal operation; keep them off the
			// default console but retain the stack trace under -Dforbric.debug.
			default -> ForbricLog.debug(rendered + ": " + t);
		}
	}

	private static void captureError(String rendered, Throwable t) {
		InvalidMixinException invalid = unwrapInvalidMixin(t);
		if (invalid != null && invalid.getMixin() != null) {
			IMixinInfo info = invalid.getMixin();
			IMixinConfig config = info.getConfig();
			String configName = config == null ? null : config.getName();
			String mixinName = info.getClassName();
			if (configName != null && mixinName != null) {
				PREPARE_ERRORS.putIfAbsent(configName + ":" + mixinName,
						new PrepareError(configName, mixinName, t.getClass().getSimpleName(),
								t.getMessage() == null ? "" : t.getMessage(), t.toString()));
				return;
			}
		}
		if (GENERIC_ERRORS.size() < 64) {
			GENERIC_ERRORS.add(new GenericError(rendered, t.getClass().getSimpleName(), t.toString()));
		}
	}

	private static InvalidMixinException unwrapInvalidMixin(Throwable t) {
		Throwable cur = t;
		for (int depth = 0; cur != null && depth < 8; depth++, cur = cur.getCause()) {
			if (cur instanceof InvalidMixinException invalid) return invalid;
		}
		return null;
	}

	/**
	 * Whether this is Mixin's own report of a failure the kernel has already reported and taken over.
	 *
	 * <p>fabric-resource-conditions' {@code SimpleJsonResourceReloadListenerMixin} fails on every boot: NeoForge's
	 * patch gave {@code lambda$scanDirectory$0} another shape, and its {@code skipData} injector throws
	 * {@code InvalidInjectionException}. Nothing is lost — {@link SupersededMixins} says so, KernelFabricConditions
	 * judges {@code fabric:load_conditions} at ConditionalOps' funnel instead, and {@link KernelMixinErrorHandler}
	 * has just logged one INFO line naming the failure, its exception class and the repair, and put the exception
	 * text in the compatibility report. Mixin then logged the same failure again as a WARN with a sixty-line stack,
	 * which is what a player reading the log sees, and it reads as a real break. That second report, and only that,
	 * goes to DEBUG (still printed under {@code -Dforbric.debug}).
	 *
	 * <p>Only at WARN, i.e. a relaxed config that Mixin drops the mixin from and carries on. An ERROR is a config
	 * that stays required and stops the game, and that must stay loud. Only while {@link
	 * SupersededMixins#replacementFor} names a replacement, which it does not when either that table or the
	 * repair's own switch is off — so switching the repair off brings the stack back with the loss. And only while
	 * the kernel's error handler is registered, since its line is the one left standing.
	 * {@code -Dforbric.supersededMixins.quiet=off} keeps Mixin's report as it was.
	 */
	static boolean supersededFailure(Level level, Throwable t) {
		if (level != Level.WARN || !(t instanceof InvalidMixinException invalid)) return false;
		if ("off".equalsIgnoreCase(System.getProperty(QUIET_PROPERTY, "on")) || !KernelMixinErrorHandler.enabled()) return false;
		IMixinInfo mixin = invalid.getMixin();
		return mixin != null && SupersededMixins.replacementFor(mixin.getClassName()) != null;
	}

	/** {@code off} keeps Mixin's own WARN and stack for a mixin the kernel has superseded. */
	static final String QUIET_PROPERTY = "forbric.supersededMixins.quiet";

	private String prefix(String message) {
		return "[Mixin/" + getId() + "] " + message;
	}

	/** slf4j-style {@code {}} substitution; surplus params are appended, matching Mixin's own expectations. */
	private static String format(String message, Object... params) {
		if (message == null) return "null";
		if (params == null || params.length == 0) return message;

		StringBuilder sb = new StringBuilder(message.length() + 32);
		int param = 0;
		int i = 0;

		while (i < message.length()) {
			int brace = message.indexOf("{}", i);

			if (brace < 0 || param >= params.length) {
				sb.append(message, i, message.length());
				break;
			}

			sb.append(message, i, brace).append(params[param++]);
			i = brace + 2;
		}

		return sb.toString();
	}

	/** Mixin passes a Throwable as the last vararg in some call sites; surface it instead of printing toString. */
	private static Throwable trailingThrowable(Object... params) {
		if (params == null || params.length == 0) return null;

		Object last = params[params.length - 1];
		return last instanceof Throwable ? (Throwable) last : null;
	}
}
