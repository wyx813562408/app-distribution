# 独立部署与运维

## 部署边界

项目名默认为 `app-distribution-dev`，设置 `DIST_ENV=prod` 后 `bash scripts/dc` 加载两个 Compose 文件并固定为 `app-distribution`。演练时另设 `DIST_DRILL`，生成独立的演练项目名。所有脚本只操作选定的分发项目。

- 宿主机 Nginx 使用独立域名。示例端口 8081 仅监听 IPv4 回环。上线前检查端口、CPU、内存、带宽、磁盘和可用 inode。不要占用其他服务的端口，也不需要改动已有站点。
- PostgreSQL 17 使用项目专属 pgdata 数据卷和 private 内部网络，不向宿主机映射端口。init 一次性任务建立普通登录角色 distribution，只让 API 持有该账号。数据库超级用户口令只提供给 db 和 init。应用无须访问其他项目的数据库。
- 私有包卷挂到 API 容器的 /packages，不能将它挂到 Nginx 静态目录。容器以 UID 12010 运行。镜像、网络、包卷、备份目录、配置和口令都单独管理。
- 以单实例运行。默认数据库最多使用 512 MiB 内存，API 最多使用 2 GiB 内存，两个并发上传槽。上传前考虑 multipart 临时文件、暂存文件、容器层和备份占用。默认保留 512 MiB 的包目录余量，不保证足以应对所有并发写入。建议先在独立分区部署并设置磁盘告警。

## 预发布和正式站点

1. 在构建机从本项目源码执行 `bash scripts/init-env.sh` 和 `bash scripts/dc build api`。生产服务器自行生成独立的 .env。构建机和目标主机的 CPU 架构必须一致，跨架构需为目标架构另建镜像并复测。
2. 通过受控的内部制品渠道交付已验证镜像和部署文件，使用独立版本标签填写 DIST_IMAGE。不要上传 .env、临时包、签名证书私钥或开发数据库。备份配置单独加密保管。启用生产配置前将 PUBLIC_ORIGIN 设为实际 HTTPS 根域名，无尾斜线。DIST_PORT 与站点上游端口保持一致。
3. 先设置 DOWNLOADS_ENABLED=false。将 deploy/distribution.nginx.conf 中的域名、证书路径、端口替换为已授权站点的值。Nginx 位于宿主机时使用回环上游，容器化网关须在独立网络内解析 API。下载路径不记录访问日志。其他网关、WAF、监控和 CDN 也应禁用链接、鉴权头及请求体记录，禁止缓存分享页面、清单和包文件。
4. 在已获上线授权的环境运行以下命令。配置验证使用 -q，避免把解析后的密码打印到终端日志。

```bash
export DIST_ENV=prod
bash scripts/dc config -q
bash scripts/dc up -d --no-build --wait
bash scripts/dc ps
curl -fsS http://127.0.0.1:8081/health
nginx -t
```

5. 按站点运维流程加载此虚拟主机。核对证书链、回环防火墙和两个站点的健康状态，登录修改管理员密码。移除 ADMIN_PASSWORD 并重新创建 api 容器。确认测试包与授权范围后再为受控验收环境开启下载，完成真机安装和撤销验证。正式开通及接入业务构建流程需要单独授权。
6. DB_PASSWORD 仅在数据库角色**首次创建**时使用。已有数据库单改环境文件不会重设角色口令。轮换时在维护窗口同步更新 PostgreSQL 与本服务的安全配置。

## 备份与恢复

`bash scripts/backup.sh` 在 API 运行时执行。目标 BACKUP_ROOT 默认为本项目 backups 目录，运行机器需要 shasum 和足够磁盘空间。脚本短暂停止该项目 API，保留数据库运行，导出 database.dump 与 packages.tar 并写入 SHA256SUMS，退出时重新启动分发服务。执行后核对服务健康。备份包含匿名分享凭据、内部源码制品和管理员密码散列，应限制访问权限，加密后在异机另存。

```bash
DIST_ENV=prod BACKUP_ROOT=/secure-backups/app-distribution bash scripts/backup.sh
```

只从可信备份恢复。首次恢复使用全新演练项目名和空闲回环端口，脚本检测到同名卷时终止，不覆盖运行中的项目。

```bash
DIST_DRILL=recovery01 DIST_PORT=18081 bash scripts/restore-drill.sh /path/to/backup
```

恢复脚本会强制关闭下载、暂停所有应用、停用原上传密钥、重新生成所有分享令牌。**旧固定码和版本码不会沿用。** 恢复后使用备份时的管理员口令，在隔离环境核对口令是否需要更新，逐项比较包数量、SHA-256、当前版、过期状态和备份之后发生的下架与撤销。无法核清的版本保持关闭。若要切换到恢复数据，先完成安全复核、重设管理员密码、重新生成上传密钥并通知获准人员使用新码。不要在旧库上直接执行覆盖恢复。

## 升级与回滚

先备份，确认上一镜像可读取迁移后的数据库，在演练实例复测。仅对兼容迁移使用 `DIST_ENV=prod bash scripts/upgrade.sh app-distribution:<新版本号>`。脚本保留旧镜像标签，单独更新 api，健康检查失败时尝试恢复原镜像。退出 0 表示成功，1 表示升级未完成，2 表示回滚也失败。成功后同步更新 .env 中的 DIST_IMAGE，再核对当前版、旧版链接和独立站点健康状态。

若迁移不兼容，提前安排停写和数据库恢复方案。镜像回退不能撤销数据库迁移。禁止清理整机容器、网络或数据卷。
