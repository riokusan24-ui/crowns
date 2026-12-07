package crowns;

import com.mojang.brigadier.arguments.IntegerArgumentType;
import com.mojang.brigadier.arguments.StringArgumentType;
import net.fabricmc.api.ModInitializer;
import net.fabricmc.fabric.api.command.v2.CommandRegistrationCallback;
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerTickEvents;
import net.fabricmc.fabric.api.event.player.AttackEntityCallback;
import net.fabricmc.fabric.api.itemgroup.v1.FabricItemGroup;
import net.minecraft.component.DataComponentTypes;
import net.minecraft.component.type.EquippableComponent;
import net.minecraft.block.Blocks;
import net.minecraft.entity.Entity;
import net.minecraft.entity.LivingEntity;
import net.minecraft.entity.mob.MobEntity;
import net.minecraft.entity.mob.Monster;
import net.minecraft.entity.player.PlayerEntity;
import net.minecraft.entity.ItemEntity;
import net.minecraft.entity.EntityType;
import net.minecraft.entity.EquipmentSlot;
import net.minecraft.entity.SpawnReason;
import net.minecraft.entity.effect.StatusEffectInstance;
import net.minecraft.entity.effect.StatusEffects;
import net.minecraft.item.Item;
import net.minecraft.item.ItemGroup;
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

import java.util.ArrayList;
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

    private static final long ONE_SECOND = 1000L;
    private static final double RANGE_GOOD_DETECT = 1000.0;

    private static final Map<UUID, Item> wornLastTick = new HashMap<>();
    private static final Map<String, Long> cooldownUntil = new HashMap<>();
    // Hit buff: after a skill, every Nth hit calls lightning on the target
    private static final Map<UUID, Long> buffUntil = new HashMap<>();
    private static final Map<UUID, Integer> buffEvery = new HashMap<>();
    private static final Map<UUID, Integer> buffHits = new HashMap<>();
    private static int tickCounter = 0;
    private static final Map<UUID, LivingEntity> lastHit = new HashMap<>();
    private static final Map<MobEntity, UUID> summonOwner = new HashMap<>();
    private static BlockPos roomBase = null;
    private static long throneSitStart = 0;
    private static long closingStart = 0;
    private static ServerWorld portalWorld = null;
    private static Vec3d portalPos = null;
    private static long portalEnd = 0;
    private static ServerWorld orbitWorld = null;
    private static Vec3d orbitCenter = null;
    private static ItemEntity orbitGood = null, orbitEvil = null, orbitStar = null;
    private static long orbitStart = 0;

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
            if (entity instanceof LivingEntity living) {
                lastHit.put(id, living);
            }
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
            tickSummons(server);
            tickOrbit();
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
                cooldown = 8 * ONE_SECOND;
            } else {
                // 5 wither skeletons around the player
                for (int i = -2; i <= 2; i++) {
                    trackSummon(EntityType.WITHER_SKELETON.spawn(world, pos.add(i, 0, 2), SpawnReason.TRIGGERED), player);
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
                trackSummon(EntityType.IRON_GOLEM.spawn(world, pos.add(-2, 0, 2), SpawnReason.TRIGGERED), player);
                trackSummon(EntityType.IRON_GOLEM.spawn(world, pos.add(2, 0, 2), SpawnReason.TRIGGERED), player);
                cooldown = 40 * ONE_SECOND;
            }
        }

        cooldownUntil.put(key, now + cooldown);
        player.sendMessage(Text.literal("Skill " + n + " activated"), true);
    }

    private static String skillName(boolean evil, int n) {
        if (evil) {
            if (n == 1) return "Lightning every 3 hits (CD 20s)";
            if (n == 2) return "Fireball (CD 8s)";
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

    // Detect good crown + evil crown + Nether Star close together, then start the orbit
    private static void checkMerge(net.minecraft.server.MinecraftServer server) {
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

            orbitWorld = world;
            orbitCenter = star.getEntityPos().add(0, 1.0, 0);
            orbitGood = good;
            orbitEvil = evil;
            orbitStar = star;
            orbitStart = System.currentTimeMillis();
            good.setNoGravity(true);
            evil.setNoGravity(true);
            star.setNoGravity(true);
            return;
        }
    }

    // The two crowns circle each other, then come together and merge into one crown
    private static void tickOrbit() {
        if (orbitWorld == null) return;
        if (orbitGood == null || orbitEvil == null || orbitStar == null
                || orbitGood.isRemoved() || orbitEvil.isRemoved() || orbitStar.isRemoved()) {
            orbitWorld = null;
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
        orbitGood.setPosition(c.x + Math.cos(t) * radius, c.y + Math.sin(t * 0.5) * 0.2, c.z + Math.sin(t) * radius);
        orbitEvil.setPosition(c.x + Math.cos(t + Math.PI) * radius, c.y + Math.sin(t * 0.5 + 1) * 0.2, c.z + Math.sin(t + Math.PI) * radius);
        orbitGood.setVelocity(Vec3d.ZERO);
        orbitEvil.setVelocity(Vec3d.ZERO);

        if (elapsed >= 5000) {
            ServerWorld world = orbitWorld;
            orbitGood.discard();
            orbitEvil.discard();
            orbitStar.discard();
            ItemEntity merged = new ItemEntity(world, c.x, c.y, c.z, new ItemStack(MERGED_CROWN));
            merged.setNoGravity(true);
            world.spawnEntity(merged);
            world.spawnParticles(ParticleTypes.EXPLOSION_EMITTER, c.x, c.y + 1.0, c.z, 3, 0.5, 0.5, 0.5, 0);
            world.spawnParticles(ParticleTypes.PORTAL, c.x, c.y + 1.0, c.z, 200, 1.5, 1.5, 1.5, 0.8);

            BlockPos base = new BlockPos((int) Math.floor(c.x), (int) Math.floor(c.y), (int) Math.floor(c.z));
            roomBase = base;
            buildThroneRoom(world, base);
            portalWorld = world;
            portalPos = new Vec3d(base.getX() + 0.5, base.getY() + 1.0, base.getZ() + 0.5 + 7.0);
            portalEnd = Long.MAX_VALUE;
            world.setWeather(0, 6000, true, true);
            world.playSound(null, c.x, c.y, c.z, SoundEvents.ENTITY_WITHER_SPAWN, SoundCategory.WEATHER, 2f, 0.5f);

            orbitWorld = null;
            orbitGood = null;
            orbitEvil = null;
            orbitStar = null;
        }
    }

    // Black portal: tentacles move around it, nearby players get darkness; closes after sitting on the throne
    private static void tickPortal() {
        if (portalWorld == null) return;
        long now = System.currentTimeMillis();
        double k = 1.0;
        if (closingStart > 0) {
            double f = (now - closingStart) / 3000.0;
            if (f >= 1.0) {
                // Final flash, then the portal is gone for good
                portalWorld.spawnParticles(ParticleTypes.EXPLOSION_EMITTER, portalPos.x, portalPos.y + 2.0, portalPos.z, 2, 0.3, 0.3, 0.3, 0);
                portalWorld.spawnParticles(ParticleTypes.END_ROD, portalPos.x, portalPos.y + 2.0, portalPos.z, 120, 0.8, 1.2, 0.3, 0.4);
                portalWorld.playSound(null, portalPos.x, portalPos.y + 2.0, portalPos.z, SoundEvents.ENTITY_GENERIC_EXPLODE, SoundCategory.WEATHER, 2f, 0.7f);
                sealRoom(portalWorld, roomBase);
                portalWorld = null;
                portalPos = null;
                closingStart = 0;
                return;
            }
            k = Math.max(0.0, 1.0 - f);
        }
        double t = tickCounter * 0.1;
        double cx = portalPos.x;
        double cy = portalPos.y + 2.2;
        double cz = portalPos.z;
        for (int i = 0; i < 40; i++) {
            double a = i * Math.PI * 2 / 40;
            double x = cx + Math.cos(a) * 1.3 * k;
            double y = cy + Math.sin(a) * 2.0 * k;
            portalWorld.spawnParticles(ParticleTypes.PORTAL, x, y, cz, 1, 0.05, 0.05, 0.05, 0.3);
            if (i % 4 == 0) {
                portalWorld.spawnParticles(ParticleTypes.END_ROD, x, y, cz, 1, 0.02, 0.02, 0.02, 0.01);
            }
        }
        // Dark swirling centre
        for (int i = 0; i < 6; i++) {
            double a = t * 2 + i * Math.PI / 3;
            portalWorld.spawnParticles(ParticleTypes.SMOKE, cx + Math.cos(a) * 0.8, cy + Math.sin(a) * 1.4, cz, 1, 0.05, 0.05, 0.05, 0.0);
        }
        // Tentacle legs from the ground up to the frame
        for (int leg = -1; leg <= 1; leg++) {
            for (int step = 0; step <= 10; step++) {
                double f = step / 10.0;
                double x = cx + leg * (1.0 + Math.sin(t * 3 + leg + f * 4) * 0.25 * f) * k;
                double y = portalPos.y - 0.5 + f * 2.5 * k;
                double z = cz + Math.sin(t + f * 6) * 0.3;
                portalWorld.spawnParticles(ParticleTypes.PORTAL, x, y, z, 1, 0.02, 0.02, 0.02, 0.1);
            }
        }

        // Diamond-shaped crystals around the base
        for (int c = 0; c < 6; c++) {
            double a = c * Math.PI / 3 + 0.3;
            double bx = portalPos.x + Math.cos(a) * 2.4;
            double bz = portalPos.z + Math.sin(a) * 2.4;
            double by = portalPos.y + 0.6 + Math.sin(t * 2 + c) * 0.15;
            portalWorld.spawnParticles(ParticleTypes.END_ROD, bx, by + 0.6, bz, 1, 0.0, 0.0, 0.0, 0.0);
            portalWorld.spawnParticles(ParticleTypes.END_ROD, bx, by - 0.4, bz, 1, 0.0, 0.0, 0.0, 0.0);
            portalWorld.spawnParticles(ParticleTypes.PORTAL, bx, by, bz, 2, 0.1, 0.2, 0.1, 0.05);
        }

        for (ServerPlayerEntity p : portalWorld.getPlayers()) {
            double d2 = p.squaredDistanceTo(portalPos.x, portalPos.y, portalPos.z);
            if (d2 <= 30 * 30) {
                p.addStatusEffect(new StatusEffectInstance(StatusEffects.DARKNESS, 60, 0));
            }
        }

        // Throne seat: stand on the throne for 10 seconds and the portal closes for good
        if (roomBase != null) {
            Vec3d throne = new Vec3d(roomBase.getX() + 0.5, roomBase.getY() + 1.0, roomBase.getZ() + 0.5 - 4);
            boolean sitting = false;
            for (ServerPlayerEntity p : portalWorld.getPlayers()) {
                if (p.squaredDistanceTo(throne.x, throne.y, throne.z) <= 1.5 * 1.5) {
                    sitting = true;
                    break;
                }
            }
            if (!sitting) {
                throneSitStart = 0;
            } else {
                if (throneSitStart == 0) throneSitStart = now;
                if (now - throneSitStart >= 10 * ONE_SECOND && closingStart == 0) {
                    closingStart = now;
                    throneSitStart = 0;
                }
            }
        }
    }

    private static void trackSummon(Entity e, ServerPlayerEntity owner) {
        if (e instanceof MobEntity mob) {
            summonOwner.put(mob, owner.getUuid());
        }
    }

    // Summoned mobs fight the owner's enemies, never the owner or the owner's friends
    private static void tickSummons(net.minecraft.server.MinecraftServer server) {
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
                if (hit != null && hit.isAlive() && !(hit instanceof PlayerEntity)) {
                    target = hit;
                }
            } else {
                // Golems go after players wearing the evil crown (never the owner)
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

            if (target == null) {
                // Fall back to hostile mobs near the owner (not players)
                double best = 16.0 * 16.0;
                for (LivingEntity e : owner.getEntityWorld().getEntitiesByClass(LivingEntity.class,
                        owner.getBoundingBox().expand(16.0), x -> x instanceof Monster && x.isAlive())) {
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

    // Builds a black throne room with gold trim; the entrance is on the +Z side
    private static void buildThroneRoom(ServerWorld world, BlockPos b) {
        int r = 5;
        int h = 5;
        for (int x = -r; x <= r; x++) {
            for (int z = -r; z <= r; z++) {
                boolean ring = Math.abs(x) == r || Math.abs(z) == r;
                world.setBlockState(b.add(x, -1, z), ring ? Blocks.GOLD_BLOCK.getDefaultState() : Blocks.BLACKSTONE.getDefaultState());
                world.setBlockState(b.add(x, h, z), Blocks.BLACKSTONE.getDefaultState());
                for (int y = 0; y < h; y++) {
                    world.setBlockState(b.add(x, y, z),
                            ring ? Blocks.POLISHED_BLACKSTONE_BRICKS.getDefaultState() : Blocks.AIR.getDefaultState());
                }
            }
        }
        // Throne: gold seat on the far side
        BlockPos throne = b.add(0, 0, -r + 1);
        world.setBlockState(throne, Blocks.GOLD_BLOCK.getDefaultState());
        world.setBlockState(throne.up(), Blocks.GOLD_BLOCK.getDefaultState());
        world.setBlockState(throne.add(0, 2, 0), Blocks.GOLD_BLOCK.getDefaultState());
        // Entrance opening on the +Z side
        for (int y = 0; y < 3; y++) {
            world.setBlockState(b.add(0, y, r), Blocks.AIR.getDefaultState());
        }
    }

    // Seals the entrance with barrier blocks
    private static void sealRoom(ServerWorld world, BlockPos b) {
        if (world == null || b == null) return;
        for (int y = 0; y < 3; y++) {
            world.setBlockState(b.add(0, y, 5), Blocks.BARRIER.getDefaultState());
        }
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
