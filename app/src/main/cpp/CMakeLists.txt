cmake_minimum_required(VERSION 3.16)
project(aomjni C CXX)

# ---------------------------------------------------------------------------------------------
# BẮT BUỘC đặt ở ngay đầu file, TRƯỚC add_subdirectory(libaom / svt-av1):
# libaom và SVT-AV1 đều tự gọi enable_language(ASM). Ngôn ngữ ASM chỉ được dò compiler MỘT lần, nên nếu
# để chúng gọi trước thì CMake chọn /usr/bin/as của máy chủ (không hiểu --sysroot, sai kiến trúc) -> lỗi dav1d_asm.S.
# Ép dùng đúng clang của NDK (cùng compiler với C) rồi mới bật ASM.
# ---------------------------------------------------------------------------------------------
set(CMAKE_ASM_COMPILER "${CMAKE_C_COMPILER}" CACHE FILEPATH "" FORCE)
if(CMAKE_C_COMPILER_TARGET)
  set(CMAKE_ASM_COMPILER_TARGET "${CMAKE_C_COMPILER_TARGET}")
elseif(ANDROID_PLATFORM_LEVEL)
  set(CMAKE_ASM_FLAGS "${CMAKE_ASM_FLAGS} --target=aarch64-none-linux-android${ANDROID_PLATFORM_LEVEL}")
endif()
enable_language(ASM)
message(STATUS "ASM compiler = ${CMAKE_ASM_COMPILER}")
if(CMAKE_ASM_COMPILER MATCHES "/as$")
  message(FATAL_ERROR "ASM compiler đang là ${CMAKE_ASM_COMPILER}, phải là clang của NDK")
endif()

# libaom luôn build ở Release (nếu không, bản debug của app sẽ chạy -O0 và cực chậm)
set(CMAKE_BUILD_TYPE Release CACHE STRING "" FORCE)
set(CMAKE_POSITION_INDEPENDENT_CODE ON)

# Chỉ giữ phần encoder, bỏ mọi thứ không cần
set(ENABLE_DOCS 0 CACHE BOOL "" FORCE)
set(ENABLE_EXAMPLES 0 CACHE BOOL "" FORCE)
set(ENABLE_TOOLS 0 CACHE BOOL "" FORCE)
set(ENABLE_TESTS 0 CACHE BOOL "" FORCE)
set(ENABLE_TESTDATA 0 CACHE BOOL "" FORCE)
set(CONFIG_AV1_DECODER 0 CACHE STRING "" FORCE)
set(CONFIG_AV1_HIGHBITDEPTH 0 CACHE STRING "" FORCE)
set(CONFIG_WEBM_IO 0 CACHE STRING "" FORCE)
set(CONFIG_LIBYUV 0 CACHE STRING "" FORCE)
set(CONFIG_MULTITHREAD 1 CACHE STRING "" FORCE)
set(CONFIG_PIC 1 CACHE STRING "" FORCE)
set(BUILD_SHARED_LIBS 0 CACHE BOOL "" FORCE)

# Nguồn libaom: dùng thư mục libaom/ nếu còn trong repo; nếu đã xoá thì tải đúng tag (repo nhẹ, nâng cấp chỉ cần đổi tag)
set(AOM_TAG "v3.15.3" CACHE STRING "Tag libaom khi không có thư mục libaom/ cục bộ")
if(EXISTS "${CMAKE_CURRENT_SOURCE_DIR}/libaom/CMakeLists.txt")
  set(AOM_SRC "${CMAKE_CURRENT_SOURCE_DIR}/libaom")
else()
  include(FetchContent)
  FetchContent_Declare(libaom
    GIT_REPOSITORY https://aomedia.googlesource.com/aom
    GIT_TAG ${AOM_TAG}
    GIT_SHALLOW TRUE
    GIT_PROGRESS FALSE)
  FetchContent_GetProperties(libaom)
  if(NOT libaom_POPULATED)
    FetchContent_Populate(libaom)
  endif()
  set(AOM_SRC "${libaom_SOURCE_DIR}")
endif()

add_subdirectory(${AOM_SRC} ${CMAKE_CURRENT_BINARY_DIR}/libaom_build EXCLUDE_FROM_ALL)

add_library(aomjni SHARED aomjni.c)
target_include_directories(aomjni PRIVATE ${AOM_SRC})
target_compile_options(aomjni PRIVATE -O3)
target_link_libraries(aomjni aom log)


# ---------------------------------------------------------------------------------------------
# SVT-AV1: dùng thư mục svt-av1/ nếu có trong repo; không thì tải đúng tag (đổi tag để nâng cấp)
# Build thành libsvtjni.so riêng, nên nếu một bên không nạp được thì bên kia vẫn chạy.
# ---------------------------------------------------------------------------------------------

set(BUILD_APPS OFF CACHE BOOL "" FORCE)
set(BUILD_TESTING OFF CACHE BOOL "" FORCE)
set(EXCLUDE_HASH ON CACHE BOOL "" FORCE)        # không gọi git để lấy hash (bản tải về không có .git)
set(ENABLE_AVX512 OFF CACHE BOOL "" FORCE)      # arm64: clang vẫn nhận cờ -mavx512f nên SVT tự bật AVX-512 -> lỗi immintrin.h; ép tắt
set(SVT_AV1_LTO OFF CACHE BOOL "" FORCE)        # tắt LTO cho build nhanh và ccache hoạt động
set(SVT_TAG "v4.3.1" CACHE STRING "Tag SVT-AV1 khi không có thư mục svt-av1/ cục bộ")
if(EXISTS "${CMAKE_CURRENT_SOURCE_DIR}/svt-av1/CMakeLists.txt")
  set(SVT_SRC "${CMAKE_CURRENT_SOURCE_DIR}/svt-av1")
else()
  include(FetchContent)
  FetchContent_Declare(svtav1
    GIT_REPOSITORY https://gitlab.com/AOMediaCodec/SVT-AV1.git
    GIT_TAG ${SVT_TAG}
    GIT_SHALLOW TRUE
    GIT_PROGRESS FALSE)
  FetchContent_GetProperties(svtav1)
  if(NOT svtav1_POPULATED)
    FetchContent_Populate(svtav1)
  endif()
  set(SVT_SRC "${svtav1_SOURCE_DIR}")
endif()

add_subdirectory(${SVT_SRC} ${CMAKE_CURRENT_BINARY_DIR}/svt_build EXCLUDE_FROM_ALL)

add_library(svtjni SHARED svtjni.c)
target_include_directories(svtjni PRIVATE ${SVT_SRC}/Source/API)
target_compile_options(svtjni PRIVATE -O3)
target_link_libraries(svtjni SvtAv1Enc log)
