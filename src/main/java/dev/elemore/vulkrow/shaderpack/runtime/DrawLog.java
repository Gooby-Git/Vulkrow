package dev.elemore.vulkrow.shaderpack.runtime;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import dev.elemore.vulkrow.shaderpack.Json;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.IdentityHashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.zip.Deflater;
import java.util.zip.GZIPInputStream;
import java.util.zip.GZIPOutputStream;

/**
 * the world pass of ONE frame as an ordered event log, so a gate pose replays offline from the frame's start
 * (shadow + gbuffers included) instead of from a stage's finished targets. Minecraft-free (game and lavapipe replay).
 * <p>Recorded inside {@link WorldPass} (field {@link WorldPass#rec}, null = off: one null check per call) plus one game-side
 * call per substituted draw ({@link #vertices}: the draw's CPU vertex bytes). Contents:
 * <ul>
 *   <li>calls: begin / afterSky / opaque(casters) / casters{ / casters-be / casters} / opaqueTail / handCapture / hand{ / hand} /
 *       translucent / end, in game order;</li>
 *   <li>bind: every {@link WorldPass#onBind} argument + Iris phase ({@link DrawIds#phase}) + the result (the replay checks it);</li>
 *   <li>draw: what the {@link WorldPass.DrawSource} answered during {@link WorldPass#beforeDraw} / {@link WorldPass#beforeRun}
 *       (matrices, texture id, ids, fog), the result, then the vertex bytes, count, primitive (3 = triangles, 4 = quads, as the
 *       renderer indexes them), aux kind + terrain ids;</li>
 *   <li>textures: each draw texture once (id, size, RGBA8 levels as the renderer holds them);</li>
 *   <li>terrain: the frame's {@link PackFrameInputs#geometry()} batches as wide-terrain bytes (in game: read back from the
 *       area buffers by the indirect commands of the frame).</li>
 * </ul>
 * Files beside frame.json: {@code drawlog.json} (events, index) + {@code drawlog.bin.gz} (all bytes).
 */
public final class DrawLog {

    public static final String SCHEMA = "vulkrow.drawlog.v1";

    /** one recorded event; {@code o} = op, the rest per op (see the class comment) */
    public static final class Event {
        public final String op;
        public final Map<String, Object> f = new LinkedHashMap<>();
        /** draw: the DrawSource answers in call order: [method, value] */
        public final List<Object[]> src = new ArrayList<>();
        /** draw: vertex bytes (after {@link #vertices}) */
        public byte[] verts;

        Event(String op) {
            this.op = op;
        }
    }

    /** a draw texture: RGBA8 levels, level 0 first */
    public record Texture(int id, int width, int height, List<byte[]> levels) {}

    /** reads the pixels of a renderer texture (game: GPU read-back of the VulkanImage incl. mips; tests: their own pixels) */
    public interface TexturePixels {
        Texture read(int id, Object tex);
    }

    public final List<Event> events = new ArrayList<>();
    public final Map<Integer, Texture> textures = new LinkedHashMap<>();
    /** terrain snapshots (a call's {@code geo} field indexes this list; a new one whenever the inputs' list or version changes) */
    public final List<List<PackFrameInputs.Geometry>> terrain = new ArrayList<>();
    private Object lastGeo;
    private long lastGeoVersion = Long.MIN_VALUE;
    /** false once a limit was hit or a draw could not be recorded: the log is unusable (written with "complete": false) */
    public boolean complete = true;
    public String why = "";
    public long bytes;
    /** bytes bound for vertex + texture data (-Dvulkrow.pack.drawlogMaxMiB, default 1024) */
    public static final long MAX_BYTES = Math.max(16L, Long.getLong("vulkrow.pack.drawlogMaxMiB", 1024L)) << 20;

    private final TexturePixels pixels;
    private final Map<Object, int[]> texIds = new IdentityHashMap<>(); // renderer texture -> {id, key low bits}
    private final Map<Object, Integer> keyIds = new IdentityHashMap<>();
    private Event pending; // the draw waiting for its vertices

    public DrawLog(TexturePixels pixels) {
        this.pixels = pixels;
    }

    // ------------------------------------------------------------------------------------------------ recording

    public void call(String op) {
        events.add(new Event(op));
    }

    public void call(String op, boolean flag) {
        Event e = new Event(op);
        e.f.put("flag", flag);
        events.add(e);
    }

    public void bind(Object key, String shader, List<String> elements, int topology, boolean depthTest, boolean depthWrite, boolean cull,
                     boolean blend, int srcRgb, int dstRgb, int srcA, int dstA, boolean inWorld, WorldPass.DrawState ds, boolean result) {
        Event e = new Event("bind");
        Integer k = keyIds.get(key);
        if (k == null)
            keyIds.put(key, k = keyIds.size());
        e.f.put("key", k);
        e.f.put("shader", shader);
        e.f.put("elements", elements == null ? null : new ArrayList<>(elements));
        e.f.put("state", List.of(topology, depthTest ? 1 : 0, depthWrite ? 1 : 0, cull ? 1 : 0, blend ? 1 : 0, srcRgb, dstRgb, srcA, dstA, inWorld ? 1 : 0));
        e.f.put("ds", List.of((double) ds.glDepthFunc(), (double) ds.colorMask(), (double) ds.biasConstant(), (double) ds.biasSlope(), (double) ds.blendOp()));
        e.f.put("phase", DrawIds.phase);
        e.f.put("celestialSkipped", WorldPass.celestialSkipped);
        e.f.put("result", result);
        events.add(e);
    }

    /** start of a draw (or run): the DrawSource answers follow through {@link #source} */
    public Event draw(boolean run) {
        Event e = new Event(run ? "run" : "draw");
        e.f.put("runSet", DrawIds.runSet);
        events.add(e);
        return e;
    }

    public void drawResult(Event e, boolean result) {
        e.f.put("result", result);
        e.f.put("auxKind", AuxStream.kind);
        e.f.put("terrainIds", AuxStream.terrainIds);
        pending = result ? e : null; // a run (split) draws its own vertex range too
    }

    /** the game's draw of the pending substituted draw: CPU vertex bytes at {@code data}'s position, primitive 3 or 4 */
    public void vertices(ByteBuffer data, int vertexSize, int vertexCount, int primVerts) {
        Event e = pending;
        pending = null;
        if (e == null || !complete)
            return;
        int n = vertexSize * vertexCount;
        if (n < 0 || data.remaining() < n) {
            fail("draw vertex data shorter than " + n + " bytes");
            return;
        }
        if (!budget(n))
            return;
        e.verts = new byte[n];
        data.duplicate().get(e.verts);
        e.f.put("vertexSize", vertexSize);
        e.f.put("vertexCount", vertexCount);
        e.f.put("prim", primVerts);
    }

    /** a recording DrawSource around the game's: every answer is logged into the current draw event */
    public WorldPass.DrawSource source(WorldPass.DrawSource real, Event[] cur) {
        return new WorldPass.DrawSource() {
            public void modelView(double[] out) {
                real.modelView(out);
                put("mv", out.clone());
            }

            public void projection(double[] out) {
                real.projection(out);
                put("pj", out.clone());
            }

            public Object texture() {
                Object t = real.texture();
                put("tex", t == null ? -1 : texId(t, real));
                return t;
            }

            public long textureKey(Object tex) {
                return real.textureKey(tex);
            }

            public int importTexture(Object tex) {
                return real.importTexture(tex);
            }

            public void ids(Map<String, double[]> out) {
                real.ids(out);
                Map<String, double[]> c = new LinkedHashMap<>();
                out.forEach((k, v) -> c.put(k, v.clone()));
                put("ids", c);
            }

            public boolean drawFog(float[] out6) {
                boolean ok = real.drawFog(out6);
                put("fog", ok ? out6.clone() : null);
                return ok;
            }

            void put(String m, Object v) {
                if (cur[0] != null)
                    cur[0].src.add(new Object[]{m, v});
            }
        };
    }

    private int texId(Object t, WorldPass.DrawSource real) {
        long key = real.textureKey(t);
        int[] id = texIds.get(t);
        if (id != null && id[1] == (int) key)
            return id[0];
        int nid = nextTex++;
        texIds.put(t, new int[]{nid, (int) key});
        if (complete) {
            Texture tx = pixels == null ? null : pixels.read(nid, t);
            if (tx == null)
                fail("texture " + nid + " could not be read back");
            else {
                long b = 0;
                for (byte[] l : tx.levels())
                    b += l.length;
                if (budget(b))
                    textures.put(nid, tx);
            }
        }
        return nid;
    }

    private int nextTex;

    /**
     * a world-pass call that hands the executor {@code in}: records which terrain snapshot it saw (byte geometry only; an
     * indirect batch must have been read back into bytes by the game side first)
     */
    public void call(String op, PackFrameInputs in, boolean flag) {
        Event e = new Event(op);
        e.f.put("flag", flag);
        List<PackFrameInputs.Geometry> g = in.geometry();
        if (g != lastGeo || in.geometryVersion() != lastGeoVersion) {
            lastGeo = g;
            lastGeoVersion = in.geometryVersion();
            List<PackFrameInputs.Geometry> snap = new ArrayList<>();
            for (PackFrameInputs.Geometry x : g) {
                if (x.vertices() == null) {
                    fail("terrain batch " + x.geometryClass() + " has no vertex bytes (indirect batch not read back)");
                    break;
                }
                if (!budget(x.vertices().remaining()))
                    break;
                ByteBuffer copy = ByteBuffer.allocate(x.vertices().remaining()).order(ByteOrder.LITTLE_ENDIAN); // the game reuses its buffers
                copy.put(x.vertices().duplicate()).flip();
                snap.add(new PackFrameInputs.Geometry(x.geometryClass(), x.layout(), copy, x.quads(), x.origin().clone(), null,
                        x.uniforms() == null ? null : new LinkedHashMap<>(x.uniforms())));
            }
            terrain.add(snap);
        }
        e.f.put("geo", terrain.size() - 1);
        if (op.equals("begin")) {
            if (in.camera() != null)
                e.f.put("camera", jsonValue(in.camera().snapshot()));
            if (in.lod() != null)
                e.f.put("lod", true); // LOD inputs are not recorded: the replay runs without LODs (stated in its output)
        }
        events.add(e);
    }

    private boolean budget(long n) {
        bytes += n;
        if (bytes > MAX_BYTES) {
            fail("draw log over " + (MAX_BYTES >> 20) + " MiB");
            return false;
        }
        return true;
    }

    public void fail(String w) {
        if (complete)
            why = w;
        complete = false;
    }

    // ------------------------------------------------------------------------------------------------ file format

    public void write(Path dir) throws IOException {
        Files.createDirectories(dir);
        ByteArrayOutputStream raw = new ByteArrayOutputStream();
        List<Object> ev = new ArrayList<>();
        try (OutputStream os = Files.newOutputStream(dir.resolve("drawlog.bin.gz"));
             GZIPOutputStream gz = new GZIPOutputStream(os, 1 << 16) {{ def.setLevel(Deflater.BEST_SPEED); }}) {
            long[] at = {0};
            for (Event e : events) {
                Map<String, Object> m = new LinkedHashMap<>();
                m.put("op", e.op);
                m.putAll(e.f);
                if (!e.src.isEmpty()) {
                    List<Object> s = new ArrayList<>();
                    for (Object[] c : e.src)
                        s.add(List.of(c[0], jsonValue(c[1])));
                    m.put("src", s);
                }
                if (e.verts != null) {
                    m.put("v", List.of(at[0], e.verts.length));
                    gz.write(e.verts);
                    at[0] += e.verts.length;
                }
                ev.add(m);
            }
            List<Object> tx = new ArrayList<>();
            for (Texture t : textures.values()) {
                List<Object> lv = new ArrayList<>();
                for (byte[] l : t.levels()) {
                    lv.add(List.of(at[0], l.length));
                    gz.write(l);
                    at[0] += l.length;
                }
                tx.add(Json.obj("id", t.id(), "w", t.width(), "h", t.height(), "levels", lv));
            }
            List<Object> ter = new ArrayList<>();
            byte[] buf = new byte[1 << 16];
            for (List<PackFrameInputs.Geometry> snap : terrain) {
                List<Object> sl = new ArrayList<>();
                for (PackFrameInputs.Geometry g : snap) {
                    ByteBuffer b = g.vertices().duplicate();
                    long off = at[0];
                    int len = b.remaining();
                    while (b.hasRemaining()) {
                        int n = Math.min(buf.length, b.remaining());
                        b.get(buf, 0, n);
                        gz.write(buf, 0, n);
                    }
                    at[0] += len;
                    Map<String, Object> gm = new LinkedHashMap<>();
                    gm.put("class", g.geometryClass());
                    gm.put("layout", g.layout());
                    gm.put("quads", g.quads());
                    gm.put("origin", jsonValue(g.origin()));
                    gm.put("v", List.of(off, len));
                    if (g.uniforms() != null)
                        gm.put("uniforms", jsonValue(g.uniforms()));
                    sl.add(gm);
                }
                ter.add(sl);
            }
            Map<String, Object> top = new LinkedHashMap<>();
            top.put("schema", SCHEMA);
            top.put("complete", complete);
            top.put("why", why);
            top.put("bytes", at[0]);
            top.put("events", ev);
            top.put("textures", tx);
            top.put("terrain", ter);
            Files.writeString(dir.resolve("drawlog.json"), Json.write(top), StandardCharsets.UTF_8);
        }
    }

    static Object jsonValue(Object v) {
        if (v instanceof double[] d) {
            List<Double> l = new ArrayList<>(d.length);
            for (double x : d)
                l.add(x);
            return l;
        }
        if (v instanceof float[] d) {
            List<Double> l = new ArrayList<>(d.length);
            for (float x : d)
                l.add((double) x);
            return l;
        }
        if (v instanceof Map<?, ?> m) {
            Map<String, Object> o = new LinkedHashMap<>();
            m.forEach((k, x) -> o.put(String.valueOf(k), jsonValue(x)));
            return o;
        }
        return v;
    }

    /** a read log: events as JSON objects (the replay interprets them), bytes resolved */
    public static final class Read {
        public final JsonObject index;
        public final List<JsonObject> events = new ArrayList<>();
        public final Map<Integer, Texture> textures = new LinkedHashMap<>();
        public final List<List<PackFrameInputs.Geometry>> terrain = new ArrayList<>();
        private final byte[] blob;

        Read(JsonObject index, byte[] blob) {
            this.index = index;
            this.blob = blob;
        }

        public byte[] bytes(JsonArray v) {
            long off = v.get(0).getAsLong();
            int len = v.get(1).getAsInt();
            byte[] b = new byte[len];
            System.arraycopy(blob, (int) off, b, 0, len);
            return b;
        }

        public boolean complete() {
            return index.get("complete").getAsBoolean();
        }
    }

    public static boolean present(Path dir) {
        return Files.isRegularFile(dir.resolve("drawlog.json"));
    }

    public static Read read(Path dir) throws IOException {
        JsonObject j = JsonParser.parseString(Files.readString(dir.resolve("drawlog.json"), StandardCharsets.UTF_8)).getAsJsonObject();
        if (!SCHEMA.equals(j.get("schema").getAsString()))
            throw new IOException("not an " + SCHEMA + " draw log");
        long total = j.get("bytes").getAsLong();
        if (total > MAX_BYTES || total > Integer.MAX_VALUE - 16)
            throw new IOException("draw log of " + (total >> 20) + " MiB exceeds " + (MAX_BYTES >> 20) + " MiB");
        byte[] blob = new byte[(int) total];
        try (InputStream is = new GZIPInputStream(Files.newInputStream(dir.resolve("drawlog.bin.gz")), 1 << 16)) {
            new java.io.DataInputStream(is).readFully(blob);
        }
        Read r = new Read(j, blob);
        for (JsonElement e : j.getAsJsonArray("events"))
            r.events.add(e.getAsJsonObject());
        for (JsonElement e : j.getAsJsonArray("textures")) {
            JsonObject t = e.getAsJsonObject();
            List<byte[]> lv = new ArrayList<>();
            for (JsonElement l : t.getAsJsonArray("levels"))
                lv.add(r.bytes(l.getAsJsonArray()));
            r.textures.put(t.get("id").getAsInt(), new Texture(t.get("id").getAsInt(), t.get("w").getAsInt(), t.get("h").getAsInt(), lv));
        }
        for (JsonElement se : j.getAsJsonArray("terrain")) {
            List<PackFrameInputs.Geometry> snap = new ArrayList<>();
            for (JsonElement e : se.getAsJsonArray()) {
                JsonObject g = e.getAsJsonObject();
                byte[] b = r.bytes(g.getAsJsonArray("v"));
                ByteBuffer vb = org.lwjgl.system.MemoryUtil.memAlloc(Math.max(1, b.length)).order(ByteOrder.LITTLE_ENDIAN); // read by address
                vb.put(b).flip();
                Map<String, double[]> u = null;
                if (g.has("uniforms")) {
                    u = new LinkedHashMap<>();
                    for (Map.Entry<String, JsonElement> ue : g.getAsJsonObject("uniforms").entrySet())
                        u.put(ue.getKey(), doubles(ue.getValue().getAsJsonArray()));
                }
                snap.add(new PackFrameInputs.Geometry(g.get("class").getAsString(), g.get("layout").getAsString(), vb,
                        g.get("quads").getAsInt(), doubles(g.getAsJsonArray("origin")), null, u));
            }
            r.terrain.add(snap);
        }
        return r;
    }

    public static double[] doubles(JsonArray a) {
        double[] d = new double[a.size()];
        for (int i = 0; i < d.length; i++)
            d[i] = a.get(i).getAsDouble();
        return d;
    }
}
