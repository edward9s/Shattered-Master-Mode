"""Binary legacy Hero.act continuation hook tests."""
import shutil
import subprocess
import sys
import tempfile
import unittest
import zipfile
from pathlib import Path

sys.path.insert(0, str(Path(__file__).resolve().parents[1] / "scripts"))
import inject_apk as apk
import inject_jar as jar

ROOT = "fork/game"
HERO = ROOT + "/actors/hero/Hero"
AUTORUN = "com/spd/mod/mechanics/ModAutorun"


class AutorunMotionTest(unittest.TestCase):
    def test_smali_hook_preserves_native_act(self):
        original = f""".class public L{HERO};
.super Ljava/lang/Object;
.method public act()Z
    .locals 20
    .line 1
    const/4 v0, 0x1
    return v0
.end method
"""
        result = apk.patch_autorun_motion(original, "L" + HERO + ";")
        hook = f"invoke-static/range {{p0 .. p0}}, L{AUTORUN};->onHeroAct(L{HERO};)Z"
        self.assertEqual(result.count(hook), 1)
        self.assertLess(result.index(hook), result.index("const/4"))
        self.assertIn(".locals 20", result)
        self.assertIn("return v0", result)
        with self.assertRaises(apk.injector.InjectError):
            apk.patch_autorun_motion(result, "L" + HERO + ";")

    @unittest.skipUnless(shutil.which("java"), "JDK required")
    def test_jar_legacy_hook_runs_before_native_act(self):
        java = Path(shutil.which("java"))
        javac = [shutil.which("javac")] if shutil.which("javac") else [
            str(java), "-m", "jdk.compiler/com.sun.tools.javac.Main"
        ]
        with tempfile.TemporaryDirectory() as directory:
            work = Path(directory)
            hero = work / "Hero.java"
            hero.write_text("""
                package fork.game.actors.hero;
                public class Hero {
                    public boolean act() { System.out.println("native"); return true; }
                    public static void main(String[] args) {
                        if (!new Hero().act()) throw new AssertionError();
                    }
                }
            """)
            donor = work / "ModAutorun.java"
            donor.write_text("""
                package com.spd.mod.mechanics;
                public class ModAutorun {
                    public static boolean onHeroAct(fork.game.actors.hero.Hero hero) {
                        System.out.println("motion");
                        return true;
                    }
                }
            """)
            subprocess.run([*javac, "-d", work, hero, donor], check=True)
            entry = HERO + ".class"
            payload = {AUTORUN + ".class": (work / (AUTORUN + ".class")).read_bytes()}
            target = work / "target.jar"
            with zipfile.ZipFile(target, "w") as archive:
                archive.write(work / entry, entry)
            overlays = {entry: (work / entry).read_bytes()}
            jar.patch_autorun_motion_jar(java, target, work, ROOT, payload, overlays)
            with zipfile.ZipFile(work / "patched.jar", "w") as archive:
                for name, data in {**payload, **overlays}.items():
                    archive.writestr(name, data)
            result = subprocess.check_output(
                [java, "-Xverify:all", "-cp", work / "patched.jar", HERO.replace("/", ".")],
                text=True,
            )
            self.assertEqual(result.splitlines(), ["motion", "native"])
            untouched = {}
            jar.patch_autorun_motion_jar(java, target, work, ROOT,
                                         {jar.MOTION_ENTRY: b""}, untouched)
            self.assertEqual(untouched, {})


if __name__ == "__main__":
    unittest.main()
