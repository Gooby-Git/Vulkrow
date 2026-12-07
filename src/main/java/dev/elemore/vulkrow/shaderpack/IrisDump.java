// SPDX-License-Identifier: LGPL-3.0-only
package dev.elemore.vulkrow.shaderpack;

import dev.elemore.vulkrow.shaderpack.iris.pipeline.IrisPlan;
import dev.elemore.vulkrow.shaderpack.iris.shaderpack.ShaderPack;
import dev.elemore.vulkrow.shaderpack.iris.shaderpack.materialmap.NamespacedId;
import dev.elemore.vulkrow.shaderpack.iris.shaderpack.programs.ProgramSet;
import dev.elemore.vulkrow.shaderpack.iris.shaderpack.properties.PackRenderTargetDirectives;
import dev.elemore.vulkrow.shaderpack.iris.shaderpack.properties.PackShadowDirectives;
import org.joml.Vector4f;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;

/**
 * Iris's decisions per pack folder, written into pack.json ("iris") so the pass graph builds from them
 * (the graph reads the dump only, never front-end objects): render target formats and clears
 * (PackRenderTargetDirectives), shadow targets and directives (PackShadowDirectives), and the flip plan of the
 * pipeline constructors ({@link IrisPlan}). Folder keys are the pack folders Iris uses ("" for the root).
 */
public final class IrisDump {
    private IrisDump() {}

    public static Map<String, Object> of(ShaderPack sp) {
        // folder -> one dimension Iris maps to it (ShaderPack.getProgramSet resolves the set from the dimension)
        Map<String, NamespacedId> folders = new TreeMap<>();
        NamespacedId star = new NamespacedId("*", "*");
        String base = sp.getDimensionMap().getOrDefault(star, "");
        folders.put(base, new NamespacedId("vulkrow", "unmapped-dimension"));
        sp.getDimensionMap().forEach((id, folder) -> {
            if (!id.equals(star))
                folders.putIfAbsent(folder, id);
        });
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("baseFolder", base);
        Map<String, Object> fm = new LinkedHashMap<>();
        folders.forEach((folder, dim) -> fm.put(folder, folder(sp.getProgramSet(dim))));
        out.put("folders", fm);
        Map<String, String> dims = new TreeMap<>();
        sp.getDimensionMap().forEach((id, f) -> dims.put(id.toString(), f));
        out.put("dimensionMap", dims);
        return out;
    }

    /**
     * draw buffers beyond colortex15 per program ("world0/composite: colortex18"): Iris's RenderTargets has 16
     * (IrisLimits.MAX_COLOR_BUFFERS) and createColorFramebuffer throws for a higher index, so Iris drops the pack.
     */
    public static List<String> overLimitDrawBuffers(ShaderPack sp) {
        List<String> out = new ArrayList<>();
        Map<String, NamespacedId> folders = new TreeMap<>();
        NamespacedId star = new NamespacedId("*", "*");
        folders.put(sp.getDimensionMap().getOrDefault(star, ""), new NamespacedId("vulkrow", "unmapped-dimension"));
        sp.getDimensionMap().forEach((id, f) -> {
            if (!id.equals(star)) folders.putIfAbsent(f, id);
        });
        int max = dev.elemore.vulkrow.shaderpack.iris.gl.IrisLimits.MAX_COLOR_BUFFERS;
        folders.forEach((folder, dim) -> {
            ProgramSet set = sp.getProgramSet(dim);
            java.util.function.Consumer<dev.elemore.vulkrow.shaderpack.iris.shaderpack.programs.ProgramSource> chk = src -> {
                for (int b : src.getDirectives().getDrawBuffers())
                    if (b >= max)
                        out.add((folder.isEmpty() ? "" : folder + "/") + src.getName() + ".fsh draws to colortex" + b);
            };
            for (var id : dev.elemore.vulkrow.shaderpack.iris.shaderpack.loading.ProgramId.values())
                set.get(id).ifPresent(chk);
            for (var aid : dev.elemore.vulkrow.shaderpack.iris.shaderpack.loading.ProgramArrayId.values())
                for (var src : set.getComposite(aid))
                    if (src != null && src.isValid())
                        chk.accept(src);
        });
        return out;
    }

    static Map<String, Object> folder(ProgramSet set) {
        Map<String, Object> m = new LinkedHashMap<>();
        Map<String, Object> rt = new LinkedHashMap<>();
        set.getPackDirectives().getRenderTargetDirectives().getRenderTargetSettings().forEach((b, s) -> rt.put("colortex" + b, target(s)));
        m.put("renderTargets", rt);
        PackShadowDirectives sd = set.getPackDirectives().getShadowDirectives();
        Map<String, Object> sc = new LinkedHashMap<>();
        sd.getColorSamplingSettings().forEach((b, s) -> {
            Map<String, Object> x = new LinkedHashMap<>();
            x.put("format", s.getFormat().name());
            x.put("clear", s.getClear());
            x.put("clearColor", vec(s.getClearColor()));
            x.put("mipmap", s.getMipmap());
            x.put("nearest", s.getNearest());
            sc.put("shadowcolor" + b, x);
        });
        m.put("shadowColor", sc);
        Map<String, Object> sh = new LinkedHashMap<>();
        sh.put("resolution", sd.getResolution());
        sh.put("distance", sd.getDistance());
        sh.put("distanceRenderMul", sd.getDistanceRenderMul());
        sh.put("entityShadowDistanceMul", sd.getEntityShadowDistanceMul());
        sh.put("culling", String.valueOf(sd.getCullingState()));
        sh.put("terrain", sd.shouldRenderTerrain());
        sh.put("translucent", sd.shouldRenderTranslucent());
        sh.put("entities", sd.shouldRenderEntities());
        sh.put("player", sd.shouldRenderPlayer());
        sh.put("blockEntities", sd.shouldRenderBlockEntities());
        sh.put("enabled", String.valueOf(sd.isShadowEnabled()));
        m.put("shadow", sh);
        // the const / comment directives Iris folds over the enabled programs (PackDirectives, PackShadowDirectives,
        // incl. the legacy SHADOWRES / SHADOWFOV / SHADOWHPL comments), as the values the graph's directive map carries
        var pd = set.getPackDirectives();
        Map<String, Object> dv = new LinkedHashMap<>();
        dv.put("shadowMapResolution", String.valueOf(sd.getResolution()));
        if (sd.getFov() != null)
            dv.put("shadowMapFov", String.valueOf(sd.getFov()));
        dv.put("shadowDistance", String.valueOf(sd.getDistance()));
        dv.put("shadowNearPlane", String.valueOf(sd.getNearPlane()));
        dv.put("shadowFarPlane", String.valueOf(sd.getFarPlane()));
        dv.put("voxelDistance", String.valueOf(sd.getVoxelDistance()));
        dv.put("shadowDistanceRenderMul", String.valueOf(sd.getDistanceRenderMul()));
        dv.put("entityShadowDistanceMul", String.valueOf(sd.getEntityShadowDistanceMul()));
        dv.put("shadowIntervalSize", String.valueOf(sd.getIntervalSize()));
        // shadowHardwareFiltering per depth texture (shadowtex0, shadowtex1) as Iris resolved it
        for (int i = 0; i < sd.getDepthSamplingSettings().size(); i++)
            dv.put("shadowHardwareFiltering" + i, String.valueOf(sd.getDepthSamplingSettings().get(i).getHardwareFiltering()));
        // Iris's resolved depth sampling per shadowtex (ShadowRenderTargets.getSamplerFor: NEAREST with
        // shadowtex<i>Nearest / shadowtexNearest / shadow<i>MinMagNearest; mipmapped with shadowtex<i>Mipmap / generateShadowMipmap)
        for (int i = 0; i < sd.getDepthSamplingSettings().size(); i++) {
            dv.put("shadowDepthNearest" + i, String.valueOf(sd.getDepthSamplingSettings().get(i).getNearest()));
            dv.put("shadowDepthMipmap" + i, String.valueOf(sd.getDepthSamplingSettings().get(i).getMipmap()));
        }
        dv.put("noiseTextureResolution", String.valueOf(pd.getNoiseTextureResolution()));
        dv.put("sunPathRotation", String.valueOf(pd.getSunPathRotation()));
        dv.put("ambientOcclusionLevel", String.valueOf(pd.getAmbientOcclusionLevel()));
        dv.put("wetnessHalflife", String.valueOf(pd.getWetnessHalfLife()));
        dv.put("drynessHalflife", String.valueOf(pd.getDrynessHalfLife()));
        dv.put("eyeBrightnessHalflife", String.valueOf(pd.getEyeBrightnessHalfLife()));
        dv.put("centerDepthHalflife", String.valueOf(pd.getCenterDepthHalfLife()));
        m.put("directives", dv);
        // per program: the directives Iris parsed from its own preprocessed source (ProgramDirectives)
        Map<String, Object> progs = new LinkedHashMap<>();
        for (var id : dev.elemore.vulkrow.shaderpack.iris.shaderpack.loading.ProgramId.values())
            set.get(id).ifPresent(src -> progs.put(src.getName(), program(src)));
        for (var aid : dev.elemore.vulkrow.shaderpack.iris.shaderpack.loading.ProgramArrayId.values())
            for (var src : set.getComposite(aid))
                if (src != null && src.isValid())
                    progs.put(src.getName(), program(src));
        m.put("programs", progs);
        IrisPlan plan = IrisPlan.of(set);
        Map<String, Object> pl = new LinkedHashMap<>();
        pl.put("passes", passes(plan.passes));
        pl.put("shadowcomp", passes(plan.shadowcomp));
        pl.put("flippedBeforeShadow", new ArrayList<>(plan.flippedBeforeShadow));
        pl.put("flippedAfterPrepare", new ArrayList<>(plan.flippedAfterPrepare));
        pl.put("flippedAfterTranslucent", new ArrayList<>(plan.flippedAfterTranslucent));
        pl.put("finalFlipped", new ArrayList<>(plan.finalFlipped));
        pl.put("finalFlippedAtLeastOnce", new ArrayList<>(plan.finalFlippedAtLeastOnce));
        pl.put("hasFinal", plan.hasFinal);
        m.put("plan", pl);
        return m;
    }

    static Map<String, Object> program(dev.elemore.vulkrow.shaderpack.iris.shaderpack.programs.ProgramSource src) {
        var d = src.getDirectives();
        Map<String, Object> x = new LinkedHashMap<>();
        List<Integer> db = new ArrayList<>();
        for (int b : d.getDrawBuffers()) db.add(b);
        x.put("drawBuffers", db);
        x.put("unknownDrawBuffers", d.hasUnknownDrawBuffers());
        x.put("mipmapped", new ArrayList<>(d.getMipmappedBuffers()));
        x.put("viewportScale", (double) d.getViewportScale().scale());
        d.getBlendModeOverride().ifPresent(b -> x.put("blendOverride", b.getBlendMode() == null ? "off" : b.getBlendMode().toString()));
        d.getAlphaTestOverride().ifPresent(a -> x.put("alphaTest", a.toString()));
        return x;
    }

    static Map<String, Object> target(PackRenderTargetDirectives.RenderTargetSettings s) {
        Map<String, Object> x = new LinkedHashMap<>();
        x.put("format", s.getInternalFormat().name());
        x.put("clear", s.shouldClear());
        x.put("clearColor", s.getClearColor().map(IrisDump::vec).orElse(null));
        return x;
    }

    static List<Object> passes(List<IrisPlan.Pass> l) {
        List<Object> out = new ArrayList<>();
        for (IrisPlan.Pass p : l) {
            Map<String, Object> x = new LinkedHashMap<>();
            x.put("stage", p.stage);
            x.put("name", p.name);
            x.put("computeOnly", p.computeOnly);
            x.put("computes", p.computes);
            List<Integer> db = new ArrayList<>();
            for (int b : p.drawBuffers) db.add(b);
            x.put("drawBuffers", db);
            x.put("flipped", new ArrayList<>(p.flipped));
            x.put("flippedAtLeastOnce", new ArrayList<>(p.flippedAtLeastOnce));
            x.put("mipmapped", new ArrayList<>(p.mipmapped));
            Map<String, Object> ef = new LinkedHashMap<>();
            p.explicitFlips.forEach((k, v) -> ef.put(String.valueOf(k), v));
            x.put("explicitFlips", ef);
            x.put("viewportScale", (double) p.viewportScale);
            if (p.blendOverride != null) x.put("blendOverride", p.blendOverride);
            out.add(x);
        }
        return out;
    }

    static List<Double> vec(Vector4f v) {
        return v == null ? null : List.of((double) v.x, (double) v.y, (double) v.z, (double) v.w);
    }
}
