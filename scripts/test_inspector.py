"""使用临时本地证书验证解析器。样本不是可安装的 IPA，也不修改正式信任根。"""
import datetime as dt
import hashlib
import plistlib
from pathlib import Path
import struct
import subprocess
import tempfile
import unittest
import zipfile

from inspect_package import inspect, profile_type, archive_check, android_display, ios_display


def tool(*args, data=b""):
    return subprocess.run(["openssl", *args], input=data, capture_output=True, check=True).stdout


def pack(*words):
    return struct.pack(">" + "I" * len(words), *words)


class InspectorTest(unittest.TestCase):
    def setUp(self):
        self.tmp = tempfile.TemporaryDirectory()
        self.addCleanup(self.tmp.cleanup)
        self.root = Path(self.tmp.name)
        self.profile = {
            "Entitlements": {"application-identifier":"TEAM.example.demo", "get-task-allow": False},
            "Platform":["iOS"], "ProvisionedDevices":["synthetic-test"],
            "ApplicationIdentifierPrefix":["TEAM"], "DeveloperCertificates":[b"synthetic"],
            "ExpirationDate":dt.datetime.now(dt.timezone.utc) + dt.timedelta(days=1)
        }

    def test_classification(self):
        self.assertEqual("adhoc",profile_type(self.profile,"example.demo")[0])
        self.assertRaises(ValueError,profile_type,self.profile,"example.other")
        del self.profile["ProvisionedDevices"]
        self.assertRaises(ValueError,profile_type,self.profile,"example.demo")
        self.profile["ProvisionsAllDevices"] = True
        self.assertEqual("enterprise",profile_type(self.profile,"example.demo")[0])
        self.profile["Entitlements"]["get-task-allow"] = True
        self.assertRaises(ValueError,profile_type,self.profile,"example.demo")
        self.profile["Entitlements"]["get-task-allow"] = False
        self.profile["ExpirationDate"] -= dt.timedelta(days=3)
        self.assertRaises(ValueError,profile_type,self.profile,"example.demo")

    def test_abnormal_zip(self):
        for name,body in [("../test","x"),("large",bytes(3*1024**2))]:
            path = self.root / "bad.zip"
            with zipfile.ZipFile(path, "w", zipfile.ZIP_DEFLATED) as z:
                z.writestr(name,body)
            with zipfile.ZipFile(path) as z:
                self.assertRaises(ValueError, archive_check, z)

    def test_android_labels_density_and_adaptive_icon(self):
        output = """sdkVersion:'26'
application-label:'Notes'
application-label-zh-CN:'云笔记'
application-icon-160:'res/mipmap-mdpi/notes.png'
application-icon-480:'res/mipmap-xxhdpi/notes.png'
application: label='Notes' icon='res/mipmap-anydpi-v26/notes.xml'
"""
        with zipfile.ZipFile(self.root / "icons.apk", "w") as z:
            z.writestr("res/mipmap-mdpi/notes.png", b"small")
            z.writestr("res/mipmap-xxhdpi/notes.png", b"large")
            result = android_display(z, "", output)
            self.assertEqual(result["name"], "云笔记")
            self.assertEqual(result["minimum"], "26")
            self.assertEqual(result["iconEntry"], "res/mipmap-xxhdpi/notes.png")
            self.assertEqual(android_display(z, "", output.splitlines()[-1])["iconEntry"],
                             "res/mipmap-mdpi/notes.png")

    def test_ios_localized_name_does_not_use_extension(self):
        prefix = "Payload/Demo.app/"
        with zipfile.ZipFile(self.root / "demo.ipa", "w") as z:
            z.writestr(prefix+"zh-Hans.lproj/InfoPlist.strings",
                       '"CFBundleDisplayName" = "记事本";'.encode("utf-16"))
            z.writestr(prefix+"PlugIns/Ext.appex/AppIcon60x60@3x.png", b"extension")
            z.writestr(prefix+"AppIcon60x60@2x.png", b"icon")
            result = ios_display(z, prefix, {"CFBundleName":"Notes", "MinimumOSVersion":"17.0",
                "CFBundleIcons":{"CFBundlePrimaryIcon":{"CFBundleIconFiles":["AppIcon60x60"]}}})
            self.assertEqual(result["name"], "记事本")
            self.assertEqual(result["minimum"], "17.0")
            self.assertEqual(result["iconEntry"], prefix+"AppIcon60x60@2x.png")

    def test_signed_envelope(self):
        ca = self.root / "test.pem"
        key = self.root / "key"
        tool("req", "-newkey","rsa:2048","-x509","-nodes","-days","1","-keyout",key,"-out",ca,
             "-subj","/CN=Apple Synthetic Provisioning Profile Signing/O=Local Parser Test")
        self.profile["DeveloperCertificates"] = [tool("x509","-in",ca,"-outform","DER")]
        self.profile["ExpirationDate"]=self.profile["ExpirationDate"].replace(tzinfo=None)

        def cms(data, *options):
            return tool("cms","-sign","-binary","-outform","DER","-signer",ca,"-inkey",key,*options,data=data)

        info=plistlib.dumps(dict(CFBundleIdentifier="example.demo",CFBundleExecutable="Demo",
            CFBundlePackageType="APPL", CFBundleShortVersionString="1.0",CFBundleVersion="1"),
            fmt=plistlib.FMT_BINARY)
        profile=cms(plistlib.dumps(self.profile),"-nodetach")
        resources=plistlib.dumps({"files":{}})
        code=bytearray(4096)
        struct.pack_into("<8I",code,0,0xfeedfacf,0x0100000c,0,2,1,16,0,0)
        struct.pack_into("<4I",code,32,0x1d,16,4096,8192)
        sha=lambda b:hashlib.sha256(b).digest()
        directory=pack(0xfade0c02,172,0,0,140,0,3,1,4096)+bytes([32,2,0,12])+bytes(4)
        directory+=sha(resources)+bytes(32)+sha(info)+sha(code)
        signature=cms(directory)
        blob=pack(0xfade0cc0,36+len(directory)+len(signature),2,0,28,0x10000,28+len(directory))
        blob+=directory+pack(0xfade0b01,8+len(signature))+signature
        path=self.root / "test.ipa"

        def sample():
            with zipfile.ZipFile(path,"w") as z:
                for name,data in [("Info.plist",info),("embedded.mobileprovision",profile),
                                  ("_CodeSignature/CodeResources",resources),("Demo",code+blob.ljust(8192,b"\0"))]:
                    z.writestr("Payload/Demo.app/"+name,data)
        sample()
        result = inspect("ios", path, ca)
        self.assertEqual("adhoc", result["signing"])
        self.assertEqual("example.demo", result["name"])
        self.assertIsNone(result["minimum"])
        self.assertIsNone(result["iconEntry"])
        code[300]=9
        sample()
        self.assertRaises(ValueError,inspect,"ios",path,ca)


if __name__=="__main__":
    unittest.main()
