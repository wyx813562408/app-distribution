"""校验三个 Apple 公共信任根，构建仅供描述文件校验的证书集合。"""
import hashlib
from http.client import HTTPException
from pathlib import Path
import re
import ssl
import subprocess
import sys
import urllib.request

roots = {
    "appleca/AppleIncRootCertificate.cer": "b0b1730ecbc7ff4505142c49f1295e6eda6bcaed7e2c68c5be91b5a11001f024",
    "certificateauthority/AppleRootCA-G2.cer": "c2b9b042dd57830e7d117dac55ac8ae19407d38e41d88f3215bc3a890444a050",
    "certificateauthority/AppleRootCA-G3.cer": "63343abfb89a6a03ebb57e9b3f5fa7be7c4f5c756f3017b3a8c488c3653e9179",
}
# Apple PKI 有时会拒绝自动下载。备用源固定到 Apple 的公开仓库提交，两处都校验同一指纹。
snapshot = ("https://raw.githubusercontent.com/apple-oss-distributions/security_certificates/"
            "686038f6795fcc88f51b86f98f8286dadf678fc1/certificates/roots/")


def download(name, digest):
    for url in ("https://www.apple.com/" + name, snapshot + digest.upper() + ".cer"):
        try:
            with urllib.request.urlopen(url, timeout=20) as response:
                der = response.read(65536)
        except (OSError, HTTPException):
            continue
        if hashlib.sha256(der).hexdigest() == digest:
            return der
    sys.exit(f"无法获得通过 SHA-256 校验的 {name}，请检查网络或使用本地公开根证书集合")


target = Path(__file__).resolve().parents[1] / "deploy" / "apple-roots.pem"
if len(sys.argv) == 2 or sys.platform == "darwin":
    source = Path(sys.argv[1]).read_text() if len(sys.argv) == 2 else subprocess.check_output(
        ["security", "find-certificate", "-a", "-c", "Apple Root CA", "-p",
         "/System/Library/Keychains/SystemRootCertificates.keychain"], text=True)
    certificates = [ssl.PEM_cert_to_DER_cert(pem) for pem in
        re.findall("-----BEGIN CERTIFICATE-----.*?-----END CERTIFICATE-----", source, re.S)]
else:
    certificates = [download(name, digest) for name, digest in roots.items()]
matched = {hashlib.sha256(c).hexdigest(): c for c in certificates}
if not set(roots.values()).issubset(matched):
    sys.exit("Apple 根证书不完整或指纹不符，请提供已核对的 PEM 证书集合")
target.write_text("".join(ssl.DER_cert_to_PEM_cert(matched[digest]) for digest in roots.values()))
