#!/bin/bash
# 仅供本地预览。正式站点需要独立的 HTTPS 入口和安全 Cookie。
set -euo pipefail
cd "$(dirname "$0")/.."
if [[ "${DIST_ENV:-dev}" != dev || -n "${DIST_DRILL:-}" ]]; then
  echo "本脚本只用于开发预览，请参阅 docs/OPERATIONS.md" >&2
  exit 2
fi
docker compose version >/dev/null
docker info >/dev/null
if [[ ! -e .env ]]; then
  bash scripts/init-env.sh
fi
bash scripts/dc config -q
bash scripts/dc up -d --build --wait --wait-timeout 180
echo "分发台已就绪。管理员账号为 admin，初始密码请在本机 .env 中查看。"
echo "本机监听地址如下"
bash scripts/dc port api 8081
