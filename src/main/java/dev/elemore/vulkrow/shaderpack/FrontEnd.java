package dev.elemore.vulkrow.shaderpack;

import dev.elemore.vulkrow.shaderpack.PackGlsl.Stage;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.concurrent.ConcurrentHashMap;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * The pack front end: stages (i) file system, (ii) properties and id maps, (iii) options,
 * (iv) programs, (v) source assembly ({@link Cpp}), (vi) translation ({@link PackGlsl}) and shaderc, each a
 * function of the previous one's output, each dumped to JSON so a failure is attributable to one stage.
 * Pure: reads the pack, writes only into the output folder given (or nothing).
 */
public final class FrontEnd {

    public record Config(StandardMacros.Env env, String savedOptions, boolean compile, Path outDir) {}

    /** One compiled unit: a raster program or one compute file. */
    public static final class Unit {
        public final String dir;
        public final String program;
        public final String id;            // dir/program[.csh name]
        public final boolean compute;
        public final boolean enabled;
        /** why the unit is not drawn: "toggle" (program.*.enabled) or a named reason; null = served */
        public final String offReason;
        public final Map<Stage, String> paths = new LinkedHashMap<>();
        public final Map<Stage, PackGlsl.Unit> parsed = new LinkedHashMap<>();
        public final Map<Stage, List<Cpp.Origin>> origins = new LinkedHashMap<>();
        public final Map<Stage, List<String>> includes = new LinkedHashMap<>();
        public PackGlsl.Result result;
        public final Map<Stage, byte[]> spirv = new LinkedHashMap<>();
        public String failStage;          // null = pass
        public String failMessage;
        public String failClass;
        public final List<String> notes = new ArrayList<>();
        public final List<String> warnings = new ArrayList<>();

        Unit(String dir, String program, String id, boolean compute, boolean enabled, StandardMacros.LodPath lod) {
            this.dir = dir;
            this.program = program;
            this.id = id;
            this.compute = compute;
            String why = unservedReason(program, lod);
            this.offReason = why != null ? why : enabled ? null : "switched off by program." + program + ".enabled";
            this.enabled = enabled && why == null;
        }

        public boolean passed() {
            return failStage == null;
        }

        void fail(String stage, String cls, String msg) {
            if (failStage == null) {
                failStage = stage;
                failClass = (enabled ? "" : "[off] ") + cls;
                failMessage = msg;
            }
        }
    }

    public static final class PackResult {
        public PackSource pack;
        public OptionModel options;
        public PackProperties properties;
        public ProgramSet programs;
        public IdMaps idMaps;
        public PackCustomUniforms customUniforms;
        public Map<String, Integer> bindings;
        public final List<Unit> units = new ArrayList<>();
        public final List<String> packErrors = new ArrayList<>();
        public Map<String, String> macros;
        /** Iris's own view of the pack (ported loader); null when Iris refused it */
        public dev.elemore.vulkrow.shaderpack.iris.shaderpack.ShaderPack iris;
        /** which program set draws Vulkrow's LODs (vista_* or dh_*), NONE without LODs or LOD programs */
        public StandardMacros.LodPath lodPath = StandardMacros.LodPath.NONE;
        public long millis;
    }

    private FrontEnd() {}

    /**
     * Programs a pack ships for another mod's renderer, which Vulkrow does not drive. They are still translated
     * and compiled (so the report shows what they would need) but a failure does not fail the pack.
     */
    public static String unservedReason(String program) {
        return unservedReason(program, StandardMacros.LodPath.NONE);
    }

    /**
     * the LOD path decides which LOD program set is served. dh_* draw Vulkrow's LODs on the DH path (the program set
     * Iris exposes for Distant Horizons; Vulkrow pulls the vertices from its own LOD buffers), vista_* on the VISTA path.
     */
    public static String unservedReason(String program, StandardMacros.LodPath lod) {
        if (program.startsWith("clrwl_"))
            return "Colorwheel (Flywheel's Iris bridge) program: its clrwl_* functions come from that mod at link time";
        if (program.startsWith("dh_") && lod != StandardMacros.LodPath.DH)
            return lod == StandardMacros.LodPath.VISTA ? "LODs drawn by this pack's vista_* programs (vista_* before dh_*)"
                    : "Distant Horizons-style LOD program: Vulkrow's LODs are off (no LOD renderer), nothing to draw";
        if (program.startsWith("vista_") && lod != StandardMacros.LodPath.VISTA)
            return lod == StandardMacros.LodPath.DH ? "LODs drawn by this pack's dh_* programs (LOD path forced to dh)"
                    : "Vista LOD program: Vulkrow's LODs are off, nothing to draw";
        if (program.startsWith("voxy_"))
            return "Voxy program (Voxy is unsupported under Vulkrow)";
        if (ProgramSet.family(program) == ProgramSet.Family.EXTRA)
            return "not an Iris program name: drawn only if another mod registers it (e.g. Photon 1.4 gbuffers_voxels)";
        return null;
    }

    public static PackResult run(PackSource pack, Config cfg) {
        long t0 = System.nanoTime();
        PackResult res = new PackResult();
        res.pack = pack;
        res.lodPath = StandardMacros.lodPath(cfg.env(), pack);
        Map<String, String> std = StandardMacros.of(cfg.env(), res.lodPath);
        res.macros = std;

        // (iii) options first: the properties files are preprocessed with option macros. Iris's own loader
        // (ported, shaderpack.iris) reads the pack: option discovery, saved values and the option-line rewrite of every
        // source are Iris's; a pack Iris refuses to load is refused here too.
        IrisFront front;
        try {
            front = IrisFront.load(pack, cfg.savedOptions(), std, cfg.env().features());
        } catch (Exception e) {
            res.packErrors.add(IrisRefusal.describe(e));
            res.options = OptionModel.empty();
            res.properties = PackProperties.empty();
            res.millis = (System.nanoTime() - t0) / 1_000_000;
            if (cfg.outDir() != null) {
                try {
                    PackDump.write(res, cfg.outDir());
                } catch (IOException ex) {
                    res.packErrors.add("could not write the dump: " + ex);
                }
            }
            return res;
        }
        res.iris = front.pack;
        res.options = OptionModel.fromIris(front.pack.getShaderPackOptions(), cfg.savedOptions());
        // (ii)
        res.properties = PackProperties.fromIris(pack, front.pack, std, res.options);
        // Iris's own verdict on iris.features.required (ShaderPack: FeatureFlags.isInvalid per flag, device answer
        // through IrisHost); the flags are named as the pack wrote them
        if (front.pack.getUnsupportedReason() != null) {
            List<String> bad = new ArrayList<>();
            for (String f : front.pack.getShaderProperties().getRequiredFeatureFlags())
                if (dev.elemore.vulkrow.shaderpack.iris.features.FeatureFlags.isInvalid(f))
                    bad.add(f);
            res.packErrors.add(IrisRefusal.requiredFeatures(bad, front.pack.getUnsupportedReason()));
        }
        // shaders.properties sees IRIS_FEATURE_<flag> for every served flag; GLSL sources and the
        // id maps see it only for the pack's own valid iris.features.optional flags (Iris ShaderPack:170-173 vs 246-252)
        Map<String, String> srcStd = StandardMacros.sourceView(std, res.properties.featuresOptional, cfg.env().features());
        List<String> overLimit = IrisDump.overLimitDrawBuffers(front.pack);
        if (!overLimit.isEmpty())
            res.packErrors.add(IrisRefusal.colorBuffers(overLimit));
        // Iris's ShaderPack throws, so the pack
        // is already refused above with Iris's message
        res.idMaps = IdMaps.fromIris(pack, front.pack.getIdMap()); // Iris's IdMap
        // the declarations are Iris's (ShaderProperties -> CustomUniforms.Builder); Iris builds them when it
        // creates the pipeline; an exception there (a dependency cycle: "Circular reference detected") fails the pipeline
        // and Iris runs without the pack. Same outcome here
        dev.elemore.vulkrow.shaderpack.iris.uniforms.custom.CustomUniforms.Builder irisCu = front.pack.getShaderProperties().getCustomUniforms();
        IrisCustomEval cuEval = null;
        try {
            cuEval = new IrisCustomEval(PackCustomUniforms.of(irisCu, null, null).declJson());
        } catch (RuntimeException e) {
            res.packErrors.add(IrisRefusal.customUniforms(e));
        }
        res.customUniforms = PackCustomUniforms.of(irisCu, pack.text("shaders.properties"), cuEval);
        // (iv)
        // which programs are switched off is Iris's decision (ShaderPack: the current profile's disabled programs plus
        // program.<path>.enabled evaluated by BooleanParser); every toggle key Iris knows is listed so the dump shows it
        Map<String, Boolean> toggles = new LinkedHashMap<>();
        front.pack.getShaderProperties().getConditionallyEnabledPrograms().keySet().forEach(k -> toggles.put(k, true));
        front.pack.getDisabledPrograms().forEach(k -> toggles.put(k, false));
        Map<String, List<String>> dims = new LinkedHashMap<>();
        front.pack.getDimensionMap().forEach((id, folder) -> {
            String n = id.getNamespace().equals("*") || id.getName().equals("*") ? "*" : id.toString();
            List<String> l = dims.computeIfAbsent(folder, k -> new ArrayList<>());
            if (!l.contains(n))
                l.add(n);
        });
        res.programs = ProgramSet.discover(pack, dims, toggles);

        // (v) assemble every unit
        // Iris's activeFeatures (required + optional flags, FeatureFlags.getValue) decide whether .tcs/.tes are read
        boolean tessListed = front.pack.hasFeature(dev.elemore.vulkrow.shaderpack.iris.features.FeatureFlags.TESSELLATION_SHADERS);
        boolean readTess = tessListed && cfg.env().features().contains("TESSELLATION_SHADERS");
        for (Map.Entry<String, Map<String, ProgramSet.Program>> d : res.programs.byDir.entrySet()) {
            for (ProgramSet.Program p : d.getValue().values()) {
                if (!p.stages.isEmpty()) {
                    Unit u = new Unit(p.dir, p.name, p.id(), false, p.enabled, res.lodPath);
                    p.stages.forEach((k, v) -> {
                        // Tessellation: Iris reads .tcs/.tes only when the pack lists TESSELLATION_SHADERS (or the
                        // old spelling) in iris.features.required/optional (ProgramSet:59, ShaderPack.activeFeatures); Vulkrow also
                        // needs the device feature (served set). Otherwise they are ignored and the program runs without them
                        if (!readTess && (k.equals("tess_control") || k.equals("tess_eval")))
                            u.notes.add(v + " ignored: tessellation stages are read only with TESSELLATION_SHADERS, which "
                                    + (tessListed ? "this device does not serve (no tessellationShader, or -Dvulkrow.pack.tess=off)" : "the pack does not list"));
                        else
                            u.paths.put(Stage.of(k), v);
                    });
                    u.notes.addAll(p.notes);
                    res.units.add(u);
                }
                // Iris's source provider answers null per FILE path ("world0/deferred4_a"), so program.<dir>/<name>_<x>.enabled
                // switches one compute (Photon SH_SKYLIGHT -> deferred4_a) and readComputeArray stops the _a.._z chain at the first
                // missing or disabled letter; <name>.csh goes with program.<dir>/<name> (ShaderPack:271-276, ProgramSet.readComputeArray)
                boolean chain = true;
                for (String c : p.computes) {
                    String file = c.substring(c.lastIndexOf('/') + 1);
                    String base = file.endsWith(".csh") ? file.substring(0, file.length() - 4) : file;
                    boolean on = toggles.getOrDefault((p.dir.isEmpty() ? "" : p.dir + "/") + base, true);
                    if (!base.equals(p.name)) { // a lettered compute
                        on &= chain;
                        chain = on;
                    }
                    Unit u = new Unit(p.dir, p.name, (p.dir.isEmpty() ? "" : p.dir + "/") + file, true, on, res.lodPath);
                    u.paths.put(Stage.COMPUTE, c);
                    res.units.add(u);
                }
            }
        }
        if (!res.packErrors.isEmpty()) {
            res.millis = (System.nanoTime() - t0) / 1_000_000;
            if (cfg.outDir() != null) {
                try {
                    PackDump.write(res, cfg.outDir());
                } catch (IOException e) {
                    res.packErrors.add("could not write the dump: " + e);
                }
            }
            return res;
        }

        Map<String, String> glslMacros = new LinkedHashMap<>(srcStd);
        glslMacros.putAll(StandardMacros.glslOnly());
        // Iris (ShaderPack: supportsColorCorrection) adds COLOR_SPACE_<space> = ordinal to the GLSL environment
        if (front.pack.getShaderProperties().supportsColorCorrection().orElse(false))
            for (dev.elemore.vulkrow.shaderpack.iris.pathways.colorspace.ColorSpace cs : dev.elemore.vulkrow.shaderpack.iris.pathways.colorspace.ColorSpace.values())
                glslMacros.put("COLOR_SPACE_" + cs.name(), String.valueOf(cs.ordinal()));
        StandardMacros.LodPath lodPath = res.lodPath;
        res.units.parallelStream().forEach(u -> assemble(pack, u, glslMacros, front, lodPath));

        // pack-wide binding table for samplers and images (stable: standard names fixed, the rest sorted)
        Set<String> opaque = new TreeSet<>();
        for (Unit u : res.units)
            for (PackGlsl.Unit pu : u.parsed.values())
                for (PackGlsl.Decl dcl : pu.decls)
                    if (dcl.kind.equals("sampler") || dcl.kind.equals("image"))
                        opaque.add(dcl.name);
        res.bindings = bindingTable(opaque);
        Map<String, Integer> table = res.bindings;

        // (vi) translate + compile
        Map<String, String> imageFormats = new LinkedHashMap<>();
        res.properties.images.forEach((name, m) -> imageFormats.put(name, String.valueOf(m.get("internalFormat"))));
        res.units.parallelStream().forEach(u -> translate(u, table::get, imageFormats, cfg.compile()));
        res.millis = (System.nanoTime() - t0) / 1_000_000;
        if (cfg.outDir() != null) {
            try {
                PackDump.write(res, cfg.outDir());
            } catch (IOException e) {
                res.packErrors.add("could not write the dump: " + e);
            }
        }
        return res;
    }

    /** Standard sampler/image names at fixed bindings 1..; pack-specific names from 128 in name order. */
    static Map<String, Integer> bindingTable(Set<String> names) {
        Map<String, Integer> m = new LinkedHashMap<>();
        int b = 1;
        for (String s : UniformCatalog.STANDARD_SAMPLERS)
            m.put(s, b++);
        int next = 128;
        for (String n : names)
            if (!m.containsKey(n))
                m.put(n, next++);
        return Collections.unmodifiableMap(m);
    }

    /** {@code -Dvulkrow.pack.cpp=true} preprocesses with Vulkrow's own {@link Cpp} (the reference oracle) instead of Iris's jcpp. */
    private static volatile boolean VULKROW_CPP = Boolean.getBoolean("vulkrow.pack.cpp");

    /** test access: switch the GLSL preprocessor (true = Vulkrow's {@link Cpp}, the reference; false = Iris's jcpp) */
    public static void useVulkrowCppForTest(boolean vulkrowCpp) {
        VULKROW_CPP = vulkrowCpp;
    }

    private static void assemble(PackSource pack, Unit u, Map<String, String> macros, IrisFront iris, StandardMacros.LodPath lod) {
        for (Map.Entry<Stage, String> e : u.paths.entrySet()) {
            Cpp.IncludeResolver resolver = (from, path) -> {
                String base = from.contains("/") ? from.substring(0, from.lastIndexOf('/')) : "";
                String norm = PackSource.normalise(base, path);
                if (norm == null)
                    throw new Cpp.CppException(from, 0, "#include \"" + path + "\" leaves shaders/");
                String exact = pack.resolve(norm);
                if (exact == null)
                    return null;
                return new String[]{exact, iris.text(pack, exact)};
            };
            String source = e.getValue().equals(ProgramSet.LEGACY_VERTEX_PATH) ? ProgramSet.LEGACY_VERTEX : iris.text(pack, e.getValue());
            String preprocessed;
            try {
                if (VULKROW_CPP) { // the reference: Vulkrow's own preprocessor (taken includes only, Vulkrow's directive rules)
                    Cpp cpp = new Cpp(resolver, false);
                    macros.forEach(cpp::define);
                    cpp.run(e.getValue(), source);
                    u.origins.put(e.getKey(), cpp.origins());
                    u.includes.put(e.getKey(), cpp.includes());
                    u.notes.addAll(cpp.notes());
                    preprocessed = cpp.text();
                } else { // Iris's include expansion + JcppProcessor
                    IrisGlsl.Result r = IrisGlsl.run(e.getValue(), source, macros, resolver);
                    u.origins.put(e.getKey(), r.origins());
                    u.includes.put(e.getKey(), r.includes());
                    u.notes.addAll(r.notes());
                    preprocessed = r.text();
                }
            } catch (Cpp.CppException ex) {
                u.fail("preprocess", classOf("preprocess", ex.getMessage()), ex.getMessage());
                return;
            } catch (RuntimeException ex) {
                u.fail("preprocess", "preprocess: internal error", e.getValue() + ": " + ex);
                return;
            }
            try {
                String text = preprocessed;
                boolean[] cov = new boolean[3];
                if (lod == StandardMacros.LodPath.VISTA && u.program.startsWith("vista_")) {
                    text = LodPull.rewriteCoverage(text, cov); // coverage mask / fade are buffers under Vulkrow
                    if (e.getKey() == Stage.FRAGMENT)
                        text = LodPull.rewriteLevelChoice(text, cov); // per-column level choice
                }
                PackGlsl.Unit pu = PackGlsl.analyze(e.getKey(), text);
                if (PackGlsl.entityIdProgram(u.program) && PackGlsl.implicitEntityIds(pu) > 0) // Iris supplies them itself
                    u.notes.add(e.getKey() + ": entityId / blockEntityId / currentRenderedItemId used undeclared: supplied (Iris EntityPatcher)");
                if (cov[0] || cov[1] || cov[2])
                    LodPull.addCoverage(pu, cov[0], cov[1], cov[2]);
                if (lod == StandardMacros.LodPath.DH && u.program.startsWith("dh_") && e.getKey() == Stage.VERTEX)
                    LodPull.apply(pu); // a dh_* vertex stage pulls Vulkrow's LOD quads
                if (lod == StandardMacros.LodPath.DH && u.program.startsWith("dh_") && e.getKey() == Stage.FRAGMENT)
                    LodPull.applyFragment(pu); // one LOD level per column, as Vulkrow's own LOD shaders
                if (lod == StandardMacros.LodPath.VISTA && u.program.startsWith("vista_") && e.getKey() == Stage.VERTEX)
                    LodPull.noInputs(pu); // vista_* pull their own quads: no vertex input
                if (e.getKey() == Stage.FRAGMENT && alphaTested(u.program))
                    pu.alphaTestHook = true; // Iris' per-draw alpha test (PackGlsl.ALPHA_TEST_MEMBER)
                // Iris VERTEX_ALPHA (raw-vertex-alpha varying) and new-lines widening, decided per program source
                pu.vertexAlphaHook = PackGlsl.vertexAlphaProgram(u.program);
                pu.newLinesHook = e.getKey() == Stage.VERTEX && PackGlsl.newLinesProgram(u.program);
                u.parsed.put(e.getKey(), pu);
            } catch (PackGlsl.TranslateException ex) {
                String where = where(u, e.getKey(), ex.line);
                u.fail("parse", classOf("parse", ex.getMessage()), where + ": " + ex.getMessage());
                return;
            } catch (RuntimeException ex) {
                u.fail("parse", "parse: internal error", e.getValue() + ": " + ex);
                return;
            }
        }
    }

    /** the world-geometry programs Iris alpha-tests (not composite/deferred/final, not shadowcomp, not LOD programs) */
    static boolean alphaTested(String program) {
        String p = program.contains("/") ? program.substring(program.lastIndexOf('/') + 1) : program;
        return p.startsWith("gbuffers_") || (p.startsWith("shadow") && !p.startsWith("shadowcomp"));
    }

    /** test access to {@link #alphaTested} */
    public static boolean alphaTestedForTest(String program) {
        return alphaTested(program);
    }

    static String where(Unit u, Stage s, int line) {
        List<Cpp.Origin> o = u.origins.get(s);
        if (o == null || line <= 0 || line > o.size())
            return u.paths.getOrDefault(s, "?") + (line > 0 ? " (unit line " + line + ")" : "");
        Cpp.Origin x = o.get(line - 1);
        return x.file() + ":" + x.line();
    }

    private static final Pattern SHADERC_LINE = Pattern.compile("^[^:\n]*:(\\d+): (error|warning): (.*)$", Pattern.MULTILINE);

    private static void translate(Unit u, PackGlsl.PackBindings bindings, Map<String, String> imageFormats, boolean compile) {
        if (!u.passed())
            return;
        try {
            u.result = PackGlsl.translate(u.parsed, bindings, imageFormats);
        } catch (PackGlsl.TranslateException ex) {
            Stage s = ex.stage == null ? u.paths.keySet().iterator().next() : ex.stage;
            u.fail("translate", classOf("translate", ex.getMessage()), where(u, s, ex.line) + ": " + ex.getMessage());
            return;
        } catch (RuntimeException ex) {
            StackTraceElement[] st = ex.getStackTrace();
            u.fail("translate", "translate: internal error", ex + (st.length > 0 ? " at " + st[0] : ""));
            return;
        }
        u.notes.addAll(u.result.notes);
        if (!compile)
            return;
        for (Map.Entry<Stage, String> e : u.result.glsl.entrySet()) {
            PackCompiler.Compiled c = PackCompiler.compile(e.getKey(), e.getValue(), u.id + "." + e.getKey().key);
            if (c.error() != null) {
                // first error line, mapped back to the pack file
                Matcher m = SHADERC_LINE.matcher(c.error());
                String msg = c.error().strip();
                String mapped = null;
                while (m.find()) {
                    if (!m.group(2).equals("error"))
                        continue;
                    int outLine = Integer.parseInt(m.group(1));
                    int hl = u.result.headerLines.get(e.getKey());
                    String loc;
                    if (outLine <= hl) {
                        loc = "<vulkrow header line " + outLine + ">";
                    } else {
                        int unitLine = outLine - hl;
                        List<Cpp.Origin> o = u.origins.get(e.getKey());
                        loc = unitLine <= o.size() ? where(u, e.getKey(), unitLine) : "<vulkrow main wrapper>";
                    }
                    String src = sourceLine(e.getValue(), outLine);
                    mapped = loc + ": " + m.group(3) + (src.isEmpty() ? "" : "  [" + src + "]");
                    break;
                }
                u.fail("compile:" + e.getKey().key, classOf("compile", mapped == null ? msg : mapped), mapped == null ? msg : mapped);
                return;
            }
            if (!c.warnings().isBlank())
                u.warnings.add(e.getKey().key + ": " + c.warnings().strip());
            u.spirv.put(e.getKey(), c.spirv());
        }
        checkInterfaces(u);
    }

    /** every input location of {@code next} must be written by an output of {@code prev} with the same type */
    private static boolean pairInterface(Unit u, List<SpirvReflect.Var> prev, List<SpirvReflect.Var> next, String pn, String nn) {
        if (prev == null || next == null)
            return true;
        Map<Integer, SpirvReflect.Var> outs = new java.util.HashMap<>();
        for (SpirvReflect.Var v : prev)
            if (v.storage().equals("out") && !v.builtin() && v.location() >= 0)
                outs.put(v.location(), v);
        for (SpirvReflect.Var v : next) {
            if (!v.storage().equals("in") || v.builtin() || v.location() < 0)
                continue;
            SpirvReflect.Var o = outs.get(v.location());
            if (o == null) {
                u.fail("interface", "interface: " + nn + " input without a " + pn + " output", nn + " input " + v.name()
                        + " at location " + v.location() + " is not written by the " + pn + " stage");
                return false;
            }
            // a geometry stage's inputs are per-vertex arrays of the vertex outputs ("int32[3]" reads "int32"); TESS: so are the
            // tcs / tes inputs and the tcs outputs, except patch varyings
            boolean arrIn = (nn.equals("geometry") || nn.equals("tess_control") || nn.equals("tess_eval")) && !v.patch();
            String want = arrIn ? v.type().replaceFirst("\\[\\d+\\]$", "") : v.type();
            String have = pn.equals("tess_control") && !o.patch() ? o.type().replaceFirst("\\[\\d+\\]$", "") : o.type();
            if (!have.equals(want) || o.patch() != v.patch()) {
                u.fail("interface", "interface: varying type mismatch", "location " + v.location() + ": " + pn + " writes "
                        + o.name() + " " + o.type() + ", " + nn + " reads " + v.name() + " " + v.type());
                return false;
            }
        }
        return true;
    }

    /**
     * Pairs the compiled stages: each fragment input location must be written by a vertex output of the same
     * type, and the bindings in the modules must be the ones the reflection record names.
     */
    static void checkInterfaces(Unit u) {
        Map<Stage, List<SpirvReflect.Var>> refl = new LinkedHashMap<>();
        try {
            u.spirv.forEach((s, b) -> refl.put(s, SpirvReflect.read(b)));
        } catch (RuntimeException ex) {
            u.fail("interface", "interface: SPIR-V unreadable", ex.toString());
            return;
        }
        // with a geometry stage the pairs are vertex -> geometry and geometry -> fragment; TESS: the chain is
        // vertex -> tess_control -> tess_eval [-> geometry] -> fragment, each adjacent pair one interface
        List<Stage> chain = new java.util.ArrayList<>();
        for (Stage s : List.of(Stage.VERTEX, Stage.TESS_CONTROL, Stage.TESS_EVAL, Stage.GEOMETRY, Stage.FRAGMENT))
            if (refl.containsKey(s))
                chain.add(s);
        for (int i = 0; i + 1 < chain.size(); i++)
            if (!pairInterface(u, refl.get(chain.get(i)), refl.get(chain.get(i + 1)), chain.get(i).key, chain.get(i + 1).key))
                return;
        // every descriptor the modules declare must be in the reflection record at the same set/binding
        Map<String, int[]> declared = new java.util.HashMap<>();
        for (PackGlsl.Binding b : u.result.samplers)
            declared.put(b.name(), new int[]{b.set(), b.binding()});
        for (PackGlsl.Binding b : u.result.images)
            declared.put(b.name(), new int[]{b.set(), b.binding()});
        for (List<SpirvReflect.Var> l : refl.values())
            for (SpirvReflect.Var v : l) {
                if (!v.storage().equals("uniform_constant") || v.binding() < 0)
                    continue;
                String n = v.name();
                if (n.startsWith("vulkrow_u_"))
                    n = n.substring("vulkrow_u_".length());          // renamed pack variable ("texture")
                else if (n.endsWith("_vulkrow"))
                    n = n.substring(0, n.length() - "_vulkrow".length()); // keyword collision rename
                int[] want = declared.get(n);
                if (want == null || want[0] != v.set() || want[1] != v.binding()) {
                    u.fail("interface", "interface: descriptor not in the reflection record", v.name() + " set " + v.set()
                            + " binding " + v.binding() + " (record: " + (want == null ? "none" : want[0] + "/" + want[1]) + ")");
                    return;
                }
            }
    }

    static String sourceLine(String text, int line) {
        int i = 0;
        for (int k = 1; k < line && i >= 0; k++)
            i = text.indexOf('\n', i) + 1;
        if (i < 0 || i >= text.length())
            return "";
        int e = text.indexOf('\n', i);
        String s = (e < 0 ? text.substring(i) : text.substring(i, e)).strip();
        return s.length() > 160 ? s.substring(0, 160) + "..." : s;
    }

    /** A failure class: the message with names, numbers and paths taken out, so failures group by cause. */
    static String classOf(String stage, String msg) {
        String m = msg;
        int bracket = m.indexOf("  [");
        if (bracket > 0)
            m = m.substring(0, bracket);
        m = m.replaceAll("^[^ ]*:\\d+: ", "");
        m = m.replaceAll("'[^']*'", "'X'");
        m = m.replaceAll("\"[^\"]*\"", "\"X\"");
        m = m.replaceAll("\\b\\d+\\b", "N");
        m = m.replaceAll("(uniform|sampler|varying|image|option|macro) \\w+", "$1 X");
        return stage + ": " + m.strip();
    }

    static String read(Path p) {
        try {
            return Files.readString(p, StandardCharsets.UTF_8);
        } catch (IOException e) {
            return null;
        }
    }

    /** Units grouped by failure class. */
    public static Map<String, List<Unit>> failureClasses(PackResult r) {
        Map<String, List<Unit>> m = new TreeMap<>();
        for (Unit u : r.units)
            if (!u.passed())
                m.computeIfAbsent(u.failClass, k -> new ArrayList<>()).add(u);
        return m;
    }
}
