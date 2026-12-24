"""Regression tests for Last Stand's required native death-entry guard."""
import shutil
import subprocess
import sys
import tempfile
import unittest
import zipfile
from pathlib import Path

ROOT = Path(__file__).resolve().parents[1]
sys.path.insert(0, str(ROOT / "scripts"))
import inject_apk as apk
import inject_jar as jar

GAME = "com.shatteredpixel.shatteredpixeldungeon"
CHAR = GAME.replace(".", "/") + "/actors/Char"
HERO = GAME.replace(".", "/") + "/actors/hero/Hero"
CHAR_DESC = f"L{CHAR};"
MOD = "com.spd.mod.mechanics"
NOOSA = "com.watabou.noosa"
UTIL = "com.watabou.utils"


class LastStandDeathTests(unittest.TestCase):
    def test_smali_guard_preserves_native_body_and_protects_both_entries(self):
        descriptor = f"L{HERO};"
        source = f""".class public {descriptor}
.super Ljava/lang/Object;
.method public die(Ljava/lang/Object;)V
    .locals 2
    :try_start_0
    const/4 v0, 0x0
    return-void
.end method
.method public die()V
    .registers 1
    return-void
.end method
.method public act()Z
    .locals 1
    const/4 v0, 0x1
    return v0
.end method
"""
        motion = apk.patch_autorun_motion(source, descriptor)
        patched = apk.patch_last_stand_death(motion, CHAR_DESC)
        self.assertEqual(patched.count("->preventDeath("), 2)
        self.assertIn("->onHeroAct(", patched)
        self.assertLess(patched.index("->preventDeath("), patched.index(":try_start_0"))
        self.assertIn(".locals 2", patched)
        self.assertIn(".registers 2", patched)
        self.assertEqual(patched.count("if-eqz v0, :smm_last_stand_native_death"), 2)
        with self.assertRaises(apk.injector.InjectError):
            apk.patch_last_stand_death(patched, CHAR_DESC)

    def test_smali_missing_or_unsafe_death_entry_fails(self):
        descriptor = f"L{HERO};"
        header = f".class public {descriptor}\n.super Ljava/lang/Object;\n"
        with self.assertRaises(apk.injector.InjectError):
            apk.patch_last_stand_death(header, CHAR_DESC)
        # A zero-local method with raw v0 aliasing its receiver cannot safely
        # allocate a scratch local without changing the native meaning of v0.
        with self.assertRaises(apk.injector.InjectError):
            apk.patch_last_stand_death(header + """
.method public die()V
    .registers 1
    monitor-enter v0
    monitor-exit v0
    return-void
.end method
""", CHAR_DESC)

    def test_smali_damage_guards_only_virtual_death_dispatch(self):
        source = f""".class public {CHAR_DESC}
.super Ljava/lang/Object;
.method public damage(ILjava/lang/Object;I)V
    .locals 0
    invoke-virtual/range {{p0 .. p2}}, {CHAR_DESC}->other(ILjava/lang/Object;)V
    invoke-virtual {{p0, p2}}, {CHAR_DESC}->die(Ljava/lang/Object;)V
    return-void
.end method
.method public damage(I)V
    .locals 0
    invoke-virtual/range {{p0 .. p0}}, {CHAR_DESC}->die()V
    return-void
.end method
.method public scriptedDeath()V
    .locals 0
    invoke-virtual {{p0}}, {CHAR_DESC}->die()V
    return-void
.end method
"""
        patched = apk.patch_last_stand_damage(source, CHAR_DESC)
        self.assertIn(f"invoke-static {{p0, p2}}, {CHAR_DESC}->smm$lastStandDeath({CHAR_DESC}Ljava/lang/Object;)V", patched)
        self.assertIn(f"invoke-static/range {{p0 .. p0}}, {CHAR_DESC}->smm$lastStandDeath({CHAR_DESC})V", patched)
        self.assertIn(f"invoke-virtual {{p0}}, {CHAR_DESC}->die()V", patched.split(".method public scriptedDeath()V")[1].split(".end method")[0])
        self.assertEqual(patched.count("->preventDeath("), 2)
        self.assertEqual(patched.count(".locals 0"), 3)
        self.assertIn(f"->preventDeath({CHAR_DESC})Z", patched)
        with self.assertRaises(apk.injector.InjectError):
            apk.patch_last_stand_damage(patched, CHAR_DESC)
        with self.assertRaises(apk.injector.InjectError):
            apk.patch_last_stand_damage(source.replace("public damage", "public unrelated"), CHAR_DESC)

    @unittest.skipUnless(shutil.which("java"), "JDK required")
    def test_actual_last_stand_and_patched_native_death(self):
        java = Path(shutil.which("java"))
        javac = [shutil.which("javac")] if shutil.which("javac") else [
            str(java), "-m", "jdk.compiler/com.sun.tools.javac.Main"]
        sources = {
            GAME + ".Assets": 'public class Assets { public static class Sounds { public static final String TELEPORT = "teleport"; }}',
            GAME + ".Dungeon": f"public class Dungeon {{ public static {GAME}.actors.hero.Hero hero; public static Object level = new Object(); }}",
            GAME + ".actors.Char": f'''
                import java.util.*;
                import {GAME}.actors.buffs.Buff;
                public class Char {{
                    public int HP = 80, HT = 80;
                    public int deathCalls;
                    public Object deathCause;
                    public void damage(int dmg, Object cause, boolean real) {{
                        HP = Math.max(0, HP - dmg);
                        if (!isAlive()) die(cause);
                    }}
                    public void damage(int dmg, Object cause) {{
                        damage(dmg, cause, false);
                    }}
                    public void damage(int dmg) {{
                        HP = Math.max(0, HP - dmg);
                        if (!isAlive()) die();
                    }}
                    public void die(Object cause) {{
                        deathCause = cause;
                        die();
                    }}
                    public void die() {{
                        deathCalls++;
                        HP = 0;
                        for (Buff b : all.toArray(new Buff[0])) b.detach();
                    }}
                    public final HashSet<Buff> all = new HashSet<>();
                    public boolean isAlive() {{ return HP > 0; }}
                    public <T extends Buff> HashSet<T> buffs(Class<T> type) {{
                        HashSet<T> found = new HashSet<>();
                        for (Buff b : all) if (type.isInstance(b)) found.add(type.cast(b));
                        return found;
                    }}
                }}
            ''',
            GAME + ".actors.buffs.Buff": f'''
                import {GAME}.actors.Char;
                import {NOOSA}.Image;
                import {UTIL}.Bundle;
                public class Buff {{
                    public enum buffType {{ POSITIVE, NEGATIVE, NEUTRAL }}
                    protected buffType type;
                    public boolean announced, revivePersists;
                    protected Char target;
                    protected int actPriority, VFX_PRIO;
                    protected static final float TICK = 1;
                    public boolean attachTo(Char ch) {{target = ch; return ch.all.add(this);}}
                    public void detach() {{ target.all.remove(this); }}
                    public static void detach(Char ch, Class<? extends Buff> type) {{
                        for (Buff b : ch.buffs(type)) b.detach();
                    }}
                    public static <T extends Buff> T prolong(Char ch, Class<T> type, float time) {{
                        try {{ T b = type.getDeclaredConstructor().newInstance(); b.attachTo(ch); return b; }}
                        catch (Exception e) {{ throw new AssertionError(e); }}
                    }}
                    public void fx(boolean on) {{}}
                    public boolean act() {{ return true; }}
                    protected void spend(float n) {{}}
                    protected float cooldown() {{ return 0; }}
                    public void storeInBundle(Bundle b) {{}}
                    public void restoreFromBundle(Bundle b) {{}}
                    public int icon() {{return 0;}}
                    public void tintIcon(Image i) {{}}
                    public String iconTextDisplay() {{return "";}}
                    public String name() {{return "";}}
                    public String desc() {{return "";}}
                }}
            ''',
            GAME + ".actors.buffs.ShieldBuff": '''
                public class ShieldBuff extends Buff {
                    public int shielding() {return 0;}
                    public int absorbDamage(int dmg) {return dmg;}
                }
            ''',
            GAME + ".actors.buffs.Invulnerability": "public class Invulnerability extends Buff { public static final float DURATION = 3; }",
            GAME + ".actors.hero.Hero": f'''
                import {GAME}.actors.Char;
                import {GAME}.actors.buffs.Buff;
                public class Hero extends Char {{
                    @Override public void die(Object cause) {{
                        super.die(cause);
                    }}
                    @Override public void die() {{
                        super.die();
                    }}
                }}
            ''',
            GAME + ".items.potions.PotionOfHealing": f'''
                import {GAME}.actors.Char;
                public class PotionOfHealing {{
                    public static int cures;
                    public static void cure(Char ch) {{
                        if (!ch.isAlive()) throw new AssertionError("cure before recovery");
                        cures++;
                    }}
                }}
            ''',
            GAME + ".effects.SpellSprite": f"public class SpellSprite {{ public static final int ANKH=1; public static void show({GAME}.actors.Char ch,int n) {{}} }}",
            GAME + ".scenes.GameScene": "public class GameScene { public static void show(Object wnd) {} public static void flash(int n) {} }",
            GAME + ".ui.BuffIndicator": "public class BuffIndicator { public static void refreshHero() {} }",
            GAME + ".windows.WndInfoBuff": f"public class WndInfoBuff {{ public WndInfoBuff({GAME}.actors.buffs.Buff b) {{}} }}",
            "com.spd.mod.ModVersion": 'public class ModVersion { public static final String VERSION="test"; }',
            "com.spd.mod.items.WndModLoot": f"public class WndModLoot {{ public enum Mode {{ USE }} public WndModLoot({MOD}.ModLootStorage s, String n, Mode m) {{}} }}",
            MOD + ".ModLootStorage": f"public class ModLootStorage {{ public int dumps; public void reclaimPending({GAME}.actors.hero.Hero h) {{}} public void dump({GAME}.actors.hero.Hero h) {{dumps++;}} }}",
            MOD + ".ModLegacyCompat": "public class ModLegacyCompat { public static void centerNextWindowOnInventoryPane() {} }",
            MOD + ".ModBuffIconCompat": "public class ModBuffIconCompat { public static int get(String n) {return 0;} }",
            NOOSA + ".Image": "public class Image { public void hardlight(float a,float b,float c) {} }",
            NOOSA + ".audio.Sample": "public class Sample { public static final Sample INSTANCE=new Sample(); public void play(String s) {} }",
            UTIL + ".Bundle": "public class Bundle {public void put(String n,Object o) {} public Object get(String n) {return null;} }",
            "LastStandRunner": f'''
                import {GAME}.Dungeon;
                import {GAME}.actors.Char;
                import {GAME}.actors.hero.Hero;
                import {GAME}.actors.buffs.*;
                import {GAME}.items.potions.PotionOfHealing;
                import {MOD}.ModLastStand;
                public class LastStandRunner {{
                    static class Boss extends Char {{
                        int bossDeathCalls;
                        @Override public void die(Object cause) {{
                            bossDeathCalls++;
                            super.die(cause);
                        }}
                    }}
                    static void check(boolean b, String message) {{
                        if (!b) throw new AssertionError(message);
                    }}
                    public static void main(String[] args) {{
                        Hero normal = new Hero();
                        new Buff().attachTo(normal);
                        normal.damage(200, "native");
                        check(normal.deathCalls == 1 && normal.all.isEmpty(), "unprotected native death");
                        check("native".equals(normal.deathCause), "native cause");
                        Hero hero = Dungeon.hero = new Hero();
                        ModLastStand stand = new ModLastStand();
                        stand.attachTo(hero);
                        stand.act();
                        check(hero.buffs(ShieldBuff.class).isEmpty(), "hero acquired a synthetic shield");
                        Buff other = new Buff();
                        other.attachTo(hero);
                        hero.damage(999, "shield bypass", true);
                        check(hero.HP == 20 && hero.deathCalls == 0, "lethal recovery");
                        check(hero.deathCause == null, "native death side effect ran");
                        check(hero.all.contains(other) && ModLastStand.find(hero) == stand, "buff lost");
                        check(stand.storage().dumps == 0, "loot dumped");
                        check(!hero.buffs(Invulnerability.class).isEmpty(), "no invulnerability");
                        check(PotionOfHealing.cures == 1, "no cure");
                        hero.die();
                        check(hero.HP == 20 && hero.deathCalls == 0, "direct no-arg death");
                        stand.detach();
                        check(ModLastStand.find(hero) == null, "manual removal blocked");
                        hero.die("removed");
                        check(hero.deathCalls == 1 && hero.all.isEmpty(), "death after removal");
                        Boss otherBearer = new Boss();
                        ModLastStand otherStand = new ModLastStand();
                        otherStand.attachTo(otherBearer);
                        otherStand.act();
                        check(otherBearer.buffs(ShieldBuff.class).isEmpty(), "non-hero acquired synthetic shield");
                        otherBearer.damage(999, "real", true);
                        check(otherBearer.HP == 20 && otherBearer.bossDeathCalls == 0
                                && otherBearer.deathCalls == 0, "non-hero virtual death side effect");
                        check(ModLastStand.find(otherBearer) == otherStand, "non-hero buff lost");
                        otherBearer.damage(999);
                        check(otherBearer.HP == 20 && otherBearer.deathCalls == 0, "no-arg death dispatch");
                        Boss unprotected = new Boss();
                        unprotected.damage(999, "normal");
                        check(unprotected.bossDeathCalls == 1 && unprotected.deathCalls == 1
                                && "normal".equals(unprotected.deathCause), "native virtual dispatch changed");
                        otherBearer.die("scripted");
                        check(otherBearer.bossDeathCalls == 1 && otherBearer.deathCalls == 1,
                                "non-hero scripted death should stay native");
                    }}
                }}
            ''',
        }
        with tempfile.TemporaryDirectory() as directory:
            work = Path(directory)
            source = work / "src"
            classes = work / "classes"
            classes.mkdir()
            for name, body in sources.items():
                path = source / (name.replace(".", "/") + ".java")
                path.parent.mkdir(parents=True, exist_ok=True)
                package = name.rpartition(".")[0]
                path.write_text((f"package {package};\n" if package else "") + body)
            actual = ROOT / "core/src/main/java/com/spd/mod/mechanics/ModLastStand.java"
            subprocess.run([*javac, "-d", classes, actual, *source.rglob("*.java")], check=True)
            entry = HERO + ".class"
            target = work / "target.jar"
            with zipfile.ZipFile(target, "w") as archive:
                archive.write(classes / entry, entry)
                archive.write(classes / (CHAR + ".class"), CHAR + ".class")
            payload = {jar.LAST_STAND_ENTRY: (classes / jar.LAST_STAND_ENTRY).read_bytes()}
            # Use the already-staged Hero overlay as input.
            overlays = {entry: (classes / entry).read_bytes()}
            patched_char = jar.patch_last_stand_death_jar(
                java, target, work, GAME.replace(".", "/"), payload, overlays,
                classes / (CHAR + ".class"))
            (classes / (CHAR + ".class")).write_bytes(patched_char.read_bytes())
            (classes / entry).write_bytes(overlays[entry])
            result = subprocess.run([java, "-Xverify:all", "-cp", classes, "LastStandRunner"],
                                    check=True, text=True, capture_output=True)
            self.assertIn("Last Stand detached while alive", result.stderr)


if __name__ == "__main__":
    unittest.main()
