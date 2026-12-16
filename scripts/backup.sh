#!/bin/bash
# 单实例停写后成对保存数据库和文件，避免快照之间恰好发生版本淘汰。
set -euo pipefail
cd "$(dirname "$0")/.."
umask 077
target="${BACKUP_ROOT:-$PWD/backups}/$(date -u +%Y%m%dT%H%M%SZ)"
mkdir -p "$(dirname "$target")"
mkdir "$target"
test -n "$(bash scripts/dc ps -q --status running api)" || { echo '服务未运行，取消备份' >&2; exit 1; }
bash scripts/dc stop api
trap 'bash scripts/dc start api' EXIT
bash scripts/dc exec -T db pg_dump -Fc --no-acl --no-owner -U postgres distribution > "$target/database.dump"
bash scripts/dc run --rm -T --no-deps --entrypoint tar api -C /packages -cf - . > "$target/packages.tar"
(cd "$target" && shasum -a 256 database.dump packages.tar > SHA256SUMS)
echo "已保存到 $target"
