# Villager Trading Overhaul — Java 26.2

This datapack adds data-driven trades for all vanilla trading professions, including every
Java 26.2 enchantment book at its maximum level, enchanted diamond and netherite gear, all
18 armor-trim patterns, and the 11 trim materials. Employed villagers are promoted to Master
automatically. Each trade is included in every tier's trade set, so a villager gets the full
profession list even if it creates its offers before reaching Master. A scheduled function
raises each trade's stock limit and resets demand, reputation pricing and use count for loaded
villagers.

## Install

1. Make a backup of the world before installing.
2. Put `VillagerTradingOverhaul-26.2.zip` (or this folder) in the world's `datapacks` folder.
   For the bundled Paper server, that is `runtime/backend/world/datapacks/`.
3. Run `/reload` as an operator or restart the server.
4. Run `/datapack list` and confirm `villager_overhaul` is enabled.

## Use

- Each profession's full custom offer list is configured at levels 1 through 5, with the trade
  set amount matching the number of custom offers. The offer list is not vanilla's small random
  selection.
- `/function villager_overhaul:give_upgraded_egg` gives the marked Efficiency-V-glint spawn egg.
  The spawned villager retains the `villager_overhaul_upgraded` tag.
- To test, spawn an employed villager with `/summon minecraft:villager ~ ~ ~
  {VillagerData:{profession:"minecraft:librarian",level:1,type:"minecraft:plains"}}`, wait up
  to one second, then open its trades. Repeat with other professions, a villager spawn egg, and
  an unemployed villager after assigning it a workstation. Trade stock and prices are
  normalized on the scheduled tick; save and reload the world to check persistence.

## Vanilla limitations

Datapacks cannot register new item IDs, prevent all negative-gossip behavior in the trading
screen, or select a different profession trade registry based on a custom entity tag. Price
modifiers are set to zero in the data and corrected on the next scheduled tick, but vanilla
gossip can still affect an already-open trade screen briefly. A villager whose profession is
forcibly changed after its offers have already been generated may retain those saved offers;
vanilla datapacks have no reliable event to discard and regenerate them immediately.

The special egg is a marked vanilla Villager Spawn Egg whose entity data tags the spawned
villager; this does not rely on nearby-villager detection. Vanilla datapacks cannot use that
tag to select a separate profession trade registry, so the egg does not create an exclusive
netherite-only villager. Netherite equipment and rare offers are available through the
profession trade pools generally. For strict, immediate price invariance and tag-specific
exclusive trades or offer regeneration after a forced profession change, use a server plugin.

Unemployed and nitwit villagers have no profession trade pool and cannot trade until employed.
The datapack leaves their profession and normal villager behavior unchanged.

## Validation scope

The pack was loaded by a disposable Paper 26.2 server. All trade definitions and profession
trade-set tags parsed successfully; RCON checks verified Master promotion, profession-change
promotion, the trade stock limit, and the scheduled functions. The trade window itself was not
tested with a connected game client. Test the offered item stacks and spawn egg in a disposable
world before installing in a valuable world.
