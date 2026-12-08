# Third-party notices

The build fetches pinned revisions of:

- [libhybris](https://github.com/libhybris/libhybris)
- [Linux-on-droid Android headers](https://github.com/Linux-on-droid/android-headers-30)
- [ZenFox Mali_Termux-WSI](https://github.com/ZenFox3/Mali_Termux-WSI)
- [Khronos Vulkan-Headers](https://github.com/KhronosGroup/Vulkan-Headers)
- [Khronos SPIRV-Cross](https://github.com/KhronosGroup/SPIRV-Cross)

Their licenses remain applicable to the resulting sources, binaries, and
headers. Exact revisions are recorded in `build/source-lock.json`.

Mali_Termux-WSI is MIT licensed, Copyright (c) 2026 ZenFox. The package installs
its complete license as
`share/licenses/proot-sphal/Mali_Termux-WSI.LICENSE`. The API shims, dispatch,
XCB/AHardwareBuffer WSI, and initial SPHAL integration used here are ZenFox's
work; this repository applies the qualified glibc/libhybris, lifecycle, ABI,
GBM, and OpenCL adaptations recorded under `patches/mali-termux-wsi/`.

Mali_Termux-WSI vendors additional source used by the packaged targets:

- libtess2, under the SGI Free Software License B 2.0;
- bcdec, used here under its MIT license option; and
- GLFW source, under the zlib/libpng license.

Pinned SPIRV-Cross is linked statically into ZenFox `libGL.so.1` and is licensed
under Apache-2.0. The artifact installs the complete libtess2, bcdec, GLFW,
SPIRV-Cross, Mali_Termux-WSI, and libhybris license texts under
`share/licenses/proot-sphal`.

The raw AArch64 thread-pointer patch is adapted from work by Nikita Ukhrenkov
and Sophie Winter in the wmww/libhybris fork:

- [TLS instruction patcher](https://github.com/wmww/libhybris/commit/77bda7a0e47b4426998c0b13fd2d8dd15c4c0b36)
- [Thunk and instruction fixes](https://github.com/wmww/libhybris/commit/56954bf7bc4b0408b29273fbe838b429d600d597)
- [Thread-ID TLS shadow](https://github.com/wmww/libhybris/commit/a7674b19cbd52600e14c990d3897a692140db2ed)

See the source repositories and patch headers for copyright and license details.
Stock Termux:X11 is an external runtime dependency and is not modified or
redistributed by this project.
