/* Copyright 2026 The Forbric Project. Licensed under the Apache License, Version 2.0. */
package net.forbric.kernel.runtime;

import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import net.forbric.api.CompatibilityFinding;
import net.forbric.api.CompatibilityFindings;
import net.forbric.kernel.boot.KernelLoadReport;
import net.forbric.kernel.ui.CompatibilityDecision;
import net.forbric.kernel.util.Caught;
import net.forbric.kernel.util.ForbricLog;
import com.mojang.realmsclient.client.RealmsClient;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.client.gui.screens.TitleScreen;
import net.minecraft.client.main.GameConfig;
import net.minecraft.client.quickplay.QuickPlay;

/** The only place late compatibility findings change client state: a normal render-thread tick. */
public final class KernelCompatibilityPrompts {
	/**
	 * How many findings one prompt names. The rest wait for the next prompt rather than riding along unseen: a
	 * Continue acknowledges exactly what its screen listed, never a loss the player was not shown.
	 */
	static final int PAGE = 4;
	private static long observedRevision = -1;
	/** Refused for the world they were refused in. Joining another world asks again rather than bouncing. */
	private static final Set<String> DECLINED = new LinkedHashSet<>();
	private static Screen prompt;
	private static Screen previous;
	private static List<CompatibilityFinding> active = List.of();
	/** Whether {@link #active} holds a question the launch could not ask in a window, so that refusing it stops the game. */
	private static boolean activeForLaunch;
	private static boolean stopping;
	/** The launcher's quick play, held until the launch's own question has been answered; null when none is held. */
	private static Runnable heldQuickPlay;

	private KernelCompatibilityPrompts() { }

	public static void tick(Minecraft minecraft) {
		if (stopping || !minecraft.isRunning() || minecraft.gui == null || minecraft.gui.overlay() != null) return;
		if (prompt != null) {
			if (minecraft.gui.screen() == prompt) return;
			// Another screen replacing the prompt -- a death screen, a kick, a mod's own menu -- is neither the
			// player's consent nor their refusal. The question is asked again, now, over whatever replaced it, and
			// the answer returns there.
			displaced();
		}
		long revision = CompatibilityFindings.revision();
		if (revision != observedRevision) {
			observedRevision = revision;
			// The prompt below and the Mods screen send the player to load-report.txt and the machine report. On
			// a singleplayer client nothing else rewrites them once the world is up -- the integrated server leaves
			// late findings to this screen -- so a loss found during play would be named there only at JVM exit.
			// Written before the prompt opens, and only when the ledger actually changed.
			KernelLoadReport.write();
			CompatibilityDecision.queue();
		}
		CompatibilityDecision.Policy policy = CompatibilityDecision.policy();
		if (policy == CompatibilityDecision.Policy.CONTINUE) {
			CompatibilityDecision.acknowledge(CompatibilityDecision.drain());
			DECLINED.clear();
			return;
		}
		// A refusal left the world it was given in. A world joined later is a new question, and silently throwing
		// the player back to the title for the rest of the launch explained nothing and offered no way back.
		if (minecraft.level != null) askAgain();
		List<CompatibilityFinding> pending = CompatibilityDecision.drain().stream()
				.filter(f -> !DECLINED.contains(f.key())).toList();
		if (pending.isEmpty()) return;
		if (policy == CompatibilityDecision.Policy.STRICT) {
			stopNormally(minecraft, "strict policy rejected " + pending.size() + " confirmed required feature loss(es)");
			return;
		}
		List<CompatibilityFinding> shown = List.copyOf(pending.subList(0, Math.min(PAGE, pending.size())));
		// The rest stay queued for the prompt after this one; drain() emptied the queue.
		if (shown.size() < pending.size()) CompatibilityDecision.queue();
		previous = minecraft.gui.screen();
		active = shown;
		// The launch's own question, asked here because no window could ask it (a phone launcher's runtime cannot
		// start one): the same contract as that window, so Quit stops the game rather than returning to the title.
		activeForLaunch = shown.stream().anyMatch(CompatibilityDecision::askedInGameForTheLaunch);
		try {
			prompt = new KernelCompatibilityScreen(shown, pending.size() - shown.size(), activeForLaunch,
					continued -> answer(minecraft, continued));
			minecraft.gui.setScreen(prompt);
			ForbricLog.info("[Forbric/Compatibility] asking in the game about %d required feature loss(es)%s",
					shown.size(), activeForLaunch ? " the launch could not ask about in a window" : "");
		} catch (RuntimeException | LinkageError unavailable) {
			prompt = null;
			stopping = true;
			CompatibilityDecision.recordPolicyStop();
			Caught.error(unavailable, "[Forbric/Compatibility] FATAL: confirmation could not be displayed; continuation"
					+ " was not approved; saving and stopping normally");
			halt(minecraft);
		}
	}

	/**
	 * Called first thing in {@code QuickPlay.connect} ({@code CompatibilityPromptTickInjector}), which the game calls for a
	 * launcher's {@code --quickPlaySingleplayer}, {@code --quickPlayMultiplayer} or {@code --quickPlayRealms} as soon as
	 * it has loaded -- before the first tick this class asks at.
	 *
	 * <p>While a question the launch handed to the game is unanswered, the connection is held and the player is put on
	 * the title, where {@link #tick} asks it: Continue then makes exactly this connection, and Quit stops the game with
	 * no world loaded, as Quit in the launch's window would have. With nothing open the game's own body runs untouched.
	 *
	 * @return true when the connection was taken over, so the game's own body must not run now
	 */
	public static boolean connectWhenAnswered(Minecraft minecraft, GameConfig.QuickPlayVariant variant, RealmsClient realms) {
		if (!CompatibilityDecision.launchQuestionsOpen()) return false;
		heldQuickPlay = () -> QuickPlay.connect(minecraft, variant, realms);
		ForbricLog.info("[Forbric/Compatibility] the launcher's quick play waits on the title screen until the launch's "
				+ "own question has been answered there");
		minecraft.gui.setScreen(new TitleScreen());
		return true;
	}

	/** Makes the held quick play connection once nothing the launch asked about is left unanswered. */
	private static void releaseQuickPlay() {
		Runnable held = heldQuickPlay;
		if (held == null || CompatibilityDecision.launchQuestionsOpen()) return;
		heldQuickPlay = null;
		ForbricLog.info("[Forbric/Compatibility] the launch's question was answered; making the launcher's quick play connection");
		held.run();
	}

	private static void askAgain() {
		boolean again = false;
		for (CompatibilityFinding f : CompatibilityFindings.confirmedRequired()) again |= DECLINED.remove(f.key());
		if (again) CompatibilityDecision.queue();
	}

	private static void displaced() {
		prompt = null;
		active = List.of();
		activeForLaunch = false;
		previous = null;
		CompatibilityDecision.queue();
	}

	private static void answer(Minecraft minecraft, boolean continued) {
		if (prompt == null) return;
		List<CompatibilityFinding> answered = active;
		boolean forLaunch = activeForLaunch;
		Screen restore = previous;
		prompt = null;
		active = List.of();
		activeForLaunch = false;
		previous = null;
		if (continued) {
			CompatibilityDecision.acknowledge(answered);
			minecraft.gui.setScreen(restore);
			releaseQuickPlay();
			return;
		}
		if (forLaunch) {
			heldQuickPlay = null;
			stopNormally(minecraft, "continuation was not approved for " + answered.size()
					+ " required feature loss(es) the launch asked about in the game");
			return;
		}
		// A refusal answers for what is still waiting as well: continuing needs every loss accepted, and none was.
		Set<String> refused = new LinkedHashSet<>();
		for (CompatibilityFinding f : answered) refused.add(f.key());
		for (CompatibilityFinding f : CompatibilityDecision.drain()) refused.add(f.key());
		DECLINED.addAll(refused);
		ForbricLog.warn("[Forbric/Compatibility] continuation was declined for %d required feature loss(es); %s",
				refused.size(), minecraft.level != null ? "saving and leaving this world" : "nothing to leave");
		if (minecraft.level != null) {
			minecraft.disconnectWithSavingScreen();
			minecraft.gui.setScreen(new TitleScreen());
		} else {
			// Not in a world: nothing to save, and whatever was on screen -- the title, or a disconnect screen still
			// carrying the server's reason -- stays.
			minecraft.gui.setScreen(restore == null ? new TitleScreen() : restore);
		}
	}

	private static void stopNormally(Minecraft minecraft, String reason) {
		stopping = true;
		// Recorded before the stop, so the launcher's boundary reports this policy stop as 78 once Main returns.
		CompatibilityDecision.recordPolicyStop();
		ForbricLog.error("[Forbric/Compatibility] FATAL: %s; saving and stopping normally", reason);
		halt(minecraft);
	}

	private static void halt(Minecraft minecraft) {
		if (minecraft.level != null) minecraft.disconnectWithSavingScreen();
		minecraft.stop();
	}
}
