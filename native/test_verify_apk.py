import importlib.util
import pathlib
import struct
import tempfile
import unittest
import zipfile

path = pathlib.Path(__file__).with_name("verify-apk.py")
spec = importlib.util.spec_from_file_location("networkcore_apk", path)
module = importlib.util.module_from_spec(spec)
spec.loader.exec_module(module)


def elf(abi, alignment=16384):
    cls, machine = module.ABIS[abi]
    data = bytearray(128)
    data[:6] = b"\x7fELF" + bytes([cls, 1])
    struct.pack_into("<H", data, 18, machine)
    if cls == 2:
        struct.pack_into("<Q", data, 32, 64)
        struct.pack_into("<HH", data, 54, 56, 1)
        struct.pack_into("<IIQQQQQQ", data, 64, 1, 5, 0, 0, 0, 0, 0, alignment)
    else:
        struct.pack_into("<I", data, 28, 64)
        struct.pack_into("<HH", data, 42, 32, 1)
        struct.pack_into("<IIIIIIII", data, 64, 1, 0, 0, 0, 0, 0, 5, alignment)
    return bytes(data)


class NetworkCoreApkTest(unittest.TestCase):
    def test_all_four_abis_both_libraries_and_alignment(self):
        with tempfile.TemporaryDirectory() as folder:
            apk_path = pathlib.Path(folder) / "valid.apk"
            with zipfile.ZipFile(apk_path, "w") as apk:
                for abi in module.ABIS:
                    for lib in module.LIBS:
                        apk.writestr(f"lib/{abi}/{lib}", elf(abi) + (module.SLIM_EXPORT if lib == "libn2k02_network_jni.so" else b""))
            module.verify_apk(apk_path)

    def test_reject_core_without_jni_export(self):
        with tempfile.TemporaryDirectory() as folder:
            apk_path = pathlib.Path(folder) / "invalid-updater.apk"
            with zipfile.ZipFile(apk_path, "w") as apk:
                for abi in module.ABIS:
                    for lib in module.LIBS:
                        apk.writestr(f"lib/{abi}/{lib}", elf(abi))
            with self.assertRaisesRegex(ValueError, "wrong lightweight NetworkCore native exports"):
                module.verify_apk(apk_path)

    def test_reject_full_engine_even_when_slim_export_present(self):
        with tempfile.TemporaryDirectory() as folder:
            apk_path = pathlib.Path(folder) / "full.apk"
            with zipfile.ZipFile(apk_path, "w") as apk:
                for abi in module.ABIS:
                    for lib in module.LIBS:
                        extra = module.SLIM_EXPORT + module.FULL_EXPORT if lib == "libn2k02_network_jni.so" else b""
                        apk.writestr(f"lib/{abi}/{lib}", elf(abi) + extra)
            with self.assertRaisesRegex(ValueError, "wrong lightweight NetworkCore native exports"):
                module.verify_apk(apk_path)

    def test_reject_incomplete(self):
        with tempfile.TemporaryDirectory() as folder:
            apk_path = pathlib.Path(folder) / "missing.apk"
            with zipfile.ZipFile(apk_path, "w") as apk:
                apk.writestr(f"lib/x86_64/{module.LIBS[0]}", elf("x86_64"))
            with self.assertRaises(ValueError):
                module.verify_apk(apk_path)

    def test_reject_misaligned_and_truncated(self):
        for abi in module.ABIS:
            with self.subTest(abi=abi):
                with self.assertRaises(ValueError):
                    module.verify_elf(elf(abi, alignment=4096), abi)
                with self.assertRaises(ValueError):
                    module.verify_elf(elf(abi)[:65], abi)

    def test_reject_wrong_machine(self):
        with self.assertRaises(ValueError):
            module.verify_elf(elf("x86_64"), "arm64-v8a")

    def test_reject_legacy_or_wrong_abi(self):
        for path in ("lib/invalid/libn2k02_updater_metadata.so", "lib/invalid/libn2k02_network_jni.so"):
            with self.subTest(path=path), tempfile.TemporaryDirectory() as folder:
                apk_path = pathlib.Path(folder) / "wrong.apk"
                with zipfile.ZipFile(apk_path, "w") as apk:
                    for abi in module.ABIS:
                        for lib in module.LIBS:
                            apk.writestr(f"lib/{abi}/{lib}", elf(abi) + (module.SLIM_EXPORT if lib == "libn2k02_network_jni.so" else b""))
                    apk.writestr(path, elf("x86_64"))
                with self.assertRaises(ValueError):
                    module.verify_apk(apk_path)
