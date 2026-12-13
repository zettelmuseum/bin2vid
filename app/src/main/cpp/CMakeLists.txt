cmake_minimum_required(VERSION 3.22.1)
project(bin2vid LANGUAGES CXX)

add_library(bin2vid SHARED frame_writer.cpp)

target_compile_features(bin2vid PRIVATE cxx_std_17)
target_compile_options(bin2vid PRIVATE
    -O3
    -DNDEBUG
    -fvisibility=hidden
    -ffunction-sections
    -fdata-sections
)

target_link_libraries(bin2vid PRIVATE jnigraphics)

target_link_options(bin2vid PRIVATE -Wl,--gc-sections -Wl,-z,max-page-size=16384)
