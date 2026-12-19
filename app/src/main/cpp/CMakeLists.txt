cmake_minimum_required(VERSION 3.22.1)
project(chessassist)
set(CMAKE_CXX_STANDARD 17)
set(CMAKE_CXX_STANDARD_REQUIRED ON)

set(SF_SRC ${CMAKE_CURRENT_SOURCE_DIR}/stockfish/src)
file(GLOB_RECURSE SF_SOURCES CONFIGURE_DEPENDS ${SF_SRC}/*.cpp)
list(FILTER SF_SOURCES EXCLUDE REGEX ".*/(universal|temp_builds)/.*")

# Gradle only enables this ABI for an explicitly requested debug emulator.
# The x86_64 Android ABI includes SSE4.2 and POPCNT. Keep the same network,
# allocation policy and standalone UCI subprocess as on the phone.
if(ANDROID_ABI STREQUAL "x86_64")
    add_executable(stockfish-bin ${SF_SOURCES} nnue_embed.cpp)
    target_compile_definitions(stockfish-bin PRIVATE USE_PTHREADS USE_SSE2 USE_POPCNT NDEBUG ARCH=x86_64)
    target_compile_options(stockfish-bin PRIVATE -O2 -fno-exceptions -msse4.2 -mpopcnt)
    target_precompile_headers(stockfish-bin PRIVATE android_network.h)
    set_source_files_properties(${SF_SRC}/memory.cpp PROPERTIES SKIP_PRECOMPILE_HEADERS ON)
    # Use our aligned shared embedding instead of incbin in network.cpp.
    set_source_files_properties(${SF_SRC}/nnue/network.cpp PROPERTIES COMPILE_DEFINITIONS UNIVERSAL_BINARY)
else()
    # Same architecture isolation as upstream's arm64-universal build: each variant
    # has its own Stockfish namespace and inert constructors, invoked only after
    # checking HWCAP_ASIMDDP. No dotprod code runs on baseline ARMv8 devices.
    foreach(variant IN ITEMS armv8 armv8_dotprod)
        set(target sf_${variant})
        add_library(${target} OBJECT ${SF_SOURCES})
        target_include_directories(${target} PRIVATE ${SF_SRC} ${SF_SRC}/nnue)
        # Use the same specialization before any translation unit sees Engine.
        target_precompile_headers(${target} PRIVATE android_network.h)
        target_compile_definitions(${target} PRIVATE
            UNIVERSAL_BINARY Stockfish=Stockfish_${variant}
            # Stockfish selects its bitboard and NNUE kernels via this Makefile
            # macro. Clang targeting AArch64 does not define it automatically.
            IS_64BIT USE_PTHREADS USE_NEON=8 USE_POPCNT NDEBUG ARCH=${variant})
        target_compile_options(${target} PRIVATE -O3 -fno-exceptions -funroll-loops -flto=thin)
        set_target_properties(${target} PROPERTIES POSITION_INDEPENDENT_CODE ON)
        if(variant STREQUAL armv8_dotprod)
            target_compile_definitions(${target} PRIVATE USE_NEON_DOTPROD)
            target_compile_options(${target} PRIVATE -march=armv8.2-a+dotprod)
        else()
            target_compile_options(${target} PRIVATE -march=armv8-a)
        endif()

        set(bundle ${CMAKE_CURRENT_BINARY_DIR}/${variant}.o)
        # CMake 3.22 also lists the Clang .pch as an object for OBJECT libraries.
        set(objects "$<FILTER:$<TARGET_OBJECTS:${target}>,INCLUDE,[.]o$>")
        add_custom_command(OUTPUT ${bundle}
            COMMAND ${CMAKE_LINKER} -r -o ${bundle} "${objects}"
            COMMAND ${CMAKE_OBJCOPY} -R .group ${bundle}
            COMMAND ${CMAKE_OBJCOPY} --rename-section .init_array=${variant}_init ${bundle}
            COMMAND ${CMAKE_OBJCOPY} --set-section-flags ${variant}_init=alloc,data ${bundle}
            DEPENDS ${target} $<TARGET_OBJECTS:${target}>
            COMMAND_EXPAND_LISTS VERBATIM)
        set_source_files_properties(${bundle} PROPERTIES EXTERNAL_OBJECT TRUE GENERATED TRUE)
        list(APPEND SF_BUNDLES ${bundle})
    endforeach()

    # One network shared by both namespaces; retain offline, embedded NNUE loading.
    add_executable(stockfish-bin cpu_dispatch.cpp nnue_embed.cpp ${SF_BUNDLES})
    target_compile_options(stockfish-bin PRIVATE -O3 -march=armv8-a)
    target_link_options(stockfish-bin PRIVATE -Wl,-z,nostart-stop-gc)
endif()

target_compile_definitions(stockfish-bin PRIVATE IS_64BIT)
# The assembler .incbin dependency is invisible to Ninja's C++ dependency scanner.
set_source_files_properties(nnue_embed.cpp PROPERTIES
    OBJECT_DEPENDS "${SF_SRC}/nn-1a298aa575a0.nnue")
target_include_directories(stockfish-bin PRIVATE ${SF_SRC})
target_link_options(stockfish-bin PRIVATE -Wl,-z,max-page-size=16384)
set_target_properties(stockfish-bin PROPERTIES
    OUTPUT_NAME libstockfish PREFIX "" SUFFIX .so
    LIBRARY_OUTPUT_DIRECTORY ${CMAKE_LIBRARY_OUTPUT_DIRECTORY}
    RUNTIME_OUTPUT_DIRECTORY ${CMAKE_LIBRARY_OUTPUT_DIRECTORY})
