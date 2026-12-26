#!/usr/bin/env python3
"""Verify JVM JAR and Android AAR bytecode compatibility, Kotlin 2.2 metadata,
Gradle Module Metadata JVM 11 attributes, *.internal.* encapsulation, and the
committed public API class baseline across all three modules.
"""

from __future__ import annotations

from dataclasses import dataclass
import io
import json
import os
import pathlib
import re
import shutil
import struct
import subprocess
import sys
import zipfile


MAX_MV = (2, 2, 0)
MAX_MAJOR_VERSION = 55
MODULES = ("source-contract", "source-engine", "source-testkit")
EXCLUDED_NESTED = frozenset({"Companion", "DefaultImpls", "WhenMappings", "EntriesMappings"})

ACC_PUBLIC = 0x0001
ACC_SYNTHETIC = 0x1000
KOTLIN_VISIBILITY_PUBLIC = 3


@dataclass(frozen=True)
class ClassMetadataInfo:
    access_flags: int
    major_version: int
    k: int | None
    visibility: int | None
    has_public_package_member: bool


def _decode_mutf8_code_units(raw: bytes) -> list[int]:
    """Decode JVM Modified UTF-8 bytes into UTF-16 code units."""
    units: list[int] = []
    i = 0
    n = len(raw)
    while i < n:
        b0 = raw[i]
        if b0 < 0x80:
            units.append(b0)
            i += 1
        elif (b0 & 0xE0) == 0xC0:
            if i + 1 >= n:
                raise ValueError("Truncated 2-byte Modified UTF-8 sequence")
            b1 = raw[i + 1]
            units.append(((b0 & 0x1F) << 6) | (b1 & 0x3F))
            i += 2
        elif (b0 & 0xF0) == 0xE0:
            if i + 2 >= n:
                raise ValueError("Truncated 3-byte Modified UTF-8 sequence")
            b1 = raw[i + 1]
            b2 = raw[i + 2]
            units.append(((b0 & 0x0F) << 12) | ((b1 & 0x3F) << 6) | (b2 & 0x3F))
            i += 3
        else:
            raise ValueError(f"Unsupported Modified UTF-8 leading byte: {b0:#x}")
    return units


def _decode_mutf8_str(raw: bytes) -> str:
    return "".join(chr(u) for u in _decode_mutf8_code_units(raw))


def _decode_kotlin_d1(d1: list[list[int]]) -> bytes:
    """Decode Kotlin @Metadata(d1=...) string array per BitEncoding.decodeBytes."""
    if not d1:
        return b""
    chunks = [list(chunk) for chunk in d1]
    if chunks[0]:
        marker = chunks[0][0]
        if marker == 0x0000:
            chunks[0] = chunks[0][1:]
            return bytes((u & 0xFF) for chunk in chunks for u in chunk)
        if marker == 0xFFFF:
            chunks[0] = chunks[0][1:]
    data = [((u - 1) & 0x7F) for chunk in chunks for u in chunk]
    result_len = (7 * len(data)) // 8
    out = bytearray(result_len)
    byte_idx = 0
    bit = 0
    for i in range(result_len):
        first = (data[byte_idx] & 0xFF) >> bit
        byte_idx += 1
        second = (data[byte_idx] & ((1 << (bit + 1)) - 1)) << (7 - bit)
        out[i] = (first + second) & 0xFF
        if bit == 6:
            byte_idx += 1
            bit = 0
        else:
            bit += 1
    return bytes(out)


def _read_varint(buf: bytes, pos: int) -> tuple[int, int]:
    result = 0
    shift = 0
    while pos < len(buf):
        b = buf[pos]
        pos += 1
        result |= (b & 0x7F) << shift
        if (b & 0x80) == 0:
            return result, pos
        shift += 7
        if shift > 70:
            raise ValueError("Malformed protobuf varint")
    raise ValueError("Truncated protobuf varint")


def _iter_proto_fields(buf: bytes) -> list[tuple[int, int, int | bytes]]:
    fields: list[tuple[int, int, int | bytes]] = []
    pos = 0
    n = len(buf)
    while pos < n:
        tag, pos = _read_varint(buf, pos)
        field_num = tag >> 3
        wire_type = tag & 0x07
        if wire_type == 0:
            val, pos = _read_varint(buf, pos)
            fields.append((field_num, wire_type, val))
        elif wire_type == 1:
            if pos + 8 > n:
                raise ValueError("Truncated protobuf 64-bit field")
            pos += 8
        elif wire_type == 2:
            length, pos = _read_varint(buf, pos)
            if pos + length > n:
                raise ValueError("Truncated protobuf length-delimited field")
            fields.append((field_num, wire_type, buf[pos:pos + length]))
            pos += length
        elif wire_type == 5:
            if pos + 4 > n:
                raise ValueError("Truncated protobuf 32-bit field")
            pos += 4
        else:
            raise ValueError(f"Unsupported protobuf wire type: {wire_type}")
    return fields


def _extract_flags_visibility(msg: bytes, flags_field: int, default_flags: int, old_flags_field: int | None = None) -> int:
    flags: int | None = None
    old_flags: int | None = None
    for field_num, wire_type, value in _iter_proto_fields(msg):
        if wire_type == 0 and isinstance(value, int):
            if field_num == flags_field:
                flags = value
            elif old_flags_field is not None and field_num == old_flags_field:
                old_flags = value
    effective = flags if flags is not None else (old_flags if old_flags is not None else default_flags)
    return (effective >> 1) & 0x07


def _parse_kotlin_d1_visibility(k: int, d1: list[list[int]]) -> tuple[int | None, bool]:
    if k not in (1, 2, 5) or not d1:
        return None, False
    decoded = _decode_kotlin_d1(d1)
    if not decoded:
        return None, False
    st_len, pos = _read_varint(decoded, 0)
    if pos + st_len > len(decoded):
        raise ValueError("Truncated Kotlin metadata StringTableTypes prefix")
    payload = decoded[pos + st_len:]
    if k == 1:
        # ProtoBuf.Class: optional int32 flags = 1 [default = 6];
        vis = _extract_flags_visibility(payload, flags_field=1, default_flags=6)
        return vis, False
    # ProtoBuf.Package (k=2 file facade, k=5 multi-file part):
    # repeated Function function = 3; repeated Property property = 4; repeated TypeAlias type_alias = 5;
    for field_num, wire_type, value in _iter_proto_fields(payload):
        if wire_type != 2 or not isinstance(value, bytes):
            continue
        if field_num == 3:
            vis = _extract_flags_visibility(value, flags_field=9, default_flags=6, old_flags_field=1)
            if vis == KOTLIN_VISIBILITY_PUBLIC:
                return None, True
        elif field_num == 4:
            vis = _extract_flags_visibility(value, flags_field=11, default_flags=518, old_flags_field=1)
            if vis == KOTLIN_VISIBILITY_PUBLIC:
                return None, True
        elif field_num == 5:
            vis = _extract_flags_visibility(value, flags_field=1, default_flags=6)
            if vis == KOTLIN_VISIBILITY_PUBLIC:
                return None, True
    return None, False


def _skip_element_value(data: bytes, pos: int) -> int:
    tag = chr(data[pos])
    pos += 1
    if tag in "BCDFIJSZs":
        return pos + 2
    if tag == "e":
        return pos + 4
    if tag == "c":
        return pos + 2
    if tag == "@":
        return _skip_annotation(data, pos)
    if tag == "[":
        num_values = struct.unpack_from(">H", data, pos)[0]
        pos += 2
        for _ in range(num_values):
            pos = _skip_element_value(data, pos)
        return pos
    raise ValueError(f"Unknown annotation element_value tag: {tag!r}")


def _skip_annotation(data: bytes, pos: int) -> int:
    _, num_pairs = struct.unpack_from(">HH", data, pos)
    pos += 4
    for _ in range(num_pairs):
        pos += 2  # element_name_index
        pos = _skip_element_value(data, pos)
    return pos


def read_class_metadata(class_bytes: bytes) -> ClassMetadataInfo:
    """Parse JVM access flags, major version, and @kotlin.Metadata visibility directly from .class bytes."""
    if len(class_bytes) < 10 or struct.unpack_from(">I", class_bytes, 0)[0] != 0xCAFEBABE:
        raise ValueError("Invalid JVM classfile magic")
    _, major_version, cp_count = struct.unpack_from(">HHH", class_bytes, 4)
    pos = 10
    utf8_pool: dict[int, bytes] = {}
    int_pool: dict[int, int] = {}
    idx = 1
    while idx < cp_count:
        tag = class_bytes[pos]
        pos += 1
        if tag == 1:
            length = struct.unpack_from(">H", class_bytes, pos)[0]
            pos += 2
            utf8_pool[idx] = class_bytes[pos:pos + length]
            pos += length
        elif tag == 3:
            int_pool[idx] = struct.unpack_from(">i", class_bytes, pos)[0]
            pos += 4
        elif tag in (4, 9, 10, 11, 12, 17, 18):
            pos += 4
        elif tag in (5, 6):
            pos += 8
            idx += 1  # Long and Double occupy two constant pool slots
        elif tag in (7, 8, 16, 19, 20):
            pos += 2
        elif tag == 15:
            pos += 3
        else:
            raise ValueError(f"Unsupported constant pool tag {tag} at index {idx}")
        idx += 1

    access_flags, _, _, interfaces_count = struct.unpack_from(">HHHH", class_bytes, pos)
    pos += 8 + 2 * interfaces_count

    for _section in range(2):  # fields, then methods
        member_count = struct.unpack_from(">H", class_bytes, pos)[0]
        pos += 2
        for _ in range(member_count):
            pos += 6  # access_flags, name_index, descriptor_index
            attr_count = struct.unpack_from(">H", class_bytes, pos)[0]
            pos += 2
            for _ in range(attr_count):
                _, attr_len = struct.unpack_from(">HI", class_bytes, pos)
                pos += 6 + attr_len

    class_attr_count = struct.unpack_from(">H", class_bytes, pos)[0]
    pos += 2
    kotlin_k: int | None = None
    kotlin_d1: list[list[int]] = []
    for _ in range(class_attr_count):
        name_idx, attr_len = struct.unpack_from(">HI", class_bytes, pos)
        pos += 6
        attr_end = pos + attr_len
        attr_name = _decode_mutf8_str(utf8_pool[name_idx]) if name_idx in utf8_pool else ""
        if attr_name == "RuntimeVisibleAnnotations":
            num_annos = struct.unpack_from(">H", class_bytes, pos)[0]
            ap = pos + 2
            for _ in range(num_annos):
                type_idx, num_pairs = struct.unpack_from(">HH", class_bytes, ap)
                ap += 4
                type_desc = _decode_mutf8_str(utf8_pool[type_idx]) if type_idx in utf8_pool else ""
                if type_desc == "Lkotlin/Metadata;":
                    kotlin_k = 1  # @Metadata(k) defaults to 1 if omitted
                    for _ in range(num_pairs):
                        elem_name_idx = struct.unpack_from(">H", class_bytes, ap)[0]
                        ap += 2
                        elem_name = _decode_mutf8_str(utf8_pool[elem_name_idx]) if elem_name_idx in utf8_pool else ""
                        if elem_name == "k" and chr(class_bytes[ap]) == "I":
                            val_idx = struct.unpack_from(">H", class_bytes, ap + 1)[0]
                            kotlin_k = int_pool[val_idx]
                            ap += 3
                        elif elem_name == "d1" and chr(class_bytes[ap]) == "[":
                            arr_len = struct.unpack_from(">H", class_bytes, ap + 1)[0]
                            ap += 3
                            for _ in range(arr_len):
                                if chr(class_bytes[ap]) != "s":
                                    raise ValueError("Expected string element in @kotlin.Metadata.d1")
                                s_idx = struct.unpack_from(">H", class_bytes, ap + 1)[0]
                                kotlin_d1.append(_decode_mutf8_code_units(utf8_pool[s_idx]))
                                ap += 3
                        else:
                            ap = _skip_element_value(class_bytes, ap)
                else:
                    for _ in range(num_pairs):
                        ap += 2
                        ap = _skip_element_value(class_bytes, ap)
        pos = attr_end

    vis: int | None = None
    has_public_pkg = False
    if kotlin_k is not None:
        vis, has_public_pkg = _parse_kotlin_d1_visibility(kotlin_k, kotlin_d1)
    return ClassMetadataInfo(
        access_flags=access_flags,
        major_version=major_version,
        k=kotlin_k,
        visibility=vis,
        has_public_package_member=has_public_pkg,
    )


def is_internal_package(fqcn: str) -> bool:
    return ".internal." in fqcn or fqcn.startswith("internal.")


def is_excluded_nested(fqcn: str) -> bool:
    if "$" not in fqcn:
        return False
    nested_parts = fqcn.split("$")[1:]
    return any(part in EXCLUDED_NESTED or not part or part.isdigit() for part in nested_parts)


def is_effectively_kotlin_public(fqcn: str, metadata_by_fqcn: dict[str, ClassMetadataInfo]) -> bool:
    """Return True iff the class and every enclosing class in its $ chain are public in Kotlin
    (or raw JVM public without @kotlin.Metadata).
    """
    parts = fqcn.split("$")
    for depth in range(1, len(parts) + 1):
        prefix = "$".join(parts[:depth])
        meta = metadata_by_fqcn.get(prefix)
        if meta is None:
            continue
        if (meta.access_flags & ACC_PUBLIC) == 0 or (meta.access_flags & ACC_SYNTHETIC) != 0:
            return False
        if meta.k == 3:
            return False
        if meta.k == 1 and meta.visibility != KOTLIN_VISIBILITY_PUBLIC:
            return False
        if meta.k in (2, 5) and not meta.has_public_package_member:
            return False
    return True


def _extract_classes_from_jar(zf: zipfile.ZipFile, extract_dir: pathlib.Path) -> tuple[list[str], dict[str, str], dict[str, ClassMetadataInfo]]:
    class_files: list[str] = []
    class_path_to_fqcn: dict[str, str] = {}
    metadata_by_fqcn: dict[str, ClassMetadataInfo] = {}
    for entry in zf.namelist():
        if not entry.endswith(".class") or entry == "module-info.class" or entry.startswith("META-INF/"):
            continue
        parts = pathlib.PurePosixPath(entry).parts
        assert parts and not entry.startswith("/") and ".." not in parts, f"Unsafe JAR entry: {entry}"
        raw = zf.read(entry)
        dest = extract_dir.joinpath(*parts)
        dest.parent.mkdir(parents=True, exist_ok=True)
        dest.write_bytes(raw)
        dest_str = str(dest)
        fqcn = entry[:-len(".class")].replace("/", ".")
        class_files.append(dest_str)
        class_path_to_fqcn[dest_str] = fqcn
        metadata_by_fqcn[fqcn] = read_class_metadata(raw)
    return class_files, class_path_to_fqcn, metadata_by_fqcn


def _inspect_classes_with_javap(
    class_files: list[str],
    class_path_to_fqcn: dict[str, str],
) -> tuple[int, set[tuple[int, ...]], list[tuple[str, tuple[int, ...]]], int, set[int], list[tuple[str, int]], list[tuple[str, str]]]:
    checked = 0
    seen_versions: set[tuple[int, ...]] = set()
    violations: list[tuple[str, tuple[int, ...]]] = []
    major_checked = 0
    seen_major_versions: set[int] = set()
    major_violations: list[tuple[str, int]] = []
    jvm_public_classes: list[tuple[str, str]] = []

    for i in range(0, len(class_files), 100):
        batch = class_files[i:i + 100]
        proc = subprocess.run(
            ["javap", "-v", *batch],
            check=True,
            capture_output=True,
            text=True,
        )
        current_class: str | None = None
        in_metadata = False
        metadata_indent = ""
        saw_mv = False
        saw_major = False
        saw_class_decl = False
        for line in proc.stdout.splitlines():
            if line.startswith("Classfile "):
                if current_class is not None and not saw_major:
                    raise AssertionError(f"Missing bytecode major version in {current_class}")
                if in_metadata and not saw_mv:
                    raise AssertionError(f"kotlin.Metadata without mv in {current_class}")
                current_class = line.split("Classfile ", 1)[1].strip()
                in_metadata = False
                saw_mv = False
                saw_major = False
                saw_class_decl = False
                continue
            if current_class is not None and not saw_class_decl and not line.startswith(" "):
                if re.search(r"\b(class|interface|enum)\s+", line):
                    saw_class_decl = True
                    if line.startswith("public "):
                        fqcn = class_path_to_fqcn.get(current_class)
                        if fqcn:
                            jvm_public_classes.append((current_class, fqcn))
            if not saw_major and not in_metadata:
                major_match = re.match(r"^\s+major version:\s*(\d+)\s*$", line)
                if major_match:
                    major = int(major_match.group(1))
                    saw_major = True
                    major_checked += 1
                    seen_major_versions.add(major)
                    if major > MAX_MAJOR_VERSION:
                        major_violations.append((current_class or "", major))
                    continue
            meta_open = re.match(r"^(\s*)kotlin\.Metadata\(\s*$", line)
            if meta_open:
                in_metadata = True
                metadata_indent = meta_open.group(1)
                saw_mv = False
                continue
            if in_metadata:
                if re.match(r"^" + re.escape(metadata_indent) + r"\),?\s*$", line):
                    if not saw_mv:
                        raise AssertionError(f"kotlin.Metadata without mv in {current_class}")
                    in_metadata = False
                    continue
                mv_match = re.match(r"^\s+mv=\[\s*([0-9,\s]+?)\s*\],?\s*$", line)
                if mv_match:
                    mv = tuple(int(part.strip()) for part in mv_match.group(1).split(","))
                    assert len(mv) >= 2, f"Malformed mv={mv} in {current_class}"
                    saw_mv = True
                    checked += 1
                    seen_versions.add(mv)
                    if mv > MAX_MV:
                        violations.append((current_class or "", mv))
        if current_class is not None and not saw_major:
            raise AssertionError(f"Missing bytecode major version in {current_class}")
        if in_metadata and not saw_mv:
            raise AssertionError(f"Unterminated kotlin.Metadata without mv in {current_class}")

    return checked, seen_versions, violations, major_checked, seen_major_versions, major_violations, jvm_public_classes


def _find_android_aar(module_dir: pathlib.Path) -> pathlib.Path:
    outputs_dir = module_dir / "build/outputs/aar"
    aars = sorted(outputs_dir.glob("*.aar")) if outputs_dir.is_dir() else []
    if not aars:
        intermediates_dir = module_dir / "build/intermediates"
        if intermediates_dir.is_dir():
            aars = sorted(intermediates_dir.rglob("*.aar"))
    assert len(aars) == 1, f"Expected exactly 1 Android AAR for {module_dir.name}, found: {aars}"
    return aars[0]


def verify_all(repo_root: pathlib.Path, ci_root: pathlib.Path) -> None:
    expected_api = json.loads((repo_root / "api/public-api-classes.json").read_text(encoding="utf-8"))
    assert set(expected_api) == set(MODULES), (
        f"Unexpected modules in api/public-api-classes.json: {sorted(expected_api)}"
    )

    assert not ci_root.is_symlink() and (ci_root / "tmp").resolve(strict=True) == ci_root / "tmp"
    scratch = ci_root / "tmp/jvm-metadata-check"
    shutil.rmtree(scratch, ignore_errors=True)
    scratch.mkdir(mode=0o700)

    try:
        for module in MODULES:
            module_dir = repo_root / module
            libs_dir = module_dir / "build/libs"
            jars = sorted(
                p for p in libs_dir.glob(f"{module}-jvm-*.jar")
                if not p.name.endswith(("-sources.jar", "-javadoc.jar"))
            )
            assert len(jars) == 1, f"Expected exactly 1 JVM JAR for {module} in {libs_dir}, found: {jars}"
            jar_path = jars[0]

            extract_dir = scratch / module / "jvm"
            extract_dir.mkdir(parents=True, mode=0o700)
            with zipfile.ZipFile(jar_path, "r") as zf:
                class_files, class_path_to_fqcn, metadata_by_fqcn = _extract_classes_from_jar(zf, extract_dir)

            assert class_files, f"No .class files found in {jar_path}"

            (
                checked,
                seen_versions,
                violations,
                major_checked,
                seen_major_versions,
                major_violations,
                jvm_public_classes,
            ) = _inspect_classes_with_javap(class_files, class_path_to_fqcn)

            assert checked > 0, f"No @kotlin.Metadata annotations found in {jar_path}"
            assert not violations, f"Kotlin metadata version exceeds {MAX_MV} in {jar_path}: {violations}"
            assert major_checked == len(class_files), (
                f"Expected major version for all {len(class_files)} classes in {jar_path}, checked {major_checked}"
            )
            assert not major_violations, (
                f"JVM bytecode major version exceeds {MAX_MAJOR_VERSION} (Java 11) in {jar_path}: {major_violations}"
            )

            observed_public_classes: set[str] = set()
            public_class_paths: list[str] = []
            internal_public_violations: set[str] = set()
            for class_path, fqcn in jvm_public_classes:
                if is_excluded_nested(fqcn):
                    continue
                if not is_effectively_kotlin_public(fqcn, metadata_by_fqcn):
                    continue
                if is_internal_package(fqcn):
                    internal_public_violations.add(fqcn)
                else:
                    observed_public_classes.add(fqcn)
                    public_class_paths.append(class_path)

            assert not internal_public_violations, (
                f"Public class(es) leaked under *.internal.* in {jar_path}: {sorted(internal_public_violations)}"
            )

            expected_set = set(expected_api[module])
            assert observed_public_classes == expected_set, (
                f"Public API class surface drift in {module}: "
                f"added={sorted(observed_public_classes - expected_set)}, "
                f"removed={sorted(expected_set - observed_public_classes)}"
            )

            if public_class_paths:
                dump = subprocess.run(
                    ["javap", "-public", *sorted(public_class_paths)],
                    check=True,
                    capture_output=True,
                    text=True,
                )
                diag_dir = ci_root / "diagnostics"
                diag_dir.mkdir(parents=True, exist_ok=True)
                (diag_dir / f"public-api-{module}.txt").write_text(dump.stdout, encoding="utf-8")

            module_meta = module_dir / "build/publications/jvm/module.json"
            assert module_meta.is_file(), f"Missing JVM Gradle Module Metadata file: {module_meta}"
            gmm = json.loads(module_meta.read_text(encoding="utf-8"))
            jvm_versions = [
                v.get("attributes", {}).get("org.gradle.jvm.version")
                for v in gmm.get("variants", [])
                if "org.gradle.jvm.version" in v.get("attributes", {})
            ]
            assert jvm_versions and all(ver == 11 for ver in jvm_versions), (
                f"Expected org.gradle.jvm.version=11 in {module_meta}, found: {jvm_versions}"
            )

            aar_path = _find_android_aar(module_dir)
            aar_extract_dir = scratch / module / "aar"
            aar_extract_dir.mkdir(parents=True, mode=0o700)
            with zipfile.ZipFile(aar_path, "r") as aar_zf:
                assert "classes.jar" in aar_zf.namelist(), f"Missing classes.jar inside {aar_path}"
                classes_jar_bytes = aar_zf.read("classes.jar")
            with zipfile.ZipFile(io.BytesIO(classes_jar_bytes), "r") as classes_zf:
                aar_class_files, aar_path_to_fqcn, _ = _extract_classes_from_jar(classes_zf, aar_extract_dir)
            assert aar_class_files, f"No .class files found in {aar_path}!/classes.jar"
            (
                aar_mv_checked,
                aar_seen_mv,
                aar_mv_violations,
                aar_major_checked,
                aar_seen_majors,
                aar_major_violations,
                _,
            ) = _inspect_classes_with_javap(aar_class_files, aar_path_to_fqcn)
            assert aar_major_checked == len(aar_class_files), (
                f"Expected major version for all {len(aar_class_files)} classes in {aar_path}!/classes.jar, "
                f"checked {aar_major_checked}"
            )
            assert not aar_major_violations, (
                f"Android AAR bytecode major version exceeds {MAX_MAJOR_VERSION} (Java 11) in "
                f"{aar_path}!/classes.jar: {aar_major_violations}"
            )
            assert not aar_mv_violations, (
                f"Android AAR Kotlin metadata version exceeds {MAX_MV} in {aar_path}!/classes.jar: {aar_mv_violations}"
            )

            print(
                f"{jar_path}: verified {checked} @kotlin.Metadata annotations "
                f"across {len(class_files)} classes; mv={sorted(seen_versions)} <= {MAX_MV}; "
                f"major={sorted(seen_major_versions)} <= {MAX_MAJOR_VERSION}; "
                f"gmm org.gradle.jvm.version={jvm_versions}; "
                f"public API classes={len(observed_public_classes)} matched baseline; "
                f"{aar_path}!/classes.jar: verified {len(aar_class_files)} classes "
                f"(mv_count={aar_mv_checked}, mv={sorted(aar_seen_mv)} <= {MAX_MV}, "
                f"major={sorted(aar_seen_majors)} <= {MAX_MAJOR_VERSION})"
            )
    finally:
        shutil.rmtree(scratch, ignore_errors=True)


def main() -> int:
    repo_root = pathlib.Path.cwd()
    ci_root = pathlib.Path(os.environ["KIRA_CI_ROOT"])
    verify_all(repo_root, ci_root)
    return 0


if __name__ == "__main__":
    sys.exit(main())
