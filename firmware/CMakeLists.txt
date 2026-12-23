cmake_minimum_required(VERSION 3.22)
include($ENV{IDF_PATH}/tools/cmake/project.cmake)
idf_build_set_property(MINIMAL_BUILD ON)
set(PROJECT_VER "1.1.3-rc.10") # what the panel shows and tools/release.sh name the build by it
project(keypet)
