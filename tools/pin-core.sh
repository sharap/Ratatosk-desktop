#!/bin/sh
# Закрепляет клиент на выпуске ядра: заводит копию ratatosk-core на теге
# рядом с проектом (../ratatosk-core-<тег>) и переписывает
# ratatosk.core.tag и ratatosk.core.commit в gradle.properties.
#
#   tools/pin-core.sh v0.5.0
#
# Тег должен быть на GitHub: CI берёт ядро оттуда по этому же тегу.
# Рабочий клон ../ratatosk-core не трогается — из него только копируются
# объекты, чтобы не качать историю заново.
set -eu

here=$(cd "$(dirname "$0")/.." && pwd)
repo=https://github.com/sharap/ratatosk-core
tag=${1:?"Укажите тег выпуска ratatosk-core, например v0.5.0"}

# Аннотированный тег указывает на объект тега; коммит — его «^{}».
commit=$(git ls-remote "$repo" "refs/tags/$tag^{}" | cut -f1)
[ -n "$commit" ] || commit=$(git ls-remote "$repo" "refs/tags/$tag" | cut -f1)
[ -n "$commit" ] || { echo "Тега $tag нет на $repo" >&2; exit 1; }

dir="$here/../ratatosk-core-$tag"
if [ ! -d "$dir/.git" ]; then
    work="$here/../ratatosk-core"
    if git -C "$work" cat-file -e "$commit^{commit}" 2>/dev/null; then
        git clone -q --no-checkout "$work" "$dir"
        git -C "$dir" remote set-url origin "$repo"
    else
        git clone -q --no-checkout "$repo" "$dir"
    fi
fi
git -C "$dir" cat-file -e "$commit^{commit}" 2>/dev/null || git -C "$dir" fetch -q origin "refs/tags/$tag:refs/tags/$tag"
git -C "$dir" -c advice.detachedHead=false checkout -q "$commit"

props="$here/gradle.properties"
sed -i -e "s|^ratatosk.core.tag=.*|ratatosk.core.tag=$tag|" \
       -e "s|^ratatosk.core.commit=.*|ratatosk.core.commit=$commit|" "$props"
grep -qxF "ratatosk.core.commit=$commit" "$props" || { echo "В $props нет строк ratatosk.core.*" >&2; exit 1; }

echo "Ядро: $tag ($commit) в $(cd "$dir" && pwd)"
echo "Не забыть: привязки пересоберутся при следующей сборке — проверить, что клиент с ними компилируется и тесты проходят."
