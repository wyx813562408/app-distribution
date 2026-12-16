#!/bin/bash
# 只允许向全新、独立命名的演练卷恢复。恢复时重置分享码，避免早期备份复活已撤销的入口。
set -euo pipefail
cd "$(dirname "$0")/.."
: "${DIST_DRILL:?请指定新的演练名称}"
: "${DIST_PORT:?请指定空闲的演练端口}"
[[ "$DIST_DRILL" =~ ^[a-z0-9-]+$ ]] || exit 2
backup=${1:?提供可信的备份目录}
(cd "$backup" && shasum -a 256 -c SHA256SUMS)
project="app-distribution-drill-$DIST_DRILL"
volumes="$(docker volume ls -q --filter name="${project}_")"
[[ -z "$volumes" ]] || { echo "演练卷已存在，拒绝覆盖" >&2; exit 1; }
export DOWNLOADS_ENABLED=false
bash scripts/dc up -d --wait db
bash scripts/dc run --rm -T --no-deps init
bash scripts/dc exec -T db pg_restore --exit-on-error --single-transaction -U postgres -d distribution \
  --role=distribution --no-owner --no-acl < "$backup/database.dump"
bash scripts/dc run --rm -T --no-deps --entrypoint tar api -C /packages --no-same-owner -xf - < "$backup/packages.tar"
bash scripts/dc exec -T db psql -X -v ON_ERROR_STOP=1 -U postgres -d distribution <<'SQL'
BEGIN;
UPDATE products SET paused=true;
UPDATE api_keys SET digest=NULL, changed_at=current_timestamp;
UPDATE share_links SET token=translate(rtrim(encode(uuid_send(gen_random_uuid()) || uuid_send(gen_random_uuid()), 'base64'), '='), '+/', '-_');
UPDATE admin_users SET session_version=session_version+1;
COMMIT;
SQL
bash scripts/dc up -d --no-build --no-deps --wait api
echo '恢复演练完成。全站禁止下载，已暂停应用、停用旧密钥并重置全部入口，请核对备份后的变更。'
