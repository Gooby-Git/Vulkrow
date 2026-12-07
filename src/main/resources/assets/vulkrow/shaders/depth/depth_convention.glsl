// GLSL twin of dev.elemore.vulkrow.gpu.depth.DepthMath (keep both identical; DepthContractTest checks the
// constants). VULKROW_DEPTH_REVERSED (0/1) is the convention of the depth this shader reads. NaN converts to the far value.
#ifndef VULKROW_DEPTH_CONVENTION_GLSL
#define VULKROW_DEPTH_CONVENTION_GLSL
#ifndef VULKROW_DEPTH_REVERSED
#define VULKROW_DEPTH_REVERSED 0
#endif
float vulkrowToStandard(float reversed) { return isnan(reversed) ? 1.0 : 1.0 - clamp(reversed, 0.0, 1.0); }
float vulkrowToReversed(float standard) { return isnan(standard) ? 0.0 : 1.0 - clamp(standard, 0.0, 1.0); }
// the GAME's standard depth (JOML infinite perspective, d = S (1 - n/z)) <-> exact reversed n/z; far <-> far.
// DepthMath.GAME_STD_SCALE / toGameStandard / fromGameStandard. Use these where the reader takes the game's matrices.
const float VULKROW_STD_SCALE = 0.999999;
float vulkrowGameStandard(float r) { return (isnan(r) || r <= 0.0) ? 1.0 : VULKROW_STD_SCALE * (1.0 - min(r, 1.0)); }
float vulkrowGameReversed(float s) { return (isnan(s) || s >= 1.0) ? 0.0 : max(0.0, 1.0 - max(s, 0.0) / VULKROW_STD_SCALE); }
// the depth of this shader's convention as the game's standard depth (what its matrices give)
float vulkrowStdDepth(float d) {
#if VULKROW_DEPTH_REVERSED
    return vulkrowGameStandard(d);
#else
    return d;
#endif
}
// view distance of a depth value of this shader's convention; +inf (1.0/0.0) at the far value
float vulkrowViewDistance(float d, float near) {
    if (isnan(d)) return 1.0 / 0.0;
#if VULKROW_DEPTH_REVERSED
    float r = d;
#else
    float r = 1.0 - d;
#endif
    return r <= 0.0 ? 1.0 / 0.0 : near / r;
}
// the far (sky) value and the "a is nearer than b" test of this shader's convention
#if VULKROW_DEPTH_REVERSED
#define VULKROW_DEPTH_FAR 0.0
#define vulkrowNearer(a, b) ((a) > (b))
#define vulkrowFarthest(a, b) min((a), (b))
#else
#define VULKROW_DEPTH_FAR 1.0
#define vulkrowNearer(a, b) ((a) < (b))
#define vulkrowFarthest(a, b) max((a), (b))
#endif
#endif
