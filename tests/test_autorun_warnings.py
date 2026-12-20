"""Exercise native telegraphs and optional combat buffs with the actual controller and path."""
import shutil
import subprocess
import tempfile
import unittest
from pathlib import Path

ROOT = Path(__file__).resolve().parents[1]
GAME = "com.shatteredpixel.shatteredpixeldungeon"
MOD = "com.spd.mod.mechanics"
UTIL = "com.watabou.utils"


@unittest.skipUnless(shutil.which("java"), "JDK required")
class AutorunWarningsTest(unittest.TestCase):
    def test_warning_abi_and_actions(self):
        java = shutil.which("java")
        javac = [shutil.which("javac")] if shutil.which("javac") else [
            java, "-m", "jdk.compiler/com.sun.tools.javac.Main"
        ]
        with tempfile.TemporaryDirectory() as directory:
            work = Path(directory)
            files = []

            def add(package, name, code):
                path = work.joinpath(*package.split("."), name + ".java")
                path.parent.mkdir(parents=True, exist_ok=True)
                path.write_text("package " + package + ";\n" + code.replace("@G", GAME)
                                .replace("@M", MOD).replace("@U", UTIL))
                files.append(path)
                return path

            def g(package, name, code):
                return add(GAME + ("." + package if package else ""), name, code)

            def m(name, code):
                return add(MOD, name, code)

            g("", "Dungeon", """
                public class Dungeon {
                    public static int depth = 2, branch;
                    public static @G.levels.Level level;
                }
            """)
            g("actors", "Char", """
                public class Char {
                    public enum Alignment { ENEMY, ALLY, NEUTRAL }
                    public enum Property { IMMOVABLE }
                    public java.util.Set<Property> properties = new java.util.HashSet<>();
                    public static boolean hasProp(Char c, Property p) { return c.properties.contains(p); }
                    public int pos, HP = 10, invisible;
                    public Alignment alignment = Alignment.ENEMY;
                    public boolean invulnerable;
                    public boolean isAlive() { return HP > 0; }
                    public boolean isInvulnerable(Class effect) { return invulnerable; }
                    public int evasion = 1;
                    public int defenseSkill(Char c) { return evasion; }
                    public java.util.List<@G.actors.buffs.Buff> buffs = new java.util.ArrayList<>();
                    public <T extends @G.actors.buffs.Buff> java.util.List<T> buffs(Class<T> type) {
                        java.util.List<T> result = new java.util.ArrayList<>();
                        for (@G.actors.buffs.Buff b : buffs) if (type.isInstance(b)) result.add(type.cast(b));
                        return result;
                    }
                    public int attackSkill(Char c) { return 1; }
                    public boolean[] fieldOfView;
                    public static final int INFINITE_EVASION = 1000000;
                }
            """)
            g("actors", "Actor", """
                public class Actor {
                    public static final float TICK = 1;
                    public static float clock = 10;
                    public static float now() { return clock; }
                    public static Char findChar(int p) { return null; }
                }
            """)
            g("actors.hero", "Hero", """
                import java.util.*;
                import @G.actors.Char;
                import @G.actors.buffs.*;
                import @G.items.*;
                import @G.Dungeon;
                public class Hero extends Char {
                    public boolean rooted, flying, resting, ready;
                    public int paralysed;
                    public HeroAction curAction;
                    public float elapsed;
                    public final Belongings belongings = new Belongings();
                    public static class Belongings {
                        public boolean lostInventory() { return false; }
                        public List<Item> backpack = new ArrayList<>();
                        public <T extends Item> T getItem(Class<T> type) {
                            for (Item i : backpack) if (type.isInstance(i)) return type.cast(i);
                            return null;
                        }
                    }
                    public boolean canAttack(Char c) { return Dungeon.level.distance(pos, c.pos) == 1; }
                    public boolean isCharmedBy(Char c) { return false; }
                    public boolean isImmune(Class c) { return true; }
                    public <T extends Buff> T buff(Class<T> type) { return null; }
                    public void search(boolean b) {}
                    public void spendAndNext(float t) { elapsed += t; }
                    public void next() {}
                    public boolean handle(int p) { curAction = new HeroAction.LvlTransition(p); return true; }
                }
            """)
            actions = """
                public class HeroAction {
                    public int dst;
                    public HeroAction(int p) { dst = p; }
                    public static class Attack extends HeroAction {
                        public @G.actors.Char target;
                        public Attack(@G.actors.Char t) { super(t.pos); target = t; }
                    }
            """
            for name in ("Move", "LvlTransition", "PickUp", "Unlock", "OpenChest"):
                actions += f"public static class {name} extends HeroAction {{ public {name}(int p) {{ super(p); }} }}\n"
            g("actors.hero", "HeroAction", actions + "}")
            g("actors.buffs", "Buff", """
                public class Buff {
                    public enum buffType { POSITIVE }
                    protected buffType type;
                    protected boolean announced, revivePersists;
                    protected @G.actors.Char target;
                    protected static final float TICK = 1;
                    public boolean attachTo(@G.actors.Char c) { target = c; c.buffs.add(this); return true; }
                    public void detach() { target.buffs.remove(this); target = null; }
                    public boolean act() { return true; }
                    protected void spend(float n) {}
                    public int icon() { return 0; }
                    public String iconTextDisplay() { return ""; }
                    public String name() { return ""; }
                    public String desc() { return ""; }
                    public void tintIcon(com.watabou.noosa.Image image) {}
                    public void storeInBundle(@U.Bundle bundle) {}
                    public void restoreFromBundle(@U.Bundle bundle) {}
                    public static <T extends Buff> void prolong(@G.actors.hero.Hero h, Class<T> t, float n) {
                        if (t == Levitation.class) h.flying = true;
                    }
                }
            """)
            for name in ("Levitation", "BlobImmunity"):
                g("actors.buffs", name, f"public class {name} extends Buff {{}}")
            g("actors.mobs", "Mob", """
                public class Mob extends @G.actors.Char {
                    public final Object SLEEPING = new Object(), HUNTING = new Object();
                    public Object state = HUNTING;
                }
            """)
            g("actors.mobs.npcs", "NPC", "public class NPC extends @G.actors.mobs.Mob {}")
            g("actors.blobs", "Blob", "public class Blob { public int[] cur; public int volume; }")
            for name in ("CorrosiveGas", "Fire", "ParalyticGas", "ToxicGas"):
                g("actors.blobs", name, f"public class {name} extends Blob {{}}")
            g("items", "Item", """
                public class Item {
                    public boolean cursed, cursedKnown;
                    public boolean isIdentified() { return true; }
                    public void identify() {}
                    public static void updateQuickslot() {}
                }
            """)
            g("items", "Amulet", "public class Amulet extends Item {}")
            g("items", "Heap", """
                public class Heap {
                    public enum Type { HEAP, CHEST, LOCKED_CHEST, CRYSTAL_CHEST, SKELETON, REMAINS, TOMB, FOR_SALE }
                    public Type type = Type.HEAP;
                    public int pos;
                    public boolean seen = true;
                    public java.util.LinkedList<Item> items = new java.util.LinkedList<>();
                    public Item peek() { return items.peek(); }
                    public void open(@G.actors.hero.Hero h) {}
                }
            """)
            g("items.keys", "Key", """
                public class Key extends @G.items.Item {
                    public final int depth;
                    public Key(int d) { depth = d; }
                    public static final float TIME_TO_UNLOCK = 1;
                }
            """)
            for name in ("GoldenKey", "CrystalKey", "IronKey"):
                g("items.keys", name, f"public class {name} extends Key {{ public {name}(int d) {{ super(d); }} }}")
            g("journal", "Notes", "public class Notes { public static int keyCount(@G.items.keys.Key k) { return 0; } }")
            g("levels.traps", "Trap", "public class Trap { public boolean active = true; }")
            g("levels.features", "LevelTransition", """
                public class LevelTransition {
                    public enum Type { REGULAR_ENTRANCE, REGULAR_EXIT, SURFACE }
                    public int destDepth, destBranch;
                    public Type type;
                }
            """)
            terrain = "EMPTY HIGH_GRASS FURROWED_GRASS LOCKED_EXIT LOCKED_DOOR HERO_LKD_DR CRYSTAL_DOOR DOOR OPEN_DOOR SECRET_DOOR EMPTY_SP WALL"
            g("levels", "Terrain", "public class Terrain { public static int "
              + ",".join(f"{name}={i}" for i, name in enumerate(terrain.split())) + "; }")
            add(UTIL, "SparseArray", """
                public class SparseArray<T> extends java.util.HashMap<Integer,T> {
                    public boolean requireLock;
                    public int valueListReads;
                    public T get(int p, T fallback) { return getOrDefault(p, fallback); }
                    public java.util.List<T> valueList() {
                        if (requireLock && !Thread.holdsLock(this)) throw new AssertionError("unsynchronized warning read");
                        valueListReads++;
                        return new java.util.ArrayList<>(values());
                    }
                }
            """)
            g("levels", "Level", """
                import java.util.*;
                import @G.items.Heap;
                import @G.actors.mobs.Mob;
                import @G.actors.blobs.Blob;
                import @G.levels.traps.Trap;
                import @G.levels.features.LevelTransition;
                import @U.SparseArray;
                public class Level {
                    public boolean locked, noTransitions;
                    public boolean[] heroFOV = new boolean[49], visited = heroFOV.clone(),
                            mapped = heroFOV.clone(), pit = heroFOV.clone(), avoid = heroFOV.clone(),
                            passable = heroFOV.clone(), solid = heroFOV.clone();
                    public int[] map = new int[49];
                    public SparseArray<Heap> heaps = new SparseArray<>();
                    public SparseArray<Trap> traps = new SparseArray<>();
                    public SparseArray<Object> plants = new SparseArray<>();
                    public Map<Class,Blob> blobs = new HashMap<>();
                    public List<Mob> mobs = new ArrayList<>();
                    public Level() {
                        Arrays.fill(heroFOV, true); Arrays.fill(visited, true);
                        Arrays.fill(solid, true); Arrays.fill(map, Terrain.WALL);
                        for (int i = 22; i <= 26; i++) floor(i);
                    }
                    public void floor(int p) { passable[p] = true; solid[p] = false; map[p] = Terrain.EMPTY; }
                    public int length() { return 49; }
                    public int width() { return 7; }
                    public int distance(int a, int b) {
                        return Math.max(Math.abs(a/7-b/7), Math.abs(a%7-b%7));
                    }
                    public boolean insideMap(int p) { return p >= 8 && p < 41 && p%7 != 0 && p%7 != 6; }
                    public int exit() { return 25; }
                    public int entrance() { return 23; }
                    public LevelTransition getTransition(int p) {
                        if (noTransitions || (p != 23 && p != 25)) return null;
                        LevelTransition t = new LevelTransition();
                        t.type = p == 23 ? LevelTransition.Type.REGULAR_ENTRANCE : LevelTransition.Type.REGULAR_EXIT;
                        t.destDepth = p == 23 ? 1 : 3;
                        return t;
                    }
                    public static void set(int p, int tile) { @G.Dungeon.level.map[p] = tile; }
                }
            """)
            g("scenes", "GameScene", "public class GameScene { public static void updateMap(int p) {} public static void show(Object wnd) {} }")
            g("ui", "BuffIndicator", "public class BuffIndicator { public static void refreshHero() {} }")
            add("com.watabou.noosa", "Image", "public class Image { public void hardlight(int color) {} }")
            add(UTIL, "Bundle", """
                public class Bundle {
                    public void put(String key, boolean value) {}
                    public boolean contains(String key) { return false; }
                    public boolean getBoolean(String key) { return false; }
                }
            """)
            add("com.spd.mod.journal", "WndForceHitInfo", "public class WndForceHitInfo { public WndForceHitInfo(@M.ModForceHit buff) {} }")
            m("ModAttackObserver", "class ModAttackObserver { static void observe(@G.actors.Char a, @G.actors.Char d) {} }")
            m("ModBuffIconCompat", "class ModBuffIconCompat { static int getFirst(String... names) { return 0; } }")
            m("ModInstantKill", """
                public class ModInstantKill {
                    static boolean enabled;
                    public static boolean forcedKillEnabled(@G.actors.Char c) {
                        return enabled && ModForceHit.isForceHitEnabled(c);
                    }
                }
            """)
            g("actors.mobs.npcs", "VaultSentry", """
                public class VaultSentry extends NPC {
                    public VaultSentry() {
                        alignment = Alignment.NEUTRAL;
                        properties.add(Property.IMMOVABLE);
                        invulnerable = true;
                    }
                }
            """)
            g("utils", "GLog", "public class GLog { public static void i(String s) {} public static void w(String s) {} }")
            add(UTIL, "Callback", "public interface Callback { void call(); }")
            add(UTIL, "Random", "public class Random { public static int Int(int n) { return 0; } }")
            for name, method, args in (
                ("AutorunEquipment", "manage", ""),
                ("AutorunConsumables", "drinkStrength", ""),
                ("AutorunTrinket", "manage", ", @G.levels.Level l"),
                ("AutorunRanged", "attack", ", @G.actors.mobs.Mob m"),
            ):
                m(name, f"class {name} {{ boolean {method}(@G.actors.hero.Hero h{args}) {{ return false; }} }}")
            m("AutorunShop", """
                import @G.actors.hero.Hero; import @G.items.*; import @G.levels.Level;
                class AutorunShop {
                    boolean pendingBag(Hero h, Level l) { return false; }
                    static boolean missingBag(Hero h, Item i) { return false; }
                    Heap target(Hero h, AutorunPath p) { return null; }
                    Sale funding(Hero h, AutorunPath p) { return null; }
                    boolean buy(Hero h, Heap o) { return false; }
                    boolean sell(Hero h, Sale s) { return false; }
                    static class Sale { int stand; }
                }
            """)
            m("ModAutorun", """
                import @G.actors.hero.Hero; import @G.actors.mobs.Mob; import @G.levels.Level;
                class ModAutorun {
                    static final ModAutorun INSTANCE = new ModAutorun();
                    int installs;
                    static ModAutorun find(Hero h) { return INSTANCE; }
                    static class Attack { Level level; Mob mob; int cell; }
                    Attack takeAttack() { return null; }
                    void installMotion(Hero h, AutorunController c) { installs++; }
                }
            """)
            m("ModLootStorage", "class ModLootStorage { void loot(@G.actors.hero.Hero h) {} }")
            m("ModLoot", "class ModLoot { static class Collect { static boolean isCollectable(@G.items.Heap.Type t) { return true; } } }")
            m("AutorunInventory", """
                import @G.actors.hero.Hero; import @G.items.Item; import @G.levels.Level;
                class AutorunInventory {
                    static class Entry { Item item; }
                    static java.util.List<Entry> items(Hero h) { return java.util.Collections.emptyList(); }
                    static boolean makeRoom(Hero h, Level l, Item i) { return false; }
                    static boolean ordinaryExit(Level l, int p) { return !l.locked && p == l.exit(); }
                    static ModLootStorage preferredStorage(Hero h) { return null; }
                }
            """)
            m("ModItemKind", "class ModItemKind { static String WAND = \"wand\"; static boolean is(@G.items.Item i, String k) { return false; } }")
            m("AutorunTransition", "class AutorunTransition { static void watch() {} }")
            marker = g("effects", "TargetedCell", """
                import @U.SparseArray;
                public class TargetedCell {
                    private int pos;
                    private float time;
                    private static SparseArray<TargetedCell> cells = new SparseArray<>();
                    static { cells.requireLock = true; }
                    public static void mark(int p, float deadline) {
                        synchronized (cells) {
                            TargetedCell cell = new TargetedCell();
                            cell.pos = p; cell.time = deadline;
                            cells.put(p, cell);
                        }
                    }
                    public static void clear() { synchronized (cells) { cells.clear(); } }
                    public static void replace() { cells = new SparseArray<>(); cells.requireLock = true; }
                }
            """)
            m("WarningFixture", """
                import @G.Dungeon;
                import @G.actors.Actor;
                import @G.actors.Char;
                import @G.actors.buffs.Buff;
                import @G.actors.hero.*;
                import @G.actors.mobs.Mob;
                import @G.items.*;
                import @G.levels.*;
                import @U.Callback;

                public class WarningFixture {
                    static Hero h;
                    static Level l;
                    static AutorunController c;
                    static Class<?> marker;

                    static void mark(int p, float deadline) throws Exception {
                        marker.getMethod("mark", int.class, float.class).invoke(null, p, deadline);
                    }
                    static void clear() throws Exception { marker.getMethod("clear").invoke(null); }
                    static void reset() throws Exception {
                        if (marker != null) clear();
                        Actor.clock = 10;
                        l = Dungeon.level = new Level();
                        h = new Hero(); h.pos = 24;
                        c = new AutorunController();
                        ModAutorun.INSTANCE.installs = 0;
                    }
                    static Mob enemy(int p) {
                        Mob mob = new Mob(); mob.pos = p; l.mobs.add(mob); return mob;
                    }
                    static void loot(int p) {
                        Heap heap = new Heap();
                        heap.pos = p; heap.items.add(new Item()); l.heaps.put(p, heap);
                    }
                    static void move(int p) {
                        assert h.curAction instanceof HeroAction.Move && h.curAction.dst == p;
                    }
                    static void attack(Mob mob) {
                        assert h.curAction instanceof HeroAction.Attack
                                && ((HeroAction.Attack) h.curAction).target == mob;
                    }
                    static class Ability extends Buff implements ModAutoAttack {
                        int flashed = -1;
                        public boolean assassinEnabled() { return true; }
                        public boolean flash(int p) { flashed = p; h.pos = p; return true; }
                        public int landing(Char c) { return -1; }
                        public void strike(Char c, int p, Callback cb) { throw new AssertionError(); }
                    }

                    static void forceHit() throws Exception {
                        reset();
                        Mob enemy = enemy(23); enemy.evasion = Char.INFINITE_EVASION;
                        AutorunPath path = new AutorunPath(l);
                        path.prepare(h);
                        assert AutorunController.cannotFight(h, enemy) && path.dangerous(h.pos);
                        assert new AutorunController().step(h, l, false, false); move(25);

                        // Real ModForceHit: presence alone is not the policy;
                        // read its current enabled state each decision.
                        Class<?> type = Class.forName("@M.ModForceHit");
                        Buff buff = (Buff) type.getConstructor().newInstance();
                        assert buff.attachTo(h);
                        java.lang.reflect.Method toggle = type.getMethod("toggleForceHit");
                        java.lang.reflect.Method hit = type.getMethod("forceHitCheck", Char.class, Char.class);
                        path.prepare(h);
                        assert !AutorunController.cannotFight(h, enemy) && !path.dangerous(h.pos);
                        assert (Boolean) hit.invoke(null, h, enemy);
                        assert c.step(h, l, false, false); attack(enemy);
                        toggle.invoke(buff);
                        path.prepare(h);
                        assert AutorunController.cannotFight(h, enemy) && path.dangerous(h.pos);
                        assert c.step(h, l, false, false); move(25);
                        toggle.invoke(buff);
                        assert c.step(h, l, false, false); attack(enemy);

                        // Infinite evasion and native invulnerability are distinct.
                        enemy.invulnerable = true;
                        path.prepare(h);
                        assert AutorunController.cannotFight(h, enemy) && path.dangerous(h.pos);
                        assert !(Boolean) hit.invoke(null, h, enemy);
                        assert new AutorunController().step(h, l, false, false); move(25);
                        enemy.invulnerable = false;
                        buff.detach();
                        assert AutorunController.cannotFight(h, enemy);

                        // Force Hit by itself must not make a passive device safe.
                        reset();
                        buff = (Buff) type.getConstructor().newInstance(); assert buff.attachTo(h);
                        Mob device = new @G.actors.mobs.npcs.NPC();
                        device.pos = 23; device.alignment = Char.Alignment.NEUTRAL;
                        device.properties.add(Char.Property.IMMOVABLE);
                        device.evasion = Char.INFINITE_EVASION;
                        device.fieldOfView = new boolean[l.length()]; device.fieldOfView[h.pos] = true;
                        l.map[h.pos] = Terrain.EMPTY_SP; l.mobs.add(device);
                        path = new AutorunPath(l); path.prepare(h);
                        assert AutorunController.cannotFight(h, device) && path.dangerous(h.pos);

                        // Preserve the separate dual-buff sentry execution policy.
                        l.mobs.clear();
                        Mob sentry = new @G.actors.mobs.npcs.VaultSentry();
                        sentry.pos = 23; l.mobs.add(sentry);
                        assert AutorunController.cannotFight(h, sentry);
                        ModInstantKill.enabled = true;
                        assert !AutorunController.cannotFight(h, sentry);
                        assert new AutorunController().step(h, l, false, false); attack(sentry);
                        ModInstantKill.enabled = false;
                    }

                    static void corridor() throws Exception {
                        reset(); l.noTransitions = true; h.pos = 22; loot(26);
                        assert c.step(h, l, false, false); move(23);
                        // Simulate the ordinary Hero.act movement and ready state.
                        assert c.continueMotion(h, l, false);
                        h.pos = 23; h.ready = false;
                    }

                    static void motion() throws Exception {
                        corridor();
                        int scans = l.traps.valueListReads;
                        // Changing unrelated terrain, FOV and mapping must not
                        // return to ready() or rebuild the floor-wide hazard state.
                        l.floor(8); l.visited[8] = false; l.mapped[9] = true;
                        l.visited[24] = false; // visible, though not visited
                        assert c.continueMotion(h, l, false); move(24);
                        h.pos = 24;
                        l.visited[25] = false; l.heroFOV[25] = false; l.mapped[25] = true;
                        assert c.continueMotion(h, l, false); move(25);
                        h.pos = 25;
                        assert c.continueMotion(h, l, false); move(26);
                        h.pos = 26;
                        assert !c.continueMotion(h, l, false);
                        assert l.traps.valueListReads == scans : "full-floor hazard scan during continuation";
                        assert c.step(h, l, false, false);
                        assert h.curAction instanceof HeroAction.PickUp && h.curAction.dst == 26;

                        // A local invalidation must still stop before the next tile.
                        for (int scenario = 0; scenario < 12; scenario++) {
                            corridor();
                            switch (scenario) {
                                case 0: l.pit[24] = true; break;
                                case 1: l.traps.put(24, new @G.levels.traps.Trap()); break;
                                case 2: l.traps.put(23, new @G.levels.traps.Trap()); break;
                                case 3: enemy(25); break;
                                case 4: enemy(24).alignment = Char.Alignment.ALLY; break;
                                case 5: loot(22); l.heaps.get(22).items.addFirst(new @G.items.keys.GoldenKey(2)); break;
                                case 6:
                                    if (!AutorunWarnings.available()) continue;
                                    mark(24, 12); break;
                                case 7: l.map[24] = Terrain.LOCKED_DOOR; break;
                                case 8: l.visited[24] = false; l.heroFOV[24] = false; l.mapped[24] = false; break;
                                case 9:
                                    @G.actors.blobs.ToxicGas gas = new @G.actors.blobs.ToxicGas();
                                    gas.cur = new int[l.length()]; gas.cur[24] = 1;
                                    l.blobs.put(gas.getClass(), gas); break;
                                case 10: l.map[17] = Terrain.SECRET_DOOR; break;
                                case 11: l.heaps.get(26).items.addFirst(new Item()); break;
                            }
                            assert !c.continueMotion(h, l, false) : "motion failed to stop: " + scenario;
                            move(23);
                        }
                        // A passive device threatening the special floor still
                        // uses the full danger calculation.
                        corridor();
                        l.map[24] = Terrain.EMPTY_SP;
                        Mob device = new @G.actors.mobs.npcs.NPC();
                        device.pos = 8; device.alignment = Char.Alignment.NEUTRAL;
                        device.properties.add(Char.Property.IMMOVABLE);
                        device.invulnerable = true;
                        device.fieldOfView = new boolean[l.length()]; device.fieldOfView[24] = true;
                        l.mobs.add(device);
                        assert !c.continueMotion(h, l, false);

                        // An interrupted route can resume through the ordinary
                        // controller even after an unrelated map change.
                        corridor();
                        l.floor(8); l.visited[8] = false;
                        h.curAction = null; h.ready = true;
                        assert c.step(h, l, false, false); move(24);
                    }

                    public static void main(String[] args) throws Exception {
                        if (args[0].equals("force_hit")) { forceHit(); return; }
                        if (args[0].equals("no_force_hit")) {
                            reset(); Mob enemy = enemy(23); enemy.evasion = Char.INFINITE_EVASION;
                            assert AutorunController.cannotFight(h, enemy);
                            assert c.step(h, l, false, false); move(25);
                            return;
                        }
                        if (!args[0].equals("modern")) {
                            assert !AutorunWarnings.available();
                            motion();
                            reset(); Mob enemy = enemy(25);
                            assert c.step(h, l, true, false); attack(enemy);
                            return;
                        }
                        marker = Class.forName("@G.effects.TargetedCell");
                        assert AutorunWarnings.available();
                        motion();
                        reset();
                        mark(24, 10); mark(25, 12); mark(-1, 20); mark(999, 20);
                        AutorunPath path = new AutorunPath(l);
                        path.prepare(h);
                        assert path.warned(24) && path.dangerous(24) && !path.safe(25);
                        assert path.warningEscape(24) == 23;
                        path.scan(22); assert !path.reached(24);
                        Actor.clock = 10.1f;
                        path.prepare(h);
                        assert !path.warned(24) && path.safe(24) && path.warned(25);
                        marker.getMethod("replace").invoke(null);
                        path.prepare(h); assert path.safe(25);

                        // An adjacent enemy never takes priority over an imminent telegraph.
                        reset(); Mob enemy = enemy(25);
                        mark(24, 12); mark(25, 12);
                        assert c.step(h, l, true, false); move(23);
                        clear(); h.pos = 24; assert new AutorunController().step(h, l, true, false); attack(enemy);

                        // No immediate safe square: flash before attacking, even on a sealed floor.
                        reset(); l.locked = true; enemy = enemy(25);
                        mark(23, 12); mark(24, 12); mark(25, 12);
                        Ability ability = new Ability(); h.buffs.add(ability);
                        assert c.step(h, l, true, false);
                        assert ability.flashed == 22 || ability.flashed == 26;

                        // Locked doors still block emergency teleport routes.
                        reset(); l.locked = true;
                        mark(23, 12); mark(24, 12); mark(25, 12);
                        l.map[23] = l.map[25] = Terrain.LOCKED_DOOR;
                        ability = new Ability(); h.buffs.add(ability);
                        assert c.step(h, l, true, false) && ability.flashed == -1 && h.elapsed > 0;

                        // No safe landing or move: fight, then wait a native turn if alone.
                        reset(); enemy = enemy(25); ability = new Ability(); h.buffs.add(ability);
                        for (int p = 22; p <= 26; p++) mark(p, 12);
                        assert c.step(h, l, true, false); attack(enemy);
                        assert ability.flashed == -1;
                        l.mobs.clear();
                        assert c.step(h, l, true, false) && h.elapsed > 0 && h.curAction == null;
                        Actor.clock = 13;
                        assert c.step(h, l, false, false) && h.curAction instanceof HeroAction.Move;

                        // An unrelated warning in the next square prevents entering it.
                        reset(); h.pos = 22; loot(26); mark(23, 12);
                        assert c.step(h, l, false, false) && h.curAction == null;
                        Actor.clock = 13; assert c.step(h, l, false, false); move(23);

                        // New warning between render submission and first native Move.
                        reset(); h.pos = 22; loot(26);
                        assert c.step(h, l, false, false); move(23);
                        assert ModAutorun.INSTANCE.installs == 1;
                        mark(23, 12);
                        assert !c.continueMotion(h, l, false) && h.curAction == null;
                        assert c.step(h, l, false, false) && h.curAction == null;

                        // New warning after the first step: no cached continuation into it.
                        reset(); h.pos = 22; loot(26);
                        assert c.step(h, l, false, false); move(23);
                        h.pos = 23; mark(24, 12);
                        assert !c.continueMotion(h, l, false);
                        move(23); // old, completed action; native Hero.act will finish it
                        h.curAction = null;
                        assert c.step(h, l, false, false);
                        assert !(h.curAction instanceof HeroAction.Move) || h.curAction.dst != 24;

                        // A single-step combat approach receives the same warning recheck.
                        reset(); h.pos = 22; enemy(24);
                        assert c.step(h, l, false, false); move(23);
                        assert ModAutorun.INSTANCE.installs == 1;
                        mark(23, 12);
                        assert !c.continueMotion(h, l, false) && h.curAction == null;
                    }
                }
            """)
            actual = ROOT / "core/src/main/java/com/spd/mod/mechanics"
            files.extend(actual / (name + ".java") for name in (
                "AutorunWarnings", "AutorunPath", "AutorunController", "AutorunKeys", "ModAutoAttack", "ModForceHit",
            ))
            compiled = work / "classes"
            subprocess.run([*javac, "-d", compiled, *files], check=True)

            def run(variant):
                with self.subTest(variant=variant):
                    subprocess.run([java, "-ea", "-Xverify:all", "-cp", compiled,
                                    MOD + ".WarningFixture", variant], check=True, timeout=20)

            run("modern")
            run("force_hit")
            # Replace only the target marker ABI; the payload class files stay unchanged.
            marker.write_text(marker.read_text().replace("private float time", "private double time"))
            subprocess.run([*javac, "-cp", compiled, "-d", compiled, marker], check=True)
            run("incompatible")
            marker.write_text("package " + GAME + ".effects; public class TargetedCell {}")
            subprocess.run([*javac, "-cp", compiled, "-d", compiled, marker], check=True)
            run("legacy")
            (compiled / GAME.replace(".", "/") / "effects/TargetedCell.class").unlink()
            run("absent")
            # No Force Hit in a narrow injection: Autorun remains independent.
            (compiled / MOD.replace(".", "/") / "ModForceHit.class").unlink()
            run("no_force_hit")


if __name__ == "__main__":
    unittest.main()
