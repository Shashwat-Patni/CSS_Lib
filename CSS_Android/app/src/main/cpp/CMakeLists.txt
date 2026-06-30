cmake_minimum_required(VERSION 3.22.1)
project("css_core")

add_library(css_core SHARED css_core.cpp)

find_library(log-lib log)

target_link_libraries(css_core ${log-lib})

# Align LOAD segments at 16 KB boundaries — required for Android 15+ / Google Play.
target_link_options(css_core PRIVATE "-Wl,-z,max-page-size=16384")
