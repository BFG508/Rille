cmake_minimum_required(VERSION 3.22.1)
project(rille LANGUAGES CXX)

set(CMAKE_CXX_STANDARD 20)
set(CMAKE_CXX_STANDARD_REQUIRED ON)
set(CMAKE_CXX_EXTENSIONS OFF)

# Whole-program optimisation across the engine, the decoders and Oboe.
add_compile_options($<$<NOT:$<CONFIG:Debug>>:-flto=thin>)
add_link_options($<$<NOT:$<CONFIG:Debug>>:-flto=thin>)

option(RILLE_TESTS "Build the engine test runner" OFF)

add_library(rille_core STATIC
        dsp/Sinc.cpp
        engine/PcmBuffer.cpp
        engine/Deck.cpp
        engine/Fx.cpp
        engine/Recorder.cpp
        engine/Engine.cpp
        engine/Loader.cpp
        analysis/Analyzer.cpp
        decode/Decoder.cpp
        decode/DrLibs.cpp)

# Always optimised: an -O0 audio callback cannot keep up even in debug builds.
target_compile_options(rille_core PUBLIC -O3 -ffast-math -fno-finite-math-only -fvisibility=hidden -fno-rtti
        -ffunction-sections -fdata-sections)
target_compile_options(rille_core PRIVATE -Wall -Wextra -Wno-unused-parameter)
target_link_libraries(rille_core PUBLIC mediandk log)

if (RILLE_TESTS)
    add_executable(rille_tests ${CMAKE_CURRENT_SOURCE_DIR}/../../../../tests/engine/EngineTests.cpp)
    target_include_directories(rille_tests PRIVATE ${CMAKE_CURRENT_SOURCE_DIR})
    target_link_libraries(rille_tests rille_core)
else ()
    # Oboe and the C++ library are linked in: one small file per processor instead of three.
    add_subdirectory(third_party/oboe EXCLUDE_FROM_ALL)
    target_compile_options(oboe PRIVATE -O2 -fvisibility=hidden -ffunction-sections -fdata-sections)
    add_library(rille SHARED engine/AudioIo.cpp jni/Bridge.cpp)
    target_link_libraries(rille rille_core oboe android)
    target_link_options(rille PRIVATE -Wl,--gc-sections -Wl,--icf=all -Wl,--exclude-libs,ALL -Wl,-z,max-page-size=16384)
endif ()
