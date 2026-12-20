#!/usr/bin/env python3
"""Inject the compiled SMM payload into an SPD-derived APK."""
from __future__ import annotations

import copy
import errno
import platform
import re
import shutil
import struct
import sys
import zipfile
from dataclasses import dataclass, field
from pathlib import Path
from typing import Callable, Sequence

from _attack_hook_common import select_unique_terminal
import _inject_apk_core as injector
import _inject_action_name as action_name
import _inject_buff_click as buff_click

# The source buff was renamed without a compatibility alias. Keep the mature
# core injector implementation and retarget its payload-family globals here.
injector.MOD_ASSASSIN_BUFF = "Lcom/spd/mod/mechanics/ModAssassinate;"
injector.MOD_ASSASSIN_BUFF_INNER_PREFIX = "Lcom/spd/mod/mechanics/ModAssassinate$"


_original_toolchain_ensure_java = injector.Toolchain.ensure_java
_original_toolchain_ensure_android_tools = injector.Toolchain.ensure_android_tools


def _is_termux() -> bool:
    return platform.system().lower() == "android" and shutil.which("pkg") is not None


def _install_termux_packages(toolchain: injector.Toolchain, packages: list[str]) -> None:
    if not packages:
        return
    if toolchain.offline:
        raise injector.InjectError(
            "Missing Termux dependencies ("
            + ", ".join(packages)
            + ") and --offline is enabled"
        )
    pkg = shutil.which("pkg")
    if pkg is None:
        raise injector.InjectError("Termux package manager 'pkg' was not found")
    injector.step("Installing minimal Termux dependencies")
    injector.run([pkg, "install", "-y", *packages])


def _ensure_java(self: injector.Toolchain) -> injector.JavaTools:
    if not _is_termux():
        return _original_toolchain_ensure_java(self)

    java = shutil.which("java")
    keytool = shutil.which("keytool")
    if java and keytool:
        return injector.JavaTools(Path(java), Path(keytool))

    _install_termux_packages(self, ["openjdk-21"])
    java = shutil.which("java")
    keytool = shutil.which("keytool")
    if java and keytool:
        return injector.JavaTools(Path(java), Path(keytool))
    raise injector.InjectError(
        "Termux installed openjdk-21 but java/keytool are still unavailable on PATH"
    )


def _ensure_android_tools(self: injector.Toolchain) -> injector.AndroidTools:
    if not _is_termux():
        return _original_toolchain_ensure_android_tools(self)

    local = self._local_android_tools()
    if local:
        return local

    zipalign = shutil.which("zipalign")
    apksigner = shutil.which("apksigner")
    packages: list[str] = []
    if zipalign is None:
        packages.append("aapt")
    if apksigner is None:
        packages.append("apksigner")
    _install_termux_packages(self, packages)

    zipalign = shutil.which("zipalign")
    apksigner = shutil.which("apksigner")
    if not zipalign or not apksigner:
        missing = []
        if not zipalign:
            missing.append("zipalign")
        if not apksigner:
            missing.append("apksigner")
        raise injector.InjectError(
            "Termux dependencies were installed but these tools are still unavailable: "
            + ", ".join(missing)
        )
    return injector.AndroidTools(Path(zipalign), Path(apksigner))


if _is_termux():
    injector.Toolchain.ensure_java = _ensure_java
    injector.Toolchain.ensure_android_tools = _ensure_android_tools


FULL_SMM_PREFIX = "Lcom/spd/mod/"
DEFAULT_DONOR = Path(__file__).resolve().with_name("smm-inject-donor.apk")
DEFAULT_KEYSTORE = DEFAULT_DONOR.with_name("smm-inject.keystore")


def ensure_inject_keystore(java: injector.JavaTools, _cache: Path) -> Path:
    if DEFAULT_KEYSTORE.is_file():
        return DEFAULT_KEYSTORE

    injector.step("Creating persistent signing key beside donor APK")
    try:
        injector.run([
            java.keytool,
            "-genkeypair",
            "-v",
            "-keystore",
            DEFAULT_KEYSTORE,
            "-storepass",
            "android",
            "-alias",
            "androiddebugkey",
            "-keypass",
            "android",
            "-keyalg",
            "RSA",
            "-keysize",
            "2048",
            "-validity",
            "10000",
            "-dname",
            "CN=SMM Injector,O=Android,C=US",
        ])
    except OSError as exc:
        raise injector.InjectError(
            f"Unable to create signing key beside donor APK: {DEFAULT_KEYSTORE}\n{exc}"
        ) from exc
    injector.log(f"Signing key: {DEFAULT_KEYSTORE}")
    return DEFAULT_KEYSTORE


ABI_DIRECT = "direct"
ABI_REWRITE = "rewrite"
ABI_STRUCTURAL = "structural"
ABI_RUNTIME = "runtime"
ABI_UNSUPPORTED = "unsupported"

PORTABLE_ZIPALIGN_EXTRA_ID = 0xA11E
PORTABLE_ZIPALIGN_DEFAULT = 4
PORTABLE_ZIPALIGN_SO = 4096


@dataclass
class AbiCapability:
    key: str
    strategy: str
    detail: str
    required: bool = True
    data: dict[str, str] = field(default_factory=dict)

    @property
    def compatible(self) -> bool:
        return self.strategy != ABI_UNSUPPORTED


@dataclass
class AbiProfile:
    capabilities: dict[str, AbiCapability] = field(default_factory=dict)

    def add(self, capability: AbiCapability) -> None:
        self.capabilities[capability.key] = capability

    def get(self, key: str) -> AbiCapability:
        capability = self.capabilities.get(key)
        if capability is None:
            raise injector.InjectError(f"Target ABI profile has no capability: {key}")
        return capability

    def log(self) -> None:
        injector.step("Target ABI profile")
        for capability in self.capabilities.values():
            injector.log(
                f"  {capability.key}: {capability.strategy} - {capability.detail}"
            )
        counts: dict[str, int] = {}
        for capability in self.capabilities.values():
            counts[capability.strategy] = counts.get(capability.strategy, 0) + 1
        injector.log(
            "Target ABI strategies: "
            + ", ".join(
                f"{count} {strategy}"
                for strategy, count in sorted(counts.items())
            )
        )

    def require_compatible(self) -> None:
        failures = [
            capability
            for capability in self.capabilities.values()
            if capability.required and not capability.compatible
        ]
        if failures:
            raise injector.InjectError(
                "Target ABI is unsupported: "
                + "; ".join(
                    f"{capability.key}: {capability.detail}"
                    for capability in failures
                )
            )


injector.MOD_ITEM_DESCRIPTOR_PREFIX = FULL_SMM_PREFIX
injector.TARGET_API_PREFIXES = injector.TARGET_API_PREFIXES + (injector.MOD_ANKH,)
injector.LOOT_PAYLOAD_FAMILIES = tuple(
    family
    for family in injector.LOOT_PAYLOAD_FAMILIES
    if family[0]
    not in {
        "Lcom/spd/mod/mechanics/ModLootBuff;",
        "Lcom/spd/mod/journal/ModLootBuffOverlay;",
    }
) + (
    ("Lcom/spd/mod/mechanics/ModLastStand;", "Lcom/spd/mod/mechanics/ModLastStand$"),
    ("Lcom/spd/mod/journal/ModLastStandTag;", "Lcom/spd/mod/journal/ModLastStandTag$"),
)
injector.LOOT_REQUIRED_ROOTS = tuple(
    root for root, _ in injector.LOOT_PAYLOAD_FAMILIES
)
_CURRENT_DONOR_SENTINEL = "Lcom/spd/mod/journal/ModLastStandTag;"

_original_build_debug_payload = injector.build_debug_payload
_original_payload_compatibility_errors = injector.payload_compatibility_errors
_original_find_class = injector.find_class
_original_detect_target_game_prefix = injector.detect_target_game_prefix
_original_patch_dungeon = injector.patch_dungeon
_original_compile_smali = injector.compile_smali
_full_donor_payload: dict[str, injector.SmaliClass] = {}
_current_abi_profile: AbiProfile | None = None
_current_game_prefix: str | None = None
_current_target_index: dict[str, injector.SmaliClass] = {}
_pending_char_overlay: tuple[str, str] | None = None
_pending_buff_click_patch: tuple[str, str] | None = None
_pending_action_name_overlay: tuple[str, str] | None = None
_pending_parry_feedback_overlays: dict[str, str] = {}
_pending_parry_feedback_rewrite_count = 0
_pending_direct_damage_overlays: dict[str, str] = {}
_pending_direct_damage_hook_count = 0
_ankh_only_mode = False


def _member_accessible_from_modankh(flags: frozenset[str]) -> bool:
    return "public" in flags or "protected" in flags


def _resolve_accessible_method(
    index: dict[str, injector.SmaliClass],
    owner: str,
    name: str,
    proto: str,
):
    resolved = injector.resolve_member(index, owner, (name, proto), method=True)
    if resolved is None:
        return None
    resolved_owner, flags = resolved
    if not _member_accessible_from_modankh(flags):
        return None
    return resolved_owner, flags


def _unique_declared_field(
    item: injector.SmaliClass | None,
    typ: str,
    *,
    require_static: bool,
    require_modankh_access: bool = False,
) -> str | None:
    if item is None:
        return None
    names = [
        name
        for (name, field_type), flags in item.fields.items()
        if field_type == typ
        and (("static" in flags) == require_static)
        and (
            not require_modankh_access
            or _member_accessible_from_modankh(flags)
        )
    ]
    return names[0] if len(names) == 1 else None


def _probe_item_set_current(
    target_index: dict[str, injector.SmaliClass],
    game_prefix: str,
) -> AbiCapability:
    item_descriptor = injector.game_descriptor(game_prefix, "items/Item")
    hero_descriptor = injector.game_descriptor(game_prefix, "actors/hero/Hero")
    proto = f"({hero_descriptor})V"

    if _resolve_accessible_method(
        target_index,
        item_descriptor,
        "setCurrent",
        proto,
    ) is not None:
        return AbiCapability(
            "item.setCurrent",
            ABI_DIRECT,
            "accessible Item.setCurrent(Hero) is available",
        )

    item = target_index.get(item_descriptor)
    if item is None:
        return AbiCapability(
            "item.setCurrent",
            ABI_UNSUPPORTED,
            "Item class is missing",
        )

    named_user = item.fields.get(("curUser", hero_descriptor))
    named_item = item.fields.get(("curItem", item_descriptor))
    if (
        named_user is not None
        and named_item is not None
        and "static" in named_user
        and "static" in named_item
        and _member_accessible_from_modankh(named_user)
        and _member_accessible_from_modankh(named_item)
    ):
        return AbiCapability(
            "item.setCurrent",
            ABI_REWRITE,
            "use accessible Item.curUser and Item.curItem",
            data={"user_field": "curUser", "item_field": "curItem"},
        )

    user_field = _unique_declared_field(
        item,
        hero_descriptor,
        require_static=True,
        require_modankh_access=True,
    )
    item_field = _unique_declared_field(
        item,
        item_descriptor,
        require_static=True,
        require_modankh_access=True,
    )
    if user_field is not None and item_field is not None:
        return AbiCapability(
            "item.setCurrent",
            ABI_STRUCTURAL,
            "use unique accessible static Hero/Item state fields",
            data={"user_field": user_field, "item_field": item_field},
        )

    return AbiCapability(
        "item.setCurrent",
        ABI_UNSUPPORTED,
        "no accessible method or unambiguous accessible static Hero/Item state fields",
    )


def _probe_wndgame_menu_hook(
    target_index: dict[str, injector.SmaliClass],
    game_prefix: str,
) -> AbiCapability:
    wnd_descriptor = injector.game_descriptor(game_prefix, "windows/WndGame")
    red_button = injector.game_descriptor(game_prefix, "ui/RedButton")
    wnd = target_index.get(wnd_descriptor)
    if wnd is None:
        return AbiCapability(
            "wndgame.menuHook",
            ABI_UNSUPPORTED,
            "WndGame class is missing",
        )

    proto = f"({red_button})V"
    candidates = [
        name
        for (name, method_proto), flags in wnd.methods.items()
        if method_proto == proto and "static" not in flags
    ]
    if len(candidates) == 1:
        return AbiCapability(
            "wndgame.menuHook",
            ABI_RUNTIME,
            "one non-static void(RedButton) method is available",
            data={"method": candidates[0]},
        )

    return AbiCapability(
        "wndgame.menuHook",
        ABI_UNSUPPORTED,
        f"expected one non-static void(RedButton) method, found {len(candidates)}",
    )


def _probe_duelist_combo(
    target_index: dict[str, injector.SmaliClass],
    game_prefix: str,
) -> AbiCapability:
    tracker_descriptor = injector.game_descriptor(
        game_prefix,
        "items/weapon/melee/Sai$ComboStrikeTracker",
    )
    char_descriptor = injector.game_descriptor(game_prefix, "actors/Char")
    tracker = target_index.get(tracker_descriptor)
    if tracker is None:
        return AbiCapability(
            "duelist.comboHit",
            ABI_RUNTIME,
            "Sai.ComboStrikeTracker is absent; combo bookkeeping will be skipped",
        )

    supported_protos = ("()V", f"({char_descriptor})V")
    exact = [
        (name, proto)
        for (name, proto), flags in tracker.methods.items()
        if name == "addHit"
        and proto in supported_protos
        and "static" not in flags
    ]
    if len(exact) == 1:
        name, proto = exact[0]
        return AbiCapability(
            "duelist.comboHit",
            ABI_DIRECT,
            f"ComboStrikeTracker.{name}{proto} is declared",
            data={"method": name, "proto": proto},
        )

    candidates = [
        (name, proto)
        for (name, proto), flags in tracker.methods.items()
        if proto in supported_protos
        and "static" not in flags
        and not name.startswith("<")
    ]
    if len(candidates) == 1:
        name, proto = candidates[0]
        return AbiCapability(
            "duelist.comboHit",
            ABI_RUNTIME,
            f"unique compatible method {name}{proto} can be invoked independent of its name",
            data={"method": name, "proto": proto},
        )

    int_field = _unique_declared_field(tracker, "I", require_static=False)
    float_field = _unique_declared_field(tracker, "F", require_static=False)
    if int_field is not None and float_field is not None:
        return AbiCapability(
            "duelist.comboHit",
            ABI_STRUCTURAL,
            "old tracker shape has one int counter and one float timer",
            data={"hits_field": int_field, "time_field": float_field},
        )

    instance_shape = sorted(
        f"{name}:{typ}"
        for (name, typ), flags in tracker.fields.items()
        if "static" not in flags
    )
    method_shape = sorted(
        f"{name}{proto}"
        for (name, proto), flags in tracker.methods.items()
        if "static" not in flags and not name.startswith("<")
    )
    details = []
    if method_shape:
        details.append("methods: " + ", ".join(method_shape))
    if instance_shape:
        details.append("fields: " + ", ".join(instance_shape))
    return AbiCapability(
        "duelist.comboHit",
        ABI_UNSUPPORTED,
        "no exact/unique semantic method and tracker state is ambiguous"
        + (" (" + "; ".join(details) + ")" if details else ""),
    )


def _char_attack_family_graph(
    char_class: injector.SmaliClass,
    char_descriptor: str,
) -> tuple[list[str], dict[str, set[str]]]:
    protos = sorted(
        proto
        for (name, proto), flags in char_class.methods.items()
        if name == "attack"
        and "static" not in flags
        and "abstract" not in flags
        and "native" not in flags
        and proto.startswith(f"({char_descriptor}")
        and proto.endswith(")Z")
    )
    family = set(protos)
    invoke_re = re.compile(
        r"(?m)^\s*invoke-(?:virtual|direct|super|interface)(?:/range)?\s+"
        r"\{[^}]*\},\s*"
        + re.escape(char_descriptor)
        + r"->attack(?P<proto>\([^)]*\)Z)(?:\s+#.*)?$"
    )
    edges: dict[str, set[str]] = {}
    for proto in protos:
        _, _, block = injector.method_block(char_class.text, "attack", proto)
        edges[proto] = {
            match.group("proto")
            for match in invoke_re.finditer(block)
            if match.group("proto") in family
        }
    return protos, edges


def _terminal_char_attack_proto(
    char_class: injector.SmaliClass,
    char_descriptor: str,
) -> tuple[str | None, str]:
    protos, edges = _char_attack_family_graph(char_class, char_descriptor)
    terminal, detail = select_unique_terminal(protos, edges)

    if terminal is None:
        if not protos:
            return None, "no non-static Char.attack(Char, ...):boolean overloads are available"
        if detail == "delegation graph contains a cycle":
            return None, "Char.attack overload delegation graph contains a cycle"
        prefix = "expected exactly one terminal, found "
        if detail.startswith(prefix):
            return (
                None,
                "expected exactly one terminal Char.attack overload, found "
                + detail[len(prefix):],
            )
        return None, detail

    return (
        terminal,
        f"unique terminal Char.attack{terminal} selected from {len(protos)} overload(s)",
    )


def _probe_char_attack_hook(
    target_index: dict[str, injector.SmaliClass],
    game_prefix: str,
) -> AbiCapability:
    char_descriptor = injector.game_descriptor(game_prefix, "actors/Char")
    char_class = target_index.get(char_descriptor)
    if char_class is None:
        return AbiCapability(
            "char.incomingAttackHook",
            ABI_UNSUPPORTED,
            "Char class is missing",
        )

    proto, detail = _terminal_char_attack_proto(char_class, char_descriptor)
    if proto is None:
        return AbiCapability(
            "char.incomingAttackHook",
            ABI_UNSUPPORTED,
            detail,
        )
    return AbiCapability(
        "char.incomingAttackHook",
        ABI_DIRECT,
        detail,
        data={"proto": proto},
    )


def _smali_next_instruction(lines: list[str], index: int) -> int | None:
    for candidate in range(index + 1, len(lines)):
        stripped = lines[candidate].strip()
        if (
            not stripped
            or stripped.startswith("#")
            or stripped.startswith(".")
            or stripped.startswith(":")
        ):
            continue
        return candidate
    return None


def _smali_invoke_registers(raw: str, is_range: bool) -> list[str] | None:
    raw = raw.strip()
    if not is_range:
        return [part.strip() for part in raw.split(",") if part.strip()]

    parts = [part.strip() for part in raw.split("..")]
    if len(parts) != 2:
        return None
    first = re.fullmatch(r"([vp])(\d+)", parts[0])
    last = re.fullmatch(r"([vp])(\d+)", parts[1])
    if first is None or last is None or first.group(1) != last.group(1):
        return None
    lo = int(first.group(2))
    hi = int(last.group(2))
    if hi < lo:
        return None
    return [f"{first.group(1)}{index}" for index in range(lo, hi + 1)]


def _smali_resolves_to_param(
    lines: list[str],
    before_index: int,
    register: str,
    expected: str,
) -> bool:
    current = register
    if current == expected:
        return True

    move_re = re.compile(
        r"^\s*move-object(?:/from16|/16)?\s+([vp]\d+),\s*([vp]\d+)\s*(?:#.*)?$"
    )
    write_re = re.compile(
        r"^\s*[a-z][a-z0-9_/-]*\s+([vp]\d+)(?:,|\s|$)"
    )

    for index in range(before_index - 1, -1, -1):
        text = lines[index].rstrip("\r\n")
        move = move_re.match(text)
        if move is not None and move.group(1) == current:
            current = move.group(2)
            if current == expected:
                return True
            continue

        write = write_re.match(text)
        if write is not None and write.group(1) == current:
            return False

    return current == expected


def _smali_parameter_words(proto: str) -> int:
    match = re.fullmatch(r"\((.*)\).", proto)
    if match is None:
        raise injector.InjectError("Invalid smali method descriptor: " + proto)
    params = match.group(1)
    words = 0
    index = 0
    while index < len(params):
        ch = params[index]
        if ch == "L":
            end = params.find(";", index)
            if end < 0:
                raise injector.InjectError("Invalid object descriptor: " + proto)
            words += 1
            index = end + 1
        elif ch == "[":
            index += 1
            while index < len(params) and params[index] == "[":
                index += 1
            if index < len(params) and params[index] == "L":
                end = params.find(";", index)
                if end < 0:
                    raise injector.InjectError("Invalid array descriptor: " + proto)
                index = end + 1
            else:
                index += 1
            words += 1
        else:
            words += 2 if ch in {"J", "D"} else 1
            index += 1
    return words


def _smali_local_register_count(block: str, proto: str, is_static: bool) -> int:
    locals_match = re.search(r"(?m)^\s*\.locals\s+(\d+)\s*$", block)
    if locals_match is not None:
        return int(locals_match.group(1))

    registers_match = re.search(r"(?m)^\s*\.registers\s+(\d+)\s*$", block)
    if registers_match is None:
        return -1

    params = _smali_parameter_words(proto) + (0 if is_static else 1)
    return int(registers_match.group(1)) - params


def _probe_hit_hook(
    target_index: dict[str, injector.SmaliClass],
    game_prefix: str,
) -> AbiCapability:
    char_descriptor = injector.game_descriptor(game_prefix, "actors/Char")
    char_class = target_index.get(char_descriptor)
    if char_class is None:
        return AbiCapability(
            "char.hitHook",
            ABI_UNSUPPORTED,
            "Char class is missing",
        )

    direct_candidates = (
        (
            f"({char_descriptor}{char_descriptor}FZ)Z",
            "modern Char.hit(Char,Char,float,boolean)",
        ),
        (
            f"({char_descriptor}{char_descriptor}Z)Z",
            "legacy Char.hit(Char,Char,boolean)",
        ),
    )
    for direct_proto, label in direct_candidates:
        flags = char_class.methods.get(("hit", direct_proto))
        if flags is None or "static" not in flags:
            continue
        try:
            _hit_start, _hit_end, hit_block = injector.method_block(
                char_class.text, "hit", direct_proto
            )
        except injector.InjectError:
            continue
        if _smali_local_register_count(hit_block, direct_proto, True) < 1:
            continue
        return AbiCapability(
            "char.hitHook",
            ABI_DIRECT,
            f"accessible {label} is available",
            data={"method": "hit", "proto": direct_proto},
        )

    terminal_proto, terminal_detail = _terminal_char_attack_proto(
        char_class, char_descriptor
    )
    if terminal_proto is None:
        return AbiCapability(
            "char.hitHook",
            ABI_UNSUPPORTED,
            "cannot identify terminal Char.attack: " + terminal_detail,
        )

    _start, _end, block = injector.method_block(
        char_class.text, "attack", terminal_proto
    )
    lines = block.splitlines(keepends=True)
    invoke_re = re.compile(
        r"^\s*invoke-static(?P<range>/range)?\s+\{(?P<args>[^}]*)\},\s*"
        + re.escape(char_descriptor)
        + r"->(?P<name>[^\s(]+)(?P<proto>\([^)]*\)Z)\s*(?:#.*)?$"
    )

    candidates: list[tuple[str, str]] = []
    seen: set[tuple[str, str]] = set()
    for invoke_index, line in enumerate(lines):
        invoke = invoke_re.match(line.rstrip("\r\n"))
        if invoke is None:
            continue

        name = invoke.group("name")
        proto = invoke.group("proto")
        flags = char_class.methods.get((name, proto))
        if flags is None or "static" not in flags:
            continue
        if not proto.startswith(f"({char_descriptor}{char_descriptor}"):
            continue

        registers = _smali_invoke_registers(
            invoke.group("args"), bool(invoke.group("range"))
        )
        if registers is None or len(registers) < 2:
            continue
        if not _smali_resolves_to_param(lines, invoke_index, registers[0], "p0"):
            continue
        if not _smali_resolves_to_param(lines, invoke_index, registers[1], "p1"):
            continue

        try:
            _hit_start, _hit_end, hit_block = injector.method_block(
                char_class.text, name, proto
            )
        except injector.InjectError:
            continue
        if _smali_local_register_count(hit_block, proto, True) < 1:
            continue

        key = (name, proto)
        if key not in seen:
            seen.add(key)
            candidates.append(key)

    if len(candidates) != 1:
        found = ", ".join(
            f"{name}{proto}" for name, proto in candidates
        ) or "none"
        return AbiCapability(
            "char.hitHook",
            ABI_UNSUPPORTED,
            "expected exactly one callable hit-check method in terminal "
            f"Char.attack{terminal_proto}, found {len(candidates)}: {found}",
        )

    method_name, method_proto = candidates[0]
    return AbiCapability(
        "char.hitHook",
        ABI_STRUCTURAL,
        "unique callable hit-check "
        f"{method_name}{method_proto} selected from terminal "
        f"Char.attack{terminal_proto}",
        data={"method": method_name, "proto": method_proto},
    )


def _descriptor_extends(
    target_index: dict[str, injector.SmaliClass],
    descriptor: str,
    base_descriptor: str,
) -> bool:
    seen: set[str] = set()
    current = descriptor
    while current and current not in seen:
        if current == base_descriptor:
            return True
        seen.add(current)
        item = target_index.get(current)
        if item is None:
            return False
        current = item.superclass
    return False


def _char_hit_aliases(
    target_index: dict[str, injector.SmaliClass],
    char_descriptor: str,
    hit_method: str,
    hit_proto: str,
) -> set[tuple[str, str]]:
    """Return Char-declared static hit wrappers that converge on selected hit."""
    char_item = target_index.get(char_descriptor)
    if char_item is None:
        raise injector.InjectError(
            "Target hierarchy is missing Char while resolving hit aliases"
        )

    aliases: set[tuple[str, str]] = {(hit_method, hit_proto)}
    invoke_re = re.compile(
        r"(?m)^\s*invoke-static(?:/range)?\s+\{[^}]*\},\s*"
        r"(?P<owner>L[^;\s]+;)->"
        r"(?P<name>[^\s(]+)"
        r"(?P<proto>\([^)]*\).+?)"
        r"\s*(?:#.*)?$"
    )
    wrapper_prefix = "(" + char_descriptor + char_descriptor

    changed = True
    while changed:
        changed = False
        for key, flags in char_item.methods.items():
            name, proto = key
            if key in aliases or "static" not in flags:
                continue
            if not proto.startswith(wrapper_prefix) or not proto.endswith(")Z"):
                continue

            _, _, block = injector.method_block(
                char_item.text,
                name,
                proto,
            )
            for call in invoke_re.finditer(block):
                called_key = (call.group("name"), call.group("proto"))
                if called_key not in aliases:
                    continue
                resolved = injector.resolve_member(
                    target_index,
                    call.group("owner"),
                    called_key,
                    method=True,
                )
                if resolved is None:
                    continue
                resolved_owner, resolved_flags = resolved
                if resolved_owner == char_descriptor and "static" in resolved_flags:
                    aliases.add(key)
                    changed = True
                    break

    return aliases


def rewrite_parry_feedback_in_hit_callers(
    text: str,
    target_index: dict[str, injector.SmaliClass],
    char_descriptor: str,
    hit_method: str,
    hit_proto: str,
) -> tuple[str, int]:
    """Route defenseVerb() only inside methods that call the selected hit path.

    Calls may target the selected Char.hit directly or a Char-declared static
    wrapper that converges on it. Inherited call owners are left untouched;
    hidden subclass statics are rejected by member resolution.
    """
    hit_aliases = _char_hit_aliases(
        target_index,
        char_descriptor,
        hit_method,
        hit_proto,
    )
    hit_call_re = re.compile(
        r"(?m)^\s*invoke-static(?:/range)?\s+\{[^}]*\},\s*"
        r"(?P<owner>L[^;\s]+;)->"
        r"(?P<name>[^\s(]+)"
        r"(?P<proto>\([^)]*\).+?)"
        r"\s*(?:#.*)?$"
    )
    defense_call_re = re.compile(
        r"(?m)^(?P<prefix>\s*)invoke-virtual(?P<range>/range)?\s+"
        r"\{(?P<args>[^}]*)\},\s*"
        r"(?P<owner>L[^;\s]+;)->defenseVerb\(\)Ljava/lang/String;"
        r"(?P<suffix>\s*(?:#.*)?)$"
    )
    method_re = re.compile(
        r"(?ms)^\.method\b[^\n]*\n.*?^\.end method\s*$"
    )
    helper = (
        "Lcom/spd/mod/mechanics/ModParryRiposte;->defenseVerb("
        + char_descriptor
        + ")Ljava/lang/String;"
    )
    total = 0

    def method_repl(method_match: re.Match[str]) -> str:
        nonlocal total
        block = method_match.group(0)

        calls_selected_hit = False
        for hit_match in hit_call_re.finditer(block):
            hit_key = (hit_match.group("name"), hit_match.group("proto"))
            if hit_key not in hit_aliases:
                continue
            resolved = injector.resolve_member(
                target_index,
                hit_match.group("owner"),
                hit_key,
                method=True,
            )
            if resolved is None:
                continue
            resolved_owner, flags = resolved
            if resolved_owner == char_descriptor and "static" in flags:
                calls_selected_hit = True
                break

        if not calls_selected_hit:
            return block

        def defense_repl(match: re.Match[str]) -> str:
            nonlocal total
            owner = match.group("owner")
            if not _descriptor_extends(
                target_index,
                owner,
                char_descriptor,
            ):
                return match.group(0)

            registers = _smali_invoke_registers(
                match.group("args"),
                bool(match.group("range")),
            )
            if registers is None or len(registers) != 1:
                return match.group(0)

            total += 1
            range_suffix = "/range" if match.group("range") else ""
            return (
                match.group("prefix")
                + "invoke-static"
                + range_suffix
                + " {"
                + match.group("args")
                + "}, "
                + helper
                + match.group("suffix")
            )

        return defense_call_re.sub(defense_repl, block)

    return method_re.sub(method_repl, text), total


def build_parry_feedback_overlays(
    target_index: dict[str, injector.SmaliClass],
    char_descriptor: str,
    hit_method: str,
    hit_proto: str,
) -> tuple[dict[str, str], int]:
    """Patch only non-Char classes whose methods call the selected hit path."""
    overlays: dict[str, str] = {}
    total = 0

    for descriptor, item in target_index.items():
        if descriptor == char_descriptor:
            continue
        patched, changed = rewrite_parry_feedback_in_hit_callers(
            item.text,
            target_index,
            char_descriptor,
            hit_method,
            hit_proto,
        )
        if changed:
            overlays[descriptor] = patched
            total += changed

    return overlays, total


def patch_direct_damage_entry(
    text: str,
    owner_descriptor: str,
    char_descriptor: str,
) -> str:
    proto = "(ILjava/lang/Object;)V"
    start, end, block = injector.method_block(text, "damage", proto)
    marker = "ModParryRiposte;->resolveDirectDamage("
    if marker in block:
        raise injector.InjectError(
            "damage(int,Object) already contains SMM direct-damage Parry hook: "
            + owner_descriptor
        )

    insert_at, indent = _first_smali_instruction(block)
    hook = (
        "Lcom/spd/mod/mechanics/ModParryRiposte;->resolveDirectDamage("
        + char_descriptor
        + "ILjava/lang/Object;)"
        + char_descriptor
    )
    injected = (
        f"{indent}# SMM direct-damage Parry/Riposte hook\n"
        f"{indent}invoke-static/range {{p0 .. p2}}, {hook}\n"
        f"{indent}move-result-object p0\n"
        f"{indent}if-nez p0, :smm_direct_damage_native\n"
        f"{indent}return-void\n"
        f"{indent}:smm_direct_damage_native\n"
        f"{indent}check-cast p0, {owner_descriptor}\n"
    )
    patched = block[:insert_at] + injected + block[insert_at:]
    return text[:start] + patched + text[end:]


def build_direct_damage_overlays(
    target_index: dict[str, injector.SmaliClass],
    char_descriptor: str,
    base_overlays: dict[str, str] | None = None,
) -> tuple[dict[str, str], int]:
    """Patch every concrete Char-subclass damage(int,Object) override.

    This catches fork-specific direct attacks that intentionally bypass hit(),
    while staying independent of boss class names.
    """
    overlays: dict[str, str] = {}
    total = 0
    base_overlays = base_overlays or {}
    proto = "(ILjava/lang/Object;)V"

    for descriptor, item in target_index.items():
        if descriptor == char_descriptor:
            continue
        if not _descriptor_extends(target_index, descriptor, char_descriptor):
            continue

        flags = item.methods.get(("damage", proto))
        if (
            flags is None
            or "static" in flags
            or "abstract" in flags
            or "native" in flags
        ):
            continue

        source = base_overlays.get(descriptor, item.text)
        patched = patch_direct_damage_entry(
            source,
            descriptor,
            char_descriptor,
        )
        overlays[descriptor] = patched
        total += 1

    return overlays, total


ABI_PROBES: tuple[
    Callable[[dict[str, injector.SmaliClass], str], AbiCapability], ...
] = (
    _probe_item_set_current,
    _probe_wndgame_menu_hook,
    _probe_duelist_combo,
    _probe_char_attack_hook,
    _probe_hit_hook,
)


def detect_target_abi(
    target_index: dict[str, injector.SmaliClass],
    game_prefix: str,
) -> AbiProfile:
    profile = AbiProfile()
    for probe in ABI_PROBES:
        profile.add(probe(target_index, game_prefix))

    if _ankh_only_mode:
        # These capabilities belong only to optional combat buffs in narrow
        # injection. Core ModAnkh must not fail just because Instant Kill,
        # Parry/Riposte, or Force Hit cannot be installed on this fork.
        profile.get("char.incomingAttackHook").required = False
        profile.get("char.hitHook").required = False

    return profile


def detect_target_game_prefix(
    target_index: dict[str, injector.SmaliClass],
) -> str:
    global _current_abi_profile, _current_game_prefix, _current_target_index
    global _pending_char_overlay, _pending_buff_click_patch, _current_target_index
    global _pending_action_name_overlay
    global _pending_parry_feedback_overlays, _pending_parry_feedback_rewrite_count
    global _pending_direct_damage_overlays, _pending_direct_damage_hook_count
    game_prefix = _original_detect_target_game_prefix(target_index)
    _current_game_prefix = game_prefix
    _current_target_index = target_index
    _pending_char_overlay = None
    _pending_parry_feedback_overlays = {}
    _pending_parry_feedback_rewrite_count = 0
    _pending_direct_damage_overlays = {}
    _pending_direct_damage_hook_count = 0
    _pending_buff_click_patch = buff_click.find_target(
        injector, target_index, game_prefix
    )
    _pending_action_name_overlay = action_name.find_target(
        injector, target_index, game_prefix
    )
    _current_abi_profile = detect_target_abi(target_index, game_prefix)
    _current_abi_profile.log()
    _current_abi_profile.require_compatible()

    hit_capability = _current_abi_profile.get("char.hitHook")
    hit_method = hit_capability.data.get("method")
    hit_proto = hit_capability.data.get("proto")
    if hit_capability.compatible and hit_method and hit_proto:
        char_descriptor = injector.game_descriptor(game_prefix, "actors/Char")
        (
            _pending_parry_feedback_overlays,
            _pending_parry_feedback_rewrite_count,
        ) = build_parry_feedback_overlays(
            target_index,
            char_descriptor,
            hit_method,
            hit_proto,
        )
        (
            _pending_direct_damage_overlays,
            _pending_direct_damage_hook_count,
        ) = build_direct_damage_overlays(
            target_index,
            char_descriptor,
            _pending_parry_feedback_overlays,
        )

    return game_prefix


MOTION_DESCRIPTOR = "Lcom/spd/mod/mechanics/AutorunMotion;"


def supports_autorun_motion(target_index, game_prefix):
    trigger = target_index.get(injector.game_descriptor(game_prefix, "actors/buffs/TargetActTriggerBuff"))
    hero = target_index.get(injector.game_descriptor(game_prefix, "actors/hero/Hero"))
    if trigger is None or hero is None:
        return False
    flags = trigger.methods.get(("onTargetAct", "()V"), frozenset())
    return ("public" in flags and not flags.intersection({"final", "static"})
            and "->onTargetAct()V" in hero.text)


def patch_autorun_motion(text: str, hero_descriptor: str) -> str:
    hero = injector.SmaliClass.from_text(Path("Hero.smali"), text)
    flags = hero.methods.get(("act", "()Z"))
    if flags is None or flags.intersection({"static", "abstract", "native"}):
        raise injector.InjectError("Target Hero.act()Z is missing or not executable")
    start, end, block = injector.method_block(text, "act", "()Z")
    hook = f"Lcom/spd/mod/mechanics/ModAutorun;->onHeroAct({hero_descriptor})Z"
    if hook in block:
        raise injector.InjectError("Hero.act() already contains Autorun motion hook")
    insert_at, indent = _first_smali_instruction(block)
    block = (block[:insert_at]
             + f"{indent}invoke-static/range {{p0 .. p0}}, {hook}\n"
             + block[insert_at:])
    return text[:start] + block + text[end:]


def patch_last_stand_death(text: str, char_descriptor: str) -> str:
    """Intercept known Hero.die entries before native death side effects."""
    hero = injector.SmaliClass.from_text(Path("Hero.smali"), text)
    hook = f"Lcom/spd/mod/mechanics/ModLastStand;->preventDeath({char_descriptor})Z"
    count = 0
    for proto in ("(Ljava/lang/Object;)V", "()V"):
        flags = hero.methods.get(("die", proto))
        if flags is None:
            continue
        if flags.intersection({"static", "abstract", "native", "private"}):
            raise injector.InjectError("Target Hero.die" + proto + " is not executable")
        start, end, block = injector.method_block(text, "die", proto)
        if hook in block:
            raise injector.InjectError("Hero.die already contains Last Stand hook")
        local_count = _smali_local_register_count(block, proto, False)
        if local_count == 0 and not re.search(r"\bv\d+\b", block):
            block, _ = injector.allocate_local(block)
            local_count = 1
        if local_count < 1:
            raise injector.InjectError("Hero.die has no safe entry scratch register")
        insert_at, indent = _first_smali_instruction(block)
        # Insert outside any initial native try block or loop target.
        label = re.search(r"(?m)^[ \t]*:[\w$.-]+[ \t]*$", block[:insert_at])
        if label is not None:
            insert_at = label.start()
        guard = (
            f"{indent}# SMM Last Stand death guard\n"
            f"{indent}invoke-static/range {{p0 .. p0}}, {hook}\n"
            f"{indent}move-result v0\n"
            f"{indent}if-eqz v0, :smm_last_stand_native_death\n"
            f"{indent}return-void\n"
            f"{indent}:smm_last_stand_native_death\n"
        )
        text = text[:start] + block[:insert_at] + guard + block[insert_at:] + text[end:]
        count += 1
    if not count:
        raise injector.InjectError("Target has no supported Hero.die(Object) or Hero.die() entry")
    return text


def patch_last_stand_damage(text: str, char_descriptor: str) -> str:
    """Guard Char.damage's virtual death dispatch without changing its registers."""
    char = injector.SmaliClass.from_text(Path("Char.smali"), text)
    bridge = "smm$lastStandDeath"
    if any(name == bridge for name, _ in char.methods):
        raise injector.InjectError("Char already contains Last Stand death bridge")
    used = set()
    pattern = re.compile(
        r"(?m)^([ \t]*)invoke-virtual(/range)?(\s+\{[^}]+\},[ \t]*)"
        + re.escape(char_descriptor) + r"->die(\(Ljava/lang/Object;\)V|\(\)V)(?=[ \t]*(?:#.*)?$)"
    )
    for (name, proto), flags in char.methods.items():
        if name != "damage" or flags.intersection({"static", "abstract", "native"}):
            continue
        start, end, block = injector.method_block(text, name, proto)

        def replace(match):
            death_proto = match.group(4)
            used.add(death_proto)
            return (match.group(1) + "invoke-static" + (match.group(2) or "")
                    + match.group(3) + char_descriptor + "->" + bridge
                    + "(" + char_descriptor + death_proto[1:])

        text = text[:start] + pattern.sub(replace, block) + text[end:]
    if not used:
        raise injector.InjectError("Target Char.damage has no supported virtual death dispatch")
    hook = f"Lcom/spd/mod/mechanics/ModLastStand;->preventDeath({char_descriptor})Z"
    for proto in sorted(used):
        args = "{p0, p1}" if proto == "(Ljava/lang/Object;)V" else "{p0}"
        text += (
            f"\n.method private static synthetic {bridge}({char_descriptor}{proto[1:]}\n"
            "    .locals 1\n"
            f"    invoke-static {{p0}}, {hook}\n"
            "    move-result v0\n"
            "    if-nez v0, :smm_last_stand_recovered\n"
            f"    invoke-virtual {args}, {char_descriptor}->die{proto}\n"
            "    :smm_last_stand_recovered\n"
            "    return-void\n"
            ".end method\n"
        )
    return text


def write_last_stand_death_overlay(directory: Path) -> None:
    hero_descriptor = injector.game_descriptor(_current_game_prefix, "actors/hero/Hero")
    char_descriptor = injector.game_descriptor(_current_game_prefix, "actors/Char")
    donor = directory / "com/spd/mod/mechanics/ModLastStand.smali"
    if not donor.is_file():
        raise injector.InjectError("Missing ModLastStand payload")
    donor_class = injector.SmaliClass.parse(donor)
    if not {"public", "static"}.issubset(
            donor_class.methods.get(("preventDeath", f"({char_descriptor})Z"), frozenset())):
        raise injector.InjectError("Donor lacks ModLastStand.preventDeath(Char); rebuild the Injection Kit")
    for descriptor, patch in (
        (char_descriptor, lambda original: patch_last_stand_damage(original, char_descriptor)),
        (hero_descriptor, lambda original: patch_last_stand_death(original, char_descriptor)),
    ):
        target = _current_target_index.get(descriptor)
        if target is None:
            raise injector.InjectError("Missing Last Stand target class: " + descriptor)
        path = directory / Path(descriptor[1:-1] + ".smali")
        # Compose with existing combat and motion overlays.
        original = path.read_text(encoding="utf-8") if path.is_file() else target.text
        patched = patch(original)
        path.parent.mkdir(parents=True, exist_ok=True)
        path.write_text(patched, encoding="utf-8")
    injector.log("Last Stand Char.damage + Hero.die death guards: OK")


def write_autorun_motion_overlay(directory: Path) -> None:
    # Modern hosts already call the native TargetActTriggerBuff. Legacy hosts
    # get the same controller continuation at the entry to Hero.act.
    if (directory / Path(MOTION_DESCRIPTOR[1:-1] + ".smali")).is_file():
        return
    hero_descriptor = injector.game_descriptor(_current_game_prefix, "actors/hero/Hero")
    donor = directory / "com/spd/mod/mechanics/ModAutorun.smali"
    donor_class = injector.SmaliClass.parse(donor)
    if not {"public", "static"}.issubset(
            donor_class.methods.get(("onHeroAct", f"({hero_descriptor})Z"), frozenset())):
        raise injector.InjectError("Donor lacks ModAutorun.onHeroAct; rebuild the Injection Kit")
    target = _current_target_index[hero_descriptor]
    path = directory / Path(hero_descriptor[1:-1] + ".smali")
    # Preserve an existing Parry/direct-damage overlay of Hero.
    original = path.read_text(encoding="utf-8") if path.is_file() else target.text
    try:
        patched = patch_autorun_motion(original, hero_descriptor)
    except injector.InjectError as exc:
        injector.log("Optional Autorun motion skipped: " + str(exc))
        return
    path.parent.mkdir(parents=True, exist_ok=True)
    path.write_text(patched, encoding="utf-8")
    injector.log("Autorun legacy Hero.act motion hook: OK")


def build_full_debug_payload(
    donor_index: dict[str, injector.SmaliClass],
    target_index: dict[str, injector.SmaliClass],
):
    global _full_donor_payload
    if _CURRENT_DONOR_SENTINEL not in donor_index:
        raise injector.InjectError(
            "Injection Kit files are from different generations: the current "
            "inject_apk.py requires a donor containing ModLastStandTag, but "
            "smm-inject-donor.apk does not. Replace the entire Injection Kit "
            "together; do not mix newer scripts with an older donor."
        )
    if _current_game_prefix is None:
        raise injector.InjectError("Target game package was not initialized")
    if not supports_autorun_motion(target_index, _current_game_prefix):
        donor_index = {desc: item for desc, item in donor_index.items()
                       if desc != MOTION_DESCRIPTOR}
    _full_donor_payload = {
        desc: item
        for desc, item in donor_index.items()
        if desc.startswith(FULL_SMM_PREFIX)
    }
    donor_total = _full_donor_payload.get(injector.MOD_PARRY_RIPOSTE)
    if donor_total is None:
        raise injector.InjectError("SMM donor is missing ModParryRiposte")
    char_descriptor = injector.game_descriptor(_current_game_prefix, "actors/Char")
    rebased_total = injector.SmaliClass.from_text(
        donor_total.path,
        injector.rebase_smali_text(donor_total.text, _current_game_prefix),
    )
    required_parry_hooks = (
        ("onHitCheck", f"({char_descriptor}{char_descriptor})Z"),
        ("resolveDirectDamage", f"({char_descriptor}ILjava/lang/Object;){char_descriptor}"),
        ("defenseVerb", f"({char_descriptor})Ljava/lang/String;"),
    )
    for hook_name, hook_proto in required_parry_hooks:
        hook_flags = rebased_total.methods.get((hook_name, hook_proto))
        if hook_flags is None or not {"public", "static"}.issubset(hook_flags):
            raise injector.InjectError(
                "SMM donor ModParryRiposte lacks public static "
                f"{hook_name}{hook_proto}; rebuild donor from current source"
            )

    return _original_build_debug_payload(donor_index, target_index)


def build_no_legacy_modankh_store_payload(
    donor_index: dict[str, injector.SmaliClass],
) -> dict[str, injector.SmaliClass]:
    """ModAnkh now uses the normal full SMM payload directly; no dedicated store family exists."""
    return {}


def full_payload_compatibility_errors(
    payload: dict[str, injector.SmaliClass],
    target_index: dict[str, injector.SmaliClass],
    allowed_target_prefixes: tuple[str, ...] = injector.TARGET_API_PREFIXES,
):
    game_prefix = allowed_target_prefixes[0]
    support = injector.rebase_smali_payload(_full_donor_payload, game_prefix)
    augmented = dict(target_index)
    augmented.update(support)
    allowed = allowed_target_prefixes + (FULL_SMM_PREFIX,)
    return _original_payload_compatibility_errors(payload, augmented, allowed)


def adapt_modankh(
    text: str,
    target_index: dict[str, injector.SmaliClass],
    item_descriptor: str = injector.ITEM,
    hero_descriptor: str = injector.HERO,
) -> tuple[str, list[str]]:
    if _current_abi_profile is None:
        raise injector.InjectError("Target ABI profile was not initialized")

    capability = _current_abi_profile.get("item.setCurrent")
    if capability.strategy == ABI_DIRECT:
        return text, []
    if capability.strategy not in {ABI_REWRITE, ABI_STRUCTURAL}:
        raise injector.InjectError(
            "Item.setCurrent(Hero) has no compatible target ABI strategy"
        )

    pattern = re.compile(
        r"(?m)^(?P<indent>\s*)invoke-virtual(?P<range>/range)?\s+"
        r"\{(?P<args>[^}]*)\},\s*"
        r"L[^;\s]+;->setCurrent\("
        + re.escape(hero_descriptor)
        + r"\)V\s*$"
    )
    matches = list(pattern.finditer(text))
    if not matches:
        return text, []

    user_field = capability.data["user_field"]
    item_field = capability.data["item_field"]

    def registers(m: re.Match[str]) -> tuple[str, str]:
        raw = m.group("args").strip()
        if m.group("range"):
            parts = [part.strip() for part in raw.split("..")] 
            if len(parts) != 2:
                raise injector.InjectError("Unexpected ModAnkh setCurrent register range")
            start, end = parts
            sm = re.fullmatch(r"([vp])(\d+)", start)
            em = re.fullmatch(r"([vp])(\d+)", end)
            if (
                sm is None
                or em is None
                or sm.group(1) != em.group(1)
                or int(em.group(2)) != int(sm.group(2)) + 1
            ):
                raise injector.InjectError("Unexpected ModAnkh setCurrent register range")
            return start, end

        args = [part.strip() for part in raw.split(",")]
        if len(args) != 2:
            raise injector.InjectError("Unexpected ModAnkh setCurrent register form")
        return args[0], args[1]

    def repl(m: re.Match[str]) -> str:
        this_reg, hero_reg = registers(m)
        ind = m.group("indent")
        return (
            f"{ind}sput-object {hero_reg}, {item_descriptor}->{user_field}:{hero_descriptor}\n"
            f"{ind}sput-object {this_reg}, {item_descriptor}->{item_field}:{item_descriptor}"
        )

    text2, count = pattern.subn(repl, text)
    return text2, [
        f"adapted {count} Item.setCurrent(Hero) call(s) using {capability.strategy} ABI strategy"
    ]


def find_wndgame_instead_of_dungeon(root: Path, descriptor: str):
    global _pending_char_overlay, _pending_buff_click_patch
    if descriptor.endswith("/Dungeon;"):
        game_prefix = descriptor[:-len("Dungeon;")]
        char_descriptor = game_prefix + "actors/Char;"
        _, char_path = _original_find_class(root, char_descriptor)
        _pending_char_overlay = (
            char_descriptor,
            char_path.read_text(encoding="utf-8", errors="replace"),
        )
        wnd_game = game_prefix + "windows/WndGame;"
        return _original_find_class(root, wnd_game)
    return _original_find_class(root, descriptor)


def patch_wndgame(text: str, *_unused: str) -> str:
    start, end, block = injector.method_block(text, "<init>", "()V")
    if "Lcom/spd/mod/ModGame;->installInjectedMenu(Ljava/lang/Object;)V" in block:
        raise injector.InjectError("WndGame already contains SMM menu injection")

    anchor_re = re.compile(
        r"(?m)^(?P<line>\s*invoke-direct(?:/range)?\s+\{p0\},\s*"
        r"L[^;]+;-><init>\(\)V\s*)$"
    )
    matches = list(anchor_re.finditer(block))
    if len(matches) != 1:
        raise injector.InjectError(
            "WndGame.<init>() does not contain exactly one super() anchor; "
            "refusing heuristic patch"
        )

    match = matches[0]
    indent = re.match(r"\s*", match.group("line")).group(0)
    injected = (
        "\n"
        f"{indent}# SMM menu injection\n"
        f"{indent}invoke-static {{p0}}, Lcom/spd/mod/ModGame;"
        "->installInjectedMenu(Ljava/lang/Object;)V"
    )
    patched = block[:match.end()] + injected + block[match.end():]
    return text[:start] + patched + text[end:]


def _first_smali_instruction(block: str) -> tuple[int, str]:
    offset = 0
    saw_registers = False
    in_annotation = False
    for line in block.splitlines(keepends=True):
        stripped = line.strip()
        if not saw_registers:
            if re.match(r"\.(?:locals|registers)\b", stripped):
                saw_registers = True
            offset += len(line)
            continue

        if in_annotation:
            if stripped == ".end annotation":
                in_annotation = False
            offset += len(line)
            continue
        if stripped.startswith(".annotation"):
            in_annotation = True
            offset += len(line)
            continue
        if (
            not stripped
            or stripped.startswith("#")
            or stripped.startswith(".")
            or stripped.startswith(":")
        ):
            offset += len(line)
            continue

        indent = line[:len(line) - len(line.lstrip())]
        return offset, indent

    raise injector.InjectError("Char.attack has no executable instruction")


def patch_char_instant_kill(
    text: str,
    char_descriptor: str,
    proto: str | None = None,
) -> str:
    if proto is None:
        char_class = injector.SmaliClass.from_text(Path("Char.smali"), text)
        proto, detail = _terminal_char_attack_proto(char_class, char_descriptor)
        if proto is None:
            raise injector.InjectError(
                "Unable to identify terminal Char.attack overload: " + detail
            )

    start, end, block = injector.method_block(text, "attack", proto)
    resolve_hook = (
        "Lcom/spd/mod/mechanics/ModInstantKill;->resolveSuccessfulAttack("
        f"{char_descriptor}{char_descriptor})Z"
    )
    begin_hook = (
        "Lcom/spd/mod/mechanics/ModInstantKill;->beginAttack("
        f"{char_descriptor}{char_descriptor})V"
    )
    finish_hook = (
        "Lcom/spd/mod/mechanics/ModInstantKill;->finishAttack(Z)V"
    )
    if (
        resolve_hook in block
        or begin_hook in block
        or finish_hook in block
    ):
        raise injector.InjectError(
            "Char.attack already contains SMM Instant Kill hook"
        )

    # Every native return balances exactly one beginAttack call. The return value
    # itself is safe to pass even if R8 reused p0/p1 in the method body.
    return_re = re.compile(
        r"(?m)^(?P<indent>[ \t]*)return\s+(?P<reg>[vp]\d+)"
        r"(?P<tail>[ \t]*(?:#.*)?)$"
    )
    return_count = 0

    def add_finish_hook(match: re.Match[str]) -> str:
        nonlocal return_count
        return_count += 1
        indent = match.group("indent")
        reg = match.group("reg")
        tail = match.group("tail")
        return (
            f"{indent}# SMM Instant Kill attack-context completion\n"
            f"{indent}invoke-static/range {{{reg} .. {reg}}}, {finish_hook}\n"
            f"{indent}return {reg}{tail}"
        )

    block = return_re.sub(add_finish_hook, block)
    if return_count == 0:
        raise injector.InjectError(
            "Terminal Char.attack has no normal boolean return for Instant Kill"
        )

    entry_at, entry_indent = _first_smali_instruction(block)
    prologue = (
        f"{entry_indent}# SMM Instant Kill attack-context entry\n"
        f"{entry_indent}invoke-static/range {{p0 .. p1}}, {begin_hook}\n\n"
    )
    block = block[:entry_at] + prologue + block[entry_at:]

    return text[:start] + block + text[end:]


def patch_char_hit(
    text: str,
    char_descriptor: str,
    method_name: str | None = None,
    proto: str | None = None,
    *,
    force: bool = True,
    parry: bool = False,
) -> str:
    if not force and not parry:
        return text

    method_name = method_name or "hit"
    proto = proto or f"({char_descriptor}{char_descriptor}FZ)Z"
    if not proto.startswith(f"({char_descriptor}{char_descriptor}") or not proto.endswith(")Z"):
        raise injector.InjectError(
            "Combat hit hook target must be a boolean static method whose first two "
            "parameters are attacker and defender Char values"
        )
    start, end, block = injector.method_block(text, method_name, proto)
    if _smali_local_register_count(block, proto, True) < 1:
        raise injector.InjectError(
            "Combat hit hook target has no safe entry scratch register"
        )

    force_hook = (
        "Lcom/spd/mod/mechanics/ModForceHit;->forceHitCheck("
        f"{char_descriptor}{char_descriptor})Z"
    )
    parry_hook = (
        "Lcom/spd/mod/mechanics/ModParryRiposte;->onHitCheck("
        f"{char_descriptor}{char_descriptor})Z"
    )
    if force and force_hook in block:
        raise injector.InjectError("Char.hit already contains SMM Force Hit hook")
    if parry and parry_hook in block:
        raise injector.InjectError("Char.hit already contains SMM Parry/Riposte hook")

    insert_at, indent = _first_smali_instruction(block)
    parts = []

    if parry:
        parts.extend([
            f"{indent}# SMM unified Parry/Riposte hit observation\n",
            f"{indent}invoke-static/range {{p0 .. p1}}, {parry_hook}\n",
            f"{indent}move-result v0\n",
        ])

        if force:
            parts.extend([
                f"{indent}if-eqz v0, :smm_parry_riposte_no_parry\n",
                f"{indent}# Force Hit overrides Parry but not Riposte observation\n",
                f"{indent}invoke-static/range {{p0 .. p1}}, {force_hook}\n",
                f"{indent}move-result v0\n",
                f"{indent}if-eqz v0, :smm_parry_riposte_return_miss\n",
                f"{indent}const/4 v0, 0x1\n",
                f"{indent}return v0\n",
                f"{indent}:smm_parry_riposte_return_miss\n",
                f"{indent}const/4 v0, 0x0\n",
                f"{indent}return v0\n",
                f"{indent}:smm_parry_riposte_no_parry\n",
                f"{indent}invoke-static/range {{p0 .. p1}}, {force_hook}\n",
                f"{indent}move-result v0\n",
                f"{indent}if-eqz v0, :smm_combat_hit_native\n",
                f"{indent}const/4 v0, 0x1\n",
                f"{indent}return v0\n",
                f"{indent}:smm_combat_hit_native\n",
            ])
        else:
            parts.extend([
                f"{indent}if-eqz v0, :smm_combat_hit_native\n",
                f"{indent}const/4 v0, 0x0\n",
                f"{indent}return v0\n",
                f"{indent}:smm_combat_hit_native\n",
            ])
    elif force:
        parts.extend([
            f"{indent}# SMM Force Hit pre-defense hook\n",
            f"{indent}invoke-static/range {{p0 .. p1}}, {force_hook}\n",
            f"{indent}move-result v0\n",
            f"{indent}if-eqz v0, :smm_combat_hit_native\n",
            f"{indent}const/4 v0, 0x1\n",
            f"{indent}return v0\n",
            f"{indent}:smm_combat_hit_native\n",
        ])

    parts.append("\n")
    patched = block[:insert_at] + "".join(parts) + block[insert_at:]
    return text[:start] + patched + text[end:]

def write_combat_call_overlays(
    directory: Path,
    *,
    parry: bool,
    force: bool,
) -> None:
    global _pending_parry_feedback_overlays, _pending_parry_feedback_rewrite_count
    global _pending_direct_damage_overlays, _pending_direct_damage_hook_count

    overlays: dict[str, str] = {}
    if parry:
        # Direct-damage overlays are derived from feedback overlays, so later
        # replacement preserves both changes when one class needs both.
        overlays.update(_pending_parry_feedback_overlays)
        overlays.update(_pending_direct_damage_overlays)

    char_descriptor = (
        _pending_char_overlay[0]
        if _pending_char_overlay is not None
        else None
    )
    for descriptor, patched in sorted(overlays.items()):
        # Char is emitted by the dedicated attack/hit pipeline so all Char
        # changes live in one overlay class.
        if descriptor == char_descriptor:
            continue
        output = directory / Path(descriptor[1:-1] + ".smali")
        if output.exists():
            raise injector.InjectError(
                "Injection staging already contains combat caller class: "
                + descriptor
            )
        output.parent.mkdir(parents=True, exist_ok=True)
        output.write_text(patched, encoding="utf-8")

    if parry and _pending_parry_feedback_rewrite_count:
        injector.log(
            "Routed Parry feedback in "
            + str(_pending_parry_feedback_rewrite_count)
            + " hit-caller defenseVerb call(s): OK"
        )
    if parry and _pending_direct_damage_hook_count:
        injector.log(
            "Hooked direct-damage Parry/Riposte in "
            + str(_pending_direct_damage_hook_count)
            + " Char damage override(s): OK"
        )

def write_action_name_overlay(directory: Path) -> None:
    global _pending_action_name_overlay
    if _pending_action_name_overlay is None:
        return
    if _current_game_prefix is None:
        raise injector.InjectError("Target game package was not initialized")

    descriptor, original_text = _pending_action_name_overlay
    patched = action_name.patch(
        injector, original_text, descriptor, _current_game_prefix
    )
    output = directory / Path(descriptor[1:-1] + ".smali")
    if output.exists():
        raise injector.InjectError(
            "Overlay already contains target WndUseItem class: " + descriptor
        )
    output.parent.mkdir(parents=True, exist_ok=True)
    output.write_text(patched, encoding="utf-8")


def write_buff_click_patch(
    directory: Path,
    *,
    parry: bool,
    instant: bool,
    force: bool,
    assassinate: bool,
    autorun: bool,
    enemy_surge: bool,
) -> None:
    global _pending_buff_click_patch
    if _pending_buff_click_patch is None:
        raise injector.InjectError(
            "SMM BuffIndicator click patch source was not captured"
        )
    if _current_game_prefix is None:
        raise injector.InjectError("Target game package was not initialized")

    descriptor, original_text = _pending_buff_click_patch
    handlers = buff_click.selected_handlers(
        parry=parry,
        instant=instant,
        force=force,
        assassinate=assassinate,
        autorun=autorun,
        enemy_surge=enemy_surge,
    )
    patched = buff_click.patch(
        injector,
        original_text,
        descriptor,
        _current_game_prefix,
        handlers,
    )
    output = directory / Path(descriptor[1:-1] + ".smali")
    if output.exists():
        raise injector.InjectError(
            "Injection staging already contains target BuffIndicator button class: "
            + descriptor
        )
    output.parent.mkdir(parents=True, exist_ok=True)
    output.write_text(patched, encoding="utf-8")


def compile_smali_with_char_hook(
    java: Path,
    smali_jar: Path,
    directory: Path,
    output: Path,
    api: int,
) -> None:
    global _pending_char_overlay, _pending_buff_click_patch, _current_target_index
    global _pending_action_name_overlay
    global _pending_parry_feedback_overlays, _pending_parry_feedback_rewrite_count
    global _pending_direct_damage_overlays, _pending_direct_damage_hook_count
    if _pending_char_overlay is None:
        raise injector.InjectError("Char.attack overlay source was not captured")
    if _current_abi_profile is None:
        raise injector.InjectError("Target ABI profile was not initialized")

    capability = _current_abi_profile.get("char.incomingAttackHook")
    proto = capability.data.get("proto")
    if not proto:
        raise injector.InjectError("Target Char.attack ABI profile did not preserve its descriptor")

    hit_capability = _current_abi_profile.get("char.hitHook")
    hit_method = hit_capability.data.get("method")
    hit_proto = hit_capability.data.get("proto")
    if not hit_method or not hit_proto:
        raise injector.InjectError(
            "Target hit-check ABI profile did not preserve its hook"
        )

    char_descriptor, original_char = _pending_char_overlay
    patched_char = original_char
    patched_char = patch_char_instant_kill(
        patched_char,
        char_descriptor,
        proto,
    )

    # Parry/Riposte is resolved only at the selected hit-check entry.
    patched_char = patch_char_hit(
        patched_char,
        char_descriptor,
        hit_method,
        hit_proto,
        force=True,
        parry=True,
    )
    feedback_index = dict(_current_target_index)
    feedback_index[char_descriptor] = injector.SmaliClass.from_text(
        Path("Char.smali"),
        patched_char,
    )
    patched_char, char_feedback_count = rewrite_parry_feedback_in_hit_callers(
        patched_char,
        feedback_index,
        char_descriptor,
        hit_method,
        hit_proto,
    )
    char_item = injector.SmaliClass.from_text(Path("Char.smali"), patched_char)
    char_damage_flags = char_item.methods.get(("damage", "(ILjava/lang/Object;)V"))
    if (
        char_damage_flags is not None
        and "static" not in char_damage_flags
        and "abstract" not in char_damage_flags
        and "native" not in char_damage_flags
    ):
        patched_char = patch_direct_damage_entry(
            patched_char,
            char_descriptor,
            char_descriptor,
        )
    char_output = directory / Path(char_descriptor[1:-1] + ".smali")
    if char_output.exists():
        raise injector.InjectError(
            f"Overlay already contains target Char class: {char_descriptor}"
        )
    char_output.parent.mkdir(parents=True, exist_ok=True)
    char_output.write_text(patched_char, encoding="utf-8")
    injector.log(
        f"Char.attack Instant Kill force-entry + attack-context return hooks ({proto}): OK"
    )
    injector.log(
        "Unified Force Hit + Parry/Riposte hit hook "
        f"{hit_method}{hit_proto} ({hit_capability.strategy}): OK"
    )
    if char_feedback_count:
        injector.log(
            "Routed Parry feedback in "
            + str(char_feedback_count)
            + " Char hit-caller defenseVerb call(s): OK"
        )

    write_combat_call_overlays(directory, parry=True, force=True)
    write_autorun_motion_overlay(directory)
    write_last_stand_death_overlay(directory)
    write_action_name_overlay(directory)
    write_buff_click_patch(
        directory,
        parry=True,
        instant=True,
        force=True,
        assassinate=True,
        autorun=True,
        enemy_surge=True,
    )

    try:
        _original_compile_smali(java, smali_jar, directory, output, api)
    finally:
        _pending_char_overlay = None
        _pending_buff_click_patch = None
        _pending_action_name_overlay = None
        _pending_parry_feedback_overlays = {}
        _pending_parry_feedback_rewrite_count = 0
        _pending_direct_damage_overlays = {}
        _pending_direct_damage_hook_count = 0
        _current_target_index = {}


def _host_elf_machines() -> set[int] | None:
    machine = platform.machine().lower()
    if machine in {"x86_64", "amd64"}:
        return {62}
    if machine in {"aarch64", "arm64"}:
        return {183}
    if machine in {"arm", "armv7l", "armv8l"}:
        return {40}
    if machine in {"x86", "i386", "i486", "i586", "i686"}:
        return {3}
    return None


def _elf_machine(path: Path) -> int | None:
    try:
        header = path.read_bytes()[:20]
    except OSError:
        return None
    if len(header) < 20 or header[:4] != b"\x7fELF":
        return None
    if header[5] == 1:
        endian = "<"
    elif header[5] == 2:
        endian = ">"
    else:
        return None
    return struct.unpack(endian + "H", header[18:20])[0]


def _native_tool_matches_host(path: Path) -> bool:
    machine = _elf_machine(path)
    accepted = _host_elf_machines()
    return machine is None or accepted is None or machine in accepted


def _alignment_for_entry(info: zipfile.ZipInfo) -> int:
    if info.compress_type != zipfile.ZIP_STORED:
        return 1
    if info.filename.lower().endswith(".so"):
        return PORTABLE_ZIPALIGN_SO
    return PORTABLE_ZIPALIGN_DEFAULT


def _normalize_zip_extra(extra: bytes, filename: str) -> bytes:
    """Preserve complete ZIP extra records while dropping 1-3 trailing padding bytes."""
    offset = 0
    length = len(extra)
    while offset + 4 <= length:
        _field_id, payload_size = struct.unpack_from("<HH", extra, offset)
        end = offset + 4 + payload_size
        if end > length:
            raise injector.InjectError(
                f"Malformed ZIP extra field while aligning {filename}"
            )
        offset = end
    return extra[:offset]


def _add_alignment_extra(
    info: zipfile.ZipInfo,
    header_offset: int,
    alignment: int,
) -> None:
    if alignment <= 1:
        return
    base_data_offset = header_offset + len(info.FileHeader(zip64=False))
    needed = (-base_data_offset) % alignment
    if needed == 0:
        return

    # A ZIP extra-field record needs a four-byte id/length header. If the exact
    # padding is smaller than that, add one complete alignment unit; modulo is
    # unchanged and the resulting extra record remains structurally valid.
    total = needed if needed >= 4 else needed + alignment
    payload_size = total - 4
    padding = (
        struct.pack("<HH", PORTABLE_ZIPALIGN_EXTRA_ID, payload_size)
        + (b"\0" * payload_size)
    )
    if len(info.extra) + len(padding) > 0xFFFF:
        raise injector.InjectError(
            f"Cannot align ZIP entry with oversized extra field: {info.filename}"
        )
    info.extra += padding


def _verify_portable_zip_alignment(path: Path) -> None:
    with zipfile.ZipFile(path, "r") as zf, path.open("rb") as raw:
        bad = zf.testzip()
        if bad:
            raise injector.InjectError(f"Portable zipalign produced corrupt entry: {bad}")
        for info in zf.infolist():
            alignment = _alignment_for_entry(info)
            if alignment <= 1:
                continue
            raw.seek(info.header_offset + 26)
            lengths = raw.read(4)
            if len(lengths) != 4:
                raise injector.InjectError(
                    f"Portable zipalign cannot read local header: {info.filename}"
                )
            name_len, extra_len = struct.unpack("<HH", lengths)
            data_offset = info.header_offset + 30 + name_len + extra_len
            if data_offset % alignment:
                raise injector.InjectError(
                    f"Portable zipalign failed for {info.filename}: "
                    f"offset {data_offset} is not {alignment}-byte aligned"
                )


def _portable_zipalign(source: Path, output: Path) -> None:
    output.unlink(missing_ok=True)
    with zipfile.ZipFile(source, "r") as zin, zipfile.ZipFile(
        output,
        "w",
        allowZip64=True,
    ) as zout:
        zout.comment = zin.comment
        for source_info in zin.infolist():
            info = copy.copy(source_info)
            # Some APK repackers leave 1-3 raw padding bytes at the end of a
            # central-directory extra field. Python tolerates those bytes while
            # reading the source, but appending another extra-field record turns
            # the old padding into the start of a bogus record. Preserve every
            # complete record and discard only that trailing padding before adding
            # our alignment record.
            info.extra = _normalize_zip_extra(info.extra, info.filename)
            alignment = _alignment_for_entry(info)
            if alignment > 1:
                _add_alignment_extra(info, zout.fp.tell(), alignment)
            zout.writestr(info, zin.read(source_info))
    _verify_portable_zip_alignment(output)


def _apksigner_jar(apksigner: Path) -> Path | None:
    candidate = apksigner.parent / "lib" / "apksigner.jar"
    return candidate if candidate.is_file() else None


def _run_apksigner(tools: injector.AndroidTools, args: Sequence[object]) -> None:
    try:
        injector.run([tools.apksigner, *args])
        return
    except OSError as exc:
        if exc.errno not in {errno.ENOEXEC, errno.EACCES}:
            raise

    jar = _apksigner_jar(tools.apksigner)
    java = shutil.which("java")
    if jar is None or java is None:
        raise injector.InjectError(
            "apksigner launcher cannot execute on this host and no usable "
            "lib/apksigner.jar + java fallback is available"
        )
    injector.log("apksigner launcher is not executable on this host; using its Java JAR")
    injector.run([java, "-jar", jar, *args])


def portable_sign_apk(
    tools: injector.AndroidTools,
    unsigned: Path,
    output: Path,
    keystore: Path,
    storepass: str,
    alias: str,
    keypass: str,
) -> None:
    aligned = output.with_suffix(".aligned.apk")
    aligned.unlink(missing_ok=True)

    native_zipalign = _native_tool_matches_host(tools.zipalign)
    if native_zipalign:
        try:
            injector.run([tools.zipalign, "-p", "-f", "4", unsigned, aligned])
        except OSError as exc:
            if exc.errno not in {errno.ENOEXEC, errno.EACCES}:
                raise
            native_zipalign = False
            aligned.unlink(missing_ok=True)

    if not native_zipalign:
        machine = _elf_machine(tools.zipalign)
        host = platform.machine() or "unknown"
        detail = f" ELF machine {machine}" if machine is not None else ""
        injector.log(
            f"Native zipalign{detail} cannot execute on host {host}; "
            "using built-in portable ZIP aligner"
        )
        _portable_zipalign(unsigned, aligned)

    sign_args: list[object] = [
        "sign",
        "--ks",
        keystore,
        "--ks-pass",
        f"pass:{storepass}",
        "--ks-key-alias",
        alias,
        "--key-pass",
        f"pass:{keypass}",
        "--v4-signing-enabled",
        "false",
        "--out",
        output,
        aligned,
    ]
    _run_apksigner(tools, sign_args)
    aligned.unlink(missing_ok=True)
    _run_apksigner(tools, ["verify", "--verbose", output])


def output_path(target: Path) -> Path:
    return target.with_name(target.stem + "-SMM" + (target.suffix or ".apk"))


def print_help() -> None:
    print(
        "usage: inject_apk.py TARGET.apk [--out OUTPUT.apk] [options]\n\n"
        "Inject SMM into an SPD-derived APK using smm-inject-donor.apk beside this script.\n\n"
        "options:\n"
        "  --ankh-only         inject ModAnkh + Last Stand/Tag core; add Parry/Riposte, Instant Kill, Force Hit, Assassinate, Autorun, and Enemy Surge when compatible\n"
        "  --out PATH          output APK (default: <target>-SMM.apk, or -SMM-Ankh with --ankh-only)\n"
        "  --cache PATH        injector tool cache\n"
        "  --offline           do not download missing tools\n"
        "  --keep-work         keep temporary work files\n"
        "  --keystore PATH     signing keystore (default: smm-inject.keystore beside donor)\n"
        "  --keystore-pass S   keystore password\n"
        "  --key-alias NAME    signing key alias\n"
        "  --key-pass S        signing key password\n"
        "  -h, --help          show this help"
    )


def _translate_core_error(exc: injector.InjectError) -> injector.InjectError:
    message = str(exc)
    if message.startswith("Donor debug payload is not self-contained for this target"):
        if _ankh_only_mode:
            return injector.InjectError(
                "ModAnkh-only payload still has unresolved target API references; "
                "no reliable compatibility adapter is available."
            )
        return injector.InjectError(
            "Full SMM payload is incompatible with this target. "
            "If only the narrow ModAnkh payload is needed, retry with --ankh-only."
        )
    return exc


injector.detect_target_game_prefix = detect_target_game_prefix
injector.build_debug_payload = build_full_debug_payload
injector.build_modankh_store_payload = build_no_legacy_modankh_store_payload
injector.payload_compatibility_errors = full_payload_compatibility_errors
injector.adapt_modankh = adapt_modankh
injector.find_class = find_wndgame_instead_of_dungeon
injector.patch_dungeon = patch_wndgame
injector.compile_smali = compile_smali_with_char_hook
injector.ensure_debug_keystore = ensure_inject_keystore
injector.sign_apk = portable_sign_apk
injector.output_path = output_path


def main(argv: Sequence[str] | None = None) -> int:
    global _ankh_only_mode
    args = list(sys.argv[1:] if argv is None else argv)
    if not args or "-h" in args or "--help" in args:
        print_help()
        return 0 if args else 2

    _ankh_only_mode = "--ankh-only" in args
    args = [arg for arg in args if arg != "--ankh-only"]
    if _ankh_only_mode:
        import _inject_apk_ankh

        _inject_apk_ankh.configure(sys.modules[__name__])
        injector.step("Injection mode")
        injector.log("ModAnkh only (core: Store + Loot + Console + Last Stand + Tag; optional: Parry/Riposte, Instant Kill, Force Hit, Assassinate, Autorun, Enemy Surge)")
    else:
        injector.step("Injection mode")
        injector.log("Full SMM")

    if not DEFAULT_DONOR.is_file():
        raise injector.InjectError(f"SMM donor APK not found beside injector: {DEFAULT_DONOR}")
    try:
        return injector.main([str(DEFAULT_DONOR), *args])
    except injector.InjectError as exc:
        translated = _translate_core_error(exc)
        if translated is exc:
            raise
        raise translated from exc


if __name__ == "__main__":
    try:
        raise SystemExit(main())
    except injector.InjectError as exc:
        print(f"\nError: {exc}", file=sys.stderr)
        raise SystemExit(2)
