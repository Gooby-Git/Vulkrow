import dev.elemore.vulkrow.lod.nat.LodNativeLoader;
import dev.elemore.vulkrow.natives.NativeLib;
import dev.elemore.vulkrow.upscale.fsr.NativeLoader;

/** Vulkrow: runs Vulkrow's REAL loaders (NativeLib search order + the Java/native struct-size sanity check) on a (Windows) JVM.
 *  usage: java [-Dvulkrow.fsr.lib=..] [-Dvulkrow.lod.native=..] -cp <classes>[;<dir with natives/>] LoaderSmoke fsr|lod */
public class LoaderSmoke {
    public static void main(String[] a) {
        System.out.println("os.name=" + System.getProperty("os.name") + " platform=" + NativeLib.platform() + " file=" + NativeLib.fileName("vulkrow_fsr"));
        if (a[0].equals("lod")) {   // the real loader + ABI check; a public build must report no seed
            boolean ok = LodNativeLoader.load();
            System.out.println("lod load=" + ok + " reason=[" + LodNativeLoader.unavailableReason() + "] locate=" + LodNativeLoader.locate() + " hasSeed=" + LodNativeLoader.hasSeed());
            System.exit(ok && !LodNativeLoader.hasSeed() ? 0 : 1);
        }
        System.out.println("locate: " + NativeLoader.locate());
        boolean ok = NativeLoader.load();
        System.out.println(a[0] + " load=" + ok + " reason=[" + NativeLoader.unavailableReason() + "] locate=" + NativeLoader.locate());
        System.exit(ok ? 0 : 1);
    }
}
