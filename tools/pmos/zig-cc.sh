#!/usr/bin/env bash
# Компилятор C и линкер для цели aarch64-unknown-linux-musl — zig.
#
# Готового кросс-gcc под musl в дистрибутивах нет (в Fedora и Debian есть
# только glibc-овский aarch64-linux-gnu-gcc), а zig несёт musl для всех
# архитектур внутри себя. Зовём его не напрямую, а через cargo-zigbuild:
# тот знает, какие доводы rustc передаёт линкеру glibc-стилем
# (`-lgcc_s`, `-lgcc_eh`) и чем их заменить в мире musl.
exec cargo-zigbuild zig cc -- -target aarch64-linux-musl "$@"
