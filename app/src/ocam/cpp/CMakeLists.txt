# libocam：读写 JPEG 系数、标准原图、隐形水印的图像计算。标准是 tools/ocam_ref.py。
# 同一份代码编两种：安卓（Gradle 调用）和电脑（-DOCAM_HOST=ON，给单元测试用，见 app/build.gradle.kts 的 ocamHostNative）。
cmake_minimum_required(VERSION 3.22)
project(ocam C CXX)
set(CMAKE_CXX_STANDARD 17)
set(CMAKE_CXX_STANDARD_REQUIRED ON)
set(CMAKE_POSITION_INDEPENDENT_CODE ON)
if(NOT CMAKE_BUILD_TYPE)
  set(CMAKE_BUILD_TYPE Release)
endif()

# libjpeg-turbo 不支持 add_subdirectory，所以单独编成静态库再链接。源码包按 SHA-256 核对，对不上就停。
include(ExternalProject)
set(JT_DIR ${CMAKE_BINARY_DIR}/jpeg-turbo)
set(JT_ARGS
  -DCMAKE_BUILD_TYPE=Release -DCMAKE_INSTALL_PREFIX=${JT_DIR} -DCMAKE_INSTALL_LIBDIR=lib -DCMAKE_POSITION_INDEPENDENT_CODE=ON
  -DENABLE_SHARED=0 -DENABLE_STATIC=1 -DWITH_TURBOJPEG=0 -DWITH_TOOLS=0 -DWITH_TESTS=0 -DWITH_JPEG8=0 -DWITH_JPEG7=0)
if(ANDROID)
  list(APPEND JT_ARGS -DCMAKE_TOOLCHAIN_FILE=${CMAKE_TOOLCHAIN_FILE} -DANDROID_ABI=${ANDROID_ABI} -DANDROID_PLATFORM=${ANDROID_PLATFORM} -DCMAKE_MAKE_PROGRAM=${CMAKE_MAKE_PROGRAM})
endif()
if(CMAKE_SYSTEM_PROCESSOR MATCHES "x86_64|AMD64|i.86")
  list(APPEND JT_ARGS -DWITH_SIMD=0)                      # x86 的加速要另装 nasm；x86_64 只有模拟器和 GitHub 上用，不值得
endif()
set(JT_URL https://github.com/libjpeg-turbo/libjpeg-turbo/releases/download/3.2.2/libjpeg-turbo-3.2.2.tar.gz)
get_filename_component(JT_LOCAL ${CMAKE_CURRENT_SOURCE_DIR}/../../../../.local/downloads/libjpeg-turbo-3.2.2.tar.gz ABSOLUTE)
if(EXISTS ${JT_LOCAL})
  set(JT_URL ${JT_LOCAL})                                 # 已经下载过就不再联网；校验值照样核对
endif()
ExternalProject_Add(jpeg_turbo
  URL ${JT_URL}
  URL_HASH SHA256=6d47c2b56790451c118a7a5d6a905c7a0f0ca51ba7adeaf5321f576d95ed385a
  CMAKE_GENERATOR ${CMAKE_GENERATOR}
  CMAKE_ARGS ${JT_ARGS}
  BUILD_BYPRODUCTS ${JT_DIR}/lib/libjpeg.a)
add_library(jpeg STATIC IMPORTED)
set_target_properties(jpeg PROPERTIES IMPORTED_LOCATION ${JT_DIR}/lib/libjpeg.a)
add_dependencies(jpeg jpeg_turbo)

add_library(ocam SHARED ocam_jpeg.cpp ocam_mark.cpp ocam_jni.cpp)
add_dependencies(ocam jpeg_turbo)
target_include_directories(ocam PRIVATE ${JT_DIR}/include)
# 调试版也开优化：不开的话处理一张照片要多花两三秒，模拟器上量出来的时间就没有参考价值。
# 不许编译器合并乘加、不许“快速数学”：电脑和手机要算出一样的数。
target_compile_options(ocam PRIVATE -Wall -Wextra -fvisibility=hidden -O2 -fno-fast-math -ffp-contract=off)
target_link_libraries(ocam PRIVATE jpeg)
if(ANDROID)
  target_link_options(ocam PRIVATE -Wl,--exclude-libs,ALL -Wl,-z,max-page-size=16384)
else()
  find_package(JNI REQUIRED)
  target_include_directories(ocam PRIVATE ${JNI_INCLUDE_DIRS})
endif()
