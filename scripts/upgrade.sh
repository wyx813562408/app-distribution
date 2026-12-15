#!/bin/bash
# 仅用于已核对新旧数据库兼容性的原地升级。禁止对不兼容迁移自动降级。
set -euo pipefail
cd "$(dirname "$0")/.."
candidate=${1:?提供已导入并验证的分发镜像标签}
previous=$(bash scripts/dc ps -q --status running api)
[[ -n "$previous" ]] || { echo '没有正在运行的分发版本，请先核对服务状态。' >&2; exit 1; }
docker image inspect "${candidate}" >/dev/null
old=$(docker inspect -f '{{.Image}}' "$previous")
rollback="app-distribution-rollback:$(date -u +%Y%m%d%H%M%S)"
docker tag "$old" "${rollback}"
switch_image() {
  DIST_IMAGE="$1" bash scripts/dc up -d --no-deps --no-build --pull never --wait --wait-timeout 120 api
}
if switch_image "${candidate}"; then
  echo "健康检查通过。请将 .env 的 DIST_IMAGE 更新为 ${candidate}，回滚镜像为 ${rollback}。"
else
  echo '候选版本健康检查失败，正在恢复上一镜像。' >&2
  if switch_image "${rollback}"; then
    echo "已恢复 ${rollback}，请核对数据库和分发状态。" >&2
    exit 1
  fi
  echo '回滚失败，请保持下载关闭并核对数据库和镜像。' >&2
  exit 2
fi
