# 分发台 · App Distribution

面向内部测试的自托管 iOS 和 Android 应用分发平台。上传签名包后，可以把固定二维码留给测试团队，再用独立版本码邀请小范围试装。切换版本后，下一次扫描固定码就会打开新版本。

[快速启动](#快速启动) · [自动上传](docs/API.md) · [部署与恢复](docs/OPERATIONS.md) · [开发与测试](CONTRIBUTING.md) · [安全说明](SECURITY.md) · [MIT 许可证](LICENSE)

![分发台管理端，显示应用、版本与二维码](docs/screenshots/admin.png)

[登录页示例](docs/screenshots/login.png) · [手机安装页示例](docs/screenshots/mobile.png) · [验收记录](docs/VERIFICATION.md)

> **持有效链接的人都能访问免登录安装页。** 仅把二维码发给获授权的测试人员。需要限制访问范围时，请在网络入口配置访问控制。iOS 设备还须符合签名和描述文件的要求。企业签名 IPA 仅供解析和归档。

## 快速启动

准备好运行中的 Docker、Docker Compose v2.24+、Bash 和 OpenSSL。首次构建需要访问容器镜像仓库、Ubuntu 软件源、npm、Maven Central 和 Apple 公开证书站点或其 GitHub 备用源。源码构建在容器内完成。

```bash
git clone https://github.com/wyx813562408/app-distribution.git
cd app-distribution
bash scripts/start.sh
```

也可以从 GitHub 下载 ZIP，解压后在含有 `docker-compose.yml` 的目录运行最后一条命令。

1. 打开 [本机管理端](http://127.0.0.1:8081/)。初始账号为 `admin`，随机密码保存在项目目录下仅本人可读写的 `.env` 文件中，字段名为 `ADMIN_PASSWORD`。再次启动会保留已有配置和数据。
2. 首次登录后点击左下角账号修改密码，从 `.env` 删除 `ADMIN_PASSWORD`，执行 `bash scripts/dc up -d --no-build --wait`。已有管理员的密码不会随环境变量重置。
3. 新建应用，上传一个已签名的 APK 或 Ad Hoc IPA。默认生成试装版。核对后选择「设为当前」使固定二维码生效。CI 可直接使用 [Python 上传脚本](docs/API.md)。

查看状态用 `bash scripts/dc ps`，停止本地实例用 `bash scripts/dc stop`，数据保存在独立卷中。需要自行构建前后端时参阅[贡献指南](CONTRIBUTING.md)。

## 自定义部署

要在首次启动前调整配置，可先执行 `bash scripts/init-env.sh` 再编辑 `.env`。完整字段见 [配置模板](.env.example)。本机预览修改配置后再次执行 `bash scripts/start.sh` 即可。

| 变量 | 默认值 | 用途 |
| --- | --- | --- |
| `SITE_NAME` | 分发台 | 登录页、管理端和安装页显示的名称，最多 48 个字符 |
| `MAX_VERSIONS` | 5 | 每个应用在每个平台分别保留的版本数，至少为 2 |
| `DIST_PORT` | 8081 | 本机回环端口，更换端口时同步更改预览地址 |
| `PUBLIC_ORIGIN` | `http://127.0.0.1:8081` | 二维码和分享链接使用的站点根地址，不带尾斜线 |
| `DOWNLOADS_ENABLED` | true | 设置为 false 可关闭全站下载 |
| `RESERVE_BYTES` | 536870912 | 安装包目录的预留磁盘空间，单位为字节 |

**手机扫码前请先按[部署手册](docs/OPERATIONS.md)设置设备可访问的 HTTPS 入口。** 默认地址仅供本机预览，手机访问回环地址会指向手机自身。

## 管理员操作

1. 新建应用，复制名称下方的应用 ID。第一次上传会把识别出的包标识绑定到所选应用的对应平台。两个系统可使用不同包标识，同平台的一个包标识只能绑定一款应用。
2. 上传已签名的单体 APK 或 IPA，可拖入文件并填写更新说明。默认试装，独立版本链接一生成便可使用。明确勾选「立即发布」后，才会尝试切换固定码。
3. 在 Android 和 iOS 标签间切换。「版本码」只指向该文件。顶部固定码按平台选择当前版。复制和下载二维码时只发给获授权的测试人员。
4. 选择历史包「设为当前」即可回退。该操作改变后续扫码结果，设备上的软件不会自动降级。下架当前版时手动指定替代版本，留空则该平台暂停提供当前版。下架不可撤销。
5. 暂停应用同时关闭双端固定码和所有历史入口，在后台上传或切版不会解除暂停。恢复只开放仍有效的入口。固定码在顶部重置，独立版本码在版本详情里重置。重置对后续清单、文件、续传请求生效，已下载的副本无法收回。
6. 上传密钥可在左侧生成、轮换和停用，明文只展示一次。所有项目共用一个密钥。它仅能调用上传和回执接口。

## 版本规则

- 默认每款应用的 iOS、Android 分别保留 5 份。当前版、试装、仅解析和仍留存文件的下架版都计数。
- 按文件 SHA-256 去重，文件改名不影响判重。相同版本号、构建号的不同包可以共存，通过上传时间及指纹区分。
- 按默认配置，第 6 个包通过校验并保存后，从原来 5 份中排除上传前的当前版，移除首次成功上传最早的一份。新包选择立即发布也保留原当前版。清理使旧链接失效，事务完成后回收磁盘文件。清理失败会在后台提示，可手动重试。
- 降低 `MAX_VERSIONS` 后，每个应用的对应平台在下一次成功上传不同文件时才会清理超额版本。一次可能淘汰多份，请提前备份。
- 企业签名 IPA 仅解析和保存，无下载入口、清单或版本码。iOS OTA 只支持有效的 Ad Hoc 包，需在 Safari 打开，设备须已登记。参见 [Apple 的 Ad Hoc 配置说明](https://developer.apple.com/cn/help/account/provisioning-profiles/create-an-ad-hoc-provisioning-profile/)和[企业分发要求](https://support.apple.com/zh-cn/guide/deployment/depce7cefc4d/web)。
- Android 使用 [apksigner](https://developer.android.com/tools/apksigner) 验证签名、aapt 读取元数据。覆盖安装仍取决于设备、签名兼容性和构建号。平台不代签，不接收签名密钥。

## 工程结构与依赖

| 目录 | 职责 |
| --- | --- |
| server | Java 21、Spring Boot 4.1.1、Spring JDBC、Flyway、PostgreSQL 17，ZXing Core 3.5.4 本地生成二维码 |
| admin | Vue 3.5.47、TypeScript 5.9.3、Element Plus 2.14.9、Vite 7.3.8。依赖由 package-lock.json 固定，静态资源打入服务端 JAR |
| mobile | 轻量 HTML、CSS 和原生 JS。无外部统计、第三方字体或外部二维码服务 |
| scripts | 安装包解析、通用上传、测试样包、本地初始化、镜像构建、升级与备份恢复 |
| deploy | Java 21 容器镜像和独立 Nginx 虚拟主机示例 |
| docs | 验收记录、运维边界、接口约定与演示截图 |

维护依赖使用各项目上游发行源。Java 依赖除 ZXing 外由 Spring Boot BOM 统一管理。镜像中的 Python、OpenSSL、aapt 和 apksigner 由 Ubuntu 24.04 软件仓库提供，重建时可能有安全更新。升级后先用实际签名包回归。安装包仅在服务器本地解析，构建过程访问外部软件仓库，运行时不将软件包交给第三方解析服务。

## 数据和扩展边界

`products` 存应用状态，`applications` 以应用和平台为主键，保存包标识、当前版和修订号。`releases` 通过 UUID 关联 `package_files` 和私有文件。固定码及版本码在 `share_links` 中分开绑定。`upload_requests` 保留历史操作结果用于重试，文件淘汰后仍能识别旧请求。`cleanup_tasks` 记录待回收文件。`admin_users`、`api_keys` 分别保存管理员密码散列与上传密钥摘要。

服务按单实例运行，改名落盘与事务提交之间若发生崩溃，超过 24 小时的无引用文件由定期核对任务回收。OSS 后续可通过 `PackageStore` 接口扩展，现阶段只实现本地磁盘。数据库保留 `harmony` 平台类型，开放鸿蒙前需补解析器、签名规则、数据库迁移、服务器白名单和安装页。

## 许可证

本项目使用 [MIT 许可证](LICENSE)。再分发时请保留版权和许可声明。第三方依赖及 Maven Wrapper 沿用各自的许可。
