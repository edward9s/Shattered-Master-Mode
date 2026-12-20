"""Regression tests for the narrow-injection new-hero hook."""
import itertools
import shutil
import subprocess
import sys
import tempfile
import unittest
import zipfile
from pathlib import Path
from types import SimpleNamespace

sys.path.insert(0, str(Path(__file__).resolve().parents[1] / "scripts"))

import _inject_apk_core as apk
from _inject_apk_ankh import configure
import inject_jar as jar


GAME = "fork/game"
BUFFS = ["com/spd/mod/mechanics/ModLastStand", *(
    name.removesuffix(".class") for name in jar.ANKH_OPTIONAL_ROOTS.values()
)]


class InitialBuffTests(unittest.TestCase):
    def test_apk_uses_exact_buff_list_after_init_hero(self):
        hero = f"L{GAME}/actors/hero/Hero;"
        hero_class = f"L{GAME}/actors/hero/HeroClass;"
        dungeon = f""".class public L{GAME}/Dungeon;
.super Ljava/lang/Object;
.method public static init()V
    .locals 20
    invoke-virtual/range {{v18 .. v19}}, {hero_class}->initHero({hero})V
    return-void
.end method
.method public static load()V
    .locals 0
    return-void
.end method
"""
        for selected in itertools.chain.from_iterable(
            itertools.combinations(BUFFS[1:], size) for size in range(len(BUFFS))
        ):
            initial = [f"L{name};" for name in (BUFFS[0], *selected)]
            result = apk.patch_dungeon(dungeon, hero_class, hero, initial)
            with self.subTest(selected=selected):
                self.assertEqual(result.count("->affect("), len(initial))
                self.assertEqual(result.count("->smmAttachInitialBuffs()V"), 1)
                self.assertIn(".locals 20", result)
                self.assertNotIn(apk.MOD_ANKH, result)
                self.assertLess(result.index("->initHero("), result.index("->smmAttachInitialBuffs()V"))
                for name in BUFFS:
                    self.assertEqual(f"L{name};" in result, f"L{name};" in initial)
                with self.assertRaises(apk.InjectError):
                    apk.patch_dungeon(result, hero_class, hero, initial)

    def test_apk_drops_optional_buff_when_combat_hook_is_unavailable(self):
        prefix = f"L{GAME}/"
        dungeon = prefix + "Dungeon;"
        hero = prefix + "actors/hero/Hero;"
        hero_class = prefix + "actors/hero/HeroClass;"
        buff = prefix + "actors/buffs/Buff;"
        char = prefix + "actors/Char;"
        last_stand, parry, autorun = (f"L{BUFFS[i]};" for i in (0, 1, 5))
        with tempfile.TemporaryDirectory() as directory:
            overlay = Path(directory)

            def path_for(descriptor):
                path = overlay / (descriptor[1:-1] + ".smali")
                path.parent.mkdir(parents=True, exist_ok=True)
                return path

            dungeon_path = path_for(dungeon)
            original = f"""\
.class public {dungeon}
.super Ljava/lang/Object;
.field public static hero:{hero}
.method public static init()V
    .locals 2
    invoke-virtual {{v0, v1}}, {hero_class}->initHero({hero})V
    return-void
.end method
"""
            buff_api = f"""\
.class public {buff}
.super Ljava/lang/Object;
.method public static affect({char}Ljava/lang/Class;){buff}
    .locals 1
    const/4 v0, 0x0
    return-object v0
.end method
"""
            index = {
                dungeon: apk.SmaliClass.from_text(dungeon_path, original),
                buff: apk.SmaliClass.from_text(path_for(buff), buff_api),
            }
            for descriptor in (last_stand, parry, autorun):
                path_for(descriptor).touch()

            click_flags = {}
            death_hooks = []
            injector = SimpleNamespace(**vars(apk))
            mode = SimpleNamespace(
                injector=injector, FULL_SMM_PREFIX="Lcom/spd/mod/",
                _original_find_class=apk.find_class,
                _original_patch_dungeon=apk.patch_dungeon,
                _original_compile_smali=lambda *args: None,
                _current_target_index=index, _current_game_prefix=prefix,
                _current_abi_profile=object(), _pending_char_overlay=None,
                _ankh_parry_riposte_enabled=True,
                _ankh_autorun_enabled=True,
                _ankh_core_payload_descriptors={last_stand},
                _ankh_optional_payload_descriptors={"parry": {parry}, "autorun": {autorun}},
                write_action_name_overlay=lambda *args: None,
                write_autorun_motion_overlay=lambda *args: None,
                write_last_stand_death_overlay=lambda *args: death_hooks.append(True),
                write_buff_click_patch=lambda _, **flags: click_flags.update(flags),
            )
            configure(mode)
            dungeon_path.write_text(injector.patch_dungeon(original, hero_class, hero))
            injector.compile_smali(None, None, overlay, None, 23)
            result = dungeon_path.read_text()
            self.assertIn(last_stand, result)
            self.assertIn(autorun, result)
            self.assertNotIn(parry, result)
            self.assertFalse(path_for(parry).exists())
            self.assertFalse(click_flags["parry"])
            self.assertTrue(click_flags["autorun"])
            self.assertEqual(death_hooks, [True])

    @unittest.skipUnless(shutil.which("java"), "JDK required for JAR bytecode test")
    def test_jar_attaches_only_selected_buffs(self):
        java = Path(shutil.which("java"))
        javac = [shutil.which("javac")] if shutil.which("javac") else [
            str(java), "-m", "jdk.compiler/com.sun.tools.javac.Main"
        ]
        with tempfile.TemporaryDirectory() as directory:
            work = Path(directory)
            source = work / "src"
            classes = work / "classes"
            classes.mkdir()
            sources = {
                f"{GAME}/actors/Char": """
                    package fork.game.actors;
                    public class Char {
                        public final java.util.List<String> log = new java.util.ArrayList<>();
                    }
                """,
                f"{GAME}/actors/hero/Hero": """
                    package fork.game.actors.hero;
                    public class Hero extends fork.game.actors.Char {}
                """,
                f"{GAME}/actors/hero/HeroClass": """
                    package fork.game.actors.hero;
                    public class HeroClass {
                        public void initHero(Hero hero) { hero.log.add("initHero"); }
                    }
                """,
                f"{GAME}/actors/buffs/Buff": """
                    package fork.game.actors.buffs;
                    import fork.game.actors.Char;
                    public class Buff {
                        public static <T extends Buff> T affect(Char ch, Class<T> kind)
                                throws Exception {
                            ch.log.add(kind.getSimpleName());
                            return kind.getDeclaredConstructor().newInstance();
                        }
                    }
                """,
                f"{GAME}/items/Item": """
                    package fork.game.items;
                    public class Item {
                        public static void setCurrent(fork.game.actors.hero.Hero hero) {}
                        public boolean collect() { fork.game.Dungeon.hero.log.add("item"); return true; }
                    }
                """,
                f"{GAME}/items/Ankh": """
                    package fork.game.items;
                    public class Ankh extends Item {}
                """,
                f"{GAME}/Dungeon": """
                    package fork.game;
                    import fork.game.actors.hero.*;
                    public class Dungeon {
                        public static Hero hero;
                        public static void init() {
                            hero = new Hero();
                            new HeroClass().initHero(hero);
                            hero.log.add("initDone");
                        }
                        public static void load() { hero.log.add("load"); }
                        public static void main(String[] args) {
                            init();
                            load();
                            System.out.println(String.join(",", hero.log));
                        }
                    }
                """,
                "com/spd/mod/items/ModAnkh": """
                    package com.spd.mod.items;
                    public class ModAnkh extends fork.game.items.Ankh {}
                """,
            }
            for buff in BUFFS:
                name = buff.rsplit("/", 1)[1]
                sources[buff] = (
                    f"package com.spd.mod.mechanics; "
                    f"public class {name} extends fork.game.actors.buffs.Buff {{}}"
                )
            paths = []
            for name, content in sources.items():
                path = source / f"{name}.java"
                path.parent.mkdir(parents=True, exist_ok=True)
                path.write_text(content, encoding="utf-8")
                paths.append(path)
            subprocess.run([*javac, "-d", classes, *paths], check=True)
            target = work / "target.jar"
            with zipfile.ZipFile(target, "w") as archive:
                for path in (classes / GAME).rglob("*.class"):
                    archive.write(path, path.relative_to(classes))
            donor = classes / jar.injector.MOD_ANKH_ENTRY
            for selected in ([], [BUFFS[0]], [BUFFS[0], BUFFS[5]], BUFFS):
                with self.subTest(selected=selected):
                    payload = work / "payload.jar"
                    with zipfile.ZipFile(payload, "w") as archive:
                        for buff in selected:
                            entry = f"{buff}.class"
                            archive.write(classes / entry, entry)
                    ankh, dungeon = jar.injector.patch_classes(
                        java, target, payload, donor, work, GAME, initial_buffs=selected
                    )
                    patched = work / "patched.jar"
                    with zipfile.ZipFile(patched, "w") as out, zipfile.ZipFile(target) as src:
                        for entry in src.namelist():
                            out.writestr(entry, dungeon.read_bytes() if entry == f"{GAME}/Dungeon.class"
                                         else src.read(entry))
                        out.write(ankh, jar.injector.MOD_ANKH_ENTRY)
                        for buff in selected:
                            entry = f"{buff}.class"
                            out.write(classes / entry, entry)
                    output = subprocess.check_output(
                        [java, "-Xverify:all", "-cp", patched, "fork.game.Dungeon"], text=True
                    ).strip()
                    self.assertEqual(output.split(","), [
                        "initHero", *([buff.rsplit("/", 1)[1] for buff in selected] or ["item"]),
                        "initDone", "load",
                    ])


if __name__ == "__main__":
    unittest.main()
