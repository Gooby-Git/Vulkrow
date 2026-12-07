# Third-party code and data in Vulkrow

Vulkrow is licensed under LGPL-3.0-only (COPYING.LESSER, with the GPL-3.0 text it builds on in COPYING). This file lists every
project whose code, data or ported logic is in this repository or in the released jar: what Vulkrow uses, why, under which licence,
and where the licence text is. Inspirations are not listed. Per-file detail (paths, commits, modification notices) is in NOTICE.
Licence texts are in licenses/ and are packed into the jar under licenses/.

## Summary

| Project | What Vulkrow uses | Why | Licence | Text |
|---|---|---|---|---|
| [VulkanMod](https://github.com/xCollateral/VulkanMod) (xCollateral and contributors) | The whole renderer Vulkrow is forked from (tag 0.5.5), plus later upstream fixes | It is the base: Minecraft's drawing on Vulkan, chunk meshing, memory and pipeline management | LGPL-3.0 | licenses/LGPL-3.0-VulkanMod.txt |
| [Iris](https://github.com/IrisShaders/Iris) (Iris contributors; stareval by Kroppeb) | Ported shader-pack loading and pipeline-decision code (properties, options, program set and fallbacks, id maps, custom uniforms, shadow matrices; about 260 files) | So existing shader packs load and behave as their authors expect | LGPL-3.0 | licenses/LGPL-3.0-Iris.txt |
| [Vitrail-Shaders](https://github.com/avpbynf/Vitrail-Shaders) | The shader-program fallback table (re-typed), itself adapted from Iris | Which program stands in when a pack omits one | LGPL-3.0 | COPYING.LESSER |
| [Canvas](https://github.com/vram-guild/canvas) (through Iris) | The preprocessing approach in two Iris files Vulkrow ports (JcppProcessor, PropertiesPreprocessor) | Runs the C preprocessor over pack files the way packs expect | LGPL-3.0 | COPYING.LESSER |
| [Caustica](https://github.com/ComfyFluffy/Caustica) (ComfyFluffy and contributors) | LabPBR channel decoding and the conductor complex-IOR table | Reads resource packs' PBR material maps for the built-in look | LGPL-3.0-or-later | COPYING.LESSER |
| [Sodium](https://github.com/CaffeineMC/sodium) (CaffeineMC contributors), through VulkanMod | The smooth-lighting pipeline VulkanMod adapted (net/vulkanmod/render/chunk/build/light/**, ModelQuadFlags) | Smooth per-vertex lighting and ambient occlusion of terrain, inherited through VulkanMod | LGPL-3.0 (the licence of Sodium's repository when VulkanMod took it; see NOTICE) | COPYING.LESSER |
| [Fabric API](https://github.com/FabricMC/fabric) (FabricMC) | The Indigo-based Fabric Rendering API implementation inherited from VulkanMod (16 files with FabricMC headers), and seven unmodified Fabric API modules bundled in the jar | Lets mods that use the Fabric Rendering API draw their models under Vulkrow | Apache-2.0 | licenses/Apache-2.0.txt (the modules carry their own) |
| [AMD FidelityFX SDK](https://github.com/GPUOpen-LibrariesAndSDKs/FidelityFX-SDK) (Advanced Micro Devices) | FSR 3.1 upscaler, frame interpolation and optical flow, compiled into the native library libvulkrow_fsr | FSR 3.1 upscaling and frame generation | MIT | below |
| [Fancy World Animations](https://github.com/maDU59/FancyWorldAnimations) (maDU59_ and contributors) | The default mod and block id lists (one data file, re-typed) | Which blocks the animation system leaves alone by default | MIT | licenses/FWA-MIT.txt |
| [jcpp](https://github.com/shevek/jcpp) 1.4.14 | Bundled unmodified | The C preprocessor that pack files (shaders.properties, id maps) are written for | Apache-2.0 | licenses/Apache-2.0.txt |
| [LWJGL](https://www.lwjgl.org) 3.3.3: lwjgl-vulkan, lwjgl-vma, lwjgl-shaderc with Linux and Windows natives | Bundled unmodified | Java bindings to Vulkan, to the memory allocator and to the runtime GLSL compiler | BSD-3-Clause (bindings), see below | licenses/LWJGL-*.txt |
| [Vulkan Memory Allocator](https://github.com/GPUOpen-LibrariesAndSDKs/VulkanMemoryAllocator) (AMD), inside lwjgl-vma | Bundled | GPU memory allocation | MIT | licenses/VulkanMemoryAllocator-MIT.txt |
| [shaderc](https://github.com/google/shaderc), [glslang](https://github.com/KhronosGroup/glslang), [SPIRV-Tools](https://github.com/KhronosGroup/SPIRV-Tools), [SPIRV-Headers](https://github.com/KhronosGroup/SPIRV-Headers), inside lwjgl-shaderc | Bundled | Compiles GLSL (shader packs, Vulkrow's own shaders) to SPIR-V at run time | Apache-2.0; glslang: its multi-licence file; SPIRV-Headers: MIT-style (Khronos) | licenses/shaderc-*, glslang-*, SPIRV-* |
| Rust crates (jni, bytes, lz4_flex, libdeflater with libdeflate, and others) | Statically linked into the native LOD library | JNI glue, compression and buffers for the distant-terrain store | MIT, Apache-2.0, Unlicense | licenses/VULKROW-LOD-CRATES.txt |
| [Rust standard library](https://github.com/rust-lang/rust) | Statically linked into the native LOD library | The Rust runtime of that library | MIT OR Apache-2.0 (used under MIT) | licenses/Rust-std-MIT.txt |
| GCC runtime libraries (libstdc++, libgcc) and the [mingw-w64](https://www.mingw-w64.org) runtime (winpthreads) | Statically linked into the FSR native library (Linux and Windows: libstdc++, libgcc) and the Windows DLLs (winpthreads) | The C++ runtime of the FSR library and the Windows builds | GPL-3.0 with the GCC Runtime Library Exception 3.1 (no requirement on Vulkrow's licence); mingw-w64 runtime: its permissive notice | licenses/GCC-runtime-library-exception-3.1.txt, licenses/mingw-w64-runtime.txt |
| [hash-prospector](https://github.com/skeeto/hash-prospector) (Chris Wellons) | The lowbias32 integer mixer constants | The sky shaders' hash (stars, clouds, aurora) | Public domain (Unlicense) | none needed |
| stb_image_resize (Sean Barrett) with Fabian Giesen's sRGB table | The float-to-sRGB8 table in MipFilter | Correctly rounded sRGB when building texture mipmaps | Public domain | none needed |

Code from Minecraft (Mojang Studios) that VulkanMod adapted and Vulkrow inherits stays Mojang's and is not covered by Vulkrow's
licence; Minecraft is not distributed with Vulkrow. Vista and Navidson, earlier projects by the author of Vulkrow, are licensed to Vulkrow
under LGPL-3.0-only (NOTICE).

## Bundled licence texts: sources and hashes
Every file in licenses/ is the upstream file byte for byte (the hash below is of both the upstream file and ours).

| File | Upstream source | sha256 |
|---|---|---|
| COPYING.LESSER | https://www.gnu.org/licenses/lgpl-3.0.txt (also VulkanMod's LICENSE) | e3a994d82e644b03a792a930f574002658412f62407f5fee083f2555c5f23118 |
| COPYING | https://www.gnu.org/licenses/gpl-3.0.txt | 3972dc9744f6499f0f9b2dbf76696f2ae7ad8af9b23dde66d6af86c9dfb36986 |
| licenses/LGPL-3.0-VulkanMod.txt | VulkanMod LICENSE (same text as COPYING.LESSER) | e3a994d82e644b03a792a930f574002658412f62407f5fee083f2555c5f23118 |
| licenses/LGPL-3.0-Iris.txt | Iris LICENSE, branch 1.21.1 commit 12ea3bf1, as received (no final newline) | a5681bf9b05db14d86776930017c647ad9e6e56ff6bbcfdf21e5848288dfaf1b |
| licenses/Apache-2.0.txt | https://www.apache.org/licenses/LICENSE-2.0.txt | cfc7749b96f63bd31c3c42b5c471bf756814053e847c10f3eb003417bc523d30 |
| licenses/FWA-MIT.txt | https://github.com/maDU59/FancyWorldAnimations/blob/04ee2fb3a9ccaab081cdd41b766738076ca52af0/LICENSE | c3b1b78bc8bd3ea13aa4bc9778442d16560270afa235006d816e5e88cef24db4 |
| licenses/LWJGL-BSD-3-Clause.txt | https://raw.githubusercontent.com/LWJGL/lwjgl3/3.3.3/LICENSE.md | 4c2f770897d0cfda4d9a65bb4d6d6983dccfd57d4c7eb74ea5ded0762cbc0e75 |
| licenses/LWJGL-vulkan-Khronos.txt | https://raw.githubusercontent.com/LWJGL/lwjgl3/3.3.3/modules/lwjgl/vulkan/khronos_license.txt | f3857759226191860119a14e6cc0420df506c10a5c1b6b2ff8abc8f8d31920fb |
| licenses/VulkanMemoryAllocator-MIT.txt | https://raw.githubusercontent.com/LWJGL/lwjgl3/3.3.3/modules/lwjgl/vma/vma_license.txt | 0146642a102ded4cf932cdc99d5b97d971a56c797877bcc335c8b1f03d222e24 |
| licenses/shaderc-Apache-2.0.txt | https://raw.githubusercontent.com/google/shaderc/v2023.6/LICENSE (LWJGL 3.3.3 ships shaderc 2023.6) | c71d239df91726fc519c6eb72d318ec65820627232b2f796219e87dcf35d0ab4 |
| licenses/glslang-LICENSE.txt | https://raw.githubusercontent.com/KhronosGroup/glslang/76b52ebf77833908dc4c0dd6c70a9c357ac720bd/LICENSE.txt (the revision shaderc v2023.6 pins) | adb783e734e906d1f46db5df29991dbde84bdb0ceab502ac2febb44fe3c2b5f4 |
| licenses/SPIRV-Tools-Apache-2.0.txt | https://raw.githubusercontent.com/KhronosGroup/SPIRV-Tools/e553b884c7c9febaa4e52334f683641fb5f196a0/LICENSE (pinned by shaderc v2023.6) | cfc7749b96f63bd31c3c42b5c471bf756814053e847c10f3eb003417bc523d30 |
| licenses/SPIRV-Headers-LICENSE.txt | https://raw.githubusercontent.com/KhronosGroup/SPIRV-Headers/124a9665e464ef98b8b718d572d5f329311061eb/LICENSE (pinned by shaderc v2023.6) | 9b243f6f0bf44e295ff411a0f7b7642d1d0dff7cdc42507e9f7206f439e51b5a |
| licenses/Rust-std-MIT.txt | https://raw.githubusercontent.com/rust-lang/rust/1.99.1/LICENSE-MIT (the toolchain the LOD library is built with) | b71bd43a069ca0641a9ecfe585ca7b3c53b5cc1608f8b68321168698e28b5ea1 |
| licenses/GCC-runtime-library-exception-3.1.txt | https://raw.githubusercontent.com/gcc-mirror/gcc/master/COPYING.RUNTIME (same bytes as the build machine's gcc package) | 9d6b43ce4d8de0c878bf16b54d8e7a10d9bd42b75178153e3af6a815bdc90f74 |
| licenses/mingw-w64-runtime.txt | https://raw.githubusercontent.com/mingw-w64/mingw-w64/v14.0.0/COPYING.MinGW-w64-runtime/COPYING.MinGW-w64-runtime.txt (same bytes as the build machine's mingw-w64 14.0.0 packages) | 1db8da07b436c68833c0673ffee3d9fcb2526047f3820b81661865dfedc79a1f |
| licenses/VULKROW-LOD-CRATES.txt | generated by vulkrow-native/lod/tools/crate_licenses.py from the crates' own licence files | (generated) |

LWJGL 3.3.3 versions: shaderc 2023.6 and Vulkan 1.3.264 per LWJGL's release notes (doc/notes/3.3.3.md). The macOS natives (and with
them MoltenVK) are not bundled: macOS is not supported. glslang's licence file also contains the GPL-3.0 text with the Bison
exception for its generated parser; that is glslang's own notice and is kept as received.

## Rust crates linked into natives/<os>-<arch>/libvulkrow_lod (vulkrow_lod.dll on Windows), vulkrow-native/lod
The crate itself (vulkrow-lod) is Vulkrow's, LGPL-3.0-only (from Vista, licensed to Vulkrow by its author, see NOTICE). Linked crates, all offline from Cargo.lock:
jni 0.21.1 (MIT OR Apache-2.0), jni-sys 0.3.1 / 0.4.1 (MIT OR Apache-2.0), cesu8 1.1.0 (Apache-2.0/MIT), combine 4.6.9 (MIT), bytes 1.12.2 (MIT),
memchr 2.8.3 (Unlicense OR MIT), log 0.4.35 and cfg-if 1.0.5 and thiserror 1.0.69 (MIT OR Apache-2.0), lz4_flex 0.11.7 (MIT),
libdeflater 1.26.1 and libdeflate-sys 1.26.1 (Apache-2.0) with the libdeflate C library they compile in (MIT, Eric Biggers / Google LLC);
Windows build only: windows-sys 0.45.0, windows-targets 0.42.2, windows_x86_64_gnu 0.42.2 (MIT OR Apache-2.0).
All are permissive licences. Where a crate offers a choice it is used under MIT. Compile-time only helpers (proc-macro2, quote, syn,
unicode-ident, thiserror-impl, jni-sys-macros, cc, shlex, walkdir, same-file, winapi-util, find-msvc-tools) are not linked in and are
not shipped. The licence texts are in licenses/VULKROW-LOD-CRATES.txt, generated by vulkrow-native/lod/tools/crate_licenses.py, which
fails on a licence outside the allow-list. The Rust standard library is linked statically too (licenses/Rust-std-MIT.txt). No `seed`
code is in any shipped build (vulkrow-native/build-lod.sh checks it).

## AMD FidelityFX SDK v1.1.4 (MIT), compiled into natives/<os>-<arch>/libvulkrow_fsr (vulkrow-native/)
Source: https://github.com/GPUOpen-LibrariesAndSDKs/FidelityFX-SDK, tag v1.1.4, commit c6efa6bf7f2027b3ec94f28578bb5965eabb9e55.
Fetched at build time by vulkrow-native/fsr/fetch-sdk.sh (not vendored; content hash pinned). Used: FSR 3.1 upscaler, frame
interpolation, optical flow, the SDK Vulkan backend, shared helpers, GLSL shaders (compiled to SPIR-V by glslang at build time).
Modifications (vulkrow-native/fsr/patches/ffx-1.1.4-vulkrow.patch, 17 files): host/ffx_types.h makes FFX_SDK_DEFAULT_CONTEXT_SIZE
overridable (Linux wchar_t is 4 bytes); gpu/fsr3upscaler/ffx_fsr3upscaler_reproject.h and gpu/fsr1/ffx_fsr1.h carry the
FSR 3.1.5/3.1.6 shader fixes taken from AMD's own SDK 2.4.0 sources; host/ffx_fsr3upscaler.h reports version 3.1.6;
components/fsr3upscaler/ffx_fsr3upscaler.cpp ports the SDK 2.4.0 debug-check rules (exposure, upscaleSize, camera near/far);
shared/ffx_message.cpp honours the message callback on every platform (upstream only on Windows); backends/vk/ffx_vk.cpp
Linux fixes and a descriptor pool that includes STORAGE_BUFFER (upstream poolSizeCount 5 of 6). Frame generation:
five gpu/frameinterpolation shader headers replaced by their SDK 2.4.0 (FSR 3.1.6) versions,
ffx_frameinterpolation_callbacks_glsl.h and components/frameinterpolation/{ffx_frameinterpolation.cpp, _private.h} get the
3.1.6 constant-buffer fields (colorRectSize/colorRectBase) and the motion-vector-field clears; frame interpolation and optical
flow fail on binding-patch errors instead of ignoring them; gpu/opticalflow/ffx_opticalflow_compute_optical_flow_v5.h gets
wave-size-agnostic reductions (works at 8/16/32/64 lanes). Label: "FSR 3.1.6 parity (1.1.4 base)".

## AMD FidelityFX SDK v2.4.0 (MIT), source files read at build time only (not compiled in, not shipped)
Source: same repository, tag v2.4.0, commit 7539ae8b6568ad29ed78a753404351daf3b5cca7; Kits/FidelityFX/upscalers/fsr3/include/gpu/
fsr3upscaler/*.h (FSR 3.1.6 shaders) and Kits/FidelityFX/docs/license.md, fetched by vulkrow-native/fsr/fetch-sdk-2.4.0.sh (content hash
pinned) for vulkrow-native/fsr/check-shader-delta.sh, which fails the build unless our patched 1.1.4 shaders equal them. The reproject
line and the debug-check rules above were taken from these files under the same MIT licence (Copyright (C) 2026 Advanced Micro
Devices, Inc.). Signed binaries (signedbin/) are never fetched, built in or committed.

Copyright (C) 2024 Advanced Micro Devices, Inc.

Permission is hereby granted, free of charge, to any person obtaining a copy
of this software and associated documentation files(the "Software"), to deal
in the Software without restriction, including without limitation the rights
to use, copy, modify, merge, publish, distribute, sublicense, and /or sell
copies of the Software, and to permit persons to whom the Software is
furnished to do so, subject to the following conditions :

The above copyright notice and this permission notice shall be included in
all copies or substantial portions of the Software.

THE SOFTWARE IS PROVIDED "AS IS", WITHOUT WARRANTY OF ANY KIND, EXPRESS OR
IMPLIED, INCLUDING BUT NOT LIMITED TO THE WARRANTIES OF MERCHANTABILITY,
FITNESS FOR A PARTICULAR PURPOSE AND NONINFRINGEMENT. IN NO EVENT SHALL THE
AUTHORS OR COPYRIGHT HOLDERS BE LIABLE FOR ANY CLAIM, DAMAGES OR OTHER
LIABILITY, WHETHER IN AN ACTION OF CONTRACT, TORT OR OTHERWISE, ARISING FROM,
OUT OF OR IN CONNECTION WITH THE SOFTWARE OR THE USE OR OTHER DEALINGS IN
THE SOFTWARE.

(Licence text as in the SDK's LICENSE.txt, sha256 82cf74fc23885107c7f69249ac3f1dac55898ff68320eb2c753984cae6b2d78a.)
No AMD signed binary (FSR 4 DLLs) and no NVIDIA binary is bundled.

## Iris pack logic (LGPL-3.0-only), src/main/java/dev/elemore/vulkrow/shaderpack/iris
Source: https://github.com/IrisShaders/Iris, branch 1.21.1, commit 12ea3bf1. Iris's shader pack loader (options, properties,
directives, program set and fallbacks, include graph, id maps, custom textures, custom uniform parser kroppeb/stareval, data-only GL
enums) and the flip / draw-buffer decisions of its pipeline constructors (IrisPlan), with GL and Minecraft calls replaced by
Vulkrow's IrisHost / IrisRenderSystem seam. Per-file headers keep the Iris copyright and name the source file (each is listed in
NOTICE); licence text as received in licenses/LGPL-3.0-Iris.txt. glsl-transformer (AGPL-3.0) and the Iris classes
built on it are not included; Vulkrow's own translator (PackGlsl) does that job.

## jcpp 1.4.14 (Apache-2.0), bundled as a nested library jar
org.anarres:jcpp:1.4.14 (https://github.com/shevek/jcpp), unmodified; the C preprocessor Iris runs over shaders.properties, the
block/item/entity id maps and the dimension file. Licence from its Maven Central POM; text in licenses/Apache-2.0.txt. Its
POM dependencies are not bundled (findbugs annotations: compile-time only; jopt-simple, ant, java-semver: its command line and Ant
task only; slf4j-api ships with Minecraft).

## LWJGL 3.3.3 with Vulkan Memory Allocator and shaderc, bundled as nested library jars
build.gradle includes org.lwjgl:lwjgl-vulkan, lwjgl-vma and lwjgl-shaderc 3.3.3 with their Windows and Linux native jars, as the
VulkanMod base does (the macOS native jars are left out). LWJGL is BSD-3-Clause, Copyright (c) 2012-present Lightweight Java Game
Library; its Vulkan bindings are generated from the Khronos registry (licenses/LWJGL-vulkan-Khronos.txt). lwjgl-vma packages Vulkan
Memory Allocator (AMD, MIT). lwjgl-shaderc packages Google's shaderc (Apache-2.0) built with glslang, SPIRV-Tools and SPIRV-Headers.
The jars are unmodified. The jars themselves carry no licence files; the texts are in licenses/ (table above).

## Fabric API modules, bundled as nested library jars
fabric-api-base, fabric-resource-loader-v0, fabric-rendering-v1, fabric-renderer-api-v1, fabric-rendering-fluids-v1,
fabric-rendering-data-attachment-v1 and fabric-block-view-api-v2 (FabricMC, Apache-2.0), unmodified; each jar carries its own
LICENSE-<module> file.
