// SPDX-License-Identifier: LGPL-3.0-only
// Copyright (c) the Iris contributors (IrisShaders/Iris), LGPL-3.0-only (NOTICE)
// Derived from Iris 12ea3bf1: common/src/main/java/net/irisshaders/iris/pipeline/CompositeRenderer.java (constructor:
//   pre-flips, per-pass flip state, flippedAtLeastOnce, compute-only passes), shadows/ShadowCompositeRenderer.java (same
//   for shadowcomp on the shadow targets), pipeline/IrisRenderingPipeline.java (constructor: one BufferFlipper through
//   begin, prepare, deferred, composite; flippedBeforeShadow / AfterPrepare / AfterTranslucent snapshots; final gets the
//   composite snapshot), pipeline/FinalPassRenderer.java (swap passes for every flipped buffer), targets/BufferFlipper.java,
//   targets/RenderTargets.java (createColorFramebuffer / createGbufferFramebuffer main-alt choice),
//   samplers/IrisSamplers.java (addRenderTargetSamplers: colortex0..3 only in fullscreen passes, flipped = read alt).
// Modified by Vulkrow contributors (2026-12-03): GL framebuffers, programs and textures removed; the same decisions
//   are recorded as data (stage, pass, draw buffers, read/write half per buffer) for Vulkrow's graph and for the conformance check.
package dev.elemore.vulkrow.shaderpack.iris.pipeline;

import dev.elemore.vulkrow.shaderpack.iris.shaderpack.loading.ProgramArrayId;
import dev.elemore.vulkrow.shaderpack.iris.shaderpack.programs.ComputeSource;
import dev.elemore.vulkrow.shaderpack.iris.shaderpack.programs.ProgramSet;
import dev.elemore.vulkrow.shaderpack.iris.shaderpack.programs.ProgramSource;
import dev.elemore.vulkrow.shaderpack.iris.shaderpack.properties.PackDirectives;
import dev.elemore.vulkrow.shaderpack.iris.shaderpack.properties.ProgramDirectives;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.TreeSet;

/** What Iris's pipeline constructor decides for one program set (one dimension folder), without GL. */
public final class IrisPlan {

    /** One composite-style pass (Iris CompositeRenderer.Pass / ComputeOnlyPass). */
    public static final class Pass {
        public final String stage;
        public final String name;
        public final boolean computeOnly;
        public final List<String> computes;
        public final int[] drawBuffers;
        /** Iris pass.stageReadsFromAlt: these buffers are read from alt and written to main; all others read main, write alt. */
        public final Set<Integer> flipped;
        public final Set<Integer> flippedAtLeastOnce;
        public final Set<Integer> mipmapped;
        public final Map<Integer, Boolean> explicitFlips;
        public final String blendOverride;
        public final float viewportScale;

        Pass(String stage, String name, boolean computeOnly, List<String> computes, int[] drawBuffers, Set<Integer> flipped,
             Set<Integer> flippedAtLeastOnce, Set<Integer> mipmapped, Map<Integer, Boolean> explicitFlips, String blendOverride,
             float viewportScale) {
            this.stage = stage;
            this.name = name;
            this.computeOnly = computeOnly;
            this.computes = computes;
            this.drawBuffers = drawBuffers;
            this.flipped = flipped;
            this.flippedAtLeastOnce = flippedAtLeastOnce;
            this.mipmapped = mipmapped;
            this.explicitFlips = explicitFlips;
            this.blendOverride = blendOverride;
            this.viewportScale = viewportScale;
        }

        /** Which half a fullscreen pass reads buffer b from (RenderTargets / IrisSamplers rule). */
        public String readHalf(int b) {
            return flipped.contains(b) ? "alt" : "main";
        }

        /** Which half a fullscreen pass writes buffer b to (createColorFramebuffer(stageWritesToMain = flipped)). */
        public String writeHalf(int b) {
            return flipped.contains(b) ? "main" : "alt";
        }
    }

    /** Iris BufferFlipper: the set of buffers whose current "read" side is alt. */
    static final class BufferFlipper {
        private final Set<Integer> flippedBuffers = new TreeSet<>();

        void flip(int target) {
            if (!flippedBuffers.remove(target))
                flippedBuffers.add(target);
        }

        Set<Integer> snapshot() {
            return Collections.unmodifiableSet(new TreeSet<>(flippedBuffers));
        }
    }

    public final List<Pass> passes = new ArrayList<>();
    public final List<Pass> shadowcomp = new ArrayList<>();
    public Set<Integer> flippedBeforeShadow, flippedAfterPrepare, flippedAfterTranslucent;
    /** Final pass: reads composite's last snapshot; every buffer in it is copied alt -> main afterwards (FinalPassRenderer swap passes). */
    public Set<Integer> finalFlipped, finalFlippedAtLeastOnce;
    public boolean hasFinal;
    public List<String> setup = new ArrayList<>();
    public List<String> shadowCompute = new ArrayList<>(), finalCompute = new ArrayList<>();

    /** Gbuffers read and write the same half: flipped = alt (createGbufferFramebuffer(stageWritesToAlt = flipped)). */
    public static String gbufferHalf(Set<Integer> flipped, int b) {
        return flipped.contains(b) ? "alt" : "main";
    }

    /** IrisSamplers.addRenderTargetSamplers: gbuffer programs get colortex4 and up, fullscreen passes colortex0 and up. */
    public static int firstRenderTargetSampler(boolean fullscreen) {
        return fullscreen ? 0 : 4;
    }

    public static IrisPlan of(ProgramSet set) {
        IrisPlan plan = new IrisPlan();
        PackDirectives pd = set.getPackDirectives();
        for (ComputeSource c : set.getSetup())
            if (c != null) plan.setup.add(c.getName());
        for (ComputeSource c : set.getShadowCompute())
            if (c != null) plan.shadowCompute.add(c.getName());
        for (ComputeSource c : set.getFinalCompute())
            if (c != null) plan.finalCompute.add(c.getName());

        BufferFlipper flipper = new BufferFlipper();
        Set<Integer> last = plan.composite(flipper, "begin", set.getComposite(ProgramArrayId.Begin), set.getCompute(ProgramArrayId.Begin), pd.getExplicitFlips("begin_pre"), plan.passes);
        plan.flippedBeforeShadow = flipper.snapshot();
        plan.composite(flipper, "prepare", set.getComposite(ProgramArrayId.Prepare), set.getCompute(ProgramArrayId.Prepare), pd.getExplicitFlips("prepare_pre"), plan.passes);
        plan.flippedAfterPrepare = flipper.snapshot();
        plan.composite(flipper, "deferred", set.getComposite(ProgramArrayId.Deferred), set.getCompute(ProgramArrayId.Deferred), pd.getExplicitFlips("deferred_pre"), plan.passes);
        plan.flippedAfterTranslucent = flipper.snapshot();
        Set<Integer> compositeOnce = plan.composite(flipper, "composite", set.getComposite(ProgramArrayId.Composite), set.getCompute(ProgramArrayId.Composite), pd.getExplicitFlips("composite_pre"), plan.passes);
        plan.finalFlipped = flipper.snapshot();
        plan.finalFlippedAtLeastOnce = compositeOnce;
        plan.hasFinal = set.get(dev.elemore.vulkrow.shaderpack.iris.shaderpack.loading.ProgramId.Final).map(ProgramSource::isValid).orElse(false);
        // ShadowCompositeRenderer flips the shadow render targets with its own state (ShadowRenderTargets.flip / snapshot)
        plan.composite(new BufferFlipper(), "shadowcomp", set.getComposite(ProgramArrayId.ShadowComposite), set.getCompute(ProgramArrayId.ShadowComposite), pd.getExplicitFlips("shadowcomp_pre"), plan.shadowcomp);
        return plan;
    }

    /** CompositeRenderer constructor; returns flippedAtLeastOnceFinal. */
    private Set<Integer> composite(BufferFlipper bufferFlipper, String stage, ProgramSource[] sources, ComputeSource[][] computes,
                                   Map<Integer, Boolean> explicitPreFlips, List<Pass> out) {
        Set<Integer> flippedAtLeastOnce = new LinkedHashSet<>();
        explicitPreFlips.forEach((buffer, shouldFlip) -> {
            if (shouldFlip)
                bufferFlipper.flip(buffer);
            // NB: Flipping deferred_pre or composite_pre does NOT cause the "flippedAtLeastOnce" flag to trigger
        });
        for (int i = 0; i < sources.length; i++) {
            ProgramSource source = sources[i];
            Set<Integer> flipped = bufferFlipper.snapshot();
            Set<Integer> onceSnapshot = Collections.unmodifiableSet(new TreeSet<>(flippedAtLeastOnce));
            List<String> cs = computeNames(computes, i);
            if (source == null || !source.isValid()) {
                if (computes.length != 0 && computes[i] != null && computes[i].length > 0)
                    out.add(new Pass(stage, cs.isEmpty() ? "unknown" : cs.get(0), true, cs, new int[0], flipped, onceSnapshot, Set.of(), Map.of(), null, 1f));
                continue;
            }
            ProgramDirectives directives = source.getDirectives();
            int[] drawBuffers = directives.getDrawBuffers();
            Map<Integer, Boolean> explicitFlips = directives.getExplicitFlips();
            for (int buffer : drawBuffers) {
                // compare with boxed Boolean objects to avoid NPEs
                if (explicitFlips.get(buffer) == Boolean.FALSE)
                    continue;
                bufferFlipper.flip(buffer);
                flippedAtLeastOnce.add(buffer);
            }
            explicitFlips.forEach((buffer, shouldFlip) -> {
                if (shouldFlip) {
                    bufferFlipper.flip(buffer);
                    flippedAtLeastOnce.add(buffer);
                }
            });
            out.add(new Pass(stage, source.getName(), false, cs, drawBuffers.clone(), flipped, onceSnapshot,
                    new TreeSet<>(directives.getMipmappedBuffers()), new java.util.TreeMap<>(explicitFlips),
                    directives.getBlendModeOverride().map(b -> b.getBlendMode() == null ? "off" : b.getBlendMode().toString()).orElse(null),
                    directives.getViewportScale().scale()));
        }
        return Collections.unmodifiableSet(new TreeSet<>(flippedAtLeastOnce));
    }

    private static List<String> computeNames(ComputeSource[][] computes, int i) {
        if (computes.length == 0 || computes[i] == null)
            return List.of();
        return Arrays.stream(computes[i]).filter(Objects::nonNull).map(ComputeSource::getName).toList();
    }
}
