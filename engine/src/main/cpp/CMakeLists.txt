cmake_minimum_required(VERSION 3.22.1)
project(taracore_jni CXX C)

set(CMAKE_CXX_STANDARD 17)
set(CMAKE_CXX_STANDARD_REQUIRED ON)
set(CMAKE_POSITION_INDEPENDENT_CODE ON)

include(CheckCXXCompilerFlag)

# ----------------------------------------------------------------------------
# Options forwarded from Gradle (see engine/build.gradle.kts). Default OFF: the
# `cpu` product flavour builds a pure-CPU engine, the `gpu` flavour turns Vulkan on.
# ----------------------------------------------------------------------------
option(TARACORE_VULKAN "Tara Core: build the ggml Vulkan backend" OFF)
option(TARACORE_OPENCL "Tara Core: build the ggml OpenCL (Adreno) backend" OFF)

# ----------------------------------------------------------------------------
# llama.cpp configuration. Every one of these MUST be set before add_subdirectory,
# because llama.cpp reads them at configure time via option()/CACHE defaults.
# ----------------------------------------------------------------------------
set(LLAMA_ROOT "${CMAKE_CURRENT_SOURCE_DIR}/../../../../third_party/llama.cpp")
get_filename_component(LLAMA_ROOT "${LLAMA_ROOT}" ABSOLUTE)

if(NOT EXISTS "${LLAMA_ROOT}/CMakeLists.txt")
    message(FATAL_ERROR
        "third_party/llama.cpp is empty. Run:  git submodule update --init --recursive\n"
        "Looked in: ${LLAMA_ROOT}")
endif()

# Cross-compiling: never probe the *host* CPU for -march flags.
set(GGML_NATIVE            OFF CACHE BOOL "" FORCE)

# ----------------------------------------------------------------------------
# arm64 CPU features: chosen on the phone, not here.
#
# This used to pin -march=armv8.2-a+dotprod+fp16 for every arm64 build, on the
# claim that "every Android arm64 SoC since ~2018 implements v8.2 dotprod + fp16".
# That is not true, and the way it failed was the worst available: a Snapdragon
# 460 (SM4250, Kryo 240, ARMv8.0 -- /proc/cpuinfo lists neither asimddp nor
# asimdhp) loaded a model perfectly and then died with
#
#     Fatal signal 4 (SIGILL), code 1 (ILL_ILLOPC) ... nativeGenerate
#
# the instant it reached a quantised matmul kernel. The engine runs in its own
# process, so the UI survived and simply reported "(no output)" -- a phone with
# 8 GB of RAM looking like it could not handle a 1.5B model.
#
# The old probe could never have caught this. check_cxx_compiler_flag asks the
# *compiler* whether it accepts -march; the NDK always says yes. It said nothing
# about the CPU the code would eventually run on.
#
# GGML_CPU_ALL_VARIANTS builds one ggml CPU backend per feature level and picks
# between them with getauxval(AT_HWCAP) at startup. llama.cpp ships Android
# variants for exactly this (android_armv8.0_1 .. android_armv9.2_2), so an
# ARMv8.0 phone gets a baseline kernel and a modern one still gets dotprod,
# fp16 and i8mm. It requires the backends to be loadable at runtime, which is
# why GGML_BACKEND_DL goes on with it; GGML_CPU_ARM_ARCH must not be set at all
# (ggml treats the combination as a configuration error).
# ----------------------------------------------------------------------------
if(CMAKE_ANDROID_ARCH_ABI STREQUAL "arm64-v8a" OR ANDROID_ABI STREQUAL "arm64-v8a")
    # Explicitly cleared, not merely left unset: ggml rejects the combination of
    # GGML_CPU_ARM_ARCH and GGML_CPU_ALL_VARIANTS, and a value cached by an
    # earlier configure of this same build directory would otherwise survive and
    # fail the build for anyone upgrading in place.
    unset(GGML_CPU_ARM_ARCH CACHE)
    set(GGML_CPU_ALL_VARIANTS ON  CACHE BOOL "" FORCE)
    set(GGML_BACKEND_DL       ON  CACHE BOOL "" FORCE)
    message(STATUS "Tara Core: arm64 CPU backend variants selected at runtime")
else()
    # x86_64, i.e. the emulator on debug builds. One variant, host baseline.
    set(GGML_CPU_ALL_VARIANTS OFF CACHE BOOL "" FORCE)
    set(GGML_BACKEND_DL       OFF CACHE BOOL "" FORCE)
endif()

# We only want the libraries. No CLI tools, no tests, no curl dependency.
set(LLAMA_BUILD_EXAMPLES   OFF CACHE BOOL "" FORCE)
set(LLAMA_BUILD_TESTS      OFF CACHE BOOL "" FORCE)
set(LLAMA_BUILD_SERVER     OFF CACHE BOOL "" FORCE)
set(LLAMA_BUILD_TOOLS      OFF CACHE BOOL "" FORCE)
set(LLAMA_BUILD_COMMON     OFF CACHE BOOL "" FORCE)
set(LLAMA_CURL             OFF CACHE BOOL "" FORCE)

# Linkage follows from the CPU-variant decision above.
#
# Runtime variant selection means the CPU backends are separate modules that
# ggml dlopen()s, and each links ggml-base. ggml-base therefore has to be one
# shared copy: linked statically it would be duplicated into every backend,
# each with its own registry, and the backend our process actually loaded would
# register itself into a copy nobody reads. So arm64 ships several .so files
# instead of one. Where variants are off (x86_64/emulator) the old single
# statically-linked artifact is kept.
if(GGML_CPU_ALL_VARIANTS)
    set(BUILD_SHARED_LIBS  ON  CACHE BOOL "" FORCE)
else()
    set(BUILD_SHARED_LIBS  OFF CACHE BOOL "" FORCE)
endif()

# The NDK ships no libomp against which we can link statically without pulling
# libomp.so into the APK; ggml's own threadpool is used instead.
set(GGML_OPENMP            OFF CACHE BOOL "" FORCE)

if(TARACORE_VULKAN)
    set(GGML_VULKAN ON CACHE BOOL "" FORCE)
    message(STATUS "Tara Core: Vulkan backend ENABLED (needs a host vulkan-shaders-gen, see docs/SETUP.md)")
endif()

if(TARACORE_OPENCL)
    set(GGML_OPENCL ON CACHE BOOL "" FORCE)
    set(GGML_OPENCL_EMBED_KERNELS      ON CACHE BOOL "" FORCE)
    set(GGML_OPENCL_USE_ADRENO_KERNELS ON CACHE BOOL "" FORCE)
    message(STATUS "Tara Core: OpenCL backend ENABLED (targets Adreno)")
endif()

# 16 KB page alignment, applied globally rather than per target.
#
# Android requires 16 KB page support, and a .so whose LOAD segments are only
# 4 KB aligned will not map on a 16 KB device. These two variables are set
# BEFORE add_subdirectory so that every library llama.cpp creates inherits them
# at the moment it is created -- which is the only way to be sure, since we do
# not control, and cannot predict, what targets ggml defines.
#
# MODULE is not a typo and is the half that matters: with GGML_BACKEND_DL the
# CPU variants are built by ggml_add_backend_library as MODULE libraries, not
# SHARED, so CMAKE_SHARED_LINKER_FLAGS alone would miss all seven of them.
string(APPEND CMAKE_SHARED_LINKER_FLAGS " -Wl,-z,max-page-size=16384 -Wl,-z,common-page-size=16384")
string(APPEND CMAKE_MODULE_LINKER_FLAGS " -Wl,-z,max-page-size=16384 -Wl,-z,common-page-size=16384")

add_subdirectory("${LLAMA_ROOT}" llama_build EXCLUDE_FROM_ALL)

# ----------------------------------------------------------------------------
# Our JNI library
# ----------------------------------------------------------------------------
add_library(taracore_jni SHARED
    engine.cpp
    jni.cpp
)

target_include_directories(taracore_jni PRIVATE
    "${LLAMA_ROOT}/include"
    "${LLAMA_ROOT}/ggml/include"
    "${CMAKE_CURRENT_SOURCE_DIR}"
)

target_compile_options(taracore_jni PRIVATE
    -O2
    -fvisibility=hidden
    -fvisibility-inlines-hidden
    -ffunction-sections
    -fdata-sections
    -Wall
    -Wextra
    -Wno-unused-parameter
)
# NOTE: exceptions stay enabled -- llama.cpp throws std::runtime_error on load
# failure and we catch it at the JNI boundary to turn it into a LoadResult.

target_link_options(taracore_jni PRIVATE
    -Wl,--gc-sections
    -Wl,--exclude-libs,ALL
    # 16 KB page compliance: required for Android 15+ devices that boot with a
    # 16 KB page size. Harmless on 4 KB devices.
    -Wl,-z,max-page-size=16384
    -Wl,-z,common-page-size=16384
)

target_link_libraries(taracore_jni PRIVATE
    llama
    ggml
    log
    android
)

if(TARACORE_VULKAN)
    target_compile_definitions(taracore_jni PRIVATE TARACORE_VULKAN=1)
endif()
if(TARACORE_OPENCL)
    target_compile_definitions(taracore_jni PRIVATE TARACORE_OPENCL=1)
endif()

# Belt and braces for the flags set above: walk every target llama.cpp actually
# defined and make sure each loadable library carries the 16 KB page option.
#
# This replaces a hand-written list (llama, ggml, ggml-base, ggml-cpu) that went
# stale the moment GGML_CPU_ALL_VARIANTS was switched on: there is no target
# called "ggml-cpu" any more, only ggml-cpu-android_armv8.0_1 and its six
# siblings, so every `if(TARGET ...)` quietly missed and the variants shipped
# 4 KB aligned. A list of names cannot track targets it does not know about;
# asking the build system what it built can. See D34 in docs/DECISIONS.md.
function(taracore_align_pages dir)
    get_property(targets DIRECTORY "${dir}" PROPERTY BUILDSYSTEM_TARGETS)
    foreach(tgt ${targets})
        get_target_property(type ${tgt} TYPE)
        if(type STREQUAL "SHARED_LIBRARY" OR type STREQUAL "MODULE_LIBRARY")
            target_link_options(${tgt} PRIVATE
                -Wl,-z,max-page-size=16384
                -Wl,-z,common-page-size=16384
            )
        endif()
    endforeach()
    get_property(subdirs DIRECTORY "${dir}" PROPERTY SUBDIRECTORIES)
    foreach(sub ${subdirs})
        taracore_align_pages("${sub}")
    endforeach()
endfunction()

taracore_align_pages("${LLAMA_ROOT}")
