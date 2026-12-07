// SPDX-License-Identifier: LGPL-3.0-only
// Copyright (c) the Iris contributors (IrisShaders/Iris)
// Derived from Iris (LGPL-3.0-only), branch 1.21.1 commit 12ea3bf1: common/src/main/java/net/irisshaders/iris/pathways/
//   HorizonRenderer.java (octagonal prism between the sky planes y = -16 and y = 16, radius min(render distance, 256),
//   top and bottom planes of radius 384 in 64-block quads, counter-clockwise winding) and the call site in
//   pipeline/IrisRenderingPipeline.java (beginLevelRendering: phase SKY, shader colour = fog colour, depth mask off,
//   only when the pack's "sky" directive is on and the dimension's sky is NORMAL or it has sky light).
// Modified by Vulkrow contributors (2026-11-30): geometry as a plain float array (offline-testable), drawn through
// Vulkrow's world pass (the position shader is substituted by the pack's gbuffers_skybasic) at WorldRenderEvents.START.
package dev.elemore.vulkrow.shaderpack.runtime;

/**
 * Iris' sky horizon. Vanilla leaves the band between its sky disc (y = 16, radius 512: its rim is 1.8 degrees
 * ABOVE the horizon) and the end of the terrain to the clear colour; under Iris every pack's gbuffers_skybasic paints that
 * band because Iris draws this prism first. Without it Complementary showed a flat fog-coloured stripe just under the
 * horizon (noon over the sea: the "darker horizon band", V by capture: those pixels were exactly the fogColor uniform).
 */
public final class PackHorizon {
    private PackHorizon() {}

    /** Iris: the sky planes the prism spans */
    static final float TOP = 16.0F, BOTTOM = -16.0F;
    private static final float COS_22_5 = (float) Math.cos(Math.toRadians(22.5)), SIN_22_5 = (float) Math.sin(Math.toRadians(22.5));

    /**
     * Quad vertices (x, y, z per vertex, 4 vertices per quad, counter-clockwise seen from inside / from the camera) for a
     * render distance in chunks, in Iris' order: 8 prism walls, top plane, bottom plane.
     */
    public static float[] quads(int renderDistanceChunks) {
        int radius = Math.min(renderDistanceChunks * 16, 256); // Iris: larger prisms break packs that modify the vanilla sky
        int planeCells = 0;
        for (int x = -384; x <= 384; x += 64)
            for (int z = -384; z <= 384; z += 64)
                planeCells++;
        float[] v = new float[(8 + 2 * planeCells) * 12];
        int[] n = {0};
        float adj = radius * COS_22_5, opp = radius * SIN_22_5;
        half(v, n, adj, opp, false);
        half(v, n, adj, opp, true);
        for (int x = -384; x <= 384; x += 64)
            for (int z = -384; z <= 384; z += 64) { // top plane (winding reversed from the bottom one)
                put(v, n, x + 64, TOP, z);
                put(v, n, x + 64, TOP, z + 64);
                put(v, n, x, TOP, z + 64);
                put(v, n, x, TOP, z);
            }
        for (int x = -384; x <= 384; x += 64)
            for (int z = -384; z <= 384; z += 64) { // bottom plane
                put(v, n, x + 64, BOTTOM, z);
                put(v, n, x, BOTTOM, z);
                put(v, n, x, BOTTOM, z + 64);
                put(v, n, x + 64, BOTTOM, z + 64);
            }
        return v;
    }

    private static void half(float[] v, int[] n, float adjacent, float opposite, boolean invert) {
        if (invert) {
            adjacent = -adjacent;
            opposite = -opposite;
        }
        wall(v, n, adjacent, -opposite, opposite, -adjacent); // +X,-Z
        wall(v, n, adjacent, opposite, adjacent, -opposite); // +X
        wall(v, n, opposite, adjacent, adjacent, opposite); // +X,+Z
        wall(v, n, -opposite, adjacent, opposite, adjacent); // +Z
    }

    private static void wall(float[] v, int[] n, float x1, float z1, float x2, float z2) {
        put(v, n, x1, BOTTOM, z1);
        put(v, n, x1, TOP, z1);
        put(v, n, x2, TOP, z2);
        put(v, n, x2, BOTTOM, z2);
    }

    private static void put(float[] v, int[] n, float x, float y, float z) {
        v[n[0]++] = x;
        v[n[0]++] = y;
        v[n[0]++] = z;
    }

    // ------------------------------------------------------------------------------------------------ game side

    private static com.mojang.blaze3d.vertex.VertexBuffer buffer;
    private static int builtFor = -1;

    /**
     * Draws the prism with the vanilla position shader, as Iris does at the start of level rendering: the world pass
     * substitutes the pack's gbuffers_skybasic (render stage SKY: no vertex colour, before the sun). {@code view} /
     * {@code projection}: the matrices vanilla's renderSky gets this frame (Fabric's positionMatrix / projectionMatrix).
     */
    static void draw(org.joml.Matrix4fc view, org.joml.Matrix4fc projection, float[] fogColour) {
        var mc = net.minecraft.client.Minecraft.getInstance();
        int rd = mc.options.getEffectiveRenderDistance();
        if (buffer == null || builtFor != rd) {
            if (buffer != null)
                buffer.close();
            float[] q = quads(rd);
            var bb = com.mojang.blaze3d.vertex.Tesselator.getInstance().begin(com.mojang.blaze3d.vertex.VertexFormat.Mode.QUADS,
                    com.mojang.blaze3d.vertex.DefaultVertexFormat.POSITION);
            for (int i = 0; i < q.length; i += 3)
                bb.addVertex(q[i], q[i + 1], q[i + 2]);
            buffer = new com.mojang.blaze3d.vertex.VertexBuffer(com.mojang.blaze3d.vertex.VertexBuffer.Usage.STATIC);
            buffer.bind();
            buffer.upload(bb.buildOrThrow());
            com.mojang.blaze3d.vertex.VertexBuffer.unbind();
            builtFor = rd;
        }
        net.minecraft.client.renderer.ShaderInstance shader = net.minecraft.client.renderer.GameRenderer.getPositionShader();
        if (shader == null)
            return;
        com.mojang.blaze3d.systems.RenderSystem.depthMask(false);
        com.mojang.blaze3d.systems.RenderSystem.disableCull(); // inside faces only matter; the prism writes no depth
        com.mojang.blaze3d.systems.RenderSystem.setShaderColor(fogColour[0], fogColour[1], fogColour[2], 1.0F);
        try {
            buffer.bind();
            buffer.drawWithShader(new org.joml.Matrix4f(view), new org.joml.Matrix4f(projection), shader);
            com.mojang.blaze3d.vertex.VertexBuffer.unbind();
        } finally {
            com.mojang.blaze3d.systems.RenderSystem.setShaderColor(1.0F, 1.0F, 1.0F, 1.0F);
            com.mojang.blaze3d.systems.RenderSystem.enableCull();
            com.mojang.blaze3d.systems.RenderSystem.depthMask(true);
        }
    }

    /** world unload / pack off: the GPU buffer goes (rebuilt on the next draw) */
    static void close() {
        if (!com.mojang.blaze3d.systems.RenderSystem.isOnRenderThread()) { // pack switches may run on the caller thread
            com.mojang.blaze3d.systems.RenderSystem.recordRenderCall(PackHorizon::close);
            return;
        }
        if (buffer != null) {
            buffer.close();
            buffer = null;
        }
        builtFor = -1;
    }
}
