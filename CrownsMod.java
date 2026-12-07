package crowns;

import com.mojang.brigadier.arguments.IntegerArgumentType;
import com.mojang.brigadier.arguments.StringArgumentType;
import net.fabricmc.api.ModInitializer;
import net.fabricmc.fabric.api.command.v2.CommandRegistrationCallback;
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerTickEvents;
import net.fabricmc.fabric.api.event.player.AttackEntityCallback;
import net.fabricmc.fabric.api.itemgroup.v1.FabricItemGroup;
import net.minecraft.block.Blocks;
import net.minecraft.block.BlockState;
import net.minecraft.component.DataComponentTypes;
import net.minecraft.component.type.EquippableComponent;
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
    private static final Map<UUID, LivingEntity> lastHit = new HashMap<>();
    private static final Map<MobEntity, UUID> summonOwner = new HashMap<>();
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
    private static final double PORTAL_SCALE = 1.8;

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
                                .then(argument("n", IntegerArgumentType.integer(1, 4))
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
            tickOrbit();
            tickSummons(server);
            tickPortal(server);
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
        if (!evil && n == 4) {
            player.sendMessage(Text.literal("Good Crown has 3 skills"), true);
            return;
        }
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
                for (ServerPlayerEntity other : world.getPlayers()) {
                    if (other.squaredDistanceTo(player) <= RANGE_GOOD_DETECT * RANGE_GOOD_DETECT) {
                        other.addStatusEffect(new StatusEffectInstance(StatusEffects.GLOWING, 200, 0));
                        Vec3d p = other.getEntityPos().add(0, 1, 0);
                        world.spawnParticles(ParticleTypes.END_ROD, p.x, p.y, p.z, 20, 0.3, 0.6, 0.3, 0.01);
                    }
                }
                cooldown = 30 * ONE_SECOND;
            } else if (n == 2) {
                buffUntil.put(id, now + 10 * ONE_SECOND);
                buffEvery.put(id, 2);
                buffHits.put(id, 0);
                cooldown = 10 * ONE_SECOND;
            } else {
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
            if (n == 3) return "5 Wither Skeletons (CD 20s)";
            return "Invisible 30s (CD 5m)";
        }
        if (n == 1) return "Glow all players in 1000 blocks (CD 30s)";
        if (n == 2) return "Lightning every 2 hits (CD 10s)";
        return "2 Iron Golems (CD 40s)";
    }

    private static void sendSkillList(ServerPlayerEntity player, boolean evil) {
        Formatting color = evil ? Formatting.RED : Formatting.YELLOW;
        player.sendMessage(Text.literal(evil ? "Evil Crown Skills:" : "Good Crown Skills:")
                .formatted(color, Formatting.BOLD), false);
        int count = evil ? 4 : 3;
        for (int n = 1; n <= count; n++) {
            player.sendMessage(Text.literal("  [" + n + "] " + skillName(evil, n)).formatted(color), false);
        }
    }

    private static void sendHud(ServerPlayerEntity player, boolean evil) {
        long now = System.currentTimeMillis();
        StringBuilder sb = new StringBuilder();
        int count = evil ? 4 : 3;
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
            portalPos = new Vec3d(c.x, orbitGroundY, c.z + 4.0);
            closingStart = 0;
            throneWearStart = 0;
            world.setWeather(0, 6000, true, true);

            // Merged crown drops right in front of the portal (not above it)
            ItemEntity merged = new ItemEntity(world, portalPos.x, orbitGroundY + 0.5, portalPos.z - 2.0, new ItemStack(MERGED_CROWN));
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
        for (ServerPlayerEntity p : new ArrayList<>(w.getPlayers())) {
            if (p.squaredDistanceTo(c.x, c.y, c.z) > 60 * 60) continue;
            w.playSound(null, p.getX(), p.getY(), p.getZ(), WELCOME_SOUND, SoundCategory.MASTER, 4f, 1f);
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
                return;
            }
            k = Math.max(0.0, 1.0 - f);
        }

        double sc = PORTAL_SCALE * k;
        double rx = 1.3 * sc;
        double ry = 2.0 * sc;
        double t = tickCounter * 0.1;
        double cx = portalPos.x;
        double cy = portalPos.y + ry;
        double cz = portalPos.z;

        for (int i = 0; i < 48; i++) {
            double a = i * Math.PI * 2 / 48;
            double x = cx + Math.cos(a) * rx;
            double y = cy + Math.sin(a) * ry;
            portalWorld.spawnParticles(ParticleTypes.PORTAL, x, y, cz, 2, 0.08, 0.08, 0.08, 0.3);
            if (i % 3 == 0) {
                portalWorld.spawnParticles(ParticleTypes.END_ROD, x, y, cz, 1, 0.03, 0.03, 0.03, 0.01);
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
        for (int c = 0; c < 6; c++) {
            double a = c * Math.PI / 3 + 0.3;
            double bx = cx + Math.cos(a) * 2.4 * sc;
            double bz = cz + Math.sin(a) * 2.4 * sc;
            double by = portalPos.y + 0.6 + Math.sin(t * 2 + c) * 0.15;
            portalWorld.spawnParticles(ParticleTypes.END_ROD, bx, by + 0.6, bz, 1, 0.0, 0.0, 0.0, 0.0);
            portalWorld.spawnParticles(ParticleTypes.END_ROD, bx, by - 0.4, bz, 1, 0.0, 0.0, 0.0, 0.0);
            portalWorld.spawnParticles(ParticleTypes.PORTAL, bx, by, bz, 2, 0.1, 0.2, 0.1, 0.05);
        }

        for (ServerPlayerEntity p : new ArrayList<>(portalWorld.getPlayers())) {
            double d2 = p.squaredDistanceTo(cx, portalPos.y, cz);
            double dx = p.getX() - cx;
            double dz = p.getZ() - cz;
            boolean inside = Math.hypot(dx, dz) <= rx + 0.8
                    && p.getY() > portalPos.y - 1.5 && p.getY() < cy + ry;
            if (inside && closingStart == 0) {
                ServerWorld throne = server.getWorld(THRONE_WORLD);
                if (throne == null) {
                    p.sendMessage(Text.literal("Throne dimension is not loaded"), true);
                } else {
                    ensureThroneBuilt(throne);
                    p.teleport(throne, 0.5, 2.0, 4.5, Set.of(), 180f, 0f, true);
                    p.sendMessage(Text.literal("Welcome to the throne"), true);
                }
            }
        }

        // Wearing a crown on the throne: after 10 seconds the place closes
        ServerWorld throne = server.getWorld(THRONE_WORLD);
        if (throne != null && closingStart == 0) {
            boolean wearing = false;
            for (ServerPlayerEntity p : new ArrayList<>(throne.getPlayers())) {
                Item head = p.getEquippedStack(EquipmentSlot.HEAD).getItem();
                if (head == GOOD_CROWN || head == EVIL_CROWN) {
                    wearing = true;
                    break;
                }
            }
            if (!wearing) {
                throneWearStart = 0;
            } else {
                if (throneWearStart == 0) throneWearStart = now;
                if (now - throneWearStart >= 10 * ONE_SECOND) {
                    closingStart = now;
                    throneWearStart = 0;
                }
            }
        }
    }

    // Builds the black hall with a big throne inside the throne dimension (once)
    private static void ensureThroneBuilt(ServerWorld w) {
        if (!w.getBlockState(new BlockPos(0, 1, -6)).isAir()) return;
        int r = 8;
        for (int x = -r; x <= r; x++) {
            for (int z = -r; z <= r; z++) {
                boolean ring = Math.abs(x) == r || Math.abs(z) == r;
                if (ring) {
                    for (int y = 1; y <= 8; y++) {
                        w.setBlockState(new BlockPos(x, y, z), Blocks.POLISHED_BLACKSTONE_BRICKS.getDefaultState());
                    }
                }
            }
        }
        // Raised platform
        for (int x = -3; x <= 3; x++) {
            for (int z = -6; z <= -3; z++) {
                w.setBlockState(new BlockPos(x, 1, z), Blocks.POLISHED_BLACKSTONE_BRICKS.getDefaultState());
            }
        }
        // Throne: gold seat and arms, black backrest, gold pillars and a gold crown on top
        w.setBlockState(new BlockPos(0, 2, -5), Blocks.GOLD_BLOCK.getDefaultState());
        w.setBlockState(new BlockPos(-1, 2, -5), Blocks.GOLD_BLOCK.getDefaultState());
        w.setBlockState(new BlockPos(1, 2, -5), Blocks.GOLD_BLOCK.getDefaultState());
        for (int y = 3; y <= 7; y++) {
            for (int x = -1; x <= 1; x++) {
                w.setBlockState(new BlockPos(x, y, -6), Blocks.BLACKSTONE.getDefaultState());
            }
        }
        for (int y = 2; y <= 8; y++) {
            w.setBlockState(new BlockPos(-2, y, -6), Blocks.GOLD_BLOCK.getDefaultState());
            w.setBlockState(new BlockPos(2, y, -6), Blocks.GOLD_BLOCK.getDefaultState());
        }
        for (int x = -1; x <= 1; x++) {
            w.setBlockState(new BlockPos(x, 8, -6), Blocks.GOLD_BLOCK.getDefaultState());
        }
        w.setBlockState(new BlockPos(0, 9, -6), Blocks.GOLD_BLOCK.getDefaultState());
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
                if (hit != null && hit.isAlive() && !(hit instanceof PlayerEntity)) {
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

            if (target == null) {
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
