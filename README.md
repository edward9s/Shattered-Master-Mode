# Shattered-Master-Mode

**In-game Editor** for [Shattered Pixel Dungeon](https://github.com/00-Evan/shattered-pixel-dungeon).

SMM is mainly for sandbox testing, debugging, quick experiments, and creating unusual game situations without manually editing saves.

## Core Features

- **In-game editing:** Spawn enemies and items, change terrain, apply buffs, inspect objects, and modify game state.
- **Debug Console:** Run commands for testing, inspection, spawning, teleporting, save transfer, and other developer tasks.
- **Optional combat buffs:** Parry/Riposte, Instant Kill, Force Hit, Assassinate, Enemy Surge, and Last Stand.
- **Preserves vanilla behavior:** SMM only changes gameplay when an SMM feature is actively used.
- **Save transfer:** Export and import full save snapshots under `Documents/spd_saves/<app name>/` on Android and Desktop.

## Known Limitations & Warnings

- **Boss Floor Binding (High Crash Risk):** Bosses with multi-stage transformations, such as Tengu and DM-300, are closely tied to their own floors. Spawning them elsewhere may crash the game.
- **Event NPC Spawning:** Spawning event characters such as the Troll Blacksmith outside their normal quest flow will not automatically advance the related quest.
- **Special Rooms:** Some rooms and terrain depend on hidden generation state. Creating only the visible terrain may not reproduce the original room behavior.

> [!CAUTION]
> **Mod Items and Buffs Save Upgrade Warning**
>
> Mod items and Mod buffs are development aids, not normal game content. If a future SMM update changes their internal structure, old saves containing them may fail to load.
>
> - **Mod Items:** When a release specifically requires it, use **Tools -> Alchemize** to remove all Mod Items before upgrading.
> - **Mod Buffs:** When a release specifically requires it, use **Tools -> Journal -> Buff** and toggle the affected Mod Buff off before upgrading.

## Build from source

SMM is an overlay for Shattered Pixel Dungeon rather than a standalone game. You need Git, Python 3, JDK 17, and the Android SDK.

```bash
git clone https://github.com/edward9s/Shattered-Master-Mode.git mod
git clone https://github.com/00-Evan/shattered-pixel-dungeon.git spd_src

python mod/scripts/rebase_source.py spd_src mod
python mod/scripts/patch_android.py spd_src
python mod/scripts/inject_mod.py spd_src
cp -a mod/core spd_src/

cd spd_src
./gradlew android:assembleDebug :desktop:release
```

The build scripts adapt SMM to the target SPD-family source tree and stop when the target is not compatible enough to patch safely.

The Android APK is produced under `android/build/outputs/apk/`, and the Desktop JAR under `desktop/build/libs/`.

## Binary injection

Use the `SMM-m<version>-InjectKit.zip` release artifact to add SMM to an already-built SPD-derived APK or JAR.

### Full SMM

```bash
python inject_apk.py TARGET.apk
python inject_jar.py TARGET.jar
```

Default outputs:

```text
TARGET-SMM.apk
TARGET-SMM.jar
```

### Minimal injection

For older or heavily modified forks:

```bash
python inject_apk.py TARGET.apk --ankh-only
python inject_jar.py TARGET.jar --ankh-only
```

`--ankh-only` always includes the **ModAnkh + ModLastStand** core, including Store, Loot, Debug Console, and the Last Stand Tag.

When the target is compatible, it also adds these optional buffs:

- Parry/Riposte
- Instant Kill
- Force Hit
- Assassinate
- Autorun
- Enemy Surge

If one of those optional features is incompatible with the target fork, the injector skips that feature instead of failing the entire minimal injection.

Configurable SMM buff icons can be tapped to open their settings. Long-press keeps the game's normal buff information behavior.

Default outputs:

```text
TARGET-SMM-Ankh.apk
TARGET-SMM-Ankh.jar
```

Use `--out` to choose another output path.

### Autorun

Apply `ModAutorun` to the hero from the buff menu or use `affect ModAutorun` in the Debug Console. Tap the running icon to configure it. Run, Clear and Combo default to off and are saved with the hero. The buff icon and side tag are yellow for Run, red when Clear is selected, and neutral otherwise.

- **Run** and the play/pause tag control the same switch. Run fights awake enemies, picks up items, opens doors and containers, tramples grass and explores. It uses matching keys through native actions first. Uncollected keys on this floor defer the corresponding locks. Only confirmed exhaustion permits a free locked chest or ordinary iron door. Unknown key rules get a native attempt. Tombs and remains can still trigger native effects. Shops are left alone.
- **Clear** lets Run descend after exploration. Carrying the Amulet prioritizes the way back up. Without Run, Clear has no effect.
- **Combo** enables the turn-free automatic attack only if Assassinate is also enabled. With Combo off, normal combat remains available.
- When walking fails, enabled Assassinate can still flash to safe, known loot (including chests) or grass and back, even with Combo off. Clear also checks unexplored cells and stairs. Each buff works independently.
- Run avoids invulnerable and infinitely evasive enemies, actively attacks visible disguised Mimics, approaches adjacent search positions for hidden doors (even unrevealed door tiles), uses native search, and equips better usable weapons and armor while idle. Explored doors and unseen walls do not generate redundant frontier goals. Clear prefers the actual exit over a previous flash origin.
- Failed move cells are deferred until terrain/occupancy/root state changes or eight successful position changes. Unreachable visible enemies are approached using safe Assassinate flash where possible, otherwise deferred until they move or become attackable. Ordinary Fire joins the native BlobImmunity fallback, without relaxing special sentry floors or pit/plant landing checks. A native stair request must be a LvlTransition; a refused transition stops with a diagnostic. Stair heap restrictions remain unchanged.
- On hosts providing TargetActTriggerBuff.onTargetAct, an optional AutorunMotion buff continues an owned adjacent Move directly in Hero.act, without spending time or calling next. Only previously visited, hazard-free cached paths without pending loot/nearby threats are eligible; manual actions, changed routes, fresh enemies, stairs and special terrain return control to the normal RunTag. Unsupported hosts retain ordinary per-step movement.
- With Clear disabled, Run patrols the current floor after exhausting exploration and loot. A reachable patrol destination is retained; new goals prefer at least three safe steps away, then two, to avoid adjacent shuttling. If no meaningful safe route remains, Run advances a native waiting turn so enemies and hazards can progress. No real-time idle polling or automatic floor transition.
- After an automatic iron/crystal door unlock (including keyless iron-door opening), retain a one-shot entry intent and prioritize a native Move onto the opened doorway after combat, provided the hero is still at the unlock stand and the doorway is safe and unoccupied. Failed unlocks never force entry. No host unlock callback patch.
- Mobile invulnerable enemies trigger goal-directed evasion: seek a safe approach to an attackable enemy, otherwise explore or roam toward a safe destination. On a locked floor, continue patrolling while a previously observed mobile threat remains invulnerable even when Clear is enabled. A reachable stationary enemy can be fought despite adjacent mobile danger when no fixed hazard is present. No boss-specific class or host patch.
- Only when Clear has exhausted ordinary routes, safe flashes and protected crossings and a known floor key, stair heap, or loose item obstructing a missing shop bag remains, Run may invoke existing Last Stand/ModAnkh Loot (Last Stand first). This is the normal full-map Loot action, including its existing grass/projectile collection and overflow rules. Actual sale stock and locked containers remain protected. Each blocking item can trigger the fallback only once per controller; ordinary optional loot alone does not trigger it.
- After safe and protected blob routes are exhausted, Run prefers an enabled Assassinate flash over a contiguous trap section to the next safe tile on the selected route, independently of Combo. If no such landing or flash is available (including locked floors), it can cross active floor traps with temporary native Levitation and BlobImmunity. Electricity is treated as a protected blob; pits and unknown impassable terrain remain excluded. Protection is applied at the actual crossing, and Run retreats from hazardous tiles before idling.
- Run drinks strength potions (including unidentified ones) using the native drink action before evaluating equipment, when safe and not fighting. Strength potions, trinket catalysts, trinkets and alchemy fuel are found in the backpack, Last Stand storage and carried ModAnkh storage (including nested bags/Ankhs). Only needed quantities are extracted; stored strength potions are lent one bottle at a time. Recipe outputs prefer the backpack, falling back to Loot storage if full.
- On compatible trinket hosts, Run crafts the best of the catalyst's native persisted offers and upgrades it while safe, using a discovered alchemy pot or a ready equipped toolkit. Existing energy is used first; a fully funded recipe may consume seeds, then potions, preferring larger stacks and only the required quantity. Strength, healing, experience, levitation, purity, mastery, divine inspiration and cleansing potions, Rotberry/Starflower/Stormvine seeds, unique and quickslotted items are protected. Missing or incompatible trinket APIs disable only the optional operation.
- Offscreen enemies do not become ordinary combat targets. Existing Parry/Force Hit combat hooks, when injected, report actual ranged hit attempts against the hero; Autorun may flash near the observed attacker (or strike with Combo), use native ranged attacks, or pursue the last attack cell for at most six steps. It does not track hidden movement. Unreachable attackers do not block Clear. No extra native combat patches are required.
- When melee and Combo cannot attack a target, Run may use native Wand/ZAP and MissileWeapon/THROW actions in the backpack without an attack-type allowlist. Cursed wands and known utility-only Regrowth/Warding are skipped; cursed missiles are allowed. Charges and strength are checked. Native QuickSlotButton.autoAim selects the aiming cell for both categories, falling back to the enemy cell on -1 exactly as QuickSlot does (including cone attacks). A conservative two-cell impact clearance from hero and non-hostile creatures remains; direct fallback may miss or exceed a particular weapon's range. This does not guarantee safety for arbitrary fork-specific area effects. Normal ammunition, durability, animation and turn costs apply.
- Run fills native empty ring slots (including an available misc slot) with noncursed, nonnegative rings from backpack or Loot storage, preferring Ring of Wealth over all others, then actual level. When full, it reserves at least one useful Wealth ring by replacing the lowest-level removable ring, or upgrades an equipped Wealth ring to a stronger one. Artifacts and cursed equipped rings are preserved; other cross-type replacements are deferred. Unsupported native slot APIs disable only ring equip.
- Run buys reachable visible single-item shop offers: missing Bag types first, then affordable consumables (potions, scrolls, food, runestones, bombs, spells, torches and missiles) while reserving native prices for known missing bags. Uses native shop pricing and pickup without host patches; skips mixed heaps, unaffordable items and items without inventory space. A known missing shop bag blocks Clear descent. If it is unaffordable, Run approaches a live shopkeeper and sells strictly weaker spare melee weapons or armor (including Loot storage), using the native sale API until it can afford the bag. Equipped, unique, quickslotted, enhanced or potentially better gear is protected. If funds remain insufficient, Run stops without descending. No automatic stealing.
- Autorun-initiated descents attempt the native region story Continue action; unrelated windows and errors are never dismissed.
- After a failed pickup with a full pack, one spare stack goes into Last Stand storage, otherwise ModAnkh storage. With neither available, eligible stacks can go to the next regular floor. Potions and scrolls never go down the chasm. Equipped, quickslotted and unique items, keys, bags and ModAnkh stay with the hero.

Autorun does not heal the hero or solve custom boss mechanics. When no action is available, Run switches off. Toggle it again after resolving the obstruction. Rebuild the Injection Kit to include the new classes.

### APK signing

The APK injector creates `smm-inject.keystore` the first time it signs an injected APK.

Keep that file if you want future injected APKs with the same package name to update an already-installed injected version. A different signing key normally requires uninstalling the old APK first.

When moving to a newly extracted Injection Kit, copy your existing `smm-inject.keystore` into the new kit directory if signature continuity matters.

Do not commit the keystore to GitHub.

### Injection details

Implementation details, compatibility rules, hook selection, and target ABI behavior are documented separately:

[Binary injection rules](docs/smm_injection_rules.md) | [正體中文](docs/smm_injection_rules.zh-TW.md)

Debug Console documentation:

[English](docs/debug_console.md) | [正體中文](docs/debug_console.zh-TW.md)

## Acknowledgements

Shattered-Master-Mode is built on [Shattered Pixel Dungeon](https://github.com/00-Evan/shattered-pixel-dungeon). Thanks to Evan Debenham and all Shattered Pixel Dungeon contributors for the game and source code that make this project possible.

Thanks also to the authors and contributors of other Shattered Pixel Dungeon-derived projects. Their ideas, experiments, fixes, and shared work have helped the wider SPD modding ecosystem.


- Autorun targets visible red and blue sentries when both Instant Kill and Force Hit are enabled, using native melee attacks. Other neutral NPCs and invulnerable bosses retain their existing behavior; missing optional combat buffs preserve normal avoidance.
