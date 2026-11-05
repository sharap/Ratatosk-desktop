#!/usr/bin/env bash
#
# Складывает sysroot с dbus под aarch64/musl — ради эфира (Bluetooth).
#
# `bluer` в ядре — это обвязка BlueZ поверх D-Bus, и `libdbus-sys` ищет
# заголовки и библиотеку через pkg-config. При кросс-сборке они нужны
# **целевой** системы, то есть Alpine под aarch64; взять их неоткуда, кроме
# как из её же пакетов: dbus-dev (заголовки, .pc, символьная ссылка .so)
# и dbus-libs (сама libdbus-1.so.3). Пакет Alpine — это tar.gz, и tar
# раскрывает его как есть; подпись и .PKGINFO в начале архива выбрасываются.
#
# Версия не зашита: читается из APKINDEX того же выпуска Alpine, иначе
# скрипт ломался бы при каждом обновлении dbus в репозитории.
#
# Использование: tools/pmos/dbus-sysroot.sh КАТАЛОГ [ВЫПУСК_ALPINE]
#   КАТАЛОГ        — куда класть (usr/include, usr/lib, usr/lib/pkgconfig)
#   ВЫПУСК_ALPINE  — v3.22 по умолчанию: это postmarketOS v25.06

set -euo pipefail

OUT="${1:?каталог sysroot}"
RELEASE="${2:-v3.22}"
MIRROR="https://dl-cdn.alpinelinux.org/alpine/$RELEASE/main/aarch64"

mkdir -p "$OUT"
TMP="$(mktemp -d)"
trap 'rm -rf "$TMP"' EXIT

curl -fsSL "$MIRROR/APKINDEX.tar.gz" | tar -xzf - -C "$TMP" APKINDEX

# В индексе записи разделены пустой строкой: P: имя, V: версия.
version() {
    awk -v name="$1" 'BEGIN { RS = "" } $0 ~ "(^|\n)P:" name "\n" { for (i = 1; i <= NF; i++) if ($i ~ /^V:/) { print substr($i, 3); exit } }' "$TMP/APKINDEX"
}

for pkg in dbus-dev dbus-libs; do
    ver="$(version "$pkg")"
    [[ -n "$ver" ]] || { echo "в $MIRROR нет пакета $pkg" >&2; exit 1; }
    echo "==> $pkg-$ver"
    curl -fsSL "$MIRROR/$pkg-$ver.apk" -o "$TMP/$pkg.apk"
    tar --warning=no-unknown-keyword -xzf "$TMP/$pkg.apk" -C "$OUT" --exclude='.*' 2>/dev/null || true
done

test -f "$OUT/usr/lib/pkgconfig/dbus-1.pc" || { echo "в sysroot нет dbus-1.pc" >&2; exit 1; }
test -e "$OUT/usr/lib/libdbus-1.so" || { echo "в sysroot нет libdbus-1.so" >&2; exit 1; }
echo "sysroot: $OUT"
