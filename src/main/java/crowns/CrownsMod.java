package crowns;

import com.mojang.brigadier.arguments.IntegerArgumentType;
import com.mojang.brigadier.arguments.StringArgumentType;
import net.fabricmc.api.ModInitializer;
import net.fabricmc.fabric.api.command.v2.CommandRegistrationCallback;
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerTickEvents;
import net.fabricmc.fabric.api.event.player.AttackEntityCallback;
import net.fabricmc.fabric.api.itemgroup.v1.ItemGroupEvents;
import net.minecraft.component.DataComponentTypes;
import net.minecraft.component.type.EquippableComponent;
import net.minecraft.entity.Entity;
import net.minecraft.entity.ItemEntity;
import net.minecraft.entity.EntityType;
import net.minecraft.entity.EquipmentSlot;
import net.minecraft.entity.SpawnReason;
import net.minecraft.entity.effect.StatusEffectInstance;
import net.minecraft.entity.effect.StatusEffects;
import net.minecraft.item.Item;
import net.minecraft.item.ItemGroups;
import net.minecraft.item.ItemStack;
import net.minecraft.item.Items;
import net.minecraft.particle.ParticleTypes;
import net.minecraft.registry.Registries;
import net.minecraft.registry.Registry;
import net.minecraft.registry.RegistryKey;
import net.minecraft.registry.RegistryKeys;
import net.minecraft.server.network.ServerPlayerEntity;
import net.minecraft.server.world.ServerWorld;
import net.minecraft.sound.SoundCategory;
import net.minecraft.sound.SoundEvents;
import net.minecraft.text.Text;
import net.minecraft.util.ActionResult;
import net.minecraft.util.Formatting;
import net.minecraft.util.Identifier;
import net.minecraft.util.math.Box;
import net.minecraft.util.math.BlockPos;
import net.minecraft.util.math.Vec3d;

import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static net.minecraft.server.command.CommandManager.argument;
import static net.minecraft.server.command.CommandManager.literal;

public class CrownsMod implements ModInitializer {

    public static final String MOD_ID = "crowns";

    public static final Item GOOD_CROWN = registerCrown("crown_good");
    public static final Item EVIL_CROWN = registerCrown("crown_evil");
    public static final Item MERGED_CROWN = registerCrown("crown_merged");

    private static final long ONE_SECOND = 1000L;
    private static final double RANGE_GOOD_DETECT = 1000.0;

    private static final Map<UUID, Item> wornLastTick = new HashMap<>();
    private static final Map<String, Long> cooldownUntil = new HashMap<>();
    // Hit buff: after a skill, every Nth hit calls lightning on the target
    private static final Map<UUID, Long> buffUntil = new HashMap<>();
    private static final Map<UUID, Integer> buffEvery = new HashMap<>();
    private static final Map<UUID, Integer> buffHits = new HashMap<>();
    private static int tickCounter = 0;
    private static ServerWorld portalWorld = null;
    private static Vec3d portalPos = null;
    private static long portalEnd = 0;

    private static Item registerCrown(String path) {
        Identifier id = Identifier.of(MOD_ID, path);
        RegistryKey<Item> key = RegistryKey.of(RegistryKeys.ITEM, id);

        Item.Settings settings = new Item.Settings()
                .registryKey(key)
                .maxCount(1)
                .component(DataComponentTypes.EQUIPPABLE, EquippableComponent.builder(EquipmentSlot.HEAD).build())
                .component(DataComponentTypes.ITEM_MODEL, id);

        return Registry.register(Registries.ITEM, id, new Item(settings));
    }

    @Override
    public void onInitialize() {
        ItemGroupEvents.modifyEntriesEvent(ItemGroups.COMBAT).register(entries -> {
            entries.add(GOOD_CROWN);
            entries.add(EVIL_CROWN);
        });

        CommandRegistrationCallback.EVENT.register((dispatcher, registryAccess, environment) ->
                dispatcher.register(literal("crowns")
                        .then(literal("give")
                                .then(argument("type", StringArgumentType.word())
                                        .executes(ctx -> {
                                            String type = StringArgumentType.getString(ctx, "type");
                                            Item crown;
                                            if (type.equals("good")) {
                                                crown = GOOD_CROWN;
                                            } else if (type.equals("evil")) {
                                                crown = EVIL_CROWN;
                                            } else {
                                                ctx.getSource().sendError(Text.literal("Use good or evil"));
                                                return 0;
                                            }
                                            ServerPlayerEntity player = ctx.getSource().getPlayerOrThrow();
                                            player.getInventory().insertStack(new ItemStack(crown));
                                            return 1;
                                        })))
                        // /crowns skill 1|2|3  (bind this in your keybind mod)
                        .then(literal("skill")
                                .then(argument("n", IntegerArgumentType.integer(1, 3))
                                        .executes(ctx -> {
                                            ServerPlayerEntity player = ctx.getSource().getPlayerOrThrow();
                                            useSkill(player, IntegerArgumentType.getInteger(ctx, "n"));
                                            return 1;
                                        })))));

        // Hits: while a buff is active, every Nth hit calls lightning on the target
        AttackEntityCallback.EVENT.register((player, world, hand, entity, hitResult) -> {
            if (world.isClient()) {
                return ActionResult.PASS;
            }
            UUID id = player.getUuid();
            Long until = buffUntil.get(id);
            if (until == null) {
                return ActionResult.PASS;
            }
            if (System.currentTimeMillis() > until) {
                buffUntil.remove(id);
                buffEvery.remove(id);
                buffHits.remove(id);
                return ActionResult.PASS;
            }
            int hits = buffHits.getOrDefault(id, 0) + 1;
            if (hits >= buffEvery.getOrDefault(id, 3)) {
                hits = 0;
                EntityType.LIGHTNING_BOLT.spawn((ServerWorld) world, entity.getBlockPos(), SpawnReason.TRIGGERED);
            }
            buffHits.put(id, hits);
            return ActionResult.PASS;
        });

        ServerTickEvents.END_SERVER_TICK.register(server -> {
            tickCounter++;
            checkMerge(server);
            tickPortal();
            for (ServerPlayerEntity player : server.getPlayerManager().getPlayerList()) {
                Item head = player.getEquippedStack(EquipmentSlot.HEAD).getItem();
                boolean isCrown = head == GOOD_CROWN || head == EVIL_CROWN;
                Item previous = wornLastTick.get(player.getUuid());

                if (isCrown && head != previous) {
                    if (head == EVIL_CROWN) {
                        playEvilAnimation(player);
                        sendSkillList(player, true);
                    } else {
                        playGoodAnimation(player);
                        sendSkillList(player, false);
                    }
                }

                if (isCrown) {
                    wornLastTick.put(player.getUuid(), head);
                    if (tickCounter % 10 == 0) {
                        crownParticles(player, head == EVIL_CROWN);
                    }
                    if (tickCounter % 20 == 0) {
                        sendHud(player, head == EVIL_CROWN);
                    }
                } else {
                    wornLastTick.remove(player.getUuid());
                }
            }
        });
    }

    private static void useSkill(ServerPlayerEntity player, int n) {
        Item head = player.getEquippedStack(EquipmentSlot.HEAD).getItem();
        if (head != GOOD_CROWN && head != EVIL_CROWN) {
            player.sendMessage(Text.literal("Wear the crown first"), true);
            return;
        }
        boolean evil = head == EVIL_CROWN;
        long now = System.currentTimeMillis();
        String key = player.getUuid() + ":" + (evil ? "evil" : "good") + ":" + n;
        long ready = cooldownUntil.getOrDefault(key, 0L);
        if (now < ready) {
            player.sendMessage(Text.literal("Cooldown: " + (ready - now) / ONE_SECOND + "s"), true);
            return;
        }

        ServerWorld world = (ServerWorld) player.getEntityWorld();
        BlockPos pos = player.getBlockPos();
        UUID id = player.getUuid();
        long cooldown;

        if (evil) {
            if (n == 1) {
                // Every 3rd hit calls lightning, lasts 5 seconds
                buffUntil.put(id, now + 5 * ONE_SECOND);
                buffEvery.put(id, 3);
                buffHits.put(id, 0);
                cooldown = 20 * ONE_SECOND;
            } else if (n == 2) {
                // Big fireball in front of the player
                var fireball = EntityType.FIREBALL.create(world, SpawnReason.TRIGGERED);
                if (fireball != null) {
                    Vec3d look = player.getRotationVec(1.0F);
                    fireball.setPosition(player.getX() + look.x * 2, player.getEyeY() + look.y * 2, player.getZ() + look.z * 2);
                    fireball.setVelocity(look.multiply(1.5));
                    world.spawnEntity(fireball);
                }
                cooldown = 10 * ONE_SECOND;
            } else {
                // 5 wither skeletons around the player
                for (int i = -2; i <= 2; i++) {
                    EntityType.WITHER_SKELETON.spawn(world, pos.add(i, 0, 2), SpawnReason.TRIGGERED);
                }
                cooldown = 20 * ONE_SECOND;
            }
        } else {
            if (n == 1) {
                // Glowing for players within 1000 blocks, with white particles on them
                for (ServerPlayerEntity other : world.getPlayers()) {
                    if (other.squaredDistanceTo(player) <= RANGE_GOOD_DETECT * RANGE_GOOD_DETECT) {
                        other.addStatusEffect(new StatusEffectInstance(StatusEffects.GLOWING, 200, 0));
                        Vec3d p = other.getEntityPos().add(0, 1, 0);
                        world.spawnParticles(ParticleTypes.END_ROD, p.x, p.y, p.z, 20, 0.3, 0.6, 0.3, 0.01);
                    }
                }
                cooldown = 30 * ONE_SECOND;
            } else if (n == 2) {
                // Every 2nd hit calls lightning, lasts 10 seconds
                buffUntil.put(id, now + 10 * ONE_SECOND);
                buffEvery.put(id, 2);
                buffHits.put(id, 0);
                cooldown = 10 * ONE_SECOND;
            } else {
                // 2 iron golems
                EntityType.IRON_GOLEM.spawn(world, pos.add(-2, 0, 2), SpawnReason.TRIGGERED);
                EntityType.IRON_GOLEM.spawn(world, pos.add(2, 0, 2), SpawnReason.TRIGGERED);
                cooldown = 40 * ONE_SECOND;
            }
        }

        cooldownUntil.put(key, now + cooldown);
        player.sendMessage(Text.literal("Skill " + n + " activated"), true);
    }

    private static String skillName(boolean evil, int n) {
        if (evil) {
            if (n == 1) return "Lightning every 3 hits (CD 20s)";
            if (n == 2) return "Fireball (CD 10s)";
            return "5 Wither Skeletons (CD 20s)";
        }
        if (n == 1) return "Glow all players in 1000 blocks (CD 30s)";
        if (n == 2) return "Lightning every 2 hits (CD 10s)";
        return "2 Iron Golems (CD 40s)";
    }

    private static void sendSkillList(ServerPlayerEntity player, boolean evil) {
        Formatting color = evil ? Formatting.RED : Formatting.YELLOW;
        player.sendMessage(Text.literal(evil ? "Evil Crown Skills:" : "Good Crown Skills:")
                .formatted(color, Formatting.BOLD), false);
        for (int n = 1; n <= 3; n++) {
            player.sendMessage(Text.literal("  [" + n + "] " + skillName(evil, n)).formatted(color), false);
        }
    }

    private static void sendHud(ServerPlayerEntity player, boolean evil) {
        long now = System.currentTimeMillis();
        StringBuilder sb = new StringBuilder();
        for (int n = 1; n <= 3; n++) {
            String key = player.getUuid() + ":" + (evil ? "evil" : "good") + ":" + n;
            long left = (cooldownUntil.getOrDefault(key, 0L) - now) / ONE_SECOND;
            sb.append("[").append(n).append("] ").append(left > 0 ? left + "s" : "READY");
            if (n < 3) sb.append("   ");
        }
        player.sendMessage(Text.literal(sb.toString()).formatted(evil ? Formatting.RED : Formatting.YELLOW), true);
    }

    // When a good crown, an evil crown and a Nether Star lie close together, they merge into one crown
    private static void checkMerge(net.minecraft.server.MinecraftServer server) {
        if (tickCounter % 10 != 0) return;
        for (ServerWorld world : server.getWorlds()) {
            Box all = new Box(-3.0e7, -64, -3.0e7, 3.0e7, 400, 3.0e7);
            List<ItemEntity> items = world.getEntitiesByClass(ItemEntity.class, all, e -> true);
            ItemEntity good = null, evil = null, star = null;
            for (ItemEntity ie : items) {
                Item it = ie.getStack().getItem();
                if (it == GOOD_CROWN && good == null) good = ie;
                else if (it == EVIL_CROWN && evil == null) evil = ie;
                else if (it == Items.NETHER_STAR && star == null) star = ie;
            }
            if (good == null || evil == null || star == null) continue;
            if (good.squaredDistanceTo(evil) > 9.0 || good.squaredDistanceTo(star) > 9.0) continue;

            Vec3d c = good.getEntityPos().add(evil.getEntityPos()).add(star.getEntityPos()).multiply(1.0 / 3.0);
            good.discard();
            evil.discard();
            star.discard();
            world.spawnEntity(new ItemEntity(world, c.x, c.y + 0.5, c.z, new ItemStack(MERGED_CROWN)));

            portalWorld = world;
            portalPos = c;
            portalEnd = System.currentTimeMillis() + 15 * ONE_SECOND;
            world.setWeather(0, 6000, true, true);
            world.playSound(null, c.x, c.y, c.z, SoundEvents.ENTITY_WITHER_SPAWN, SoundCategory.WEATHER, 2f, 0.5f);
            return;
        }
    }

    // Black portal with moving tentacle-like particles
    private static void tickPortal() {
        if (portalWorld == null) return;
        if (System.currentTimeMillis() > portalEnd) {
            portalWorld = null;
            portalPos = null;
            return;
        }
        double t = tickCounter * 0.2;
        for (int k = 0; k < 6; k++) {
            double a = t + k * Math.PI / 3.0;
            double x = portalPos.x + Math.cos(a) * 2.5;
            double z = portalPos.z + Math.sin(a) * 2.5;
            double y = portalPos.y + 1.0 + Math.sin(t + k) * 1.5;
            portalWorld.spawnParticles(ParticleTypes.SMOKE, x, y, z, 2, 0.1, 0.1, 0.1, 0.01);
        }
        portalWorld.spawnParticles(ParticleTypes.PORTAL, portalPos.x, portalPos.y + 1.0, portalPos.z, 60, 1.0, 1.5, 1.0, 0.5);
    }

    private static void crownParticles(ServerPlayerEntity player, boolean evil) {
        ServerWorld world = (ServerWorld) player.getEntityWorld();
        Vec3d head = player.getEntityPos().add(0, 2.4, 0);
        if (evil) {
            world.spawnParticles(ParticleTypes.SOUL_FIRE_FLAME, head.x, head.y, head.z, 4, 0.4, 0.2, 0.4, 0.01);
        } else {
            world.spawnParticles(ParticleTypes.END_ROD, head.x, head.y, head.z, 4, 0.4, 0.2, 0.4, 0.01);
        }
    }

    private static void playEvilAnimation(ServerPlayerEntity player) {
        ServerWorld world = (ServerWorld) player.getEntityWorld();
        Vec3d head = player.getEntityPos().add(0, 2, 0);
        player.sendMessage(Text.literal("Evil Crown").formatted(Formatting.DARK_RED, Formatting.BOLD), true);
        world.playSound(null, head.x, head.y, head.z, SoundEvents.ENTITY_WITHER_SPAWN, SoundCategory.PLAYERS, 1f, 1f);
        world.spawnParticles(ParticleTypes.EXPLOSION_EMITTER, head.x, head.y, head.z, 3, 0.5, 0.5, 0.5, 0);
        world.spawnParticles(ParticleTypes.SOUL_FIRE_FLAME, head.x, head.y, head.z, 80, 0.6, 0.8, 0.6, 0.05);
    }

    private static void playGoodAnimation(ServerPlayerEntity player) {
        ServerWorld world = (ServerWorld) player.getEntityWorld();
        Vec3d head = player.getEntityPos().add(0, 2, 0);
        player.sendMessage(Text.literal("Good Crown").formatted(Formatting.GOLD, Formatting.BOLD), true);
        world.playSound(null, head.x, head.y, head.z, SoundEvents.BLOCK_BEACON_ACTIVATE, SoundCategory.PLAYERS, 1f, 1f);
        world.spawnParticles(ParticleTypes.END_ROD, head.x, head.y, head.z, 80, 0.5, 0.5, 0.5, 0.1);
        world.spawnParticles(ParticleTypes.TOTEM_OF_UNDYING, head.x, head.y, head.z, 60, 0.6, 0.8, 0.6, 0.1);
    }
}
