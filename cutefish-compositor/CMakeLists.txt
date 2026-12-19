cmake_minimum_required(VERSION 3.22)
project(CutefishAnland LANGUAGES C CXX)
include(CTest)
set(ANLAND ${CMAKE_CURRENT_SOURCE_DIR}/../anland)
add_subdirectory(${ANLAND} anland)
if(ANDROID)
    # Device transport test only. PipeWire and camera stay in Debian.
    include(${ANLAND}/libdisplay_producer/presentation.cmake)
    add_library(display_producer STATIC
        ${ANLAND}/libdisplay_producer/display_producer.c
        ${ANLAND}/libdisplay_producer/anland_device.c
        ${ANLAND}/libdisplay_producer/anland_buffer_registry.c)
    target_link_libraries(display_producer PUBLIC anland_presentation socket_utils)
endif()
add_library(cutefish_anland STATIC src/backend/anland/anland_backend.cpp)
target_compile_features(cutefish_anland PUBLIC cxx_std_20)
target_include_directories(cutefish_anland PUBLIC src/backend/anland)
target_link_libraries(cutefish_anland PUBLIC display_producer)
if(BUILD_TESTING)
    if(ANDROID)
        add_library(transport_test SHARED tests/transport.cpp tests/surface_android.cpp)
        target_link_libraries(transport_test PRIVATE EGL GLESv2 log)
    else()
        add_executable(transport_test tests/transport.cpp)
        add_test(NAME cutefish_transport COMMAND transport_test)
        set_tests_properties(cutefish_transport PROPERTIES TIMEOUT 15)
    endif()
    target_sources(transport_test PRIVATE ${ANLAND}/libdisplay_consumer/display_consumer.c)
    target_include_directories(transport_test PRIVATE ${ANLAND})
    target_compile_definitions(transport_test PRIVATE
        connect_to_deamon=consumer_connect_to_deamon disconnect=consumer_disconnect
        get_data_fd=consumer_get_data_fd get_audio_fd=consumer_get_audio_fd
        set_fallback_callback=consumer_set_fallback_callback)
    target_link_libraries(transport_test PRIVATE cutefish_anland display_daemon_lib)
endif()
