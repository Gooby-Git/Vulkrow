package dev.elemore.vulkrow.nav.sky;

import dev.elemore.vulkrow.frame.Access;
import dev.elemore.vulkrow.frame.Pass;
import dev.elemore.vulkrow.frame.RenderGraph;
import dev.elemore.vulkrow.frame.Resource;
import dev.elemore.vulkrow.frame.vk.GraphExecutor;
import dev.elemore.vulkrow.frame.vk.NavPipelines;
import dev.elemore.vulkrow.frame.vk.ResourceHeap;
import org.joml.Matrix4f;
import org.joml.Matrix4fc;

import java.util.ArrayList;
import java.util.List;

import static org.lwjgl.vulkan.VK10.*;

/**
 * the sky segment of the No-RT render graph (AFTER_SKY, before the terrain draws):
 * <ol>
 *   <li>{@value #OCTA} (compute): the smooth sky into an {@link SkyModel#OCTA_N}^2 RGBA16F octahedral map (transient: the
 *       whole map every frame; makes it persistent with a slice-wise update);</li>
 *   <li>{@value #CELESTIAL} (compute, only when vanilla's sun and moon textures are imported): both into one small atlas;</li>
 *   <li>{@value #COMPOSE} (raster): every scene pixel from the map + the sun / moon quads + the fog-colour horizon.</li>
 * </ol>
 * Discrete options are specialization constants (prewarmed); per-frame values ride in the push block.
 */
public final class SkyChain {
    private SkyChain() {}

    public static final String OCTA = "sky.octa", CELESTIAL = "sky.celestial", COMPOSE = "sky.compose";
    public static final String OCTA_SHADER = "sky_octa.comp", CELESTIAL_SHADER = "sky_celestial.comp", COMPOSE_SHADER = "sky_compose.frag";

    /** one frame's inputs (mutable, reused: no allocation per frame) */
    public static final class Settings {
        public final float[] sun = {0, 1, 0};
        public float rain, thunder, time;
        /** real seconds (star twinkle), worldTime / 24000 (the starfield turns with it), aurora gate (snowy biome x
         *  full moon: Navidson's AURORA_CONDITION 3; 0 = no aurora) and its drift (camera xz and time) */
        public float realTime, timeAngle, auroraGate, driftX, driftZ;
        /** camera height and the cloud field's origin (camera xz + wind, wrapped to keep float precision) */
        public float camY = 64, cloudX, cloudZ;
        /** {@link #DIM_OVERWORLD} or {@link #DIM_OUTSIDE_OF_TIME}; {@link #DIM_END} */
        public int dimension;
        /** vanilla fog colour (display) and the horizon band / strength of the blend into it */
        public final float[] fog = {0.75f, 0.85f, 1f};
        public float fogBand = 0.22f, fogStrength = 1f;
        public int moonPhase;
        /** projection (jittered as the main pass draws) and rotation-only view of this frame */
        public final Matrix4f proj = new Matrix4f(), view = new Matrix4f();
    }

    /** the sky's dimension (a specialization of sky.compose) */
    public static final int DIM_OVERWORLD = 0, DIM_OUTSIDE_OF_TIME = 1, DIM_END = 2; // the End's own sky

    public static NavPipelines.Spec composeSpec(int dimension) {
        if (dimension >= 0 && dimension < COMPOSE_SPECS.length) return COMPOSE_SPECS[dimension]; // no Spec per frame
        return makeComposeSpec(dimension);
    }

    private static NavPipelines.Spec makeComposeSpec(int dimension) {
        return new NavPipelines.Spec(0, SkyModel.SUN_PATH_DEG, 1, SkyModel.OCTA_N, 2, SkyModel.CELL, 3, dimension);
    }

    private static final NavPipelines.Spec[] COMPOSE_SPECS = {makeComposeSpec(DIM_OVERWORLD), makeComposeSpec(DIM_OUTSIDE_OF_TIME), makeComposeSpec(DIM_END)};

    /**
     * per-declaration scratch of the bodies (they record every frame): the pipelines looked up once (a lookup
     * builds a key string), the descriptor forms through {@link dev.elemore.vulkrow.nav.ImgCache}, the bind arrays reused.
     */
    private static final class Scratch {
        final NavPipelines pipes;
        long octaPipe, celestialPipe;
        final long[] composePipe = new long[COMPOSE_SPECS.length];
        final dev.elemore.vulkrow.nav.ImgCache img = new dev.elemore.vulkrow.nav.ImgCache(6);
        final ResourceHeap.Img[] octaO = new ResourceHeap.Img[1], celS = new ResourceHeap.Img[2], celO = new ResourceHeap.Img[1],
                compS1 = new ResourceHeap.Img[1], compS2 = new ResourceHeap.Img[2];

        Scratch(NavPipelines pipes) {
            this.pipes = pipes;
        }

        long compose(int dimension, int format) {
            if (dimension < 0 || dimension >= composePipe.length) return pipes.fullscreen(COMPOSE_SHADER, composeSpec(dimension), format);
            long p = composePipe[dimension];
            if (p == 0) composePipe[dimension] = p = pipes.fullscreen(COMPOSE_SHADER, composeSpec(dimension), format);
            return p;
        }
    }

    /** every pipeline the segment can need for a scene format */
    public static List<NavPipelines.Wanted> permutations(int sceneFormat) {
        List<NavPipelines.Wanted> w = new ArrayList<>();
        w.add(NavPipelines.Wanted.compute(OCTA_SHADER, NavPipelines.Spec.NONE));
        w.add(NavPipelines.Wanted.compute(CELESTIAL_SHADER, NavPipelines.Spec.NONE));
        for (int dim = DIM_OVERWORLD; dim <= DIM_END; dim++) w.add(NavPipelines.Wanted.fullscreen(COMPOSE_SHADER, composeSpec(dim), sceneFormat));
        return w;
    }

    public record Handles(Resource scene, Resource octa, Resource atlas, Resource sunTex, Resource moonTex, Pass octaPass, Pass celestial, Pass compose) {}

    /** an imported vanilla texture the graph only samples (written long before this frame, already visible) */
    public static Resource importTexture(RenderGraph g, String name, int format, int w, int h) {
        return g.importImage(name, format, w, h, 0, 0, VK_IMAGE_LAYOUT_SHADER_READ_ONLY_OPTIMAL, VK_IMAGE_LAYOUT_SHADER_READ_ONLY_OPTIMAL,
                VK_PIPELINE_STAGE_ALL_COMMANDS_BIT, VK_ACCESS_SHADER_READ_BIT, false);
    }

    /**
     * Declares the segment on {@code g}; {@code sunTex}/{@code moonTex} may be null (no celestial quads). The scene is
     * overwritten in full (every pixel is sky until the terrain draws).
     */
    public static Handles declare(RenderGraph g, Resource scene, Resource sunTex, Resource moonTex, Settings s, NavPipelines pipes) {
        Resource octa = g.transientImage("sky.octaMap", VK_FORMAT_R16G16B16A16_SFLOAT, SkyModel.OCTA_N, SkyModel.OCTA_N);
        boolean cel = sunTex != null && moonTex != null;
        Resource atlas = cel ? g.transientImage("sky.atlas", VK_FORMAT_R8G8B8A8_UNORM, 2 * SkyModel.CELL, SkyModel.CELL) : null;
        Pass op = g.compute(OCTA).use(octa, Access.STORAGE_WRITE_COMPUTE);
        Pass cp = g.pass(CELESTIAL, Pass.Kind.COMPUTE, cel);
        if (cel) cp.use(sunTex, Access.SAMPLED_COMPUTE).use(moonTex, Access.SAMPLED_COMPUTE).use(atlas, Access.STORAGE_WRITE_COMPUTE);
        Pass compose = g.raster(COMPOSE).use(octa, Access.SAMPLED_FRAGMENT);
        if (cel) compose.use(atlas, Access.SAMPLED_FRAGMENT);
        compose.use(scene, Access.COLOR_WRITE);
        Handles h = new Handles(scene, octa, atlas, sunTex, moonTex, op, cp, compose);
        Scratch k = new Scratch(pipes);
        op.body(c -> octa((GraphExecutor.PassContext) c, h, s, k));
        if (cel) cp.body(c -> celestial((GraphExecutor.PassContext) c, h, s, k));
        compose.body(c -> compose((GraphExecutor.PassContext) c, h, s, k));
        return h;
    }

    private static void octa(GraphExecutor.PassContext c, Handles h, Settings s, Scratch k) {
        if (k.octaPipe == 0) k.octaPipe = k.pipes.compute(OCTA_SHADER, NavPipelines.Spec.NONE);
        vkCmdBindPipeline(c.cb, VK_PIPELINE_BIND_POINT_COMPUTE, k.octaPipe);
        k.octaO[0] = k.img.use(c, 0, h.octa());
        c.bind(VK_PIPELINE_BIND_POINT_COMPUTE, null, k.octaO);
        var b = c.push;
        b.putFloat(16, s.sun[0]).putFloat(20, s.sun[1]).putFloat(24, s.sun[2]).putFloat(28, s.rain);
        b.putFloat(32, s.thunder).putFloat(36, s.time).putFloat(40, s.auroraGate).putFloat(44, s.camY);
        b.putFloat(48, s.driftX).putFloat(52, s.driftZ).putFloat(56, s.cloudX).putFloat(60, s.cloudZ);
        b.putInt(64, SkyModel.OCTA_N).putInt(68, SkyModel.OCTA_N).putInt(72, 0).putInt(76, 0);
        c.pushConstants(80);
        vkCmdDispatch(c.cb, (SkyModel.OCTA_N + 7) / 8, (SkyModel.OCTA_N + 7) / 8, 1);
    }

    private static void celestial(GraphExecutor.PassContext c, Handles h, Settings s, Scratch k) {
        if (k.celestialPipe == 0) k.celestialPipe = k.pipes.compute(CELESTIAL_SHADER, NavPipelines.Spec.NONE);
        vkCmdBindPipeline(c.cb, VK_PIPELINE_BIND_POINT_COMPUTE, k.celestialPipe);
        k.celS[0] = k.img.use(c, 1, h.sunTex());
        k.celS[1] = k.img.use(c, 2, h.moonTex());
        k.celO[0] = k.img.use(c, 3, h.atlas());
        c.bind(VK_PIPELINE_BIND_POINT_COMPUTE, k.celS, k.celO);
        c.push.putInt(16, SkyModel.CELL).putInt(20, s.moonPhase & 7).putInt(24, 0).putInt(28, 0);
        c.pushConstants(32);
        vkCmdDispatch(c.cb, (2 * SkyModel.CELL + 7) / 8, (SkyModel.CELL + 7) / 8, 1);
    }

    private static final Matrix4f M = new Matrix4f(), T = new Matrix4f();

    /** inverse(proj * view) * (pixel centre coordinates -> NDC) for a {@code w x h} target, column-major into push bytes 16..79 */
    public static Matrix4f fragToWorld(Matrix4fc proj, Matrix4fc view, int w, int h, Matrix4f out) {
        out.set(proj).mul(view).invert();
        T.identity().m00(2f / w).m11(2f / h).m30(-1f).m31(-1f);
        return out.mul(T);
    }

    private static void compose(GraphExecutor.PassContext c, Handles h, Settings s, Scratch k) {
        vkCmdBindPipeline(c.cb, VK_PIPELINE_BIND_POINT_GRAPHICS, k.compose(s.dimension, h.scene().format));
        ResourceHeap.Img[] sampled;
        if (h.atlas() != null) {
            sampled = k.compS2;
            sampled[0] = k.img.use(c, 4, h.octa());
            sampled[1] = k.img.use(c, 5, h.atlas());
        } else {
            sampled = k.compS1;
            sampled[0] = k.img.use(c, 4, h.octa());
        }
        c.bind(VK_PIPELINE_BIND_POINT_GRAPHICS, sampled, null);
        var b = c.push;
        fragToWorld(s.proj, s.view, c.rasterWidth, c.rasterHeight, M).get(16, b);
        b.putFloat(80, s.sun[0]).putFloat(84, s.sun[1]).putFloat(88, s.sun[2]).putFloat(92, s.rain);
        b.putFloat(96, s.fog[0]).putFloat(100, s.fog[1]).putFloat(104, s.fog[2]).putFloat(108, s.fogBand);
        b.putFloat(112, s.fogStrength).putFloat(116, h.atlas() != null ? 1f : 0f).putFloat(120, s.realTime).putFloat(124, s.timeAngle);
        c.pushConstants(128);
        vkCmdDraw(c.cb, 3, 1, 0, 0);
    }
}
