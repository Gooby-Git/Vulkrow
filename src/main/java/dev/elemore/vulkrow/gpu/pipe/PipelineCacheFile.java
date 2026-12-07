package dev.elemore.vulkrow.gpu.pipe;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.Arrays;

import static org.lwjgl.vulkan.VK10.VK_PIPELINE_CACHE_HEADER_VERSION_ONE;
import static org.lwjgl.vulkan.VK10.VK_UUID_SIZE;

/**
 * the on-disk pipeline cache of {@link PipelineService}. Pure codec (no Vulkan), never throws on bad input: a file
 * that is not exactly this build's, driver's and device's is dropped with a one-line reason and the service starts cold.
 * <pre>
 * "VULKROWPCF1" | u32 format version | u32 vendorID | u32 deviceID | 16 B driverUUID | 16 B pipelineCacheUUID
 * | u16 n + n B build id (UTF-8; the Vulkrow jar's SHA-256) | u32 payload length | 32 B SHA-256(payload) | payload
 * </pre>
 * The payload is the driver's vkGetPipelineCacheData blob; its own VkPipelineCacheHeaderVersionOne (vendor, device,
 * pipelineCacheUUID) is checked too before the driver ever sees it. All integers little-endian. Written to a temp file and
 * moved into place (a torn write is never read: the length and the hash both fail).
 */
public final class PipelineCacheFile {
    public static final byte[] MAGIC = "VULKROWPCF1".getBytes(StandardCharsets.US_ASCII);
    public static final int VERSION = 1;
    /** refuse to read more than this (a broken file must not allocate the heap away) */
    public static final int MAX_BYTES = 256 << 20;

    private PipelineCacheFile() {}

    /** what makes a cached blob valid: device, driver build, Vulkrow build */
    public record Identity(int vendorId, int deviceId, byte[] driverUuid, byte[] pipelineCacheUuid, String build) {
        public Identity {
            if (driverUuid.length != VK_UUID_SIZE || pipelineCacheUuid.length != VK_UUID_SIZE) throw new IllegalArgumentException("UUIDs are 16 bytes");
            if (build == null || build.isEmpty() || build.getBytes(StandardCharsets.UTF_8).length > 0xFFFF) throw new IllegalArgumentException("build id");
            driverUuid = driverUuid.clone();
            pipelineCacheUuid = pipelineCacheUuid.clone();
        }

        /** file name part: vendor, device, first 8 bytes of the driver UUID (one file per GPU + driver; build changes overwrite) */
        public String fileTag() {
            return String.format("%04x-%04x-%s", vendorId, deviceId, java.util.HexFormat.of().formatHex(driverUuid, 0, 8));
        }
    }

    /** {@code payload} null when rejected; {@code status} says why (or "loaded N KiB") */
    public record Loaded(byte[] payload, String status) {
        public boolean ok() {
            return payload != null;
        }
    }

    public static byte[] encode(Identity id, byte[] payload) {
        byte[] build = id.build().getBytes(StandardCharsets.UTF_8);
        ByteBuffer b = ByteBuffer.allocate(headerSize(build.length) + payload.length).order(ByteOrder.LITTLE_ENDIAN);
        b.put(MAGIC).putInt(VERSION).putInt(id.vendorId()).putInt(id.deviceId()).put(id.driverUuid()).put(id.pipelineCacheUuid());
        b.putShort((short) build.length).put(build).putInt(payload.length).put(sha256(payload)).put(payload);
        return b.array();
    }

    static int headerSize(int buildLen) {
        return MAGIC.length + 4 + 4 + 4 + VK_UUID_SIZE + VK_UUID_SIZE + 2 + buildLen + 4 + 32;
    }

    public static Loaded decode(byte[] file, Identity expect) {
        if (file == null) return reject("no file");
        try {
            if (file.length < headerSize(0)) return reject("short file");
            ByteBuffer b = ByteBuffer.wrap(file).order(ByteOrder.LITTLE_ENDIAN);
            byte[] magic = new byte[MAGIC.length];
            b.get(magic);
            if (!Arrays.equals(magic, MAGIC)) return reject("not an Vulkrow pipeline cache");
            int version = b.getInt();
            if (version != VERSION) return reject("format version " + version);
            if (b.getInt() != expect.vendorId() || b.getInt() != expect.deviceId()) return reject("other GPU");
            byte[] u = new byte[VK_UUID_SIZE];
            b.get(u);
            if (!Arrays.equals(u, expect.driverUuid())) return reject("other driver (driverUUID)");
            b.get(u);
            if (!Arrays.equals(u, expect.pipelineCacheUuid())) return reject("other driver build (pipelineCacheUUID)");
            int bl = b.getShort() & 0xFFFF;
            if (bl > b.remaining()) return reject("truncated");
            byte[] build = new byte[bl];
            b.get(build);
            if (!new String(build, StandardCharsets.UTF_8).equals(expect.build())) return reject("Vulkrow build changed");
            if (b.remaining() < 4 + 32) return reject("truncated");
            int len = b.getInt();
            byte[] hash = new byte[32];
            b.get(hash);
            if (len < 0 || len != b.remaining()) return reject("truncated or padded (payload " + len + ", file has " + b.remaining() + ")");
            byte[] payload = new byte[len];
            b.get(payload);
            if (!MessageDigest.isEqual(hash, sha256(payload))) return reject("corrupt (hash)");
            String why = driverHeaderMismatch(payload, expect);
            if (why != null) return reject(why);
            return new Loaded(payload, "loaded " + (len >> 10) + " KiB");
        } catch (RuntimeException e) {
            return reject("unreadable: " + e);
        }
    }

    /** null when {@code blob} starts with this device's VkPipelineCacheHeaderVersionOne, else why not */
    public static String driverHeaderMismatch(byte[] blob, Identity id) {
        if (blob.length < 16 + VK_UUID_SIZE) return "driver blob too short (" + blob.length + " B)";
        ByteBuffer b = ByteBuffer.wrap(blob).order(ByteOrder.LITTLE_ENDIAN);
        if (b.getInt(0) < 16 + VK_UUID_SIZE || b.getInt(4) != VK_PIPELINE_CACHE_HEADER_VERSION_ONE) return "driver blob header version " + b.getInt(4);
        if (b.getInt(8) != id.vendorId() || b.getInt(12) != id.deviceId()) return "driver blob of another GPU";
        for (int i = 0; i < VK_UUID_SIZE; i++)
            if (blob[16 + i] != id.pipelineCacheUuid()[i]) return "driver blob of another driver build";
        return null;
    }

    /** reads and decodes; never throws */
    public static Loaded read(Path file, Identity expect) {
        try {
            if (!Files.isRegularFile(file)) return new Loaded(null, "no file (cold start)");
            if (Files.size(file) > MAX_BYTES) return reject("too large");
            return decode(Files.readAllBytes(file), expect);
        } catch (IOException | RuntimeException e) {
            return reject("unreadable (" + e.getMessage() + ")");
        }
    }

    /** writes atomically (temp file + move); false (never throws) when the folder is not writable */
    public static boolean write(Path file, Identity id, byte[] payload) {
        try {
            Files.createDirectories(file.toAbsolutePath().getParent());
            Path tmp = file.resolveSibling(file.getFileName() + ".tmp");
            Files.write(tmp, encode(id, payload));
            Files.move(tmp, file, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
            return true;
        } catch (IOException | RuntimeException e) {
            return false;
        }
    }

    static byte[] sha256(byte[] data) {
        try {
            return MessageDigest.getInstance("SHA-256").digest(data);
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    private static Loaded reject(String why) {
        return new Loaded(null, "dropped (" + why + ")");
    }

    /**
     * The build id of the running Vulkrow: SHA-256 of the Vulkrow jar (Fabric's "vulkrow" container origin) when it is a file, else
     * "dev:" + the mod version (an IDE run or a harness). Computed once.
     */
    public static String currentBuild() {
        String b = build;
        if (b == null) build = b = computeBuild();
        return b;
    }

    private static volatile String build;

    private static String computeBuild() {
        try {
            var c = net.fabricmc.loader.api.FabricLoader.getInstance().getModContainer("vulkrow");
            if (c.isPresent()) {
                for (Path p : c.get().getOrigin().getPaths()) {
                    if (Files.isRegularFile(p)) {
                        MessageDigest md = MessageDigest.getInstance("SHA-256");
                        try (var in = Files.newInputStream(p)) {
                            byte[] buf = new byte[1 << 16];
                            for (int n; (n = in.read(buf)) > 0; ) md.update(buf, 0, n);
                        }
                        return "jar:" + java.util.HexFormat.of().formatHex(md.digest());
                    }
                }
                return "dev:" + c.get().getMetadata().getVersion().getFriendlyString();
            }
        } catch (Throwable ignored) {
            // no Fabric (offline harness): fall through
        }
        return "dev:harness";
    }
}
