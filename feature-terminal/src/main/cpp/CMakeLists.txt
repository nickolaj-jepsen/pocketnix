cmake_minimum_required(VERSION 3.22)
project(pocketnix_ghostty C)

# The library's prefix from Nix (nix/android.nix): lib/<ANDROID_ABI>/libghostty-vt.a and include/. Without one
# nothing builds, and the ghostty engine says it isn't available.
if(NOT POCKETNIX_GHOSTTY_VT)
  return()
endif()

add_library(ghostty-vt STATIC IMPORTED)
set_target_properties(ghostty-vt PROPERTIES
  IMPORTED_LOCATION "${POCKETNIX_GHOSTTY_VT}/lib/${ANDROID_ABI}/libghostty-vt.a"
  INTERFACE_INCLUDE_DIRECTORIES "${POCKETNIX_GHOSTTY_VT}/include"
  # The header marks its symbols dllimport unless static.
  INTERFACE_COMPILE_DEFINITIONS "GHOSTTY_STATIC")

add_library(pocketnix_ghostty SHARED ghostty_shim.c ghostty_input.c ghostty_render.c ghostty_jni.c)
target_compile_options(pocketnix_ghostty PRIVATE -O2 -fvisibility=hidden -Wall -Werror)
# Only the JNI entry points are public.
target_link_options(pocketnix_ghostty PRIVATE -Wl,--exclude-libs,libghostty-vt.a -Wl,--gc-sections)
target_link_libraries(pocketnix_ghostty PRIVATE ghostty-vt)
