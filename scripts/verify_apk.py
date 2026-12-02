#!/usr/bin/env python3
"""Structural check of the built APK.

Written after shipping a module the framework could not see: the three <meta-data>
elements had been placed next to <application> instead of inside it, so
ApplicationInfo.metaData was empty, the package installed normally, and the module
never appeared in the manager. Nothing in aapt2, apksigner or the install step
complains about that, so the check has to look at the compiled manifest itself.

Usage: verify_apk.py path/to/WeLatch.apk
"""
import struct
import sys
import zipfile

RES_STRING_POOL = 0x0001
RES_XML = 0x0003
RES_XML_START_ELEMENT = 0x0102
UTF8_FLAG = 1 << 8

TYPE_STRING = 0x03
TYPE_INT_DEC = 0x10
TYPE_INT_BOOLEAN = 0x12


def _string_pool(buf, off):
    header_size = struct.unpack_from("<H", buf, off + 2)[0]
    count, _styles, flags, strings_start, _styles_start = struct.unpack_from("<IIIII", buf, off + 8)
    utf8 = bool(flags & UTF8_FLAG)
    base = off + strings_start
    out = []
    for i in range(count):
        rel = struct.unpack_from("<I", buf, off + header_size + 4 * i)[0]
        p = base + rel
        if utf8:
            # Two lengths: utf16 units, then bytes. Each 1 or 2 bytes.
            def read_len(p):
                v = buf[p]
                p += 1
                if v & 0x80:
                    v = ((v & 0x7F) << 8) | buf[p]
                    p += 1
                return v, p

            _n16, p = read_len(p)
            n8, p = read_len(p)
            out.append(buf[p:p + n8].decode("utf-8", "replace"))
        else:
            n = struct.unpack_from("<H", buf, p)[0]
            p += 2
            if n & 0x8000:
                n = ((n & 0x7FFF) << 16) | struct.unpack_from("<H", buf, p)[0]
                p += 2
            out.append(buf[p:p + 2 * n].decode("utf-16-le", "replace"))
    return out


def parse_axml(buf):
    if struct.unpack_from("<H", buf, 0)[0] != RES_XML:
        raise ValueError("not a binary XML document")
    strings = []
    stack = []
    root = None
    pos = 8
    while pos + 8 <= len(buf):
        ctype, _hsize, csize = struct.unpack_from("<HHI", buf, pos)
        if csize <= 0:
            break
        if ctype == RES_STRING_POOL:
            strings = _string_pool(buf, pos)
        elif ctype == RES_XML_START_ELEMENT:
            name_idx = struct.unpack_from("<I", buf, pos + 20)[0]
            attr_start, attr_size, attr_count = struct.unpack_from("<HHH", buf, pos + 24)
            attrs = {}
            aoff = pos + 16 + attr_start
            for i in range(attr_count):
                p = aoff + i * attr_size
                _ns, aname, _raw, _size, _res0, dtype, data = struct.unpack_from("<IIIHBBI", buf, p)
                key = strings[aname] if aname < len(strings) else "?"
                if dtype == TYPE_STRING:
                    value = strings[data] if data < len(strings) else None
                elif dtype == TYPE_INT_BOOLEAN:
                    value = data != 0
                elif dtype == TYPE_INT_DEC:
                    value = data
                else:
                    value = data
                attrs[key] = value
            node = {"name": strings[name_idx], "attrs": attrs, "children": []}
            if stack:
                stack[-1]["children"].append(node)
            else:
                root = node
            stack.append(node)
        elif ctype == 0x0103:  # end element
            if stack:
                stack.pop()
        pos += csize
    return root


def child(node, name):
    for c in node["children"]:
        if c["name"] == name:
            return c
    return None


def main(path):
    z = zipfile.ZipFile(path)
    problems = []

    manifest = parse_axml(z.read("AndroidManifest.xml"))
    if manifest is None or manifest["name"] != "manifest":
        problems.append("AndroidManifest.xml has no <manifest> root")
        manifest = {"children": []}

    application = child(manifest, "application")
    if application is None:
        problems.append("<application> missing")
        meta = {}
    else:
        meta = {}
        for node in application["children"]:
            if node["name"] == "meta-data":
                meta[node["attrs"].get("name")] = node["attrs"].get("value")

    if meta.get("xposedmodule") not in (True, "true"):
        problems.append("xposedmodule meta-data is not inside <application> (ApplicationInfo.metaData would be empty)")
    if "xposedminversion" not in meta:
        problems.append("xposedminversion meta-data missing")
    if "xposedscope" not in meta:
        problems.append("xposedscope meta-data missing (the manager's recommended list stays empty)")
    stray = [c["name"] for c in manifest["children"] if c["name"] == "meta-data"]
    if stray:
        problems.append("meta-data declared at <manifest> level: " + str(stray))

    try:
        entry = z.read("assets/xposed_init").decode("utf-8").strip()
    except KeyError:
        problems.append("assets/xposed_init missing")
        entry = ""
    if entry:
        descriptor = "L" + entry.replace(".", "/") + ";"
        dex = z.read("classes.dex") if "classes.dex" in z.namelist() else b""
        if not dex:
            problems.append("classes.dex missing")
        elif descriptor.encode() not in dex:
            problems.append("entry class %s is not in classes.dex" % descriptor)

    if "META-INF/MANIFEST.MF" not in z.namelist():
        problems.append("apk is not signed (no META-INF/MANIFEST.MF)")

    print("module   : %s" % manifest["attrs"].get("package", "?"))
    print("entry    : %s" % entry)
    print("meta-data: %s" % ", ".join("%s=%s" % (k, v) for k, v in sorted(meta.items())))

    if problems:
        print("\nFAILED:")
        for p in problems:
            print("  - " + p)
        return 1
    print("\nOK")
    return 0


if __name__ == "__main__":
    sys.exit(main(sys.argv[1] if len(sys.argv) > 1 else "WeLatch.apk"))
