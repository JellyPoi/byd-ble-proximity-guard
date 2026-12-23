# -*- coding: utf-8 -*-
"""BYDBridge R2 产物静态自检（6 项）。只读，不改任何文件。

用法: python work/verify.py <signed.apk> [official.apk] [mod.apk]
"""
import hashlib
import os
import struct
import subprocess
import sys
import zipfile

BT = r"E:\wbtools\android-sdk\build-tools\34.0.0"
JDK = r"E:\wbtools\jdk\jdk-17.0.20.1+1"
os.environ["PATH"] = os.path.join(JDK, "bin") + os.pathsep + os.environ.get("PATH", "")
AAPT2 = os.path.join(BT, "aapt2.exe")
APKSIGNER = os.path.join(BT, "apksigner.bat")
ZIPALIGN = os.path.join(BT, "zipalign.exe")
OFFICIAL = r"G:\Files\QQDownload\com.byd.aeri.caranywhere_144115188478580384_9.16.apk"
MOD = r"E:\wbtools\lsp\build\BydMod-memfd-signed.apk"
NEW = os.path.join(os.path.dirname(os.path.abspath(__file__)), "..", "BYDBridge2-R7-signed.apk")
SRC = os.path.join(os.path.dirname(os.path.abspath(__file__)), "..", "src", "com", "byd", "bridge", "GuardBridge.java")

SO_LIST = [
    "lib/arm64-v8a/libmarsxlog.so",
    "lib/arm64-v8a/libfridagadget.so",
    "lib/arm64-v8a/libbsh.so",
    "lib/arm64-v8a/libhdex.so",
    "lib/arm64-v8a/liblsplant.so",
    "lib/arm64-v8a/libxdl.so",
    "lib/arm64-v8a/libtransmap.so",
    "lib/arm64-v8a/libtransmap_ar.so",
    "lib/arm64-v8a/libtransmap_ru.so",
]
KEY3 = SO_LIST[:3]

FAILS = []


def ck(cid, desc, ok, actual=""):
    print("[%s] %-3s %s | %s" % ("PASS" if ok else "FAIL", cid, desc, actual))
    if not ok:
        FAILS.append(cid)
    return ok


def sh(z, n):
    h = hashlib.sha256()
    with z.open(n) as f:
        for b in iter(lambda: f.read(1 << 22), b""):
            h.update(b)
    return h.hexdigest()


def main():
    new = os.path.abspath(sys.argv[1]) if len(sys.argv) > 1 else os.path.abspath(NEW)
    official = os.path.abspath(sys.argv[2]) if len(sys.argv) > 2 else OFFICIAL
    mod = os.path.abspath(sys.argv[3]) if len(sys.argv) > 3 else MOD
    print("official = %s (%d B)" % (official, os.path.getsize(official)))
    print("mod      = %s (%d B)" % (mod, os.path.getsize(mod)))
    print("new      = %s (%d B)" % (new, os.path.getsize(new)))
    print("new sha256 = %s" % _sha_big(new))

    zb, za, zm = zipfile.ZipFile(new), zipfile.ZipFile(official), zipfile.ZipFile(mod)
    nb, na_, nm_ = zb.namelist(), za.namelist(), zm.namelist()

    # ---------------- 1. badging
    print("\n[1] badging")
    r = subprocess.run([AAPT2, "dump", "badging", new], capture_output=True, text=True,
                       encoding="utf-8", errors="replace")
    pkg = ver = ""
    for line in r.stdout.splitlines():
        if line.startswith("package:"):
            print("   " + line)
            import re
            m = re.search(r"name='([^']+)'", line)
            v = re.search(r"versionName='([^']+)'", line)
            pkg = m.group(1) if m else ""
            ver = v.group(1) if v else ""
        elif line.startswith(("sdkVersion:", "targetSdkVersion:", "native-code:")):
            print("   " + line)
    ck("1", "包名/版本", pkg == "com.byd.aeri.caranywhere" and ver == "9.16.1",
       "%s / %s" % (pkg, ver))

    # ---------------- 2. so 到位 + sha256
    print("\n[2] native 库")
    miss = [n for n in SO_LIST if n not in nb]
    for n in SO_LIST:
        if n in nb:
            same = n in nm_ and sh(zm, n) == sh(zb, n)
            print("   %-40s %9d B  mod匹配=%s" % (n.split("/")[-1], zb.getinfo(n).file_size, same))
    ck("2a", "9 个 so 全部存在", not miss, "%d/9 %s" % (9 - len(miss), miss))
    bad = [n for n in SO_LIST if n in nb and (n not in nm_ or sh(zm, n) != sh(zb, n))]
    ck("2b", "9 个 so sha256 与 mod 包一致", not bad, "不一致 %s" % bad[:3] if bad else "9/9")
    ck("2c", "libmarsxlog.so 已换为 mod 版（非官方版）",
       "lib/arm64-v8a/libmarsxlog.so" in nb and
       sh(za, "lib/arm64-v8a/libmarsxlog.so") != sh(zb, "lib/arm64-v8a/libmarsxlog.so"),
       "official=%s new=%s" % (sh(za, "lib/arm64-v8a/libmarsxlog.so")[:12],
                               sh(zb, "lib/arm64-v8a/libmarsxlog.so")[:12]))
    ck("2d", "三个加载入口（marsxlog/fridagadget/bsh）同批", all(n in nb for n in KEY3),
       str([n.split("/")[-1] for n in KEY3]))

    # ---------------- 3. dex
    print("\n[3] dex 槽位")
    dav = sorted(n for n in nb if n.startswith("classes") and n.endswith(".dex"))
    dao = sorted(n for n in na_ if n.startswith("classes") and n.endswith(".dex"))
    print("   原包 %s -> 产物 %s" % (dao, dav))
    ck("3a", "dex 槽位 = 原包 + 1", len(dav) == len(dao) + 1, str(dav))
    same_orig = all(sh(za, n) == sh(zb, n) for n in dao)
    ck("3b", "原有 dex sha256 不变", same_orig,
       " ".join("%s=%s" % (n, sh(za, n)[:12]) for n in dao))
    extra = [n for n in dav if n not in dao]
    ck("3c", "新增 dex 恰为 1 个且为 classes2.dex", extra == ["classes2.dex"], str(extra))

    # ---------------- 4. manifest
    print("\n[4] manifest")
    r2 = subprocess.run([AAPT2, "dump", "xmltree", "--file", "AndroidManifest.xml", new],
                        capture_output=True, text=True, encoding="utf-8", errors="replace")
    txt = r2.stdout
    ck("4a", "application@name = com.secneo.apkwrapper.AW",
       '="com.secneo.apkwrapper.AW"' in txt, "xmltree rc=%d" % r2.returncode)
    ck("4b", "appComponentFactory = com.secneo.apkwrapper.AP",
       '="com.secneo.apkwrapper.AP"' in txt)
    gi = txt.find("com.byd.bridge.GuardBridge")
    recv_ok = gi > 0 and 'exported(0x01010010)=true' in txt[gi:gi + 300]
    ck("4c", "receiver GuardBridge exported=true", recv_ok,
       txt[gi - 120:gi + 40].replace("\n", " ")[:150] if gi > 0 else "未找到")
    ck("4d", "action com.byd.guard.CMD 在 receiver 内",
       '="com.byd.guard.CMD"' in txt[gi:gi + 900] if gi > 0 else False)
    ck("4e", "包内无 proximity 残留（manifest）",
       "alamri" not in txt and "Proximity" not in txt)
    si = txt.find("com.byd.bridge.BridgeFgService")
    svc_ok = si > 0 and 'exported(0x01010010)=true' in txt[si:si + 400]
    ck("4f", "service BridgeFgService exported=true（守候端跨包启动）", svc_ok,
       txt[si - 120:si + 60].replace("\n", " ")[:150] if si > 0 else "未找到")
    ck("4g", "foregroundServiceType=0x10(connectedDevice)",
       si > 0 and ('foregroundServiceType(0x01010599)=0x00000010' in txt[si:si + 500]
                   or 'foregroundServiceType(0x01010599)=16' in txt[si:si + 500]),
       "见上")
    ck("4h", "三条权限 FOREGROUND_SERVICE / _CONNECTED_DEVICE / POST_NOTIFICATIONS",
       all(('="%s"' % p) in txt for p in (
           "android.permission.FOREGROUND_SERVICE",
           "android.permission.FOREGROUND_SERVICE_CONNECTED_DEVICE",
           "android.permission.POST_NOTIFICATIONS")))

    # ---------------- 5. 签名 + zipalign
    print("\n[5] 签名 / 对齐")
    r3 = subprocess.run([APKSIGNER, "verify", "--print-certs", new], capture_output=True,
                        text=True, encoding="utf-8", errors="replace")
    cert = r3.stdout + r3.stderr
    for line in cert.splitlines()[:3]:
        print("   " + line)
    ck("5a", "证书 CN=BYD Test", "CN=BYD Test" in cert)
    r4 = subprocess.run([ZIPALIGN, "-c", "-p", "-v", "4", new], capture_output=True,
                        text=True, encoding="utf-8", errors="replace")
    last = [l for l in r4.stdout.splitlines() if l.strip()]
    ck("5b", "zipalign -c -p 4", r4.returncode == 0, last[-1] if last else "")

    # ---------------- 6. dex 内容
    print("\n[6] 桥接 dex 内容")
    blob = zb.read("classes2.dex")
    print("   classes2.dex %d B header=%s" % (len(blob), repr(blob[:8])))
    for pat in (b"b7d41c9e5a2f83d6c04b7e19af58c3d2", b"bad_token", b"bad_cmd",
                b"onSendBtKeyCmd", b"isBtKeyServiceHasSuccess",
                b"triggerBtConnect", b"mActivities", b"com.byd.ble.channel.BydBleChannelManager",
                b"Lcom/byd/bridge/BridgeFgService;", b"startForegroundService"):
        ck("6:" + pat.decode()[:24], "含 %s" % pat.decode(), pat in blob)
    ck("6x", "无 proximity 类引用", b"alamri/proximity" not in blob and b"ProximityService" not in blob)

    # ---------------- 7. cmd=8005 门禁诊断
    print("\n[7] cmd=8005 门禁诊断")
    # 三个必读门禁必须作为方法名字面量出现在桥接 dex 里（否则 8005 引用了不存在的反射目标）
    for pat in (b"isCanAutomaticConnect", b"isNeedPermissionReady", b"isLocationEnable"):
        ck("7:" + pat.decode(), "含 %s" % pat.decode(), pat in blob)
    # 补充四项
    for pat in (b"isAutoBtConfigOK", b"isAutoOwnerAndNewBtKeyNotAvailable",
                b"isLoginTypeOkWithAuth", b"hasLogin"):
        ck("7:" + pat.decode(), "含 %s" % pat.decode(), pat in blob)
    # 目标类字面量 + 回执 extra 键名
    ck("7:cls", "含 com.byd.ble.channel.BtKeyUtils", b"com.byd.ble.channel.BtKeyUtils" in blob)
    ck("7:base", "含 com.byd.ble.channel.a（按 dex 长度前缀精确匹配）",
       b"\x15com.byd.ble.channel.a" in blob)
    ck("7:extra", "含回执 extra 键 ownerNew/loginAuth",
       b"ownerNew" in blob and b"loginAuth" in blob)
    # 8004 合法引入 requestConnect 字面量（自建扫描建连）；8005 分支内必须无任何连接调用
    ck("7:8004-connect", "8004 存在 requestConnect 调用（dex 含该字面量）",
       b"requestConnect" in blob)
    try:
        with open(SRC, "r", encoding="utf-8") as f:
            src_txt = f.read()
    except OSError:
        src_txt = ""
    if src_txt:
        import re as _re
        code = _re.sub(r"/\*.*?\*/", "", src_txt, flags=_re.S)
        code = _re.sub(r"//[^\n]*", "", code)
        i5 = code.find('if (cmd == 8005)')
        i4 = code.find('if (cmd == 8004)')
        branch = code[i5:i4] if 0 <= i5 < i4 else ""
        pi = code.find('private static void preGate(')
        pend = code.find('private static Boolean probeBool(', pi)
        pre = code[pi:pend] if pi > 0 and pend > pi else ""
        CONN_CALLS = ("requestConnect", "doBackgroundConnect", "triggerBtConnect",
                      "startScan", "connect(")
        bad_b = [c for c in CONN_CALLS if c in branch]
        bad_p = [c for c in CONN_CALLS if c in pre]
        ck("7:8005-dispatch", "8005 分支体不含连接调用",
           i5 > 0 and not bad_b, "branch=%d~%d bad=%s" % (i5, i4, bad_b))
        ck("7:8005-pregate", "preGate 方法体不含连接调用", pi > 0 and not bad_p,
           "bad=%s" % (bad_p,))
    else:
        # 兜底：无源码时退回字面量检查，doBackgroundConnect 属 8005 独有路径
        ck("7:no-connect", "无源码，退回检查：8005 无 doBackgroundConnect 字面量",
           b"doBackgroundConnect" not in blob)

    print("\n[fails] %s" % (FAILS if FAILS else "0"))
    return 0 if not FAILS else 1


def _sha_big(path):
    h = hashlib.sha256()
    with open(path, "rb") as f:
        for b in iter(lambda: f.read(1 << 22), b""):
            h.update(b)
    return h.hexdigest()


if __name__ == "__main__":
    sys.exit(main())
