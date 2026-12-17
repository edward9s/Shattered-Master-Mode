package com.spd.mod.mechanics;

import com.shatteredpixel.shatteredpixeldungeon.Dungeon;
import com.shatteredpixel.shatteredpixeldungeon.actors.Actor;
import com.shatteredpixel.shatteredpixeldungeon.actors.hero.Hero;
import com.shatteredpixel.shatteredpixeldungeon.items.Item;
import com.shatteredpixel.shatteredpixeldungeon.items.potions.Potion;
import com.shatteredpixel.shatteredpixeldungeon.levels.Level;
import com.shatteredpixel.shatteredpixeldungeon.levels.Terrain;
import com.shatteredpixel.shatteredpixeldungeon.utils.GLog;

import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.util.ArrayList;
import java.util.Comparator;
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
        ArrayList<AutorunInventory.Entry> items = AutorunInventory.items(hero);
        AutorunInventory.Entry catalyst = null, trinket = null;
        for (AutorunInventory.Entry entry : items) {
            Item item = entry.item;
            if (item.quantity() != 1) continue;
            if (catalyst == null && API.catalyst.isInstance(item)) catalyst = entry;
            else if (trinket == null && API.trinket.isInstance(item)) trinket = entry;
        }
        if (catalyst == null && trinket == null) return false;
        AutorunInventory.Entry input = catalyst != null ? catalyst : trinket;
        Plan plan;
        try {
            plan = API.plan(hero, level, input, items);
        } catch (ReflectiveOperationException | LinkageError | RuntimeException e) {
            disabled = true;
            GLog.w("Autorun: trinket planning failed; feature disabled: " + e);
            return false;
        }
        if (plan == null) {
            // A stored trinket has no passive effect until carried. Retrieve it
            // when a real backpack slot is available, even without alchemy energy.
            if (trinket != null && trinket.origin != null
                    && hero.belongings.backpack.canHold(trinket.item)) {
                Item item = trinket.take(1);
                if (!item.collect()) {
                    trinket.origin.storeExtracted(item);
                    return false;
                }
                hero.spendAndNext(Actor.TICK);
                return true;
            }
            return false;
        }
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

    // Fuel is optional even when the host supports trinkets. Resolve energyVal
    // and Seed at runtime so older hosts keep their existing-energy alchemy.
    private static final class Fuel {
        final AutorunInventory.Entry entry;
        final int quantity, energy;

        Fuel(AutorunInventory.Entry entry, int quantity, int energy) {
            this.entry = entry;
            this.quantity = quantity;
            this.energy = energy;
        }
    }

    private static final class FuelApi {
        final Class<?> seed;
        final Method value;

        FuelApi() throws ReflectiveOperationException {
            seed = type(ROOT + "plants.Plant$Seed").asSubclass(Item.class);
            value = method(Item.class, "energyVal", int.class);
        }

        static FuelApi load() {
            try {
                return new FuelApi();
            } catch (ReflectiveOperationException | LinkageError | RuntimeException e) {
                GLog.w("Autorun: trinket fuel unavailable: " + e);
                return null;
            }
        }

        int value(Item item) throws ReflectiveOperationException {
            return (Integer) value.invoke(item);
        }

        private boolean eligible(Hero hero, Item item) {
            if (item.quantity() <= 0 || item.unique || item.isEquipped(hero)
                    || Dungeon.quickslot.contains(item)
                    || AutorunConsumables.isStrength(item)) return false;
            // Preserve quest seeds and important permanent/survival potions,
            // including subclasses supplied by the host.
            for (Class<?> cl = item.getClass(); cl != null; cl = cl.getSuperclass()) {
                String name = cl.getName();
                if (name.equals(ROOT + "plants.Rotberry$Seed")
                        || name.equals(ROOT + "plants.Starflower$Seed")
                        || name.equals(ROOT + "plants.Stormvine$Seed")) return false;
                String simple = cl.getSimpleName();
                if ("PotionOfHealing".equals(simple) || "PotionOfExperience".equals(simple)
                        || "PotionOfLevitation".equals(simple) || "PotionOfPurity".equals(simple)
                        || "PotionOfMastery".equals(simple) || "PotionOfDivineInspiration".equals(simple)
                        || "PotionOfCleansing".equals(simple)) return false;
            }
            return seed.isInstance(item) || item instanceof Potion;
        }

        ArrayList<Fuel> plan(Hero hero, int missing, List<AutorunInventory.Entry> items)
                throws ReflectiveOperationException {
            ArrayList<AutorunInventory.Entry> supplies = new ArrayList<>();
            for (AutorunInventory.Entry entry : items) {
                if (eligible(hero, entry.item) && value(entry.item) > 0) supplies.add(entry);
            }
            supplies.sort(Comparator.comparing((AutorunInventory.Entry entry) -> !seed.isInstance(entry.item))
                    .thenComparing(Comparator.comparingInt((AutorunInventory.Entry entry) -> entry.item.quantity()).reversed()));
            ArrayList<Fuel> result = new ArrayList<>();
            for (AutorunInventory.Entry entry : supplies) {
                if (missing <= 0) break;
                Item item = entry.item;
                Item copy = item.duplicate();
                if (copy == null || copy == item || copy.getClass() != item.getClass()
                        || copy.quantity() != item.quantity() || value(copy) != value(item))
                    throw new IllegalStateException("Invalid alchemy fuel copy");
                int count = 1;
                int energy = value(copy.quantity(count));
                while (energy < missing && count < item.quantity()) {
                    energy = value(copy.quantity(++count));
                }
                if (energy <= 0) continue;
                result.add(new Fuel(entry, count, energy));
                missing -= energy;
            }
            // Never spend a partial budget on a recipe that cannot finish.
            return missing <= 0 ? result : null;
        }

        int consume(Hero hero, List<Fuel> fuels) throws ReflectiveOperationException {
            // Validate all portions before the first inventory mutation.
            for (Fuel fuel : fuels) {
                Item item = fuel.entry.item;
                if (!fuel.entry.present() || !eligible(hero, item) || item.quantity() < fuel.quantity)
                    throw new IllegalStateException("Alchemy fuel disappeared");
                Item copy = item.duplicate();
                if (copy == null || copy == item || copy.getClass() != item.getClass()
                        || value(copy.quantity(fuel.quantity)) != fuel.energy)
                    throw new IllegalStateException("Alchemy fuel value changed");
            }
            int total = 0;
            ArrayList<Item> consumed = new ArrayList<>();
            for (Fuel fuel : fuels) {
                Item portion = fuel.entry.take(fuel.quantity);
                if (value(portion) != fuel.energy)
                    throw new IllegalStateException("Consumed fuel differs from plan");
                consumed.add(portion);
                total = Math.addExact(total, fuel.energy);
            }
            // As in native alchemy, reveal consumed potion types only after
            // all portions have been valued, so identification cannot change costs.
            for (Item item : consumed) {
                if (item instanceof Potion && !item.isIdentified()) item.identify();
            }
            return total;
        }
    }

    private static final class Plan {
        final AutorunInventory.Entry input;
        final Item output, kit;
        final int cost, energy, portable;
        final boolean create;
        final List<Fuel> fuels;

        Plan(AutorunInventory.Entry input, Item output, Item kit, int cost, int energy, int portable,
                boolean create, List<Fuel> fuels) {
            this.input = input;
            this.output = output;
            this.kit = kit;
            this.cost = cost;
            this.energy = energy;
            this.portable = portable;
            this.create = create;
            this.fuels = fuels;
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
        final FuelApi fuel;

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
            fuel = FuelApi.load();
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

        Plan plan(Hero hero, Level level, AutorunInventory.Entry entry,
                List<AutorunInventory.Entry> items) throws ReflectiveOperationException {
            Item input = entry.item;
            boolean creating = catalyst.isInstance(input);
            Recipe recipe = creating ? create : upgrade;
            if (!recipe.accepts(input)) return null;
            int cost = recipe.cost(input);
            int global = energy.getInt(null);
            if (global < 0) throw new IllegalStateException("Negative global energy");
            Item kit = null;
            int portable = 0;
            boolean potKnown = knownPot(level, pot);
            if ((!potKnown || global < cost) && toolkit != null && (kit = toolkit.ready(hero)) != null) {
                portable = (Integer) toolkit.available.invoke(kit);
                if (portable < 0) throw new IllegalStateException("Negative toolkit energy");
            }
            if (!potKnown && kit == null) return null;
            int missing = (int) Math.max(0L, (long) cost - global - portable);
            List<Fuel> fuels = new ArrayList<>();
            if (missing > 0) {
                if (fuel == null || (fuels = fuel.plan(hero, missing, items)) == null) return null;
            }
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
            return new Plan(entry, output, kit, cost, global, portable, creating, fuels);
        }

        void commit(Hero hero, Level level, Plan plan) throws ReflectiveOperationException {
            if (energy.getInt(null) != plan.energy) throw new IllegalStateException("Energy changed during recipe");
            if (plan.kit != null && (Integer) toolkit.available.invoke(plan.kit) != plan.portable)
                throw new IllegalStateException("Toolkit energy changed during recipe");
            if (!plan.input.present() || plan.input.item.quantity() != 1)
                throw new IllegalStateException("Recipe input disappeared");
            int budget = plan.energy;
            if (!plan.fuels.isEmpty()) {
                budget = Math.addExact(budget, fuel.consume(hero, plan.fuels));
                energy.setInt(null, budget);
            }
            plan.input.take(1);
            int globalCost = plan.cost;
            if (plan.kit != null) globalCost = (Integer) toolkit.consume.invoke(plan.kit, plan.cost);
            if (globalCost != Math.max(0, plan.cost - plan.portable) || globalCost > budget)
                throw new IllegalStateException("Native toolkit spent unexpected energy");
            energy.setInt(null, budget - globalCost);
            countUses.invoke(null, crystal, globalCost);
            if (plan.create) {
                countUse.invoke(null, plan.input.item.getClass());
                plan.output.identify();
            }
            if (!plan.output.collect()) {
                ModLootStorage storage = plan.input.origin != null ? plan.input.origin
                        : AutorunInventory.preferredStorage(hero);
                if (storage != null) storage.storeExtracted(plan.output);
                else level.drop(plan.output, hero.pos);
            }
            crafted.setInt(null, crafted.getInt(null) + 1);
            badges.invoke(null);
            Item.updateQuickslot();
            hero.spendAndNext(Actor.TICK);
        }
    }
}
