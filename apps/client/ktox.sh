#!/usr/bin/env bash
# The build's JDK is headless, so we run kTox with a full JDK from Nix. This JDK
# doesn't look in the system library directories. We give Skiko `libGL.so.1` from
# Nix, and on NixOS also the GPU drivers.
set -eu
java=$PWD/$1 libgl=$(dirname "$(readlink -f "$PWD/$2")") app=$PWD/$3
shift 3
LD_LIBRARY_PATH=$libgl${LD_LIBRARY_PATH:+:$LD_LIBRARY_PATH}
if [ -d /run/opengl-driver/lib ]; then
  LD_LIBRARY_PATH=$LD_LIBRARY_PATH:/run/opengl-driver/lib
fi
export LD_LIBRARY_PATH
JAVABIN=$java exec "$app" "$@"
