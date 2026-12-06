# Distributed under the OSI-approved BSD 3-Clause License.  See accompanying
# file Copyright.txt or https://cmake.org/licensing for details.

cmake_minimum_required(VERSION 3.22.1-g37088a8)

# We name the project and the target for the ExternalProject_Add() call
# to something that will highlight to the user what we are working on if
# something goes wrong and an error message is produced.

project(oboe-populate NONE)



include(ExternalProject)
ExternalProject_Add(oboe-populate
                     "UPDATE_DISCONNECTED" "False" "URL" "https://github.com/google/oboe/archive/refs/tags/1.11.0.tar.gz" "URL_HASH" "SHA256=0ccf2110640a2b4489f1c93a404f2978656b434d8c5dc9cb6258f9cc95c79b15"
                    SOURCE_DIR          "/home/naz/Documents/melo-rooms/app/.cxx/Debug/6a5j4o3v/armeabi-v7a/_deps/oboe-src"
                    BINARY_DIR          "/home/naz/Documents/melo-rooms/app/.cxx/Debug/6a5j4o3v/armeabi-v7a/_deps/oboe-build"
                    CONFIGURE_COMMAND   ""
                    BUILD_COMMAND       ""
                    INSTALL_COMMAND     ""
                    TEST_COMMAND        ""
                    USES_TERMINAL_DOWNLOAD  YES
                    USES_TERMINAL_UPDATE    YES
)


