/* Copyright 2026 The Forbric Project. Licensed under the Apache License, Version 2.0. */
package net.forbric.kernel.runtime;

import java.lang.reflect.Field;
import java.lang.reflect.Method;

import net.forbric.kernel.util.Caught;
import net.forbric.kernel.util.ForbricLog;
import net.minecraft.core.Holder;
import net.minecraft.world.level.biome.Biome;
import net.minecraft.world.level.biome.BiomeSpecialEffects;
import net.neoforged.neoforge.common.world.ModifiableBiomeInfo;

/**
 * The biome NeoForge's modifier pass starts from, so a Fabric mod's climate survives it (BiomeInfoRebaseInjector).
 *
 * <p>Natively NeoForge's coremod makes every biome read go through {@code getModifiedClimateSettings()} and
 * {@code getModifiedSpecialEffects()}, and the pass builds that modified view from the biome's ORIGINAL info — the
 * values its constructor saw. On NeoForge nothing else writes those fields afterwards. On Forbric
 * fabric-biome-api does: its weather modifications replace {@code Biome.climateSettings} at server construction,
 * before NeoForge's pass. Starting from the original would silently drop them once the reads go through the view
 * (NativeCoremodParity), so the pass starts from what the biome holds now: its current climate and effects over the
 * original generation and spawn settings (Fabric edits those in place, on the same objects).
 *
 * <p>The pass ends in {@code settle}. NeoForge's builder copies the climate and effects into new records whether a
 * modifier changed them or not, so the view held a copy made at the pass; and fabric-api's classtweaker makes
 * {@code BiomeSpecialEffects}' colours mutable, so a Fabric mod can write into the biome's own effects (its effect
 * modifications write into {@code getSpecialEffects()}, which NeoForge leaves reading the field) — after the pass that
 * write went into an object the view no longer held. Where the pass left a value as the biome holds it, the view holds
 * the biome's own object, and the write is seen, as on Fabric; a value a NeoForge modifier changed stays NeoForge's.
 */
public final class KernelBiomeView {
	private static volatile Field climate, effects;
	private static volatile Method mark;
	private static volatile int rebased;

	private KernelBiomeView() {
	}

	/** {@code original}, or the same info carrying the biome's current climate and effects when they differ. */
	public static ModifiableBiomeInfo.BiomeInfo startFrom(ModifiableBiomeInfo.BiomeInfo original, Holder<Biome> holder) {
		try {
			Biome biome = holder.value();
			Biome.ClimateSettings rawClimate = (Biome.ClimateSettings) field("climateSettings").get(biome);
			BiomeSpecialEffects rawEffects = (BiomeSpecialEffects) field("specialEffects").get(biome);
			markPass(biome, rawClimate, rawEffects);
			if (rawClimate == original.climateSettings() && rawEffects == original.effects()) return original;
			if (rebased++ == 0) {
				ForbricLog.info("[Forbric/Worldgen] NeoForge's biome modifiers now start from the climate a Fabric mod "
						+ "gave %s (and every other biome it changed), not the one its constructor saw", holder.getRegisteredName());
			}
			return new ModifiableBiomeInfo.BiomeInfo(rawClimate == null ? original.climateSettings() : rawClimate,
					rawEffects == null ? original.effects() : rawEffects, original.generationSettings(),
					original.mobSpawnSettings());
		} catch (Throwable failure) {
			Caught.warn(failure, "[Forbric/Worldgen] could not read the current climate of a biome; NeoForge's "
					+ "modifiers start from its original info");
			return original;
		}
	}

	/**
	 * What the pass made, with each of climate and effects the biome's own object when the pass left it equal to that —
	 * NeoForge's copy otherwise. Equal values encode equally, so NeoForge's before/after network-codec comparison of the
	 * biome ("was it modified") reads the same either way.
	 */
	public static ModifiableBiomeInfo.BiomeInfo settle(ModifiableBiomeInfo.BiomeInfo built, Holder<Biome> holder) {
		try {
			Biome biome = holder.value();
			Biome.ClimateSettings rawClimate = (Biome.ClimateSettings) field("climateSettings").get(biome);
			BiomeSpecialEffects rawEffects = (BiomeSpecialEffects) field("specialEffects").get(biome);
			Biome.ClimateSettings climate = rawClimate != null && rawClimate.equals(built.climateSettings()) ? rawClimate : built.climateSettings();
			BiomeSpecialEffects effects = rawEffects != null && rawEffects.equals(built.effects()) ? rawEffects : built.effects();
			if (climate == built.climateSettings() && effects == built.effects()) return built;
			return new ModifiableBiomeInfo.BiomeInfo(climate, effects, built.generationSettings(), built.mobSpawnSettings());
		} catch (Throwable failure) {
			Caught.warn(failure, "[Forbric/Worldgen] could not compare a biome's modified view with its own climate and effects; "
					+ "the view keeps NeoForge's copies, and a later in-place change to the biome's own is not seen");
			return built;
		}
	}

	/**
	 * Tells the biome what it held at the pass, so a later replacement wins over the view (BiomeLateWriteInjector).
	 * Absent when that injector stood down; the view then simply holds.
	 */
	private static void markPass(Biome biome, Biome.ClimateSettings climate, BiomeSpecialEffects effects) {
		try {
			Method method = mark;
			if (method == null) {
				method = Biome.class.getMethod("forbric$markPass", Biome.ClimateSettings.class, BiomeSpecialEffects.class);
				mark = method;
			}
			method.invoke(biome, climate, effects);
		} catch (NoSuchMethodException absent) {
			// the late-write half is not on this base; nothing to record
			Caught.expected(absent);
		} catch (Throwable failure) {
			Caught.warn(failure, "[Forbric/Worldgen] could not record a biome's pass-time climate");
		}
	}

	private static Field field(String name) throws NoSuchFieldException {
		Field cached = name.equals("climateSettings") ? climate : effects;
		if (cached != null) return cached;
		Field found = Biome.class.getDeclaredField(name);
		found.setAccessible(true);
		if (name.equals("climateSettings")) climate = found;
		else effects = found;
		return found;
	}
}
