package dev.elemore.vulkrow.frame;

import static org.lwjgl.vulkan.VK10.*;

/**
 * a resource of the render graph. TRANSIENT resources live only inside one frame's graph: they start with garbage
 * (UNDEFINED), their first use must overwrite them, and their memory may be shared (aliased) with other transients whose
 * lifetimes do not overlap. IMPORTED resources belong to someone else (the main colour, the main depth, the shadow map):
 * the graph is told their state when the frame starts and leaves them in a declared final state.
 * <p>
 * adds two kinds:
 * <ul>
 *   <li>HISTORY: two physical images kept across frames, owned by the executor. The resource returned by
 *       {@link RenderGraph#history} is this frame's version (written), {@link #prev()} is last frame's (read only,
 *       {@code name@prev}). Both are imported-like for the barrier model: every frame starts and ends with both versions in
 *       the declared rest layout, so one compiled plan is valid every frame whichever physical image is "current"; the
 *       compiler derives their init/final scopes from the live uses ({@link RenderGraph#compile}).</li>
 *   <li>SNAPSHOT: a transient copy of another image at one point of the frame ({@link RenderGraph#snapshot}), made by an
 *       implicit transfer pass that is culled like any pass when no live pass reads the snapshot.</li>
 * </ul>
 */
public final class Resource {
    public enum Kind { IMAGE, BUFFER }

    /** image extent relative to the frame, or absolute */
    public enum Size { FULL, HALF, QUARTER, ABSOLUTE }

    public final int id;
    public final String name;
    public final Kind kind;
    public final int format;
    public final Size size;
    public final int width, height, mips;
    /** buffers: bytes */
    public final long bufferBytes;
    public final boolean imported;
    /** imported: state at graph start (stage/access of the last external write, current layout); HISTORY: set by compile */
    long initStages, initAccess;
    int initLayout;
    /** imported: layout and first consumer after the graph (stages/access the final barrier makes visible to); HISTORY: set by compile */
    int finalLayout;
    long finalStages, finalAccess;
    /** imported with writes the outside world needs: passes writing it are never culled */
    final boolean output;
    /** HISTORY: the other version (cur <-> prev); null for every other resource */
    Resource partner;
    /** HISTORY: true for {@code name@prev} (last frame's version, read only) */
    boolean historyPrev;
    /** SNAPSHOT: the image this transient copies; null otherwise */
    Resource snapshotOf;
    /** TRANSIENT only: the graph may alias its memory with others (false: own memory) */
    final boolean aliasable;
    /** depth images only, set by {@link RenderGraph#convention}; null = not declared (reads as STANDARD) */
    DepthConvention convention;

    Resource(int id, String name, Kind kind, int format, Size size, int width, int height, int mips, long bufferBytes, boolean imported,
             long initStages, long initAccess, int initLayout, int finalLayout, long finalStages, long finalAccess, boolean output, boolean aliasable) {
        this.id = id;
        this.name = name;
        this.kind = kind;
        this.format = format;
        this.size = size;
        this.width = width;
        this.height = height;
        this.mips = mips;
        this.bufferBytes = bufferBytes;
        this.imported = imported;
        this.initStages = initStages;
        this.initAccess = initAccess;
        this.initLayout = initLayout;
        this.finalLayout = finalLayout;
        this.finalStages = finalStages;
        this.finalAccess = finalAccess;
        this.output = output;
        this.aliasable = aliasable;
    }

    public boolean image() {
        return kind == Kind.IMAGE;
    }

    /** a HISTORY resource (either version) */
    public boolean history() {
        return partner != null;
    }

    /** HISTORY: last frame's version of this history ({@code name@prev}); the resource itself when it already is */
    public Resource prev() {
        if (partner == null) throw new IllegalStateException(name + " is not a history resource");
        return historyPrev ? this : partner;
    }

    /** HISTORY: this frame's version */
    public Resource current() {
        if (partner == null) throw new IllegalStateException(name + " is not a history resource");
        return historyPrev ? partner : this;
    }

    public boolean isPrev() {
        return historyPrev;
    }

    /** SNAPSHOT: the copied image, or null */
    public Resource snapshotOf() {
        return snapshotOf;
    }

    /** layout the graph assumes at frame start (imported / history) */
    public int initLayout() {
        return initLayout;
    }

    public long initStages() {
        return initStages;
    }

    public long initAccess() {
        return initAccess;
    }

    /** layout the graph leaves an imported / history image in (UNDEFINED: wherever its last use left it) */
    public int finalLayout() {
        return finalLayout;
    }

    /**
     * the depth convention of this depth image (a snapshot carries its source's, a history version its
     * partner's); null for a colour image or a buffer.
     */
    public DepthConvention convention() {
        if (!depthFormat()) return null;
        return snapshotOf != null ? snapshotOf.convention() : convention != null ? convention : DepthConvention.STANDARD;
    }

    /** true when the convention was declared ({@link RenderGraph#convention}); only then is the clear value checked */
    public boolean conventionDeclared() {
        return snapshotOf != null ? snapshotOf.conventionDeclared() : convention != null;
    }

    public boolean depthFormat() {
        return isDepth(format);
    }

    public static boolean isDepth(int f) {
        return f == VK_FORMAT_D32_SFLOAT || f == VK_FORMAT_D24_UNORM_S8_UINT || f == VK_FORMAT_D16_UNORM || f == VK_FORMAT_X8_D24_UNORM_PACK32
                || f == VK_FORMAT_D32_SFLOAT_S8_UINT;
    }

    /** extent at frame size w x h */
    public int widthAt(int w) {
        return switch (size) {
            case FULL -> w;
            case HALF -> Math.max(1, (w + 1) / 2);
            case QUARTER -> Math.max(1, (w + 3) / 4);
            case ABSOLUTE -> width;
        };
    }

    public int heightAt(int h) {
        return switch (size) {
            case FULL -> h;
            case HALF -> Math.max(1, (h + 1) / 2);
            case QUARTER -> Math.max(1, (h + 3) / 4);
            case ABSOLUTE -> height;
        };
    }

    /** estimated bytes at frame size (mip chain included); the Vulkan executor uses the driver's requirements instead */
    public long bytesAt(int w, int h) {
        if (kind == Kind.BUFFER) return bufferBytes;
        long ww = widthAt(w), hh = heightAt(h), sum = 0;
        for (int m = 0; m < Math.max(1, mips); m++) {
            sum += ww * hh * bytesPerTexel(format);
            ww = Math.max(1, ww / 2);
            hh = Math.max(1, hh / 2);
        }
        return sum;
    }

    public static int bytesPerTexel(int f) {
        return switch (f) {
            case VK_FORMAT_R8_UNORM, VK_FORMAT_R8_UINT -> 1;
            case VK_FORMAT_R8G8_UNORM, VK_FORMAT_R16_SFLOAT, VK_FORMAT_R16_UINT, VK_FORMAT_D16_UNORM -> 2;
            case VK_FORMAT_R8G8B8A8_UNORM, VK_FORMAT_R8G8B8A8_SRGB, VK_FORMAT_B8G8R8A8_UNORM, VK_FORMAT_B8G8R8A8_SRGB, VK_FORMAT_R8G8B8A8_UINT,
                 VK_FORMAT_A2B10G10R10_UNORM_PACK32, VK_FORMAT_B10G11R11_UFLOAT_PACK32, VK_FORMAT_R16G16_SFLOAT, VK_FORMAT_R16G16_UNORM,
                 VK_FORMAT_R32_UINT, VK_FORMAT_R32_SFLOAT, VK_FORMAT_D32_SFLOAT, VK_FORMAT_D24_UNORM_S8_UINT, VK_FORMAT_X8_D24_UNORM_PACK32,
                 VK_FORMAT_R8G8B8A8_SNORM -> 4;
            case VK_FORMAT_R16G16B16A16_SFLOAT, VK_FORMAT_R16G16B16A16_UINT, VK_FORMAT_R32G32_UINT, VK_FORMAT_R32G32_SFLOAT,
                 VK_FORMAT_D32_SFLOAT_S8_UINT -> 8;
            case VK_FORMAT_R32G32B32A32_UINT, VK_FORMAT_R32G32B32A32_SFLOAT -> 16;
            default -> throw new IllegalArgumentException("render graph: no texel size for VkFormat " + f);
        };
    }

    @Override
    public String toString() {
        return name;
    }
}
