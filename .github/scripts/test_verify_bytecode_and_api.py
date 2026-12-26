"""Unit tests for verify_bytecode_and_api.py (metadata decoding, internal-leak
rejection, nested public class detection, GMM assertion, and AAR classes.jar checks).
"""

from __future__ import annotations

import io
import json
import pathlib
import struct
import tempfile
import unittest
from unittest import mock
import zipfile

import verify_bytecode_and_api as verifier


def _encode_varint(value: int) -> bytes:
    out = bytearray()
    while True:
        chunk = value & 0x7F
        value >>= 7
        if value:
            out.append(chunk | 0x80)
        else:
            out.append(chunk)
            return bytes(out)


def _encode_mutf8(code_units: list[int]) -> bytes:
    out = bytearray()
    for u in code_units:
        if 0x0001 <= u <= 0x007F:
            out.append(u)
        elif u == 0x0000 or 0x0080 <= u <= 0x07FF:
            out.append(0xC0 | ((u >> 6) & 0x1F))
            out.append(0x80 | (u & 0x3F))
        else:
            out.append(0xE0 | ((u >> 12) & 0x0F))
            out.append(0x80 | ((u >> 6) & 0x3F))
            out.append(0x80 | (u & 0x3F))
    return bytes(out)


def _encode_d1_utf8(proto_bytes: bytes) -> list[int]:
    # UTF8_MODE_MARKER (0x0000) + raw bytes as code units 0..255
    return [0x0000, *proto_bytes]


def _encode_d1_8to7(proto_bytes: bytes) -> list[int]:
    if not proto_bytes:
        return []
    result_len = (len(proto_bytes) * 8 + 6) // 7
    out = [0] * result_len
    byte_idx = 0
    bit = 0
    for i in range(result_len - 1):
        if bit == 0:
            out[i] = proto_bytes[byte_idx] & 0x7F
            bit = 7
            continue
        first = (proto_bytes[byte_idx] & 0xFF) >> bit
        new_bit = (bit + 7) & 7
        byte_idx += 1
        second = (proto_bytes[byte_idx] & ((1 << new_bit) - 1)) << (8 - bit)
        out[i] = first + second
        bit = new_bit
    out[result_len - 1] = (proto_bytes[byte_idx] & 0xFF) >> bit
    return [((b + 1) & 0x7F) for b in out]


def _make_class_bytes(
    *,
    major_version: int = 55,
    access_flags: int = verifier.ACC_PUBLIC,
    kotlin_k: int | None = None,
    kotlin_d1_units: list[int] | None = None,
) -> bytes:
    """Build a minimal valid JVM .class binary with optional @kotlin.Metadata."""
    cp_entries: list[bytes] = []

    def add_utf8(raw: bytes) -> int:
        cp_entries.append(b"\x01" + struct.pack(">H", len(raw)) + raw)
        return len(cp_entries)

    def add_str(text: str) -> int:
        return add_utf8(text.encode("utf-8"))

    def add_int(value: int) -> int:
        cp_entries.append(b"\x03" + struct.pack(">i", value))
        return len(cp_entries)

    def add_class(name: str) -> int:
        name_idx = add_str(name)
        cp_entries.append(b"\x07" + struct.pack(">H", name_idx))
        return len(cp_entries)

    this_cls = add_class("test/Dummy")
    super_cls = add_class("java/lang/Object")

    attributes = bytearray()
    attr_count = 0
    if kotlin_k is not None:
        rva_name = add_str("RuntimeVisibleAnnotations")
        meta_desc = add_str("Lkotlin/Metadata;")
        k_name = add_str("k")
        k_val = add_int(kotlin_k)
        pairs = bytearray()
        num_pairs = 1
        pairs += struct.pack(">H", k_name) + b"I" + struct.pack(">H", k_val)
        if kotlin_d1_units is not None:
            d1_name = add_str("d1")
            d1_val = add_utf8(_encode_mutf8(kotlin_d1_units))
            num_pairs += 1
            pairs += struct.pack(">H", d1_name) + b"[" + struct.pack(">H", 1) + b"s" + struct.pack(">H", d1_val)
        anno_body = struct.pack(">HHH", 1, meta_desc, num_pairs) + pairs
        attributes += struct.pack(">HI", rva_name, len(anno_body)) + anno_body
        attr_count = 1

    out = bytearray()
    out += struct.pack(">IHHH", 0xCAFEBABE, 0, major_version, len(cp_entries) + 1)
    for entry in cp_entries:
        out += entry
    out += struct.pack(">HHHH", access_flags, this_cls, super_cls, 0)  # interfaces_count=0
    out += struct.pack(">HH", 0, 0)  # fields_count=0, methods_count=0
    out += struct.pack(">H", attr_count)
    out += attributes
    return bytes(out)


def _class_proto_bytes(visibility: int | None) -> bytes:
    # Empty StringTableTypes (length 0) followed by ProtoBuf.Class
    st = _encode_varint(0)
    if visibility is None:
        return st
    flags = visibility << 1
    return st + b"\x08" + _encode_varint(flags)


def _package_proto_bytes(*, fn_visibilities: list[int] = (), prop_visibilities: list[int] = ()) -> bytes:
    st = _encode_varint(0)
    pkg = bytearray()
    for vis in fn_visibilities:
        # Function: field 9 = flags
        fn_msg = _encode_varint((9 << 3) | 0) + _encode_varint(vis << 1)
        pkg += _encode_varint((3 << 3) | 2) + _encode_varint(len(fn_msg)) + fn_msg
    for vis in prop_visibilities:
        # Property: field 11 = flags
        prop_msg = _encode_varint((11 << 3) | 0) + _encode_varint((vis << 1) | 512)
        pkg += _encode_varint((4 << 3) | 2) + _encode_varint(len(prop_msg)) + prop_msg
    return st + bytes(pkg)


class VerifyBytecodeAndApiTests(unittest.TestCase):
    def test_kotlin_class_visibility_decoding_utf8_and_8to7(self):
        for encoder in (_encode_d1_utf8, _encode_d1_8to7):
            pub_cls = _make_class_bytes(kotlin_k=1, kotlin_d1_units=encoder(_class_proto_bytes(3)))
            int_cls = _make_class_bytes(kotlin_k=1, kotlin_d1_units=encoder(_class_proto_bytes(0)))
            default_cls = _make_class_bytes(kotlin_k=1, kotlin_d1_units=encoder(_class_proto_bytes(None)))

            self.assertEqual(verifier.read_class_metadata(pub_cls).visibility, 3)
            self.assertEqual(verifier.read_class_metadata(int_cls).visibility, 0)
            self.assertEqual(verifier.read_class_metadata(default_cls).visibility, 3)

    def test_kotlin_package_facade_visibility_decoding(self):
        internal_facade = _make_class_bytes(
            kotlin_k=2,
            kotlin_d1_units=_encode_d1_utf8(_package_proto_bytes(fn_visibilities=[0], prop_visibilities=[0])),
        )
        public_facade = _make_class_bytes(
            kotlin_k=2,
            kotlin_d1_units=_encode_d1_utf8(_package_proto_bytes(fn_visibilities=[0], prop_visibilities=[3])),
        )
        self.assertFalse(verifier.read_class_metadata(internal_facade).has_public_package_member)
        self.assertTrue(verifier.read_class_metadata(public_facade).has_public_package_member)

    def test_nested_class_filtering_preserves_deep_public_nested_classes(self):
        self.assertFalse(verifier.is_excluded_nested("me.manga.kira.Foo"))
        self.assertFalse(verifier.is_excluded_nested("me.manga.kira.Foo$Bar"))
        self.assertFalse(verifier.is_excluded_nested("me.manga.kira.Foo$Bar$Baz"))
        self.assertTrue(verifier.is_excluded_nested("me.manga.kira.Foo$Companion"))
        self.assertTrue(verifier.is_excluded_nested("me.manga.kira.Foo$Bar$Companion"))
        self.assertTrue(verifier.is_excluded_nested("me.manga.kira.Foo$$serializer"))
        self.assertTrue(verifier.is_excluded_nested("me.manga.kira.Foo$Bar$$serializer"))
        self.assertTrue(verifier.is_excluded_nested("me.manga.kira.Foo$1"))
        self.assertTrue(verifier.is_excluded_nested("me.manga.kira.Foo$bar$1"))
        self.assertTrue(verifier.is_excluded_nested("me.manga.kira.Foo$DefaultImpls"))
        self.assertTrue(verifier.is_excluded_nested("me.manga.kira.Foo$WhenMappings"))

    def test_effective_kotlin_visibility_respects_enclosing_internal_class(self):
        internal_outer = verifier.read_class_metadata(
            _make_class_bytes(kotlin_k=1, kotlin_d1_units=_encode_d1_utf8(_class_proto_bytes(0)))
        )
        public_inner = verifier.read_class_metadata(
            _make_class_bytes(kotlin_k=1, kotlin_d1_units=_encode_d1_utf8(_class_proto_bytes(3)))
        )
        meta = {
            "me.manga.kira.source.engine.internal.Extractor": internal_outer,
            "me.manga.kira.source.engine.internal.Extractor$ParsedBody": public_inner,
        }
        self.assertFalse(verifier.is_effectively_kotlin_public("me.manga.kira.source.engine.internal.Extractor", meta))
        self.assertFalse(
            verifier.is_effectively_kotlin_public("me.manga.kira.source.engine.internal.Extractor$ParsedBody", meta)
        )

    def _build_fixture_repo(
        self,
        root: pathlib.Path,
        *,
        include_gmm: bool = True,
        gmm_jvm_version: int = 11,
        aar_major: int = 55,
        extra_engine_classes: dict[str, bytes] | None = None,
    ) -> tuple[pathlib.Path, pathlib.Path]:
        repo = root / "repo"
        ci_root = root / "ci"
        (ci_root / "tmp").mkdir(parents=True)
        (ci_root / "diagnostics").mkdir(parents=True)
        (repo / "api").mkdir(parents=True)

        pub_bytes = _make_class_bytes(kotlin_k=1, kotlin_d1_units=_encode_d1_utf8(_class_proto_bytes(3)))
        int_bytes = _make_class_bytes(kotlin_k=1, kotlin_d1_units=_encode_d1_utf8(_class_proto_bytes(0)))
        aar_bytes = _make_class_bytes(
            major_version=aar_major,
            kotlin_k=1,
            kotlin_d1_units=_encode_d1_utf8(_class_proto_bytes(3)),
        )

        baseline = {
            "source-contract": [
                "me.manga.kira.source.contracts.Api",
                "me.manga.kira.source.contracts.Api$Outer$Inner",
            ],
            "source-engine": ["me.manga.kira.source.engine.Engine"],
            "source-testkit": ["me.manga.kira.sources.testkit.Kit"],
        }
        (repo / "api/public-api-classes.json").write_text(json.dumps(baseline), encoding="utf-8")

        module_classes = {
            "source-contract": {
                "me/manga/kira/source/contracts/Api.class": pub_bytes,
                "me/manga/kira/source/contracts/Api$Outer$Inner.class": pub_bytes,
                "me/manga/kira/source/contracts/Api$Companion.class": pub_bytes,
                "me/manga/kira/source/contracts/Api$$serializer.class": pub_bytes,
            },
            "source-engine": {
                "me/manga/kira/source/engine/Engine.class": pub_bytes,
                "me/manga/kira/source/engine/internal/Helper.class": int_bytes,
                "me/manga/kira/source/engine/internal/Helper$Nested.class": pub_bytes,
                **(extra_engine_classes or {}),
            },
            "source-testkit": {
                "me/manga/kira/sources/testkit/Kit.class": pub_bytes,
            },
        }

        for module in verifier.MODULES:
            libs = repo / module / "build/libs"
            libs.mkdir(parents=True)
            with zipfile.ZipFile(libs / f"{module}-jvm-0.2.7.jar", "w") as zf:
                for name, raw in module_classes[module].items():
                    zf.writestr(name, raw)

            if include_gmm:
                gmm_dir = repo / module / "build/publications/jvm"
                gmm_dir.mkdir(parents=True)
                gmm = {"variants": [{"name": "jvmApiElements", "attributes": {"org.gradle.jvm.version": gmm_jvm_version}}]}
                (gmm_dir / "module.json").write_text(json.dumps(gmm), encoding="utf-8")

            aar_dir = repo / module / "build/outputs/aar"
            aar_dir.mkdir(parents=True)
            classes_jar_buf = io.BytesIO()
            with zipfile.ZipFile(classes_jar_buf, "w") as cjf:
                cjf.writestr(f"me/manga/kira/{module.replace('-', '_')}/AndroidCls.class", aar_bytes)
            with zipfile.ZipFile(aar_dir / f"{module}-androidMain.aar", "w") as azf:
                azf.writestr("classes.jar", classes_jar_buf.getvalue())

        return repo, ci_root

    def _fake_javap(self, cmd: list[str], **kwargs):
        if cmd[:2] == ["javap", "-public"]:
            return mock.Mock(stdout="public class Dump {}\n", returncode=0)
        lines: list[str] = []
        for path_str in cmd[2:]:
            raw = pathlib.Path(path_str).read_bytes()
            meta = verifier.read_class_metadata(raw)
            lines.append(f"Classfile {path_str}")
            lines.append(f"  major version: {meta.major_version}")
            if (meta.access_flags & verifier.ACC_PUBLIC) != 0:
                lines.append("public final class Synthetic")
            else:
                lines.append("final class Synthetic")
            if meta.k is not None:
                lines.append("  kotlin.Metadata(")
                lines.append("    mv=[2,2,0]")
                lines.append("  )")
        return mock.Mock(stdout="\n".join(lines) + "\n", returncode=0)

    def test_verify_all_passes_clean_repo_with_deep_nested_and_internal_classes(self):
        with tempfile.TemporaryDirectory() as tmp:
            repo, ci_root = self._build_fixture_repo(pathlib.Path(tmp))
            with mock.patch.object(verifier.subprocess, "run", side_effect=self._fake_javap):
                verifier.verify_all(repo, ci_root)

    def test_verify_all_fails_when_gmm_is_missing_or_wrong_jvm_version(self):
        with tempfile.TemporaryDirectory() as tmp:
            repo, ci_root = self._build_fixture_repo(pathlib.Path(tmp) / "missing", include_gmm=False)
            with mock.patch.object(verifier.subprocess, "run", side_effect=self._fake_javap):
                with self.assertRaisesRegex(AssertionError, "Missing JVM Gradle Module Metadata"):
                    verifier.verify_all(repo, ci_root)

            repo2, ci_root2 = self._build_fixture_repo(pathlib.Path(tmp) / "wrong", gmm_jvm_version=17)
            with mock.patch.object(verifier.subprocess, "run", side_effect=self._fake_javap):
                with self.assertRaisesRegex(AssertionError, "org.gradle.jvm.version=11"):
                    verifier.verify_all(repo2, ci_root2)

    def test_verify_all_fails_on_aar_bytecode_above_java_11(self):
        with tempfile.TemporaryDirectory() as tmp:
            repo, ci_root = self._build_fixture_repo(pathlib.Path(tmp), aar_major=61)
            with mock.patch.object(verifier.subprocess, "run", side_effect=self._fake_javap):
                with self.assertRaisesRegex(AssertionError, "Android AAR bytecode major version exceeds 55"):
                    verifier.verify_all(repo, ci_root)

    def test_verify_all_fails_if_public_class_leaks_under_internal_package(self):
        pub_bytes = _make_class_bytes(kotlin_k=1, kotlin_d1_units=_encode_d1_utf8(_class_proto_bytes(3)))
        with tempfile.TemporaryDirectory() as tmp:
            repo, ci_root = self._build_fixture_repo(
                pathlib.Path(tmp),
                extra_engine_classes={"me/manga/kira/source/engine/internal/LeakedPublic.class": pub_bytes},
            )
            with mock.patch.object(verifier.subprocess, "run", side_effect=self._fake_javap):
                with self.assertRaisesRegex(AssertionError, "Public class\\(es\\) leaked under \\*\\.internal\\.\\*"):
                    verifier.verify_all(repo, ci_root)

    def test_verify_all_detects_unbaselined_deeply_nested_public_class(self):
        pub_bytes = _make_class_bytes(kotlin_k=1, kotlin_d1_units=_encode_d1_utf8(_class_proto_bytes(3)))
        with tempfile.TemporaryDirectory() as tmp:
            repo, ci_root = self._build_fixture_repo(
                pathlib.Path(tmp),
                extra_engine_classes={"me/manga/kira/source/engine/Engine$Outer$Sneaky.class": pub_bytes},
            )
            with mock.patch.object(verifier.subprocess, "run", side_effect=self._fake_javap):
                with self.assertRaisesRegex(AssertionError, "Engine\\$Outer\\$Sneaky"):
                    verifier.verify_all(repo, ci_root)


if __name__ == "__main__":
    unittest.main()
