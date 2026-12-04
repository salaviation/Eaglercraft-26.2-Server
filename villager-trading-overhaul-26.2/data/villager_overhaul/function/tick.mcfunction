execute as @e[type=minecraft:villager,nbt=!{VillagerData:{level:5}}] unless data entity @s VillagerData{profession:"minecraft:none"} unless data entity @s VillagerData{profession:"minecraft:nitwit"} run data modify entity @s VillagerData.level set value 5
execute as @e[type=minecraft:villager] if data entity @s Offers.Recipes[0] run function villager_overhaul:normalize_offers
schedule function villager_overhaul:tick 20t replace
