#!/usr/bin/env bash
# Unchained Droid: an on-device MCP server that lets an AI assistant control an Android phone.
# Copyright (C) 2026 Gallifree
# This program is free software: you can redistribute it and/or modify it under the terms of the
# GNU General Public License version 3. It comes WITHOUT ANY WARRANTY. See the LICENSE file.
# SPDX-License-Identifier: GPL-3.0-only

# Build libunchaineddroid.so (crates/phone_android) for arm64-v8a into
# android/app/src/main/jniLibs/arm64-v8a/. Called by Gradle (cargoBuild task).
#
#   scripts/build-android-lib.sh [--debug]
#
# - x86_64 hosts: uses cargo-ndk (official NDK toolchain).
# - aarch64 hosts: Google ships no Linux-arm64 NDK binaries, so we compile with
#   the host clang and only use the NDK *sysroot* + target runtime libs, which
#   are architecture independent.
#
# Env: ANDROID_NDK_HOME (or ANDROID_HOME/ndk/<ver>), HOST_LLVM (aarch64 only,
# default: newest /usr/lib/llvm/*), CARGO (cargo binary to use).
set -euo pipefail

API=34
TARGET=aarch64-linux-android
ROOT="$(cd "$(dirname "$0")/.." && pwd)"
OUT="$ROOT/android/app/src/main/jniLibs/arm64-v8a"
PROFILE=release
[[ "${1:-}" == "--debug" ]] && PROFILE=debug
CARGO="${CARGO:-cargo}"
cargo_args=(build -p phone_android --target "$TARGET")
[[ "$PROFILE" == release ]] && cargo_args+=(--release)

if [[ -z "${ANDROID_NDK_HOME:-}" ]]; then
    ANDROID_NDK_HOME="$(ls -d "${ANDROID_HOME:?set ANDROID_HOME or ANDROID_NDK_HOME}"/ndk/* | sort -V | tail -1)"
fi
PREBUILT="$ANDROID_NDK_HOME/toolchains/llvm/prebuilt/linux-x86_64"

case "$(uname -m)" in
x86_64)
    cd "$ROOT"
    exec "$CARGO" ndk -t arm64-v8a -P "$API" -o "$ROOT/android/app/src/main/jniLibs" "${cargo_args[@]:0:3}" \
        $([[ "$PROFILE" == release ]] && echo --release)
    ;;
aarch64)
    HOST_LLVM="${HOST_LLVM:-$(ls -d /usr/lib/llvm/* | sort -V | tail -1)/bin}"
    SYSROOT="$PREBUILT/sysroot"
    RESOURCE_DIR="$(ls -d "$PREBUILT"/lib/clang/* | sort -V | tail -1)"
    TFLAGS="--target=$TARGET$API --sysroot=$SYSROOT"

    # C/C++ built by the cc crate (ring, used by rustls).
    export CC_aarch64_linux_android="$HOST_LLVM/clang"
    export CXX_aarch64_linux_android="$HOST_LLVM/clang++"
    export AR_aarch64_linux_android="$HOST_LLVM/llvm-ar"
    export CFLAGS_aarch64_linux_android="$TFLAGS"
    export CXXFLAGS_aarch64_linux_android="$TFLAGS"
    # Linking: host clang + NDK runtime (compiler-rt builtins, libunwind).
    export CARGO_TARGET_AARCH64_LINUX_ANDROID_LINKER="$HOST_LLVM/clang"
    export CARGO_TARGET_AARCH64_LINUX_ANDROID_RUSTFLAGS="\
-C link-arg=--target=$TARGET$API -C link-arg=--sysroot=$SYSROOT \
-C link-arg=-fuse-ld=lld -C link-arg=-resource-dir=$RESOURCE_DIR \
-C link-arg=-L$RESOURCE_DIR/lib/linux/aarch64"

    cd "$ROOT"
    "$CARGO" "${cargo_args[@]}"
    mkdir -p "$OUT"
    cp "$ROOT/target/$TARGET/$PROFILE/libunchaineddroid.so" "$OUT/"
    echo "-> $OUT/libunchaineddroid.so"
    ;;
*)
    echo "unsupported host $(uname -m)" >&2
    exit 1
    ;;
esac
