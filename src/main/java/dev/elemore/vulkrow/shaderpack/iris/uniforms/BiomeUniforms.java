// SPDX-License-Identifier: LGPL-3.0-only
// Copyright (c) the Iris contributors (IrisShaders/Iris), LGPL-3.0-only (NOTICE)
// Derived from Iris 12ea3bf1: common/src/main/java/net/irisshaders/iris/uniforms/BiomeUniforms.java
// Modified by Vulkrow contributors (2026-12-03): package moved to dev.elemore.vulkrow.shaderpack.iris; LocalPlayer / Holder<Biome>
//   reads through the IrisInputs seam (BiomeInfo); the biome map is keyed by the biome id string and filled from the vanilla
//   registration order (IrisDefines.VANILLA_BIOMES) where Iris fills it from MixinBiomes; ExtendedBiome's category cache
//   dropped (same value); Vulkrow changes marked "VULKROW:"
package dev.elemore.vulkrow.shaderpack.iris.uniforms;

import dev.elemore.vulkrow.shaderpack.iris.IrisInputs;
import dev.elemore.vulkrow.shaderpack.iris.gl.uniform.FloatSupplier;
import dev.elemore.vulkrow.shaderpack.iris.gl.uniform.UniformHolder;
import dev.elemore.vulkrow.shaderpack.iris.parsing.BiomeCategories;
import it.unimi.dsi.fastutil.objects.Object2IntMap;
import it.unimi.dsi.fastutil.objects.Object2IntOpenHashMap;

import java.util.function.IntSupplier;
import java.util.function.ToIntFunction;

import static dev.elemore.vulkrow.shaderpack.iris.gl.uniform.UniformUpdateFrequency.PER_TICK;

public class BiomeUniforms {
	// VULKROW: keyed by "namespace:path"; Iris's MixinBiomes numbers every Biomes.register call (vanilla, in order)
	private static final Object2IntMap<String> biomeMap = new Object2IntOpenHashMap<>();

	static {
		java.util.List<String> vanilla = dev.elemore.vulkrow.shaderpack.IrisDefines.VANILLA_BIOMES; // VULKROW
		for (int i = 0; i < vanilla.size(); i++) {
			biomeMap.put("minecraft:" + vanilla.get(i), i);
		}
	}

	public static Object2IntMap<String> getBiomeMap() {
		return biomeMap;
	}

	public static void addBiomeUniforms(UniformHolder uniforms) {
		uniforms
			.uniform1i(PER_TICK, "biome", playerI(player ->
				player.key() == null ? biomeMap.defaultReturnValue() : biomeMap.getInt(player.key())))
			.uniform1i(PER_TICK, "biome_category", playerI(player -> getBiomeCategory(player).ordinal()))
			.uniform1i(PER_TICK, "biome_precipitation", playerI(player -> {
				String precipitation = player.precipitation();
				return switch (precipitation) {
					case "RAIN" -> 1;
					case "SNOW" -> 2;
					default -> 0; // NONE
				};
			}))
			.uniform1f(PER_TICK, "rainfall", playerF(player -> player.downfall()))
			.uniform1f(PER_TICK, "temperature", playerF(player -> player.baseTemperature()));
	}

	private static BiomeCategories getBiomeCategory(IrisInputs.BiomeInfo holder) {
		java.util.Set<String> tags = holder.tags(); // VULKROW: holder.is(BiomeTags.X) -> tags.contains("X")
		if (tags.contains("WITHOUT_WANDERING_TRADER_SPAWNS")) {
			// Literally only the void has this...
			return BiomeCategories.NONE;
		} else if (tags.contains("HAS_VILLAGE_SNOWY")) {
			return BiomeCategories.ICY;
		} else if (tags.contains("IS_HILL")) {
			return BiomeCategories.EXTREME_HILLS;
		} else if (tags.contains("IS_TAIGA")) {
			return BiomeCategories.TAIGA;
		} else if (tags.contains("IS_OCEAN")) {
			return BiomeCategories.OCEAN;
		} else if (tags.contains("IS_JUNGLE")) {
			return BiomeCategories.JUNGLE;
		} else if (tags.contains("IS_FOREST")) {
			return BiomeCategories.FOREST;
		} else if (tags.contains("IS_BADLANDS")) {
			return BiomeCategories.MESA;
		} else if (tags.contains("IS_NETHER")) {
			return BiomeCategories.NETHER;
		} else if (tags.contains("IS_END")) {
			return BiomeCategories.THE_END;
		} else if (tags.contains("IS_BEACH")) {
			return BiomeCategories.BEACH;
		} else if (tags.contains("HAS_DESERT_PYRAMID")) {
			return BiomeCategories.DESERT;
		} else if (tags.contains("IS_RIVER")) {
			return BiomeCategories.RIVER;
		} else if (tags.contains("HAS_CLOSER_WATER_FOG")) {
			return BiomeCategories.SWAMP;
		} else if (tags.contains("PLAYS_UNDERWATER_MUSIC")) {
			return BiomeCategories.UNDERGROUND;
		} else if (tags.contains("WITHOUT_ZOMBIE_SIEGES")) {
			return BiomeCategories.MUSHROOM;
		} else if (tags.contains("IS_MOUNTAIN")) {
			return BiomeCategories.MOUNTAIN;
		} else {
			return BiomeCategories.PLAINS;
		}
	}

	// VULKROW: the player's biome (BiomeInfo) instead of the LocalPlayer
	static IntSupplier playerI(ToIntFunction<IrisInputs.BiomeInfo> function) {
		return () -> {
			IrisInputs.BiomeInfo player = IrisInputs.current().player() == null ? null : IrisInputs.current().playerBiome();
			if (player == null) {
				return 0; // TODO: I'm not sure what I'm supposed to do here?
			} else {
				return function.applyAsInt(player);
			}
		};
	}

	static FloatSupplier playerF(ToFloatFunction<IrisInputs.BiomeInfo> function) {
		return () -> {
			IrisInputs.BiomeInfo player = IrisInputs.current().player() == null ? null : IrisInputs.current().playerBiome();
			if (player == null) {
				return 0.0f; // TODO: I'm not sure what I'm supposed to do here?
			} else {
				return function.applyAsFloat(player);
			}
		};
	}

	@FunctionalInterface
	public interface ToFloatFunction<T> {
		/**
		 * Applies this function to the given argument.
		 *
		 * @param value the function argument
		 * @return the function result
		 */
		float applyAsFloat(T value);
	}
}
