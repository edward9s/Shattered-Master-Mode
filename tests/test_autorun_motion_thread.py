"""Exercise the real ModAutorun actor hook with render-thread-only UI APIs."""
import shutil
import subprocess
import tempfile
import unittest
from pathlib import Path

ROOT = Path(__file__).resolve().parents[1]
GAME = "com.shatteredpixel.shatteredpixeldungeon"
MOD = "com.spd.mod.mechanics"
NOOSA = "com.watabou.noosa"
UTIL = "com.watabou.utils"


@unittest.skipUnless(shutil.which("java"), "JDK required")
class AutorunMotionThreadTest(unittest.TestCase):
    def test_actor_uses_only_published_ui_permission(self):
        java = shutil.which("java")
        javac = [shutil.which("javac")] if shutil.which("javac") else [
            java, "-m", "jdk.compiler/com.sun.tools.javac.Main"
        ]
        # The stub UI throws immediately if queried by the actor thread.
        # Keep the actual ModAutorun, including its real private RunTag,
        # reflection, lifecycle, and static Hero.act entry point.
        sources = {
            GAME + ".Dungeon": f"""
                public class Dungeon {{
                    public static {GAME}.actors.hero.Hero hero;
                    public static {GAME}.levels.Level level;
                }}
            """,
            GAME + ".actors.Char": f"""
                import java.util.*;
                import {GAME}.actors.buffs.Buff;
                public class Char {{
                    public enum Alignment {{ ENEMY, ALLY }}
                    public Alignment alignment = Alignment.ENEMY;
                    public int pos;
                    public List<Buff> all = new ArrayList<>();
                    public boolean isAlive() {{ return true; }}
                    public <T extends Buff> List<T> buffs(Class<T> type) {{
                        List<T> result = new ArrayList<>();
                        for (Buff b : all) if (type.isInstance(b)) result.add(type.cast(b));
                        return result;
                    }}
                }}
            """,
            GAME + ".actors.buffs.Buff": f"""
                import {GAME}.actors.Char;
                import {NOOSA}.Image;
                import {UTIL}.Bundle;
                public class Buff {{
                    public enum buffType {{ POSITIVE }}
                    protected buffType type;
                    protected boolean announced, revivePersists;
                    protected Char target;
                    protected static final float TICK = 1;
                    public int icon() {{ return 0; }}
                    public void tintIcon(Image icon) {{}}
                    public String desc() {{ return ""; }}
                    public void storeInBundle(Bundle b) {{}}
                    public void restoreFromBundle(Bundle b) {{}}
                    public boolean attachTo(Char ch) {{ target = ch; ch.all.add(this); return true; }}
                    public void fx(boolean on) {{}}
                    public void detach() {{ target.all.remove(this); target = null; }}
                    public boolean act() {{ return true; }}
                    protected void spend(float time) {{}}
                }}
            """,
            GAME + ".actors.hero.Hero": f"""
                public class Hero extends {GAME}.actors.Char {{
                    public static class Sprite {{ public boolean isMoving; }}
                    public Sprite sprite = new Sprite();
                    public boolean ready = true;
                    public Object curAction;
                }}
            """,
            GAME + ".actors.mobs.Mob": f"public class Mob extends {GAME}.actors.Char {{}}",
            GAME + ".actors.mobs.npcs.NPC": f"public class NPC extends {GAME}.actors.mobs.Mob {{}}",
            GAME + ".levels.Level": """
                public class Level {
                    public boolean[] heroFOV = new boolean[10];
                    public int length() { return heroFOV.length; }
                    public int distance(int a, int b) { return Math.abs(a-b); }
                }
            """,
            GAME + ".scenes.CellSelector": """
                public class CellSelector {
                    public Object listener;
                    public boolean enabled = true;
                }
            """,
            GAME + ".scenes.GameScene": f"""
                import {GAME}.ui.Tag;
                public class GameScene {{
                    private static final Thread render = Thread.currentThread();
                    private static final Object defaultCellListener = new Object();
                    private static final CellSelector cellSelector = new CellSelector();
                    public static boolean window, selecting;
                    public Tag tag;
                    static {{ normalInput(true, true); }}
                    public static void requireRender() {{
                        if (Thread.currentThread() != render) throw new AssertionError("actor accessed UI");
                    }}
                    public static void normalInput(boolean normal, boolean enabled) {{
                        requireRender();
                        cellSelector.listener = normal ? defaultCellListener : new Object();
                        cellSelector.enabled = enabled;
                    }}
                    public static boolean interfaceBlockingHero() {{
                        requireRender(); return window || selecting;
                    }}
                    public static void show(Object wnd) {{ requireRender(); window = true; }}
                    public void addToFront(Tag t) {{ requireRender(); tag = t; t.parent = this; }}
                }}
            """,
            GAME + ".scenes.PixelScene": """
                public class PixelScene {
                    public static Object uiCamera;
                    public static void align(Object bar) {}
                }
            """,
            GAME + ".ui.Tag": """
                public class Tag {
                    public static final int SIZE = 12;
                    public Object parent, camera;
                    public boolean exists = true;
                    protected float x, y, width, height;
                    public int color;
                    public java.util.List<com.watabou.noosa.ColorBlock> bars = new java.util.ArrayList<>();
                    public Tag(int color) { this.color = color; }
                    protected void setColor(int color) { this.color = color; }
                    protected void add(Object bar) { bars.add((com.watabou.noosa.ColorBlock) bar); }
                    protected void setSize(float w, float h) { width = w; height = h; }
                    protected void layout() {}
                    protected void onClick() {}
                    public void update() {}
                    public void destroy() {}
                    public void killAndErase() { exists = false; }
                }
            """,
            GAME + ".ui.BuffIndicator": "public class BuffIndicator { public static void refreshHero() {} }",
            GAME + ".utils.GLog": "public class GLog { public static void w(String msg) {} }",
            NOOSA + ".Image": "public class Image { public int color; public void hardlight(int color) { this.color = color; } }",
            NOOSA + ".ColorBlock": """
                public class ColorBlock {
                    public boolean visible;
                    public float x, y;
                    private final float h;
                    public ColorBlock(int width, int height, int color) { h = height; }
                    public float height() { return h; }
                }
            """,
            NOOSA + ".Game": f"""
                import {GAME}.scenes.GameScene;
                import {UTIL}.Callback;
                public class Game {{
                    public static GameScene current = new GameScene();
                    public static GameScene scene() {{ return current; }}
                    public static void runOnRenderThread(Callback c) {{ c.call(); }}
                }}
            """,
            UTIL + ".Bundle": """
                public class Bundle {
                    public void put(String key, boolean value) {}
                    public boolean getBoolean(String key) { return false; }
                }
            """,
            UTIL + ".Callback": "public interface Callback { void call(); }",
            "com.spd.mod.journal.ModRuntimeTagStack": f"""
                import {GAME}.scenes.GameScene;
                import {GAME}.ui.Tag;
                public class ModRuntimeTagStack {{
                    public static void register(Tag t, int order) {{}}
                    public static void unregister(Tag t) {{}}
                    public static void layout() {{}}
                    public static void givePointerPriority(Tag t) {{}}
                    public static boolean hasOpenWindow() {{
                        GameScene.requireRender(); return GameScene.window;
                    }}
                }}
            """,
            "com.spd.mod.journal.WndAutorunInfo":
                f"public class WndAutorunInfo {{ public WndAutorunInfo({MOD}.ModAutorun owner) {{}} }}",
            MOD + ".ModBuffIconCompat":
                "public class ModBuffIconCompat { public static int get(String s) { return 0; } }",
            MOD + ".AutorunController": f"""
                import {GAME}.actors.hero.Hero;
                import {GAME}.levels.Level;
                public class AutorunController {{
                    public boolean step(Hero h, Level l, boolean clear, boolean combo) {{ return true; }}
                    public boolean continueMotion(Hero h, Level l, boolean clear) {{ return true; }}
                }}
            """,
            MOD + ".MotionThreadFixture": f"""
                import {GAME}.Dungeon;
                import {GAME}.actors.hero.Hero;
                import {GAME}.levels.Level;
                import {GAME}.scenes.GameScene;
                import {GAME}.ui.Tag;
                import {NOOSA}.Game;
                import {NOOSA}.Image;
                import java.util.concurrent.*;
                public class MotionThreadFixture {{
                    private static final ExecutorService actor = Executors.newSingleThreadExecutor();
                    private static void expect(boolean allowed) throws Exception {{
                        boolean actual = actor.submit(() -> ModAutorun.onHeroAct(Dungeon.hero)).get();
                        if (actual != allowed) throw new AssertionError("expected " + allowed + ", got " + actual);
                    }}
                    private static void expectAppearance(ModAutorun buff, Tag tag, int color, boolean running) {{
                        tag.update();
                        Image icon = new Image();
                        buff.tintIcon(icon);
                        if (tag.color != color || icon.color != color) throw new AssertionError("incorrect color");
                        for (int i = 0; i < tag.bars.size(); i++) {{
                            if (tag.bars.get(i).visible != (i < 5 ? !running : running))
                                throw new AssertionError("incorrect play/pause symbol");
                        }}
                    }}
                    public static void main(String[] args) throws Exception {{
                        try {{
                            Dungeon.hero = new Hero();
                            Dungeon.level = new Level();
                            ModAutorun buff = new ModAutorun();
                            if (!buff.attachTo(Dungeon.hero)) throw new AssertionError();
                            Tag tag = Game.scene().tag;
                            if (tag.color != 0xFFD15C) throw new AssertionError("incorrect initial color");
                            expectAppearance(buff, tag, 0xFFD15C, false);
                            buff.toggleClear();
                            expectAppearance(buff, tag, 0xFF4444, false);
                            buff.toggleRun();
                            expectAppearance(buff, tag, 0xFF4444, true);
                            buff.toggleClear();
                            expectAppearance(buff, tag, 0xFFD15C, true);
                            buff.toggleRun();
                            expectAppearance(buff, tag, 0xFFD15C, false);
                            buff.toggleRun();
                            expect(false); // no render snapshot/controller yet
                            tag.update();
                            expect(true);
                            Dungeon.hero.ready = false;
                            Dungeon.hero.curAction = new Object();
                            GameScene.normalInput(true, false);
                            tag.update();
                            expect(true); // native movement disables map input, not continuation
                            GameScene.window = true;
                            tag.update();
                            expect(false);
                            GameScene.window = false;
                            tag.update();
                            expect(true);
                            GameScene.selecting = true;
                            tag.update();
                            expect(false);
                            GameScene.selecting = false;
                            GameScene.normalInput(false, false);
                            tag.update();
                            expect(false);
                            GameScene.normalInput(true, false);
                            tag.update();
                            expect(true);
                            buff.openInfo();
                            expect(false); // own dialog invalidates immediately
                            GameScene.window = false;
                            tag.update();
                            expect(true);
                            buff.toggleRun();
                            expect(false);
                            buff.toggleRun();
                            expect(false); // cannot reuse previous controller/permission
                            Dungeon.hero.ready = true;
                            Dungeon.hero.curAction = null;
                            GameScene.normalInput(true, true);
                            tag.update();
                            expect(true);
                            Game.current = new GameScene();
                            expect(false); // previous scene cannot authorize movement
                            buff.act();
                            Tag next = Game.scene().tag;
                            next.update();
                            expect(true);
                            next.destroy();
                            expect(false);
                        }} finally {{
                            actor.shutdownNow();
                        }}
                    }}
                }}
            """,
        }
        with tempfile.TemporaryDirectory() as directory:
            work = Path(directory)
            files = []
            for name, source in sources.items():
                path = work / (name.replace(".", "/") + ".java")
                path.parent.mkdir(parents=True, exist_ok=True)
                path.write_text("package " + name.rsplit(".", 1)[0] + ";\n" + source)
                files.append(path)
            actual = ROOT / "core/src/main/java/com/spd/mod/mechanics/ModAutorun.java"
            subprocess.run([*javac, "-d", work, actual, *files], check=True)
            subprocess.run([java, "-Xverify:all", "-cp", work, MOD + ".MotionThreadFixture"],
                           check=True, timeout=20)


if __name__ == "__main__":
    unittest.main()
