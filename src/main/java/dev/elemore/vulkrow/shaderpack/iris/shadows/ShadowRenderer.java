// SPDX-License-Identifier: LGPL-3.0-only
// Copyright (c) the Iris contributors (IrisShaders/Iris), LGPL-3.0-only (NOTICE)
// Derived from Iris 12ea3bf1: common/src/main/java/net/irisshaders/iris/shadows/ShadowRenderer.java
// Modified by Vulkrow contributors (2026-12-03): package moved to dev.elemore.vulkrow.shaderpack.iris; only the static
//   shadow camera helpers (createShadowModelView, getSkyAngle, getSunAngle, getShadowAngle), level / camera reads through
//   the IrisInputs seam; the culling decision of createShadowFrustum (which culler, box distances, the info
//   strings) and the caster switches of the constructor / renderShadows as data (Frustum, Casters), frustum objects and
//   the GL render path not ported (Vulkrow's ShadowCull tests sections, Vulkrow's executor draws the shadow pass); Vulkrow changes
//   marked "VULKROW:"
package dev.elemore.vulkrow.shaderpack.iris.shadows;

import com.mojang.blaze3d.vertex.PoseStack;
import dev.elemore.vulkrow.shaderpack.iris.IrisInputs;
import dev.elemore.vulkrow.shaderpack.iris.shaderpack.properties.ShadowCullState;
import dev.elemore.vulkrow.shaderpack.iris.uniforms.CelestialUniforms;
import org.joml.Vector3d;

public final class ShadowRenderer {
	private ShadowRenderer() {
		// VULKROW: statics only
	}

	public static PoseStack createShadowModelView(float sunPathRotation, float intervalSize, float nearPlane, float farPlane) {
		// Determine the camera position
		Vector3d cameraPos = IrisInputs.current().cameraPosition(); // VULKROW: CameraUniforms.getUnshiftedCameraPosition

		double cameraX = cameraPos.x;
		double cameraY = cameraPos.y;
		double cameraZ = cameraPos.z;

		// Set up our modelview matrix stack
		PoseStack modelView = new PoseStack();
		ShadowMatrices.createModelViewMatrix(modelView, getShadowAngle(), intervalSize, sunPathRotation, cameraX, cameraY, cameraZ, nearPlane, farPlane);

		return modelView;
	}

	private static float getSkyAngle() {
		IrisInputs in = IrisInputs.current(); // VULKROW: getLevel().getTimeOfDay(CapturedRenderingState tickDelta)
		return in.timeOfDay(in.tickDelta());
	}

	private static float getSunAngle() {
		float skyAngle = getSkyAngle();

		if (skyAngle < 0.75F) {
			return skyAngle + 0.25F;
		} else {
			return skyAngle - 0.75F;
		}
	}

	private static float getShadowAngle() {
		float shadowAngle = getSunAngle();

		if (!CelestialUniforms.isDay()) {
			shadowAngle -= 0.5F;
		}

		return shadowAngle;
	}

	// ------------------------------------------------------------------------------------- (d): culling + casters

	/** VULKROW: the frustum createShadowFrustum builds, as data. box / distanceBox: BoxCuller half extents, -1 = none */
	public enum FrustumKind { NON_CULLING, BOX, ADVANCED, SAFE_ZONE }

	public record Frustum(FrustumKind kind, double box, double distanceBox, String distanceInfo, String cullingInfo) {
	}

	/** VULKROW: ShaderProperties' "shadow.culling" switch (null / unknown value = DEFAULT) */
	public static ShadowCullState cullingState(String value) {
		if (value == null) return ShadowCullState.DEFAULT;
		return switch (value.trim()) {
			case "false" -> ShadowCullState.DISTANCE;
			case "true" -> ShadowCullState.ADVANCED;
			case "reversed" -> ShadowCullState.REVERSED;
			default -> ShadowCullState.DEFAULT;
		};
	}

	/**
	 * createShadowFrustum's decision. VULKROW: Minecraft's effective render distance and IrisVideoSettings.shadowDistance are
	 * parameters; "capped by normal render distance" without the local / server wording.
	 *
	 * @param packCullingState    PackShadowDirectives.getCullingState(), DEFAULT when the pack has no shadow program
	 * @param packHasVoxelization the shadow program has a geometry stage
	 */
	public static Frustum createShadowFrustum(ShadowCullState packCullingState, boolean packHasVoxelization, float halfPlaneLength,
											  float voxelDistance, float renderMultiplier, int effectiveRenderDistance, int userShadowDistance) {
		// TODO: Cull entities / block entities with Advanced Frustum Culling even if voxelization is detected.
		String distanceInfo;
		String cullingInfo;
		if ((packCullingState == ShadowCullState.DEFAULT && packHasVoxelization) || packCullingState == ShadowCullState.DISTANCE) {
			double distance = halfPlaneLength * renderMultiplier;

			String reason;

			if (packCullingState == ShadowCullState.DISTANCE) {
				reason = "(set by shader pack)";
			} else /*if (packHasVoxelization)*/ {
				reason = "(voxelization detected)";
			}

			if (distance <= 0 || distance > effectiveRenderDistance * 16) {
				distanceInfo = "render distance = " + effectiveRenderDistance * 16 + " blocks (capped by normal render distance)";
				cullingInfo = "disabled " + reason;
				return new Frustum(FrustumKind.NON_CULLING, -1, -1, distanceInfo, cullingInfo);
			} else {
				distanceInfo = distance + " blocks (set by shader pack)";
				cullingInfo = "distance only " + reason;
				return new Frustum(FrustumKind.BOX, distance, -1, distanceInfo, cullingInfo);
			}
		} else {
			double boxCuller;

			boolean isReversed = packCullingState == ShadowCullState.REVERSED;

			// Assume render multiplier is meant to be 1 if reversed culling is on
			if (isReversed && renderMultiplier < 0) renderMultiplier = 1.0f;

			double distance = (isReversed ? voxelDistance : halfPlaneLength) * renderMultiplier;
			String setter = "(set by shader pack)";

			if (renderMultiplier < 0) {
				distance = userShadowDistance * 16;
				setter = "(set by user)";
			}

			if (distance >= effectiveRenderDistance * 16 && !isReversed) {
				distanceInfo = "render distance = " + effectiveRenderDistance * 16 + " blocks (capped by normal render distance)";
				boxCuller = -1;
			} else {
				distanceInfo = distance + " blocks " + setter;

				// VULKROW: Iris sets a CullEverythingFrustum here for distance 0 and then still returns the advanced frustum
				// with a box of 0 below; the box of 0 is what renders
				boxCuller = distance;
			}

			cullingInfo = (isReversed ? "Safe Zone" : "Advanced") + " Frustum Culling enabled";

			if (isReversed) {
				return new Frustum(FrustumKind.SAFE_ZONE, boxCuller, halfPlaneLength * renderMultiplier, distanceInfo, cullingInfo);
			} else {
				return new Frustum(FrustumKind.ADVANCED, boxCuller, -1, distanceInfo, cullingInfo);
			}
		}
	}

	/** setupShadowViewport / renderShadows: the entity frustum's render multiplier, NaN when entities reuse the terrain frustum */
	public static float entityRenderMultiplier(float renderDistanceMultiplier, float entityShadowDistanceMultiplier) {
		if (entityShadowDistanceMultiplier == 1.0F || entityShadowDistanceMultiplier < 0.0F) {
			return Float.NaN;
		}
		return renderDistanceMultiplier * entityShadowDistanceMultiplier;
	}

	/** VULKROW: which casters renderShadows draws, from the constructor's shouldRender* fields */
	public enum EntityCasters { ALL, PLAYER_ONLY, NONE }

	public enum BlockEntityCasters { ALL, LIGHTS_ONLY, NONE }

	public record Casters(boolean terrain, boolean translucent, EntityCasters entities, BlockEntityCasters blockEntities) {
		/** PackShadowDirectives' defaults for unset switches: terrain, translucent, entities, block entities on; player, light block entities off */
		public static Casters of(Boolean shadowTerrain, Boolean shadowTranslucent, Boolean shadowEntities, Boolean shadowPlayer,
								 Boolean shadowBlockEntities, Boolean shadowLightBlockEntities) {
			boolean shouldRenderEntities = shadowEntities == null || shadowEntities;
			boolean shouldRenderPlayer = shadowPlayer != null && shadowPlayer;
			boolean shouldRenderBlockEntities = shadowBlockEntities == null || shadowBlockEntities;
			boolean shouldRenderLightBlockEntities = shadowLightBlockEntities != null && shadowLightBlockEntities;
			EntityCasters e = shouldRenderEntities ? EntityCasters.ALL : shouldRenderPlayer ? EntityCasters.PLAYER_ONLY : EntityCasters.NONE;
			BlockEntityCasters b = shouldRenderBlockEntities ? BlockEntityCasters.ALL : shouldRenderLightBlockEntities ? BlockEntityCasters.LIGHTS_ONLY : BlockEntityCasters.NONE;
			return new Casters(shadowTerrain == null || shadowTerrain, shadowTranslucent == null || shadowTranslucent, e, b);
		}

		public static Casters of(dev.elemore.vulkrow.shaderpack.iris.shaderpack.properties.PackShadowDirectives d) {
			return of(d.shouldRenderTerrain(), d.shouldRenderTranslucent(), d.shouldRenderEntities(), d.shouldRenderPlayer(),
					d.shouldRenderBlockEntities(), d.shouldRenderLightBlockEntities());
		}
	}
}
