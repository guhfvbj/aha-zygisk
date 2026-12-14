cmake_minimum_required(VERSION 3.18)
project(aha_zygisk LANGUAGES CXX)

add_library(aha_zygisk SHARED
    zygisk_entry.cpp
    scope.hpp
)

target_compile_features(aha_zygisk PRIVATE cxx_std_17)

target_compile_options(aha_zygisk PRIVATE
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

target_link_options(aha_zygisk PRIVATE
    -Wl,--no-undefined
    -Wl,--gc-sections
    -Wl,--exclude-libs,ALL
    -Wl,-z,max-page-size=16384
)

find_library(LOG_LIB log)
target_link_libraries(aha_zygisk PRIVATE ${LOG_LIB})
