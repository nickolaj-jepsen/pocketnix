cmake_minimum_required(VERSION 3.22)
project(pocketnix_qemu C)

add_library(pocketnix_qemu SHARED spawn.c)
target_compile_options(pocketnix_qemu PRIVATE -O2 -fvisibility=hidden -Wall -Werror)
