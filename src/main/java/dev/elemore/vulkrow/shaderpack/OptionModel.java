package dev.elemore.vulkrow.shaderpack;

import dev.elemore.vulkrow.shaderpack.iris.shaderpack.option.MergedBooleanOption;
import dev.elemore.vulkrow.shaderpack.iris.shaderpack.option.MergedStringOption;
import dev.elemore.vulkrow.shaderpack.iris.shaderpack.option.OptionLocation;
import dev.elemore.vulkrow.shaderpack.iris.shaderpack.option.OptionSet;
import dev.elemore.vulkrow.shaderpack.iris.shaderpack.option.OptionType;
import dev.elemore.vulkrow.shaderpack.iris.shaderpack.option.ShaderPackOptions;
import dev.elemore.vulkrow.shaderpack.iris.shaderpack.option.values.OptionValues;

import java.io.IOException;
import java.io.StringReader;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Properties;
import java.util.Set;
import java.util.TreeMap;

/**
 * Stage (iii): the pack's options. A read-only view over Iris's own option model
 * ({@link ShaderPackOptions}: {@code OptionAnnotatedSource} discovery per include-graph component, {@code OptionSet}
 * merging, {@code MutableOptionValues} from the saved file), ported in {@code shaderpack.iris}. The option lines of
 * the sources are rewritten by Iris too ({@link IrisFront#optionApplied}); this class only presents the result to
 * the dump and the options screen. The hand-written discovery rules that were here before are gone.
 */
public final class OptionModel {

    public enum Kind { BOOL, VALUE, CONST }

    public static final class Option {
        public final String name;
        public final Kind kind;
        public String defaultValue;
        public final List<String> values = new ArrayList<>();
        public String comment = "";
        public final Set<String> files = new LinkedHashSet<>();
        /** never true under Iris's model: a conflicting declaration drops the option (OptionSet.Builder), kept for the UI */
        public boolean ambiguous;
        public String constType;   // CONST only; Iris does not keep the GLSL type (null)

        Option(String name, Kind kind) {
            this.name = name;
            this.kind = kind;
        }
    }

    private final Map<String, Option> options = new TreeMap<>();
    /** effective value per option (default, or the saved one); booleans "true"/"false" */
    private final Map<String, String> values = new TreeMap<>();
    private final List<String> notes = new ArrayList<>();
    private final Map<String, String> savedUnknown = new TreeMap<>();
    private final Map<String, String> savedApplied = new TreeMap<>();

    public static boolean isSourceFile(String path) {
        String p = path.toLowerCase(java.util.Locale.ROOT);
        return p.endsWith(".glsl") || p.endsWith(".fsh") || p.endsWith(".vsh") || p.endsWith(".csh")
                || p.endsWith(".gsh") || p.endsWith(".tcs") || p.endsWith(".tes") || p.endsWith(".inc");
    }

    /** No options (a pack Iris refused). */
    public static OptionModel empty() {
        return new OptionModel();
    }

    /** The options Iris found, with Iris's values (saved file applied by Iris at load). */
    public static OptionModel fromIris(ShaderPackOptions spo, String savedText) {
        OptionModel m = new OptionModel();
        OptionSet set = spo.getOptionSet();
        OptionValues v = spo.getOptionValues();
        for (Map.Entry<String, MergedBooleanOption> e : set.getBooleanOptions().entrySet()) {
            Option o = new Option(e.getKey(), Kind.BOOL);
            o.defaultValue = Boolean.toString(e.getValue().getOption().getDefaultValue());
            o.values.add("true");
            o.values.add("false");
            o.comment = e.getValue().getOption().getComment().orElse("");
            for (OptionLocation l : e.getValue().getLocations())
                o.files.add(rel(l));
            m.options.put(o.name, o);
            m.values.put(o.name, Boolean.toString(v.getBooleanValueOrDefault(o.name)));
        }
        for (Map.Entry<String, MergedStringOption> e : set.getStringOptions().entrySet()) {
            var so = e.getValue().getOption();
            Option o = new Option(e.getKey(), so.getType() == OptionType.CONST ? Kind.CONST : Kind.VALUE);
            o.defaultValue = so.getDefaultValue();
            o.values.addAll(so.getAllowedValues());
            if (!o.values.contains(o.defaultValue))
                o.values.add(0, o.defaultValue);
            o.comment = so.getComment().orElse("");
            for (OptionLocation l : e.getValue().getLocations())
                o.files.add(rel(l));
            m.options.put(o.name, o);
            m.values.put(o.name, v.getStringValueOrDefault(o.name));
        }
        if (savedText != null) {
            Properties p = new Properties();
            try {
                p.load(new StringReader(savedText));
            } catch (IOException e) {
                m.notes.add("saved option file unreadable: " + e.getMessage());
            }
            for (String k : p.stringPropertyNames()) {
                if (m.options.containsKey(k))
                    m.savedApplied.put(k, m.values.get(k));
                else
                    m.savedUnknown.put(k, p.getProperty(k));
            }
        }
        return m;
    }

    private static String rel(OptionLocation l) {
        String s = l.filePath().getPathString();
        return s.startsWith("/") ? s.substring(1) : s;
    }

    /** Sets one option value in this view (the options screen; the pack is reloaded through Iris to apply it). */
    public void set(String name, String value) {
        if (options.containsKey(name))
            values.put(name, value);
    }

    public Map<String, Option> options() {
        return options;
    }

    public Map<String, String> values() {
        return values;
    }

    public List<String> notes() {
        return notes;
    }

    public Map<String, String> savedUnknown() {
        return savedUnknown;
    }

    public Map<String, String> savedApplied() {
        return savedApplied;
    }

    /** Option macros as the preprocessor of shaders.properties sees them: booleans on are defined (empty). */
    public Map<String, String> macroValues() {
        Map<String, String> m = new LinkedHashMap<>();
        for (Option o : options.values()) {
            String v = values.get(o.name);
            if (o.kind == Kind.BOOL) {
                if ("true".equals(v))
                    m.put(o.name, "");
            } else if (o.kind == Kind.VALUE) {
                m.put(o.name, v);
            }
        }
        return m;
    }
}
