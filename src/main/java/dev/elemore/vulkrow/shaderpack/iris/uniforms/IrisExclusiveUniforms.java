// SPDX-License-Identifier: LGPL-3.0-only
// Copyright (c) the Iris contributors (IrisShaders/Iris), LGPL-3.0-only (NOTICE)
// Derived from Iris 12ea3bf1: common/src/main/java/net/irisshaders/iris/uniforms/IrisExclusiveUniforms.java
// Modified by Vulkrow contributors (2026-12-03): package moved to dev.elemore.vulkrow.shaderpack.iris; Minecraft /
//   CapturedRenderingState / IrisVideoSettings / WorldRenderingSettings reads through the IrisInputs seam; Vulkrow changes
//   marked "VULKROW:"
package dev.elemore.vulkrow.shaderpack.iris.uniforms;

import dev.elemore.vulkrow.shaderpack.iris.IrisInputs;
import dev.elemore.vulkrow.shaderpack.iris.gl.uniform.UniformHolder;
import dev.elemore.vulkrow.shaderpack.iris.gl.uniform.UniformUpdateFrequency;
import org.joml.Math;
import org.joml.Vector3d;
import org.joml.Vector3f;
import org.joml.Vector4f;

import java.util.Objects;

import static dev.elemore.vulkrow.shaderpack.iris.gl.uniform.UniformUpdateFrequency.PER_FRAME;

public class IrisExclusiveUniforms {
	private static final Vector3d ZERO = new Vector3d(0);

	private static IrisInputs in() { // VULKROW: input seam
		return IrisInputs.current();
	}

	public static void addIrisExclusiveUniforms(UniformHolder uniforms) {
		WorldInfoUniforms.addWorldInfoUniforms(uniforms);

		uniforms.uniform1i(UniformUpdateFrequency.PER_TICK, "currentColorSpace", () -> in().colorSpace());

		//All Iris-exclusive uniforms (uniforms which do not exist in either OptiFine or ShadersMod) should be registered here.
		uniforms.uniform1f(UniformUpdateFrequency.PER_FRAME, "thunderStrength", IrisExclusiveUniforms::getThunderStrength);
		uniforms.uniform1f(UniformUpdateFrequency.PER_TICK, "currentPlayerHealth", IrisExclusiveUniforms::getCurrentHealth);
		uniforms.uniform1f(UniformUpdateFrequency.PER_TICK, "maxPlayerHealth", IrisExclusiveUniforms::getMaxHealth);
		uniforms.uniform1f(UniformUpdateFrequency.PER_TICK, "currentPlayerHunger", IrisExclusiveUniforms::getCurrentHunger);
		uniforms.uniform1f(UniformUpdateFrequency.PER_TICK, "maxPlayerHunger", () -> 20);
		uniforms.uniform1f(UniformUpdateFrequency.PER_TICK, "currentPlayerArmor", IrisExclusiveUniforms::getCurrentArmor);
		uniforms.uniform1f(UniformUpdateFrequency.PER_TICK, "maxPlayerArmor", () -> 50);
		uniforms.uniform1f(UniformUpdateFrequency.PER_TICK, "currentPlayerAir", IrisExclusiveUniforms::getCurrentAir);
		uniforms.uniform1f(UniformUpdateFrequency.PER_TICK, "maxPlayerAir", IrisExclusiveUniforms::getMaxAir);
		uniforms.uniform1b(UniformUpdateFrequency.PER_FRAME, "firstPersonCamera", IrisExclusiveUniforms::isFirstPersonCamera);
		uniforms.uniform1b(UniformUpdateFrequency.PER_TICK, "isSpectator", IrisExclusiveUniforms::isSpectator);
		uniforms.uniform1i(PER_FRAME, "currentSelectedBlockId", IrisExclusiveUniforms::getCurrentSelectedBlockId);
		uniforms.uniform3f(PER_FRAME, "currentSelectedBlockPos", IrisExclusiveUniforms::getCurrentSelectedBlockPos);
		uniforms.uniform3d(UniformUpdateFrequency.PER_FRAME, "eyePosition", IrisExclusiveUniforms::getEyePosition);
		uniforms.uniform1f(UniformUpdateFrequency.PER_TICK, "cloudTime", () -> in().cloudTime());
		uniforms.uniform3d(UniformUpdateFrequency.PER_FRAME, "relativeEyePosition", () -> new Vector3d(in().cameraPosition()).sub(getEyePosition()));
		uniforms.uniform3d(UniformUpdateFrequency.PER_FRAME, "playerLookVector", () -> {
			if (in().cameraEntity() != null && in().cameraEntity().living()) {
				return in().cameraEntity().viewVector();
			} else {
				return ZERO;
			}
		});
		uniforms.uniform3d(UniformUpdateFrequency.PER_FRAME, "playerBodyVector", () -> Objects.requireNonNull(in().cameraEntity()).forward());
		Vector4f zero = new Vector4f(0, 0, 0, 0);
		uniforms.uniform4f(UniformUpdateFrequency.PER_TICK, "lightningBoltPosition", () -> {
			if (in().hasLevel()) {
				Vector3d vec3 = in().lightningBolt(); // VULKROW: the first LightningBolt in entitiesForRendering, at the timer's partial tick
				if (vec3 == null) {
					return zero;
				}
				Vector3d unshiftedCameraPosition = in().cameraPosition();
				return new Vector4f((float) (vec3.x - unshiftedCameraPosition.x), (float) (vec3.y - unshiftedCameraPosition.y), (float) (vec3.z - unshiftedCameraPosition.z), 1);
			} else {
				return zero;
			}
		});
	}

	private static int getCurrentSelectedBlockId() {
		IrisInputs.SelectedBlock hit = in().selectedBlock(); // VULKROW: non-null when the outline renders and a block is hit
		if (in().hasLevel() && hit != null) {
			if (!hit.air() && hit.withinBorder()) {
				return hit.stateId();
			}
		}

		return 0;
	}

	private static Vector3f getCurrentSelectedBlockPos() {
		IrisInputs.SelectedBlock hit = in().selectedBlock();
		if (in().hasLevel() && hit != null) {
			// BlockPos.getCenter() - main camera position
			Vector3d c = in().cameraPosition();
			return new Vector3f((float) (hit.x() + 0.5 - c.x), (float) (hit.y() + 0.5 - c.y), (float) (hit.z() + 0.5 - c.z));
		}

		return new Vector3f(-256.0f);
	}

	private static float getThunderStrength() {
		// Note: Ensure this is in the range of 0 to 1 - some custom servers send out of range values.
		return Math.clamp(0.0F, 1.0F,
			in().thunderLevel(in().tickDelta()));
	}

	/** VULKROW: player == null || !gameMode.getPlayerMode().isSurvival() (SURVIVAL and ADVENTURE are survival) */
	private static boolean notSurvival() {
		String mode = in().gameMode();
		return in().player() == null || mode == null || !(mode.equals("SURVIVAL") || mode.equals("ADVENTURE"));
	}

	private static float getCurrentHealth() {
		if (notSurvival()) {
			return -1;
		}

		return in().player().health() / in().player().maxHealth();
	}

	private static float getCurrentHunger() {
		if (notSurvival()) {
			return -1;
		}

		return in().player().foodLevel() / 20f;
	}

	private static float getCurrentAir() {
		if (notSurvival()) {
			return -1;
		}

		return (float) in().player().air() / (float) in().player().maxAir();
	}

	private static float getCurrentArmor() {
		if (notSurvival()) {
			return -1;
		}

		return in().player().armor() / 50.0f;
	}

	private static float getMaxAir() {
		if (notSurvival()) {
			return -1;
		}

		return in().player().maxAir();
	}

	private static float getMaxHealth() {
		if (notSurvival()) {
			return -1;
		}

		return in().player().maxHealth();
	}


	private static boolean isFirstPersonCamera() {
		// If camera type is not explicitly third-person, assume it's first-person.
		return switch (in().cameraType()) {
			case "THIRD_PERSON_BACK", "THIRD_PERSON_FRONT" -> false;
			default -> true;
		};
	}

	private static boolean isSpectator() {
		return "SPECTATOR".equals(in().gameMode());
	}

	private static Vector3d getEyePosition() {
		Objects.requireNonNull(in().cameraEntity());
		Vector3d pos = in().cameraEntity().eyePosition(); // VULKROW: getEyePosition(tickDelta)
		return new Vector3d(pos.x, pos.y, pos.z);
	}

	public static class WorldInfoUniforms {
		public static void addWorldInfoUniforms(UniformHolder uniforms) {
			// VULKROW: Iris captures Minecraft.level when the pipeline is built (a new pipeline per world); the seam answers
			// for the current level, which is the same level
			// TODO: Use level.dimensionType() coordinates for 1.18!
			uniforms.uniform1i(UniformUpdateFrequency.PER_FRAME, "bedrockLevel", () -> {
				IrisInputs.DimensionInfo level = in().dimensionInfo();
				if (level != null) {
					return level.minY();
				} else {
					return 0;
				}
			});
			uniforms.uniform1f(UniformUpdateFrequency.PER_FRAME, "cloudHeight", () -> {
				IrisInputs.DimensionInfo level = in().dimensionInfo();
				if (level != null) {
					return level.cloudHeight();
				} else {
					return 192.0;
				}
			});

			uniforms.uniform1i(UniformUpdateFrequency.PER_FRAME, "heightLimit", () -> {
				IrisInputs.DimensionInfo level = in().dimensionInfo();
				if (level != null) {
					return level.height();
				} else {
					return 256;
				}
			});
			uniforms.uniform1i(UniformUpdateFrequency.PER_FRAME, "logicalHeightLimit", () -> {
				IrisInputs.DimensionInfo level = in().dimensionInfo();
				if (level != null) {
					return level.logicalHeight();
				} else {
					return 256;
				}
			});
			uniforms.uniform1b(UniformUpdateFrequency.PER_FRAME, "hasCeiling", () -> {
				IrisInputs.DimensionInfo level = in().dimensionInfo();
				if (level != null) {
					return level.hasCeiling();
				} else {
					return false;
				}
			});
			uniforms.uniform1b(UniformUpdateFrequency.PER_FRAME, "hasSkylight", () -> {
				IrisInputs.DimensionInfo level = in().dimensionInfo();
				if (level != null) {
					return level.hasSkyLight();
				} else {
					return true;
				}
			});
			uniforms.uniform1f(UniformUpdateFrequency.PER_FRAME, "ambientLight", () -> {
				IrisInputs.DimensionInfo level = in().dimensionInfo();
				if (level != null) {
					return level.ambientLight();
				} else {
					return 0f;
				}
			});

		}
	}
}
