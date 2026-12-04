# Villager Trading Overhaul — Java 26.2

This datapack adds data-driven trades for all vanilla trading professions, including every
Java 26.2 enchantment book at its maximum level, enchanted diamond and netherite gear, all
18 armor-trim patterns, and the 11 trim materials. Employed villagers are promoted to Master
automatically. A scheduled function raises each trade's stock limit, clears demand/reputation
price modifiers, and resets its use count so offers do not run out.

## Install

1. Make a backup of the world before installing.
2. Put `VillagerTradingOverhaul-26.2.zip` (or this folder) in the world's `datapacks` folder.
   For the bundled Paper server, that is `runtime/backend/world/datapacks/`.
3. Run `/reload` as an operator or restart the server.
4. Run `/datapack list` and confirm `villager_overhaul` is enabled.

## Use

- Custom offers are in each profession's level-1 pool; the datapack promotes working villagers
  to Master so the profession's offers are available immediately.
- `/function villager_overhaul:give_upgraded_egg` gives the marked Efficiency-V-glint spawn egg.
  The spawned villager retains the `villager_overhaul_upgraded` tag.
- To test, spawn an employed villager with `/summon minecraft:villager ~ ~ ~
  {VillagerData:{profession:"minecraft:librarian",level:1,type:"minecraft:plains"}}`, wait up
  to one second, then open its trades. Repeat with other professions, a villager spawn egg, and
  an unemployed villager after assigning it a workstation. Trade stock and prices are
  normalized on the scheduled tick; save and reload the world to check persistence.

## Vanilla limitations

Datapacks cannot register new item IDs, prevent all negative-gossip behavior in the trading
screen, or select a different profession trade registry based on a custom entity tag. The
special egg is therefore a marked vanilla Villager Spawn Egg; it does not create an exclusive
netherite-only villager. Netherite equipment and rare offers are available through the
profession trade pools generally. Curing discounts may still affect client-side offer display
between normalization ticks. For strict, immediate price invariance and tag-specific exclusive
trades, use a server plugin; these guarantees are not available to a vanilla datapack.

Unemployed and nitwit villagers have no profession trade pool and cannot trade until employed.
The datapack leaves their profession and normal villager behavior unchanged.

## Validation scope

The archive is checked for its 26.2 pack format, JSON syntax, function references, trade
definitions, and ZIP contents. A full in-game test is still needed in a disposable 26.2 world
for every villager lifecycle, profession change, and reload scenario before use on a valuable
world.
