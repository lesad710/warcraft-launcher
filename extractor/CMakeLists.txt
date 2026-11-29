# WoWee's asset_extract (MPQ -> loose files + manifest) for Android arm64, as a
# standalone executable shipped inside the APK as libwowee_extract.so (Android
# only lets an app execute files from its native library directory). The
# launcher runs it on the phone over /sdcard/wow/Data.
cmake_minimum_required(VERSION 3.20)
project(wowee_extract_android C CXX)
set(CMAKE_CXX_STANDARD 20)
set(CMAKE_CXX_STANDARD_REQUIRED ON)

set(WOWEE ${CMAKE_CURRENT_SOURCE_DIR}/../../src)
set(STORMLIB_SRC ${CMAKE_CURRENT_SOURCE_DIR}/../../hostdeps/src/StormLib)
set(GLM_INC ${CMAKE_CURRENT_SOURCE_DIR}/../../hostdeps/prefix/include)

# StormLib with its bundled bzip2/zlib/libtomcrypt (nothing to find on Android).
set(STORM_USE_BUNDLED_LIBRARIES ON CACHE BOOL "" FORCE)
set(STORM_SKIP_INSTALL ON CACHE BOOL "" FORCE)
set(BUILD_SHARED_LIBS OFF CACHE BOOL "" FORCE)
set(STORM_BUILD_TESTS OFF CACHE BOOL "" FORCE)
add_subdirectory(${STORMLIB_SRC} stormlib EXCLUDE_FROM_ALL)

add_executable(wowee_extract
    ${WOWEE}/tools/asset_extract/main.cpp
    ${WOWEE}/tools/asset_extract/extractor.cpp
    ${WOWEE}/tools/asset_extract/path_mapper.cpp
    ${WOWEE}/tools/asset_extract/manifest_writer.cpp
    ${WOWEE}/tools/asset_extract/open_format_emitter.cpp
    ${WOWEE}/src/pipeline/dbc_loader.cpp
    ${WOWEE}/src/pipeline/blp_loader.cpp
    ${WOWEE}/src/pipeline/dds_loader.cpp
    ${WOWEE}/src/pipeline/m2_loader.cpp
    ${WOWEE}/src/pipeline/wmo_loader.cpp
    ${WOWEE}/src/pipeline/adt_loader.cpp
    ${WOWEE}/src/pipeline/wowee_model.cpp
    ${WOWEE}/src/pipeline/wowee_building.cpp
    ${WOWEE}/src/pipeline/wowee_collision.cpp
    ${WOWEE}/src/core/logger.cpp
)
target_include_directories(wowee_extract PRIVATE
    ${WOWEE}/include ${WOWEE}/tools/asset_extract ${STORMLIB_SRC}/src)
target_include_directories(wowee_extract SYSTEM PRIVATE ${WOWEE}/extern ${GLM_INC})
target_compile_definitions(wowee_extract PRIVATE GLM_ENABLE_EXPERIMENTAL)
target_link_libraries(wowee_extract PRIVATE storm z log)
# PIE executable named like a library so the APK installer unpacks it into nativeLibraryDir.
set_target_properties(wowee_extract PROPERTIES OUTPUT_NAME "libwowee_extract.so" SUFFIX "")
