cmake_minimum_required(VERSION 3.18)
project(protohub_zygisk LANGUAGES CXX)

add_library(protohub_zygisk SHARED
    zygisk_entry.cpp
    scope.hpp
)

target_compile_features(protohub_zygisk PRIVATE cxx_std_17)

target_compile_options(protohub_zygisk PRIVATE
    -Wall
    -Wextra
    -Wno-unused-parameter
    -fno-exceptions
    -fno-rtti
    -fno-threadsafe-statics
    -fvisibility=hidden
    -fvisibility-inlines-hidden
    -ffunction-sections
    -fdata-sections
    -O2
)

target_link_options(protohub_zygisk PRIVATE
    -Wl,--no-undefined
    -Wl,--gc-sections
    -Wl,--exclude-libs,ALL
    -Wl,-z,max-page-size=16384
)

find_library(LOG_LIB log)
target_link_libraries(protohub_zygisk PRIVATE ${LOG_LIB})
