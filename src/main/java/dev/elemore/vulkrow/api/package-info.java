/**
 * Vulkrow's public API: the only Vulkrow classes another mod may link against. Everything outside this package is internal and
 * may change in any build.
 * <p>
 * Binary stability: classes and methods here are only ever added, never renamed, removed or given a new signature.
 * {@link dev.elemore.vulkrow.api.VulkrowApi#API_VERSION} goes up by one with each addition, so a caller can test for a method
 * before using it. Enum constants are only appended.
 * <p>
 * Linking: compile against the Vulkrow jar (compile-only, never bundled) and touch these classes only from code that runs
 * after checking {@code FabricLoader.getInstance().isModLoaded("vulkrow")}, keeping them in a nested holder class, so a
 * mod stays loadable without Vulkrow.
 */
package dev.elemore.vulkrow.api;
