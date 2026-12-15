# 参与开发

日常试用只需按 [README](README.md) 的 Docker 步骤启动。修改代码时，建议使用 JDK 21、Node.js 22 或 24、npm、Python 3.11+、OpenSSL 3 和 Docker Compose v2.24+。请使用独立目录和测试数据。

## 本地验证

```bash
# 仅在没有 .env 的全新目录中初始化
bash scripts/init-env.sh

(cd admin && npm ci --ignore-scripts && npm run build)
(cd server && sh mvnw test)
python3 -m unittest discover -s scripts -p 'test_*.py' -v
bash scripts/dc config -q
DIST_ENV=prod bash scripts/dc config -q
git diff --check
```

默认服务端测试使用 H2 内存库。要验证 PostgreSQL 17，请按[验收说明](docs/VERIFICATION.md)创建一次性空库。测试会写入数据并更换测试密钥，严禁连接运行中的业务库。

前端可在本机预览服务启动后执行 `cd admin` 和 `npm run dev`。代理默认指向 `http://127.0.0.1:8081`，其他本地端口可通过环境变量 `DIST_DEV_PROXY` 指定。

## 从本机构建镜像

在仓库根目录运行 `bash scripts/build.sh`。它会核对 Apple 公共根证书指纹，构建管理端，执行服务端测试并打包 JAR，最后通过 Dockerfile 的 local 阶段制作镜像。执行 `bash scripts/dc up -d --no-build --wait` 启动该镜像。无需导入开发者私钥。

macOS 从系统公开根证书集合中提取证书。容器构建依次尝试 [Apple PKI](https://www.apple.com/certificateauthority/) 和 [Apple 公开证书库的固定版本](https://github.com/apple-oss-distributions/security_certificates/tree/686038f6795fcc88f51b86f98f8286dadf678fc1/certificates/roots)，只接受预置 SHA-256 指纹匹配的三张公开根证书。

## 提交前

- 一次提交解决一个问题，标题用中文说明具体变化。拉取请求中列出复现步骤、行为变化和验证结果。
- 修改分发、去重、清理或访问控制逻辑时补充回归测试。已应用的数据库结构变更使用新的 Flyway 迁移。
- 使用虚构数据演示，排除本机配置、真实二维码、签名资料和安装包。涉及安全问题时先阅读 [安全说明](SECURITY.md)。
