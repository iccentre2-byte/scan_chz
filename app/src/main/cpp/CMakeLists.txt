cmake_minimum_required(VERSION 3.22)
project(chz_datamatrix LANGUAGES C CXX)

include(FetchContent)
set(BUILD_SHARED_LIBS OFF CACHE BOOL "" FORCE)
set(ZXING_WRITERS OFF CACHE STRING "" FORCE)
set(ZXING_ENABLE_1D ON CACHE BOOL "" FORCE)
set(ZXING_ENABLE_QRCODE ON CACHE BOOL "" FORCE)
foreach(symbology AZTEC MAXICODE PDF417)
    set(ZXING_ENABLE_${symbology} OFF CACHE BOOL "" FORCE)
endforeach()
set(CMAKE_POSITION_INDEPENDENT_CODE ON)
FetchContent_Declare(zxing
    URL https://codeload.github.com/zxing-cpp/zxing-cpp/tar.gz/refs/tags/v3.2.1
    URL_HASH SHA256=c34828c2d6aa31bf1b5519147c7963049ca5621fca8173f1c979c4740bd4d885
    SOURCE_SUBDIR core
)
FetchContent_MakeAvailable(zxing)

add_library(chz_datamatrix SHARED camera_decoder.cpp)
target_compile_features(chz_datamatrix PRIVATE cxx_std_20)
target_compile_options(chz_datamatrix PRIVATE -fvisibility=hidden)
target_link_options(chz_datamatrix PRIVATE -Wl,-z,max-page-size=16384)
target_link_libraries(chz_datamatrix PRIVATE ZXing::ZXing jnigraphics)
