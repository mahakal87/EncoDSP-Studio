cmake_minimum_required(VERSION 3.22.1)

project(enco_dsp LANGUAGES CXX)

find_package(oboe REQUIRED CONFIG)

add_library(enco_dsp SHARED
    dsp_processor.cpp
    native_audio_engine.cpp
)

target_compile_features(enco_dsp PRIVATE cxx_std_20)
target_compile_options(enco_dsp PRIVATE
    -O3
    -Wall
    -Wextra
    -Werror
)
target_link_options(enco_dsp PRIVATE
    "-Wl,-z,max-page-size=16384"
)
target_link_libraries(enco_dsp PRIVATE
    oboe::oboe
    android
    log
)
