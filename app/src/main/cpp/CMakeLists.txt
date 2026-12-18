cmake_minimum_required(VERSION 3.22)
project(pocketsamp_supervisor C)

# Supervisor ptrace untuk PHP statis: executable PIE yang dipaketkan
# sebagai jniLib (libphpsupervisor.so) agar diekstrak Android ke
# nativeLibraryDir dan bisa dieksekusi, sama seperti libphp.so.
add_library(phpsupervisor SHARED php_supervisor.c)
target_compile_options(phpsupervisor PRIVATE -O2 -fPIE)
target_link_options(phpsupervisor PRIVATE -pie)
