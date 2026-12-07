// SPDX-License-Identifier: LGPL-3.0-only
package dev.elemore.vulkrow.shaderpack.iris.gl;

import dev.elemore.vulkrow.shaderpack.iris.Iris;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.FloatBuffer;

/**
 * seam: the calls the ported Iris uniform and texture classes make on Iris's
 * GL render system. Uniform uploads go to the bound {@link #bindUniformTarget target}: in Vulkrow a uniform "location" is the
 * byte offset of the member in the program's std140 uniform block (the pack UBO), so {@code glUniform*} becomes a store
 * at that offset. A negative location (GL's -1, "not active") is ignored, as GL ignores it. Vulkrow-authored.
 */
public final class IrisRenderSystem {
    private static final ThreadLocal<ByteBuffer> TARGET = new ThreadLocal<>();

    private IrisRenderSystem() {}

    /** Bind the std140 block the next uniform uploads on this thread go to (null unbinds). */
    public static void bindUniformTarget(ByteBuffer block) {
        TARGET.set(block == null ? null : block.duplicate().order(ByteOrder.nativeOrder()));
    }

    private static ByteBuffer t(int location, int bytes) {
        ByteBuffer b = TARGET.get();
        return b == null || location < 0 || location + bytes > b.capacity() ? null : b;
    }

    public static void uniform1f(int l, float x) { ByteBuffer b = t(l, 4); if (b != null) b.putFloat(l, x); }
    public static void uniform2f(int l, float x, float y) { ByteBuffer b = t(l, 8); if (b != null) { b.putFloat(l, x); b.putFloat(l + 4, y); } }
    public static void uniform3f(int l, float x, float y, float z) { ByteBuffer b = t(l, 12); if (b != null) { b.putFloat(l, x); b.putFloat(l + 4, y); b.putFloat(l + 8, z); } }
    public static void uniform4f(int l, float x, float y, float z, float w) { ByteBuffer b = t(l, 16); if (b != null) { b.putFloat(l, x); b.putFloat(l + 4, y); b.putFloat(l + 8, z); b.putFloat(l + 12, w); } }
    public static void uniform1i(int l, int x) { ByteBuffer b = t(l, 4); if (b != null) b.putInt(l, x); }
    public static void uniform2i(int l, int x, int y) { ByteBuffer b = t(l, 8); if (b != null) { b.putInt(l, x); b.putInt(l + 4, y); } }
    public static void uniform3i(int l, int x, int y, int z) { ByteBuffer b = t(l, 12); if (b != null) { b.putInt(l, x); b.putInt(l + 4, y); b.putInt(l + 8, z); } }
    public static void uniform4i(int l, int x, int y, int z, int w) { ByteBuffer b = t(l, 16); if (b != null) { b.putInt(l, x); b.putInt(l + 4, y); b.putInt(l + 8, z); b.putInt(l + 12, w); } }

    /** GL column-major mat4 (transpose false) = std140 mat4 (four vec4 columns). */
    public static void uniformMatrix4fv(int l, boolean transpose, FloatBuffer m) {
        ByteBuffer b = t(l, 64);
        if (b == null) return;
        for (int c = 0; c < 4; c++)
            for (int r = 0; r < 4; r++)
                b.putFloat(l + (c * 4 + r) * 4, transpose ? m.get(m.position() + r * 4 + c) : m.get(m.position() + c * 4 + r));
    }

    public static void uniformMatrix4fv(int l, boolean transpose, float[] m) {
        uniformMatrix4fv(l, transpose, FloatBuffer.wrap(m));
    }

    public static void uniformMatrix4(int l, boolean transpose, FloatBuffer m) { uniformMatrix4fv(l, transpose, m); }

    public static boolean supportsBufferBlending() { return Iris.host().supportsBufferBlending(); }

    /** GL texture uploads have no Vulkrow equivalent here: custom textures are uploaded by the Vulkan backend. */
    public static void texImage1D(int texture, int target, int level, int internalFormat, int w, int border, int format, int type, ByteBuffer px) { noGl("texImage1D"); }
    public static void texImage2D(int texture, int target, int level, int internalFormat, int w, int h, int border, int format, int type, ByteBuffer px) { noGl("texImage2D"); }
    public static void texImage3D(int texture, int target, int level, int internalFormat, int w, int h, int d, int border, int format, int type, ByteBuffer px) { noGl("texImage3D"); }

    private static void noGl(String what) {
        throw new IllegalStateException("Iris pack loader: " + what + " is a GL call; Vulkrow uploads pack textures through its Vulkan backend");
    }
}
