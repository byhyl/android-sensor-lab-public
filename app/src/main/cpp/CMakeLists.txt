cmake_minimum_required(VERSION 3.22)
project(walk LANGUAGES CXX)
add_library(walk SHARED walk.cpp)
target_link_options(walk PRIVATE "-Wl,-z,max-page-size=16384")
