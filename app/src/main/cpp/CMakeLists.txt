cmake_minimum_required(VERSION 3.22)
project(cutefish LANGUAGES C CXX)
set(ANLAND ${CMAKE_CURRENT_SOURCE_DIR}/../../../../anland)
add_library(cutefish SHARED session.cpp display.cpp audio.cpp
    ${ANLAND}/libdisplay_consumer/display_consumer.c
    ${ANLAND}/common/socket_utils.c
    ${ANLAND}/libdisplay_daemon/display_daemon.c)
target_include_directories(cutefish PRIVATE ${ANLAND})
target_compile_features(cutefish PRIVATE cxx_std_17 c_std_11)
target_link_libraries(cutefish PRIVATE log android aaudio)

if(CMAKE_BUILD_TYPE STREQUAL "Debug")
    set(BUILD_TESTING ON CACHE BOOL "Build transport checks")
    add_subdirectory(${ANLAND}/../cutefish-compositor backend)
endif()
