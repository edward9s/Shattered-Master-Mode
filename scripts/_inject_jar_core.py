#!/usr/bin/env python3
"""Inject SMM's compiled ModAnkh into an SPD-derived desktop JAR.

Usage:
    python scripts/inject_jar.py <source-smm.jar> <target.jar> [--out output.jar]

The source JAR is a compiled SMM desktop JAR containing ModAnkh.class.
The target JAR remains the base. The injector:
  * copies ModAnkh, the dedicated ModAnkhStore payload, the controlled
    ModDebug payload, supported feature families, and all controlled Mod item families;
  * adapts Item.setCurrent(Hero) when the target exposes the older
    curUser/curItem fields instead;
  * validates ModAnkh's executable SPD API references against the target JAR
    plus the injected ModAnkhStore payload;
  * patches Dungeon.init() immediately after HeroClass.initHero(Hero);
  * applies SMM's bracketed application name to Specification-Title;
  * preserves other target JAR entries byte-for-byte at the uncompressed data
    level and removes stale JAR signature/index metadata.

No source recompilation or whole-JAR decompilation/rebuild is performed.
Java 17+ is recommended. The helper uses the ASM bundled inside the JDK, so no
third-party Python or Java package is required.
"""
from __future__ import annotations

import argparse
import contextlib
import hashlib
import json
import os
import platform
import shutil
import stat
import subprocess
import sys
import tarfile
import tempfile
import urllib.error
import urllib.parse
import urllib.request
import zipfile
from pathlib import Path
from typing import Sequence

from _inject_app_name import AppNameError, smm_app_name

MOD_ANKH_ENTRY = "com/spd/mod/items/ModAnkh.class"
MOD_ANKH_STORE_PREFIX = "com/spd/mod/items/ModAnkhStore"
MOD_ANKH_STORE_ENTRY = "com/spd/mod/items/ModAnkhStore.class"
MOD_DEBUG_PREFIX = "com/spd/mod/mechanics/ModDebug"
MOD_DEBUG_ENTRY = "com/spd/mod/mechanics/ModDebug.class"
MOD_ASSASSINATE_PREFIX = "com/spd/mod/mechanics/ModAssassinate"
MOD_ASSASSINATE_ENTRY = "com/spd/mod/mechanics/ModAssassinate.class"
ASSASSIN_SUPPORT_PREFIXES = (
    "com/spd/mod/mechanics/ModBuffIconCompat",
    "com/spd/mod/mechanics/ModCombatCompat",
    "com/spd/mod/mechanics/ModForceHit",
    "com/spd/mod/mechanics/ModInstantKill",
    "com/spd/mod/journal/WndAssassinBuffInfo",
    "com/spd/mod/journal/WndForceHitInfo",
    "com/spd/mod/journal/WndInstantKillInfo",
    "com/spd/mod/journal/ModWindowCompat",
)
ASSASSIN_SUPPORT_ENTRIES = tuple(prefix + ".class" for prefix in ASSASSIN_SUPPORT_PREFIXES)
MOD_ASSASSIN_PREFIX = "com/spd/mod/mechanics/ModAssassin"
MOD_ASSASSIN_ENTRY = "com/spd/mod/mechanics/ModAssassin.class"
MOD_FLASH_PREFIX = "com/spd/mod/mechanics/ModFlash"
MOD_FLASH_ENTRY = "com/spd/mod/mechanics/ModFlash.class"
MOD_PARRY_RIPOSTE_PREFIX = "com/spd/mod/mechanics/ModParryRiposte"
MOD_PARRY_RIPOSTE_ENTRY = "com/spd/mod/mechanics/ModParryRiposte.class"
WND_PARRY_RIPOSTE_INFO_PREFIX = "com/spd/mod/journal/WndParryRiposteInfo"
WND_PARRY_RIPOSTE_INFO_ENTRY = "com/spd/mod/journal/WndParryRiposteInfo.class"
MOD_ENEMY_SURGE_PREFIX = "com/spd/mod/mechanics/ModEnemySurge"
MOD_ENEMY_SURGE_ENTRY = "com/spd/mod/mechanics/ModEnemySurge.class"
MOD_ENEMY_SURGE_INFO_OVERLAY_PREFIX = "com/spd/mod/journal/ModEnemySurgeInfoOverlay"
MOD_ENEMY_SURGE_INFO_OVERLAY_ENTRY = "com/spd/mod/journal/ModEnemySurgeInfoOverlay.class"
WND_ENEMY_SURGE_INFO_PREFIX = "com/spd/mod/journal/WndEnemySurgeInfo"
WND_ENEMY_SURGE_INFO_ENTRY = "com/spd/mod/journal/WndEnemySurgeInfo.class"
LOOT_PAYLOAD_PREFIXES = (
    "com/spd/mod/mechanics/ModLootBuff",
    "com/spd/mod/mechanics/ModLootStorage",
    "com/spd/mod/mechanics/ModLoot",
    "com/spd/mod/mechanics/ModItemKind",
    "com/spd/mod/mechanics/ModItemOrder",
    "com/spd/mod/journal/ModLootBuffOverlay",
    "com/spd/mod/items/WndModLoot",
    "com/spd/mod/items/ModReusable",
)
LOOT_PAYLOAD_ENTRIES = tuple(prefix + ".class" for prefix in LOOT_PAYLOAD_PREFIXES)
MOD_ITEM_CLASS_PREFIX = "com/spd/mod/items/Mod"
ITEM_HELPER_PREFIXES = (
    "com/spd/mod/mechanics/ModBlast",
    "com/spd/mod/mechanics/ModSight",
)
ITEM_HELPER_ENTRIES = tuple(prefix + ".class" for prefix in ITEM_HELPER_PREFIXES)
MOD_VALUE_SEARCH_PREFIX = "com/spd/mod/mechanics/ModValueSearch"
MOD_VALUE_SEARCH_ENTRY = "com/spd/mod/mechanics/ModValueSearch.class"
MOD_SAVE_TRANSFER_PREFIX = "com/spd/mod/mechanics/ModSaveTransfer"
MOD_SAVE_TRANSFER_ENTRY = "com/spd/mod/mechanics/ModSaveTransfer.class"
SOURCE_GAME_INTERNAL_ROOT = "com/shatteredpixel/shatteredpixeldungeon"
SOURCE_GAME_DOTTED_ROOT = "com.shatteredpixel.shatteredpixeldungeon"
DUNGEON_ENTRY = SOURCE_GAME_INTERNAL_ROOT + "/Dungeon.class"
CLASS_MAGIC = b"\xca\xfe\xba\xbe"


class InjectError(RuntimeError):
    pass


def log(message: str = "") -> None:
    print(message, flush=True)


def step(message: str) -> None:
    log(f"\n==> {message}")


def command_string(cmd: Sequence[object]) -> str:
    return subprocess.list2cmdline([str(x) for x in cmd])


def run(cmd: Sequence[object], *, capture: bool = False) -> str:
    cmd = [str(x) for x in cmd]
    log("$ " + command_string(cmd))
    result = subprocess.run(
        cmd,
        text=True,
        stdout=subprocess.PIPE if capture else None,
        stderr=subprocess.STDOUT if capture else None,
        check=False,
    )
    if result.returncode:
        output = result.stdout or ""
        raise InjectError(
            f"Command failed ({result.returncode}): {command_string(cmd)}"
            + (f"\n{output}" if output else "")
        )
    return result.stdout or ""


def sha256(path: Path) -> str:
    h = hashlib.sha256()
    with path.open("rb") as f:
        for chunk in iter(lambda: f.read(1024 * 1024), b""):
            h.update(chunk)
    return h.hexdigest()


def ensure_java() -> Path:
    # Preserve the existing preference order: JAVA_HOME first, then PATH.
    java_home = os.environ.get("JAVA_HOME")
    candidates: list[Path] = []
    if java_home:
        candidates.append(
            Path(java_home) / "bin" / ("java.exe" if os.name == "nt" else "java")
        )
    found = shutil.which("java")
    if found:
        candidates.append(Path(found))
    for candidate in candidates:
        if candidate.is_file():
            return candidate.resolve()

    cache = Path(
        os.environ.get(
            "SMM_INJECT_CACHE",
            Path.home() / ".cache" / "smm-apk-injector",
        )
    )
    cached = cache / "jdk"
    java_name = "java.exe" if os.name == "nt" else "java"

    if cached.exists():
        hit = next(
            (p for p in cached.rglob(java_name) if p.is_file()),
            None,
        )
        if hit is not None:
            if os.name != "nt":
                hit.chmod(hit.stat().st_mode | stat.S_IXUSR)
            return hit.resolve()

    system = platform.system().lower()
    if system == "windows":
        adoptium_os = "windows"
    elif system == "linux":
        adoptium_os = "linux"
    elif system == "darwin":
        adoptium_os = "mac"
    else:
        raise InjectError(f"Unsupported OS for portable JDK: {platform.system()}")

    machine = platform.machine().lower()
    if machine in {"x86_64", "amd64"}:
        arch = "x64"
    elif machine in {"aarch64", "arm64"}:
        arch = "aarch64"
    elif machine in {"x86", "i386", "i686"}:
        arch = "x86"
    else:
        raise InjectError(f"Unsupported CPU for portable JDK: {platform.machine()}")

    step("Downloading portable Temurin JDK 21")
    api_url = (
        "https://api.adoptium.net/v3/assets/latest/21/hotspot"
        f"?architecture={urllib.parse.quote(arch)}&image_type=jdk"
        f"&os={urllib.parse.quote(adoptium_os)}&vendor=eclipse"
    )
    request = urllib.request.Request(
        api_url, headers={"User-Agent": "SMM-ModAnkh-Jar-Injector/1"}
    )
    try:
        with urllib.request.urlopen(request, timeout=60) as response:
            data = json.load(response)
    except (OSError, urllib.error.URLError, json.JSONDecodeError) as exc:
        raise InjectError(f"Unable to locate portable JDK: {exc}") from exc

    if not isinstance(data, list) or not data:
        raise InjectError("Adoptium returned no JDK")
    package = data[0].get("binary", {}).get("package", {})
    link = package.get("link")
    name = package.get("name", "temurin-jdk")
    if not link:
        raise InjectError("Adoptium response has no JDK URL")

    cache.mkdir(parents=True, exist_ok=True)
    archive = cache / name
    part = archive.with_suffix(archive.suffix + ".part")
    request = urllib.request.Request(
        str(link), headers={"User-Agent": "SMM-ModAnkh-Jar-Injector/1"}
    )
    try:
        with urllib.request.urlopen(request, timeout=90) as response, part.open("wb") as out:
            shutil.copyfileobj(response, out)
    except (OSError, urllib.error.URLError) as exc:
        with contextlib.suppress(OSError):
            part.unlink()
        raise InjectError(f"Portable JDK download failed: {exc}") from exc
    part.replace(archive)

    shutil.rmtree(cached, ignore_errors=True)
    cached.mkdir(parents=True, exist_ok=True)
    if zipfile.is_zipfile(archive):
        with zipfile.ZipFile(archive) as zf:
            zf.extractall(cached)
    else:
        try:
            with tarfile.open(archive) as tf:
                root = cached.resolve()
                for member in tf.getmembers():
                    target = (cached / member.name).resolve()
                    if root != target and root not in target.parents:
                        raise InjectError(f"Unsafe JDK archive path: {member.name}")
                tf.extractall(cached)
        except tarfile.TarError as exc:
            raise InjectError(f"Unsupported JDK archive: {archive}") from exc

    hit = next(
        (p for p in cached.rglob(java_name) if p.is_file()),
        None,
    )
    if hit is None:
        raise InjectError("Downloaded JDK lacks java")
    if os.name != "nt":
        hit.chmod(hit.stat().st_mode | stat.S_IXUSR)
    return hit.resolve()


def validate_jar(path: Path, required: Sequence[str] = ()) -> None:
    if not zipfile.is_zipfile(path):
        raise InjectError(f"Not a valid JAR/ZIP file: {path}")
    with zipfile.ZipFile(path) as zf:
        bad = zf.testzip()
        if bad:
            raise InjectError(f"Corrupt JAR entry: {bad}")
        names = set(zf.namelist())
        for entry in required:
            if entry not in names:
                raise InjectError(f"JAR is missing required class: {entry}")
            if not zf.read(entry).startswith(CLASS_MAGIC):
                raise InjectError(f"Invalid class file: {entry}")


def detect_target_game_root(names: Sequence[str]) -> str:
    name_set = set(names)
    candidates: list[str] = []
    required = (
        "actors/hero/Hero.class",
        "actors/hero/HeroClass.class",
        "items/Item.class",
        "levels/Level.class",
        "scenes/GameScene.class",
    )
    suffix = "/Dungeon.class"
    for name in name_set:
        if not name.endswith(suffix):
            continue
        root = name[:-len(suffix)]
        if all(root + "/" + relative in name_set for relative in required):
            candidates.append(root)
    candidates = sorted(set(candidates))
    if len(candidates) != 1:
        raise InjectError(
            "Expected exactly one SPD-family game package root, found "
            + str(len(candidates))
            + (": " + ", ".join(candidates) if candidates else "")
        )
    return candidates[0]


def rebase_class_bytes(data: bytes, target_game_root: str) -> bytes:
    """Rebase package names in CONSTANT_Utf8 entries without decompiling the class."""

    if target_game_root == SOURCE_GAME_INTERNAL_ROOT:
        return data
    if not data.startswith(CLASS_MAGIC) or len(data) < 10:
        raise InjectError("Invalid class file while rebasing target package")

    source_internal = SOURCE_GAME_INTERNAL_ROOT.encode("ascii")
    target_internal = target_game_root.encode("ascii")
    source_dotted = SOURCE_GAME_DOTTED_ROOT.encode("ascii")
    target_dotted = target_game_root.replace("/", ".").encode("ascii")

    cp_count = int.from_bytes(data[8:10], "big")
    out = bytearray(data[:10])
    offset = 10
    index = 1

    fixed_sizes = {
        3: 4, 4: 4,
        7: 2, 8: 2, 16: 2, 19: 2, 20: 2,
        9: 4, 10: 4, 11: 4, 12: 4, 17: 4, 18: 4,
        15: 3,
    }

    while index < cp_count:
        if offset >= len(data):
            raise InjectError("Truncated class constant pool")
        tag = data[offset]
        out.append(tag)
        offset += 1

        if tag == 1:
            if offset + 2 > len(data):
                raise InjectError("Truncated CONSTANT_Utf8 length")
            length = int.from_bytes(data[offset:offset + 2], "big")
            offset += 2
            raw = data[offset:offset + length]
            if len(raw) != length:
                raise InjectError("Truncated CONSTANT_Utf8 value")
            offset += length
            rewritten = (
                raw.replace(source_internal, target_internal)
                .replace(source_dotted, target_dotted)
            )
            if len(rewritten) > 0xFFFF:
                raise InjectError("Rebased class UTF-8 constant is too long")
            out.extend(len(rewritten).to_bytes(2, "big"))
            out.extend(rewritten)
        elif tag in (5, 6):
            size = 8
            out.extend(data[offset:offset + size])
            offset += size
            index += 1
        else:
            size = fixed_sizes.get(tag)
            if size is None:
                raise InjectError(f"Unsupported class constant-pool tag: {tag}")
            out.extend(data[offset:offset + size])
            offset += size

        index += 1

    out.extend(data[offset:])
    return bytes(out)


def write_helper_payload_jar(path: Path, payload: dict[str, bytes]) -> None:
    with zipfile.ZipFile(path, "w", zipfile.ZIP_DEFLATED, allowZip64=True) as zf:
        for name in sorted(payload):
            zf.writestr(name, payload[name])


def clone_zipinfo(info: zipfile.ZipInfo, name: str | None = None) -> zipfile.ZipInfo:
    out = zipfile.ZipInfo(name or info.filename, date_time=info.date_time)
    out.compress_type = info.compress_type
    out.comment = info.comment
    out.extra = info.extra
    out.internal_attr = info.internal_attr
    out.external_attr = info.external_attr
    out.create_system = info.create_system
    out.flag_bits = info.flag_bits
    return out


def stale_meta_entry(name: str) -> bool:
    upper = name.upper()
    if upper == "META-INF/INDEX.LIST":
        return True
    if not upper.startswith("META-INF/"):
        return False
    leaf = upper.rsplit("/", 1)[-1]
    return leaf.startswith("SIG-") or leaf.endswith((".SF", ".RSA", ".DSA", ".EC"))


def patch_manifest_specification_title(data: bytes) -> tuple[bytes, str, str]:
    try:
        text = data.decode("utf-8")
    except UnicodeDecodeError as exc:
        raise InjectError("JAR manifest is not valid UTF-8") from exc

    newline = "\r\n" if "\r\n" in text else "\n"
    had_final_newline = text.endswith(("\r\n", "\n"))
    lines = text.splitlines()
    main_end = next((i for i, line in enumerate(lines) if line == ""), len(lines))

    matches: list[tuple[int, int, str]] = []
    i = 0
    while i < main_end:
        line = lines[i]
        if ":" not in line:
            i += 1
            continue
        key, value = line.split(":", 1)
        start = i
        logical = value.lstrip(" ")
        i += 1
        while i < main_end and lines[i].startswith(" "):
            logical += lines[i][1:]
            i += 1
        if key.lower() == "specification-title":
            matches.append((start, i, logical))

    if len(matches) != 1:
        raise InjectError(
            "Expected exactly one Specification-Title in JAR manifest, found "
            + str(len(matches))
        )

    start, end, old_title = matches[0]
    try:
        new_title = smm_app_name(old_title)
    except AppNameError as exc:
        raise InjectError(str(exc)) from exc

    lines[start:end] = [f"Specification-Title: {new_title}"]
    patched = newline.join(lines)
    if had_final_newline:
        patched += newline
    return patched.encode("utf-8"), old_title, new_title


def rebuild_jar(
    target: Path,
    patched_dungeon: Path,
    patched_modankh: Path,
    store_payload: dict[str, bytes],
    debug_payload: dict[str, bytes],
    output: Path,
    dungeon_entry: str = DUNGEON_ENTRY,
) -> None:
    dungeon_bytes = patched_dungeon.read_bytes()
    modankh_bytes = patched_modankh.read_bytes()
    if not dungeon_bytes.startswith(CLASS_MAGIC):
        raise InjectError("Patched Dungeon.class is invalid")
    if not modankh_bytes.startswith(CLASS_MAGIC):
        raise InjectError("Patched ModAnkh.class is invalid")
    if MOD_ANKH_STORE_ENTRY not in store_payload:
        raise InjectError("Donor JAR is missing com.spd.mod.items.ModAnkhStore")
    if MOD_DEBUG_ENTRY not in debug_payload:
        raise InjectError("Donor JAR is missing com.spd.mod.mechanics.ModDebug")
    if MOD_VALUE_SEARCH_ENTRY not in debug_payload:
        raise InjectError("Donor JAR is missing com.spd.mod.mechanics.ModValueSearch")
    for required in (
        MOD_ASSASSINATE_ENTRY,
        *ASSASSIN_SUPPORT_ENTRIES,
        MOD_ASSASSIN_ENTRY,
        MOD_FLASH_ENTRY,
        MOD_PARRY_RIPOSTE_ENTRY,
        WND_PARRY_RIPOSTE_INFO_ENTRY,
        MOD_ENEMY_SURGE_ENTRY,
        MOD_ENEMY_SURGE_INFO_OVERLAY_ENTRY,
        WND_ENEMY_SURGE_INFO_ENTRY,
        *LOOT_PAYLOAD_ENTRIES,
        *ITEM_HELPER_ENTRIES,
    ):
        if required not in debug_payload:
            raise InjectError(f"Donor JAR is missing required debug payload class: {required}")
    for name, data in store_payload.items():
        if not data.startswith(CLASS_MAGIC):
            raise InjectError(f"Invalid ModAnkhStore payload class: {name}")
    for name, data in debug_payload.items():
        if not data.startswith(CLASS_MAGIC):
            raise InjectError(f"Invalid debug payload class: {name}")

    with zipfile.ZipFile(target, "r") as zin:
        names = zin.namelist()
        if dungeon_entry not in names:
            raise InjectError(f"Target JAR has no {dungeon_entry}")
        if MOD_ANKH_ENTRY in names:
            raise InjectError("Target JAR already contains ModAnkh; refusing a second injection")

        injected_names = set(store_payload)
        injected_names.update(debug_payload)
        collisions = sorted(name for name in injected_names if name in names)
        if collisions:
            raise InjectError(
                "Target JAR already contains injected payload classes: "
                + ", ".join(collisions)
            )

        dungeon_count = sum(1 for name in names if name == dungeon_entry)
        if dungeon_count != 1:
            raise InjectError(f"Expected one Dungeon.class entry, found {dungeon_count}")

        dungeon_info = next(
            info for info in zin.infolist()
            if info.filename == dungeon_entry
        )

        manifest_entries = [
            info.filename
            for info in zin.infolist()
            if info.filename.upper() == "META-INF/MANIFEST.MF"
        ]
        if len(manifest_entries) != 1:
            raise InjectError(
                "Expected exactly one META-INF/MANIFEST.MF, found "
                + str(len(manifest_entries))
            )
        manifest_name = manifest_entries[0]
        patched_manifest, old_title, new_title = patch_manifest_specification_title(
            zin.read(manifest_name)
        )
        log(f"Application title: {old_title} -> {new_title}")

        with zipfile.ZipFile(output, "w", allowZip64=True) as zout:
            for info in zin.infolist():
                name = info.filename
                if stale_meta_entry(name):
                    continue
                if name == dungeon_entry:
                    data = dungeon_bytes
                elif name == manifest_name:
                    data = patched_manifest
                else:
                    data = zin.read(name)
                zout.writestr(clone_zipinfo(info), data)

            zout.writestr(
                clone_zipinfo(dungeon_info, MOD_ANKH_ENTRY),
                modankh_bytes,
            )
            for name in sorted(store_payload):
                zout.writestr(
                    clone_zipinfo(dungeon_info, name),
                    store_payload[name],
                )
            for name in sorted(debug_payload):
                zout.writestr(
                    clone_zipinfo(dungeon_info, name),
                    debug_payload[name],
                )


JAVA_HELPER = r'''
import java.io.*;
import java.nio.file.*;
import java.util.*;
import java.util.jar.*;
import jdk.internal.org.objectweb.asm.*;

public class JarInjectorHelper {
    static final int API = Opcodes.ASM8;

    static final String MOD_ANKH = "com/spd/mod/items/ModAnkh";
    static final String MOD_ANKH_STORE = "com/spd/mod/items/ModAnkhStore";
    static final String MOD_ANKH_STORE_PREFIX = MOD_ANKH_STORE + "$";
    static final String MOD_DEBUG_PREFIX = "com/spd/mod/mechanics/ModDebug";
    static final String DUNGEON = "com/shatteredpixel/shatteredpixeldungeon/Dungeon";
    static final String HERO_CLASS = "com/shatteredpixel/shatteredpixeldungeon/actors/hero/HeroClass";
    static final String HERO = "com/shatteredpixel/shatteredpixeldungeon/actors/hero/Hero";
    static final String ITEM = "com/shatteredpixel/shatteredpixeldungeon/items/Item";
    static final String ANKH = "com/shatteredpixel/shatteredpixeldungeon/items/Ankh";
    static final String BUFF = "com/shatteredpixel/shatteredpixeldungeon/actors/buffs/Buff";
    static final String CHAR = "com/shatteredpixel/shatteredpixeldungeon/actors/Char";
    static final String AFFECT_DESC = "(L" + CHAR + ";Ljava/lang/Class;)L" + BUFF + ";";
    static final String HERO_DESC = "L" + HERO + ";";
    static final String ITEM_DESC = "L" + ITEM + ";";
    static final String SET_CURRENT_DESC = "(" + HERO_DESC + ")V";

    static class MemberInfo {
        final String owner;
        final int access;
        MemberInfo(String owner, int access) {
            this.owner = owner;
            this.access = access;
        }
    }

    static class ClassInfo {
        String name;
        String superName;
        int access;
        final List<String> interfaces = new ArrayList<>();
        final Map<String, Integer> methods = new HashMap<>();
        final Map<String, Integer> fields = new HashMap<>();
    }

    static final Map<String, ClassInfo> classes = new HashMap<>();
    static final LinkedHashSet<String> errors = new LinkedHashSet<>();

    static String key(String name, String desc) {
        return name + "\u0000" + desc;
    }

    static boolean isJdk(String name) {
        return name.startsWith("java/") || name.startsWith("javax/")
                || name.startsWith("jdk/") || name.startsWith("sun/")
                || name.startsWith("org/w3c/") || name.startsWith("org/xml/");
    }

    static boolean isStoreClass(String name) {
        return MOD_ANKH_STORE.equals(name) || name.startsWith(MOD_ANKH_STORE_PREFIX);
    }

    static String packageName(String name) {
        int slash = name.lastIndexOf('/');
        return slash < 0 ? "" : name.substring(0, slash);
    }

    static ClassInfo parseClass(byte[] bytes) {
        ClassInfo info = new ClassInfo();
        ClassReader reader = new ClassReader(bytes);
        reader.accept(new ClassVisitor(API) {
            @Override
            public void visit(int version, int access, String name, String signature,
                              String superName, String[] interfaces) {
                info.name = name;
                info.superName = superName;
                info.access = access;
                if (interfaces != null) info.interfaces.addAll(Arrays.asList(interfaces));
            }

            @Override
            public FieldVisitor visitField(int access, String name, String desc,
                                           String signature, Object value) {
                info.fields.put(key(name, desc), access);
                return null;
            }

            @Override
            public MethodVisitor visitMethod(int access, String name, String desc,
                                             String signature, String[] exceptions) {
                info.methods.put(key(name, desc), access);
                return null;
            }
        }, ClassReader.SKIP_CODE | ClassReader.SKIP_DEBUG | ClassReader.SKIP_FRAMES);
        return info;
    }

    static void loadTargetClasses(Path jarPath) throws IOException {
        try (JarFile jar = new JarFile(jarPath.toFile())) {
            Enumeration<JarEntry> entries = jar.entries();
            while (entries.hasMoreElements()) {
                JarEntry entry = entries.nextElement();
                if (entry.isDirectory() || !entry.getName().endsWith(".class")) continue;
                try (InputStream in = jar.getInputStream(entry)) {
                    byte[] bytes = in.readAllBytes();
                    ClassInfo info = parseClass(bytes);
                    classes.putIfAbsent(info.name, info);
                }
            }
        }
    }

    static int loadDonorStoreClasses(Path jarPath) throws IOException {
        int count = 0;
        try (JarFile jar = new JarFile(jarPath.toFile())) {
            Enumeration<JarEntry> entries = jar.entries();
            while (entries.hasMoreElements()) {
                JarEntry entry = entries.nextElement();
                if (entry.isDirectory() || !entry.getName().endsWith(".class")) continue;
                String entryName = entry.getName();
                String internalName = entryName.substring(0, entryName.length() - ".class".length());
                if (!isStoreClass(internalName)) continue;
                try (InputStream in = jar.getInputStream(entry)) {
                    byte[] bytes = in.readAllBytes();
                    ClassInfo info = parseClass(bytes);
                    classes.put(info.name, info);
                    count++;
                }
            }
        }
        if (!classes.containsKey(MOD_ANKH_STORE)) {
            throw new IllegalStateException("Donor JAR has no ModAnkhStore class");
        }
        return count;
    }

    static byte[] readJarEntry(Path jarPath, String entryName) throws IOException {
        try (JarFile jar = new JarFile(jarPath.toFile())) {
            JarEntry entry = jar.getJarEntry(entryName);
            if (entry == null) throw new IOException("Missing JAR entry: " + entryName);
            try (InputStream in = jar.getInputStream(entry)) {
                return in.readAllBytes();
            }
        }
    }

    static MemberInfo resolveMethod(String owner, String name, String desc) {
        return resolveMethod(owner, name, desc, new HashSet<>());
    }

    static MemberInfo resolveMethod(String owner, String name, String desc, Set<String> seen) {
        if (!seen.add(owner)) return null;
        ClassInfo info = classes.get(owner);
        if (info == null) return null;
        Integer access = info.methods.get(key(name, desc));
        if (access != null) return new MemberInfo(owner, access);
        if ("<init>".equals(name)) return null;
        if (info.superName != null) {
            MemberInfo hit = resolveMethod(info.superName, name, desc, seen);
            if (hit != null) return hit;
        }
        for (String iface : info.interfaces) {
            MemberInfo hit = resolveMethod(iface, name, desc, seen);
            if (hit != null) return hit;
        }
        return null;
    }

    static MemberInfo resolveField(String owner, String name, String desc) {
        return resolveField(owner, name, desc, new HashSet<>());
    }

    static MemberInfo resolveField(String owner, String name, String desc, Set<String> seen) {
        if (!seen.add(owner)) return null;
        ClassInfo info = classes.get(owner);
        if (info == null) return null;
        Integer access = info.fields.get(key(name, desc));
        if (access != null) return new MemberInfo(owner, access);
        for (String iface : info.interfaces) {
            MemberInfo hit = resolveField(iface, name, desc, seen);
            if (hit != null) return hit;
        }
        if (info.superName != null) {
            MemberInfo hit = resolveField(info.superName, name, desc, seen);
            if (hit != null) return hit;
        }
        return null;
    }

    static boolean isSubclass(String child, String parent) {
        if (child.equals(parent)) return true;
        Set<String> seen = new HashSet<>();
        ArrayDeque<String> queue = new ArrayDeque<>();
        queue.add(child);
        while (!queue.isEmpty()) {
            String name = queue.removeFirst();
            if (!seen.add(name)) continue;
            ClassInfo info = classes.get(name);
            if (info == null) continue;
            if (parent.equals(info.superName)) return true;
            if (info.superName != null) queue.add(info.superName);
            for (String iface : info.interfaces) {
                if (parent.equals(iface)) return true;
                queue.add(iface);
            }
        }
        return false;
    }

    static boolean memberAccessible(String from, MemberInfo member) {
        int access = member.access;
        if ((access & Opcodes.ACC_PUBLIC) != 0) return true;
        if ((access & Opcodes.ACC_PRIVATE) != 0) return from.equals(member.owner);
        if ((access & Opcodes.ACC_PROTECTED) != 0) {
            return packageName(from).equals(packageName(member.owner)) || isSubclass(from, member.owner);
        }
        return packageName(from).equals(packageName(member.owner));
    }

    static void requireFallbackField(String name, String desc) {
        MemberInfo member = resolveField(ITEM, name, desc);
        if (member == null) {
            throw new IllegalStateException("Target lacks fallback field Item." + name + ":" + desc);
        }
        if ((member.access & Opcodes.ACC_STATIC) == 0) {
            throw new IllegalStateException("Fallback field Item." + name + " is not static");
        }
        if (!memberAccessible(MOD_ANKH, member)) {
            throw new IllegalStateException("Fallback field Item." + name + " is not accessible to ModAnkh");
        }
    }

    static byte[] adaptModAnkh(byte[] donorBytes) {
        MemberInfo setCurrent = resolveMethod(ITEM, "setCurrent", SET_CURRENT_DESC);
        if (setCurrent != null && memberAccessible(MOD_ANKH, setCurrent)) {
            System.out.println("ModAnkh adaptation: Item.setCurrent(Hero) available");
            return donorBytes;
        }

        requireFallbackField("curUser", HERO_DESC);
        requireFallbackField("curItem", ITEM_DESC);

        ClassReader reader = new ClassReader(donorBytes);
        ClassWriter writer = new ClassWriter(0);
        final int[] patched = {0};
        ClassVisitor visitor = new ClassVisitor(API, writer) {
            @Override
            public MethodVisitor visitMethod(int access, String name, String desc,
                                             String signature, String[] exceptions) {
                MethodVisitor base = super.visitMethod(access, name, desc, signature, exceptions);
                return new MethodVisitor(API, base) {
                    @Override
                    public void visitMethodInsn(int opcode, String owner, String methodName,
                                                String methodDesc, boolean isInterface) {
                        boolean setCurrentCall = "setCurrent".equals(methodName)
                                && SET_CURRENT_DESC.equals(methodDesc)
                                && (ITEM.equals(owner) || ANKH.equals(owner) || MOD_ANKH.equals(owner));
                        if (setCurrentCall) {
                            super.visitFieldInsn(Opcodes.PUTSTATIC, ITEM, "curUser", HERO_DESC);
                            super.visitFieldInsn(Opcodes.PUTSTATIC, ITEM, "curItem", ITEM_DESC);
                            patched[0]++;
                            return;
                        }
                        super.visitMethodInsn(opcode, owner, methodName, methodDesc, isInterface);
                    }
                };
            }
        };
        reader.accept(visitor, 0);
        if (patched[0] != 2) {
            throw new IllegalStateException(
                    "Expected two ModAnkh setCurrent(Hero) calls, found " + patched[0]);
        }
        System.out.println("ModAnkh adaptation: replaced Item.setCurrent(Hero) via curUser/curItem");
        return writer.toByteArray();
    }

    static void checkClass(String name, String context) {
        if (name == null || name.equals(MOD_ANKH)
                || name.startsWith(MOD_DEBUG_PREFIX) || isJdk(name)) return;
        ClassInfo info = classes.get(name);
        if (info == null) {
            errors.add(context + ": missing class " + name);
            return;
        }
        if ((info.access & Opcodes.ACC_PUBLIC) == 0
                && !packageName(MOD_ANKH).equals(packageName(name))) {
            errors.add(context + ": class is not public " + name);
        }
    }

    static void checkType(Type type, String context) {
        if (type == null) return;
        while (type.getSort() == Type.ARRAY) type = type.getElementType();
        if (type.getSort() == Type.OBJECT) checkClass(type.getInternalName(), context);
    }

    static void checkDescriptor(String desc, String context) {
        if (desc.startsWith("(")) {
            for (Type type : Type.getArgumentTypes(desc)) checkType(type, context);
            checkType(Type.getReturnType(desc), context);
        } else {
            checkType(Type.getType(desc), context);
        }
    }

    static void validateModAnkh(byte[] bytes) {
        errors.clear();
        ClassInfo own = parseClass(bytes);
        if (!MOD_ANKH.equals(own.name)) {
            throw new IllegalStateException("Donor class is not " + MOD_ANKH + ": " + own.name);
        }
        classes.put(MOD_ANKH, own);

        checkClass(own.superName, "ModAnkh superclass");
        for (String iface : own.interfaces) checkClass(iface, "ModAnkh interface");
        for (String descKey : own.fields.keySet()) {
            String desc = descKey.substring(descKey.indexOf('\u0000') + 1);
            checkDescriptor(desc, "ModAnkh field descriptor");
        }
        for (String descKey : own.methods.keySet()) {
            String desc = descKey.substring(descKey.indexOf('\u0000') + 1);
            checkDescriptor(desc, "ModAnkh method descriptor");
        }

        ClassReader reader = new ClassReader(bytes);
        reader.accept(new ClassVisitor(API) {
            @Override
            public MethodVisitor visitMethod(int access, String methodName, String methodDesc,
                                             String signature, String[] exceptions) {
                return new MethodVisitor(API) {
                    @Override
                    public void visitTypeInsn(int opcode, String type) {
                        if (type.startsWith("[")) checkType(Type.getType(type), methodName);
                        else checkClass(type, methodName);
                    }

                    @Override
                    public void visitFieldInsn(int opcode, String owner, String name, String desc) {
                        checkClass(owner, methodName + ": field owner");
                        checkDescriptor(desc, methodName + ": field descriptor");
                        if (isJdk(owner) || owner.startsWith(MOD_DEBUG_PREFIX)) return;
                        MemberInfo member = resolveField(owner, name, desc);
                        if (member == null) {
                            errors.add(methodName + ": missing field " + owner + "." + name + ":" + desc);
                            return;
                        }
                        boolean staticInsn = opcode == Opcodes.GETSTATIC || opcode == Opcodes.PUTSTATIC;
                        boolean staticField = (member.access & Opcodes.ACC_STATIC) != 0;
                        if (staticInsn != staticField) {
                            errors.add(methodName + ": static/instance field mismatch " + owner + "." + name + ":" + desc);
                        }
                        if (!memberAccessible(MOD_ANKH, member)) {
                            errors.add(methodName + ": inaccessible field " + member.owner + "." + name + ":" + desc);
                        }
                    }

                    @Override
                    public void visitMethodInsn(int opcode, String owner, String name,
                                                String desc, boolean isInterface) {
                        checkClass(owner, methodName + ": method owner");
                        checkDescriptor(desc, methodName + ": method descriptor");
                        if (isJdk(owner) || owner.startsWith(MOD_DEBUG_PREFIX)) return;
                        MemberInfo member = resolveMethod(owner, name, desc);
                        if (member == null) {
                            errors.add(methodName + ": missing method " + owner + "." + name + desc);
                            return;
                        }
                        boolean staticInsn = opcode == Opcodes.INVOKESTATIC;
                        boolean staticMethod = (member.access & Opcodes.ACC_STATIC) != 0;
                        if (staticInsn != staticMethod) {
                            errors.add(methodName + ": static/instance method mismatch " + owner + "." + name + desc);
                        }
                        if (!memberAccessible(MOD_ANKH, member)) {
                            errors.add(methodName + ": inaccessible method " + member.owner + "." + name + desc);
                        }
                        if (opcode == Opcodes.INVOKEINTERFACE) {
                            ClassInfo ownerInfo = classes.get(owner);
                            if (ownerInfo != null && (ownerInfo.access & Opcodes.ACC_INTERFACE) == 0) {
                                errors.add(methodName + ": invokeinterface owner is not interface " + owner);
                            }
                        }
                    }

                    @Override
                    public void visitLdcInsn(Object value) {
                        if (value instanceof Type) checkType((Type) value, methodName + ": ldc type");
                    }

                    @Override
                    public void visitMultiANewArrayInsn(String desc, int dims) {
                        checkType(Type.getType(desc), methodName + ": multianewarray");
                    }

                    @Override
                    public void visitTryCatchBlock(Label start, Label end, Label handler, String type) {
                        if (type != null) checkClass(type, methodName + ": catch type");
                    }

                    @Override
                    public void visitInvokeDynamicInsn(String name, String desc, Handle bsm, Object... args) {
                        checkDescriptor(desc, methodName + ": invokedynamic descriptor");
                        if (bsm != null) checkClass(bsm.getOwner(), methodName + ": bootstrap owner");
                        if (args != null) {
                            for (Object arg : args) {
                                if (arg instanceof Type) checkType((Type) arg, methodName + ": bootstrap type");
                                if (arg instanceof Handle) checkClass(((Handle) arg).getOwner(), methodName + ": bootstrap handle owner");
                            }
                        }
                    }
                };
            }
        }, 0);

        if (!errors.isEmpty()) {
            System.err.println("ModAnkh target API errors:");
            for (String error : errors) System.err.println("  - " + error);
            throw new IllegalStateException("Found " + errors.size() + " incompatible ModAnkh reference(s)");
        }
        System.out.println("ModAnkh target API check: OK");
    }

    static byte[] patchDungeon(byte[] original, String[] initialBuffs) {
        if (initialBuffs.length == 0) {
            MemberInfo collect = resolveMethod(ITEM, "collect", "()Z");
            if (collect == null || !memberAccessible(MOD_ANKH, collect)) {
                throw new IllegalStateException("Target Item.collect()Z is missing or inaccessible");
            }
        } else {
            MemberInfo affect = resolveMethod(BUFF, "affect", AFFECT_DESC);
            if (affect == null || (affect.access & Opcodes.ACC_STATIC) == 0
                    || !memberAccessible(DUNGEON, affect)) {
                throw new IllegalStateException("Target Buff.affect(Char, Class) is missing or inaccessible");
            }
            MemberInfo hero = resolveField(DUNGEON, "hero", HERO_DESC);
            if (hero == null || (hero.access & Opcodes.ACC_STATIC) == 0
                    || !memberAccessible(DUNGEON, hero)) {
                throw new IllegalStateException("Target Dungeon.hero static field is missing or inaccessible");
            }
            for (String buff : initialBuffs) {
                if (!classes.containsKey(buff) || !isSubclass(buff, BUFF)) {
                    throw new IllegalStateException("Missing or invalid starting buff payload: " + buff);
                }
            }
        }

        ClassReader reader = new ClassReader(original);
        ClassWriter writer = new ClassWriter(0);
        final int[] initMethods = {0};
        final int[] anchors = {0};
        final boolean[] alreadyInjected = {false};

        ClassVisitor visitor = new ClassVisitor(API, writer) {
            @Override
            public MethodVisitor visitMethod(int access, String name, String desc,
                                             String signature, String[] exceptions) {
                MethodVisitor base = super.visitMethod(access, name, desc, signature, exceptions);
                if (!"init".equals(name) || !"()V".equals(desc) || (access & Opcodes.ACC_STATIC) == 0) {
                    return base;
                }
                initMethods[0]++;
                return new MethodVisitor(API, base) {
                    @Override
                    public void visitTypeInsn(int opcode, String type) {
                        if (opcode == Opcodes.NEW && MOD_ANKH.equals(type)) alreadyInjected[0] = true;
                        super.visitTypeInsn(opcode, type);
                    }

                    @Override
                    public void visitLdcInsn(Object value) {
                        if (value instanceof Type && ((Type) value).getSort() == Type.OBJECT
                                && Arrays.asList(initialBuffs).contains(
                                ((Type) value).getInternalName())) alreadyInjected[0] = true;
                        super.visitLdcInsn(value);
                    }

                    @Override
                    public void visitMethodInsn(int opcode, String owner, String methodName,
                                                String methodDesc, boolean isInterface) {
                        super.visitMethodInsn(opcode, owner, methodName, methodDesc, isInterface);
                        boolean anchor = HERO_CLASS.equals(owner)
                                && "initHero".equals(methodName)
                                && ("(L" + HERO + ";)V").equals(methodDesc);
                        if (!anchor) return;
                        anchors[0]++;
                        if (initialBuffs.length == 0) {
                            super.visitTypeInsn(Opcodes.NEW, MOD_ANKH);
                            super.visitInsn(Opcodes.DUP);
                            super.visitMethodInsn(Opcodes.INVOKESPECIAL, MOD_ANKH, "<init>", "()V", false);
                            super.visitMethodInsn(Opcodes.INVOKEVIRTUAL, ITEM, "collect", "()Z", false);
                            super.visitInsn(Opcodes.POP);
                        } else {
                            for (String buff : initialBuffs) {
                                super.visitFieldInsn(Opcodes.GETSTATIC, DUNGEON, "hero", HERO_DESC);
                                super.visitLdcInsn(Type.getObjectType(buff));
                                super.visitMethodInsn(Opcodes.INVOKESTATIC, BUFF, "affect", AFFECT_DESC, false);
                                super.visitInsn(Opcodes.POP);
                            }
                        }
                    }

                    @Override
                    public void visitMaxs(int maxStack, int maxLocals) {
                        super.visitMaxs(maxStack + 2, maxLocals);
                    }
                };
            }
        };
        reader.accept(visitor, 0);

        if (alreadyInjected[0]) throw new IllegalStateException("Dungeon.init() already contains SMM injection");
        if (initMethods[0] != 1) {
            throw new IllegalStateException("Expected one static Dungeon.init()V, found " + initMethods[0]);
        }
        if (anchors[0] != 1) {
            throw new IllegalStateException("Expected one HeroClass.initHero(Hero) anchor, found " + anchors[0]);
        }
        System.out.println("Dungeon.init() patch: OK");
        return writer.toByteArray();
    }

    public static void main(String[] args) throws Exception {
        if (args.length < 5) {
            throw new IllegalArgumentException(
                    "Usage: JarInjectorHelper <target.jar> <donor.jar> <donor-ModAnkh.class> <out-ModAnkh.class> <out-Dungeon.class> [starting-buff ...]");
        }
        Path targetJar = Paths.get(args[0]);
        Path donorJar = Paths.get(args[1]);
        Path donorModAnkh = Paths.get(args[2]);
        Path outModAnkh = Paths.get(args[3]);
        Path outDungeon = Paths.get(args[4]);

        loadTargetClasses(targetJar);
        if (!classes.containsKey(DUNGEON)) throw new IllegalStateException("Target has no Dungeon class");
        if (!classes.containsKey(ITEM)) throw new IllegalStateException("Target has no Item class");
        if (!classes.containsKey(HERO_CLASS)) throw new IllegalStateException("Target has no HeroClass class");
        if (!classes.containsKey(HERO)) throw new IllegalStateException("Target has no Hero class");

        int storeClassCount = loadDonorStoreClasses(donorJar);
        System.out.println("ModAnkhStore payload classes registered: " + storeClassCount);

        byte[] donorBytes = Files.readAllBytes(donorModAnkh);
        ClassInfo donorInfo = parseClass(donorBytes);
        if (!MOD_ANKH.equals(donorInfo.name)) {
            throw new IllegalStateException("Donor class is not " + MOD_ANKH + ": " + donorInfo.name);
        }
        classes.put(MOD_ANKH, donorInfo);
        byte[] modAnkh = adaptModAnkh(donorBytes);
        validateModAnkh(modAnkh);

        byte[] dungeon = readJarEntry(targetJar, DUNGEON + ".class");
        byte[] patchedDungeon = patchDungeon(dungeon, Arrays.copyOfRange(args, 5, args.length));

        Files.write(outModAnkh, modAnkh);
        Files.write(outDungeon, patchedDungeon);
    }
}
'''


def patch_classes(
    java: Path,
    target: Path,
    helper_payload: Path,
    donor_modankh: Path,
    work: Path,
    target_game_root: str = SOURCE_GAME_INTERNAL_ROOT,
    initial_buffs: Sequence[str] = (),
) -> tuple[Path, Path]:
    helper = work / "JarInjectorHelper.java"
    helper_source = JAVA_HELPER.replace(
        SOURCE_GAME_INTERNAL_ROOT,
        target_game_root,
    )
    helper.write_text(helper_source, encoding="utf-8")
    out_modankh = work / "ModAnkh.class"
    out_dungeon = work / "Dungeon.class"
    run([
        java,
        "--add-exports=java.base/jdk.internal.org.objectweb.asm=ALL-UNNAMED",
        helper,
        target,
        helper_payload,
        donor_modankh,
        out_modankh,
        out_dungeon,
        *initial_buffs,
    ])
    if not out_modankh.is_file() or not out_dungeon.is_file():
        raise InjectError("Bytecode helper did not produce patched class files")
    return out_modankh, out_dungeon


def output_path_for(target: Path) -> Path:
    return target.with_name(target.stem + "-ModAnkh" + (target.suffix or ".jar"))


def is_payload_family(name: str, prefix: str) -> bool:
    return name == prefix + ".class" or (
        name.startswith(prefix + "$") and name.endswith(".class")
    )


def is_mod_item_payload(name: str) -> bool:
    if not (name.startswith(MOD_ITEM_CLASS_PREFIX) and name.endswith(".class")):
        return False
    if name == MOD_ANKH_ENTRY:
        return False
    return not (
        name == MOD_ANKH_STORE_ENTRY
        or name.startswith(MOD_ANKH_STORE_PREFIX + "$")
    )


def main(argv: Sequence[str] | None = None) -> int:
    parser = argparse.ArgumentParser(
        description="Inject compiled SMM ModAnkh into an SPD-derived desktop JAR"
    )
    parser.add_argument("source_jar", help="compiled SMM donor JAR containing ModAnkh")
    parser.add_argument("target_jar", help="SPD-derived target JAR")
    parser.add_argument("--out", help="output JAR (default: <target>-ModAnkh.jar)")
    parser.add_argument("--keep-work", action="store_true", help="keep temporary patched class files")
    args = parser.parse_args(argv)

    source = Path(os.path.expanduser(args.source_jar)).resolve()
    target = Path(os.path.expanduser(args.target_jar)).resolve()
    output = Path(os.path.expanduser(args.out)).resolve() if args.out else output_path_for(target)

    if not source.is_file():
        raise InjectError(f"Source JAR not found: {source}")
    if not target.is_file():
        raise InjectError(f"Target JAR not found: {target}")
    if source == target:
        raise InjectError("Source and target JAR must be different")
    if output in {source, target}:
        raise InjectError("Refusing to overwrite an input JAR")

    validate_jar(source, [MOD_ANKH_ENTRY, MOD_ANKH_STORE_ENTRY])
    validate_jar(target)
    with zipfile.ZipFile(target) as target_zip:
        target_game_root = detect_target_game_root(target_zip.namelist())
    dungeon_entry = target_game_root + "/Dungeon.class"
    log("Target SPD-family package: " + target_game_root.replace("/", "."))
    java = ensure_java()

    if args.keep_work:
        work = Path(tempfile.mkdtemp(prefix="modankh-jar-inject-"))
        cleanup = False
    else:
        temp = tempfile.TemporaryDirectory(prefix="modankh-jar-inject-")
        work = Path(temp.name)
        cleanup = True
    log(f"Working directory: {work}")

    try:
        donor_modankh = work / "donor-ModAnkh.class"
        with zipfile.ZipFile(source) as zf:
            donor_modankh.write_bytes(
                rebase_class_bytes(zf.read(MOD_ANKH_ENTRY), target_game_root)
            )

            store_names = sorted(
                name for name in zf.namelist()
                if (
                    name == MOD_ANKH_STORE_ENTRY
                    or (
                        name.startswith(MOD_ANKH_STORE_PREFIX + "$")
                        and name.endswith(".class")
                    )
                )
            )
            if MOD_ANKH_STORE_ENTRY not in store_names:
                raise InjectError("Donor JAR is missing com.spd.mod.items.ModAnkhStore")
            store_payload = {
                name: rebase_class_bytes(zf.read(name), target_game_root)
                for name in store_names
            }

            mod_item_entries = sorted(
                name for name in zf.namelist()
                if is_mod_item_payload(name)
                and "$" not in name.rsplit("/", 1)[-1]
            )
            if not mod_item_entries:
                raise InjectError("Donor JAR contains no controlled Mod item classes")

            debug_names = sorted(
                name for name in zf.namelist()
                if (
                    name == MOD_DEBUG_ENTRY
                    or (
                        name.startswith(MOD_DEBUG_PREFIX + "$")
                        and name.endswith(".class")
                    )
                    or name == MOD_VALUE_SEARCH_ENTRY
                    or (
                        name.startswith(MOD_VALUE_SEARCH_PREFIX + "$")
                        and name.endswith(".class")
                    )
                    or name == MOD_SAVE_TRANSFER_ENTRY
                    or (
                        name.startswith(MOD_SAVE_TRANSFER_PREFIX + "$")
                        and name.endswith(".class")
                    )
                    or name == MOD_ASSASSINATE_ENTRY
                    or (
                        name.startswith(MOD_ASSASSINATE_PREFIX + "$")
                        and name.endswith(".class")
                    )
                    or any(is_payload_family(name, prefix) for prefix in ASSASSIN_SUPPORT_PREFIXES)
                    or name == MOD_ASSASSIN_ENTRY
                    or (
                        name.startswith(MOD_ASSASSIN_PREFIX + "$")
                        and name.endswith(".class")
                    )
                    or name == MOD_FLASH_ENTRY
                    or (
                        name.startswith(MOD_FLASH_PREFIX + "$")
                        and name.endswith(".class")
                    )
                    or name == MOD_PARRY_RIPOSTE_ENTRY
                    or (
                        name.startswith(MOD_PARRY_RIPOSTE_PREFIX + "$")
                        and name.endswith(".class")
                    )
                    or name == WND_PARRY_RIPOSTE_INFO_ENTRY
                    or (
                        name.startswith(WND_PARRY_RIPOSTE_INFO_PREFIX + "$")
                        and name.endswith(".class")
                    )
                    or name == MOD_ENEMY_SURGE_ENTRY
                    or (
                        name.startswith(MOD_ENEMY_SURGE_PREFIX + "$")
                        and name.endswith(".class")
                    )
                    or name == MOD_ENEMY_SURGE_INFO_OVERLAY_ENTRY
                    or (
                        name.startswith(MOD_ENEMY_SURGE_INFO_OVERLAY_PREFIX + "$")
                        and name.endswith(".class")
                    )
                    or name == WND_ENEMY_SURGE_INFO_ENTRY
                    or (
                        name.startswith(WND_ENEMY_SURGE_INFO_PREFIX + "$")
                        and name.endswith(".class")
                    )
                    or any(is_payload_family(name, prefix) for prefix in LOOT_PAYLOAD_PREFIXES)
                    or is_mod_item_payload(name)
                    or any(is_payload_family(name, prefix) for prefix in ITEM_HELPER_PREFIXES)
                )
            )
            if MOD_DEBUG_ENTRY not in debug_names:
                raise InjectError("Donor JAR is missing com.spd.mod.mechanics.ModDebug")
            if MOD_VALUE_SEARCH_ENTRY not in debug_names:
                raise InjectError("Donor JAR is missing com.spd.mod.mechanics.ModValueSearch")
            if MOD_SAVE_TRANSFER_ENTRY not in debug_names:
                raise InjectError("Donor JAR is missing com.spd.mod.mechanics.ModSaveTransfer")
            for required in (
                MOD_ASSASSINATE_ENTRY,
                *ASSASSIN_SUPPORT_ENTRIES,
                MOD_ASSASSIN_ENTRY,
                MOD_FLASH_ENTRY,
                MOD_PARRY_RIPOSTE_ENTRY,
                        WND_PARRY_RIPOSTE_INFO_ENTRY,
                MOD_ENEMY_SURGE_ENTRY,
                MOD_ENEMY_SURGE_INFO_OVERLAY_ENTRY,
                WND_ENEMY_SURGE_INFO_ENTRY,
                *LOOT_PAYLOAD_ENTRIES,
                *ITEM_HELPER_ENTRIES,
                *mod_item_entries,
            ):
                if required not in debug_names:
                    raise InjectError(f"Donor JAR is missing required debug payload class: {required}")
            debug_payload = {
                name: rebase_class_bytes(zf.read(name), target_game_root)
                for name in debug_names
            }

        helper_payload = work / "rebased-helper-payload.jar"
        write_helper_payload_jar(helper_payload, store_payload)

        step("Adapting and validating donor ModAnkh against target JAR")
        patched_modankh, patched_dungeon = patch_classes(
            java,
            target,
            helper_payload,
            donor_modankh,
            work,
            target_game_root,
        )

        step("Repacking target JAR")
        output.parent.mkdir(parents=True, exist_ok=True)
        unsigned_tmp = work / "output.jar"
        rebuild_jar(
            target,
            patched_dungeon,
            patched_modankh,
            store_payload,
            debug_payload,
            unsigned_tmp,
            dungeon_entry,
        )
        validate_jar(
            unsigned_tmp,
            [
                dungeon_entry,
                MOD_ANKH_ENTRY,
                MOD_ANKH_STORE_ENTRY,
                MOD_DEBUG_ENTRY,
                MOD_VALUE_SEARCH_ENTRY,
                MOD_SAVE_TRANSFER_ENTRY,
                MOD_ASSASSINATE_ENTRY,
                *ASSASSIN_SUPPORT_ENTRIES,
                MOD_ASSASSIN_ENTRY,
                MOD_FLASH_ENTRY,
                MOD_PARRY_RIPOSTE_ENTRY,
                        WND_PARRY_RIPOSTE_INFO_ENTRY,
                MOD_ENEMY_SURGE_ENTRY,
                MOD_ENEMY_SURGE_INFO_OVERLAY_ENTRY,
                WND_ENEMY_SURGE_INFO_ENTRY,
                *LOOT_PAYLOAD_ENTRIES,
                *ITEM_HELPER_ENTRIES,
                *mod_item_entries,
            ],
        )
        shutil.copy2(unsigned_tmp, output)

        step("Done")
        log(f"Output : {output}")
        log(f"SHA-256: {sha256(output)}")
        log(
            f"Injected: ModAnkh + ModAnkhStore "
            f"({len(store_payload)} store classes) + debug/features/Mod-items payload "
            f"({len(debug_payload)} classes)"
        )
        if args.keep_work:
            log(f"Work files kept at: {work}")
        return 0
    finally:
        if cleanup:
            temp.cleanup()


if __name__ == "__main__":
    try:
        raise SystemExit(main())
    except InjectError as exc:
        print(f"\nError: {exc}", file=sys.stderr)
        raise SystemExit(2)
