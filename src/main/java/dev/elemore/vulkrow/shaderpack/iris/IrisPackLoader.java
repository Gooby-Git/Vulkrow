// SPDX-License-Identifier: LGPL-3.0-only
// Copyright (c) the Iris contributors (IrisShaders/Iris), LGPL-3.0-only (NOTICE)
// Derived from Iris 12ea3bf1: common/src/main/java/net/irisshaders/iris/Iris.java (loadExternalShaderpack,
//   loadExternalZipShaderpack, tryReadConfigProperties)
// Modified by Vulkrow contributors (2026-12-03): static game state, GUI error screens and the write-back of the
//   options file removed; returns the ShaderPack and keeps the zip file system open until close().
package dev.elemore.vulkrow.shaderpack.iris;

import com.google.common.collect.ImmutableList;
import dev.elemore.vulkrow.shaderpack.iris.helpers.StringPair;
import dev.elemore.vulkrow.shaderpack.iris.shaderpack.ShaderPack;

import java.io.IOException;
import java.io.InputStream;
import java.nio.file.FileSystem;
import java.nio.file.FileSystems;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.Map;
import java.util.Optional;
import java.util.Properties;
import java.util.stream.Stream;

/** Loads a shader pack (folder or zip) the way Iris does and hands back Iris's {@link ShaderPack}. */
public final class IrisPackLoader implements AutoCloseable {
    public final ShaderPack pack;
    public final Path shadersRoot;
    public final boolean isZip;
    private final FileSystem zipFs;

    private IrisPackLoader(ShaderPack pack, Path root, boolean zip, FileSystem fs) {
        this.pack = pack;
        this.shadersRoot = root;
        this.isZip = zip;
        this.zipFs = fs;
    }

    /**
     * @param packPath   the pack folder or zip (Iris: shaderpacks/&lt;name&gt;)
     * @param configTxt  the saved option file (Iris: shaderpacks/&lt;name&gt;.txt), may be null or missing
     * @param overrides  options changed on top of the file (Iris: the GUI option queue), may be empty
     */
    public static IrisPackLoader load(Path packPath, Path configTxt, Map<String, String> overrides,
                                      ImmutableList<StringPair> environmentDefines) throws IOException {
        Path shaderPackPath;
        boolean isZip = false;
        FileSystem fs = null;
        if (!Files.isDirectory(packPath) && packPath.toString().endsWith(".zip")) {
            fs = FileSystems.newFileSystem(packPath, IrisPackLoader.class.getClassLoader());
            Optional<Path> p = findZipShaders(fs);
            if (p.isEmpty()) {
                fs.close();
                throw new IOException("Could not load the shaderpack \"" + packPath.getFileName() + "\" because it appears to lack a \"shaders\" directory");
            }
            shaderPackPath = p.get();
            isZip = true;
        } else {
            if (!Files.exists(packPath))
                throw new IOException("Failed to load the shaderpack \"" + packPath + "\" because it does not exist!");
            shaderPackPath = packPath.resolve("shaders");
        }
        if (!Files.exists(shaderPackPath)) {
            if (fs != null) fs.close();
            throw new IOException("Could not load the shaderpack \"" + packPath.getFileName() + "\" because it appears to lack a \"shaders\" directory");
        }
        Map<String, String> changed = new HashMap<>();
        readConfigProperties(configTxt).ifPresent(props -> props.forEach((k, v) -> changed.put((String) k, (String) v)));
        changed.putAll(overrides);
        try {
            return new IrisPackLoader(new ShaderPack(shaderPackPath, changed, environmentDefines, isZip), shaderPackPath, isZip, fs);
        } catch (IOException | RuntimeException e) {
            if (fs != null) fs.close();
            throw e;
        }
    }

    private static Optional<Path> findZipShaders(FileSystem zipSystem) throws IOException {
        Path root = zipSystem.getRootDirectories().iterator().next();
        Path potentialShaderDir = zipSystem.getPath("shaders");
        if (Files.exists(potentialShaderDir))
            return Optional.of(potentialShaderDir);
        try (Stream<Path> stream = Files.walk(root)) {
            return stream.filter(Files::isDirectory).filter(path -> path.endsWith("shaders")).findFirst();
        }
    }

    private static Optional<Properties> readConfigProperties(Path path) {
        if (path == null || !Files.exists(path))
            return Optional.empty();
        try (InputStream is = Files.newInputStream(path)) {
            Properties p = new Properties();
            p.load(is);
            return Optional.of(p);
        } catch (IOException e) {
            Iris.logger.error("Failed to read the shaderpack config file " + path, e);
            return Optional.empty();
        }
    }

    @Override
    public void close() throws IOException {
        if (zipFs != null)
            zipFs.close();
    }
}
