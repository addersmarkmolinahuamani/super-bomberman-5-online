cmake_minimum_required(VERSION 3.22.1)
project("snes_engine")

add_library(
    snes_engine
    SHARED
    snes_engine.cpp
)

target_compile_features(snes_engine PRIVATE cxx_std_17)
target_compile_options(snes_engine PRIVATE -O3 -fvisibility=hidden)

find_library(log-lib log)
find_library(android-lib android)
find_library(aaudio-lib aaudio)

target_link_libraries(
    snes_engine
    ${android-lib}
    ${aaudio-lib}
    ${log-lib}
    dl
)
