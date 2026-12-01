cmake_minimum_required(VERSION 3.22)
project(welatch_zygisk CXX)

set(CMAKE_CXX_STANDARD 20)
set(CMAKE_CXX_STANDARD_REQUIRED ON)
set(CMAKE_CXX_VISIBILITY_PRESET hidden)
set(CMAKE_VISIBILITY_INLINES_HIDDEN ON)

# LSPlant headers need C++20. Dobby is a C static library.
add_library(welatch_zygisk SHARED
    bridge/loader.cpp
    bridge/art_symbol.cpp
)

target_include_directories(welatch_zygisk PRIVATE
    ${CMAKE_CURRENT_SOURCE_DIR}/zygisk
    ${CMAKE_CURRENT_SOURCE_DIR}/lsplant
    ${CMAKE_CURRENT_SOURCE_DIR}/dobby
)

# Dobby static inline-hook backend.
add_library(dobby STATIC IMPORTED)
set_target_properties(dobby PROPERTIES
    IMPORTED_LOCATION ${CMAKE_CURRENT_SOURCE_DIR}/dobby/libdobby.a)

# LSPlant shared library. It is loaded at runtime from the module dir, so we link against
# the local copy for symbols but do not rely on its runtime path.
add_library(lsplant SHARED IMPORTED)
set_target_properties(lsplant PROPERTIES
    IMPORTED_LOCATION ${CMAKE_CURRENT_SOURCE_DIR}/lsplant/liblsplant.so)

# LSPlant is resolved at runtime with dlopen/dlsym. Linking against it would emit a
# DT_NEEDED entry, and Zygisk may load this module from a location where the dependency
# cannot be resolved - which fails silently and skips the whole module.
find_library(LOG_LIB log)
find_library(DL_LIB dl)

target_link_libraries(welatch_zygisk
    ${LOG_LIB}
    ${DL_LIB}
    dobby
)
