cmake_minimum_required(VERSION 3.22)
project(pocketnix_core C)

add_library(pocketnix_core SHARED guest_ram.c)
target_compile_options(pocketnix_core PRIVATE -O2 -fvisibility=hidden -Wall -Werror)
target_link_libraries(pocketnix_core android)
