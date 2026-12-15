# 验收记录

## 开源版回归

2026 年 12 月 15 日在本地隔离环境复测。服务端 12 项测试在 H2 和临时 PostgreSQL 17 上分别通过，包含公开站点信息的字段限制、下调保留上限与当前版保护。7 项 Python 测试通过，管理端类型检查与生产构建通过。开发及生产 Compose 配置解析通过。

## 首版验收

2026 年 12 月 14 日，macOS arm64 本地隔离测试。所有应用、密钥、包和数据库仅用于验收。没有在正式站点部署，也没有连接其他业务的数据库。

### 已验证

| 环节 | 实测结果 |
| --- | --- |
| 数据库 | 独立 PostgreSQL 17.12 空库执行 Flyway V1，再次启动识别当前版本。postgres:17-alpine 容器、普通应用账号和健康检查通过 |
| 服务端 | JDK 21，10 项测试在 H2 PostgreSQL 模式及 PostgreSQL 17.12 上分别通过。覆盖去重、同号不同包、当前版保护、手选替代或留空、并发上传、幂等重试、文件落盘失败、过期与跨应用拒绝等 |
| 解析与脚本 | Python 3.13，7 项测试通过。使用临时证书、合成描述文件与签名目录，验证描述文件分类、有效期、篡改拒绝、异常归档、超时只查回执及无效密钥 |
| 管理端 | TypeScript 检查、Vite 生产构建通过。本机实际构建使用 Node 20.20.2，部分间接依赖声明 Node 22 及以上，建议复现使用 Node 22 或 24 |
| 容器接口 | 全新数据卷启动并登录，创建应用，脚本默认试装、立即发布、同请求查询和重试、获取 PNG、全文件比对、Range 206、暂停拒绝续传、旧固定码失效、停用上传密钥后拒绝旧密钥，全部通过 |
| 浏览器 | 实测登录、空列表、版本列表、网页上传同一文件返回复用、退出后打开匿名安装页。在 390 × 844 视口切换至没有发布版的 iOS，深色及 21px 字号下无水平溢出，下载按钮隐藏 |
| Android | 从平台取回相同临时证书签名的 1.1（1）和 1.2（2），SHA-256 与库中记录一致。在新建 Android 12 API 32 arm64 模拟器上用 adb 安装 1.1、覆盖安装 1.2，两次冷启动均返回 ok，系统报告版本号与预期一致 |
| iOS 逻辑 | 合成签名结构和模拟元数据分别覆盖解析和业务流程。测试清单 XML 转义、临时文件地址绑定、重置版本码后拒绝旧清单引用的 IPA、固定码仍可用、企业包没有可下载入口 |
| HTTPS | 本地 Nginx 容器使用一天期自签测试证书，替换配置示例中的上游为隔离网络 API 服务。nginx -t 和指定测试证书校验的 HTTPS 健康请求通过 |
| 恢复 | 从包含 1 个应用和 2 个版本的实例停写备份，恢复到全新卷。校验和通过，恢复 2 条版本记录和 2 个文件，所有应用均暂停，重置 3 条入口，停用原密钥。原服务和演练服务均正常 |
| 升级 | 使用故意无法启动的临时镜像触发失败，服务恢复到上一镜像。另一演练项目容器启动时间未变，原项目保留 2 条版本记录。随后正常镜像升级通过健康检查 |

截图均为本地临时数据，二维码随临时环境关闭不再提供服务。

## 复测命令

```bash
(cd admin && npm ci --ignore-scripts && npm run build)
(cd server && sh mvnw test)
python3 -m unittest discover -s scripts -p 'test_*.py' -v
docker compose config -q
docker compose -f docker-compose.yml -f docker-compose.prod.yml config -q
git diff --check
```

执行 Compose 检查前先生成本地 .env。默认测试使用独立 H2 内存库。改在 PostgreSQL 17 验证时只向测试进程注入专用的 TEST_DB_URL、TEST_DB_USER、TEST_DB_PASSWORD，使用一次性空数据库。测试会创建虚构数据和轮换测试密钥，禁止连接业务实例。

若本机具备 Android SDK Build Tools 36、API 35 平台和 JDK 21，设置 PATH 使 aapt、d8、zipalign、apksigner 可用。将 ANDROID_JAR 指向 android-35/android.jar，执行 `bash scripts/sample-apk.sh /path/to/empty-test-dir`。测试目录中生成有效期三天的临时签名材料及两份已签名 APK。只用 test-1.apk 和 test-2.apk 上传，测试目录不得放入仓库。

## 上线前待验收

- 使用实际申领的 HTTPS 域名及证书，验证 iPhone Safari 和 Android 系统浏览器由同一个固定二维码进入，并在实体设备上完成安装、启动与同签名升级。模拟器的 adb 安装只验证安装包本身。
- 提供真实有效的 Ad Hoc 包和已登记 iPhone，核验描述文件、主程序签名、OTA 清单、系统安装过程、同号重签及未登记设备行为。另用企业包核对只解析且禁止下载。未动用个人签名证书或真实分发账号。
- 解析器首版要求支持的 Apple CMS 签名链、arm64 主程序及 SHA-256 主签名目录，检查主程序代码页、Info.plist 和资源封印摘要。没有对所有嵌套扩展和资源逐项重做系统签名验证，也未在线检查证书吊销。特殊历史签名或新的描述文件格式可能被拒绝。参考 [Apple TN3125](https://developer.apple.com/documentation/technotes/tn3125-inside-code-signing-provisioning-profiles)。
- 核实部署环境的可用资源、域名、端口、带宽、告警和异机备份。隔离测试验证了项目间互不重启。没有执行真实性能压测或外部安全审计。
