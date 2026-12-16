# 自动上传与回执

## 构建脚本

在构建环境中设置 `DIST_URL` 为分发站点根地址，`DIST_API_KEY` 从受保护的秘密变量注入。首次上传无需预建应用。仅需主动关联不同 App ID 时，在后台主应用名称下复制平台生成的应用编号。每次构建生成唯一的小写 UUID 作为 `REQUEST_ID`，同一次操作超时后继续复用。脚本仅依赖 Python 标准库。

```bash
export DIST_URL=https://apps.example.com
REQUEST_ID="$(python3 -c 'import uuid; print(uuid.uuid4())')"
python3 scripts/upload.py --request-id "$REQUEST_ID" \
  --notes "验证新版本" ./app.apk

python3 scripts/upload.py --status "$REQUEST_ID"

# 单独的一次新包上传，明确请求立即发布
python3 scripts/upload.py --publish ./new-build.ipa

# 可选，首次将不同包名的 Android 端关联到已有 iOS 应用
python3 scripts/upload.py --product "$PRODUCT_ID" ./android.apk
```

脚本默认输出包名、版本、签名和文件信息。`hasIcon` 表示是否取得图标，需要 Base64 PNG 时追加 `--show-icon`。默认从标准输出 JSON 移除免登录链接。确有分享需求时，在受控终端追加 `--show-link`。操作提示和请求 ID 输出至标准错误。不要在命令行传密钥或开启会回显环境变量的调试日志。密钥原文仅在生成时展示。轮换后所有项目都需更新。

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
| product | 可选的后台应用 UUID。仅在包内 App ID 没有匹配且指定的平台空缺时用于关联 |
| file | 文件名以 .ipa 或 .apk 结尾，平台和包标识由服务端检查 |
| requestId | 每次操作唯一的小写 UUID，幂等重试保持不变 |
| notes | 可选，更新说明最多 4000 字符 |
| publish | 可选，默认 false。显式 true 才请求切换当前版 |
| revision | 可选，仅对指定且实际匹配的应用生效。已过期时只上传并提示核对 |

服务端优先匹配同平台的已有绑定，再尝试另一端标识完全相同且本平台空缺的应用。没有匹配时接受有效的手动关联，否则自动建档。错误或失效的 `product` 会被忽略，发布与清理按实际归属执行。不会覆盖已绑定的标识。上传期间如果实际平台已切版，即使请求设置了 `publish=true`，也只保存为试装版。

### GET /api/uploads/{requestId}

上传与查询返回同一结构。网页确认上传后也可以从 `result` 读取这些字段。已上传且仍保留的安装包可直接用原请求 ID 查询，无需重传。以下为虚构的暂停分发版本。

```json
{
  "requestId": "41645f3c-1287-4c97-87a0-15ef447f6b9e",
  "releaseId": "78552c2f-613c-4dbd-ab49-14edbcb6e68f",
  "productId": "e235328f-c7a8-443b-849c-824102370675",
  "productName": "云笔记",
  "name": "云笔记测试版",
  "icon": null,
  "minimum": "26",
  "signing": "apk",
  "fingerprint": "0123456789abcdef0123456789abcdef0123456789abcdef0123456789abcdef",
  "expiresAt": null,
  "bytes": 12345678,
  "sha256": "abcdef0123456789abcdef0123456789abcdef0123456789abcdef0123456789",
  "uploadedAt": "2026-12-16T03:20:15Z",
  "identifier": "com.example.notes",
  "corrected": false,
  "platform": "android",
  "version": "1.4",
  "build": "14",
  "duplicated": false,
  "published": true,
  "skipped": false,
  "removedId": null,
  "removedIds": [],
  "current": false,
  "status": "paused",
  "link": null
}
```

- 上传和回执查询均返回 HTTP 200 及顶层 JSON 对象。`productId` 和 `productName` 表示当前所属应用，`identifier` 为包内标识，`corrected` 表示上传时忽略了不匹配的指定应用。应用合并后旧请求 ID 仍可查询。
- `name` 是该版本的显示名称，可能与当前所属应用的 `productName` 不同。`icon` 是不含前缀的 Base64 PNG 缩略图，未获取到时为 `null`。大图会缩小以控制回执大小。
- `minimum` 是最低 iOS 版本或 Android API 级别，未识别时为 `null`。`signing` 为 `adhoc`、`enterprise` 或 `apk`。`fingerprint` 是签名证书的 SHA-256，`expiresAt` 是 iOS 分发有效期，Android 返回 `null`。
- `bytes` 是文件字节数，`sha256` 是文件摘要，`uploadedAt` 是此版本首次上传的时间。重复上传仍返回原版本的资料。版本已清理时，以上新增的九个字段均为 `null`，仍可核对 App ID、平台、版本号和构建号。
- `published` 记录原操作是否切换过固定码，`current` 表示该包现在是否仍是当前版。`removedId` 指原操作淘汰的第一份旧版本 ID。降低保留上限后一次可能移除多份，完整清理列表见 `removedIds`，升级前的回执仅保留第一项。
- `duplicated` 表示本次请求提交的文件已留存。重复包不重新发布或占用名额。若需切换已上传的包，请在后台「设为当前」。
- `skipped` 表示本次新包请求立即发布，但由于签名类型或修订号变化未执行。
- `status` 可能为 ready、paused、expired、withdrawn、enterprise 或 removed。只有 ready 返回当前有效的独立版本链接。重置后不会返回作废的旧地址。
- 请求超时先查回执。若仍在处理可能临时返回 404，稍后再查。重试使用相同 ID 和相同文件、应用、说明及发布选项。已完成操作直接返回回执，即使原包被清理也不会重建版本。相同 ID 改变意图返回 409。解析失败和未提交的请求没有成功回执。

### 错误处理

响应通常为 `{"message":"上传密钥无效或权限不足"}` 一类中文提示。400 检查字段及平台归属，401 检查凭据，409 检查标识冲突，413 超过大小限制，422 签名或归档不受支持，429 并发过高，503 校验环境不可用，507 存储不足。网关可能返回非 JSON 错误，按请求 ID 查询后再处理。

### 网页预览流程

仅管理员会话可用。自动上传密钥继续使用单次请求的 `POST /api/uploads`。

1. `POST /api/previews` 使用 multipart 表单提供 `file` 和 `requestId`，可选 `product`、`publish`。响应包含包资料、暂存到期时间 `expires`、本次预览校验值 `check`、实际归属与预计结果 `plan`。只有校验通过的文件才暂存。
2. `POST /api/previews/{requestId}/options` 以 JSON 提交 `product` 和 `publish` 重新计算，后续使用最新的 `check`，无需重传文件。
3. `POST /api/previews/{requestId}/confirm` 提交 `check` 和 `notes`。成功时 `result` 为上传回执。若 `changed` 包含新预览，则本次尚未写入，需要展示差异并再次确认。网络中断时先查询原回执。
4. `POST /api/previews/{requestId}/cancel` 放弃暂存。过期或跨会话访问返回 410。暂存 30 分钟，服务重启后需重新选择文件。

### 管理与匿名入口

| 路径 | 作用 |
| --- | --- |
| GET /site | 公开站点名称 name 和每平台版本上限 maxVersions |
| POST /api/login、/api/logout、/api/password | 登录、退出、更改口令 |
| GET、POST /api/products | 列出管理端应用或创建应用 |
| POST /api/products/{id} | 提交 paused 或 reset 调整总开关或重置固定码。name 仅适用于未绑定的空应用 |
| POST /api/products/{id}/channels/{platform} | 以布尔值 paused 设置 ios 或 android 暂停状态 |
| POST /api/products/{id}/merge | source 为转入应用编号。保留主应用固定码，转入应用原固定码失效，平台冲突返回 409 |
| GET /api/icons/{releaseId} | 查询管理端版本缩略图，仅 hasIcon 为真时存在 |
| POST /api/products/{id}/releases/{releaseId} | action 为 publish、withdraw 或 reset，携带 revision。下架时 replacement 可为空 |
| GET /api/key、POST /api/key/rotate、POST /api/key/disable | 密钥状态、更换或停用 |
| GET /api/qr/{token} | 管理端生成二维码 PNG |
| POST /api/cleanup | 重试待处理的文件回收任务 |
| GET /s/{token}、GET /share/{token} | 匿名安装页与受状态控制的版本信息 |

下载安装清单和安装包只使用安装页给出的临时地址。地址绑定入口、版本及两小时有效期，重启也会使临时地址失效。重新扫码可取得新地址，长期二维码保持不变。不要将临时地址缓存为长期安装链接。
