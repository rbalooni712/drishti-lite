cmake_minimum_required(VERSION 3.22.1)
project(drishti C CXX)

set(TP ${CMAKE_CURRENT_SOURCE_DIR}/third_party)

# ---------------------------------------------------------------- libusb ----
# Same source list as libusb/android/jni/libusb.mk (libusb 1.0.30)
set(USB ${TP}/libusb/libusb)
add_library(usb1 STATIC
    ${USB}/core.c
    ${USB}/descriptor.c
    ${USB}/hotplug.c
    ${USB}/io.c
    ${USB}/sync.c
    ${USB}/strerror.c
    ${USB}/os/linux_usbfs.c
    ${USB}/os/events_posix.c
    ${USB}/os/threads_posix.c
    ${USB}/os/linux_netlink.c)
target_include_directories(usb1
    PRIVATE ${TP}/libusb/android ${USB}/os
    PUBLIC ${USB})
set_target_properties(usb1 PROPERTIES C_STANDARD 11 C_EXTENSIONS ON)
target_compile_options(usb1 PRIVATE -O2 -pthread -fvisibility=hidden
    -Wno-unused-parameter -Wno-sign-compare)
target_link_libraries(usb1 PUBLIC log)

# ------------------------------------------------------------- libhackrf ----
# Patched: adds hackrf_open_by_fd() and disables USB discovery (non-root Android)
add_library(hackrf STATIC ${TP}/libhackrf/hackrf.c)
target_include_directories(hackrf PUBLIC ${TP}/libhackrf)
target_compile_definitions(hackrf PRIVATE
    DISABLE_USB_DEVICE_DISCOVERY
    LIBRARY_VERSION="2026.11-drishti"
    LIBRARY_RELEASE="drishti-android")
target_compile_options(hackrf PRIVATE -O2 -Wno-unused-parameter)
target_link_libraries(hackrf PUBLIC usb1)

# ------------------------------------------------------- kepyur (colour) ----
# Colour analog video. Fetched by ./fetch-kepyur.sh, never committed here:
# kepyur is GPL-2.0 and linking it makes libdrishti.so a combined work under
# GPL-2.0. Without the fetch this is simply absent and colour_video.cpp builds
# as a stub, so the app still compiles and the monochrome path is unchanged.
set(KEPYUR_DIR ${CMAKE_CURRENT_SOURCE_DIR}/third_party/kepyur/native/dsp)
set(KEPYUR_SOURCES "")
if(EXISTS "${KEPYUR_DIR}/sources.cmake")
    include("${KEPYUR_DIR}/sources.cmake")
    set(KEPYUR_SOURCES ${KEPYUR_DSP_SOURCES})
    message(STATUS "DRISHTI: colour video enabled (kepyur at ${KEPYUR_DIR})")
else()
    message(STATUS "DRISHTI: colour video DISABLED - run app/src/main/cpp/fetch-kepyur.sh to enable")
endif()

# -------------------------------------------------------- DRISHTI engine ----
add_library(drishti SHARED
    native-lib.cpp
    engine.cpp
    sweep_processor.cpp
    video_demod.cpp
    colour_video.cpp
    rc_dwell.cpp
    droneid.cpp
    wideband.cpp
    ${KEPYUR_SOURCES})

# kepyur is C++20 (default member initialisers on bitfields, designated
# initialisers, <numbers>). The rest of the engine is happy at that standard
# too, so the whole target is built with it rather than mixing standards.
set_target_properties(drishti PROPERTIES CXX_STANDARD 20 CXX_STANDARD_REQUIRED ON)

if(KEPYUR_SOURCES)
    target_compile_definitions(drishti PRIVATE DRISHTI_WITH_KEPYUR)
    target_include_directories(drishti PRIVATE ${KEPYUR_DIR})
    # kepyur's own warnings are not DRISHTI's to fix, and -Wall below would
    # make them noise on every build.
    set_source_files_properties(${KEPYUR_SOURCES} PROPERTIES
        COMPILE_OPTIONS "-Wno-unused-parameter;-Wno-sign-compare")
endif()
# -O3 even in debug builds: the FFT runs thousands of times per second.
target_compile_options(drishti PRIVATE -O3 -ffast-math -Wall)
# The DroneID decoder relies on isfinite() and exact CRC-gated arithmetic;
# fast-math is allowed to assume away NaN/Inf, so keep IEEE semantics there.
set_source_files_properties(droneid.cpp PROPERTIES COMPILE_OPTIONS "-fno-fast-math")
target_link_libraries(drishti hackrf android log)
