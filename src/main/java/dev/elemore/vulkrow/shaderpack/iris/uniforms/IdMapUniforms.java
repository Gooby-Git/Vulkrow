// SPDX-License-Identifier: LGPL-3.0-only
// Copyright (c) the Iris contributors (IrisShaders/Iris), LGPL-3.0-only (NOTICE)
// Derived from Iris 12ea3bf1: common/src/main/java/net/irisshaders/iris/uniforms/IdMapUniforms.java
// Modified by Vulkrow contributors (2026-12-03): package moved to dev.elemore.vulkrow.shaderpack.iris; LocalPlayer / ItemStack /
//   IrisItemLightProvider reads through the IrisInputs seam (HeldItem); IdMap -> its item id function; Vulkrow changes marked "VULKROW:"
package dev.elemore.vulkrow.shaderpack.iris.uniforms;

import dev.elemore.vulkrow.shaderpack.iris.IrisInputs;
import dev.elemore.vulkrow.shaderpack.iris.gl.uniform.UniformHolder;
import dev.elemore.vulkrow.shaderpack.iris.gl.uniform.UniformUpdateFrequency;
import dev.elemore.vulkrow.shaderpack.iris.shaderpack.materialmap.NamespacedId;
import org.joml.Vector3f;

import java.util.function.ToIntFunction;

import static dev.elemore.vulkrow.shaderpack.iris.gl.uniform.UniformUpdateFrequency.PER_FRAME;

public final class IdMapUniforms {
	/** VULKROW: IrisItemLightProvider.DEFAULT_LIGHT_COLOR */
	private static final Vector3f DEFAULT_LIGHT_COLOR = new Vector3f(1, 1, 1);

	private IdMapUniforms() {
	}

	// VULKROW: IdMap idMap -> idMap.getItemIdMap() as a function (-1 for unmapped items, IdMap's default return value)
	public static void addIdMapUniforms(FrameUpdateNotifier notifier, UniformHolder uniforms, ToIntFunction<NamespacedId> itemIdMap, boolean isOldHandLight) {
		HeldItemSupplier mainHandSupplier = new HeldItemSupplier(true, itemIdMap, isOldHandLight);
		HeldItemSupplier offHandSupplier = new HeldItemSupplier(false, itemIdMap, false);
		notifier.addListener(mainHandSupplier::update);
		notifier.addListener(offHandSupplier::update);

		uniforms
			.uniform1i(UniformUpdateFrequency.PER_FRAME, "heldItemId", mainHandSupplier::getIntID)
			.uniform1i(UniformUpdateFrequency.PER_FRAME, "heldItemId2", offHandSupplier::getIntID)
			.uniform1i(PER_FRAME, "heldBlockLightValue", mainHandSupplier::getLightValue)
			.uniform1i(PER_FRAME, "heldBlockLightValue2", offHandSupplier::getLightValue)
			.uniform3f(PER_FRAME, "heldBlockLightColor", mainHandSupplier::getLightColor)
			.uniform3f(PER_FRAME, "heldBlockLightColor2", offHandSupplier::getLightColor);
	}

	/**
	 * Provides the currently held item, and it's light value, in the given hand as a uniform. Uses the item.properties ID map to map the item
	 * to an integer, and the old hand light value to map offhand to main hand.
	 */
	private static class HeldItemSupplier {
		private final boolean mainHand; // VULKROW: InteractionHand.MAIN_HAND
		private final ToIntFunction<NamespacedId> itemIdMap;
		private final boolean applyOldHandLight;
		private int intID;
		private int lightValue;
		private Vector3f lightColor;

		HeldItemSupplier(boolean mainHand, ToIntFunction<NamespacedId> itemIdMap, boolean shouldApplyOldHandLight) {
			this.mainHand = mainHand;
			this.itemIdMap = itemIdMap;
			this.applyOldHandLight = shouldApplyOldHandLight && mainHand;
			invalidate(); // VULKROW: Iris starts with intID 0 / null colour until the first frame notification
		}

		private void invalidate() {
			intID = -1;
			lightValue = 0;
			lightColor = DEFAULT_LIGHT_COLOR;
		}

		public void update() {
			if (IrisInputs.current().player() == null) {
				// Not valid when the player doesn't exist
				invalidate();
				return;
			}

			IrisInputs.HeldItem heldStack = IrisInputs.current().heldItem(mainHand);

			if (heldStack == null) {
				invalidate();
				return;
			}

			intID = itemIdMap.applyAsInt(heldStack.id());

			lightValue = heldStack.lightEmission();

			IrisInputs.HeldItem lightProvider = heldStack;
			if (applyOldHandLight) {
				lightProvider = applyOldHandLighting(lightProvider);
			}

			lightColor = lightProvider.lightColor();
		}

		private IrisInputs.HeldItem applyOldHandLighting(IrisInputs.HeldItem existing) {
			IrisInputs.HeldItem offHandStack = IrisInputs.current().heldItem(false);

			if (offHandStack == null) {
				return existing;
			}

			int newEmission = offHandStack.lightEmission();

			if (lightValue < newEmission) {
				lightValue = newEmission;
				return offHandStack;
			}

			return existing;
		}

		public int getIntID() {
			return intID;
		}

		public int getLightValue() {
			return lightValue;
		}

		public Vector3f getLightColor() {
			return lightColor;
		}
	}
}
