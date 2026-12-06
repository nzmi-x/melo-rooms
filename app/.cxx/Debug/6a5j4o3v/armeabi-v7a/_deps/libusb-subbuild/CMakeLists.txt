# Distributed under the OSI-approved BSD 3-Clause License.  See accompanying
# file Copyright.txt or https://cmake.org/licensing for details.

cmake_minimum_required(VERSION 3.22.1-g37088a8)

# We name the project and the target for the ExternalProject_Add() call
# to something that will highlight to the user what we are working on if
# something goes wrong and an error message is produced.

project(libusb-populate NONE)



include(ExternalProject)
ExternalProject_Add(libusb-populate
                     "UPDATE_DISCONNECTED" "False" "URL" "https://github.com/libusb/libusb/releases/download/v1.0.27/libusb-1.0.27.tar.bz2" "URL_HASH" "SHA256=ffaa41d741a8a3bee244ac8e54a72ea05bf2879663c098c82fc5757853441575"
                    SOURCE_DIR          "/home/naz/Documents/melo-rooms/app/.cxx/Debug/6a5j4o3v/armeabi-v7a/_deps/libusb-src"
                    BINARY_DIR          "/home/naz/Documents/melo-rooms/app/.cxx/Debug/6a5j4o3v/armeabi-v7a/_deps/libusb-build"
                    CONFIGURE_COMMAND   ""
                    BUILD_COMMAND       ""
                    INSTALL_COMMAND     ""
                    TEST_COMMAND        ""
                    USES_TERMINAL_DOWNLOAD  YES
                    USES_TERMINAL_UPDATE    YES
)


