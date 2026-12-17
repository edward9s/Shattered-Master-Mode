package com.spd.mod.mechanics;

import com.shatteredpixel.shatteredpixeldungeon.Dungeon;
import com.shatteredpixel.shatteredpixeldungeon.actors.Actor;
import com.shatteredpixel.shatteredpixeldungeon.actors.hero.Hero;
import com.shatteredpixel.shatteredpixeldungeon.items.Item;
import com.shatteredpixel.shatteredpixeldungeon.levels.Level;
import com.shatteredpixel.shatteredpixeldungeon.levels.Terrain;
import com.shatteredpixel.shatteredpixeldungeon.utils.GLog;

import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.util.ArrayList;
import java.util.List;

/** Optional native trinket alchemy. No trinket/toolkit classes in the injected ABI. */
final class AutorunTrinket {
    private static final String[] PREFERRED = {
            "PetrifiedSeed", "ShardOfOblivion", "ParchmentScrap", "MimicTooth",
            "CrackedSpyglass", "SaltCube", "FerretTuft"
    };
    private static final String ITEMS = prefix(Item.class);
    private static final String ROOT = prefix(Dungeon.class);
    private static final Api API = load();
    private static boolean disabled;

    private static String prefix(Class<?> type) {
        String name = type.getName();
        return name.substring(0, name.lastIndexOf('.') + 1);
    }

    private static Class<?> type(String name) throws ClassNotFoundException {
        return Class.forName(name, false, Item.class.getClassLoader());
    }

    private static Field field(Class<?> owner, String name, Class<?> expected)
            throws ReflectiveOperationException {
        Field f = owner.getDeclaredField(name);
        if (!expected.isAssignableFrom(f.getType())) throw new NoSuchFieldException(name);
        f.setAccessible(true);
        return f;
    }

    private static Method method(Class<?> owner, String name, Class<?> result, Class<?>... args)
            throws ReflectiveOperationException {
        Method m = owner.getMethod(name, args);
        if (!result.isAssignableFrom(m.getReturnType())) throw new NoSuchMethodException(name);
        return m;
    }

    private static Field staticField(Class<?> owner, String name, Class<?> expected)
            throws ReflectiveOperationException {
        Field f = field(owner, name, expected);
        if (!Modifier.isStatic(f.getModifiers())) throw new NoSuchFieldException(name);
        return f;
    }

    private static Method staticMethod(Class<?> owner, String name, Class<?> result, Class<?>... args)
            throws ReflectiveOperationException {
        Method m = method(owner, name, result, args);
        if (!Modifier.isStatic(m.getModifiers())) throw new NoSuchMethodException(name);
        return m;
    }

    private static Api load() {
        Class<?> catalyst;
        try {
            catalyst = type(ITEMS + "trinkets.TrinketCatalyst");
        } catch (ClassNotFoundException absent) {
            return null;
        } catch (LinkageError | RuntimeException e) {
            GLog.w("Autorun: trinket API unavailable: " + e);
            return null;
        }
        try {
            return new Api(catalyst);
        } catch (ReflectiveOperationException | LinkageError | RuntimeException e) {
            GLog.w("Autorun: incompatible trinket API: " + e);
            return null;
        }
    }

    static Item choose(List<? extends Item> offers) {
        for (String preferred : PREFERRED) {
            for (Item offer : offers) {
                if (offer.getClass().getSimpleName().equals(preferred)) return offer;
            }
        }
        return offers.get(0);
    }

    static boolean knownPot(Level level, int terrain) {
        for (int p = 0; p < level.length(); p++) {
            if (level.map[p] == terrain && (level.visited[p] || level.mapped[p] || level.heroFOV[p]))
                return true;
        }
        return false;
    }

    private static ArrayList<Item> ingredients(Item item) {
        ArrayList<Item> result = new ArrayList<>(1);
        result.add(item);
        return result;
    }

    boolean manage(Hero hero, Level level) {
        if (API == null || disabled || hero.belongings.lostInventory()) return false;
        Item catalyst = null, trinket = null;
        for (Item item : hero.belongings) {
            if (item.quantity() != 1) continue;
            if (API.catalyst.isInstance(item)) catalyst = item;
            else if (API.trinket.isInstance(item)) trinket = item;
        }
        if (catalyst == null && trinket == null) return false;
        Item input = catalyst != null ? catalyst : trinket;
        if (!hero.belongings.backpack.contains(input)) return false;
        Plan plan;
        try {
            plan = API.plan(hero, level, input);
        } catch (ReflectiveOperationException | LinkageError | RuntimeException e) {
            disabled = true;
            GLog.w("Autorun: trinket planning failed; feature disabled: " + e);
            return false;
        }
        if (plan == null) return false;
        // The plan is validated before consuming anything. A failure after commit
        // starts must be explicit, rather than retrying a potentially spent recipe.
        try {
            API.commit(hero, level, plan);
            return true;
        } catch (ReflectiveOperationException | LinkageError | RuntimeException e) {
            disabled = true;
            throw new IllegalStateException("Autorun trinket transaction failed", e);
        }
    }

    private static final class Recipe {
        final Object instance;
        final Method test, cost, brew;

        Recipe(Class<?> owner) throws ReflectiveOperationException {
            instance = owner.getConstructor().newInstance();
            test = method(owner, "testIngredients", boolean.class, ArrayList.class);
            cost = method(owner, "cost", int.class, ArrayList.class);
            brew = method(owner, "brew", Item.class, ArrayList.class);
        }

        boolean accepts(Item item) throws ReflectiveOperationException {
            return (Boolean) test.invoke(instance, ingredients(item));
        }

        int cost(Item item) throws ReflectiveOperationException {
            int value = (Integer) cost.invoke(instance, ingredients(item));
            if (value < 0) throw new IllegalStateException("Negative recipe cost");
            return value;
        }
    }

    /** Optional toolkit capability is independent of the catalyst and pot. */
    private static final class Toolkit {
        final Class<?> type;
        final Field warm;
        final String action;
        final Method available, consume;

        Toolkit() throws ReflectiveOperationException {
            type = type(ITEMS + "artifacts.AlchemistsToolkit").asSubclass(Item.class);
            warm = field(type, "warmUpDelay", float.class);
            action = (String) type.getField("AC_BREW").get(null);
            available = method(type, "availableEnergy", int.class);
            consume = method(type, "consumeEnergy", int.class, int.class);
        }

        Item ready(Hero hero) throws ReflectiveOperationException {
            for (Item item : hero.belongings) {
                if (type.isInstance(item) && item.isEquipped(hero) && !item.cursed
                        && warm.getFloat(item) <= 0 && item.actions(hero).contains(action)) return item;
            }
            return null;
        }

        static Toolkit load() {
            try {
                return new Toolkit();
            } catch (ClassNotFoundException absent) {
                return null;
            } catch (ReflectiveOperationException | LinkageError | RuntimeException e) {
                GLog.w("Autorun: portable trinket alchemy unavailable: " + e);
                return null;
            }
        }
    }

    private static final class Plan {
        final Item input, output, kit;
        final int cost, energy, portable;
        final boolean create;

        Plan(Item input, Item output, Item kit, int cost, int energy, int portable, boolean create) {
            this.input = input;
            this.output = output;
            this.kit = kit;
            this.cost = cost;
            this.energy = energy;
            this.portable = portable;
            this.create = create;
        }
    }

    private static final class Api {
        final Class<?> catalyst, trinket, crystal;
        final Recipe create, upgrade;
        final Field offers, energy, crafted;
        final Method random, countUse, countUses, badges;
        final Object category;
        final int offerCount, pot;
        final Toolkit toolkit;

        Api(Class<?> catalyst) throws ReflectiveOperationException {
            this.catalyst = catalyst.asSubclass(Item.class);
            trinket = type(ITEMS + "trinkets.Trinket").asSubclass(Item.class);
            create = new Recipe(type(catalyst.getName() + "$Recipe"));
            upgrade = new Recipe(type(trinket.getName() + "$UpgradeTrinket"));
            offers = field(catalyst, "rolledTrinkets", List.class);
            Class<?> window = type(catalyst.getName() + "$WndTrinket");
            offerCount = staticField(window, "NUM_TRINKETS", int.class).getInt(null);
            if (offerCount <= 0) throw new IllegalStateException("Invalid native offer count");
            Class<?> generator = type(ITEMS + "Generator");
            Class<?> categories = type(generator.getName() + "$Category");
            category = categories.getField("TRINKET").get(null);
            random = staticMethod(generator, "random", Item.class, categories);
            pot = Terrain.class.getField("ALCHEMY").getInt(null);
            energy = staticField(Dungeon.class, "energy", int.class);
            crystal = type(ITEMS + "EnergyCrystal").asSubclass(Item.class);
            Class<?> catalog = type(ROOT + "journal.Catalog");
            countUse = staticMethod(catalog, "countUse", void.class, Class.class);
            countUses = staticMethod(catalog, "countUses", void.class, Class.class, int.class);
            crafted = staticField(type(ROOT + "Statistics"), "itemsCrafted", int.class);
            badges = staticMethod(type(ROOT + "Badges"), "validateItemsCrafted", void.class);
            toolkit = Toolkit.load();
        }

        @SuppressWarnings("unchecked")
        private Item roll(Item input) throws ReflectiveOperationException {
            List<Item> list = (List<Item>) offers.get(input);
            if (list == null || list.size() > offerCount) throw new IllegalStateException("Invalid trinket offers");
            for (Item item : list) {
                if (!trinket.isInstance(item)) throw new IllegalStateException("Invalid trinket offer");
            }
            while (list.size() < offerCount) {
                Item item = (Item) random.invoke(null, category);
                if (!trinket.isInstance(item)) throw new IllegalStateException("Generator returned a non-trinket");
                list.add(item);
            }
            // Mutate the native persisted list, not a second random draw.
            return choose(list);
        }

        Plan plan(Hero hero, Level level, Item input) throws ReflectiveOperationException {
            boolean creating = catalyst.isInstance(input);
            Recipe recipe = creating ? create : upgrade;
            if (!recipe.accepts(input)) return null;
            int cost = recipe.cost(input);
            int global = energy.getInt(null);
            if (global < 0) throw new IllegalStateException("Negative global energy");
            Item kit = null;
            int portable = 0;
            if (!knownPot(level, pot) || global < cost) {
                if (toolkit == null || (kit = toolkit.ready(hero)) == null) return null;
                portable = (Integer) toolkit.available.invoke(kit);
                if (portable < 0) throw new IllegalStateException("Negative toolkit energy");
            }
            if ((long) global + portable < cost) return null;
            Item output;
            if (creating) {
                output = roll(input);
            } else {
                // Native upgrade consumes its input. Run it on an isolated copy
                // first, so an invalid result cannot consume the player's item.
                Item copy = input.duplicate();
                if (copy == input || copy == null || copy.getClass() != input.getClass()
                        || copy.level() != input.level() || copy.quantity() != 1
                        || !recipe.accepts(copy) || recipe.cost(copy) != cost)
                    throw new IllegalStateException("Invalid upgrade input copy");
                output = (Item) recipe.brew.invoke(recipe.instance, ingredients(copy));
                if (output == null || output == input || output.getClass() != input.getClass()
                        || output.level() != input.level() + 1)
                    throw new IllegalStateException("Native upgrade returned an invalid result");
            }
            if (output.quantity() != 1) throw new IllegalStateException("Invalid trinket quantity");
            return new Plan(input, output, kit, cost, global, portable, creating);
        }

        void commit(Hero hero, Level level, Plan plan) throws ReflectiveOperationException {
            if (energy.getInt(null) != plan.energy) throw new IllegalStateException("Energy changed during recipe");
            if (plan.kit != null && (Integer) toolkit.available.invoke(plan.kit) != plan.portable)
                throw new IllegalStateException("Toolkit energy changed during recipe");
            if (!hero.belongings.backpack.contains(plan.input))
                throw new IllegalStateException("Recipe input disappeared");
            plan.input.detachAll(hero.belongings.backpack);
            if (hero.belongings.backpack.contains(plan.input))
                throw new IllegalStateException("Recipe input was not detached");
            int globalCost = plan.cost;
            if (plan.kit != null) globalCost = (Integer) toolkit.consume.invoke(plan.kit, plan.cost);
            if (globalCost != Math.max(0, plan.cost - plan.portable) || globalCost > plan.energy)
                throw new IllegalStateException("Native toolkit spent unexpected energy");
            energy.setInt(null, plan.energy - globalCost);
            countUses.invoke(null, crystal, globalCost);
            if (plan.create) {
                countUse.invoke(null, plan.input.getClass());
                plan.output.identify();
            }
            if (!plan.output.collect()) level.drop(plan.output, hero.pos);
            crafted.setInt(null, crafted.getInt(null) + 1);
            badges.invoke(null);
            Item.updateQuickslot();
            hero.spendAndNext(Actor.TICK);
        }
    }
}
