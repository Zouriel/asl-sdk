#!/usr/bin/env bash
# Fetch and transform the pinned Termux libraries used by asl_core.
# Requires: curl, ar, tar, sha256sum, patchelf. This is comparison-only
# unless --write is supplied.
set -euo pipefail

# The x86_64 package hashes were read from Termux's binary-x86_64 Packages
# index when these artifacts were pinned. PRoot is no longer retained by the
# primary repository, so its x86_64 download falls back to the mirror below.
readonly PROOT_VERSION='5.1.107.102'
readonly TALLOC_VERSION='2.5.0'
readonly SHMEM_VERSION='0.7'
readonly TERMUX_USR='data/data/com.termux/files/usr'

write=false
abi='all'
while (($#)); do
    case $1 in
        --write) write=true ;;
        --abi)
            [[ $# -ge 2 ]] || { echo 'missing value for --abi' >&2; exit 2; }
            abi=$2
            shift
            ;;
        --abi=*) abi=${1#--abi=} ;;
        *) echo "usage: $0 [--write] [--abi arm64-v8a|x86_64|all]" >&2; exit 2 ;;
    esac
    shift
done
case $abi in arm64-v8a|x86_64|all) ;; *) echo "unsupported ABI: $abi" >&2; exit 2 ;; esac

command -v patchelf >/dev/null || { echo 'patchelf is required (install it on PATH, e.g. ~/.local/bin/patchelf)' >&2; exit 1; }
for command in curl ar tar sha256sum; do command -v "$command" >/dev/null || { echo "$command is required" >&2; exit 1; }; done

repo=$(cd "$(dirname "${BASH_SOURCE[0]}")/../.." && pwd)
work=$(mktemp -d "${TMPDIR:-/tmp}/asl-termux-libs.XXXXXX")
trap 'rm -rf "$work"' EXIT

fetch() {
    local name=$1 url=$2 hash=$3 fallback=${4:-}
    local file="$work/$name"
    if ! curl --fail --location --retry 2 --output "$file" "$url" || [[ $(sha256sum "$file" 2>/dev/null | awk '{print $1}') != "$hash" ]]; then
        [[ -n $fallback ]] || { echo "could not fetch verified $name" >&2; exit 1; }
        echo "Primary URL unavailable or mismatched; using retained Termux mirror for $name." >&2
        curl --fail --location --retry 2 --output "$file" "$fallback"
    fi
    echo "$hash  $file" | sha256sum --check --status || { echo "checksum failed: $name" >&2; exit 1; }
}
unpack() { local deb=$1 dir=$2; mkdir -p "$dir"; (cd "$dir" && ar x "$deb" && tar -xJf data.tar.xz); }

build_abi() {
    local android_abi=$1 termux_arch=$2 proot_hash=$3 talloc_hash=$4 shmem_hash=$5 proot_fallback=${6:-}
    local base='https://packages.termux.dev/apt/termux-main/pool/main'
    local build="$work/$android_abi"
    local out="$build/out"
    mkdir -p "$out"

    fetch "$android_abi-proot.deb" "$base/p/proot/proot_${PROOT_VERSION}_${termux_arch}.deb" "$proot_hash" "$proot_fallback"
    fetch "$android_abi-libtalloc.deb" "$base/libt/libtalloc/libtalloc_${TALLOC_VERSION}_${termux_arch}.deb" "$talloc_hash"
    fetch "$android_abi-libandroid-shmem.deb" "$base/liba/libandroid-shmem/libandroid-shmem_${SHMEM_VERSION}_${termux_arch}.deb" "$shmem_hash"
    unpack "$work/$android_abi-proot.deb" "$build/proot"
    unpack "$work/$android_abi-libtalloc.deb" "$build/talloc"
    unpack "$work/$android_abi-libandroid-shmem.deb" "$build/shmem"

    cp "$build/proot/$TERMUX_USR/bin/proot" "$out/libproot.so"
    cp "$build/proot/$TERMUX_USR/libexec/proot/loader" "$out/libproot-loader.so"
    cp "$build/talloc/$TERMUX_USR/lib/libtalloc.so.2.5.0" "$out/libtalloc.so"
    cp "$build/shmem/$TERMUX_USR/lib/libandroid-shmem.so" "$out/libandroid-shmem.so"

    # These are the reproducible APK-loadability edits evidenced by dynamic tags.
    # PRoot's compiled fallback loader string is deliberately not rewritten: it is
    # not a dynamic tag and is overridden by PROOT_LOADER at runtime (see README).
    patchelf --remove-rpath "$out/libproot.so"
    patchelf --replace-needed libtalloc.so.2 libtalloc.so "$out/libproot.so"
    patchelf --remove-rpath "$out/libtalloc.so"
    patchelf --set-soname libtalloc.so "$out/libtalloc.so"
    patchelf --remove-rpath "$out/libandroid-shmem.so"

    if $write; then
        local destination="$repo/asl_core/src/main/jniLibs/$android_abi"
        mkdir -p "$destination"
        cp "$out"/*.so "$destination/"
        echo "Wrote transformed libraries to $destination"
    else
        for name in libproot.so libproot-loader.so libtalloc.so libandroid-shmem.so; do
            local generated shipped verdict
            generated=$(sha256sum "$out/$name" | awk '{print $1}')
            shipped=$(sha256sum "$repo/asl_core/src/main/jniLibs/$android_abi/$name" | awk '{print $1}')
            if [[ $generated == "$shipped" ]]; then verdict='byte-identical'; else verdict='NOT byte-identical'; fi
            printf '%s/%-24s generated=%s shipped=%s %s\n' "$android_abi" "$name" "$generated" "$shipped" "$verdict"
        done
    fi
}

if [[ $abi == arm64-v8a || $abi == all ]]; then
    build_abi arm64-v8a aarch64 \
        10a394b585c2fc2b2c8502544f4e5f1be581dc8bfff79e8ba62f16207423e030 \
        556591f43bb773ad8777e1a29522640866a55f95dab71914418b94a8c58ad5a7 \
        0da3a24d558b93c92bcf8d611e0826a99ff96e396b148e6cdf33b47c47c57ff6 \
        'https://mirrors.sau.edu.cn/termux/apt/termux-main/pool/main/p/proot/proot_5.1.107.102_aarch64.deb'
fi
if [[ $abi == x86_64 || $abi == all ]]; then
    build_abi x86_64 x86_64 \
        2497064226c15971be8131c7facead94a06c225347796326a383c832dca57758 \
        b8c6d95f20075dc1f9ec6573575b2444e8d526e48e0d8d6d5cf4e071e6e06530 \
        ffa9e4c87467b158b148d0ff92dda796aa038276c2075af3269cdcdb06f25797 \
        'https://mirrors.aliyun.com/termux/termux-main/pool/main/p/proot/proot_5.1.107.102_x86_64.deb'
fi
