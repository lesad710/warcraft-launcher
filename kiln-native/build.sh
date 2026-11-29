#!/usr/bin/env bash
# Kiln's C++ converters for Android arm64 (run on the phone by the launcher).
#   ./build.sh   -> out/bin/<converter> (stripped executables)
set -euo pipefail
HERE="$(cd "$(dirname "$0")" && pwd)"
NDK="${ANDROID_NDK:-$HOME/Android/Sdk/ndk/28.2.13676358}"
SRC=/home/lesad/project/wow/hostdeps/src
KILN=/home/lesad/project/wow/kiln
P="$HERE/prefix"
TC=(-G Ninja -DCMAKE_TOOLCHAIN_FILE="$NDK/build/cmake/android.toolchain.cmake" -DANDROID_ABI=arm64-v8a
    -DANDROID_PLATFORM=android-33 -DANDROID_STL=c++_static -DCMAKE_BUILD_TYPE=Release
    -DCMAKE_FIND_ROOT_PATH="$P" -DCMAKE_PREFIX_PATH="$P")

if [ ! -f "$P/lib/libmeshoptimizer.a" ]; then
  cmake -S "$SRC/meshoptimizer" -B "$HERE/b-mesh" "${TC[@]}" -DCMAKE_INSTALL_PREFIX="$P" >/dev/null
  cmake --build "$HERE/b-mesh" --target install -j16 >/dev/null
fi
if [ ! -f "$P/lib/libstorm.a" ]; then
  cmake -S "$SRC/StormLib" -B "$HERE/b-storm" "${TC[@]}" -DCMAKE_INSTALL_PREFIX="$P" \
    -DSTORM_USE_BUNDLED_LIBRARIES=ON -DBUILD_SHARED_LIBS=OFF -DSTORM_BUILD_TESTS=OFF \
    -DCMAKE_POLICY_VERSION_MINIMUM=3.5 >/dev/null
  cmake --build "$HERE/b-storm" --target install -j16 >/dev/null
fi
if [ ! -d "$P/include/glm" ]; then
  mkdir -p "$P/include"
  cp -r /home/lesad/project/wow/hostdeps/prefix/include/glm "$P/include/"
  [ -d /home/lesad/project/wow/hostdeps/prefix/share/glm ] && mkdir -p "$P/share" && cp -r /home/lesad/project/wow/hostdeps/prefix/share/glm "$P/share/" || true
fi

cmake -S "$KILN/bakers/tools/psp/converter" -B "$HERE/b-kiln" "${TC[@]}" \
  -DPSP_STORMLIB="$P/lib/libstorm.a" -DPSP_STORMLIB_INCLUDE="$P/include" \
  -DCMAKE_CXX_FLAGS="-I$P/include" -DCMAKE_EXE_LINKER_FLAGS="-llog" >/dev/null
TARGETS=(psp_audio_conv psp_char_conv psp_creature_conv psp_dbc_conv psp_emblem_conv psp_framexml_conv
  psp_glue_scene_conv psp_item_conv psp_light_conv psp_minimap_conv psp_model_conv psp_mpq_extract
  psp_sound_conv psp_spellfx_conv psp_terrain_conv)
cmake --build "$HERE/b-kiln" -j16 --target "${TARGETS[@]}"

mkdir -p "$HERE/out/bin"
STRIP="$NDK/toolchains/llvm/prebuilt/linux-x86_64/bin/llvm-strip"
for f in "$HERE"/b-kiln/*; do
  if [ -f "$f" ] && [ -x "$f" ] && file "$f" | grep -q "ELF 64-bit.*aarch64"; then
    "$STRIP" -o "$HERE/out/bin/$(basename "$f")" "$f"
  fi
done
ls -la "$HERE/out/bin"
