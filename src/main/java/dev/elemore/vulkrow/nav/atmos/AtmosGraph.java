// SPDX-License-Identifier: LGPL-3.0-only
// Copyright (C) 2026 the Vulkrow authors.

package dev.elemore.vulkrow.nav.atmos;

import dev.elemore.vulkrow.frame.Access;
import dev.elemore.vulkrow.frame.Pass;
import dev.elemore.vulkrow.frame.RenderGraph;
import dev.elemore.vulkrow.frame.Resource;

import static org.lwjgl.vulkan.VK10.*;

/**
 * the No-RT atmosphere (the one api-4 draw, deferred.AtmosFrame -> {@link AtmosApply}) as render-graph
 * passes (pure declarations; bodies in {@link AtmosChain}):
 * <ol>
 *   <li>{@value #MARCH} (compute, half render res, WIDE): per half-res texel the model at render pixel 2h (light shafts
 *       through the shadow maps, coloured light fog from the light volume, mountain fog + haze, Nether / End haze, fog wall)
 *       -> {@code atmos.half} RGBA16F (rgb in-scattered light L, display-referred; a transmittance T);</li>
 *   <li>{@value #UP} (compute, render res, WIDE): joint bilateral upsample by view distance (as shadow.up) -> {@code atmos}
 *       RGBA16F;</li>
 *   <li>{@value #APPLY} (raster, full screen over the scene colour): premultiplied OVER with src = (L, 1 - T), so the scene
 *       becomes L + scene x T exactly as AtmosApply's Blend.UNDER draw.</li>
 * </ol>
 * L stays in the space AtmosApply blends in (the RGBA8 display-referred scene) until HDR {@code world.color} exists.
 */
public final class AtmosGraph {
    private AtmosGraph() {}

    public static final String MARCH = "atmos.march", UP = "atmos.up", APPLY = "atmos.apply";

    /**
     * {@code scene}: the colour the atmosphere is blended onto (RGBA8 display-referred today); {@code depth}: the scene depth
     * at the atmosphere's slot (a depth format or R32_SFLOAT, render res; the sky is the far plane); {@code maps}: the No-RT
     * shadow maps (ShadowGraph.Handles.in().maps(), 1..4) or null = no light shafts; {@code volume} / {@code tags}: the
     * light volume buffers (required: LightGraph needs them too; the light fog strength may still be 0); {@code sky}: the sky
     * octahedral map (SkyChain) or null = flat fog colour; {@code half} / {@code out}: RGBA16F images to write instead of the
     * declared transients (harness readback) or null.
     */
    public record Inputs(Resource scene, Resource depth, Resource[] maps, Resource volume, Resource tags, Resource sky, Resource half,
                         Resource out) {
        public boolean shafts() {
            return maps != null && maps.length > 0;
        }
    }

    public record Handles(Inputs in, Resource half, Resource atmos, Pass march, Pass up, Pass apply) {}

    static Access sampled(Resource r) {
        return r.depthFormat() ? Access.SAMPLED_DEPTH_COMPUTE : Access.SAMPLED_COMPUTE;
    }

    public static Handles declare(RenderGraph g, Inputs in) {
        if (in.volume() == null || in.tags() == null) throw new IllegalArgumentException("atmosphere: the light volume buffers are required");
        if (in.shafts() && in.maps().length > 4) throw new IllegalArgumentException("atmosphere: " + in.maps().length + " shadow maps");
        Resource half = in.half() != null ? in.half() : g.transientImage("atmos.half", VK_FORMAT_R16G16B16A16_SFLOAT, Resource.Size.HALF);
        Resource atmos = in.out() != null ? in.out() : g.transientImage("atmos", VK_FORMAT_R16G16B16A16_SFLOAT, Resource.Size.FULL);
        Pass march = g.compute(MARCH).use(in.depth(), sampled(in.depth()));
        if (in.shafts()) for (Resource m : in.maps()) march.use(m, sampled(m));
        if (in.sky() != null) march.use(in.sky(), Access.SAMPLED_COMPUTE);
        march.use(in.volume(), Access.BUFFER_READ_COMPUTE).use(in.tags(), Access.BUFFER_READ_COMPUTE).use(half, Access.STORAGE_WRITE_COMPUTE);
        Pass up = g.compute(UP).use(in.depth(), sampled(in.depth())).use(half, Access.SAMPLED_COMPUTE).use(atmos, Access.STORAGE_WRITE_COMPUTE);
        Pass apply = g.raster(APPLY).use(atmos, Access.SAMPLED_FRAGMENT).use(in.scene(), Access.COLOR_LOAD);
        return new Handles(in, half, atmos, march, up, apply);
    }
}
