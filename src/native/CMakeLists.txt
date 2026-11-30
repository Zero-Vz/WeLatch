cmake_minimum_required(VERSION 3.22)
project(recall_guard_zygisk CXX)

set(CMAKE_CXX_STANDARD 17)
set(CMAKE_CXX_STANDARD_REQUIRED ON)
set(CMAKE_CXX_VISIBILITY_PRESET hidden)
set(CMAKE_VISIBILITY_INLINES_HIDDEN ON)

add_library(recall_guard_zygisk SHARED zygisk/main.cpp)

target_include_directories(recall_guard_zygisk PRIVATE ${CMAKE_CURRENT_SOURCE_DIR}/zygisk)
find_library(LOG_LIB log)
target_link_libraries(recall_guard_zygisk ${LOG_LIB})
