#!/usr/bin/env python3
"""Verify PCL app and lightweight NetworkCore ABI entries and 16KB ELF alignment."""
import struct
import sys
import zipfile

ABIS = {"armeabi-v7a": (1, 40), "arm64-v8a": (2, 183), "x86": (1, 3), "x86_64": (2, 62)}
LIBS = ("libn2k02_app_native.so", "libn2k02_network_jni.so")
OLD_METADATA = "libn2k02_updater_metadata.so"
FULL_EXPORT = b"Java_dev_n2k02_networkcore_ArnePassiveNative_sampleNative\0"
SLIM_EXPORT = b"Java_dev_n2k02_networkcore_RustCore_validate\0"


def verify_elf(data, abi):
    cls, machine = ABIS[abi]
    if len(data) < 64 or data[:6] != b"\x7fELF" + bytes([cls, 1]):
        raise ValueError(f"{abi}: invalid ELF class or byte order")
    if struct.unpack_from("<H", data, 18)[0] != machine:
        raise ValueError(f"{abi}: wrong ELF machine")
    if cls == 2:
        phoff = struct.unpack_from("<Q", data, 32)[0]
        phentsize, phnum = struct.unpack_from("<HH", data, 54)
        fmt = "<IIQQQQQQ"
    else:
        phoff = struct.unpack_from("<I", data, 28)[0]
        phentsize, phnum = struct.unpack_from("<HH", data, 42)
        fmt = "<IIIIIIII"
    if (phentsize < struct.calcsize(fmt) or not phnum
            or phoff + phentsize * phnum > len(data)):
        raise ValueError(f"{abi}: invalid program headers")
    count = 0
    for index in range(phnum):
        values = struct.unpack_from(fmt, data, phoff + index * phentsize)
        if values[0] != 1:  # PT_LOAD
            continue
        count += 1
        off, va, align = (values[2], values[3], values[7]) if cls == 2 else (
            values[1], values[2], values[7])
        if align < 16384 or align & (align - 1) or off % align != va % align:
            raise ValueError(f"{abi}: PT_LOAD is not 16 KB aligned")
    if not count:
        raise ValueError(f"{abi}: no PT_LOAD segment")


def verify_apk(path):
    expected = {f"lib/{abi}/{lib}" for abi in ABIS for lib in LIBS}
    with zipfile.ZipFile(path) as apk:
        if any(n.rsplit("/", 1)[-1] == OLD_METADATA for n in apk.namelist()):
            raise ValueError("Obsolete updater metadata JNI packaged")
        entries = [n for n in apk.namelist() if n.rsplit("/", 1)[-1] in LIBS]
        if set(entries) != expected or len(entries) != len(expected):
            raise ValueError(f"Wrong PCL native JNI entries: {entries}")
        for abi in ABIS:
            for lib in LIBS:
                data = apk.read(f"lib/{abi}/{lib}")
                verify_elf(data, abi)
                if lib == "libn2k02_network_jni.so" and (FULL_EXPORT in data or SLIM_EXPORT not in data):
                    raise ValueError(f"{abi}: wrong lightweight NetworkCore native exports")
    print("PCL JNI: exact four ABIs for app and lightweight NetworkCore; all ELFs 16 KB aligned")


if __name__ == "__main__":
    verify_apk(sys.argv[1])
