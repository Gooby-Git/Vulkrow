# <img src="./src/main/resources/assets/vulkanmod/vulkrow_logo.png" width="30" height="30" alt=""/> Vulkrow

Vulkrow is a Vulkan renderer for Minecraft Java 1.21.1 on Fabric. It replaces the OpenGL renderer: it draws the world
through Vulkan, runs existing Minecraft GLSL shader packs on Vulkan, has its own built-in shader look, a distant-terrain (LOD) system, GPU-driven culling, FSR upscaling and frame generation, animated world blocks,
and a local performance overlay.

It is a fork of [VulkanMod](https://github.com/xCollateral/VulkanMod) (tag 0.5.5) and is licensed LGPL-3.0-only.

**Status: pre-release (version 0.1.0).** There is no published download yet. Several features below are off by default or
unfinished; each section says which. See [Known limitations](#known-limitations).

## What it does

### Shader packs on Vulkan
- Loads traditional GLSL shader packs (a `shaders/` folder or zip with `shaders.properties`, `gbuffers_*`, `composite*`,
  `final` programs), parses them with ported pack-loading logic (see Credits), and translates the GLSL to SPIR-V when the pack is loaded.
  Vulkrow's own translator (`PackGlsl`) does the GLSL translation.
- Target packs for the first release: Complementary Reimagined and Unbound, BSL, Bliss, Photon, Solas and Navidson.
  The goal is visual parity with the packs' reference rendering. Parity is still being worked toward and has not been reached
  for every pack. Other traditional GLSL packs may load but are not part of the target list.
- Off by default. Turn it on under the Shaders page of the settings screen.
- Under a shader pack, the upscaler row is limited to a basic bicubic upscale at the chosen render scale (no FSR), frame
  generation is unavailable, and GPU culling is off.

### Vulkrow's own shader look (No-RT tier)
A built-in deferred renderer that needs no shader pack and runs on any Vulkan 1.4 GPU (it does not need ray tracing
hardware). It is selected with the render tier setting (Off, Shader pack, No-RT). It includes:
- shadow maps (quality and distance options), soft shadow control
- ambient occlusion, screen-space reflections, a global-illumination pass, water waves
- sky (sun, moon, stars, clouds, aurora), atmosphere, light shafts, light fog, optional fog wall
- bloom and glow, sharpening
- AgX tone mapping (a classic curve is the alternative) with automatic exposure (fixed exposure is the alternative)
- a quality preset that scales the cost of these passes

The default tier is Off, so nothing here runs until you pick it.

### Distant terrain (LODs)
A distant-terrain renderer that draws simplified terrain beyond the normal render distance, with a native (Rust) store
for the data. The option range is 256 to 12288 blocks (default 4096), with a separate detail distance, fog, night lights,
weather on distant terrain, far-away player figures and a structure range. It is **off by default** (`lod.enabled` is
false) until it has had more in-game testing. It stays off while the separate Vista mod is installed. The
performance goal is at most a 10 percent frame-rate cost against LODs disabled.

### Performance
- Indirect (multi-draw) terrain drawing, backface culling, entity culling, advanced chunk culling (default Normal), and
  chunk-build threading. These are on by default.
- GPU-driven culling of terrain sections: frustum, horizon, screen size, facing and Hi-Z occlusion (including
  translucent), each with its own switch. On by default where the GPU supports indirect drawing. It is turned off while a
  shader pack is active and while ray tracing runs; the settings screen gives the reason for any switch that is unavailable.
- Optional leaf culling (off by default).
- Vulkan 1.4 is the baseline; devices below it are not offered.

### Upscaling and frame generation
- Upscaler: AMD FidelityFX Super Resolution 3.1 (built from AMD's MIT-licensed SDK source with 3.1.6 shader fixes, as a
  native library `libvulkrow_fsr`). Quality modes: Native AA, Quality, Balanced, Performance, Ultra Performance, plus
  sharpness, mip bias and reactive-mask options. Default: Off. It needs the native library in the jar; the row is greyed
  with a reason when the library is missing.
- Frame generation: FSR 3.1.6 optical flow and frame interpolation, with Vulkrow's own pacing. A toggle on the Shaders
  page, **off by default**, unavailable under a shader pack. Interpolation quality is checked offline; real-world pacing is
  still being tested.
- FSR 4 is not supported and not planned. The upscaler list still shows it, greyed out.

### Animations
World blocks get a client-side animation: doors, trapdoors, fence gates, levers, buttons, repeaters, cauldron, composter,
big dripleaf, redstone dust, bookshelf, campfire, chests, shulker boxes, lecterns, bells, end portal frames, lanterns and
chains (swinging in weather). Each type has a switch; distance, speed, swing intensity and easing are adjustable. On by
default. Behaviour is modelled on [Fancy World Animations](https://github.com/maDU59/FancyWorldAnimations) and written
fresh (see Credits for the one data file taken).

### Telemetry (local performance overlay)
An in-game overlay showing FPS, average FPS, 1% and 0.1% lows, frame time and a frame-time graph, GPU busy, VRAM and RAM
use, ping, TPS, chunks, entities, render distance, active features and world-generation rate. Position, colour, scale,
opacity and a toggle key (default F9) are configurable; it can also record to a CSV file in your game directory. It is off
by default. Everything stays on your machine: there is no network code in the telemetry package, and no part of Vulkrow
sends telemetry, analytics or crash data anywhere.

## Requirements
- Minecraft 1.21.1 with Fabric Loader 0.14.14 or newer (Fabric API recommended).
- Java 25 (declared in `fabric.mod.json`).
- A GPU and driver with Vulkan 1.4. Vulkrow shows an explanatory message instead of starting a renderer on older drivers.
- Linux and Windows. Native libraries are built for both; Linux is the platform tested most. macOS is not supported.

## Install
1. Install Fabric Loader for 1.21.1.
2. Put the Vulkrow jar in the `mods` folder (releases will be listed on the repository's releases page; none exists yet).
3. Put shader packs in `shaderpacks/` as usual.

Do not install VulkanMod alongside Vulkrow; Vulkrow is a fork of it and replaces it.

## Configuration
Settings are in the in-game video settings screen, with pages for Video, Quality, Performance, Shaders, Distant Terrain,
Telemetry, Animations and Advanced. They are saved to `config/vulkrow.json`; an existing `vulkanmod_settings.json` is read
on first start. The tier and shader-pack rows apply without a restart where possible.

## Known limitations
- Pre-release. Defaults are conservative: shader packs, the No-RT tier, FSR, frame generation and Distant Terrain are all off.
- Pack parity is a target, not a claim; some packs still differ from their reference rendering.
- GPU culling does not run under shader packs.
- Ray tracing tiers exist in the code but are not available; they are planned after the first release.
- Windows and non-AMD GPUs have had less testing than Linux with an AMD GPU.
- Vulkan 1.4 is a hard requirement; older drivers are not supported.

## Building from source
Requires JDK 25. The jar is written to `build/libs/`; it packs whatever native libraries are present in
`vulkrow-native/natives/`.

```
(cd vulkrow-native/lod && cargo fetch)                    # once: the Rust crates for the LOD library
./vulkrow-native/build-lod.sh                             # native LOD library (Rust toolchain)
VULKROW_JAVA_HOME=/path/to/jdk ./vulkrow-native/build-fsr.sh  # FSR native library (fetches AMD's SDK source by pinned commit and hash)
./gradlew build                                           # the jar
```

The native libraries are optional. Without them the jar still works: Distant Terrain uses its slower Java store and the FSR
rows show as unavailable. `build-fsr.sh` needs git, patch, python3, cmake 3.23 or newer, ninja, g++, glslang, the Vulkan
headers and a JDK for `jni.h`; `vulkrow-native/build-windows.sh` cross-builds the Windows libraries with mingw-w64. Each
script lists its options in its header.

## Reporting issues
Open an issue on this repository's Issues page (the bug report form asks for the details) and attach `logs/latest.log`,
your GPU and driver version, and whether a shader pack was active.

## Credits
Only projects whose code, data or ported logic is in this repository or the shipped jar are listed, with what Vulkrow uses and
why. Full per-file detail: [NOTICE](NOTICE) and [THIRD_PARTY.md](THIRD_PARTY.md); licence texts in [licenses/](licenses/).

| Project | What is used | Why Vulkrow uses it | Licence |
|---|---|---|---|
| [VulkanMod](https://github.com/xCollateral/VulkanMod) (xCollateral and contributors) | The renderer Vulkrow is forked from, plus later upstream fixes back-ported to 1.21.1 | It is the base: Minecraft drawn through Vulkan, chunk meshing, memory and pipeline management | LGPL-3.0 |
| [Iris](https://github.com/IrisShaders/Iris) (Iris contributors) | Ported shader-pack loading and pipeline-decision logic (properties, options, program set, id maps, custom uniforms, shadow matrices and others; about 260 files listed in NOTICE) | The pack-loading and pipeline rules, so existing shader packs behave as their authors expect | LGPL-3.0 |
| [Vitrail-Shaders](https://github.com/avpbynf/Vitrail-Shaders) | The shader-program fallback table (re-typed), itself derived from Iris | Picks the program that stands in when a pack leaves one out | LGPL-3.0 |
| [Canvas](https://github.com/vram-guild/canvas) | Preprocessor handling inside two ported Iris files | Pack files are preprocessed the way packs expect | LGPL-3.0 |
| [Caustica](https://github.com/ComfyFluffy/Caustica) (ComfyFluffy and contributors) | LabPBR channel decoding and conductor IOR table, adapted | Reads resource packs' PBR material maps for the built-in look | LGPL-3.0-or-later |
| [Sodium](https://github.com/CaffeineMC/sodium) (CaffeineMC contributors) | The smooth-lighting pipeline VulkanMod adapted from it (Vulkrow changed two of its files by a few lines) | Smooth per-vertex lighting and ambient occlusion on terrain, inherited through VulkanMod | LGPL-3.0 (at the time VulkanMod took it; see NOTICE) |
| [Fabric API](https://github.com/FabricMC/fabric) (FabricMC) | The Fabric Rendering API implementation inherited from VulkanMod, and seven unmodified Fabric API modules in the jar | Mods that draw through the Fabric Rendering API keep working | Apache-2.0 |
| [AMD FidelityFX SDK](https://github.com/GPUOpen-LibrariesAndSDKs/FidelityFX-SDK) (Advanced Micro Devices) | FSR 3.1 upscaler, frame interpolation and optical flow, built into the native library (SDK 1.1.4 with shader fixes from SDK 2.4.0) | FSR 3.1 upscaling and frame generation | MIT |
| [Fancy World Animations](https://github.com/maDU59/FancyWorldAnimations) (maDU59_ and contributors) | Default block and mod id lists for animations (one data file) | Which blocks and mods the animations leave alone by default | MIT |
| [jcpp](https://github.com/shevek/jcpp) | C preprocessor, bundled unmodified | Runs over `shaders.properties` and the id maps as pack authors expect | Apache-2.0 |
| [LWJGL](https://www.lwjgl.org) with Vulkan Memory Allocator, shaderc, glslang and SPIRV-Tools | Bundled bindings and natives (Linux, Windows) | Vulkan from Java, GPU memory allocation, GLSL to SPIR-V compilation at run time | BSD-3-Clause, MIT, Apache-2.0 (texts in licenses/) |
| Rust crates in the native LOD library (jni, bytes, lz4_flex, libdeflater and others) and the Rust standard library | Statically linked | JNI glue, compression and storage for distant terrain | MIT, Apache-2.0, Unlicense; list in [THIRD_PARTY.md](THIRD_PARTY.md) |
| GCC and mingw-w64 runtime libraries | Statically linked into the native libraries | The C++ runtime of the FSR library and the Windows builds | GCC Runtime Library Exception; mingw-w64 runtime notice |
| [hash-prospector](https://github.com/skeeto/hash-prospector) (Chris Wellons), stb_image_resize (Sean Barrett) | The lowbias32 hash constants; the float-to-sRGB8 table | The sky shaders' hash; correctly rounded sRGB mipmaps | Public domain |

The Vista LOD code and the Navidson-derived shader code are the author's own earlier work, licensed to Vulkrow by their author
under LGPL-3.0-only.

## Licence
LGPL-3.0-only: see [COPYING.LESSER](COPYING.LESSER) and the GPL-3.0 text it builds on in [COPYING](COPYING). Third-party
code keeps its own licence; the notices are in [NOTICE](NOTICE) and [THIRD_PARTY.md](THIRD_PARTY.md). Parts derived from
Minecraft (Mojang Studios) are not covered by this licence.
