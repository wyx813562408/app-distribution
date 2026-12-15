#!/bin/bash
set -euo pipefail
cd "$(dirname "$0")/.."
umask 077
if [[ -e .env || -L .env ]]; then
  echo ".env 已存在，已保留原配置" >&2
  exit 1
fi
command -v openssl >/dev/null || { echo '请先安装 OpenSSL' >&2; exit 1; }
pg=$(openssl rand -hex 32)
db=$(openssl rand -hex 32)
admin=$(openssl rand -hex 18)
set -C
{
  printf 'PG_ADMIN_PASSWORD=%s\nDB_PASSWORD=%s\nADMIN_PASSWORD=%s\n' \
    "$pg" "$db" "$admin"
  grep -E '^(SITE_NAME|MAX_VERSIONS|DIST_IMAGE|DIST_PORT|PUBLIC_ORIGIN|DOWNLOADS_ENABLED|RESERVE_BYTES)=' .env.example
} > .env
echo '已生成 .env。请安全保存初始口令，首次登录后修改并移除 ADMIN_PASSWORD。'
