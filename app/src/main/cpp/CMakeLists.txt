cmake_minimum_required(VERSION 3.22.1)
project(foco-mgc-eis LANGUAGES C CXX)

set(CMAKE_CXX_STANDARD 17)
set(CMAKE_CXX_STANDARD_REQUIRED ON)

set(MGC_EIS_DIR "${CMAKE_CURRENT_SOURCE_DIR}/mgc_eis_reconstruction")
include_directories(${MGC_EIS_DIR})
find_package(Threads REQUIRED)

set(MGC_EIS_SOURCES
    mgc_eis_reconstruction_jni.cpp
    "${MGC_EIS_DIR}/mgc_eis_reconstruction.cpp"
    "${MGC_EIS_DIR}/mgc_type18_engine.cpp"
    "${MGC_EIS_DIR}/mgc_type18_gyro.cpp"
    "${MGC_EIS_DIR}/mgc_type18_lookahead.cpp"
    "${MGC_EIS_DIR}/mgc_type18_projection.cpp"
)

# The reconstructed pose, gyro and homography arithmetic must not be reordered by fast-math.
set_source_files_properties(${MGC_EIS_SOURCES}
    PROPERTIES COMPILE_OPTIONS "-fno-fast-math;-ffp-contract=off"
)

add_library(foco-mgc-eis SHARED ${MGC_EIS_SOURCES})
target_compile_options(foco-mgc-eis PRIVATE -O3 -w)
target_link_libraries(foco-mgc-eis PRIVATE Threads::Threads log android EGL GLESv3)
