# -*- coding: utf-8 -*-
"""BYDBridge 重打包：只改 AndroidManifest.xml（二进制 AXML 内插入一条 receiver）+ 追加一个 dex
+ 从 --so-src（mod 包）逐字节搬入 --so 指定的 native 库（含覆盖官方的 libmarsxlog.so）。

- 其余条目按"原始压缩字节"搬运，内容与压缩流都不变（不做二次压缩）。
- 丢弃旧签名 META-INF/*.SF|*.RSA|MANIFEST.MF（apksigner 会重签）。
- 不带 appComponentFactory / application@name 任何改动：壳入口原样保留。

退出码 0 = 断言全过；1 = 断言失败。
"""
import argparse
import hashlib
import os
import struct
import sys
import time
import zipfile
import zlib

RES_XML_TYPE = 0x0003
RES_STRING_POOL = 0x0001
RES_XML_RESOURCE_MAP = 0x0180
START_ELEMENT = 0x0102
END_ELEMENT = 0x0103
TYPE_STRING = 0x03
TYPE_INT_DEC = 0x10
TYPE_INT_BOOLEAN = 0x12
NO_ENTRY = 0xFFFFFFFF

ANDROID_NS = "http://schemas.android.com/apk/res/android"
SHELL_APP = "com.secneo.apkwrapper.AW"
SHELL_FACTORY = "com.secneo.apkwrapper.AP"
BRIDGE_CLASS = "com.byd.bridge.GuardBridge"
CMD_ACTION = "com.byd.guard.CMD"
FG_CLASS = "com.byd.bridge.BridgeFgService"
FG_PERM = "android.permission.FOREGROUND_SERVICE"
FG_PERM_CONNECTED_DEVICE = "android.permission.FOREGROUND_SERVICE_CONNECTED_DEVICE"
FG_PERM_POST_NOTIFICATIONS = "android.permission.POST_NOTIFICATIONS"
# 守候端需跨包 startService，故 service 必须 exported="true"；type=connectedDevice(0x10)
FG_TYPE_CONNECTED_DEVICE = 0x10
FG_EXPORTED = 1
NEED_PERMS = [FG_PERM, FG_PERM_CONNECTED_DEVICE, FG_PERM_POST_NOTIFICATIONS]

FAILS = []


def ck(cid, desc, ok, actual=""):
    print("[%s] %-3s %s | %s" % ("PASS" if ok else "FAIL", cid, desc, actual))
    if not ok:
        FAILS.append(cid)
    return ok


# ------------------------------------------------------------------ string pool
def parse_pool(buf, off):
    htype, hsize, hsize_all = struct.unpack_from("<HHI", buf, off)
    assert htype == RES_STRING_POOL, hex(htype)
    cnt, _scnt, flags, str_start, _sty = struct.unpack_from("<IIIII", buf, off + 8)
    utf8 = bool(flags & 0x100)
    offs = list(struct.unpack_from("<%dI" % cnt, buf, off + hsize))
    base = off + str_start
    out = []
    for o in offs:
        p = base + o
        if utf8:
            n = buf[p]
            p += 1
            if n & 0x80:
                n = ((n & 0x7F) << 8) | buf[p]
                p += 1
            bl = buf[p]
            p += 1
            if bl & 0x80:
                bl = ((bl & 0x7F) << 8) | buf[p]
                p += 1
            out.append(buf[p:p + bl].decode("utf-8", "surrogateescape"))
        else:
            n = struct.unpack_from("<H", buf, p)[0]
            p += 2
            if n & 0x8000:
                n = ((n & 0x7FFF) << 16) | struct.unpack_from("<H", buf, p)[0]
                p += 2
            out.append(buf[p:p + n * 2].decode("utf-16-le", "surrogatepass"))
    return {"utf8": utf8, "flags": flags, "strings": out}


def build_pool(pool):
    utf8 = pool["utf8"]
    datas, offsets, cur = [], [], 0
    for s in pool["strings"]:
        offsets.append(cur)
        if utf8:
            b = s.encode("utf-8", "surrogateescape")
            n = len(s.encode("utf-16-le", "surrogatepass")) // 2
            enc = bytes([0x80 | (n >> 8), n & 0xFF]) if n > 0x7F else bytes([n])
            bl = len(b)
            enc += bytes([0x80 | (bl >> 8), bl & 0xFF]) if bl > 0x7F else bytes([bl])
            enc += b + b"\x00"
        else:
            b = s.encode("utf-16-le", "surrogatepass")
            n = len(b) // 2
            enc = (struct.pack("<HH", 0x8000 | (n >> 16), n & 0xFFFF) if n > 0x7FFF
                   else struct.pack("<H", n))
            enc += b + b"\x00\x00"
        datas.append(enc)
        cur += len(enc)
    data = b"".join(datas)
    while len(data) % 4:
        data += b"\x00"
    cnt = len(pool["strings"])
    str_start = 28 + 4 * cnt
    out = struct.pack("<HHI", RES_STRING_POOL, 28, str_start + len(data))
    out += struct.pack("<IIIII", cnt, 0, pool["flags"] & ~0x1, str_start, 0)
    return out + b"".join(struct.pack("<I", o) for o in offsets) + data


# ------------------------------------------------------------------ axml nodes
def start_element(name_idx, attrs, line):
    body = struct.pack("<IIHHHHHH", NO_ENTRY, name_idx, 20, 20, len(attrs), 0, 0, 0)
    for a_ns, a_name, raw, ttype, tdata in attrs:
        body += struct.pack("<III", a_ns, a_name, raw) + struct.pack("<HBBI", 8, 0, ttype, tdata)
    return (struct.pack("<HHI", START_ELEMENT, 16, 16 + len(body))
            + struct.pack("<II", line, NO_ENTRY) + body)


def end_element(name_idx, line):
    return (struct.pack("<HHI", END_ELEMENT, 16, 24)
            + struct.pack("<II", line, NO_ENTRY)
            + struct.pack("<II", NO_ENTRY, name_idx))


def iter_chunks(buf, start=8):
    off = start
    while off < len(buf):
        ctype, hsize, csize = struct.unpack_from("<HHI", buf, off)
        if csize <= 0 or off + csize > len(buf):
            raise SystemExit("[fatal] chunk 越界 off=%d type=%04x size=%d" % (off, ctype, csize))
        yield off, ctype, hsize, csize
        off += csize


def element_name(buf, strings, off):
    _t, _h, _s = struct.unpack_from("<HHI", buf, off)
    name_idx = struct.unpack_from("<I", buf, off + 20)[0]
    return strings[name_idx] if name_idx < len(strings) else None


def patch_manifest(buf):
    ftype, fh, fsize = struct.unpack_from("<HHI", buf, 0)
    if ftype != RES_XML_TYPE or fsize != len(buf):
        raise SystemExit("[fatal] 不是合法 AXML")
    pool_off = 8
    pool = parse_pool(buf, pool_off)
    strings = list(pool["strings"])
    _t, _h, pool_size = struct.unpack_from("<HHI", buf, pool_off)
    resmap_off = pool_off + pool_size
    rtype, rhsize, rsize = struct.unpack_from("<HHI", buf, resmap_off)
    if rtype != RES_XML_RESOURCE_MAP:
        raise SystemExit("[fatal] 字符串池后不是 resource map")

    def idx(s):
        if s in strings:
            return strings.index(s)
        strings.append(s)
        return len(strings) - 1

    i_android_ns = idx(ANDROID_NS)
    i_name_attr = idx("name")
    i_exported_attr = idx("exported")
    i_receiver = idx("receiver")
    i_filter = idx("intent-filter")
    i_action = idx("action")
    i_class = idx(BRIDGE_CLASS)
    i_action_name = idx(CMD_ACTION)
    i_service = idx("service")
    i_uses_perm = idx("uses-permission")
    i_fg_type_attr = idx("foregroundServiceType")
    i_fg_class = idx(FG_CLASS)
    i_perm = {p: idx(p) for p in NEED_PERMS}
    pool["strings"] = strings

    # 找 application 的起止位置
    stack, app_start, app_end, app_line = [], None, None, 0
    for off, ctype, _hs, _cs in iter_chunks(buf, resmap_off + rsize):
        if ctype == START_ELEMENT:
            nm = element_name(buf, pool["strings"], off)
            stack.append(nm)
            if nm == "application" and len(stack) == 2:
                app_start = off
                app_line = struct.unpack_from("<I", buf, off + 8)[0]
        elif ctype == END_ELEMENT:
            nm = element_name(buf, pool["strings"], off)
            if stack and stack[-1] == nm:
                stack.pop()
            if nm == "application" and len(stack) == 1:
                app_end = off
    if app_end is None or app_start is None:
        raise SystemExit("[fatal] 找不到 <application> / </application>")

    ins = b"".join([
        start_element(i_receiver, [
            (i_android_ns, i_name_attr, i_class, TYPE_STRING, i_class),
            (i_android_ns, i_exported_attr, NO_ENTRY, TYPE_INT_BOOLEAN, 0xFFFFFFFF),
        ], app_line),
        start_element(i_filter, [], app_line),
        start_element(i_action, [(i_android_ns, i_name_attr, i_action_name, TYPE_STRING, i_action_name)], app_line),
        end_element(i_action, app_line),
        end_element(i_filter, app_line),
        end_element(i_receiver, app_line),
    ])

    # <uses-permission android:name="…"/>（manifest 子节点）
    # 三条前台服务/通知权限：原包已声明的跳过，缺失的逐条补齐（绝不重复插入）。
    facts_before0 = manifest_facts(buf)
    miss_perms = [p for p in NEED_PERMS if p not in facts_before0["perms"]]
    ins_perm = b"".join(
        start_element(i_uses_perm, [
            (i_android_ns, i_name_attr, i_perm[p], TYPE_STRING, i_perm[p]),
        ], app_line) + end_element(i_uses_perm, app_line) for p in miss_perms)

    # <service android:name="…BridgeFgService" android:exported="true"
    #          android:foregroundServiceType="connectedDevice"/>（application 子节点，插在 </application> 前）
    ins_service = (start_element(i_service, [
        (i_android_ns, i_name_attr, i_fg_class, TYPE_STRING, i_fg_class),
        (i_android_ns, i_exported_attr, NO_ENTRY, TYPE_INT_BOOLEAN, 0xFFFFFFFF if FG_EXPORTED else 0),
        (i_android_ns, i_fg_type_attr, NO_ENTRY, TYPE_INT_DEC, FG_TYPE_CONNECTED_DEVICE),
    ], app_line) + end_element(i_service, app_line))

    body = (buf[8:pool_off] + build_pool(pool)
            + buf[resmap_off:app_start] + ins_perm
            + buf[app_start:app_end] + ins + ins_service
            + buf[app_end:])
    out = struct.pack("<HHI", RES_XML_TYPE, 8, 8 + len(body)) + body
    return out, {"insert_at": app_start, "service_at": app_end, "strings": len(strings),
                 "perms_added": miss_perms}


def manifest_facts(buf):
    """独立重解析，取 application 属性 + receiver/service/uses-permission 信息。"""
    pool = parse_pool(buf, 8)
    strings = pool["strings"]
    facts = {"app_name": None, "acf": None, "receivers": [], "services": [],
             "perms": [], "service_attrs": {}}
    stack = []
    for off, ctype, _hs, _cs in iter_chunks(buf):
        if ctype != START_ELEMENT:
            if ctype == END_ELEMENT:
                nm = element_name(buf, strings, off)
                if stack and stack[-1] == nm:
                    stack.pop()
            continue
        nm = element_name(buf, strings, off)
        attrs = {}
        _ns, _nm, astart, asize, acount = struct.unpack_from("<IIHHH", buf, off + 16)
        nobj = off + 16
        for i in range(acount):
            p = nobj + astart + i * asize
            a_ns, a_name, a_raw = struct.unpack_from("<III", buf, p)
            _sz, _r0, a_type, a_data = struct.unpack_from("<HBBI", buf, p + 12)
            key = strings[a_name] if a_name < len(strings) else "?"
            ns = strings[a_ns] if a_ns < 0xFFFFFFFF and a_ns < len(strings) else None
            val = strings[a_data] if a_type == TYPE_STRING and a_data < len(strings) else a_data
            attrs[(ns, key)] = (a_type, val)
        if nm == "application" and len(stack) == 1:
            v = attrs.get((ANDROID_NS, "name"))
            facts["app_name"] = v[1] if v else None
            v = attrs.get((ANDROID_NS, "appComponentFactory"))
            facts["acf"] = v[1] if v else None
        if nm == "receiver" and len(stack) == 2:
            facts["receivers"].append(attrs.get((ANDROID_NS, "name"), (None, None))[1])
        if nm == "service" and len(stack) == 2:
            sname = attrs.get((ANDROID_NS, "name"), (None, None))[1]
            facts["services"].append(sname)
            facts["service_attrs"][sname] = attrs
        if nm == "uses-permission" and len(stack) == 1:
            facts["perms"].append(attrs.get((ANDROID_NS, "name"), (None, None))[1])
        stack.append(nm)
    return facts


# ------------------------------------------------------------------ zip writer
def dos_time(dt):
    y, mo, d, h, mi, s = dt[:6]
    if y < 1980:
        y = 1980
    return ((h << 11) | (mi << 5) | (s // 2)), (((y - 1980) << 9) | (mo << 5) | d)


class ZipWriter(object):
    def __init__(self, fp):
        self.fp = fp
        self.off = 0
        self.ents = []

    def add(self, name, raw, method, dt, crc, csize, usize, ext_attr=0, int_attr=0,
            create_system=0):
        nb = name.encode("utf-8")
        t, d = dos_time(dt)
        lh = struct.pack("<IHHHHHIIIHH", 0x04034B50, 20, 0, method, t, d,
                         crc, csize, usize, len(nb), 0)
        self.fp.write(lh)
        self.fp.write(nb)
        self.fp.write(raw)
        self.ents.append((nb, method, t, d, crc, csize, usize, self.off, ext_attr,
                          int_attr, create_system))
        self.off += len(lh) + len(nb) + len(raw)

    def add_deflate(self, name, data, dt):
        co = zlib.compressobj(9, zlib.DEFLATED, -15)
        raw = co.compress(data) + co.flush()
        self.add(name, raw, 8, dt, zlib.crc32(data) & 0xFFFFFFFF, len(raw), len(data))

    def close(self):
        cd = bytearray()
        for (nb, method, t, d, crc, csize, usize, off, ea, ia, csys) in self.ents:
            cd += struct.pack("<IHHHHHHIIIHHHHHII", 0x02014B50, (csys << 8) | 20, 20, 0,
                              method, t, d, crc, csize, usize, len(nb), 0, 0, 0, 0, ea, off)
            cd += nb
        start = self.off
        self.fp.write(bytes(cd))
        self.fp.write(struct.pack("<IHHHHIIH", 0x06054B50, 0, 0, len(self.ents),
                                  len(self.ents), len(cd), start, 0))


def is_sig_entry(n):
    u = n.upper()
    if n == "META-INF/MANIFEST.MF":
        return True
    return n.startswith("META-INF/") and u.endswith((".SF", ".RSA", ".DSA", ".EC"))


def sha256_zip(z, n):
    h = hashlib.sha256()
    with z.open(n) as f:
        for b in iter(lambda: f.read(1 << 22), b""):
            h.update(b)
    return h.hexdigest()


# ------------------------------------------------------------------ main
def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("--official", required=True)
    ap.add_argument("--dex", required=True)
    ap.add_argument("--out", required=True)
    ap.add_argument("--report", default=None)
    ap.add_argument("--so-src", default=None, help="native 库来源 apk（mod 包）")
    ap.add_argument("--so", action="append", default=[], help="要搬入的 so 条目名，可重复")
    a = ap.parse_args()
    so_names = list(a.so)
    so_set = set(so_names)
    zso = zipfile.ZipFile(a.so_src) if a.so_src else None
    if so_names and zso is None:
        raise SystemExit("[fatal] 指定了 --so 但没有 --so-src")

    t0 = time.time()
    zsrc = zipfile.ZipFile(a.official)
    infos = zsrc.infolist()
    names = [i.filename for i in infos]
    dex_slots = [n for n in names if n.startswith("classes") and n.endswith(".dex")]
    n_next = len(dex_slots) + 1
    new_dex = "classes%d.dex" % n_next
    print("[info] 原包 %d 条目, dex=%s -> 新增 %s" % (len(names), dex_slots, new_dex))

    man_raw = zsrc.read("AndroidManifest.xml")
    patched, meta = patch_manifest(man_raw)
    f_before = manifest_facts(man_raw)
    f_after = manifest_facts(patched)
    ck("m1", "原包 application@name = 壳入口", f_before["app_name"] == SHELL_APP,
       repr(f_before["app_name"]))
    ck("m2", "原包 appComponentFactory 存在", f_before["acf"] is not None, repr(f_before["acf"]))
    ck("m3", "补丁后 application@name 仍为壳入口", f_after["app_name"] == SHELL_APP,
       repr(f_after["app_name"]))
    ck("m4", "补丁后 appComponentFactory 仍保留", f_after["acf"] == SHELL_FACTORY,
       repr(f_after["acf"]))
    ck("m5", "补丁后 receiver 含 GuardBridge",
       BRIDGE_CLASS in f_after["receivers"], "%d 个 receiver, 末位=%s"
       % (len(f_after["receivers"]), f_after["receivers"][-1:]))
    ck("m6", "manifest 字节 %d -> %d，插入点 %d" % (len(man_raw), len(patched), meta["insert_at"]),
       len(patched) > len(man_raw), "+%d B" % (len(patched) - len(man_raw)))
    sa = f_after["service_attrs"].get(FG_CLASS, {})
    exp_v = sa.get((ANDROID_NS, "exported"), (None, None))[1]
    fst_v = sa.get((ANDROID_NS, "foregroundServiceType"), (None, None))[1]
    ck("m7", "补丁后含 service %s（exported=true, type=connectedDevice）" % FG_CLASS,
       FG_CLASS in f_after["services"] and exp_v == 0xFFFFFFFF and fst_v == FG_TYPE_CONNECTED_DEVICE,
       "services=%s exported=%s fgsType=%s" % (f_after["services"], exp_v,
                                               None if fst_v is None else hex(fst_v)))
    ck("m8", "三条前台服务/权限各恰好 1 条（原包 FG=%d 条，已有则不重复插）"
       % f_before["perms"].count(FG_PERM),
       all(f_after["perms"].count(p) == 1 for p in NEED_PERMS),
       "前=%s 后=%s 新增=%s" % ([f_before["perms"].count(p) for p in NEED_PERMS],
                                [f_after["perms"].count(p) for p in NEED_PERMS],
                                meta["perms_added"]))

    dex_bytes = open(a.dex, "rb").read()
    ck("d1", "新 dex 头部为 DEX 035~039", dex_bytes[:4] == b"dex\n" and
       dex_bytes[4:7].isdigit() and 35 <= int(dex_bytes[4:7]) <= 39, repr(dex_bytes[:8]))

    out = a.out
    tmp = out + ".part"
    if os.path.exists(tmp):
        os.remove(tmp)
    sig_dropped = []
    man_dt = None
    so_copied = []
    with open(a.official, "rb") as fs, open(tmp, "wb") as fo:
        zw = ZipWriter(fo)
        fso = open(a.so_src, "rb") if zso else None
        for info in infos:
            n = info.filename
            if is_sig_entry(n):
                sig_dropped.append(n)
                continue
            if n == "AndroidManifest.xml":
                man_dt = info.date_time
                zw.add_deflate(n, patched, info.date_time if man_dt else time.localtime()[:6])
                continue
            if n in so_set:
                # 用 mod 包的原始压缩流覆盖/搬入（libmarsxlog.so 属于覆盖，其余为新增）
                si = zso.getinfo(n)
                fso.seek(si.header_offset)
                s_hdr = fso.read(30)
                _s2, _v2, _f2, _m2, _t2, _d2, _c2, _cs2, _us2, snl, sel = \
                    struct.unpack("<IHHHHHIIIHH", s_hdr)
                if _s2 != 0x04034B50:
                    raise SystemExit("[fatal] mod local header 损坏: %s" % n)
                fso.seek(si.header_offset + 30 + snl + sel)
                sraw = fso.read(si.compress_size)
                if len(sraw) != si.compress_size:
                    raise SystemExit("[fatal] mod 数据截断: %s" % n)
                zw.add(n, sraw, si.compress_type, si.date_time, si.CRC, si.compress_size,
                       si.file_size, si.external_attr, si.internal_attr, si.create_system)
                so_copied.append(n)
                continue
            fs.seek(info.header_offset)
            hdr = fs.read(30)
            sig, _ver, _fl, _m, _t, _d, _crc, _csz, _usz, nlen, elen = \
                struct.unpack("<IHHHHHIIIHH", hdr)
            if sig != 0x04034B50:
                raise SystemExit("[fatal] local header 损坏: %s" % n)
            fs.seek(info.header_offset + 30 + nlen + elen)
            raw = fs.read(info.compress_size)
            if len(raw) != info.compress_size:
                raise SystemExit("[fatal] 数据截断: %s" % n)
            zw.add(n, raw, info.compress_type, info.date_time, info.CRC,
                   info.compress_size, info.file_size,
                   info.external_attr, info.internal_attr, info.create_system)
        # 官方原包没有的 so（fridagadget / bsh / hdex / lsplant / xdl / transmap*）
        for n in so_names:
            if n in zsrc.namelist():
                continue
            si = zso.getinfo(n)
            fso.seek(si.header_offset)
            s_hdr = fso.read(30)
            _s2, _v2, _f2, _m2, _t2, _d2, _c2, _cs2, _us2, snl, sel = \
                struct.unpack("<IHHHHHIIIHH", s_hdr)
            if _s2 != 0x04034B50:
                raise SystemExit("[fatal] mod local header 损坏: %s" % n)
            fso.seek(si.header_offset + 30 + snl + sel)
            sraw = fso.read(si.compress_size)
            if len(sraw) != si.compress_size:
                raise SystemExit("[fatal] mod 数据截断: %s" % n)
            zw.add(n, sraw, si.compress_type, si.date_time, si.CRC, si.compress_size,
                   si.file_size, si.external_attr, si.internal_attr, si.create_system)
            so_copied.append(n)
        if fso:
            fso.close()
        zw.add_deflate(new_dex, dex_bytes, man_dt or time.localtime()[:6])
        zw.close()
    os.replace(tmp, out)
    print("[build] %s %d B, 丢弃旧签名 %d 个: %s"
          % (out, os.path.getsize(out), len(sig_dropped), sig_dropped))

    # ---------------- 输出侧断言
    zn = zipfile.ZipFile(out)
    nn = zn.namelist()
    nd = [n for n in nn if n.startswith("classes") and n.endswith(".dex")]
    ck("z1", "输出 dex 槽位 = 原包 + 1", len(nd) == len(dex_slots) + 1, "%s" % nd)
    bad = []
    for n in names:
        if is_sig_entry(n) or n == "AndroidManifest.xml" or n in so_set:
            continue
        if n not in nn:
            bad.append(n + "(missing)")
        elif sha256_zip(zsrc, n) != sha256_zip(zn, n):
            bad.append(n)
    ck("z2", "原有条目内容 sha256 全部一致（不含 manifest/旧签名/被替换的 native 库）", not bad,
       "不一致 %d %s" % (len(bad), bad[:3]) if bad else "%d 条逐字节一致" % (len(names) - len(sig_dropped) - 1 - len(so_set)))
    ck("z3", "classes2.dex 内容与新 dex 一致", sha256_zip(zn, new_dex) ==
       hashlib.sha256(dex_bytes).hexdigest(), sha256_zip(zn, new_dex)[:16])
    ck("z4", "新 dex 数量 = 1 且编号连续", nd == sorted(nd, key=lambda s: len(s)) and new_dex in nd,
       "%s" % nd)
    fs_so = [n for n in nn if n == "lib/arm64-v8a/libDexHelper.so"]
    fb_so = [n for n in nn if n == "lib/arm64-v8a/libJniBtLib.so"]
    ck("z5", "壳 so 仍在包内", fs_so and fb_so, "%s %s" % (fs_so, fb_so))
    ck("z6", "输出 manifest 仍为壳入口 + 新 receiver",
       manifest_facts(zn.read("AndroidManifest.xml"))["receivers"].count(BRIDGE_CLASS) == 1,
       "%s" % manifest_facts(zn.read("AndroidManifest.xml"))["receivers"][-1:])
    fo = manifest_facts(zn.read("AndroidManifest.xml"))
    ck("z7", "输出 manifest service=1 且三条权限齐全",
       fo["services"].count(FG_CLASS) == 1 and all(fo["perms"].count(p) == 1 for p in NEED_PERMS),
       "services=%s perms=%s" % (fo["services"], [fo["perms"].count(p) for p in NEED_PERMS]))

    # ---------------- native 库断言
    miss = [n for n in so_names if n not in nn]
    ck("s1", "9 个 native 库全部在包内", not miss, "%d/%d %s" % (len(so_names) - len(miss), len(so_names), miss))
    diffsha = []
    for n in so_names:
        if n in nn and sha256_zip(zso, n) != sha256_zip(zn, n):
            diffsha.append(n)
    ck("s2", "native 库内容 sha256 与 mod 包一致", not diffsha and not miss,
       "不一致 %s" % diffsha[:3] if diffsha else "9/9 逐字节一致")
    key3 = ["lib/arm64-v8a/libmarsxlog.so", "lib/arm64-v8a/libfridagadget.so",
            "lib/arm64-v8a/libbsh.so"]
    ck("s3", "libmarsxlog 已被 mod 版覆盖（与官方版不同）",
       "lib/arm64-v8a/libmarsxlog.so" in nn and
       sha256_zip(zsrc, "lib/arm64-v8a/libmarsxlog.so") != sha256_zip(zn, "lib/arm64-v8a/libmarsxlog.so"),
       "official=%s out=%s" % (sha256_zip(zsrc, "lib/arm64-v8a/libmarsxlog.so")[:12],
                               sha256_zip(zn, "lib/arm64-v8a/libmarsxlog.so")[:12]))
    ck("s4", "marsxlog/fridagadget/bsh 三者同批到位", all(n in nn for n in key3),
       "%s" % [n.split("/")[-1] for n in key3 if n in nn])
    if zso:
        zso.close()
    zn.close()

    if a.report:
        with open(a.report, "w", encoding="utf-8") as f:
            f.write("official: %s\nout: %s\n" % (a.official, out))
            f.write("entries: in=%d out=%d dropped_sig=%d added=%s\n"
                    % (len(names), len(nn), len(sig_dropped), new_dex))
            f.write("manifest: %d -> %d bytes\n" % (len(man_raw), len(patched)))
            f.write("fails: %s\n" % FAILS)
        print("[report] %s" % a.report)

    print("[done] %.1fs, fails=%d" % (time.time() - t0, len(FAILS)))
    return 0 if not FAILS else 1


if __name__ == "__main__":
    sys.exit(main())
