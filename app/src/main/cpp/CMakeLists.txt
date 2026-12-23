cmake_minimum_required(VERSION 3.18.1)
project("cupcake_scrub_engine")

add_library(
    cupcake_scrub_engine
    SHARED
    scrub_engine.cpp
)

target_compile_features(
    cupcake_scrub_engine
    PRIVATE
    cxx_std_17
)

target_link_libraries(
    cupcake_scrub_engine
    mediandk
    android
    log
)

target_link_libraries(cupcake_scrub_engine EGL GLESv2)
