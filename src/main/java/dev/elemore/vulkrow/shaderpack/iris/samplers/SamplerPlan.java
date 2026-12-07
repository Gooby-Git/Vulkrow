// SPDX-License-Identifier: LGPL-3.0-only
// Copyright (c) the Iris contributors (IrisShaders/Iris), LGPL-3.0-only (NOTICE)
// Derived from Iris 12ea3bf1: common/src/main/java/net/irisshaders/iris/{pipeline/IrisRenderingPipeline (addGbufferOrShadowSamplers,
//   createShadowComputes, createSetupComputes), pipeline/CompositeRenderer, pipeline/FinalPassRenderer,
//   shadows/ShadowCompositeRenderer, gl/program/ProgramSamplers.Builder}.java: the order in which each program kind
//   registers its samplers and images, and the unit-0 / last-call-wins semantics of ProgramSamplers.Builder
// Modified by Vulkrow contributors (c, 2026-12-03): new file; the GL program builder is a recorder of
//   sampler name -> resource; no texture units beyond unit 0 (which resource an unbound sampler name reads)
// Modified by Vulkrow contributors (samplers, 2026-12-03): VULKROW: records the declared name that holds unit 0 and
//   which bindings compare depth (ShadowRenderTargets.getSamplerFor: a hardware-filtering sampler when
//   shadowHardwareFiltering<i> is on)
package dev.elemore.vulkrow.shaderpack.iris.samplers;

import dev.elemore.vulkrow.shaderpack.iris.gl.image.ImageHolder;
import dev.elemore.vulkrow.shaderpack.iris.gl.program.ProgramSamplers;
import dev.elemore.vulkrow.shaderpack.iris.gl.sampler.GlSampler;
import dev.elemore.vulkrow.shaderpack.iris.gl.sampler.SamplerHolder;
import dev.elemore.vulkrow.shaderpack.iris.gl.state.ValueUpdateNotifier;
import dev.elemore.vulkrow.shaderpack.iris.gl.texture.InternalTextureFormat;
import dev.elemore.vulkrow.shaderpack.iris.gl.texture.TextureType;
import dev.elemore.vulkrow.shaderpack.iris.shaderpack.ImageInformation;

import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;

/**
 * which resource every sampler and image name of one program binds, decided by Iris's own rules
 * ({@link IrisSamplers}, {@link IrisImages}, the custom texture interceptor) in Iris's call order per program kind.
 * Resources: {@code colortexN:main|alt}, {@code shadowcolorN:main|alt}, {@code depthtex0..2}, {@code shadowtex0..1},
 * {@code noisetex}, {@code dhDepthTex0..1}, {@code albedo}, {@code lightmap}, {@code overlay}, {@code white},
 * {@code normals}, {@code specular}, {@code custom:<stage>.<name>} (texture.&lt;stage&gt;.&lt;name&gt;),
 * {@code customTexture:<name>}, {@code image:<name>}; {@code unbound} when nothing reaches the name (GL unit 0 unused).
 */
public final class SamplerPlan {
    private SamplerPlan() {
    }

    /** Render target facts the rules read (Iris RenderTargets / ShadowRenderTargets) */
    public record Targets(int renderTargetCount, int shadowColorCount, boolean[] shadowHardwareFiltered,
                          InternalTextureFormat[] formats, InternalTextureFormat[] shadowFormats) {
        public boolean isHardwareFiltered(int i) {
            return shadowHardwareFiltered != null && i < shadowHardwareFiltered.length && shadowHardwareFiltered[i];
        }

        public InternalTextureFormat format(int i) {
            return formats != null && i < formats.length ? formats[i] : null;
        }

        public InternalTextureFormat shadowFormat(int i) {
            return shadowFormats != null && i < shadowFormats.length ? shadowFormats[i] : null;
        }
    }

    /** The program kinds Iris builds samplers for, each with its own call order */
    public enum Kind {
        /** gbuffers_* (ExtendedShader / terrain programs: addGbufferOrShadowSamplers, isShadowPass false) */
        GBUFFER,
        /** shadow raster programs (addGbufferOrShadowSamplers, isShadowPass true) */
        SHADOW,
        /** begin / prepare / deferred / composite raster and compute (CompositeRenderer) */
        COMPOSITE,
        /** final (FinalPassRenderer raster) */
        FINAL,
        /** shadowcomp raster and compute (ShadowCompositeRenderer) */
        SHADOWCOMP,
        /** shadow.csh / shadow_a..z.csh (createShadowComputes) */
        SHADOW_COMPUTE,
        /** setup.csh (createSetupComputes) */
        SETUP
    }

    public static final class Result {
        /** declared sampler name -> resource */
        public final Map<String, String> samplers = new TreeMap<>();
        /** declared image name -> resource */
        public final Map<String, String> images = new TreeMap<>();
        /** declared sampler names no rule binds: they read whatever GL texture unit 0 holds (the samplers value) */
        public final Set<String> unbound = new java.util.TreeSet<>();
        /**
         * VULKROW: declared sampler names whose binding compares depth (GL_TEXTURE_COMPARE_MODE = COMPARE_REF_TO_TEXTURE):
         * Iris binds shadowtexN / shadow / watershadow / shadowtexNHW with ShadowRenderTargets.getSamplerFor(N), a
         * hardware-filtering sampler exactly when shadowHardwareFiltering N is on; an unbound name inherits unit 0's sampler
         */
        public final Set<String> compare = new java.util.TreeSet<>();
        /** VULKROW: the declared sampler name Iris bound to texture unit 0 (null: unit 0 is reserved or holds an undeclared default) */
        public String unit0Name;
        public boolean usesShadows;
    }

    /**
     * @param stageCustom        texture.&lt;stage&gt;.&lt;name&gt; of this program's TextureStage: name -> resource
     * @param irisCustom         customTexture.&lt;name&gt; -> type
     * @param flipped            the flip snapshot the program reads (colortex for raster stages, shadowcolor for SHADOWCOMP)
     * @param flippedAtLeastOnce CompositeRenderer's snapshot (custom texture overrides stop for these buffers)
     */
    /**
     * Raw-data custom textures ({@code texture.<stage>.<name> = file TYPE format ...}) are bound by Iris as a new sampler
     * {@code customtexN} (ShaderProperties' customTexturePatching) that its source transformer renames the program's
     * declaration to, when the declared sampler (any of sampler / isampler / usampler) has the same dimensionality
     * (behaviour described from Iris 12ea3bf1 pipeline/transform/transformer/TextureTransformer.isTypeValid; no code taken).
     *
     * @param patching      customTexturePatching entries of this program's stage: declared name -> (type, customtexN)
     * @param declaredTypes declared sampler name -> GLSL type (sampler3D, usampler2D, sampler2DShadow ...)
     * @return declared name -> customtexN for the declarations Iris renames
     */
    public static Map<String, String> renamed(Map<String, Map.Entry<TextureType, String>> patching, Map<String, String> declaredTypes) {
        Map<String, String> out = new TreeMap<>();
        patching.forEach((name, e) -> {
            String t = declaredTypes.get(name);
            if (t != null && e.getKey() != null && e.getKey() == dimensionOf(t))
                out.put(name, e.getValue());
        });
        return out;
    }

    /** TEXTURE_1D / 2D / 3D / RECTANGLE for a GLSL sampler type, null for others (cube, buffer, arrays) */
    public static TextureType dimensionOf(String glslType) {
        String t = glslType.replaceFirst("^[iu]?sampler", "");
        return switch (t) {
            case "1D" -> TextureType.TEXTURE_1D;
            case "2D" -> TextureType.TEXTURE_2D;
            case "3D" -> TextureType.TEXTURE_3D;
            case "2DRect" -> TextureType.TEXTURE_RECTANGLE;
            default -> null;
        };
    }

    /** {@link #bind} after Iris's raw custom texture renames ({@link #renamed}); a renamed name reports its customtexN binding */
    public static Result bind(Kind kind, Set<String> declaredSamplers, Map<String, String> renames, Set<String> declaredImages,
                              Map<String, String> stageCustom, Map<String, TextureType> irisCustom, Collection<ImageInformation> images,
                              Set<Integer> flipped, Set<Integer> flippedAtLeastOnce, Targets targets, boolean separateHardwareSamplers) {
        if (renames.isEmpty())
            return bind(kind, declaredSamplers, declaredImages, stageCustom, irisCustom, images, flipped, flippedAtLeastOnce, targets, separateHardwareSamplers);
        Set<String> program = new java.util.TreeSet<>(declaredSamplers);
        program.removeAll(renames.keySet());
        program.addAll(renames.values());
        Result r = bind(kind, program, declaredImages, stageCustom, irisCustom, images, flipped, flippedAtLeastOnce, targets, separateHardwareSamplers);
        renames.forEach((name, to) -> r.samplers.put(name, r.samplers.get(to)));
        r.samplers.keySet().retainAll(declaredSamplers);
        return r;
    }

    public static Result bind(Kind kind, Set<String> declaredSamplers, Set<String> declaredImages, Map<String, String> stageCustom,
                              Map<String, TextureType> irisCustom, Collection<ImageInformation> images, Set<Integer> flipped,
                              Set<Integer> flippedAtLeastOnce, Targets targets, boolean separateHardwareSamplers) {
        boolean world = kind == Kind.GBUFFER || kind == Kind.SHADOW || kind == Kind.SHADOW_COMPUTE;
        Recorder b = new Recorder(declaredSamplers, declaredImages, world ? IrisSamplers.WORLD_RESERVED_TEXTURE_UNITS : IrisSamplers.COMPOSITE_RESERVED_TEXTURE_UNITS, targets);
        Map<String, String> stage = stageCustom == null ? Map.of() : stageCustom;
        Set<Integer> once = flippedAtLeastOnce == null ? Set.of() : flippedAtLeastOnce;
        Map<String, TextureType> customs = irisCustom == null ? Map.of() : irisCustom;
        Collection<ImageInformation> imgs = images == null ? List.of() : images;
        switch (kind) {
            case GBUFFER, SHADOW -> {
                // IrisRenderingPipeline.addGbufferOrShadowSamplers (no flippedAtLeastOnce in the interceptor)
                SamplerHolder s = ProgramSamplers.customTextureSamplerInterceptor(b, stage);
                IrisSamplers.addRenderTargetSamplers(s, flipped, targets, false);
                IrisSamplers.addCustomTextures(s, customs);
                IrisImages.addRenderTargetImages(b, flipped, targets);
                IrisImages.addCustomImages(b, imgs);
                IrisSamplers.addLevelSamplers(b, true, true, true);
                IrisSamplers.addWorldDepthSamplers(s);
                IrisSamplers.addNoiseSampler(s);
                IrisSamplers.addCustomImages(s, imgs);
                if (IrisSamplers.hasShadowSamplers(s))
                    b.result.usesShadows = IrisSamplers.addShadowSamplers(s, targets, null, separateHardwareSamplers);
                if (kind == Kind.SHADOW || IrisImages.hasShadowImages(b))
                    IrisImages.addShadowColorImages(b, targets, null);
            }
            case COMPOSITE, FINAL -> {
                // CompositeRenderer.createProgram / createComputes and FinalPassRenderer.createProgram: same calls, final
                // binds the custom images before the customTexture.* textures
                SamplerHolder s = ProgramSamplers.customTextureSamplerInterceptor(b, stage, once);
                IrisSamplers.addRenderTargetSamplers(s, flipped, targets, true);
                if (kind == Kind.FINAL) {
                    IrisSamplers.addCustomImages(s, imgs);
                    IrisImages.addRenderTargetImages(b, flipped, targets);
                    IrisImages.addCustomImages(b, imgs);
                    IrisSamplers.addCustomTextures(b, customs);
                } else {
                    IrisSamplers.addCustomTextures(b, customs);
                    IrisSamplers.addCustomImages(s, imgs);
                    IrisImages.addRenderTargetImages(b, flipped, targets);
                    IrisImages.addCustomImages(b, imgs);
                }
                IrisSamplers.addNoiseSampler(s);
                IrisSamplers.addCompositeSamplers(s);
                if (IrisSamplers.hasShadowSamplers(s)) {
                    b.result.usesShadows = IrisSamplers.addShadowSamplers(s, targets, null, separateHardwareSamplers);
                    IrisImages.addShadowColorImages(b, targets, null);
                }
            }
            case SHADOWCOMP -> {
                // ShadowCompositeRenderer.createProgram / createComputes: no colortex, no depthtex
                SamplerHolder s = ProgramSamplers.customTextureSamplerInterceptor(b, stage, once);
                IrisSamplers.addNoiseSampler(s);
                IrisSamplers.addCustomTextures(s, customs);
                b.result.usesShadows = IrisSamplers.addShadowSamplers(s, targets, flipped, separateHardwareSamplers);
                IrisImages.addShadowColorImages(b, targets, flipped);
                IrisImages.addCustomImages(b, imgs);
                IrisSamplers.addCustomImages(b, imgs);
            }
            case SHADOW_COMPUTE -> {
                // IrisRenderingPipeline.createShadowComputes (GBUFFERS_AND_SHADOW customs, no depth samplers)
                SamplerHolder s = ProgramSamplers.customTextureSamplerInterceptor(b, stage);
                IrisSamplers.addRenderTargetSamplers(s, flipped, targets, false);
                IrisSamplers.addCustomTextures(b, customs);
                IrisSamplers.addCustomImages(s, imgs);
                IrisImages.addRenderTargetImages(b, flipped, targets);
                IrisImages.addCustomImages(b, imgs);
                IrisSamplers.addLevelSamplers(s, true, true, false);
                IrisSamplers.addNoiseSampler(s);
                if (IrisSamplers.hasShadowSamplers(s)) {
                    b.result.usesShadows = IrisSamplers.addShadowSamplers(s, targets, null, separateHardwareSamplers);
                    IrisImages.addShadowColorImages(b, targets, null);
                }
            }
            case SETUP -> {
                // IrisRenderingPipeline.createSetupComputes (SETUP customs)
                SamplerHolder s = ProgramSamplers.customTextureSamplerInterceptor(b, stage);
                IrisSamplers.addRenderTargetSamplers(s, flipped, targets, true);
                IrisSamplers.addCustomTextures(b, customs);
                IrisSamplers.addCompositeSamplers(b);
                IrisSamplers.addCustomImages(s, imgs);
                IrisImages.addRenderTargetImages(b, flipped, targets);
                IrisImages.addCustomImages(b, imgs);
                IrisSamplers.addNoiseSampler(s);
                if (IrisSamplers.hasShadowSamplers(s)) {
                    b.result.usesShadows = IrisSamplers.addShadowSamplers(s, targets, null, separateHardwareSamplers);
                    IrisImages.addShadowColorImages(b, targets, null);
                }
            }
        }
        for (String n : declaredSamplers)
            if (!b.result.samplers.containsKey(n)) {
                b.result.unbound.add(n);
                b.result.samplers.put(n, b.unit0 == null ? "unbound" : b.unit0);
                if (b.unit0Compare)
                    b.result.compare.add(n); // VULKROW: GL sampler objects are per unit: unit 0's sampler state applies
            }
        b.result.unit0Name = b.unit0Name;
        return b.result;
    }

    /** ProgramSamplers.Builder / ProgramImages.Builder as a recorder: a name's last glUniform1i call wins, unbound names read unit 0 */
    static final class Recorder implements SamplerHolder, ImageHolder {
        final Set<String> declared, declaredImages;
        final Set<Integer> reserved;
        final Result result = new Result();
        final Map<String, String> bound = new LinkedHashMap<>();
        final Targets targets;
        int nextUnit;
        String unit0, unit0Name;
        boolean unit0Compare;

        Recorder(Set<String> declared, Set<String> declaredImages, Set<Integer> reserved, Targets targets) {
            this.declared = declared;
            this.declaredImages = declaredImages == null ? Set.of() : declaredImages;
            this.reserved = reserved;
            this.targets = targets;
            while (reserved.contains(nextUnit))
                nextUnit++;
            if (reserved.contains(0))
                unit0 = "albedo"; // world programs: unit 0 holds the draw texture (RenderSystem shader texture 0)
        }

        private static String external(int unit) {
            return switch (unit) {
                case IrisSamplers.ALBEDO_TEXTURE_UNIT -> "albedo";
                case IrisSamplers.OVERLAY_TEXTURE_UNIT -> "overlay";
                case IrisSamplers.LIGHTMAP_TEXTURE_UNIT -> "lightmap";
                default -> "unit" + unit;
            };
        }

        @Override
        public void addExternalSampler(int textureUnit, String... names) {
            if (!reserved.contains(textureUnit))
                throw new IllegalArgumentException("Cannot add an externally-managed sampler for texture unit " + textureUnit
                        + " since it isn't in the set of reserved texture units.");
            for (String n : names)
                if (declared.contains(n))
                    result.samplers.put(n, external(textureUnit));
        }

        @Override
        public boolean hasSampler(String name) {
            return declared.contains(name) || declaredImages.contains(name); // GL: any active uniform of that name
        }

        @Override
        public boolean addDefaultSampler(TextureType type, String texture, ValueUpdateNotifier notifier, GlSampler sampler, String... names) {
            if (nextUnit != 0)
                throw new IllegalStateException("Texture unit 0 is already used.");
            return add(texture, true, sampler, names);
        }

        @Override
        public boolean addDynamicSampler(TextureType type, String texture, GlSampler sampler, String... names) {
            return add(texture, false, sampler, names);
        }

        @Override
        public boolean addDynamicSampler(TextureType type, String texture, ValueUpdateNotifier notifier, GlSampler sampler, String... names) {
            return add(texture, false, sampler, names);
        }

        /** VULKROW: ShadowRenderTargets.getSamplerFor(i) is a hardware-filtering (compare) sampler iff isHardwareFiltered(i) */
        private boolean compares(GlSampler sampler) {
            if (targets == null || sampler == null)
                return false;
            if (sampler == IrisSamplers.SHADOW_SAMPLER_0)
                return targets.isHardwareFiltered(0);
            return sampler == IrisSamplers.SHADOW_SAMPLER_1 && targets.isHardwareFiltered(1);
        }

        private boolean add(String texture, boolean used, GlSampler sampler, String... names) {
            boolean cmp = compares(sampler);
            String first = null;
            for (String n : names)
                if (declared.contains(n)) {
                    result.samplers.put(n, texture);
                    if (cmp) // VULKROW: the last glUniform1i wins, so does that unit's sampler state
                        result.compare.add(n);
                    else
                        result.compare.remove(n);
                    if (first == null)
                        first = n;
                    used = true;
                }
            if (!used)
                return false;
            if (nextUnit == 0) {
                unit0 = texture;
                unit0Name = first;
                unit0Compare = cmp;
            }
            nextUnit++;
            while (reserved.contains(nextUnit))
                nextUnit++;
            return true;
        }

        @Override
        public boolean hasImage(String name) {
            return declaredImages.contains(name);
        }

        @Override
        public void addTextureImage(String textureID, InternalTextureFormat internalFormat, String name) {
            if (declaredImages.contains(name))
                result.images.put(name, textureID);
        }
    }
}
