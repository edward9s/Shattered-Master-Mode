"""Exercise real Autorun equipment selection/equip on modern and legacy level ABIs."""
import shutil
import subprocess
import tempfile
import unittest
from pathlib import Path

ROOT = Path(__file__).resolve().parents[1]
GAME = "com.shatteredpixel.shatteredpixeldungeon"
MOD = "com.spd.mod.mechanics"


@unittest.skipUnless(shutil.which("java"), "JDK required")
class AutorunEquipmentAbiTest(unittest.TestCase):
    def test_actual_levels_and_native_equip(self):
        java = shutil.which("java")
        javac = [shutil.which("javac")] if shutil.which("javac") else [
            java, "-m", "jdk.compiler/com.sun.tools.javac.Main"
        ]
        for variant in ("modern", "legacy", "missing"):
            with self.subTest(variant=variant), tempfile.TemporaryDirectory() as directory:
                work = Path(directory)
                raw = "level" if variant == "legacy" else "stored"
                accessor = f"public final int trueLevel() {{ return {raw}; }}" if variant == "modern" else ""
                detach_seal = "public BrokenSeal detachSeal() { BrokenSeal old = seal; seal = null; return old; }" if variant == "modern" else ""
                sources = {
                    GAME + ".Dungeon": """
                        public class Dungeon {
                            public static final Quickslot quickslot = new Quickslot();
                            public static class Quickslot { public boolean contains(Item item) { return false; } }
                        }
                    """,
                    GAME + ".items.Item": f"""
                        public class Item {{
                            private int {raw};
                            public boolean cursed, unique;
                            // Simulate an effective level override (curse infusion or a fork bonus).
                            public int bonus;
                            public int level() {{ return {raw} + bonus; }}
                            public Item level(int n) {{ {raw} = n; return this; }}
                            {accessor}
                            public boolean isEquipped(Hero h) {{ return h.belongings.equipped(this); }}
                            public int quantity() {{ return 1; }}
                            public boolean collect(Bag bag) {{ bag.items.add(this); return true; }}
                            public Item detachAll(Bag bag) {{ bag.items.remove(this); return this; }}
                        }}
                    """,
                    GAME + ".items.bags.Bag": """
                        public class Bag {
                            public final List<Item> items = new ArrayList<>();
                            public boolean contains(Item i) { return items.contains(i); }
                        }
                    """,
                    GAME + ".items.KindOfWeapon": "public class KindOfWeapon extends Item {}",
                    GAME + ".items.BrokenSeal": """
                        public class BrokenSeal extends Item {
                            private Armor.Glyph glyph;
                            public Armor.Glyph getGlyph() { return glyph; }
                            public void setGlyph(Armor.Glyph g) { glyph = g; }
                        }
                    """,
                    GAME + ".items.armor.Armor": """
                        public class Armor extends Item {
                            public static class Glyph {}
                            public Glyph glyph;
                            private BrokenSeal seal;
                            public int DRMin(int l) { return l; }
                            public int DRMax(int l) { return l * 2 + 2; }
                            public int STRReq(int l) { return Math.max(1, 10 - l); }
                            public boolean hasCurseGlyph() { return false; }
                            public BrokenSeal checkSeal() { return seal; }
                            /*DETACH_SEAL*/
                            public void affixSeal(BrokenSeal s) { seal = s; }
                            public void inscribe(Glyph g) { glyph = g; }
                            public boolean doEquip(Hero h) {
                                if (h.belongings.armor != null) h.belongings.armor.collect(h.belongings.backpack);
                                detachAll(h.belongings.backpack);
                                h.belongings.armor = this;
                                return true;
                            }
                        }
                    """,
                    GAME + ".items.armor.ClassArmor": "public class ClassArmor extends Armor {}",
                    GAME + ".items.weapon.enchantments.Projecting": "public class Projecting {}",
                    GAME + ".items.weapon.melee.MeleeWeapon": """
                        public class MeleeWeapon extends KindOfWeapon {
                            public Object enchantment;
                            public float ACC = 1, DLY = 1;
                            public int RCH = 1;
                            public Augment augment = new Augment();
                            public static class Augment {
                                public int damageFactor(int n) { return n; }
                                public float delayFactor(float d) { return d; }
                            }
                            public int min(int l) { return l + 1; }
                            public int max(int l) { return l * 2 + 3; }
                            public int STRReq(int l) { return Math.max(1, 10-l); }
                            public boolean hasCurseEnchant() { return false; }
                            public boolean doEquip(Hero h) {
                                if (h.belongings.weapon != null) h.belongings.weapon.collect(h.belongings.backpack);
                                detachAll(h.belongings.backpack);
                                h.belongings.weapon = this;
                                return true;
                            }
                        }
                    """,
                    GAME + ".items.weapon.melee.MagesStaff": "public class MagesStaff extends MeleeWeapon {}",
                    GAME + ".items.rings.Ring": """
                        public class Ring extends Item {
                            public boolean doEquip(Hero h) {
                                if (h.belongings.ring == null) h.belongings.ring = this;
                                else if (h.belongings.misc == null) h.belongings.misc = this;
                                else throw new AssertionError("native slot prompt");
                                detachAll(h.belongings.backpack);
                                return true;
                            }
                            public boolean doUnequip(Hero h, boolean collect, boolean single) {
                                if (h.belongings.ring == this) h.belongings.ring = null;
                                else if (h.belongings.misc == this) h.belongings.misc = null;
                                else return false;
                                return true;
                            }
                        }
                    """,
                    GAME + ".items.rings.RingOfWealth": "public class RingOfWealth extends Ring {}",
                    GAME + ".items.rings.RingOfForce": "public class RingOfForce extends Ring {}",
                    GAME + ".items.artifacts.Artifact": "public class Artifact extends Item {}",
                    GAME + ".actors.hero.Hero": """
                        public class Hero {
                            public enum SubClass { NONE, BATTLEMAGE, CHAMPION }
                            public SubClass subClass = SubClass.NONE;
                            public Belongings belongings = new Belongings();
                            public int STR() { return 20; }
                            public static class Belongings implements Iterable<Item> {
                                public final Bag backpack = new Bag();
                                public KindOfWeapon weapon;
                                public Armor armor;
                                public Ring ring;
                                public Item misc, artifact;
                                public boolean lostInventory() { return false; }
                                public KindOfWeapon weapon() { return weapon; }
                                public Armor armor() { return armor; }
                                public boolean equipped(Item i) {
                                    return i == weapon || i == armor || i == ring || i == misc || i == artifact;
                                }
                                public Iterator<Item> iterator() {
                                    List<Item> all = new ArrayList<>(backpack.items);
                                    for (Item i : new Item[]{weapon, armor, ring, misc, artifact})
                                        if (i != null) all.add(i);
                                    return all.iterator();
                                }
                            }
                        }
                    """,
                    GAME + ".utils.GLog": """
                        public class GLog {
                            public static int warnings;
                            public static void w(String s) { warnings++; }
                        }
                    """,
                    MOD + ".ModLootStorage": "public class ModLootStorage { public void storeExtracted(Item i) {} }",
                    MOD + ".AutorunInventory": """
                        public class AutorunInventory {
                            public static class Entry {
                                public Item item;
                                public ModLootStorage origin;
                                Entry(Item i) { item = i; }
                                Item take(int n) { return item; }
                            }
                            static List<Entry> items(Hero h) {
                                List<Entry> out = new ArrayList<>();
                                for (Item i : h.belongings.backpack.items) out.add(new Entry(i));
                                return out;
                            }
                            static ModLootStorage preferredStorage(Hero h) { return null; }
                        }
                    """,
                    MOD + ".EquipmentFixture": """
                        import com.shatteredpixel.shatteredpixeldungeon.utils.GLog;
                        public class EquipmentFixture {
                            public static void main(String[] args) {
                                Hero h = new Hero();
                                MeleeWeapon worn = new MeleeWeapon(), weapon = new MeleeWeapon();
                                Armor old = new Armor(), armor = new Armor();
                                Ring weak = new Ring(), ring = new Ring();
                                h.belongings.weapon = worn;
                                h.belongings.armor = old;
                                worn.bonus = old.bonus = weak.bonus = 100;
                                weapon.level(3);
                                armor.level(3);
                                ring.level(2);
                                h.belongings.backpack.items.addAll(Arrays.asList(weak, ring, weapon, armor));
                                AutorunEquipment equipment = new AutorunEquipment();
                                if (args[0].equals("missing")) {
                                    assert !AutorunEquipment.levelsAvailable();
                                    assert !equipment.manage(h) && !equipment.manage(h);
                                    assert GLog.warnings == 1;
                                    assert h.belongings.ring == null && h.belongings.weapon == worn
                                        && h.belongings.armor == old;
                                    return;
                                }
                                assert AutorunEquipment.levelsAvailable();
                                assert AutorunEquipment.level(worn) == 0 && AutorunEquipment.level(weapon) == 3;
                                assert AutorunEquipment.level(weak) == 0;
                                assert equipment.bestWeapon(h) == weapon && equipment.bestArmor(h) == armor;
                                assert equipment.manage(h) && h.belongings.ring == ring;
                                assert equipment.manage(h) && h.belongings.misc == weak;
                                assert equipment.manage(h) && h.belongings.weapon == weapon;
                                assert equipment.manage(h) && h.belongings.armor == armor;
                                assert !equipment.manage(h) && GLog.warnings == 0;
                                assert AutorunEquipment.weaker(h, worn) && AutorunEquipment.weaker(h, old);
                                RingOfWealth wealth = new RingOfWealth();
                                h.belongings.backpack.items.add(wealth);
                                assert equipment.manage(h) && h.belongings.misc == wealth;
                                assert h.belongings.backpack.contains(weak);
                                if (args[0].equals("legacy")) {
                                    armor.affixSeal(new BrokenSeal());
                                    Armor stronger = new Armor();
                                    stronger.level(5);
                                    h.belongings.backpack.items.add(stronger);
                                    assert equipment.bestArmor(h) == null && armor.checkSeal() != null;
                                }
                            }
                        }
                    """,
                }
                sources[GAME + ".items.armor.Armor"] = sources[GAME + ".items.armor.Armor"].replace("/*DETACH_SEAL*/", detach_seal)
                imports = "import java.util.*;\n" + "\n".join(
                    f"import {GAME}.{package}.*;" for package in (
                        "actors.hero", "items", "items.bags", "items.armor", "items.rings",
                        "items.weapon.melee", "items.weapon.enchantments",
                    )
                )
                files = []
                for name, source in sources.items():
                    path = work / (name.replace(".", "/") + ".java")
                    path.parent.mkdir(parents=True, exist_ok=True)
                    path.write_text("package " + name.rsplit(".", 1)[0] + ";\n" + imports + "\n" + source)
                    files.append(path)
                actual = ROOT / "core/src/main/java/com/spd/mod/mechanics"
                files.extend(actual / f for f in ("AutorunEquipment.java", "AutorunRing.java", "ModItemKind.java"))
                subprocess.run([*javac, "-d", work, *files], check=True)
                subprocess.run([java, "-ea", "-Xverify:all", "-cp", work,
                                MOD + ".EquipmentFixture", variant], check=True, timeout=20)


if __name__ == "__main__":
    unittest.main()
