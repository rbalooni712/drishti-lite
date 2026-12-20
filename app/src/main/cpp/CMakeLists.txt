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

# -------------------------------------------------------- DRISHTI engine ----
add_library(drishti SHARED
    native-lib.cpp
    engine.cpp
    sweep_processor.cpp
    video_demod.cpp
    rc_dwell.cpp
    droneid.cpp
    wideband.cpp)
# -O3 even in debug builds: the FFT runs thousands of times per second.
target_compile_options(drishti PRIVATE -O3 -ffast-math -Wall)
# The DroneID decoder relies on isfinite() and exact CRC-gated arithmetic;
# fast-math is allowed to assume away NaN/Inf, so keep IEEE semantics there.
set_source_files_properties(droneid.cpp PROPERTIES COMPILE_OPTIONS "-fno-fast-math")
target_link_libraries(drishti hackrf android log)
