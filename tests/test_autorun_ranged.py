"""Run the actual ranged controller against the legacy and modern selector ABIs."""
import shutil
import subprocess
import tempfile
import unittest
from pathlib import Path

ROOT = Path(__file__).resolve().parents[1]
GAME = "com.shatteredpixel.shatteredpixeldungeon"
MOD = "com.spd.mod.mechanics"


@unittest.skipUnless(shutil.which("java"), "JDK required")
class AutorunRangedTest(unittest.TestCase):
    def test_native_dispatch_on_both_selector_abis(self):
        java = shutil.which("java")
        javac = [shutil.which("javac")] if shutil.which("javac") else [
            java, "-m", "jdk.compiler/com.sun.tools.javac.Main"
        ]
        for variant in ("legacy", "modern", "missing"):
            with self.subTest(variant=variant), tempfile.TemporaryDirectory() as directory:
                work = Path(directory)
                sources = {
                    GAME + ".Dungeon": f"public class Dungeon {{ public static {GAME}.levels.Level level; }}",
                    GAME + ".actors.Char": """
                        public class Char {
                            public enum Alignment { ENEMY, ALLY }
                            public Alignment alignment = Alignment.ENEMY;
                            public int pos;
                            public boolean isAlive() { return true; }
                        }
                    """,
                    GAME + ".actors.hero.Hero": f"""
                        public class Hero extends {GAME}.actors.Char {{
                            public Object sprite = new Object();
                            public boolean ready = true;
                            public int STR() {{ return 10; }}
                            public Belongings belongings = new Belongings();
                            public static class Belongings {{
                                public java.util.List<{GAME}.items.Item> backpack = new java.util.ArrayList<>();
                                public boolean lostInventory() {{ return false; }}
                            }}
                        }}
                    """,
                    GAME + ".actors.mobs.Mob":
                        f"public class Mob extends {GAME}.actors.Char {{}}",
                    GAME + ".actors.mobs.npcs.NPC":
                        f"public class NPC extends {GAME}.actors.mobs.Mob {{}}",
                    GAME + ".levels.Level": f"""
                        public class Level {{
                            public java.util.List<{GAME}.actors.mobs.Mob> mobs = new java.util.ArrayList<>();
                            public int length() {{ return 32; }}
                            public int distance(int from, int to) {{ return Math.abs(from-to); }}
                        }}
                    """,
                    GAME + ".items.Item": f"""
                        import {GAME}.actors.hero.Hero;
                        import {GAME}.scenes.*;
                        public class Item {{
                            public boolean cursed;
                            public int casts;
                            public static Hero user;
                            public static Item item;
                            protected static CellSelector.Listener thrower = new CellSelector.Listener() {{
                                public void onSelect(Integer cell) {{ if (cell != null) item.cast(cell); }}
                            }};
                            public int quantity() {{ return 1; }}
                            public java.util.List<String> actions(Hero hero) {{
                                return java.util.Arrays.asList("THROW");
                            }}
                            public void execute(Hero hero, String action) {{
                                user = hero;
                                item = this;
                                GameScene.selector.listener = thrower;
                            }}
                            public void cast(int cell) {{
                                if (cell != 8) throw new AssertionError("wrong aim: " + cell);
                                casts++;
                                user.ready = false;
                            }}
                        }}
                    """,
                    GAME + ".items.wands.Wand": f"""
                        import {GAME}.actors.hero.Hero;
                        import {GAME}.scenes.*;
                        public class Wand extends {GAME}.items.Item {{
                            public int curCharges = 2;
                            protected static CellSelector.Listener zapper = new CellSelector.Listener() {{
                                public void onSelect(Integer cell) {{
                                    if (cell != null) {{
                                        ((Wand)item).curCharges--;
                                        item.cast(cell);
                                    }}
                                }}
                            }};
                            public java.util.List<String> actions(Hero hero) {{
                                return java.util.Arrays.asList("ZAP");
                            }}
                            public boolean tryToZap(Hero hero, int cell) {{ return curCharges > 0; }}
                            public void execute(Hero hero, String action) {{
                                user = hero;
                                item = this;
                                GameScene.selector.listener = zapper;
                            }}
                        }}
                    """,
                    GAME + ".items.weapon.missiles.MissileWeapon":
                        f"public class MissileWeapon extends {GAME}.items.Item {{ public int STRReq() {{ return 1; }} }}",
                    GAME + ".scenes.CellSelector": """
                        public class CellSelector {
                            public boolean enabled = true;
                            public Listener listener = normal;
                            public static final Listener normal = new Listener() {
                                public void onSelect(Integer cell) {}
                            };
                            public interface Listener { void onSelect(Integer cell); }
                            public void SELECT { listener.onSelect(cell); listener = normal; }
                        }
                    """.replace("SELECT", "select(int cell, int button)" if variant == "modern"
                                else "select(int cell)").replace(
                        "public interface Listener { void onSelect(Integer cell); }",
                        "public static abstract class Listener { public abstract void onSelect(Integer cell); }"
                        if variant == "modern" else "public interface Listener { void onSelect(Integer cell); }"),
                    GAME + ".scenes.GameScene": """
                        public class GameScene {
                            public static final CellSelector selector = new CellSelector();
                            public static boolean interfaceBlockingHero() { return false; }
                            public static boolean cancelCellSelector() {
                                selector.listener = CellSelector.normal;
                                return true;
                            }
                            DISPATCH
                        }
                    """.replace("DISPATCH", "" if variant == "missing" else
                        "public static void handleCell(int cell) { selector.select(cell"
                        + (", 0" if variant == "modern" else "") + "); }"),
                    GAME + ".ui.QuickSlotButton": f"""
                        public class QuickSlotButton {{
                            public static int autoAim({GAME}.actors.Char target, {GAME}.items.Item item) {{
                                return 8;
                            }}
                        }}
                    """,
                    GAME + ".utils.GLog":
                        "public class GLog { public static void w(String text) { System.out.println(text); } }",
                    MOD + ".ModItemKind": f"""
                        public class ModItemKind {{
                            public static final String WAND = "wand", MISSILE_WEAPON = "missile";
                            public static boolean is({GAME}.items.Item item, String type) {{
                                return type.equals(WAND) ? item instanceof {GAME}.items.wands.Wand :
                                    item instanceof {GAME}.items.weapon.missiles.MissileWeapon;
                            }}
                        }}
                    """,
                    MOD + ".ModAutorun": f"""
                        import {GAME}.scenes.*;
                        public class ModAutorun {{
                            public static class MapInput {{
                                public static CellSelector map() {{ return GameScene.selector; }}
                                public static boolean ready() {{
                                    return map().enabled && map().listener == CellSelector.normal;
                                }}
                            }}
                        }}
                    """,
                    MOD + ".Harness": f"""
                        import {GAME}.Dungeon;
                        import {GAME}.levels.Level;
                        import {GAME}.actors.hero.Hero;
                        import {GAME}.actors.mobs.Mob;
                        import {GAME}.items.Item;
                        import {GAME}.items.wands.Wand;
                        import {GAME}.items.weapon.missiles.MissileWeapon;
                        import {GAME}.scenes.*;
                        public class Harness {{
                            public static void main(String[] args) {{
                                Dungeon.level = new Level();
                                Hero hero = new Hero();
                                hero.pos = 1;
                                Mob mob = new Mob();
                                mob.pos = 9;
                                Dungeon.level.mobs.add(mob);
                                for (Item item : new Item[] {{ new Wand(), new MissileWeapon() }}) {{
                                    hero.belongings.backpack.clear();
                                    hero.belongings.backpack.add(item);
                                    hero.ready = true;
                                    boolean acted = new AutorunRanged().attack(hero, mob);
                                    boolean supported = !args[0].equals("missing");
                                    if (acted != supported || hero.ready == supported
                                            || item.casts != (supported ? 1 : 0)
                                            || GameScene.selector.listener != CellSelector.normal)
                                        throw new AssertionError(args[0]);
                                    if (item instanceof Wand && ((Wand)item).curCharges != (supported ? 1 : 2))
                                        throw new AssertionError("charges");
                                }}
                                System.out.println("PASS " + args[0]);
                            }}
                        }}
                    """,
                }
                paths = []
                for name, code in sources.items():
                    path = work / (name.replace(".", "/") + ".java")
                    path.parent.mkdir(parents=True, exist_ok=True)
                    path.write_text("package " + name.rsplit(".", 1)[0] + ";\n" + code)
                    paths.append(path)
                native_source = ROOT / "core/src/main/java/com/spd/mod/mechanics/AutorunRanged.java"
                subprocess.run([*javac, "-d", str(work), str(native_source), *map(str, paths)],
                               check=True, capture_output=True, text=True)
                output = subprocess.check_output(
                    [java, "-Xverify:all", "-cp", str(work), MOD + ".Harness", variant],
                    text=True,
                )
                self.assertIn("PASS " + variant, output)


if __name__ == "__main__":
    unittest.main()
