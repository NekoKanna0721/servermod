package com.myserver.myservermod;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.mojang.brigadier.arguments.IntegerArgumentType;
import net.fabricmc.api.ModInitializer;
import net.fabricmc.fabric.api.command.v2.CommandRegistrationCallback;
import net.fabricmc.fabric.api.entity.event.v1.ServerLivingEntityEvents;
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerLifecycleEvents;
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerTickEvents;
import net.fabricmc.fabric.api.event.player.PlayerBlockBreakEvents;
import net.fabricmc.fabric.api.event.player.UseBlockCallback;
import net.fabricmc.fabric.api.event.player.UseItemCallback;
import net.fabricmc.fabric.api.networking.v1.ServerPlayConnectionEvents;
import net.minecraft.block.Blocks;
import net.minecraft.command.argument.EntityArgumentType;
import net.minecraft.entity.effect.StatusEffectInstance;
import net.minecraft.entity.effect.StatusEffects;
import net.minecraft.item.BucketItem;
import net.minecraft.item.Items;
import net.minecraft.network.packet.s2c.play.PlayerListHeaderS2CPacket;
import net.minecraft.network.packet.s2c.play.TitleS2CPacket;
import net.minecraft.particle.ParticleTypes;
import net.minecraft.registry.RegistryKey;
import net.minecraft.registry.RegistryKeys;
import net.minecraft.scoreboard.Scoreboard;
import net.minecraft.scoreboard.ScoreboardCriterion;
import net.minecraft.scoreboard.ScoreboardObjective;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.command.CommandManager;
import net.minecraft.server.network.ServerPlayerEntity;
import net.minecraft.server.world.ServerWorld;
import net.minecraft.sound.SoundCategory;
import net.minecraft.sound.SoundEvents;
import net.minecraft.text.ClickEvent;
import net.minecraft.text.Style;
import net.minecraft.text.Text;
import net.minecraft.util.ActionResult;
import net.minecraft.util.Formatting;
import net.minecraft.util.Identifier;
import net.minecraft.util.TypedActionResult;
import net.minecraft.util.WorldSavePath;
import net.minecraft.util.hit.BlockHitResult;
import net.minecraft.util.hit.HitResult;
import net.minecraft.util.math.BlockPos;
import net.minecraft.world.Heightmap;
import net.minecraft.world.World;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.Reader;
import java.io.Writer;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;

public class Myservermod implements ModInitializer {
    public static final Logger LOGGER = LoggerFactory.getLogger("myservermod");
    private static final Gson GSON = new GsonBuilder().setPrettyPrinting().create();

    public static class ClaimData {
        public String ownerName;
        public String ownerUUID;
        public int x1, z1, x2, z2;
        public String dimension;

        public boolean isInside(BlockPos pos, String dim) {
            if (!this.dimension.equals(dim)) return false;
            int minX = Math.min(x1, x2);
            int maxX = Math.max(x1, x2);
            int minZ = Math.min(z1, z2);
            int maxZ = Math.max(z1, z2);
            return pos.getX() >= minX && pos.getX() <= maxX && pos.getZ() >= minZ && pos.getZ() <= maxZ;
        }

        @Override
        public boolean equals(Object o) {
            if (this == o) return true;
            if (o == null || getClass() != o.getClass()) return false;
            ClaimData that = (ClaimData) o;
            return x1 == that.x1 && z1 == that.z1 && x2 == that.x2 && z2 == that.z2 &&
                    Objects.equals(ownerUUID, that.ownerUUID) && Objects.equals(dimension, that.dimension);
        }

        @Override
        public int hashCode() {
            return Objects.hash(ownerUUID, x1, z1, x2, z2, dimension);
        }
    }

    public static class ServerDatabase {
        public Map<String, String> homes = new HashMap<>();
        public List<ClaimData> claims = new ArrayList<>();
    }

    private ServerDatabase database = new ServerDatabase();
    private final Map<UUID, UUID> tpaRequests = new HashMap<>();
    private final Map<UUID, BlockPos> selectionPos1 = new ConcurrentHashMap<>();
    private final Set<UUID> debugPlayers = new HashSet<>();
    private final Map<UUID, ClaimData> lastClaimCache = new HashMap<>();
    private final Map<UUID, BlockPos> lastPosCache = new HashMap<>();
    private final Map<UUID, Integer> particleTimers = new ConcurrentHashMap<>();

    @Override
    public void onInitialize() {
        LOGGER.info(">>> Load服务器核心 <<<");

        ServerLifecycleEvents.SERVER_STARTED.register(this::loadData);
        ServerLifecycleEvents.SERVER_STOPPING.register(this::saveData);
        ServerTickEvents.END_SERVER_TICK.register(server -> {
            if (server.getTicks() % 6000 == 0) saveData(server);
        });

        UseBlockCallback.EVENT.register((player, world, hand, hitResult) -> {
            if (world.isClient || hand != net.minecraft.util.Hand.MAIN_HAND) return ActionResult.PASS;
            if (player.getMainHandStack().getItem() == Items.STICK) return ActionResult.PASS;
            if (player.hasPermissionLevel(2) && debugPlayers.contains(player.getUuid())) return ActionResult.PASS;

            String dim = world.getRegistryKey().getValue().toString();
            BlockPos clickPos = hitResult.getBlockPos();
            BlockPos placePos = clickPos.offset(hitResult.getSide());

            ClaimData c1 = getClaimAt(clickPos, dim);
            if (c1 != null && !c1.ownerUUID.equals(player.getUuidAsString())) {
                player.sendMessage(Text.of("§c[领地] 禁止交互！"), true);
                return ActionResult.FAIL;
            }
            ClaimData c2 = getClaimAt(placePos, dim);
            if (c2 != null && !c2.ownerUUID.equals(player.getUuidAsString())) {
                player.sendMessage(Text.of("§c[领地] 禁止放置！"), true);
                return ActionResult.FAIL;
            }
            return ActionResult.PASS;
        });

        UseItemCallback.EVENT.register((player, world, hand) -> {
            if (world.isClient || hand != net.minecraft.util.Hand.MAIN_HAND) return TypedActionResult.pass(player.getMainHandStack());
            if (player.hasPermissionLevel(2) && debugPlayers.contains(player.getUuid())) return TypedActionResult.pass(player.getMainHandStack());
            if (player.getMainHandStack().getItem() instanceof BucketItem) {
                HitResult hit = player.raycast(5.0f, 0.0f, false);
                if (hit.getType() == HitResult.Type.BLOCK) {
                    BlockPos pos = ((BlockHitResult) hit).getBlockPos().offset(((BlockHitResult) hit).getSide());
                    ClaimData c = getClaimAt(pos, world.getRegistryKey().getValue().toString());
                    if (c != null && !c.ownerUUID.equals(player.getUuidAsString())) {
                        player.sendMessage(Text.of("§c[领地] 禁止倾倒液体！"), true);
                        return TypedActionResult.fail(player.getMainHandStack());
                    }
                }
            }
            return TypedActionResult.pass(player.getMainHandStack());
        });

        PlayerBlockBreakEvents.BEFORE.register((world, player, pos, state, blockEntity) -> {
            if (world.isClient) return true;
            if (player.hasPermissionLevel(2) && debugPlayers.contains(player.getUuid())) return true;
            ClaimData c = getClaimAt(pos, world.getRegistryKey().getValue().toString());
            if (c != null && !c.ownerUUID.equals(player.getUuidAsString())) {
                player.sendMessage(Text.of("§c[领地] 禁止破坏！"), true);
                return false;
            }
            return true;
        });

        UseBlockCallback.EVENT.register((player, world, hand, hitResult) -> {
            if (world.isClient || hand != net.minecraft.util.Hand.MAIN_HAND) return ActionResult.PASS;
            if (player.getMainHandStack().getItem() != Items.STICK) return ActionResult.PASS;

            ServerPlayerEntity sp = (ServerPlayerEntity) player;
            BlockPos pos = hitResult.getBlockPos();
            String dim = world.getRegistryKey().getValue().toString();

            if (player.isSneaking()) {
                UUID uuid = player.getUuid();
                ClaimData exist = getClaimAt(pos, dim);
                if (exist != null && !exist.ownerUUID.equals(uuid.toString())) {
                    player.sendMessage(Text.of("§c[圈地] 这里已被人占领。"));
                    return ActionResult.FAIL;
                }
                if (!selectionPos1.containsKey(uuid)) {
                    selectionPos1.put(uuid, pos);
                    player.sendMessage(Text.of("§a[圈地] 起点已设置！Shift+右键终点。"));
                } else {
                    BlockPos p1 = selectionPos1.remove(uuid);
                    ClaimData newClaim = new ClaimData();
                    newClaim.ownerName = player.getName().getString();
                    newClaim.ownerUUID = uuid.toString();
                    newClaim.x1 = p1.getX();
                    newClaim.z1 = p1.getZ();
                    newClaim.x2 = pos.getX();
                    newClaim.z2 = pos.getZ();
                    newClaim.dimension = dim;
                    if (checkOverlap(newClaim)) {
                        player.sendMessage(Text.of("§c[圈地] 失败！与现有领地重叠。"));
                    } else {
                        database.claims.add(newClaim);
                        player.sendMessage(Text.of("§a[圈地] 成功！"));
                        player.getWorld().playSound(null, pos, SoundEvents.ENTITY_PLAYER_LEVELUP, SoundCategory.PLAYERS, 1.0f, 1.0f);
                        saveData(sp.getServer());
                        particleTimers.put(player.getUuid(), 60);
                        showClaimParticles((ServerWorld) world, newClaim);
                        updateScoreboard(sp);
                    }
                }
                return ActionResult.SUCCESS;
            } else {
                ClaimData c = getClaimAt(pos, dim);
                if (c != null) {
                    player.sendMessage(Text.of("§a[领地] 归属: §d" + c.ownerName));
                    particleTimers.put(player.getUuid(), 60);
                    showClaimParticles((ServerWorld) world, c);
                } else {
                    player.sendMessage(Text.of("§7[领地] 荒野"));
                }
                return ActionResult.SUCCESS;
            }
        });

        CommandRegistrationCallback.EVENT.register((dispatcher, registry, env) -> {
            dispatcher.register(CommandManager.literal("spawn").executes(context -> {
                ServerPlayerEntity player = context.getSource().getPlayer();
                BlockPos spawn = context.getSource().getServer().getOverworld().getSpawnPos();
                player.teleport(context.getSource().getServer().getOverworld(), spawn.getX(), spawn.getY(), spawn.getZ(), 0, 0);
                player.sendMessage(Text.of("§d已回到樱公馆主城。"));
                return 1;
            }));

            dispatcher.register(CommandManager.literal("sethome").executes(context -> {
                ServerPlayerEntity player = context.getSource().getPlayer();
                String loc = player.getWorld().getRegistryKey().getValue().toString() + ";" + player.getX() + ";" + player.getY() + ";" + player.getZ() + ";" + player.getYaw() + ";" + player.getPitch();
                database.homes.put(player.getUuidAsString(), loc);
                player.sendMessage(Text.of("§a家已设置！"));
                saveData(context.getSource().getServer());
                return 1;
            }));

            dispatcher.register(CommandManager.literal("home").executes(context -> {
                ServerPlayerEntity player = context.getSource().getPlayer();
                String loc = database.homes.get(player.getUuidAsString());
                if (loc == null) {
                    player.sendMessage(Text.of("§c未设置家。"));
                    return 0;
                }
                String[] parts = loc.split(";");
                RegistryKey<World> key = RegistryKey.of(RegistryKeys.WORLD, new Identifier(parts[0]));
                player.teleport(context.getSource().getServer().getWorld(key), Double.parseDouble(parts[1]), Double.parseDouble(parts[2]), Double.parseDouble(parts[3]), Float.parseFloat(parts[4]), Float.parseFloat(parts[5]));
                player.sendMessage(Text.of("§d欢迎回家！"));
                return 1;
            }));

            dispatcher.register(CommandManager.literal("rtp")
                    .executes(context -> executeRtp(context.getSource().getPlayer(), 5000))
                    .then(CommandManager.argument("range", IntegerArgumentType.integer(100, 100000))
                            .executes(context -> executeRtp(context.getSource().getPlayer(), IntegerArgumentType.getInteger(context, "range"))))
            );

            dispatcher.register(CommandManager.literal("tpa").then(CommandManager.argument("target", EntityArgumentType.player()).executes(context -> {
                ServerPlayerEntity src = context.getSource().getPlayer();
                ServerPlayerEntity target = EntityArgumentType.getPlayer(context, "target");
                if (src.equals(target)) return 0;
                tpaRequests.put(target.getUuid(), src.getUuid());
                src.sendMessage(Text.of("§a请求已发送给 " + target.getName().getString()));
                target.sendMessage(Text.of("§d" + src.getName().getString() + " §f请求传送，输入 §b/tpaccept §f接受。"));
                return 1;
            })));

            dispatcher.register(CommandManager.literal("tpaccept").executes(context -> {
                ServerPlayerEntity target = context.getSource().getPlayer();
                UUID requesterId = tpaRequests.remove(target.getUuid());
                if (requesterId == null) return 0;
                ServerPlayerEntity requester = target.getServer().getPlayerManager().getPlayer(requesterId);
                if (requester != null) requester.teleport(target.getServerWorld(), target.getX(), target.getY(), target.getZ(), target.getYaw(), target.getPitch());
                return 1;
            }));

            dispatcher.register(CommandManager.literal("unclaim").executes(context -> {
                ServerPlayerEntity player = context.getSource().getPlayer();
                ClaimData claim = getClaimAt(player.getBlockPos(), player.getWorld().getRegistryKey().getValue().toString());
                if (claim != null && (claim.ownerUUID.equals(player.getUuidAsString()) || player.hasPermissionLevel(2))) {
                    database.claims.remove(claim);
                    player.sendMessage(Text.of("§a领地已删除。"));
                    saveData(context.getSource().getServer());
                    updateScoreboard(player);
                } else {
                    player.sendMessage(Text.of("§c无权删除。"));
                }
                return 1;
            }));

            dispatcher.register(CommandManager.literal("serveradmin")
                    .requires(source -> source.hasPermissionLevel(2))
                    .executes(context -> {
                        ServerPlayerEntity player = context.getSource().getPlayer();
                        player.sendMessage(Text.of("§8§l================================"));
                        player.sendMessage(Text.of("§d§l    管理员控制台"));

                        player.sendMessage(Text.of("§e>>> 模式/环境"));
                        Text line1 = Text.literal("   ");
                        line1.getSiblings().add(Text.literal("§a[创造] ").setStyle(Style.EMPTY.withClickEvent(new ClickEvent(ClickEvent.Action.RUN_COMMAND, "/gamemode creative"))));
                        line1.getSiblings().add(Text.literal("§e[生存] ").setStyle(Style.EMPTY.withClickEvent(new ClickEvent(ClickEvent.Action.RUN_COMMAND, "/gamemode survival"))));
                        line1.getSiblings().add(Text.literal("§b[晴天] ").setStyle(Style.EMPTY.withClickEvent(new ClickEvent(ClickEvent.Action.RUN_COMMAND, "/weather clear"))));
                        player.sendMessage(line1);

                        player.sendMessage(Text.of("§e>>> 维护/调试"));
                        Text line2 = Text.literal("   ");
                        line2.getSiblings().add(Text.literal("§6[清掉落物] ").setStyle(Style.EMPTY.withClickEvent(new ClickEvent(ClickEvent.Action.RUN_COMMAND, "/kill @e[type=item]"))));
                        line2.getSiblings().add(Text.literal("§c[杀光怪物] ").setStyle(Style.EMPTY.withClickEvent(new ClickEvent(ClickEvent.Action.RUN_COMMAND, "/kill @e[type=!player,type=!item,type=!villager,type=!iron_golem,type=!horse,type=!wolf,type=!cat]"))));
                        boolean isDebug = debugPlayers.contains(player.getUuid());
                        line2.getSiblings().add(Text.literal(isDebug ? "§a[调试ON] " : "§7[调试OFF] ").setStyle(Style.EMPTY.withClickEvent(new ClickEvent(ClickEvent.Action.RUN_COMMAND, "/internal_admin_toggle"))));
                        player.sendMessage(line2);

                        player.sendMessage(Text.of("§e>>> 在线玩家"));
                        for (ServerPlayerEntity target : player.getServer().getPlayerManager().getPlayerList()) {
                            if (target == player) continue;
                            Text line = Text.literal("§7- " + target.getName().getString() + " ");
                            line.getSiblings().add(Text.literal("§b[TP] ").setStyle(Style.EMPTY.withClickEvent(new ClickEvent(ClickEvent.Action.RUN_COMMAND, "/tp " + target.getName().getString()))));
                            line.getSiblings().add(Text.literal("§c[Kick] ").setStyle(Style.EMPTY.withClickEvent(new ClickEvent(ClickEvent.Action.SUGGEST_COMMAND, "/kick " + target.getName().getString()))));
                            player.sendMessage(line);
                        }
                        player.sendMessage(Text.of("§8§l================================"));
                        return 1;
                    })
            );

            dispatcher.register(CommandManager.literal("internal_admin_toggle").requires(source -> source.hasPermissionLevel(2)).executes(context -> {
                ServerPlayerEntity player = context.getSource().getPlayer();
                if (debugPlayers.contains(player.getUuid())) {
                    debugPlayers.remove(player.getUuid());
                    player.sendMessage(Text.of("§7调试模式已关闭。"));
                } else {
                    debugPlayers.add(player.getUuid());
                    player.sendMessage(Text.of("§a调试模式已开启！"));
                }
                return 1;
            }));

            dispatcher.register(CommandManager.literal("serverhelp").executes(context -> {
                ServerPlayerEntity player = context.getSource().getPlayer();
                player.sendMessage(Text.of("§d=== 帮助help ==="));
                player.sendMessage(Text.of("§b/spawn, /sethome, /home"));
                player.sendMessage(Text.of("§b/rtp [范围] §7- 随机传送"));
                player.sendMessage(Text.of("§b/tpa <玩家>, /tpaccept"));
                player.sendMessage(Text.of("§a木棍查询/圈地"));
                if (player.hasPermissionLevel(2)) player.sendMessage(Text.of("§c/serveradmin - 管理员菜单"));
                return 1;
            }));
        });

        ServerPlayConnectionEvents.JOIN.register((handler, sender, server) -> {
            ServerPlayerEntity player = handler.getPlayer();
            server.getPlayerManager().broadcast(Text.of("§d+ [玩家] " + player.getName().getString() + " 回到了樱公馆"), false);
            player.networkHandler.sendPacket(new TitleS2CPacket(Text.of("§d§l欢迎回到樱公馆")));
            player.sendMessage(Text.of("§d[系统] 输入 §b/serverhelp §d查看帮助"));

            Text header = Text.literal("\n§d§l★ 樱 公 馆 ★\n§711 | 11 | 11\n");
            Text footer = Text.literal("\n§bQQ: 896454693\n");
            player.networkHandler.sendPacket(new PlayerListHeaderS2CPacket(header, footer));

            updateScoreboard(player);
        });

        ServerPlayConnectionEvents.DISCONNECT.register((handler, server) -> {
            server.getPlayerManager().broadcast(Text.of("§7- [玩家] " + handler.getPlayer().getName().getString() + " 离开了"), false);
            particleTimers.remove(handler.getPlayer().getUuid());
            lastClaimCache.remove(handler.getPlayer().getUuid());
            lastPosCache.remove(handler.getPlayer().getUuid());
        });

        ServerTickEvents.END_SERVER_TICK.register(server -> {
            if (server.getTicks() % 20 == 0) {
                for (ServerPlayerEntity player : server.getPlayerManager().getPlayerList()) {
                    if (!player.hasStatusEffect(StatusEffects.NIGHT_VISION)) {
                        player.addStatusEffect(new StatusEffectInstance(StatusEffects.NIGHT_VISION, 999999, 0, false, false));
                    }

                    if (particleTimers.containsKey(player.getUuid())) {
                        int ticks = particleTimers.get(player.getUuid());
                        if (ticks > 0) {
                            particleTimers.put(player.getUuid(), ticks - 20);
                            ClaimData claim = getClaimAt(player.getBlockPos(), player.getWorld().getRegistryKey().getValue().toString());
                            if (claim != null) showClaimParticles((ServerWorld) player.getWorld(), claim);
                        } else {
                            particleTimers.remove(player.getUuid());
                        }
                    }

                    BlockPos currentPos = player.getBlockPos();
                    BlockPos lastPos = lastPosCache.get(player.getUuid());

                    if (!currentPos.equals(lastPos)) {
                        lastPosCache.put(player.getUuid(), currentPos);
                        ClaimData currentClaim = getClaimAt(currentPos, player.getWorld().getRegistryKey().getValue().toString());
                        ClaimData lastClaim = lastClaimCache.get(player.getUuid());

                        boolean changed = false;
                        if (currentClaim == null && lastClaim != null) changed = true;
                        else if (currentClaim != null && lastClaim == null) changed = true;
                        else if (currentClaim != null && !currentClaim.equals(lastClaim)) changed = true;

                        if (changed) {
                            lastClaimCache.put(player.getUuid(), currentClaim);
                            updateScoreboard(player);
                        }
                    }
                }
            }
        });
    }

    private int executeRtp(ServerPlayerEntity player, int range) {
        Random rand = new Random();
        int x = rand.nextInt(range * 2) - range;
        int z = rand.nextInt(range * 2) - range;
        player.sendMessage(Text.of("§e正在执行高空投送..."));
        player.teleport(player.getServer().getOverworld(), x + 0.5, 320, z + 0.5, 0, 0);
        player.addStatusEffect(new StatusEffectInstance(StatusEffects.SLOW_FALLING, 600, 0, false, false));
        player.addStatusEffect(new StatusEffectInstance(StatusEffects.RESISTANCE, 600, 255, false, false));
        player.addStatusEffect(new StatusEffectInstance(StatusEffects.WATER_BREATHING, 600, 0, false, false));
        player.sendMessage(Text.of("§d空降成功！坐标: X:" + x + " Z:" + z));
        return 1;
    }

    private ClaimData getClaimAt(BlockPos pos, String dim) {
        for (ClaimData c : database.claims) {
            if (c.isInside(pos, dim)) return c;
        }
        return null;
    }

    private boolean checkOverlap(ClaimData newClaim) {
        for (ClaimData c : database.claims) {
            if (!c.dimension.equals(newClaim.dimension)) continue;
            if (Math.min(newClaim.x1, newClaim.x2) <= Math.max(c.x1, c.x2) &&
                    Math.max(newClaim.x1, newClaim.x2) >= Math.min(c.x1, c.x2) &&
                    Math.min(newClaim.z1, newClaim.z2) <= Math.max(c.z1, c.z2) &&
                    Math.max(newClaim.z1, newClaim.z2) >= Math.min(c.z1, c.z2)) return true;
        }
        return false;
    }

    private void showClaimParticles(ServerWorld world, ClaimData c) {
        int minX = Math.min(c.x1, c.x2);
        int maxX = Math.max(c.x1, c.x2);
        int minZ = Math.min(c.z1, c.z2);
        int maxZ = Math.max(c.z1, c.z2);
        int y = world.getTopY(Heightmap.Type.MOTION_BLOCKING, (minX + maxX) / 2, (minZ + maxZ) / 2) + 2;

        world.spawnParticles(ParticleTypes.END_ROD, minX, y, minZ, 1, 0, 0, 0, 0);
        world.spawnParticles(ParticleTypes.END_ROD, maxX, y, minZ, 1, 0, 0, 0, 0);
        world.spawnParticles(ParticleTypes.END_ROD, minX, y, maxZ, 1, 0, 0, 0, 0);
        world.spawnParticles(ParticleTypes.END_ROD, maxX, y, maxZ, 1, 0, 0, 0, 0);
        world.spawnParticles(ParticleTypes.HEART, (minX + maxX) / 2.0, y, (minZ + maxZ) / 2.0, 1, 0, 0, 0, 0);
    }

    private void updateScoreboard(ServerPlayerEntity player) {
        Scoreboard scoreboard = player.getScoreboard();
        ScoreboardObjective objective = scoreboard.getObjective("sidebar");

        if (objective != null) scoreboard.removeObjective(objective);
        objective = scoreboard.addObjective("sidebar", ScoreboardCriterion.DUMMY, Text.literal("§d§l樱 公 馆").formatted(Formatting.BOLD), ScoreboardCriterion.RenderType.INTEGER);
        scoreboard.setObjectiveSlot(1, objective);

        scoreboard.getPlayerScore("§7--------------", objective).setScore(6);
        scoreboard.getPlayerScore("§f👤 玩家: §d" + player.getName().getString(), objective).setScore(5);
        scoreboard.getPlayerScore("§1 ", objective).setScore(4);

        ClaimData claim = getClaimAt(player.getBlockPos(), player.getWorld().getRegistryKey().getValue().toString());
        String status = claim == null ? "§a荒野" : (claim.ownerUUID.equals(player.getUuidAsString()) ? "§e我的领地" : "§c" + claim.ownerName);
        scoreboard.getPlayerScore("§f🚩 区域: " + status, objective).setScore(3);

        scoreboard.getPlayerScore("§3 ", objective).setScore(2);
        scoreboard.getPlayerScore("§dCode by Kanna0721", objective).setScore(1);
    }

    private void loadData(MinecraftServer server) {
        Path path = server.getSavePath(WorldSavePath.ROOT).resolve("config/myserver_data.json");
        if (Files.exists(path)) {
            try (Reader reader = Files.newBufferedReader(path)) {
                database = GSON.fromJson(reader, ServerDatabase.class);
                if (database == null) database = new ServerDatabase();
            } catch (Exception e) {
                LOGGER.error("", e);
            }
        }
    }

    private void saveData(MinecraftServer server) {
        Path dir = server.getSavePath(WorldSavePath.ROOT).resolve("config");
        try {
            if (!Files.exists(dir)) Files.createDirectories(dir);
            try (Writer writer = Files.newBufferedWriter(dir.resolve("myserver_data.json"))) {
                GSON.toJson(database, writer);
            }
        } catch (Exception e) {
            LOGGER.error("", e);
        }
    }
}