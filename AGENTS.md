# 分发平台协作约定

- 修改前阅读 README 和相关测试。独立项目，禁止导入其他业务仓库的数据、凭据、部署配置及私有安装包。
- 服务端使用 Java 21、Spring Boot、JDBC 和 Flyway。版本切换、去重和清理的业务规则集中在服务层。活动数据库通过新增迁移升级。
- 非显然的并发、时间边界、签名和授权逻辑用简短中文说明原因。界面和提交标题使用中文。
- 不记录原始密钥、Cookie、完整分享链接、设备列表或真实安装包内容。下载请求逐次核对入口和版本，企业签名 IPA 禁止开放下载。
- 后端运行 server/ 下的 sh mvnw test，解析器运行 python3 scripts/test_inspector.py，管理端运行 npm run build，部署配置运行 docker compose config -q。检查 git diff --check。
- 使用临时测试资源。未经明确授权不部署、不推送、不清空数据卷或迁移线上数据。
