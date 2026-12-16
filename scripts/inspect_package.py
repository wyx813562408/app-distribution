"""仅在受限子进程读取包，不展开不可信路径，不输出设备列表、证书原文或命令诊断。"""
import datetime as dt
import hashlib
import json
from xml.parsers.expat import ExpatError
from pathlib import Path
import plistlib
import re
import resource
import ssl
import stat
import struct
import subprocess
import sys
import tempfile
import zipfile

MB = 1024 * 1024
UTC = dt.timezone.utc


def check(condition):
    if not condition:
        raise ValueError("invalid package")


def run(*args, data=None):
    # 子进程的输出落在受大小限制的匿名临时文件，阻止超长工具输出耗尽内存。
    with tempfile.TemporaryFile() as output:
        subprocess.run(args, input=data, stdout=output, stderr=subprocess.DEVNULL, check=True, timeout=30)
        check(output.tell() <= 8 * MB)
        output.seek(0)
        return output.read()


def archive_check(z):
    names = set()
    amount = 0
    check(0 < len(z.infolist()) <= 30000)
    for item in z.infolist():
        name = item.filename
        check(name not in names and name == item.orig_filename and len(name) < 1024)
        check(not name.startswith("/") and ".." not in name.split("/") and "\\" not in name)
        check(not stat.S_ISLNK(item.external_attr >> 16) and not item.flag_bits & 1)
        check(item.compress_type in (zipfile.ZIP_DEFLATED, zipfile.ZIP_STORED))
        amount += item.file_size
        check(amount <= 2048 * MB and item.file_size <= 512 * MB)
        check(item.file_size < max(2 * MB, item.compress_size * 300))
        names.add(name)
    check(z.testzip() is None)


def display(value, limit=255):
    if isinstance(value, str):
        value = value.strip()
        if 0 < len(value) <= limit and value.isprintable() and not value.startswith(("$(", "@")):
            return value
    return None


def icon_entry(z, candidates):
    # 只返回已检查过的包内路径。图像另行读取和缩放，不让原始图片占满解析管道。
    for name in dict.fromkeys(candidates):
        if not display(name, 400) or not name.lower().endswith((".png", ".jpg", ".jpeg")):
            continue
        if name in z.NameToInfo and 0 < z.getinfo(name).file_size <= 4 * MB:
            return name
    return None


def android_display(z, path, output):
    labels = dict(re.findall(r"^application-label(?:-([^:]+))?:'(.*)'$", output, re.M))
    title = next((labels[k] for k in ("zh-CN", "zh-Hans", "zh", "", "en") if labels.get(k)), None)
    app = re.search(r"^application: label='(.*?)' icon='([^']*)'", output, re.M)
    if not title and app:
        title = app[1]
    if not title:
        # aapt 的 badging 有时会丢失直接写在 application 上的文字标签。
        try:
            tree = run("aapt", "dump", "xmltree", path, "AndroidManifest.xml").decode("utf-8", "replace")
            attrs = re.search(r"^\s*E: application [^\n]*\n((?:[ \t]+A: .*\n)+)", tree, re.M)
            label = attrs and re.search(r'android:label(?:\([^)]+\))?="([^"]+)"', attrs[1])
            title = label[1] if label else None
        except (OSError, ValueError, subprocess.SubprocessError):
            pass
    density = re.findall(r"^application-icon-(\d{1,6}):'([^']+)'", output, re.M)
    icons = [name for _, name in sorted(density, key=lambda x: int(x[0]), reverse=True)]
    if app:
        icons.append(app[2])
    # 自适应图标的 XML 不直接呈现。仅查找同名的传统位图资源。
    stems = {Path(name).stem for name in icons if name.endswith(".xml")}
    icons.extend(n for n in z.namelist() if n.startswith("res/") and Path(n).stem in stems)
    sdk = re.search(r"^sdkVersion:'(\d{1,5})'", output, re.M)
    return dict(name=display(title), minimum=sdk[1] if sdk else None, iconEntry=icon_entry(z, icons))


def ios_display(z, prefix, app):
    title = display(app.get("CFBundleDisplayName"))
    # 只查主应用的本地化文件，避免使用插件或手表应用的名称。
    for locale in ("zh-Hans", "zh_CN", "zh-Hans-CN", app.get("CFBundleDevelopmentRegion"), "Base", "en"):
        if not display(locale, 32) or "/" in locale:
            continue
        key = prefix + locale + ".lproj/InfoPlist.strings"
        if key not in z.NameToInfo or z.getinfo(key).file_size > 65536:
            continue
        try:
            data = z.read(key)
            if data.startswith((b"bplist", b"<?xml", b"<plist")):
                info = plistlib.loads(data)
                local = display(info.get("CFBundleDisplayName")) if isinstance(info, dict) else None
            else:
                text = data.decode("utf-16" if data.startswith((b"\xff\xfe", b"\xfe\xff")) else "utf-8-sig")
                match = re.search(r'"?CFBundleDisplayName"?\s*=\s*"([^"]+)"', text)
                local = display(match[1]) if match else None
            if local:
                title = local
                break
        except (ValueError, plistlib.InvalidFileException, TypeError, OverflowError, ExpatError, LookupError):
            continue
    names = []
    for group in ("CFBundleIcons", "CFBundleIcons~ipad"):
        primary = app.get(group)
        if isinstance(primary, dict):
            primary = primary.get("CFBundlePrimaryIcon")
        if isinstance(primary, dict) and isinstance(primary.get("CFBundleIconFiles"), list):
            names.extend(primary["CFBundleIconFiles"][:32])
    if isinstance(app.get("CFBundleIconFiles"), list):
        names.extend(app["CFBundleIconFiles"][:32])
    names.insert(0, app.get("CFBundleIconFile"))
    choices = []
    for name in reversed(names):
        if display(name, 128) and "/" not in name:
            stem = name.removesuffix(".png")
            choices.extend(prefix + stem + s for s in ("@3x.png", "@2x.png", ".png", "@2x~ipad.png"))
    choices.extend(n for n in z.namelist() if re.fullmatch(r"(?:AppIcon|Icon)[^/]*\.png", n.removeprefix(prefix))
                   and n.startswith(prefix))
    return dict(name=title or display(app.get("CFBundleName")), minimum=display(app.get("MinimumOSVersion"), 40),
                iconEntry=icon_entry(z, choices))


def apk(z, path):
    check("AndroidManifest.xml" in z.namelist() and z.getinfo("AndroidManifest.xml").file_size <= 4 * MB)
    signed = run("apksigner", "verify", "--print-certs", path).decode("utf-8", "replace")
    cert = re.search(r"^Signer #1 certificate SHA-256 digest: ([0-9a-f]{64})$", signed, re.M)
    check(cert)
    output = run("aapt", "dump", "badging", path).decode("utf-8", "replace")
    line = output.splitlines()[0]
    info = re.match(r"package: name='([^']+)' versionCode='(\d+)' versionName='([^']+)'", line)
    check(info and "split='" not in line)
    return dict(identifier=info[1], version=info[3], build=info[2], signing="apk",
                fingerprint=cert[1], expiresAt=None, **android_display(z, path, output))


def profile_type(profile, bundle):
    rights = profile["Entitlements"]
    check("iOS" in profile["Platform"] and rights.get("get-task-allow") is False)
    app_id = rights["application-identifier"]
    prefix, allowed = app_id.split(".", 1)
    check(prefix in profile["ApplicationIdentifierPrefix"])
    check(bundle == allowed or (allowed.endswith("*") and bundle.startswith(allowed[:-1])))
    expires = profile["ExpirationDate"].replace(tzinfo=UTC)
    check(expires > dt.datetime.now(UTC) and profile["DeveloperCertificates"])
    if profile.get("ProvisionsAllDevices") is True:
        check(not profile.get("ProvisionedDevices"))
        return "enterprise", expires
    devices = profile.get("ProvisionedDevices")
    check(not profile.get("ProvisionsAllDevices") and isinstance(devices, list) and devices)
    return "adhoc", expires


def verify_profile(encoded, roots, temp):
    if not Path(roots).is_file():
        raise FileNotFoundError()
    signer = temp / "profile.pem"
    payload = run("openssl", "cms", "-verify", "-binary", "-inform", "DER", "-purpose", "any",
                  "-no-CApath", "-no-CAstore", "-CAfile", roots, "-signer", signer, data=encoded)
    subject = run("openssl", "x509", "-in", signer, "-noout", "-subject", "-nameopt", "RFC2253")
    # 单凭 Apple 证书链不足以判断描述文件的签发者，普通开发者也持有 Apple 签发的证书。
    check(re.search(rb"(?:^|[,=])CN=Apple [^,]*Provisioning Profile Signing[^,]*(?:,|$)", subject))
    return plistlib.loads(payload)


def u32(data, offset, endian=">"):
    return struct.unpack_from(endian + "I", data, offset)[0]


def code_signature(binary):
    # 支持 arm64 的薄包、通用包中的 arm64 切片。拒绝无法校验的主程序格式。
    if binary[:4] == b"\xca\xfe\xba\xbe":
        check(u32(binary, 4) <= 10)
        slices = [struct.unpack_from(">IIIII", binary, 8 + i*20) for i in range(u32(binary, 4))]
        arm = [s for s in slices if s[0] == 0x0100000c]
        check(len(arm) == 1)
        offset, size = arm[0][2:4]
        binary = binary[offset:offset+size]
    check(u32(binary, 0, "<") == 0xfeedfacf and u32(binary, 4, "<") == 0x0100000c)
    cursor = 32
    count = u32(binary, 16, "<")
    check(0 < count <= 4096)
    for _ in range(count):
        command, size = struct.unpack_from("<II", binary, cursor)
        check(size >= 8 and cursor + size <= len(binary))
        if command == 0x1d:
            start, length = struct.unpack_from("<II", binary, cursor + 8)
            check(start + length == len(binary) and length <= 8 * MB)
            blob = bytes(binary[start:])
            check(u32(blob, 0) == 0xfade0cc0 and u32(blob, 8) <= 64)
            entries = {}
            for i in range(u32(blob, 8)):
                kind, at = struct.unpack_from(">II", blob, 12 + i*8)
                end = at + u32(blob, at+4)
                check(kind not in entries and at+8 <= end <= len(blob))
                entries[kind] = blob[at:end]
            return binary[:start], entries
        cursor += size
    raise ValueError("missing signature")


def verify_code(binary, info, resources, profile, temp):
    code, entries = code_signature(memoryview(binary))
    directory, wrapper = entries[0], entries[0x10000]
    check(u32(directory, 0) == 0xfade0c02 and u32(wrapper, 0) == 0xfade0b01)
    directory_path, signer = temp / "CodeDirectory", temp / "signer.pem"
    directory_path.write_bytes(directory)
    # 主程序签名证书必须在刚校验过的描述文件白名单中。CMS 需验证签名和签名内容。
    run("openssl", "cms", "-verify", "-binary", "-inform", "DER", "-noverify",
        "-content", directory_path, "-signer", signer, data=wrapper[8:])
    pem = signer.read_text()
    check(pem.count("BEGIN CERTIFICATE") == 1)
    der = ssl.PEM_cert_to_DER_cert(pem)
    check(der in profile["DeveloperCertificates"])
    dates = run("openssl", "x509", "-in", signer, "-noout", "-dates").decode().splitlines()
    start, end = [dt.datetime.strptime(x.split("=", 1)[1], "%b %d %H:%M:%S %Y GMT").replace(tzinfo=UTC) for x in dates]
    check(start <= dt.datetime.now(UTC) < end)

    # 核对签名目录中的代码页、Info.plist 以及资源封印摘要。
    hashes, special, pages, limit = [u32(directory, pos) for pos in (16, 24, 28, 32)]
    check(directory[36:38] == b"\x20\x02" and 12 <= directory[39] <= 16)
    size = 1 << directory[39]
    check(limit == len(code) and pages == (limit + size - 1)//size and special >= 3)
    check(hashes >= special * 32 and hashes + pages * 32 <= len(directory))
    for slot, content in [(-1, info), (-3, resources)]:
        offset = hashes + slot * 32
        check(hashlib.sha256(content).digest() == directory[offset:offset+32])
    for i in range(pages):
        offset = hashes + i * 32
        check(hashlib.sha256(code[i*size:(i+1)*size]).digest() == directory[offset:offset+32])
    return hashlib.sha256(der).hexdigest(), end


def ipa(z, roots):
    keys = [key for key in z.namelist() if re.fullmatch(r"Payload/[^/]+\.app/Info\.plist", key)]
    check(len(keys) == 1)
    prefix = keys[0][:-len("Info.plist")]

    def read(name, maximum=4):
        info = z.getinfo(prefix + name)
        check(0 < info.file_size <= maximum * MB)
        return z.read(info)

    raw = read("Info.plist")
    app = plistlib.loads(raw)
    bundle, executable = app["CFBundleIdentifier"], app["CFBundleExecutable"]
    check("/" not in executable and app["CFBundlePackageType"] == "APPL")
    with tempfile.TemporaryDirectory() as temp:
        profile = verify_profile(read("embedded.mobileprovision"), roots, Path(temp))
        signing, expiry = profile_type(profile, bundle)
        fingerprint, cert_end = verify_code(read(executable, 192), raw,
            read("_CodeSignature/CodeResources", 16), profile, Path(temp))
    return dict(identifier=bundle, version=app["CFBundleShortVersionString"], build=app["CFBundleVersion"],
                signing=signing, fingerprint=fingerprint, expiresAt=min(expiry, cert_end).isoformat(),
                **ios_display(z, prefix, app))


def inspect(platform, path, roots):
    with zipfile.ZipFile(path) as archive:
        archive_check(archive)
        check(platform in ("android", "ios"))
        result = apk(archive, path) if platform == "android" else ipa(archive, roots)
    # 展示字段缺失不影响验签和归属，必需字段仍严格校验。
    check(re.fullmatch(r"[a-zA-Z0-9_-]+(?:\.[a-zA-Z0-9_-]+)+", result["identifier"]))
    check(len(result["identifier"]) <= 255)
    for key in ["version", "build"]:
        check(isinstance(result[key], str) and 0 < len(result[key]) <= 100 and result[key].strip() and result[key].isprintable())
    result["name"] = result.get("name") or result["identifier"]
    return result


if __name__ == "__main__":
    try:
        resource.setrlimit(resource.RLIMIT_CPU, (50, 55))
        resource.setrlimit(resource.RLIMIT_FSIZE, (16 * MB, 16 * MB))
        print(json.dumps(inspect(*sys.argv[1:]), ensure_ascii=False))
    except FileNotFoundError:
        sys.exit(2)
    except Exception:
        sys.exit(1)
