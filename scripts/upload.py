#!/usr/bin/env python3
"""上传已签名 APK/IPA。凭据只从环境读取。不会跟随重定向或自动重发发布请求。"""
import argparse
import http.client
import json
import os
from pathlib import Path
import sys
from urllib.parse import urlsplit
import uuid

parser = argparse.ArgumentParser(description=__doc__)
parser.add_argument("package", type=Path, nargs="?")
parser.add_argument("--product", type=uuid.UUID, help="可选的后台应用编号，默认按包内 App ID 归类")
parser.add_argument("--notes", default="")
parser.add_argument("--publish", action="store_true", help="显式请求发布，默认试装")
parser.add_argument("--request-id", type=uuid.UUID, default=uuid.uuid4())
parser.add_argument("--status", type=uuid.UUID, help="仅查询指定回执")
parser.add_argument("--show-icon", action="store_true", help="输出 Base64 PNG 图标，默认仅输出 hasIcon")
parser.add_argument("--show-link", action="store_true", help="输出免登录链接，避免在共享日志中使用")


class Failure(Exception):
    pass


def connect():
    url = urlsplit(os.environ.get("DIST_URL", ""))
    key = os.environ.get("DIST_API_KEY", "")
    if not key or not url.hostname or url.path not in ("", "/") or url.username or url.query or url.fragment:
        raise Failure("请设置 DIST_URL 为站点根地址，并配置 DIST_API_KEY")
    if url.scheme == "https":
        return http.client.HTTPSConnection(url.hostname, url.port, timeout=180)
    if url.scheme == "http" and url.hostname in ("localhost", "127.0.0.1"):
        return http.client.HTTPConnection(url.hostname, url.port, timeout=180)
    raise Failure("只允许向 HTTPS 或本机测试地址上传")


def response(conn):
    reply = conn.getresponse()
    if reply.status == 401:
        raise Failure("密钥无效或已轮换")
    if reply.status == 404:
        raise Failure("应用不存在或暂无回执，请稍后再次查询")
    if reply.status >= 500:
        raise OSError("服务异常")
    if reply.status != 200:
        raise Failure({400:"请求参数或包标识有误", 409:"请求标识或应用绑定冲突",
            413:"文件过大", 422:"安装包校验失败", 429:"上传繁忙，请稍后查询"}.get(reply.status,
            f"请求被拒绝，HTTP {reply.status}"))
    return json.loads(reply.read(65536))


def status(request):
    conn = connect()
    try:
        conn.request("GET", "/api/uploads/"+str(request),
                     headers={"Authorization": "Bearer "+os.environ["DIST_API_KEY"]})
        return response(conn)
    finally:
        conn.close()


def upload(args):
    if not args.package or not args.package.is_file():
        raise Failure("请提供安装包文件")
    ext = args.package.suffix.lower()
    if ext not in (".apk", ".ipa") or not 0 < args.package.stat().st_size <= 512*1024*1024:
        raise Failure("需要 512 MB 以内的 APK 或 IPA")
    boundary = uuid.uuid4().hex
    prefix = b""
    for name, value in {"product":args.product, "requestId":args.request_id, "notes":args.notes,
                        "publish":str(args.publish).lower()}.items():
        if name == "product" and value is None:
            continue
        prefix += (f'--{boundary}\r\nContent-Disposition: form-data; name="{name}"\r\n\r\n{value}\r\n').encode()
    prefix += (f'--{boundary}\r\nContent-Disposition: form-data; name="file"; filename="app{ext}"\r\n'
               'Content-Type: application/octet-stream\r\n\r\n').encode()
    suffix = f"\r\n--{boundary}--\r\n".encode()
    conn = connect()
    try:
        with args.package.open("rb") as file:
            conn.putrequest("POST", "/api/uploads")
            conn.putheader("Authorization", "Bearer "+os.environ["DIST_API_KEY"])
            conn.putheader("Content-Type", "multipart/form-data; boundary="+boundary)
            conn.putheader("Content-Length", str(len(prefix)+os.fstat(file.fileno()).st_size+len(suffix)))
            conn.endheaders(prefix)
            while chunk := file.read(256*1024):
                conn.send(chunk)
            conn.send(suffix)
            return response(conn)
    finally:
        conn.close()


def main(args):
    ident = args.status or args.request_id
    print("请求标识", ident, file=sys.stderr, flush=True)
    try:
        result = status(ident) if args.status else upload(args)
    except (OSError, http.client.HTTPException, ValueError):
        # 只读查询，不在网络异常后再次触发发布或版本淘汰。
        try:
            result = status(ident)
        except (OSError, http.client.HTTPException, ValueError, Failure):
            print("结果待确认，请稍后使用 --status 查询", ident, file=sys.stderr)
            return 3
    if not args.show_link:
        result.pop("link", None)
    if "icon" in result:
        # 图标可能有数万字符，默认让构建日志只显示是否识别成功。
        result["hasIcon"] = bool(result["icon"])
        if not args.show_icon:
            result.pop("icon")
    print(json.dumps(result, ensure_ascii=False))
    if result.get("corrected"):
        print("已按包内 App ID 纠正归属，请核对回执中的 productId", file=sys.stderr)
    if result["duplicated"]:
        print("重复文件，保留原状态", file=sys.stderr)
    elif result["published"]:
        print("原请求已发布" if result["current"] else "原请求曾发布，目前已切版或下架", file=sys.stderr)
    else:
        print("上传成功，未发布", file=sys.stderr)
    return 4 if args.publish and not result["published"] else 0


if __name__ == "__main__":
    try:
        sys.exit(main(parser.parse_args()))
    except Failure as e:
        sys.exit(str(e))
