// SPDX-License-Identifier: LGPL-3.0-only
package dev.elemore.vulkrow.shaderpack;

import com.google.common.collect.ImmutableList;
import dev.elemore.vulkrow.shaderpack.iris.Iris;
import dev.elemore.vulkrow.shaderpack.iris.IrisHost;
import dev.elemore.vulkrow.shaderpack.iris.IrisPackLoader;
import dev.elemore.vulkrow.shaderpack.iris.helpers.StringPair;
import dev.elemore.vulkrow.shaderpack.iris.shaderpack.ShaderPack;
import dev.elemore.vulkrow.shaderpack.iris.shaderpack.include.AbsolutePackPath;
import dev.elemore.vulkrow.shaderpack.iris.shaderpack.include.FileNode;

import java.io.IOException;
import java.io.StringReader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Comparator;
import java.util.HashMap;
import java.util.Map;
import java.util.Properties;
import java.util.stream.Stream;

/**
 * Iris's own pack loader ({@link ShaderPack}, ported in {@code shaderpack.iris}) run on a {@link PackSource}.
 * The front end takes from it what Iris decides: the option set and values, and every source file with the option
 * lines rewritten by Iris ({@code ShaderPackOptions.getIncludes()}), so options act exactly as under Iris. In-memory
 * packs (tests) are written to a temporary folder first, because Iris reads through {@link Path}s.
 */
public final class IrisFront implements AutoCloseable {
    public final ShaderPack pack;
    private final IrisPackLoader loader;
    private final Path tempDir;
    private final Map<String, String> texts = new HashMap<>();

    private IrisFront(IrisPackLoader loader, Path tempDir) {
        this.loader = loader;
        this.pack = loader.pack;
        this.tempDir = tempDir;
        pack.getShaderPackOptions().getIncludes().getNodes().forEach((p, node) -> texts.put(rel(p), join(node)));
        // everything Iris needs is read in the ShaderPack constructor (include graph, textures): release the zip / temp copy now
        try {
            close();
        } catch (IOException e) {
            Iris.logger.warn("Iris pack loader: could not close the pack file system: " + e);
        }
    }

    /** The text the front end compiles: Iris's option-applied lines when Iris read the file, else the raw file. */
    public String text(PackSource src, String packPath) {
        String t = texts.get(packPath);
        return t != null ? t : src.text(packPath);
    }

    /** Loads the pack as Iris would with the saved option text ({@code <pack>.txt}) and the standard macros. */
    public static IrisFront load(PackSource src, String savedOptions, Map<String, String> standardMacros, java.util.Set<String> usableFeatures) throws IOException {
        synchronized (IrisFront.class) {
            Iris.setHost(new IrisHost() {
                @Override
                public java.util.Set<String> usableFeatures() {
                    return usableFeatures;
                }

                @Override
                public java.util.List<StringPair> irisReplacements() {
                    java.util.List<StringPair> l = new java.util.ArrayList<>();
                    IrisDefines.defines().forEach((k, v) -> l.add(new StringPair(k, v)));
                    return l;
                }
            });
            return loadLocked(src, savedOptions, standardMacros);
        }
    }

    private static IrisFront loadLocked(PackSource src, String savedOptions, Map<String, String> standardMacros) throws IOException {
        Path packPath = null, temp = null;
        if (src.origin() != null && !src.origin().isEmpty() && Files.exists(Path.of(src.origin())))
            packPath = Path.of(src.origin());
        if (packPath == null) {
            temp = Files.createTempDirectory("vulkrow-iris-pack");
            Path shaders = temp.resolve("shaders");
            for (String p : src.paths()) {
                Path f = shaders.resolve(p);
                Files.createDirectories(f.getParent());
                Files.write(f, src.bytes(p));
            }
            packPath = temp;
        }
        Map<String, String> changed = new HashMap<>();
        if (savedOptions != null) {
            Properties pr = new Properties();
            pr.load(new StringReader(savedOptions));
            pr.forEach((k, v) -> changed.put((String) k, (String) v));
        }
        ImmutableList.Builder<StringPair> env = ImmutableList.builder();
        // Iris's environment defines carry no IRIS_FEATURE_<flag>; ShaderPack adds them itself (every usable
        // flag for the properties files, only the pack's valid optional flags for GLSL). Vulkrow's GLSL macros keep theirs.
        StandardMacros.irisEnvironment(standardMacros).forEach((k, v) -> env.add(new StringPair(k, v)));
        try {
            return new IrisFront(IrisPackLoader.load(packPath, null, changed, env.build()), temp);
        } catch (IOException | RuntimeException e) {
            deleteTree(temp);
            throw e;
        }
    }

    /**
     * A source file as Iris hands it on: option declaration lines rewritten to the current values. Null when the
     * file is not reachable from any program (Iris never reads it; the caller falls back to the raw text).
     */
    public String optionApplied(String packPath) {
        return texts.get(packPath);
    }

    private static String rel(AbsolutePackPath p) {
        String s = p.getPathString();
        return s.startsWith("/") ? s.substring(1) : s;
    }

    private static String join(FileNode node) {
        StringBuilder b = new StringBuilder();
        for (String l : node.getLines())
            b.append(l).append('\n');
        return b.toString();
    }

    @Override
    public void close() throws IOException {
        loader.close();
        deleteTree(tempDir);
    }

    private static void deleteTree(Path p) throws IOException {
        if (p == null || !Files.exists(p))
            return;
        try (Stream<Path> s = Files.walk(p)) {
            for (Path x : (Iterable<Path>) s.sorted(Comparator.reverseOrder())::iterator)
                Files.delete(x);
        }
    }

    static String utf8(byte[] b) {
        return new String(b, StandardCharsets.UTF_8);
    }
}
