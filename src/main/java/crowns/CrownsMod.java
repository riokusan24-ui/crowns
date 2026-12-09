package crowns;

import com.mojang.brigadier.arguments.IntegerArgumentType;
import com.mojang.brigadier.arguments.StringArgumentType;
import net.fabricmc.api.ModInitializer;
import net.fabricmc.fabric.api.command.v2.CommandRegistrationCallback;
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerTickEvents;
import net.fabricmc.fabric.api.event.player.AttackEntityCallback;
import net.fabricmc.fabric.api.event.player.UseEntityCallback;
import net.fabricmc.fabric.api.itemgroup.v1.FabricItemGroup;
import net.minecraft.block.Blocks;
import net.minecraft.block.BlockState;
import net.minecraft.component.DataComponentTypes;
import net.minecraft.component.type.AttributeModifierSlot;
import net.minecraft.component.type.AttributeModifiersComponent;
import net.minecraft.component.type.EquippableComponent;
import net.minecraft.entity.attribute.EntityAttributeInstance;
import net.minecraft.entity.attribute.EntityAttributeModifier;
import net.minecraft.entity.attribute.EntityAttributes;
import net.minecraft.entity.Entity;
import net.minecraft.entity.EntityType;
import net.minecraft.entity.EquipmentSlot;
import net.minecraft.entity.ItemEntity;
import net.minecraft.entity.LivingEntity;
import net.minecraft.entity.SpawnReason;
import net.minecraft.entity.decoration.ArmorStandEntity;
import net.minecraft.entity.effect.StatusEffectInstance;
import net.minecraft.entity.effect.StatusEffects;
import net.minecraft.entity.mob.MobEntity;
import net.minecraft.entity.mob.Monster;
import net.minecraft.entity.player.PlayerEntity;
import net.minecraft.item.Item;
import net.minecraft.item.ItemGroup;
import net.minecraft.item.ItemStack;
import net.minecraft.item.Items;
import net.minecraft.particle.DustParticleEffect;
import net.minecraft.particle.ParticleTypes;
import net.minecraft.registry.Registries;
import net.minecraft.registry.Registry;
import net.minecraft.registry.RegistryKey;
import net.minecraft.registry.RegistryKeys;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.network.ServerPlayerEntity;
import net.minecraft.server.world.ServerWorld;
import net.minecraft.sound.SoundCategory;
import net.minecraft.sound.SoundEvent;
import net.minecraft.sound.SoundEvents;
import net.minecraft.text.Text;
import net.minecraft.util.ActionResult;
import net.minecraft.util.Formatting;
import net.minecraft.util.Identifier;
import net.minecraft.util.math.Direction;
import net.minecraft.state.property.Properties;
import net.minecraft.util.math.Box;
import net.minecraft.util.math.BlockPos;
import net.minecraft.util.math.Vec3d;
import net.minecraft.world.World;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

import static net.minecraft.server.command.CommandManager.argument;
import static net.minecraft.server.command.CommandManager.literal;

public class CrownsMod implements ModInitializer {

    public static final String MOD_ID = "crowns";

    // Armor values like netherite helmet (3 armor, 3 toughness, 0.1 knockback resistance)
    public static final Item GOOD_CROWN = registerCrown("crown_good", 3, 3, 0.1);
    public static final Item EVIL_CROWN = registerCrown("crown_evil", 3, 3, 0.1);
    // Merged crown is stronger than the two single crowns
    public static final Item MERGED_CROWN = registerCrown("crown_merged", 5, 4, 0.15);
    public static final Item PORTAL_FRAME = registerCrown("portal_frame", 0, 0, 0);
    // Frame 0 is the full rift; frames 1..60 are the rift closing smoothly from both sides
    public static final Item[] PORTAL_FRAMES = registerPortalFrames();

    public static final RegistryKey<ItemGroup> CROWN_TAB_KEY =
            RegistryKey.of(RegistryKeys.ITEM_GROUP, Identifier.of(MOD_ID, "crowns"));
    public static final ItemGroup CROWN_TAB = Registry.register(Registries.ITEM_GROUP, CROWN_TAB_KEY,
            FabricItemGroup.builder()
                    .icon(() -> new ItemStack(GOOD_CROWN))
                    .displayName(Text.literal("Crowns"))
                    .entries((context, entries) -> {
                        entries.add(GOOD_CROWN);
                        entries.add(EVIL_CROWN);
                        entries.add(MERGED_CROWN);
                    })
                    .build());

    // The throne dimension (data/crowns/dimension/throne.json)
    public static final RegistryKey<World> THRONE_WORLD =
            RegistryKey.of(RegistryKeys.WORLD, Identifier.of(MOD_ID, "throne"));

    private static final long ONE_SECOND = 1000L;
    private static final SoundEvent WELCOME_SOUND = Registry.register(Registries.SOUND_EVENT,
            Identifier.of(MOD_ID, "welcome"), SoundEvent.of(Identifier.of(MOD_ID, "welcome")));
    private static final double RANGE_GOOD_DETECT = 1000.0;

    private static final Map<UUID, Item> wornLastTick = new HashMap<>();
    private static final Map<String, Long> cooldownUntil = new HashMap<>();
    // Hit buff: after a skill, every Nth hit calls lightning on the target
    private static final Map<UUID, Long> buffUntil = new HashMap<>();
    private static final Map<UUID, Integer> buffEvery = new HashMap<>();
    private static final Map<UUID, Integer> buffHits = new HashMap<>();
    private static final Map<UUID, Integer> lightningCharges = new HashMap<>();
    private static final Map<UUID, LivingEntity> lastHit = new HashMap<>();
    private static final Map<MobEntity, UUID> summonOwner = new HashMap<>();
    // Players who used the see-players skill: only they get the markers
    private static final Map<UUID, Long> seeUntil = new HashMap<>();
    private static int tickCounter = 0;

    // Merge orbit: the two crowns are armor stands (smooth movement), the star stays as an item
    private static ServerWorld orbitWorld = null;
    private static Vec3d orbitCenter = null;
    private static ArmorStandEntity orbitGoodStand = null, orbitEvilStand = null;
    private static ItemEntity orbitStar = null;
    private static long orbitStart = 0;
    private static double orbitGroundY = 0;

    // Portal in the overworld
    private static ServerWorld portalWorld = null;
    private static Vec3d portalPos = null;
    private static long closingStart = 0;
    private static long throneWearStart = 0;
    // When the rift closes by itself: 10 seconds after someone walks in
    private static long closeAt = 0;
    private static int closeFrame = 0;
    private static ArmorStandEntity portalEntity = null;
    private static long portalStandSpawn = 0;
    private static final double PORTAL_SCALE = 1.8;

    private static Item[] registerPortalFrames() {
        Item[] frames = new Item[61];
        frames[0] = PORTAL_FRAME;
        for (int k = 1; k <= 60; k++) {
            frames[k] = registerCrown("portal_frame_" + k, 0, 0, 0);
        }
        return frames;
    }

    private static Item registerCrown(String path, double armor, double toughness, double knockbackResistance) {
        Identifier id = Identifier.of(MOD_ID, path);
        RegistryKey<Item> key = RegistryKey.of(RegistryKeys.ITEM, id);

        // Armor bonus while worn in the helmet slot
        AttributeModifiersComponent modifiers = AttributeModifiersComponent.builder()
                .add(EntityAttributes.ARMOR,
                        new EntityAttributeModifier(Identifier.of(MOD_ID, path + "_armor"), armor,
                                EntityAttributeModifier.Operation.ADD_VALUE), AttributeModifierSlot.HEAD)
                .add(EntityAttributes.ARMOR_TOUGHNESS,
                        new EntityAttributeModifier(Identifier.of(MOD_ID, path + "_toughness"), toughness,
                                EntityAttributeModifier.Operation.ADD_VALUE), AttributeModifierSlot.HEAD)
                .add(EntityAttributes.KNOCKBACK_RESISTANCE,
                        new EntityAttributeModifier(Identifier.of(MOD_ID, path + "_knockback"), knockbackResistance,
                                EntityAttributeModifier.Operation.ADD_VALUE), AttributeModifierSlot.HEAD)
                .build();

        Item.Settings settings = new Item.Settings()
                .registryKey(key)
                .maxCount(1)
                .component(DataComponentTypes.EQUIPPABLE, EquippableComponent.builder(EquipmentSlot.HEAD).build())
                .component(DataComponentTypes.ATTRIBUTE_MODIFIERS, modifiers)
                .component(DataComponentTypes.ITEM_MODEL, id);

        return Registry.register(Registries.ITEM, id, new Item(settings));
    }

    @Override
    public void onInitialize() {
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
                        .then(literal("throne")
                                .executes(ctx -> {
                                    ServerPlayerEntity player = ctx.getSource().getPlayerOrThrow();
                                    ServerWorld dest = throneWorld(ctx.getSource().getServer());
                                    if (dest.getRegistryKey() != THRONE_WORLD) {
                                        player.sendMessage(Text.literal("Throne dimension is NOT loaded, using the far fallback throne"), false);
                                    }
                                    enterThrone(ctx.getSource().getServer(), player);
                                    player.sendMessage(Text.literal("Teleported to the throne"), false);
                                    return 1;
                                }))
                        // /crowns skill 1|2|3  (bind this in your keybind mod)
                        .then(literal("skill")
                                .then(argument("n", IntegerArgumentType.integer(1, 4))
                                        .executes(ctx -> {
                                            ServerPlayerEntity player = ctx.getSource().getPlayerOrThrow();
                                            useSkill(player, IntegerArgumentType.getInteger(ctx, "n"));
                                            return 1;
                                        })))));

        // The gate is fixed: nobody can take it, hit it or move it
        UseEntityCallback.EVENT.register((player, world, hand, entity, hitResult) ->
                entity == portalEntity ? ActionResult.FAIL : ActionResult.PASS);

        // Hits: while a buff is active, every Nth hit calls lightning on the target
        AttackEntityCallback.EVENT.register((player, world, hand, entity, hitResult) -> {
            if (world.isClient()) {
                return ActionResult.PASS;
            }
            if (entity == portalEntity) {
                return ActionResult.FAIL;
            }
            UUID id = player.getUuid();
            if (entity instanceof LivingEntity living) {
                lastHit.put(id, living);
            }
            Long until = buffUntil.get(id);
            if (until == null) {
                return ActionResult.PASS;
            }
            Integer charges = lightningCharges.get(id);
            if (charges != null) {
                // Good crown: each hit uses one of the 3 charges
                EntityType.LIGHTNING_BOLT.spawn((ServerWorld) world, entity.getBlockPos(), SpawnReason.TRIGGERED);
                if (charges <= 1) {
                    lightningCharges.remove(id);
                    buffUntil.remove(id);
                } else {
                    lightningCharges.put(id, charges - 1);
                }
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
            tickOrbit();
            tickSummons(server);
            tickPortal(server);
            tickSeePlayers(server);
            for (ServerPlayerEntity player : server.getPlayerManager().getPlayerList()) {
                Item head = player.getEquippedStack(EquipmentSlot.HEAD).getItem();
                boolean merged = head == MERGED_CROWN;
                boolean isCrown = head == GOOD_CROWN || head == EVIL_CROWN || merged;
                Item previous = wornLastTick.get(player.getUuid());

                if (isCrown && head != previous) {
                    if (merged) {
                        playRoyalAnimation(player);
                        sendMergedSkillList(player);
                    } else if (head == EVIL_CROWN) {
                        playEvilAnimation(player);
                        sendSkillList(player, true);
                    } else {
                        playGoodAnimation(player);
                        sendSkillList(player, false);
                    }
                }

                if (isCrown) {
                    wornLastTick.put(player.getUuid(), head);
                    if (merged) {
                        // no ambient particles for the merged crown, only the one-time equip effect
                    } else if (tickCounter % 10 == 0) {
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
        if (head != GOOD_CROWN && head != EVIL_CROWN && head != MERGED_CROWN) {
            player.sendMessage(Text.literal("Wear the crown first"), true);
            return;
        }
        if (head == MERGED_CROWN) {
            useMergedSkill(player, n, System.currentTimeMillis());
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
                buffUntil.put(id, now + 5 * ONE_SECOND);
                buffEvery.put(id, 3);
                buffHits.put(id, 0);
                cooldown = 20 * ONE_SECOND;
            } else if (n == 2) {
                var fireball = EntityType.FIREBALL.create(world, SpawnReason.TRIGGERED);
                if (fireball != null) {
                    Vec3d look = player.getRotationVec(1.0F);
                    fireball.setPosition(player.getX() + look.x * 2, player.getEyeY() + look.y * 2, player.getZ() + look.z * 2);
                    fireball.setVelocity(look.multiply(1.5));
                    world.spawnEntity(fireball);
                }
                cooldown = 8 * ONE_SECOND;
            } else if (n == 3) {
                for (int i = -2; i <= 2; i++) {
                    trackSummon(EntityType.WITHER_SKELETON.spawn(world, pos.add(i, 0, 2), SpawnReason.TRIGGERED), player);
                }
                cooldown = 20 * ONE_SECOND;
            } else {
                // Invisible for 30 seconds (body and armor), 5 minute cooldown
                player.addStatusEffect(new StatusEffectInstance(StatusEffects.INVISIBILITY, 30 * 20, 0));
                player.sendMessage(Text.literal("Invisible for 30s"), true);
                cooldown = 5 * 60 * ONE_SECOND;
            }
        } else {
            if (n == 1) {
                // Only the caster sees the other players (markers sent just to them, for 10 seconds)
                seeUntil.put(id, now + 10 * ONE_SECOND);
                cooldown = 30 * ONE_SECOND;
            } else if (n == 2) {
                // 3 lightning strikes in a row, on the next 3 hits
                buffUntil.put(id, now + 30 * ONE_SECOND);
                lightningCharges.put(id, 3);
                cooldown = 10 * ONE_SECOND;
            } else if (n == 4) {
                // Full heal and full hunger, once every 5 minutes
                player.setHealth(player.getMaxHealth());
                player.getHungerManager().setFoodLevel(20);
                player.getHungerManager().setSaturationLevel(20.0f);
                player.sendMessage(Text.literal("Fully healed and fed"), true);
                cooldown = 5 * 60 * ONE_SECOND;
            } else if (n == 3) {
                trackSummon(EntityType.IRON_GOLEM.spawn(world, pos.add(-2, 0, 2), SpawnReason.TRIGGERED), player);
                trackSummon(EntityType.IRON_GOLEM.spawn(world, pos.add(2, 0, 2), SpawnReason.TRIGGERED), player);
                cooldown = 40 * ONE_SECOND;
            } else {
                return;
            }
        }

        cooldownUntil.put(key, now + cooldown);
        player.sendMessage(Text.literal("Skill " + n + " activated"), true);
    }

    // Merged crown: four stronger skills with longer cooldowns
    private static void useMergedSkill(ServerPlayerEntity player, int n, long now) {
        String key = player.getUuid() + ":merged:" + n;
        long ready = cooldownUntil.getOrDefault(key, 0L);
        if (now < ready) {
            player.sendMessage(Text.literal("Cooldown: " + (ready - now) / ONE_SECOND + "s"), true);
            return;
        }
        ServerWorld world = (ServerWorld) player.getEntityWorld();
        Vec3d p = player.getEntityPos();
        BlockPos pos = player.getBlockPos();
        long cooldown;

        if (n == 1) {
            // Judgement Storm: 6 lightning bolts fall around the player
            for (int i = 0; i < 6; i++) {
                double a = Math.random() * Math.PI * 2;
                double r = 3 + Math.random() * 9;
                BlockPos bp = new BlockPos((int) Math.floor(p.x + Math.cos(a) * r), (int) Math.floor(p.y), (int) Math.floor(p.z + Math.sin(a) * r));
                EntityType.LIGHTNING_BOLT.spawn(world, bp, SpawnReason.TRIGGERED);
            }
            cooldown = 60 * ONE_SECOND;
        } else if (n == 2) {
            // Void Pull: hostile mobs within 20 blocks are dragged to you, slowed and withered
            for (LivingEntity e : world.getEntitiesByClass(LivingEntity.class, player.getBoundingBox().expand(20.0),
                    x -> x instanceof Monster && x.isAlive())) {
                Vec3d dir = p.subtract(e.getEntityPos()).normalize().multiply(1.2);
                e.setVelocity(dir.x, 0.35, dir.z);
                e.addStatusEffect(new StatusEffectInstance(StatusEffects.SLOWNESS, 100, 3));
                e.addStatusEffect(new StatusEffectInstance(StatusEffects.WITHER, 100, 1));
            }
            cooldown = 45 * ONE_SECOND;
        } else if (n == 3) {
            // Sovereign Aegis: full heal, resistance, big absorption and regeneration
            player.setHealth(player.getMaxHealth());
            player.addStatusEffect(new StatusEffectInstance(StatusEffects.RESISTANCE, 200, 3));
            player.addStatusEffect(new StatusEffectInstance(StatusEffects.ABSORPTION, 300, 4));
            player.addStatusEffect(new StatusEffectInstance(StatusEffects.REGENERATION, 200, 2));
            cooldown = 90 * ONE_SECOND;
        } else {
            // Royal Legion: 3 iron golems on one side, 3 wither skeletons on the other
            for (int i = 0; i < 3; i++) {
                trackSummon(EntityType.IRON_GOLEM.spawn(world, pos.add(i * 2 - 2, 0, 3), SpawnReason.TRIGGERED), player);
                trackSummon(EntityType.WITHER_SKELETON.spawn(world, pos.add(i * 2 - 2, 0, -3), SpawnReason.TRIGGERED), player);
            }
            cooldown = 120 * ONE_SECOND;
        }

        cooldownUntil.put(key, now + cooldown);
        player.sendMessage(Text.literal("Royal skill " + n + " activated"), true);
    }

    private static void sendMergedSkillList(ServerPlayerEntity player) {
        Formatting color = Formatting.GOLD;
        player.sendMessage(Text.literal("Royal Crown Skills:").formatted(color, Formatting.BOLD), false);
        player.sendMessage(Text.literal("  [1] Judgement Storm: 6 lightning bolts around you (CD 60s)").formatted(color), false);
        player.sendMessage(Text.literal("  [2] Void Pull: drags hostile mobs to you, slows and withers them (CD 45s)").formatted(color), false);
        player.sendMessage(Text.literal("  [3] Sovereign Aegis: full heal, resistance, absorption, regeneration (CD 90s)").formatted(color), false);
        player.sendMessage(Text.literal("  [4] Royal Legion: 3 iron golems and 3 wither skeletons (CD 120s)").formatted(color), false);
    }

    private static String skillName(boolean evil, int n) {
        if (evil) {
            if (n == 1) return "Lightning every 3 hits (CD 20s)";
            if (n == 2) return "Fireball (CD 8s)";
            if (n == 3) return "5 Wither Skeletons (CD 20s)";
            return "Invisible 30s (CD 5m)";
        }
        if (n == 1) return "See nearby players (CD 30s)";
        if (n == 2) return "3 Lightning strikes (CD 10s)";
        if (n == 3) return "2 Iron Golems (CD 40s)";
        return "Full heal and full food (CD 5m)";
    }

    private static void sendSkillList(ServerPlayerEntity player, boolean evil) {
        Formatting color = evil ? Formatting.RED : Formatting.YELLOW;
        player.sendMessage(Text.literal(evil ? "Evil Crown Skills:" : "Good Crown Skills:")
                .formatted(color, Formatting.BOLD), false);
        int count = 4;
        for (int n = 1; n <= count; n++) {
            player.sendMessage(Text.literal("  [" + n + "] " + skillName(evil, n)).formatted(color), false);
        }
    }

    private static void sendHud(ServerPlayerEntity player, boolean evil) {
        long now = System.currentTimeMillis();
        StringBuilder sb = new StringBuilder();
        int count = 4;
        for (int n = 1; n <= count; n++) {
            String key = player.getUuid() + ":" + (evil ? "evil" : "good") + ":" + n;
            long left = (cooldownUntil.getOrDefault(key, 0L) - now) / ONE_SECOND;
            sb.append("[").append(n).append("] ").append(left > 0 ? left + "s" : "READY");
            if (n < count) sb.append("   ");
        }
        player.sendMessage(Text.literal(sb.toString()).formatted(evil ? Formatting.RED : Formatting.YELLOW), true);
    }

    // Find a good crown item, an evil crown item and a Nether Star close together
    private static void checkMerge(MinecraftServer server) {
        if (orbitWorld != null || portalWorld != null) return;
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

            // Replace the two dropped crowns with armor stands that show the crown on their head
            Vec3d gp = good.getEntityPos();
            Vec3d ep = evil.getEntityPos();
            orbitGoodStand = makeCrownStand(world, gp, GOOD_CROWN);
            orbitEvilStand = makeCrownStand(world, ep, EVIL_CROWN);
            good.discard();
            evil.discard();
            orbitStar = star;
            orbitStar.setNoGravity(true);
            orbitStar.setVelocity(Vec3d.ZERO);
            orbitWorld = world;
            orbitCenter = star.getEntityPos().add(0, 1.0, 0);
            orbitGroundY = star.getEntityPos().y;
            orbitStart = System.currentTimeMillis();
            return;
        }
    }

    private static ArmorStandEntity makeCrownStand(ServerWorld world, Vec3d pos, Item crown) {
        ArmorStandEntity stand = new ArmorStandEntity(world, pos.x, pos.y, pos.z);
        stand.setInvisible(true);
        stand.setNoGravity(true);
        stand.setInvulnerable(true);
        stand.equipStack(EquipmentSlot.HEAD, new ItemStack(crown));
        world.spawnEntity(stand);
        return stand;
    }

    // The two crowns circle in the air, come together, then merge; the merged crown falls in front of the portal
    private static void tickOrbit() {
        if (orbitWorld == null) return;
        if (orbitGoodStand == null || orbitEvilStand == null || orbitStar == null || orbitStar.isRemoved()) {
            cleanupOrbit();
            return;
        }
        long elapsed = System.currentTimeMillis() - orbitStart;
        double t = tickCounter * 0.15;
        double radius;
        if (elapsed < 4000) {
            radius = 2.0;
        } else {
            radius = Math.max(0.0, 2.0 * (1.0 - (elapsed - 4000) / 1000.0));
        }
        Vec3d c = orbitCenter;
        ServerWorld world = orbitWorld;
        double gx = c.x + Math.cos(t) * radius;
        double gz = c.z + Math.sin(t) * radius;
        double ex = c.x + Math.cos(t + Math.PI) * radius;
        double ez = c.z + Math.sin(t + Math.PI) * radius;
        double hy = c.y + 0.8 + Math.sin(tickCounter * 0.1) * 0.15;
        orbitGoodStand.refreshPositionAndAngles(gx, hy, gz, (float) Math.toDegrees(-t), 0f);
        orbitEvilStand.refreshPositionAndAngles(ex, hy, ez, (float) Math.toDegrees(-t - Math.PI), 0f);

        // Lots of particles around both crowns
        world.spawnParticles(ParticleTypes.PORTAL, gx, hy + 0.3, gz, 8, 0.25, 0.25, 0.25, 0.3);
        world.spawnParticles(ParticleTypes.END_ROD, gx, hy + 0.3, gz, 3, 0.2, 0.2, 0.2, 0.05);
        world.spawnParticles(ParticleTypes.SOUL_FIRE_FLAME, ex, hy + 0.3, ez, 6, 0.25, 0.25, 0.25, 0.05);
        world.spawnParticles(ParticleTypes.PORTAL, ex, hy + 0.3, ez, 8, 0.25, 0.25, 0.25, 0.3);

        // Big ring on the ground under the players
        spawnCircleFloor(world, orbitGroundY, c.x, c.z, Math.min(12.0, 5.0 + elapsed / 400.0));

        if (elapsed >= 5000) {
            orbitGoodStand.discard();
            orbitEvilStand.discard();
            orbitStar.discard();

            world.spawnParticles(ParticleTypes.EXPLOSION_EMITTER, c.x, c.y + 1.0, c.z, 3, 0.5, 0.5, 0.5, 0);
            world.spawnParticles(ParticleTypes.PORTAL, c.x, c.y + 1.0, c.z, 200, 1.5, 1.5, 1.5, 0.8);
            world.playSound(null, c.x, c.y, c.z, SoundEvents.ENTITY_WITHER_SPAWN, SoundCategory.WEATHER, 3f, 0.5f);
            playWelcome(world, c);

            // Portal stands on the ground, a few blocks from the merge point
            portalWorld = world;
            ServerPlayerEntity near = null;
            double bestD = 30.0 * 30.0;
            for (ServerPlayerEntity pl : new ArrayList<>(world.getPlayers())) {
                double d = pl.squaredDistanceTo(c.x, c.y, c.z);
                if (d < bestD) {
                    bestD = d;
                    near = pl;
                }
            }
            if (near != null) {
                float yaw = near.getYaw();
                portalPos = new Vec3d(near.getX() - Math.sin(Math.toRadians(yaw)) * 5.0, near.getY(),
                        near.getZ() + Math.cos(Math.toRadians(yaw)) * 5.0);
            } else {
                portalPos = new Vec3d(c.x, orbitGroundY, c.z + 4.0);
            }
            if (portalEntity != null) portalEntity.discard();
            // The gate is a fixed armor stand (it does not spin or fall). Its head sits at ground level.
            portalEntity = makeCrownStand(world, new Vec3d(portalPos.x, portalPos.y - 1.975, portalPos.z), PORTAL_FRAMES[60]);
            portalStandSpawn = System.currentTimeMillis();
            closingStart = 0;
            throneWearStart = 0;
            closeAt = 0;
            closeFrame = 60;
            world.setWeather(0, 6000, true, true);

            // Merged crown drops right in front of the portal (not above it)
            double dropX = near != null ? near.getX() - Math.sin(Math.toRadians(near.getYaw())) * 2.0 : portalPos.x;
            double dropY = near != null ? near.getY() + 1.0 : orbitGroundY + 0.5;
            double dropZ = near != null ? near.getZ() + Math.cos(Math.toRadians(near.getYaw())) * 2.0 : portalPos.z - 2.0;
            ItemEntity merged = new ItemEntity(world, dropX, dropY, dropZ, new ItemStack(MERGED_CROWN));
            world.spawnEntity(merged);

            cleanupOrbit();
        }
    }

    // Big coloured magic circle on the floor under the players
    private static void spawnCircleFloor(ServerWorld w, double gy, double cx, double cz, double outer) {
        double y = gy + 0.05;
        double spin = tickCounter * 0.03;
        DustParticleEffect gold = new DustParticleEffect(0xFFC21A, 1.4f);
        DustParticleEffect purple = new DustParticleEffect(0xA020F0, 1.2f);
        DustParticleEffect darkPurple = new DustParticleEffect(0x4B0082, 1.0f);
        DustParticleEffect red = new DustParticleEffect(0xE00000, 1.2f);

        // Outer ring (gold)
        for (int i = 0; i < 96; i++) {
            double a = i * Math.PI * 2 / 96 + spin;
            w.spawnParticles(gold, cx + Math.cos(a) * outer, y, cz + Math.sin(a) * outer, 1, 0, 0, 0, 0);
        }
        // Inner ring (purple)
        double inner = outer * 0.72;
        for (int i = 0; i < 72; i++) {
            double a = i * Math.PI * 2 / 72 - spin;
            w.spawnParticles(purple, cx + Math.cos(a) * inner, y, cz + Math.sin(a) * inner, 1, 0, 0, 0, 0);
        }
        // Spokes from the centre to the outer ring (dark purple)
        for (int k = 0; k < 12; k++) {
            double a = k * Math.PI / 6 + spin * 0.5;
            for (double r = 2.5; r <= outer; r += 0.6) {
                w.spawnParticles(darkPurple, cx + Math.cos(a) * r, y, cz + Math.sin(a) * r, 1, 0, 0, 0, 0);
            }
        }
        // Rune marks between the rings (red crosses)
        for (int k = 0; k < 16; k++) {
            double a = k * Math.PI / 8 + spin * 0.5;
            double rm = inner + (outer - inner) / 2;
            double mx = cx + Math.cos(a) * rm;
            double mz = cz + Math.sin(a) * rm;
            for (int d = -2; d <= 2; d++) {
                w.spawnParticles(red, mx + d * 0.25, y + 0.05, mz, 1, 0, 0, 0, 0);
                w.spawnParticles(red, mx, y + 0.05, mz + d * 0.25, 1, 0, 0, 0, 0);
            }
        }
        // Six-point star in the middle (gold)
        for (int k = 0; k < 3; k++) {
            double a = k * Math.PI / 3 + spin;
            double a2 = a + Math.PI;
            for (int step = 0; step <= 16; step++) {
                double f = step / 16.0;
                double x = cx + (Math.cos(a) * (1 - f) + Math.cos(a2) * f) * inner * 0.6;
                double z = cz + (Math.sin(a) * (1 - f) + Math.sin(a2) * f) * inner * 0.6;
                w.spawnParticles(gold, x, y + 0.05, z, 1, 0, 0, 0, 0);
            }
        }
    }

    private static void spawnGroundRing(ServerWorld w, Vec3d c, double radius) {
        for (int i = 0; i < 48; i++) {
            double a = i * Math.PI * 2 / 48 + tickCounter * 0.05;
            double x = c.x + Math.cos(a) * radius;
            double z = c.z + Math.sin(a) * radius;
            w.spawnParticles(ParticleTypes.END_ROD, x, c.y + 0.1, z, 1, 0, 0, 0, 0);
            if (i % 3 == 0) {
                w.spawnParticles(ParticleTypes.PORTAL, x, c.y + 0.2, z, 2, 0.1, 0.05, 0.1, 0.2);
            }
        }
    }

    // Loud welcome for everyone close to the merge
    private static void playWelcome(ServerWorld w, Vec3d c) {
        // Volume 16 means it can be heard about 256 blocks away
        w.playSound(null, c.x, c.y, c.z, WELCOME_SOUND, SoundCategory.MASTER, 16f, 1f);
        for (ServerPlayerEntity p : new ArrayList<>(w.getServer().getPlayerManager().getPlayerList())) {
            p.sendMessage(Text.literal("Welcome, my king").formatted(Formatting.GOLD, Formatting.BOLD), false);
            p.sendMessage(Text.literal("Welcome, my king").formatted(Formatting.GOLD, Formatting.BOLD), true);
        }
    }

    private static void cleanupOrbit() {
        orbitWorld = null;
        orbitCenter = null;
        orbitGoodStand = null;
        orbitEvilStand = null;
        orbitStar = null;
    }

    // Oval portal in the overworld; walking through it sends you to the throne dimension
    private static void tickPortal(MinecraftServer server) {
        if (portalWorld == null) return;
        long now = System.currentTimeMillis();
        double k = 1.0;

        if (closingStart > 0) {
            double f = (now - closingStart) / 3000.0;
            if (f >= 1.0) {
                portalWorld.spawnParticles(ParticleTypes.EXPLOSION_EMITTER, portalPos.x, portalPos.y + 2.0, portalPos.z, 2, 0.3, 0.3, 0.3, 0);
                portalWorld.spawnParticles(ParticleTypes.END_ROD, portalPos.x, portalPos.y + 2.0, portalPos.z, 120, 0.8, 1.2, 0.3, 0.4);
                portalWorld.playSound(null, portalPos.x, portalPos.y + 2.0, portalPos.z, SoundEvents.ENTITY_GENERIC_EXPLODE, SoundCategory.WEATHER, 3f, 0.7f);
                portalWorld = null;
                portalPos = null;
                closingStart = 0;
                if (portalEntity != null) portalEntity.discard();
                portalEntity = null;
                return;
            }
            k = Math.max(0.0, 1.0 - f);
            // Busy closing: particles pour in towards the centre while the rift shuts
            for (int i = 0; i < 30; i++) {
                double a = Math.random() * Math.PI * 2;
                double r = 2.0 + Math.random() * 4.0 * (1.0 - f);
                portalWorld.spawnParticles(ParticleTypes.PORTAL,
                        portalPos.x + Math.cos(a) * r, portalPos.y + 3.0 + Math.sin(a) * r * 0.6, portalPos.z,
                        2, 0.05, 0.05, 0.05, 0.6);
            }
            portalWorld.spawnParticles(ParticleTypes.END_ROD, portalPos.x, portalPos.y + 3.0, portalPos.z,
                    20, 0.6, 1.2, 0.4, 0.15);
            int frame = Math.min(60, (int) (f * 60));
            if (portalEntity != null && frame != closeFrame) {
                closeFrame = frame;
                portalEntity.equipStack(EquipmentSlot.HEAD, new ItemStack(PORTAL_FRAMES[frame]));
            }
        }

        if (portalEntity != null && closingStart == 0) {
            double grow = Math.min(1.0, (now - portalStandSpawn) / 3000.0);
            int openFrame = 60 - (int) Math.round(grow * 60);
            if (openFrame != closeFrame) {
                closeFrame = openFrame;
                portalEntity.equipStack(EquipmentSlot.HEAD, new ItemStack(PORTAL_FRAMES[openFrame]));
            }
        }

        double sc = PORTAL_SCALE * k;
        double rx = 1.3 * sc;
        double ry = 2.0 * sc;
        double t = tickCounter * 0.1;
        double cx = portalPos.x;
        double cy = portalPos.y + ry;
        double cz = portalPos.z;

        // Clearly visible particles all around the gate
        for (int i = 0; i < 24; i++) {
            double a = i * Math.PI * 2 / 24 + t;
            portalWorld.spawnParticles(ParticleTypes.PORTAL, cx + Math.cos(a) * rx, cy + Math.sin(a) * ry, cz, 4, 0.1, 0.1, 0.1, 0.4);
            portalWorld.spawnParticles(ParticleTypes.END_ROD, cx + Math.cos(a) * rx, cy + Math.sin(a) * ry, cz, 1, 0.05, 0.05, 0.05, 0.02);
        }
        // Particles rising out of the gate and along the tentacles
        if (tickCounter % 2 == 0) {
            for (int i = 0; i < 10; i++) {
                double yy = portalPos.y + Math.random() * 10.0;
                double xx = portalPos.x + (Math.random() - 0.5) * 8.0;
                portalWorld.spawnParticles(ParticleTypes.PORTAL, xx, yy, portalPos.z, 3, 0.2, 0.3, 0.2, 0.5);
            }
            for (int kk = 0; kk < 8; kk++) {
                double ang = kk * Math.PI / 4 + t * 0.5;
                for (int seg = 1; seg <= 6; seg++) {
                    double f = seg / 6.0;
                    double rad = 20 * f + 2;
                    double tx = portalPos.x + Math.cos(ang) * rad * 0.2 * 4;
                    double ty = portalPos.y + 4 + 6 * f * 4 * 0.25 + Math.sin(t * 3 + kk + f * 6) * 0.6;
                    double tz = portalPos.z + Math.sin(ang) * rad * 0.1;
                    portalWorld.spawnParticles(ParticleTypes.SMOKE, tx, ty, tz, 1, 0.1, 0.1, 0.1, 0.01);
                    portalWorld.spawnParticles(ParticleTypes.PORTAL, tx, ty, tz, 2, 0.15, 0.15, 0.15, 0.2);
                }
            }
        }

        // Black void inside the ring
        if (tickCounter % 2 == 0) {
            DustParticleEffect black = new DustParticleEffect(0x050008, 1.3f);
            for (double ix = -rx * 0.9; ix <= rx * 0.9; ix += 0.5) {
                for (double iy = -ry * 0.9; iy <= ry * 0.9; iy += 0.5) {
                    double nx = ix / rx;
                    double ny = iy / ry;
                    if (nx * nx + ny * ny <= 0.8) {
                        portalWorld.spawnParticles(black, cx + ix, cy + iy, cz, 1, 0.05, 0.05, 0.05, 0);
                    }
                }
            }
        }
        for (int i = 0; i < 8; i++) {
            double a = t * 2 + i * Math.PI / 4;
            portalWorld.spawnParticles(ParticleTypes.SMOKE, cx + Math.cos(a) * 0.9 * sc, cy + Math.sin(a) * 1.6 * sc, cz, 2, 0.05, 0.05, 0.05, 0.0);
        }
        for (int leg = -1; leg <= 1; leg++) {
            for (int step = 0; step <= 12; step++) {
                double f = step / 12.0;
                double x = cx + leg * (rx * 0.9 + Math.sin(t * 3 + leg + f * 4) * 0.4 * f * sc);
                double y = portalPos.y - 0.5 + f * (cy - portalPos.y) * k;
                double z = cz + Math.sin(t + f * 6) * 0.4 * sc;
                portalWorld.spawnParticles(ParticleTypes.PORTAL, x, y, z, 1, 0.03, 0.03, 0.03, 0.1);
            }
        }
        for (ServerPlayerEntity p : new ArrayList<>(portalWorld.getPlayers())) {
            double d2 = p.squaredDistanceTo(cx, portalPos.y, cz);
            double dx = p.getX() - cx;
            double dz = p.getZ() - cz;
            boolean inside = Math.abs(dx) <= 3.0 && Math.abs(dz) <= 1.0
                    && p.getY() > portalPos.y - 1.0 && p.getY() < portalPos.y + 11.0;
            if (inside && closingStart == 0) {
                enterThrone(server, p);
                p.sendMessage(Text.literal("Welcome to the throne"), true);
                if (closingStart == 0) {
                    closingStart = now;
                    closeFrame = 0;
                }
            }
        }

        // 10 seconds after someone walked in, the rift closes on itself
        if (closeAt > 0 && closingStart == 0 && now >= closeAt) {
            closingStart = now;
            closeAt = 0;
        }
    }

    // Where the throne lives: the throne dimension if it loaded, otherwise a far away fallback in the overworld
    private static ServerWorld throneWorld(MinecraftServer server) {
        ServerWorld throne = server.getWorld(THRONE_WORLD);
        return throne != null ? throne : server.getOverworld();
    }

    private static BlockPos throneOrigin(ServerWorld w) {
        return w.getRegistryKey() == THRONE_WORLD ? new BlockPos(0, 1, 0) : new BlockPos(50000, 200, 50000);
    }

    private static BlockPos at(BlockPos o, int x, int y, int z) {
        return o.add(x, y, z);
    }

    // Enter the throne: builds it once, then moves the player to the throne's entrance
    private static void enterThrone(MinecraftServer server, ServerPlayerEntity p) {
        ServerWorld w = throneWorld(server);
        BlockPos o = throneOrigin(w);
        ensureThroneBuilt(w, o);
        p.teleport(w, o.getX() + 0.5, o.getY() + 1.0, o.getZ() + 4.5, Set.of(), 180f, 0f, true);
    }

    // Builds the sealed black room with a stone brick throne in the style of the reference image (once)
    private static void ensureThroneBuilt(ServerWorld w, BlockPos o) {
        if (!w.getBlockState(at(o, 0, 1, -5)).isAir()) return;
        // Sealed black room: walls, floor and ceiling all black concrete, no light gets in
        for (int x = -6; x <= 6; x++) {
            for (int z = -6; z <= 6; z++) {
                w.setBlockState(at(o, x, 0, z), Blocks.BLACK_CONCRETE.getDefaultState());
                w.setBlockState(at(o, x, 7, z), Blocks.BLACK_CONCRETE.getDefaultState());
            }
        }
        for (int x = -6; x <= 6; x++) {
            for (int y = 1; y <= 6; y++) {
                w.setBlockState(at(o, x, y, -6), Blocks.BLACK_CONCRETE.getDefaultState());
                w.setBlockState(at(o, x, y, 6), Blocks.BLACK_CONCRETE.getDefaultState());
            }
        }
        for (int z = -6; z <= 6; z++) {
            for (int y = 1; y <= 6; y++) {
                w.setBlockState(at(o, -6, y, z), Blocks.BLACK_CONCRETE.getDefaultState());
                w.setBlockState(at(o, 6, y, z), Blocks.BLACK_CONCRETE.getDefaultState());
            }
        }
        // Air inside the room
        for (int x = -5; x <= 5; x++) {
            for (int z = -5; z <= 5; z++) {
                for (int y = 1; y <= 6; y++) {
                    w.setBlockState(at(o, x, y, z), Blocks.AIR.getDefaultState());
                }
            }
        }

        // Throne like the reference: stepped stone brick stairs rising to the back, red carpet up the middle,
        // a backrest column with chiseled tops on both sides
        for (int x = -3; x <= 3; x++) for (int z = -4; z <= -2; z++) {
            w.setBlockState(at(o, x, 1, z), Blocks.STONE_BRICKS.getDefaultState());
        }
        for (int x = -3; x <= 3; x++) {
            w.setBlockState(at(o, x, 1, -2), Blocks.STONE_BRICK_STAIRS.getDefaultState()
                    .with(Properties.HORIZONTAL_FACING, Direction.NORTH));
        }
        for (int x = -2; x <= 2; x++) for (int z = -4; z <= -3; z++) {
            w.setBlockState(at(o, x, 2, z), Blocks.STONE_BRICKS.getDefaultState());
        }
        for (int x = -2; x <= 2; x++) {
            w.setBlockState(at(o, x, 2, -3), Blocks.STONE_BRICK_STAIRS.getDefaultState()
                    .with(Properties.HORIZONTAL_FACING, Direction.NORTH));
        }
        for (int x = -1; x <= 1; x++) for (int z = -5; z <= -4; z++) {
            w.setBlockState(at(o, x, 3, z), Blocks.STONE_BRICKS.getDefaultState());
        }
        for (int x = -1; x <= 1; x++) {
            w.setBlockState(at(o, x, 3, -4), Blocks.STONE_BRICK_STAIRS.getDefaultState()
                    .with(Properties.HORIZONTAL_FACING, Direction.NORTH));
        }
        // Red carpet up the middle of the steps
        w.setBlockState(at(o, 0, 2, -2), Blocks.RED_CARPET.getDefaultState());
        w.setBlockState(at(o, 0, 3, -3), Blocks.RED_CARPET.getDefaultState());
        w.setBlockState(at(o, 0, 4, -4), Blocks.RED_CARPET.getDefaultState());
        w.setBlockState(at(o, 0, 4, -5), Blocks.RED_CARPET.getDefaultState());
        // Backrest column with chiseled tops, and side pillars
        for (int y = 4; y <= 6; y++) {
            w.setBlockState(at(o, 0, y, -6), Blocks.STONE_BRICKS.getDefaultState());
            w.setBlockState(at(o, -2, y, -6), Blocks.STONE_BRICKS.getDefaultState());
            w.setBlockState(at(o, 2, y, -6), Blocks.STONE_BRICKS.getDefaultState());
        }
        w.setBlockState(at(o, 0, 7, -6), Blocks.CHISELED_STONE_BRICKS.getDefaultState());
        w.setBlockState(at(o, -2, 7, -6), Blocks.CHISELED_STONE_BRICKS.getDefaultState());
        w.setBlockState(at(o, 2, 7, -6), Blocks.CHISELED_STONE_BRICKS.getDefaultState());
    }

    private static void trackSummon(Entity e, ServerPlayerEntity owner) {
        if (e instanceof MobEntity mob) {
            summonOwner.put(mob, owner.getUuid());
        }
    }

    // Summoned mobs fight the owner's enemies, never the owner or the owner's friends
    private static void tickSummons(MinecraftServer server) {
        if (tickCounter % 10 != 0) return;
        summonOwner.keySet().removeIf(m -> !m.isAlive() || m.isRemoved());
        for (Map.Entry<MobEntity, UUID> entry : summonOwner.entrySet()) {
            MobEntity mob = entry.getKey();
            ServerPlayerEntity owner = server.getPlayerManager().getPlayer(entry.getValue());
            if (owner == null) continue;
            boolean wither = mob.getType() == EntityType.WITHER_SKELETON;
            LivingEntity target = null;

            if (wither) {
                LivingEntity hit = lastHit.get(entry.getValue());
                if (hit != null && hit.isAlive() && hit != owner && !summonOwner.containsKey(hit)) {
                    target = hit;
                }
            } else {
                double best = 24.0 * 24.0;
                for (ServerPlayerEntity other : ((ServerWorld) owner.getEntityWorld()).getPlayers()) {
                    if (other == owner) continue;
                    if (other.getEquippedStack(EquipmentSlot.HEAD).getItem() != EVIL_CROWN) continue;
                    double d = other.squaredDistanceTo(mob);
                    if (d < best) {
                        best = d;
                        target = other;
                    }
                }
            }

            if (target == null && wither) {
                // No target from the owner yet: go after nearby hostile mobs, but never our own summons or players
                double best = 16.0 * 16.0;
                for (LivingEntity e : owner.getEntityWorld().getEntitiesByClass(LivingEntity.class,
                        owner.getBoundingBox().expand(16.0),
                        x -> x instanceof Monster && x.isAlive() && !summonOwner.containsKey(x))) {
                    double d = e.squaredDistanceTo(owner);
                    if (d < best) {
                        best = d;
                        target = e;
                    }
                }
            }

            if (target != null && target != owner && target != mob.getTarget()) {
                mob.setTarget(target);
            }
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

    // Royal crown: a rotating helix of gold and plum sparks with enchant letters around the head
    private static void tickSeePlayers(MinecraftServer server) {
        if (tickCounter % 10 != 0) return;
        long now = System.currentTimeMillis();
        for (Map.Entry<UUID, Long> e : new ArrayList<>(seeUntil.entrySet())) {
            ServerPlayerEntity viewer = server.getPlayerManager().getPlayer(e.getKey());
            if (viewer == null || now > e.getValue()) {
                seeUntil.remove(e.getKey());
                continue;
            }
            ServerWorld w = (ServerWorld) viewer.getEntityWorld();
            for (ServerPlayerEntity other : server.getPlayerManager().getPlayerList()) {
                if (other == viewer) continue;
                if (other.squaredDistanceTo(viewer) > RANGE_GOOD_DETECT * RANGE_GOOD_DETECT) continue;
                Vec3d p = other.getEntityPos().add(0, 1.0, 0);
                // The viewer parameter sends these particles to this one player only
                w.spawnParticles(viewer, ParticleTypes.END_ROD, true, true, p.x, p.y, p.z, 6, 0.3, 0.6, 0.3, 0.01);
            }
        }
    }

    private static void royalParticles(ServerPlayerEntity player) {
        ServerWorld world = (ServerWorld) player.getEntityWorld();
        Vec3d base = player.getEntityPos();
        DustParticleEffect gold = new DustParticleEffect(0xFFD24A, 1.1f);
        DustParticleEffect plum = new DustParticleEffect(0xC850FF, 1.1f);
        for (int i = 0; i < 3; i++) {
            double a = tickCounter * 0.25 + i * 2 * Math.PI / 3;
            double x = base.x + Math.cos(a) * 0.7;
            double z = base.z + Math.sin(a) * 0.7;
            double y = base.y + 2.2 + Math.sin(tickCounter * 0.1 + i) * 0.2;
            world.spawnParticles(gold, x, y, z, 1, 0, 0, 0, 0);
            world.spawnParticles(plum, base.x - Math.cos(a) * 0.7, y, base.z - Math.sin(a) * 0.7, 1, 0, 0, 0, 0);
        }
        world.spawnParticles(ParticleTypes.ENCHANT, base.x, base.y + 2.6, base.z, 4, 0.5, 0.4, 0.5, 0.5);
    }

    private static void playRoyalAnimation(ServerPlayerEntity player) {
        ServerWorld world = (ServerWorld) player.getEntityWorld();
        Vec3d head = player.getEntityPos().add(0, 2, 0);
        player.sendMessage(Text.literal("Royal Crown").formatted(Formatting.GOLD, Formatting.BOLD), true);
        world.playSound(null, head.x, head.y, head.z, SoundEvents.BLOCK_ENCHANTMENT_TABLE_USE, SoundCategory.PLAYERS, 1f, 0.8f);
        world.spawnParticles(ParticleTypes.ENCHANT, head.x, head.y, head.z, 40, 0.5, 0.5, 0.5, 0.4);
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
}
