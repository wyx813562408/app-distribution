# 自动上传与回执

## 构建脚本

在构建环境中设置 `DIST_URL` 为分发站点根地址，`DIST_API_KEY` 从受保护的秘密变量注入。在后台应用名称下复制应用 ID，赋给构建变量 `PRODUCT_ID`。每次构建生成唯一的小写 UUID 作为 `REQUEST_ID`，同一次操作超时后继续复用。脚本仅依赖 Python 标准库。

```bash
export DIST_URL=https://apps.example.com
REQUEST_ID="$(python3 -c 'import uuid; print(uuid.uuid4())')"
python3 scripts/upload.py --product "$PRODUCT_ID" --request-id "$REQUEST_ID" \
  --notes "验证新版本" ./app.apk

python3 scripts/upload.py --status "$REQUEST_ID"

# 单独的一次新包上传，明确请求立即发布
python3 scripts/upload.py --product "$PRODUCT_ID" --publish ./new-build.ipa
```

默认从标准输出 JSON 移除免登录链接。确有分享需求时，在受控终端追加 `--show-link`。操作提示和请求 ID 输出至标准错误。不要在命令行传密钥或开启会回显环境变量的调试日志。密钥原文仅在生成时展示。轮换后所有项目都需更新。

| 退出状态 | 含义 |
| --- | --- |
| 0 | 完成试装上传或查询，或原操作已经发布。核对 current 和 status 判断当前是否仍可用 |
| 1 或 2 | 权限、参数、文件、归属或签名校验失败 |
| 3 | 上传和后续查询均未确认，请用 --status 再查 |
| 4 | 明确要求发布，但原请求没有发布，例如重复文件、企业签名或上传过程中当前版已改变 |

## HTTP 接口

所有自动化请求使用 `Authorization: Bearer <密钥>`。管理端使用单独的 HttpOnly 会话 Cookie 和写请求头 `X-Distribution-Admin: 1`。不要混合两种身份。下载页不要求这些凭据。

### POST /api/uploads

使用 `multipart/form-data`，以流方式上传。只接受单个已签名文件，文件上限 512 MiB。

| 字段 | 规则 |
| --- | --- |
| product | 后台应用 UUID，必须已创建 |
| file | 文件名以 .ipa 或 .apk 结尾，平台和包标识由服务端检查 |
| requestId | 每次操作唯一的小写 UUID，幂等重试保持不变 |
| notes | 可选，更新说明最多 4000 字符 |
| publish | 可选，默认 false。显式 true 才请求切换当前版 |
| revision | 可选，管理端提供的当前版修订号，若已过期则只上传并提示核对 |

### GET /api/uploads/{requestId}

查询与上传返回同一结构。以下为虚构的已清理版本回执。

```json
{
  "requestId": "41645f3c-1287-4c97-87a0-15ef447f6b9e",
  "releaseId": "78552c2f-613c-4dbd-ab49-14edbcb6e68f",
  "platform": "android",
  "version": "1.4",
  "build": "14",
  "duplicated": false,
  "published": true,
  "skipped": false,
  "removedId": null,
  "current": false,
  "status": "removed",
  "link": null
}
```

- `published` 记录原操作是否切换过固定码，`current` 表示该包现在是否仍是当前版。`removedId` 指原操作淘汰的第一份旧版本 ID。降低保留上限后一次可能移除多份，完整状态以版本列表为准。
- `duplicated` 表示本次请求提交的文件已留存。重复包不重新发布或占用名额。若需切换已上传的包，请在后台「设为当前」。
- `skipped` 表示本次新包请求立即发布，但由于签名类型或修订号变化未执行。
- `status` 可能为 ready、paused、expired、withdrawn、enterprise 或 removed。只有 ready 返回当前有效的独立版本链接。重置后不会返回作废的旧地址。
- 请求超时先查回执。若仍在处理可能临时返回 404，稍后再查。重试使用相同 ID 和相同文件、应用、说明及发布选项。已完成操作直接返回回执，即使原包被清理也不会重建版本。相同 ID 改变意图返回 409。解析失败和未提交的请求没有成功回执。

### 错误处理

响应通常为 `{"message":"上传密钥无效或权限不足"}` 一类中文提示。400 检查字段及平台归属，401 检查凭据，409 检查标识冲突，413 超过大小限制，422 签名或归档不受支持，429 并发过高，503 校验环境不可用，507 存储不足。网关可能返回非 JSON 错误，按请求 ID 查询后再处理。

### 管理与匿名入口

| 路径 | 作用 |
| --- | --- |
| GET /site | 公开站点名称 name 和每平台版本上限 maxVersions |
| POST /api/login、/api/logout、/api/password | 登录、退出、更改口令 |
| GET、POST /api/products | 列出管理端应用或创建应用 |
| POST /api/products/{id} | 提交 name、paused 或 reset 修改对应设置 |
| POST /api/products/{id}/releases/{releaseId} | action 为 publish、withdraw 或 reset，携带 revision。下架时 replacement 可为空 |
| GET /api/key、POST /api/key/rotate、POST /api/key/disable | 密钥状态、更换或停用 |
| GET /api/qr/{token} | 管理端生成二维码 PNG |
| POST /api/cleanup | 重试待处理的文件回收任务 |
| GET /s/{token}、GET /share/{token} | 匿名安装页与受状态控制的版本信息 |

下载安装清单和安装包只使用安装页给出的临时地址。地址绑定入口、版本及两小时有效期，重启也会使临时地址失效。重新扫码可取得新地址，长期二维码保持不变。不要将临时地址缓存为长期安装链接。
