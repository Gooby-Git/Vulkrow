package dev.elemore.vulkrow.shaderpack;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;

/**
 * Stage (ii): {@code shaders.properties} interpreted (OptiFine shaders.properties doc + Iris feature doc).
 * Read twice: once preprocessed with standard + option macros (most keys), once with standard macros only for
 * the keys OptiFine reads "without option macros" (version, oldLighting, separateAo, sliders, profiles, screen).
 * Every key lands in exactly one category; anything Vulkrow does not know stays in {@code flags} untouched.
 */
public final class PackProperties implements Json.Dumpable {

    public static final Set<String> BLEND_FACTORS = Set.of("ZERO", "ONE", "SRC_COLOR", "ONE_MINUS_SRC_COLOR", "DST_COLOR",
            "ONE_MINUS_DST_COLOR", "SRC_ALPHA", "ONE_MINUS_SRC_ALPHA", "DST_ALPHA", "ONE_MINUS_DST_ALPHA", "SRC_ALPHA_SATURATE");
    public static final Set<String> ALPHA_FUNCS = Set.of("NEVER", "LESS", "EQUAL", "LEQUAL", "GREATER", "NOTEQUAL", "GEQUAL", "ALWAYS");

    /** one key of the preprocessed shaders.properties (Iris's OrderBackedProperties); line 0: Iris keeps no line numbers */
    record Entry(String key, String value, String file, int line) {}


    public final Map<String, List<String>> screens = new LinkedHashMap<>();
    public final Map<String, String> screenColumns = new LinkedHashMap<>();
    public final List<String> sliders = new ArrayList<>();
    public final Map<String, List<String>> profiles = new LinkedHashMap<>();
    public final Map<String, String> programToggles = new LinkedHashMap<>();
    public final Map<String, Boolean> programEnabled = new LinkedHashMap<>();
    public final Map<String, Object> alphaTest = new LinkedHashMap<>();
    public final Map<String, Object> blend = new LinkedHashMap<>();
    public final Map<String, Object> scale = new LinkedHashMap<>();
    public final Map<String, Object> sizeBuffer = new LinkedHashMap<>();
    public final Map<String, Boolean> flip = new LinkedHashMap<>();
    public final Map<String, String> textures = new LinkedHashMap<>();
    public final Map<String, String> customTextures = new LinkedHashMap<>();
    public final Map<String, Map<String, Object>> images = new LinkedHashMap<>();
    public final Map<String, Map<String, Object>> bufferObjects = new LinkedHashMap<>();
    public final List<String> featuresRequired = new ArrayList<>();
    public final List<String> featuresOptional = new ArrayList<>();
    public final Map<String, String> flags = new TreeMap<>();
    public final Map<String, String> flatKeys = new TreeMap<>();
    public final List<String> notes = new ArrayList<>();
    /** every customTexture / texture key written anywhere in the file, live or not: name -> "file:line" (diagnostics) */
    public final Map<String, String> texturesAnyBranch = new LinkedHashMap<>();

    /**
     * the properties as Iris's own loader read them: the key/value pairs come from Iris's jcpp-preprocessed
     * shaders.properties (ShaderProperties, option and environment macros applied by Iris), program toggles from Iris's
     * BooleanParser, feature flags from Iris's raw-text read. Vulkrow only sorts the pairs into the dump's fields.
     */
    public static PackProperties fromIris(PackSource pack, dev.elemore.vulkrow.shaderpack.iris.shaderpack.ShaderPack iris,
                                          Map<String, String> standard, OptionModel options) {
        PackProperties pp = new PackProperties();
        String text = pack.text("shaders.properties");
        var sp = iris.getShaderProperties();
        if (text == null || sp.vulkrowPreprocessed == null) {
            pp.notes.add("no shaders.properties");
            return pp;
        }
        pp.irisValues = iris.getShaderPackOptions().getOptionValues();
        String[] raw = text.split("\n");
        for (int i = 0; i < raw.length; i++) {
            java.util.regex.Matcher m = java.util.regex.Pattern.compile("^\\s*(customTexture|texture)\\.([\\w.]+)\\s*[=:]").matcher(raw[i]);
            if (m.find())
                pp.texturesAnyBranch.putIfAbsent(m.group(1).equals("texture") ? "texture." + m.group(2) : m.group(2), "shaders.properties:" + (i + 1));
        }
        // screens, sliders, profiles: Iris reads them from the ORIGINAL text (ShaderProperties: "we don't want any weird
        // preprocessor changes to be applied to the screen/value layout")
        pp.sliders.addAll(sp.getSliderOptions());
        sp.getMainScreenOptions().ifPresent(l -> pp.screens.put("", new ArrayList<>(l)));
        sp.getMainScreenColumnCount().ifPresent(c -> pp.screenColumns.put("", String.valueOf(c)));
        sp.getSubScreenOptions().forEach((k, l) -> pp.screens.put(k, new ArrayList<>(l)));
        sp.getSubScreenColumnCount().forEach((k, c) -> pp.screenColumns.put(k, String.valueOf(c)));
        sp.getProfiles().forEach((k, l) -> pp.profiles.put(k, new ArrayList<>(l)));
        java.util.Properties pre = new dev.elemore.vulkrow.shaderpack.iris.shaderpack.option.OrderBackedProperties();
        try {
            pre.load(new java.io.StringReader(sp.vulkrowPreprocessed));
        } catch (java.io.IOException ex) {
            pp.notes.add("preprocessed shaders.properties unreadable: " + ex.getMessage());
        }
        Map<String, String> all = new LinkedHashMap<>(standard);
        all.putAll(options.macroValues());
        pre.forEach((ko, vo) -> {
            String k = (String) ko, v = (String) vo;
            if (k.startsWith("version.") || k.equals("oldLighting") || k.equals("separateAo")) {
                pp.flatKeys.put(k, v);
                return;
            }
            if (k.equals("sliders") || k.equals("screen") || k.startsWith("screen.") || k.startsWith("profile.")
                    || k.equals("iris.features.required") || k.equals("iris.features.optional"))
                return;
            try {
                pp.classify(k, v, new Entry(k, v, "shaders.properties", 0), all);
            } catch (RuntimeException ex) {
                pp.notes.add("shaders.properties: " + k + ": " + ex.getMessage());
            }
        });
        pp.featuresRequired.addAll(sp.getRequiredFeatureFlags());
        pp.featuresOptional.addAll(sp.getOptionalFeatureFlags());
        return pp;
    }

    /** Nothing read (a pack Iris's loader refused). */
    public static PackProperties empty() {
        PackProperties pp = new PackProperties();
        pp.notes.add("not read: the pack was refused");
        return pp;
    }

    /** when set, program toggles are evaluated by Iris's BooleanParser against Iris's option values */
    private dev.elemore.vulkrow.shaderpack.iris.shaderpack.option.values.OptionValues irisValues;

    private void classify(String k, String v, Entry e, Map<String, String> macros) {
        if (k.startsWith("program.") && k.endsWith(".enabled")) {
            String prog = k.substring(8, k.length() - 8);
            programToggles.put(prog, v);
            programEnabled.put(prog, dev.elemore.vulkrow.shaderpack.iris.shaderpack.parsing.BooleanParser.parse(v, irisValues));
        } else if (k.startsWith("alphaTest.")) {
            String prog = k.substring(10);
            List<String> w = words(v);
            // PACKLINT: Iris (ShaderProperties alphaTest handler) takes "off" AND "false" as AlphaTest.ALWAYS, and a directive
            // with more than two words with a warning (first two used). Vulkrow threw on "false": Bliss's alphaTest.gbuffers_water /
            // weather / skybasic / skytextured = false kept the vanilla alpha test
            if (w.size() == 1 && (w.get(0).equalsIgnoreCase("off") || w.get(0).equals("false"))) {
                alphaTest.put(prog, "off");
            } else if (w.size() >= 2 && ALPHA_FUNCS.contains(w.get(0))) {
                if (w.size() > 2)
                    notes.add("shaders.properties: " + k + ": '" + v + "' has more than two words: the first two are used (as Iris)");
                alphaTest.put(prog, Json.obj("func", w.get(0), "ref", Double.parseDouble(w.get(1))));
            } else {
                throw new IllegalArgumentException("bad alphaTest '" + v + "'");
            }
        } else if (k.startsWith("blend.")) {
            String rest = k.substring(6);
            List<String> w = words(v);
            if (w.size() == 1 && w.get(0).equalsIgnoreCase("off")) {
                blend.put(rest, "off");
            } else if (w.size() == 4 && BLEND_FACTORS.containsAll(w)) {
                blend.put(rest, w);
            } else {
                throw new IllegalArgumentException("bad blend '" + v + "'");
            }
        } else if (k.startsWith("scale.")) {
            List<Double> d = new ArrayList<>();
            for (String s : words(v))
                d.add(Double.parseDouble(s));
            if (d.isEmpty() || d.size() > 3)
                throw new IllegalArgumentException("bad scale '" + v + "'");
            scale.put(k.substring(6), d);
        } else if (k.startsWith("size.buffer.")) {
            List<String> d = words(v);
            if (d.size() != 2)
                throw new IllegalArgumentException("bad size.buffer '" + v + "'");
            for (String s : d)
                Double.parseDouble(s);
            sizeBuffer.put(k.substring(12), d); // a value with '.' is relative to the render size (OptiFine doc)
        } else if (k.startsWith("flip.")) {
            flip.put(k.substring(5), Boolean.parseBoolean(v.trim()));
        } else if (k.startsWith("texture.")) {
            textures.put(k.substring(8), v);
        } else if (k.startsWith("customTexture.")) {
            customTextures.put(k.substring(14), v);
        } else if (k.startsWith("image.")) {
            // Iris ShaderProperties image.* (LGPL-3.0, 12ea3bf1, logic ported): sampler "none" = image
            // unit only; relative = 2D from words 6/7; absolute: 7 words = TEXTURE_1D, 8 = 2D, 9 = 3D (a depth of 1 stays 3D);
            // any other count is refused (Iris logs and skips the line); at most 16 images (Iris drops the 17th onward)
            List<String> w = words(v);
            if (w.size() < 7)
                throw new IllegalArgumentException("image needs 'sampler format internalFormat pixelType clear relative w [h [d]]', got '" + v + "'");
            if (images.size() > 15)
                throw new IllegalArgumentException("only 16 images are allowed (Iris), dropped image " + k.substring(6));
            Map<String, Object> m = new LinkedHashMap<>();
            if (!w.get(0).equals("none"))
                m.put("sampler", w.get(0));
            m.put("format", w.get(1));
            m.put("internalFormat", w.get(2));
            m.put("pixelType", w.get(3));
            m.put("clearEachFrame", Boolean.parseBoolean(w.get(4)));
            boolean rel = Boolean.parseBoolean(w.get(5));
            m.put("relative", rel);
            if (rel && w.size() < 8)
                throw new IllegalArgumentException("relative image needs a width and a height scale, got '" + v + "'");
            if (!rel && w.size() > 9)
                throw new IllegalArgumentException("unknown image type (Iris: 7, 8 or 9 words), got '" + v + "'");
            List<Double> size = new ArrayList<>();
            for (String s : w.subList(6, rel ? 8 : w.size()))
                size.add(Double.parseDouble(s));
            m.put("size", size);
            m.put("dimensions", rel ? 2 : size.size());
            images.put(k.substring(6), m);
        } else if (k.startsWith("bufferObject.")) {
            List<String> w = words(v);
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("bytes", Long.parseLong(w.get(0)));
            if (w.size() >= 4) {
                m.put("relative", Boolean.parseBoolean(w.get(1)));
                m.put("scale", List.of(Double.parseDouble(w.get(2)), Double.parseDouble(w.get(3))));
            }
            bufferObjects.put(k.substring(13), m);
        } else if (k.startsWith("uniform.") || k.startsWith("variable.")) {
            // custom uniforms are Iris's (CustomUniforms.Builder -> PackCustomUniforms)
        } else if (k.equals("iris.features.required")) {
            featuresRequired.addAll(words(v));
        } else if (k.equals("iris.features.optional")) {
            featuresOptional.addAll(words(v));
        } else {
            flags.put(k, v);
        }
    }

    static List<String> words(String v) {
        List<String> l = new ArrayList<>();
        for (String s : v.trim().split("\\s+"))
            if (!s.isEmpty())
                l.add(s);
        return l;
    }

    @Override
    public Object toJson() {
        Map<String, Object> m = new LinkedHashMap<>();
        Map<String, Object> ui = new LinkedHashMap<>();
        ui.put("screens", screens);
        ui.put("columns", screenColumns);
        ui.put("sliders", sliders);
        ui.put("profiles", profiles);
        m.put("optionScreen", ui);
        Map<String, Object> toggles = new LinkedHashMap<>();
        programToggles.forEach((p, e) -> toggles.put(p, Json.obj("expr", e, "enabled", programEnabled.get(p))));
        m.put("programToggles", toggles);
        m.put("alphaTest", alphaTest);
        m.put("blend", blend);
        m.put("scale", scale);
        m.put("sizeBuffer", sizeBuffer);
        m.put("flip", flip);
        m.put("textures", textures);
        m.put("customTextures", customTextures);
        m.put("texturesAnyBranch", texturesAnyBranch);
        m.put("images", images);
        m.put("bufferObjects", bufferObjects);
        m.put("features", Json.obj("required", featuresRequired, "optional", featuresOptional,
                "unservedRequired", featuresRequired.stream().filter(f -> !StandardMacros.served().contains(f)).toList(),
                "unservedOptional", featuresOptional.stream().filter(f -> !StandardMacros.served().contains(f)).toList(),
                "unknown", java.util.stream.Stream.concat(featuresRequired.stream(), featuresOptional.stream())
                        .filter(f -> !StandardMacros.KNOWN_FEATURES.contains(f)).distinct().toList()));
        m.put("flatKeys", flatKeys);
        m.put("flags", flags);
        m.put("notes", notes);
        return m;
    }

    @SuppressWarnings("unused")
    private static List<String> list(String... s) {
        return Arrays.asList(s);
    }
}
