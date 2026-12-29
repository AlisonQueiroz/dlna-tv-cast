#!/bin/bash
# Runs the tests, builds the program for the TV (./tv-zoom) and packs it (./tv-zoom-tv.tar.gz). Linux x86_64.
# Needs rustup, a C compiler and curl. Downloads the openlgtv webOS SDK (about 350 MB) the first time;
# SDK=<folder> says where it is or should go.
set -eo pipefail
cd "$(dirname "$0")"
SDK=${SDK:-$PWD/target/sdk}; T=armv7-unknown-linux-gnueabi; N=arm-webos-linux-gnueabi_sdk-buildroot
if [ ! -x "$SDK/$N/bin/arm-webos-linux-gnueabi-gcc" ]; then
  mkdir -p "$SDK"
  curl -fsSL --retry 3 -o "$SDK/sdk.tgz" "https://github.com/openlgtv/buildroot-nc4/releases/download/webos-a38c582/$N-x86_64.tar.gz"
  echo "04ad3311b48b4557a7002aef56ae2e167478e8e129f37daac04649bddf813616  $SDK/sdk.tgz" | sha256sum -c -
  tar -xzf "$SDK/sdk.tgz" -C "$SDK"; rm "$SDK/sdk.tgz"; "$SDK/$N/relocate-sdk.sh"
fi
B="$SDK/$N/bin/arm-webos-linux-gnueabi"
cargo test --locked
# The SDK links against glibc 2.12; Rust needs getauxval (2.16 and later).
mkdir -p target; "$B-gcc" -O2 -fPIC -c tvauxv.c -o target/tvauxv.o
export CARGO_TARGET_ARMV7_UNKNOWN_LINUX_GNUEABI_LINKER="$B-gcc"
export CARGO_TARGET_ARMV7_UNKNOWN_LINUX_GNUEABI_RUSTFLAGS="-C target-cpu=cortex-a55 -C target-feature=-soft-float,+neon -C link-arg=$PWD/target/tvauxv.o"
cargo build --locked --release --target $T
cp target/$T/release/tv-zoom .
G=$("$B-readelf" -V tv-zoom | grep -o 'GLIBC_[0-9.]*' | sort -V | tail -1)
echo "newest C library function set needed: $G"
[ "$(printf '%s\nGLIBC_2.24\n' "$G" | sort -V | tail -1)" = GLIBC_2.24 ] || { echo "too new for webOS 4"; exit 1; }
tar --owner=0 --group=0 --numeric-owner --mode=755 --sort=name -czf tv-zoom-tv.tar.gz tv-zoom -C tv install.sh uninstall.sh S97foto-zoom
ls -l tv-zoom tv-zoom-tv.tar.gz
