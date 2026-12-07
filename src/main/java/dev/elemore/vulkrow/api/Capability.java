package dev.elemore.vulkrow.api;

/**
 * What this Vulkrow build actually does, as returned by {@link VulkrowApi#capabilities()}. A hook that exists but has no
 * effect yet (for example a held-light provider on the RASTER path) is NOT listed. Constants are only ever appended.
 */
public enum Capability {
    /** {@link VulkrowApi#isSectionVisible} / {@link VulkrowApi#isBoxVisible} answer from the real frustum + occlusion graph. */
    SECTION_VISIBILITY,
    /** {@link VulkrowApi#registerFaceCullVeto} is consulted by the chunk mesher. */
    FACE_CULL_VETO,
    /** Built-in leaf interior culling ({@link VulkrowApi#cullLeafFace}) is available. */
    LEAF_CULLING,
    /** A shader pack can be loaded ({@link VulkrowApi#isShaderPackInUse} may become true). Phase 3. */
    SHADER_PACKS,
    /** A shadow pass exists and {@link VulkrowApi#isRenderingShadowPass} may become true. Phase 3. */
    SHADOW_PASS,
    /** Registered {@link HeldLightProvider}s change the picture. PACK / RT paths only. */
    HELD_LIGHT,

    // ---- api 3
    /** {@link VulkrowFrame#addHook} stages are dispatched. */
    FRAME_HOOKS,
    /** {@link VulkrowSky} cloud suppression / cloud and weather overrides are consulted. */
    SKY_HOOKS,
    /** {@link VulkrowDraw} immediate geometry with declared pipelines. */
    IMMEDIATE_DRAW,
    /** {@link VulkrowShaders#compile} (GLSL 450 / SPIR-V). */
    OWNER_SHADERS,
    /** {@link VulkrowTextures#createDynamic}. */
    DYNAMIC_TEXTURES,
    /** {@link VulkrowTargets}. Not before Phase 2/9. */
    RENDER_TARGETS,
    /** {@link VulkrowBuffers}. Not before Phase 2/9. */
    GPU_BUFFERS,
    /** Sparse (partially resident) buffers. Not before Phase 9. */
    SPARSE_BUFFERS,
    /** Buffer device addresses. Not before Phase 9. */
    DEVICE_ADDRESS,
    /** {@link VulkrowCompute}. Not before Phase 2/9. */
    COMPUTE,
    /** {@link VulkrowDraw#multiDrawIndirectCount}. Not before Phase 9. */
    MULTI_DRAW_INDIRECT_COUNT
}
