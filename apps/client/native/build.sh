#!/bin/sh
# Build `libtox4j-c.so` (`libtox4j-c.dylib` on macOS) with toxcore, libsodium, opus and libvpx linked in. On Linux,
# also build `libktox-v4l2.so` for webcam video in calls.
#
# Desktop builds use c-toxcore from `TOXCORE_SRC` if set, and otherwise clone its master. Android builds use toxcore
# from `TOXCORE_ANDROID` and the NDK from `ANDROID_NDK_HOME`, which `shell.nix` sets.
set -eu

HERE=$(cd "$(dirname "$0")" && pwd)
TOX4J=$(cd "$HERE/../../.." && pwd)
BUILD_DIR=${BUILD_DIR:-${XDG_CACHE_HOME:-$HOME/.cache}/tox4j-client}
DOWNLOADS=$BUILD_DIR/downloads
JOBS=$(getconf _NPROCESSORS_ONLN)
# Only `android` sets this. Ignore any value from the environment.
TOXCORE_PREFIX=

# Download `$2` if needed, check its hash, unpack it into `$BUILD/$1` and change into that directory.
unpack() {
  name=$1 url=$2 sha256=$3
  file=$DOWNLOADS/$(basename "$url")
  [ -f "$file" ] || curl -fsSLo "$file" "$url"
  # macOS has shasum, or a sha256sum that takes other options than the one of
  # coreutils. Both print the checksum first.
  if command -v sha256sum >/dev/null; then
    sum=$(sha256sum <"$file")
  else
    sum=$(shasum -a 256 <"$file")
  fi
  if [ "${sum%% *}" != "$sha256" ]; then
    echo "$file has the wrong checksum: ${sum%% *}" >&2
    exit 1
  fi
  rm -rf "${BUILD:?}/$name" && mkdir -p "$BUILD/$name"
  tar xf "$file" -C "$BUILD/$name" --strip-components=1
  cd "$BUILD/$name"
}

# Check if `$1` still needs to be built.
todo() {
  [ ! -f "$BUILD/$1.done" ]
}

done_() {
  touch "$BUILD/$1.done"
}

# Build everything for one target. The caller sets `NAME`, `OUT`, `LIB`, `CONFIGURE_HOST`, `VPX_TARGET`, `VPX_AS`,
# `CMAKE_TARGET`, `LDFLAGS_SO` and `STRIP_FLAGS`. If `TOXCORE_PREFIX` is set, we use the toxcore there and don't build
# it.
build() {
  BUILD=$BUILD_DIR/$NAME
  PREFIX=${TOXCORE_PREFIX:-$BUILD/prefix}
  mkdir -p "$BUILD" "$DOWNLOADS" "$OUT"
  export PKG_CONFIG_LIBDIR=$PREFIX/lib/pkgconfig
  export PKG_CONFIG_PATH=$PKG_CONFIG_LIBDIR
  CMAKE="-G Ninja -DCMAKE_BUILD_TYPE=Release -DCMAKE_INSTALL_PREFIX=$PREFIX -DCMAKE_INSTALL_LIBDIR=lib
    -DCMAKE_PREFIX_PATH=$PREFIX -DCMAKE_POSITION_INDEPENDENT_CODE=ON -DBUILD_SHARED_LIBS=OFF
    -DCMAKE_CXX_STANDARD=17 $CMAKE_TARGET"

  if [ -z "${TOXCORE_PREFIX-}" ]; then
    if todo libsodium; then
      unpack libsodium https://github.com/jedisct1/libsodium/releases/download/1.0.22-RELEASE/libsodium-1.0.22.tar.gz \
        adbdd8f16149e81ac6078a03aca6fc03b592b89ef7b5ed83841c086191be3349
      # shellcheck disable=SC2086
      ./configure $CONFIGURE_HOST --prefix="$PREFIX" --disable-shared --with-pic
      make -j"$JOBS" install
      done_ libsodium
    fi

    if todo opus; then
      unpack opus https://downloads.xiph.org/releases/opus/opus-1.6.1.tar.gz \
        6ffcb593207be92584df15b32466ed64bbec99109f007c82205f0194572411a1
      # shellcheck disable=SC2086
      ./configure $CONFIGURE_HOST --prefix="$PREFIX" --disable-shared --with-pic --disable-doc \
        --disable-extra-programs
      make -j"$JOBS" install
      done_ opus
    fi

    if todo libvpx; then
      unpack libvpx https://storage.googleapis.com/downloads.webmproject.org/releases/webm/libvpx-1.17.0.tar.gz \
        7f98aae5c52c46e85b7b26feabcab9b1554605e771bd1df1d6e6a00ee22fa8ed
      # shellcheck disable=SC2086
      AS=$VPX_AS ./configure --prefix="$PREFIX" $VPX_TARGET --disable-vp9 --disable-examples \
        --disable-tools --disable-docs --disable-unit-tests --enable-pic
      make -j"$JOBS" install
      done_ libvpx
    fi

    rm -rf "$BUILD/c-toxcore"
    if [ -n "${TOXCORE_SRC-}" ]; then
      cp -r "$TOXCORE_SRC" "$BUILD/c-toxcore"
    else
      git clone --depth=1 --recursive https://github.com/TokTok/c-toxcore "$BUILD/c-toxcore"
    fi
    cd "$BUILD/c-toxcore"
    # shellcheck disable=SC2086
    cmake -B _build $CMAKE -DENABLE_SHARED=OFF -DENABLE_STATIC=ON -DBOOTSTRAP_DAEMON=OFF \
      -DDHT_BOOTSTRAP=OFF -DMUST_BUILD_TOXAV=ON -DEXPERIMENTAL_API=ON -DUNITTEST=OFF -DAUTOTEST=OFF
    cmake --build _build -j"$JOBS" --target install
  fi

  rm -rf "$BUILD/tox4j"
  # shellcheck disable=SC2086
  cmake -S "$TOX4J/lib/src/main/cpp" -B "$BUILD/tox4j" $CMAKE \
    -DCMAKE_SHARED_LINKER_FLAGS="$LDFLAGS_SO" -DCMAKE_SKIP_RPATH=ON
  cmake --build "$BUILD/tox4j" -j"$JOBS"
  # shellcheck disable=SC2086
  "${STRIP:-strip}" $STRIP_FLAGS -o "$OUT/$LIB" "$BUILD/tox4j/$LIB"
  echo "built $OUT/$LIB"
}

desktop() {
  NAME=desktop
  # Match Compose Desktop platform names for packaged library lookup.
  case $(uname -s) in
    Linux) OS=linux LIB=libtox4j-c.so ;;
    Darwin) OS=macos LIB=libtox4j-c.dylib ;;
    *) echo "unsupported OS: $(uname -s)" >&2 && exit 1 ;;
  esac
  case $(uname -m) in
    x86_64) ARCH=x64 ;;
    aarch64 | arm64) ARCH=arm64 ;;
    *) echo "unsupported CPU: $(uname -m)" >&2 && exit 1 ;;
  esac
  OUT=$HERE/out/desktop/$OS-$ARCH
  CONFIGURE_HOST=
  VPX_TARGET=
  VPX_AS=nasm
  CMAKE_TARGET=
  if [ "$OS" = linux ]; then
    # The library ships to other machines. They may not have the `libstdc++` we built with.
    LDFLAGS_SO="-static-libstdc++ -static-libgcc"
    STRIP_FLAGS=
  else
    # macOS comes with libc++. We strip only local symbols (`-x`) so the library keeps its exports.
    LDFLAGS_SO=
    STRIP_FLAGS=-x
  fi
  build
  if [ "$OS" = linux ]; then
    cc -O2 -Wall -Wextra -Wno-unused-parameter -shared -fPIC -I"$JAVA_HOME/include" -I"$JAVA_HOME/include/linux" \
      "$HERE/v4l2.c" -o "$OUT/libktox-v4l2.so"
  fi
}

android() {
  ABI=$1
  NDK=$ANDROID_NDK_HOME
  NAME=android-$ABI
  OUT=$HERE/out/android/$ABI
  LIB=libtox4j-c.so
  STRIP_FLAGS=
  TOXCORE_PREFIX=$(readlink -f "$TOXCORE_ANDROID/$ABI")
  [ -d "$TOXCORE_PREFIX" ] || { echo "no toxcore for $ABI in $TOXCORE_ANDROID" >&2 && exit 1; }
  CMAKE_TARGET="-DCMAKE_TOOLCHAIN_FILE=$NDK/build/cmake/android.toolchain.cmake -DANDROID_ABI=$ABI
    -DANDROID_PLATFORM=android-26 -DANDROID_STL=c++_static -DCMAKE_FIND_ROOT_PATH=$TOXCORE_PREFIX"
  # Android 15 devices can use 16 KB pages.
  LDFLAGS_SO="-Wl,-z,max-page-size=16384 -llog"
  STRIP=$NDK/toolchains/llvm/prebuilt/linux-x86_64/bin/llvm-strip
  build
}

case ${1-} in
  desktop) desktop ;;
  android)
    shift
    [ $# -gt 0 ] || set -- arm64-v8a x86_64
    for abi in "$@"; do
      (android "$abi")
    done
    ;;
  *) echo "usage: $0 desktop | android [ABI...]" >&2 && exit 1 ;;
esac
