// SPDX-License-Identifier: LGPL-3.0-only
// Copyright (c) the Iris contributors (IrisShaders/Iris), LGPL-3.0-only (NOTICE)
// Derived from Iris 12ea3bf1: common/src/main/java/net/irisshaders/iris/uniforms/CommonUniforms.java
// Modified by Vulkrow contributors (2026-12-03): package moved to dev.elemore.vulkrow.shaderpack.iris; Minecraft /
//   CapturedRenderingState reads go through the IrisInputs seam; PackDirectives -> IrisInputs.Directives; the GL-state
//   dynamic uniforms (atlasSize, gtextureSize, blendFunc, renderStage, entityId) and DH / camera uniforms stay with Vulkrow's
//   executor and CameraShift; Vulkrow changes marked "VULKROW:"
package dev.elemore.vulkrow.shaderpack.iris.uniforms;

import dev.elemore.vulkrow.shaderpack.iris.IrisInputs;
import dev.elemore.vulkrow.shaderpack.iris.gl.state.FogMode;
import dev.elemore.vulkrow.shaderpack.iris.gl.uniform.DynamicUniformHolder;
import dev.elemore.vulkrow.shaderpack.iris.gl.uniform.UniformHolder;
import dev.elemore.vulkrow.shaderpack.iris.uniforms.transforms.SmoothedFloat;
import dev.elemore.vulkrow.shaderpack.iris.uniforms.transforms.SmoothedVec2f;
import org.joml.Math;
import org.joml.Vector2f;
import org.joml.Vector2i;
import org.joml.Vector3d;
import org.joml.Vector4f;
import org.joml.Vector4i;

import java.util.function.ToIntFunction;

import static dev.elemore.vulkrow.shaderpack.iris.gl.uniform.UniformUpdateFrequency.ONCE;
import static dev.elemore.vulkrow.shaderpack.iris.gl.uniform.UniformUpdateFrequency.PER_FRAME;
import static dev.elemore.vulkrow.shaderpack.iris.gl.uniform.UniformUpdateFrequency.PER_TICK;

public final class CommonUniforms {
	// VULKROW: no Minecraft client field; every read is IrisInputs.current()
	private static final Vector2i ZERO_VECTOR_2i = new Vector2i();
	private static final Vector4i ZERO_VECTOR_4i = new Vector4i(0, 0, 0, 0);
	private static final Vector3d ZERO_VECTOR_3d = new Vector3d();

	private CommonUniforms() {
		// no construction allowed
	}

	private static IrisInputs in() { // VULKROW: input seam
		return IrisInputs.current();
	}

	// Needs to use a LocationalUniformHolder as we need it for the common uniforms
	public static void addDynamicUniforms(DynamicUniformHolder uniforms, FogMode fogMode) {
		// VULKROW: ExternallyManagedUniforms only names uniforms for GL; IrisInternalUniforms (iris_Fog*) is Vulkrow's per-draw state
		FogUniforms.addFogUniforms(uniforms, fogMode);
		// VULKROW: entityId, atlasSize, gtextureSize, blendFunc and renderStage depend on the draw's GL state in Iris; Vulkrow's
		// FrameExecutor supplies them per draw (gPer) and GameInputs supplies atlasSize / gtextureSize for the frame.
	}

	// VULKROW: idMap -> the pack's item id function (IdMap.getItemIdMap), directives -> IrisInputs.Directives
	public static void addCommonUniforms(DynamicUniformHolder uniforms, ToIntFunction<dev.elemore.vulkrow.shaderpack.iris.shaderpack.materialmap.NamespacedId> itemIds, IrisInputs.Directives directives, FrameUpdateNotifier updateNotifier, FogMode fogMode) {
		CommonUniforms.addNonDynamicUniforms(uniforms, itemIds, directives, updateNotifier);
		CommonUniforms.addDynamicUniforms(uniforms, fogMode);
	}

	public static void addNonDynamicUniforms(UniformHolder uniforms, ToIntFunction<dev.elemore.vulkrow.shaderpack.iris.shaderpack.materialmap.NamespacedId> itemIds, IrisInputs.Directives directives, FrameUpdateNotifier updateNotifier) {
		// VULKROW: CameraUniforms (cameraPosition*, eyeAltitude, near, far, ...) stay Vulkrow's (runtime CameraShift, Iris-derived)
		ViewportUniforms.addViewportUniforms(uniforms);
		WorldTimeUniforms.addWorldTimeUniforms(uniforms);
		SystemTimeUniforms.addSystemTimeUniforms(uniforms);
		BiomeUniforms.addBiomeUniforms(uniforms);
		new CelestialUniforms(directives.getSunPathRotation()).addCelestialUniforms(uniforms);
		IrisExclusiveUniforms.addIrisExclusiveUniforms(uniforms);
		IrisTimeUniforms.addTimeUniforms(uniforms);
		MatrixUniforms.addMatrixUniforms(uniforms, directives);
		IdMapUniforms.addIdMapUniforms(updateNotifier, uniforms, itemIds, directives.isOldHandLight());
		CommonUniforms.generalCommonUniforms(uniforms, updateNotifier, directives);
	}

	public static void generalCommonUniforms(UniformHolder uniforms, FrameUpdateNotifier updateNotifier, IrisInputs.Directives directives) {
		// VULKROW: ExternallyManagedUniforms.addExternallyManagedUniforms117 only declares GL-managed names (no values)

		SmoothedVec2f eyeBrightnessSmooth = new SmoothedVec2f(directives.getEyeBrightnessHalfLife(), directives.getEyeBrightnessHalfLife(), CommonUniforms::getEyeBrightness, updateNotifier);

		uniforms
			.uniform1b(PER_FRAME, "hideGUI", () -> in().hideGui())
			.uniform1b(PER_FRAME, "isRightHanded", () -> in().rightHanded())
			.uniform1i(PER_FRAME, "isEyeInWater", CommonUniforms::isEyeInWater)
			.uniform1f(PER_FRAME, "blindness", CommonUniforms::getBlindness)
			.uniform1f(PER_FRAME, "darknessFactor", CommonUniforms::getDarknessFactor)
			.uniform1f(PER_FRAME, "darknessLightFactor", () -> in().darknessLightFactor())
			.uniform1f(PER_FRAME, "nightVision", CommonUniforms::getNightVision)
			.uniform1b(PER_FRAME, "is_sneaking", CommonUniforms::isSneaking)
			.uniform1b(PER_FRAME, "is_sprinting", CommonUniforms::isSprinting)
			.uniform1b(PER_FRAME, "is_hurt", CommonUniforms::isHurt)
			.uniform1b(PER_FRAME, "is_invisible", CommonUniforms::isInvisible)
			.uniform1b(PER_FRAME, "is_burning", CommonUniforms::isBurning)
			.uniform1b(PER_FRAME, "is_on_ground", CommonUniforms::isOnGround)
			// TODO: Do we need to clamp this to avoid fullbright breaking shaders? Or should shaders be able to detect
			//       that the player is trying to turn on fullbright?
			.uniform1f(PER_FRAME, "screenBrightness", () -> in().gamma())
			// just a dummy value for shaders where entityColor isn't supplied through a vertex attribute (and thus is
			// not available) - suppresses warnings. See AttributeShaderTransformer for the actual entityColor code.
			.uniform4f(ONCE, "entityColor", () -> new Vector4f(0, 0, 0, 0))
			.uniform1i(ONCE, "blockEntityId", () -> -1)
			.uniform1i(ONCE, "currentRenderedItemId", () -> -1)
			.uniform1f(ONCE, "pi", () -> Math.PI)
			.uniform1f(PER_TICK, "playerMood", CommonUniforms::getPlayerMood)
			.uniform1f(PER_TICK, "constantMood", CommonUniforms::getConstantMood)
			.uniform2i(PER_FRAME, "eyeBrightness", CommonUniforms::getEyeBrightness)
			.uniform2i(PER_FRAME, "eyeBrightnessSmooth", () -> {
				Vector2f smoothed = eyeBrightnessSmooth.get();
				return new Vector2i((int) smoothed.x(), (int) smoothed.y());
			})
			.uniform1f(PER_TICK, "rainStrength", CommonUniforms::getRainStrength)
			.uniform1f(PER_TICK, "wetness", new SmoothedFloat(directives.getWetnessHalfLife(), directives.getDrynessHalfLife(), CommonUniforms::getRainStrength, updateNotifier))
			.uniform3d(PER_FRAME, "skyColor", CommonUniforms::getSkyColor);
		// VULKROW: dhFarPlane / dhNearPlane / dhRenderDistance come from Vulkrow's LOD session (PackLod.frameUniforms), which
		// stands in for DHCompat
	}

	private static boolean isOnGround() {
		return in().player() != null && in().player().onGround();
	}

	private static boolean isHurt() {
		if (in().player() != null) {
			return in().player().hurtTime() > 0; // Do not use isHurt, that's not what we want!
		} else {
			return false;
		}
	}

	private static boolean isInvisible() {
		if (in().player() != null) {
			return in().player().invisible();
		} else {
			return false;
		}
	}

	private static boolean isBurning() {
		if (in().player() != null) {
			return in().player().onFire();
		} else {
			return false;
		}
	}

	private static boolean isSneaking() {
		if (in().player() != null) {
			return in().player().crouching();
		} else {
			return false;
		}
	}

	private static boolean isSprinting() {
		if (in().player() != null) {
			return in().player().sprinting();
		} else {
			return false;
		}
	}

	private static Vector3d getSkyColor() {
		if (!in().hasLevel() || in().cameraEntity() == null) {
			return ZERO_VECTOR_3d;
		}

		return in().skyColor(in().cameraEntity().position(), in().tickDelta());
	}

	static float getBlindness() {
		IrisInputs.CameraEntity cameraEntity = in().cameraEntity();

		if (cameraEntity != null && cameraEntity.living()) {
			IrisInputs.Effect blindness = cameraEntity.blindness();

			if (blindness != null) {
				// Guessing that this is what OF uses, based on how vanilla calculates the fog value in FogRenderer
				// TODO: Add this to ShaderDoc
				if (blindness.infinite()) {
					return 1.0f;
				} else {
					return Math.clamp(0.0F, 1.0F, blindness.duration() / 20.0F);
				}
			}
		}

		return 0.0F;
	}

	static float getDarknessFactor() {
		IrisInputs.CameraEntity cameraEntity = in().cameraEntity();

		if (cameraEntity != null && cameraEntity.living()) {
			IrisInputs.Effect darkness = cameraEntity.darkness();

			if (darkness != null) {
				return darkness.blendFactor();
			}
		}

		return 0.0F;
	}

	private static float getPlayerMood() {
		if (in().cameraEntity() == null || !in().cameraEntity().localPlayer()) {
			return 0.0F;
		}

		// This should always be 0 to 1 anyways but just making sure
		return Math.clamp(0.0F, 1.0F, in().cameraEntity().mood());
	}

	private static float getConstantMood() {
		if (in().cameraEntity() == null || !in().cameraEntity().localPlayer()) {
			return 0.0F;
		}

		// This should always be 0 to 1 anyways but just making sure
		return Math.clamp(0.0F, 1.0F, in().cameraEntity().constantMood());
	}

	static float getRainStrength() {
		if (!in().hasLevel()) {
			return 0f;
		}

		// Note: Ensure this is in the range of 0 to 1 - some custom servers send out of range values.
		return Math.clamp(0.0F, 1.0F,
			in().rainLevel(in().tickDelta()));
	}

	private static Vector2i getEyeBrightness() {
		if (in().cameraEntity() == null || !in().hasLevel()) {
			return ZERO_VECTOR_2i;
		}

		Vector3d feet = in().cameraEntity().position();
		Vector3d eyes = new Vector3d(feet.x, in().cameraEntity().eyePosition().y, feet.z); // VULKROW: getEyeY() is the eye position's y
		// BlockPos.containing: floor of each coordinate
		int[] light = in().lightAt((int) java.lang.Math.floor(eyes.x), (int) java.lang.Math.floor(eyes.y), (int) java.lang.Math.floor(eyes.z));

		int blockLight = light[0];
		int skyLight = light[1];

		return new Vector2i(blockLight * 16, skyLight * 16);
	}

	private static float getNightVision() {
		IrisInputs.CameraEntity cameraEntity = in().cameraEntity();

		if (cameraEntity != null && cameraEntity.living()) {
			// VULKROW: GameRenderer.getNightVisionScale(livingEntity, tickDelta), 0 without the effect (Iris's mixin makes the
			// call safe for entities without it)
			float nightVisionStrength = cameraEntity.nightVisionScale();

			if (nightVisionStrength > 0) {
				// Just protecting against potential weird mod behavior
				return Math.clamp(0.0F, 1.0F, nightVisionStrength);
			}
		}

		// Conduit power gives the player a sort-of night vision effect when underwater.
		// This lets existing shaderpacks be compatible with conduit power automatically.
		//
		// Yes, this should be the player entity, to match LightTexture.
		if (in().player() != null && in().player().conduitPower()) {
			float underwaterVisibility = in().player().waterVision();

			if (underwaterVisibility > 0.0f) {
				// Just protecting against potential weird mod behavior
				return Math.clamp(0.0F, 1.0F, underwaterVisibility);
			}
		}

		return 0.0F;
	}

	static int isEyeInWater() {
		// Note: With certain utility / cheat mods, this method will return air even when the player is submerged when
		// the "No Overlay" feature is enabled.
		//
		// I'm not sure what the best way to deal with this is, but the current approach seems to be an acceptable one -
		// after all, disabling the overlay results in the intended effect of it not really looking like you're
		// underwater on most shaderpacks. For now, I will leave this as-is, but it is something to keep in mind.
		String submersionType = in().fluidInCamera(); // VULKROW: FogType name

		if (submersionType.equals("WATER")) {
			return 1;
		} else if (submersionType.equals("LAVA")) {
			return 2;
		} else if (submersionType.equals("POWDER_SNOW")) {
			return 3;
		} else {
			return 0;
		}
	}
}
