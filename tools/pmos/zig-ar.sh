#!/usr/bin/env bash
# Архиватор для сборочных скриптов C (ring, sqlite) под aarch64-unknown-linux-musl.
exec cargo-zigbuild zig ar -- "$@"
