package dev.elemore.vulkrow.shaderpack.runtime;

import com.mojang.blaze3d.systems.RenderSystem;
import com.mojang.blaze3d.vertex.ByteBufferBuilder;
import com.mojang.blaze3d.vertex.PoseStack;
import com.mojang.blaze3d.vertex.VertexSorting;
import net.minecraft.client.Camera;
import net.minecraft.client.Minecraft;
import net.minecraft.client.renderer.GameRenderer;
import net.minecraft.client.renderer.ItemBlockRenderTypes;
import net.minecraft.client.renderer.MultiBufferSource;
import net.minecraft.client.renderer.RenderType;
import net.minecraft.client.renderer.culling.Frustum;
import net.minecraft.client.renderer.entity.EntityRenderDispatcher;
import net.minecraft.core.BlockPos;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.item.BlockItem;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.level.GameType;
import net.minecraft.world.level.block.entity.BlockEntity;
import net.minecraft.world.phys.AABB;
import org.joml.Matrix4f;
import org.joml.Matrix4fStack;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;

/**
 * game side of the world pass's SHADOW and HAND sub-modes (re-implemented from reading Iris 12ea3bf
 * ShadowRenderer.renderEntities / renderBlockEntities and HandRenderer; Iris is LGPL-3.0 like Vulkrow). Render thread only.
 * <ul>
 *   <li>Shadow casters: every entity the pack's entity shadow frustum keeps ({@link ShadowCull} built with
 *       shadowDistanceRenderMul x entityShadowDistanceMul, or the terrain one when that multiplier is 1 or negative), the
 *       local player included in first person, sorted by type, rendered through LevelRenderer.renderEntity with an identity
 *       model-view (vertices camera-relative); then the block entities of the shadow pass's sections (no frustum test, as
 *       Iris). {@code shadowEntities} (default true) / {@code shadowPlayer} (default false, player + vehicle + passengers
 *       only) / {@code shadowBlockEntities} (default true) / {@code shadowLightBlockEntities} (default false: light-emitting
 *       block entities only).</li>
 *   <li>Hand: the game's hand projection (own FOV, no view bobbing in it), bobHurt / bobView in the model-view, the hands
 *       rendered into an own buffer source; solid pass = items that are not translucent block items, translucent pass =
 *       the others. Vanilla's own hand draw is then skipped for the frame (VulkrowPackHandM).</li>
 * </ul>
 */
public final class PackWorldExtras {

    private PackWorldExtras() {}

    /** game hooks the mixins provide (invokers / accessors), set once by the mixin classes' static init through Hooks */
    public interface GameAccess {
        void bobHurt(GameRenderer gr, PoseStack pose, float pt);

        void bobView(GameRenderer gr, PoseStack pose, float pt);

        double fov(GameRenderer gr, Camera camera, float pt);

        boolean renderHand(GameRenderer gr);

        boolean panoramicMode(GameRenderer gr);

        void renderEntity(Entity e, double camX, double camY, double camZ, float pt, PoseStack pose, MultiBufferSource buffers);

        ItemStack mainHandItem();

        ItemStack offHandItem();
    }

    public static volatile GameAccess access = new GameAccess() { // the game's accessor mixins (tests may swap it)
        private net.vulkanmod.mixin.render.VulkrowPackGameRendererAccess g(GameRenderer gr) {
            return (net.vulkanmod.mixin.render.VulkrowPackGameRendererAccess) gr;
        }

        public void bobHurt(GameRenderer gr, PoseStack pose, float pt) { g(gr).vulkrow$bobHurt(pose, pt); }

        public void bobView(GameRenderer gr, PoseStack pose, float pt) { g(gr).vulkrow$bobView(pose, pt); }

        public double fov(GameRenderer gr, Camera camera, float pt) { return g(gr).vulkrow$getFov(camera, pt, false); }

        public boolean renderHand(GameRenderer gr) { return g(gr).vulkrow$renderHand(); }

        public boolean panoramicMode(GameRenderer gr) { return g(gr).vulkrow$panoramicMode(); }

        public void renderEntity(Entity e, double camX, double camY, double camZ, float pt, PoseStack pose, MultiBufferSource buffers) {
            ((net.vulkanmod.mixin.render.VulkrowPackLevelRendererAccess) Minecraft.getInstance().levelRenderer)
                    .vulkrow$renderEntity(e, camX, camY, camZ, pt, pose, buffers);
        }

        public ItemStack mainHandItem() {
            return ((net.vulkanmod.mixin.render.VulkrowPackHandItemsAccess) Minecraft.getInstance().gameRenderer.itemInHandRenderer).vulkrow$mainHandItem();
        }

        public ItemStack offHandItem() {
            return ((net.vulkanmod.mixin.render.VulkrowPackHandItemsAccess) Minecraft.getInstance().gameRenderer.itemInHandRenderer).vulkrow$offHandItem();
        }
    };

    private static MultiBufferSource.BufferSource casterBuffers, handBuffers;

    // ------------------------------------------------------------------------------------------------ shadow casters

    /** the pack's switches for the shadow casters (Iris PackShadowDirectives defaults) */
    public record CasterSwitches(boolean entities, boolean player, boolean blockEntities, boolean lightBlockEntities) {
        public static CasterSwitches of(String entities, String player, String blockEntities, String lightBlockEntities) {
            // Iris's caster choice (iris/shadows/ShadowRenderer.Casters: entities ALL / PLAYER_ONLY / NONE,
            // block entities ALL / LIGHTS_ONLY / NONE, PackShadowDirectives' defaults)
            var c = dev.elemore.vulkrow.shaderpack.iris.shadows.ShadowRenderer.Casters.of(null, null, bool(entities), bool(player),
                    bool(blockEntities), bool(lightBlockEntities));
            return new CasterSwitches(c.entities() == dev.elemore.vulkrow.shaderpack.iris.shadows.ShadowRenderer.EntityCasters.ALL,
                    c.entities() != dev.elemore.vulkrow.shaderpack.iris.shadows.ShadowRenderer.EntityCasters.NONE,
                    c.blockEntities() == dev.elemore.vulkrow.shaderpack.iris.shadows.ShadowRenderer.BlockEntityCasters.ALL,
                    c.blockEntities() != dev.elemore.vulkrow.shaderpack.iris.shadows.ShadowRenderer.BlockEntityCasters.NONE);
        }

        /** an Iris boolean directive value, null when unset or not a boolean (the default applies) */
        public static Boolean bool(String v) {
            return v == null ? null : PackRuntime.booleanDirective(v, true) == PackRuntime.booleanDirective(v, false) ? PackRuntime.booleanDirective(v, true) : null;
        }

        public boolean anyEntities() {
            return entities || player;
        }

        public boolean anyBlockEntities() {
            return blockEntities || lightBlockEntities;
        }
    }

    /** a vanilla Frustum answering with the pack's shadow cull (EntityRenderer.shouldRender calls isVisible(AABB)) */
    static final class CullFrustum extends Frustum {
        final ShadowCull cull;
        final double cx, cy, cz;

        CullFrustum(ShadowCull cull, double cx, double cy, double cz) {
            super(new Matrix4f(), new Matrix4f());
            this.cull = cull;
            this.cx = cx;
            this.cy = cy;
            this.cz = cz;
        }

        @Override
        public boolean isVisible(AABB b) {
            return cull.keep(b.minX - cx, b.minY - cy, b.minZ - cz, b.maxX - cx, b.maxY - cy, b.maxZ - cz);
        }
    }

    public static int lastEntities, lastBlockEntities;

    /** entities into the shadow map (world pass SHADOW sub-mode is on) */
    public static void drawEntityCasters(ShadowCull cull, CasterSwitches sw, double cx, double cy, double cz, float pt) {
        GameAccess a = access;
        Minecraft mc = Minecraft.getInstance();
        lastEntities = 0;
        if (a == null || mc.level == null || cull == null || !sw.anyEntities())
            return;
        EntityRenderDispatcher dispatcher = mc.getEntityRenderDispatcher();
        CullFrustum frustum = new CullFrustum(cull, cx, cy, cz);
        List<Entity> list = new ArrayList<>(32);
        // Vulkrow's entity culling (vulkrow.json entityCulling) answers EntityRenderer.shouldRender from the MAIN camera's section
        // visibility: off for the shadow camera
        boolean culling = net.vulkanmod.Initializer.CONFIG.entityCulling;
        net.vulkanmod.Initializer.CONFIG.entityCulling = false;
        try {
            if (sw.entities()) {
                for (Entity e : mc.level.entitiesForRendering())
                    if (dispatcher.shouldRender(e, frustum, cx, cy, cz) && !e.isSpectator())
                        list.add(e);
            } else if (mc.player != null && dispatcher.shouldRender(mc.player, frustum, cx, cy, cz) && !mc.player.isSpectator()) {
                list.addAll(mc.player.getPassengers());
                if (mc.player.getVehicle() != null)
                    list.add(mc.player.getVehicle());
                list.add(mc.player);
            }
        } finally {
            net.vulkanmod.Initializer.CONFIG.entityCulling = culling;
        }
        if (list.isEmpty())
            return;
        if (sw.entities()) // Iris: by type, so vanilla's batching works better
            list.sort(Comparator.comparingInt(e -> e.getType().hashCode()));
        MultiBufferSource.BufferSource buffers = casterBuffers();
        Matrix4fStack mv = RenderSystem.getModelViewStack();
        mv.pushMatrix().identity();
        RenderSystem.applyModelViewMatrix();
        try {
            PoseStack pose = new PoseStack();
            for (Entity e : list)
                a.renderEntity(e, cx, cy, cz, pt, pose, buffers);
            buffers.endBatch();
        } finally {
            mv.popMatrix();
            RenderSystem.applyModelViewMatrix();
        }
        lastEntities = list.size();
    }

    /** block entities of the shadow pass's sections into the shadow map */
    public static void drawBlockEntityCasters(CasterSwitches sw, double cx, double cy, double cz, float pt) {
        Minecraft mc = Minecraft.getInstance();
        lastBlockEntities = 0;
        if (mc.level == null || !sw.anyBlockEntities())
            return;
        net.vulkanmod.render.chunk.WorldRenderer wr = net.vulkanmod.render.chunk.WorldRenderer.getInstance();
        if (wr == null)
            return;
        List<BlockEntity> list = new ArrayList<>();
        boolean lightsOnly = !sw.blockEntities();
        wr.forEachPackShadowBlockEntity(be -> {
            if (!lightsOnly || be.getBlockState().getLightEmission() != 0)
                list.add(be);
        });
        if (list.isEmpty())
            return;
        MultiBufferSource.BufferSource buffers = casterBuffers();
        Matrix4fStack mv = RenderSystem.getModelViewStack();
        mv.pushMatrix().identity();
        RenderSystem.applyModelViewMatrix();
        try {
            PoseStack pose = new PoseStack();
            for (BlockEntity be : list) {
                BlockPos p = be.getBlockPos();
                pose.pushPose();
                pose.translate(p.getX() - cx, p.getY() - cy, p.getZ() - cz);
                mc.getBlockEntityRenderDispatcher().render(be, pt, pose, buffers);
                pose.popPose();
            }
            buffers.endBatch();
        } finally {
            mv.popMatrix();
            RenderSystem.applyModelViewMatrix();
        }
        lastBlockEntities = list.size();
    }

    private static MultiBufferSource.BufferSource casterBuffers() {
        if (casterBuffers == null)
            casterBuffers = MultiBufferSource.immediate(new ByteBufferBuilder(1 << 20));
        return casterBuffers;
    }

    // ------------------------------------------------------------------------------------------------ hand

    /** true while our own renderHandsWithItems call runs (vanilla's call is the other one) */
    static volatile boolean handActive;
    static boolean handSolid;
    /** the pack drew this frame's hands: vanilla's GameRenderer.renderItemInHand hand draw is skipped */
    static volatile boolean handsByPack;

    /** world frame begin: vanilla draws the hands unless the pack's hand step runs this frame */
    static void frameBegin() {
        handsByPack = false;
    }

    /** VulkrowPackHandM: skip vanilla's renderHandsWithItems (GameRenderer.renderItemInHand) this frame */
    public static boolean skipVanillaHands() {
        return handsByPack && !handActive && PackRuntime.packFrameActive();
    }

    /** VulkrowPackHandM: renderArmWithItem of an item the current hand pass does not draw (Iris MixinItemInHandRenderer) */
    public static boolean skipArm(ItemStack stack) {
        return handActive && handSolid == handTranslucent(stack);
    }

    /** Iris HandRenderer.isHandTranslucent: a block item whose block is in the translucent chunk layer */
    public static boolean handTranslucent(ItemStack stack) {
        return stack != null && stack.getItem() instanceof BlockItem bi
                && ItemBlockRenderTypes.getChunkRenderType(bi.getBlock().defaultBlockState()) == RenderType.translucent();
    }

    /** Iris HandRenderer.canRender */
    static boolean canRender(Minecraft mc, Camera camera, GameAccess a) {
        GameRenderer gr = mc.gameRenderer;
        return a.renderHand(gr) && !camera.isDetached() && camera.getEntity() instanceof Player && !a.panoramicMode(gr)
                && !mc.options.hideGui && !(camera.getEntity() instanceof LivingEntity le && le.isSleeping())
                && mc.gameMode != null && mc.gameMode.getPlayerMode() != GameType.SPECTATOR;
    }

    /**
     * The hands of one pass (world pass HAND sub-mode is on). Marks the frame's hands as drawn by the pack (vanilla's draw
     * skipped) whenever the hand step runs, as Iris cancels vanilla's whenever a pack is in use.
     */
    public static void drawHands(boolean solid, float pt) {
        handsByPack = true;
        GameAccess a = access;
        Minecraft mc = Minecraft.getInstance();
        if (a == null || mc.player == null)
            return;
        GameRenderer gr = mc.gameRenderer;
        Camera camera = gr.getMainCamera();
        if (!canRender(mc, camera, a))
            return;
        ItemStack main = a.mainHandItem(), off = a.offHandItem();
        boolean anyTranslucent = handTranslucent(main) || handTranslucent(off);
        boolean anySolid = !(handTranslucent(main) && handTranslucent(off));
        if (solid ? !anySolid : !anyTranslucent)
            return;
        Matrix4f oldProj = new Matrix4f(RenderSystem.getProjectionMatrix());
        VertexSorting oldSort = RenderSystem.getVertexSorting();
        PoseStack bob = new PoseStack();
        gr.resetProjectionMatrix(gr.getProjectionMatrix(a.fov(gr, camera, pt)));
        a.bobHurt(gr, bob, pt);
        if (mc.options.bobView().get())
            a.bobView(gr, bob, pt);
        Matrix4fStack mv = RenderSystem.getModelViewStack();
        mv.pushMatrix();
        mv.set(bob.last().pose());
        RenderSystem.applyModelViewMatrix();
        if (handBuffers == null)
            handBuffers = MultiBufferSource.immediate(new ByteBufferBuilder(1 << 18));
        handActive = true;
        handSolid = solid;
        gr.lightTexture().turnOnLightLayer();
        try {
            gr.itemInHandRenderer.renderHandsWithItems(pt, new PoseStack(), handBuffers, mc.player,
                    mc.getEntityRenderDispatcher().getPackedLightCoords(mc.player, pt));
        } finally {
            handActive = false;
            gr.lightTexture().turnOffLightLayer();
            mv.popMatrix();
            RenderSystem.applyModelViewMatrix();
            RenderSystem.setProjectionMatrix(oldProj, oldSort);
        }
    }
}
