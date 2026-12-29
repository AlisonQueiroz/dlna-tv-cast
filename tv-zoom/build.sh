#!/bin/bash
# Runs the tests, builds the program for the TV and puts it in ./tv-zoom.
# Needs: rustup target add armv7-unknown-linux-gnueabi, and a soft-float ARM linker with a glibc no newer
# than the TV's (the published build needs glibc 2.12 or newer), for example:
#   CARGO_TARGET_ARMV7_UNKNOWN_LINUX_GNUEABI_LINKER=arm-linux-gnueabi-gcc ./build.sh
set -eo pipefail
cd "$(dirname "$0")"
cargo test
cargo build --release --target armv7-unknown-linux-gnueabi
cp target/armv7-unknown-linux-gnueabi/release/tv-zoom .
ls -l tv-zoom
