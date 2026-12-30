package ru.ukrf;

import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.stream.Collectors;

import com.mojang.authlib.GameProfile;

import net.minecraft.commands.Commands;
import net.minecraft.commands.arguments.GameProfileArgument;
import net.minecraft.core.BlockPos;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.resources.ResourceKey;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.Container;
import net.minecraft.world.InteractionResult;
import net.minecraft.world.RandomizableContainer;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.entity.decoration.ArmorStand;
import net.minecraft.world.entity.npc.Villager;
import net.minecraft.world.item.Items;
import net.minecraft.world.level.GameType;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.BarrelBlock;
import net.minecraft.world.level.block.BedBlock;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.ChestBlock;
import net.minecraft.world.level.block.DoorBlock;
import net.minecraft.world.level.block.entity.HopperBlockEntity;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.block.state.properties.ChestType;
import net.minecraft.world.phys.AABB;
import net.neoforged.bus.api.EventPriority;
import net.neoforged.fml.common.Mod;
import net.neoforged.neoforge.common.NeoForge;
import net.neoforged.neoforge.event.RegisterCommandsEvent;
import net.neoforged.neoforge.event.entity.living.LivingDamageEvent;
import net.neoforged.neoforge.event.entity.living.LivingDeathEvent;
import net.neoforged.neoforge.event.entity.player.PlayerEvent;
import net.neoforged.neoforge.event.entity.player.PlayerInteractEvent;
import net.neoforged.neoforge.event.level.BlockEvent;
import net.neoforged.neoforge.event.server.ServerStartedEvent;
import net.neoforged.neoforge.event.server.ServerStoppedEvent;
import net.neoforged.neoforge.event.tick.ServerTickEvent;

@Mod("ukrf")
public class UkRf {
    // Обычные животные и предметы. Все остальные мобы — равноправные существа
    private static final Set<String> NOT_PERSONS = Set.of((
            "wolf cat parrot ocelot dolphin horse panda polar_bear pig cow mooshroom sheep chicken rabbit donkey mule llama "
            + "trader_llama fox bee goat frog tadpole turtle axolotl squid glow_squid cod salmon pufferfish tropical_fish bat "
            + "camel sniffer armadillo strider hoglin skeleton_horse zombie_horse").split(" "));

    private static final class Case {
        float total;
        long due;
        Case() {}
    }

    private record Pair(UUID attacker, UUID victim) {}
    private record Watch(UUID player, ResourceKey<Level> dim, BlockPos pos, int before, boolean seen) {}
    private record Verdict(UUID player, String article) {}

    private long tick;
    private final Map<Pair, Case> cases = new HashMap<>();     // дела о вреде здоровью
    private final Map<Pair, Long> attacks = new HashMap<>();   // время удара (для самообороны)
    private final Map<UUID, Long> escapes = new HashMap<>();
    private final Map<UUID, Long> lastKill = new HashMap<>();
    private final Map<UUID, Integer> catches = new HashMap<>();
    private final Map<UUID, Integer> logs = new HashMap<>();
    private final Map<UUID, Watch> watching = new HashMap<>();
    private final List<Verdict> docket = new ArrayList<>();    // приговоры выносятся в конце тика

    public UkRf() {
        var bus = NeoForge.EVENT_BUS;
        bus.addListener(this::onStarted);
        bus.addListener(this::onStopped);
        bus.addListener(this::onTick);
        bus.addListener(this::onCommands);
        bus.addListener(this::onLogin);
        bus.addListener(this::onRespawn);
        bus.addListener(EventPriority.LOWEST, this::onHurt);
        bus.addListener(EventPriority.LOWEST, this::onDeath);
        bus.addListener(EventPriority.LOWEST, this::onBreak);
        bus.addListener(EventPriority.LOWEST, this::onPlace);
        bus.addListener(EventPriority.LOWEST, this::onUseBlock);
        bus.addListener(this::onUseItem);
    }

    private void judge(ServerPlayer p, String article) {
        docket.add(new Verdict(p.getUUID(), article));
    }

    private long since(Long time) {
        return time == null ? Long.MAX_VALUE : tick - time;
    }

    private static String path(Entity e) {
        return BuiltInRegistries.ENTITY_TYPE.getKey(e.getType()).getPath();
    }

    private static boolean isPerson(Entity e) {
        return e instanceof LivingEntity && !(e instanceof ArmorStand) && !NOT_PERSONS.contains(path(e));
    }

    private static boolean nearVillager(Level level, BlockPos pos) {
        return !level.getEntitiesOfClass(Villager.class, new AABB(pos).inflate(24),
                v -> v.blockPosition().closerThan(pos, 24)).isEmpty();
    }

    private static String posKey(Level level, BlockPos pos) {
        return level.dimension().location() + ":" + pos.getX() + "," + pos.getY() + "," + pos.getZ();
    }

    // ---------- Сервер ----------
    private void onStarted(ServerStartedEvent e) {
        Court.buildCell(e.getServer());
    }

    private void onStopped(ServerStoppedEvent e) {
        tick = 0;
        cases.clear();
        attacks.clear();
        escapes.clear();
        lastKill.clear();
        catches.clear();
        logs.clear();
        watching.clear();
        docket.clear();
    }

    private void onTick(ServerTickEvent.Post e) {
        MinecraftServer server = e.getServer();
        tick++;

        // Истёкшие дела о побоях
        var it = cases.entrySet().iterator();
        while (it.hasNext()) {
            var entry = it.next();
            Case c = entry.getValue();
            if (tick < c.due) continue;
            it.remove();
            ServerPlayer p = server.getPlayerList().getPlayer(entry.getKey().attacker());
            if (p != null) judge(p, c.total >= 16 ? "111" : c.total >= 8 ? "112" : "115");
        }

        // Защита от побега
        for (ServerPlayer p : server.getPlayerList().getPlayers()) {
            if (p.isAlive() && Court.jailed(p) && p.gameMode.getGameModeForPlayer() != GameType.ADVENTURE) {
                p.setGameMode(GameType.ADVENTURE);
                if (since(escapes.get(p.getUUID())) > 200) {
                    escapes.put(p.getUUID(), tick);
                    judge(p, "313");
                }
            }
        }

        if (tick % 10 == 0) checkThefts(server);

        for (Verdict v : List.copyOf(docket)) {
            ServerPlayer p = server.getPlayerList().getPlayer(v.player());
            if (p != null) Court.judge(p, v.article());
        }
        docket.clear();

        if (tick % 20 == 0) {
            for (ServerPlayer p : List.copyOf(server.getPlayerList().getPlayers())) Court.serveSecond(p);
        }
    }

    private void onLogin(PlayerEvent.PlayerLoggedInEvent e) {
        if (e.getEntity() instanceof ServerPlayer p && Court.jailed(p)) Court.toCell(p);
    }

    private void onRespawn(PlayerEvent.PlayerRespawnEvent e) {
        if (e.getEntity() instanceof ServerPlayer p && Court.jailed(p)) Court.toCell(p);
    }

    // ---------- Команды ----------
    private void onCommands(RegisterCommandsEvent e) {
        e.getDispatcher().register(Commands.literal("ukrf")
                .then(Commands.literal("allow")
                        .then(Commands.argument("player", GameProfileArgument.gameProfile())
                                .executes(ctx -> setAccess(ctx.getSource().getPlayerOrException(),
                                        GameProfileArgument.getGameProfiles(ctx, "player"), true))))
                .then(Commands.literal("deny")
                        .then(Commands.argument("player", GameProfileArgument.gameProfile())
                                .executes(ctx -> setAccess(ctx.getSource().getPlayerOrException(),
                                        GameProfileArgument.getGameProfiles(ctx, "player"), false))))
                .then(Commands.literal("access").executes(ctx -> {
                    ServerPlayer p = ctx.getSource().getPlayerOrException();
                    CompoundTag list = CourtData.get(p.getServer()).access.getCompound(p.getStringUUID());
                    String names = list.getAllKeys().stream().map(list::getString).collect(Collectors.joining(", "));
                    Court.say(p, "Вашей собственностью могут пользоваться: " + (names.isEmpty() ? "никто" : names));
                    return 1;
                }))
                .then(Commands.literal("kodeks").executes(ctx -> {
                    ServerPlayer p = ctx.getSource().getPlayerOrException();
                    Law.ALL.forEach((id, law) -> Court.say(p, "§6ст. " + Law.number(id) + "§f " + law.name() + ": "
                            + (law.fine() > 0 ? "штраф до " + law.fine() + " ₽ или " : "")
                            + "лишение свободы до " + (law.max() % 1 == 0 ? String.valueOf((int) law.max()) : String.valueOf(law.max())) + " лет"));
                    return 1;
                }))
                .then(Commands.literal("delo").executes(ctx -> {
                    ServerPlayer p = ctx.getSource().getPlayerOrException();
                    String list = Court.record(p).stream().map(Law::number).collect(Collectors.joining(", "));
                    Court.say(p, "Судимости (статьи): " + (list.isEmpty() ? "нет" : list));
                    return 1;
                })));
    }

    private int setAccess(ServerPlayer owner, Collection<GameProfile> targets, boolean allow) {
        CourtData data = CourtData.get(owner.getServer());
        String ownerId = owner.getStringUUID();
        CompoundTag list = data.access.getCompound(ownerId);
        int changed = 0;
        for (GameProfile target : targets) {
            if (target.getId().equals(owner.getUUID())) continue;
            if (allow) list.putString(target.getId().toString(), target.getName());
            else list.remove(target.getId().toString());
            changed++;

            Court.say(owner, allow
                    ? "§a" + target.getName() + " теперь может пользоваться вашей собственностью."
                    : "§c" + target.getName() + " больше не может пользоваться вашей собственностью.");
            ServerPlayer other = owner.getServer().getPlayerList().getPlayer(target.getId());
            if (other != null) Court.say(other, "§e" + owner.getGameProfile().getName()
                    + (allow ? " разрешил" : " запретил") + " вам пользоваться своей собственностью.");
        }
        data.access.put(ownerId, list);
        data.setDirty();
        return changed;
    }

    // ---------- Вред людям ----------
    private void onHurt(LivingDamageEvent.Post e) {
        LivingEntity v = e.getEntity();
        Entity a = e.getSource().getEntity();
        if (v.level().isClientSide() || a == null || a == v || !isPerson(v) || !isPerson(a)) return;
        // Моб напал на игрока: запоминаем, чтобы игрок мог обороняться
        if (!(a instanceof ServerPlayer player)) {
            attacks.put(new Pair(a.getUUID(), v.getUUID()), tick);
            return;
        }
        if (since(attacks.get(new Pair(v.getUUID(), a.getUUID()))) < 400) return; // необходимая оборона, ст. 37
        Pair key = new Pair(player.getUUID(), v.getUUID());
        attacks.put(key, tick);
        Case c = cases.computeIfAbsent(key, k -> new Case());
        c.total += e.getNewDamage();
        c.due = tick + 200;
    }

    // ---------- Убийства и животные ----------
    private void onDeath(LivingDeathEvent e) {
        LivingEntity v = e.getEntity();
        if (v.level().isClientSide() || !(e.getSource().getEntity() instanceof ServerPlayer a) || a == v) return;
        UUID id = a.getUUID();
        if (isPerson(v)) {
            Pair key = new Pair(id, v.getUUID());
            boolean had = cases.containsKey(key);
            if (!had && since(attacks.get(new Pair(v.getUUID(), id))) < 400) return;
            cases.remove(key);
            judge(a, since(lastKill.get(id)) < 1200 ? "105_2" : "105");
            lastKill.put(id, tick);
            return;
        }
        switch (path(v)) {
            case "wolf", "cat", "parrot", "ocelot", "dolphin", "horse" -> judge(a, "245");
            case "cod", "salmon", "tropical_fish", "pufferfish", "squid", "turtle" -> {
                int n = catches.getOrDefault(id, 0) + 1;
                catches.put(id, n % 10);
                if (n == 10) judge(a, "256");
            }
            case "panda", "polar_bear" -> judge(a, "258");
            default -> {}
        }
    }

    // ---------- Имущество и лес ----------
    private void onPlace(BlockEvent.EntityPlaceEvent e) {
        if (!(e.getEntity() instanceof ServerPlayer p) || !(e.getLevel() instanceof ServerLevel level)) return;
        CourtData data = CourtData.get(level.getServer());
        data.owners.putString(posKey(level, e.getPos()), p.getStringUUID());
        data.setDirty();
    }

    private void onBreak(BlockEvent.BreakEvent e) {
        if (!(e.getPlayer() instanceof ServerPlayer p) || !(e.getLevel() instanceof ServerLevel level)) return;
        if (Court.jailed(p)) {
            e.setCanceled(true);
            return;
        }
        BlockState state = e.getState();
        BlockPos pos = e.getPos();
        CourtData data = CourtData.get(level.getServer());
        String key = posKey(level, pos);
        String owner = data.owners.getString(key);
        data.owners.remove(key);

        // Двери и кровати занимают два блока, а владелец записан у одного
        BlockPos other = null;
        if (state.getBlock() instanceof DoorBlock) {
            other = level.getBlockState(pos.below()).is(state.getBlock()) ? pos.below() : pos.above();
        } else if (state.getBlock() instanceof BedBlock) {
            other = pos.relative(BedBlock.getConnectedDirection(state));
        }
        if (other != null) {
            if (owner.isEmpty()) owner = data.owners.getString(posKey(level, other));
            data.owners.remove(posKey(level, other));
        }
        data.setDirty();

        boolean mine = !owner.isEmpty() && data.allowed(owner, p.getStringUUID());
        String type = BuiltInRegistries.BLOCK.getKey(state.getBlock()).getPath();
        if (state.is(Blocks.BELL) && !mine) {
            judge(p, "243");
        } else if (!owner.isEmpty()) {
            if (!mine) judge(p, "167");
        } else if ((type.endsWith("_log") || type.endsWith("_stem"))
                && !type.contains("mushroom") && !type.contains("melon") && !type.contains("pumpkin")) {
            int n = logs.getOrDefault(p.getUUID(), 0) + 1;
            logs.put(p.getUUID(), n % 15);
            if (n == 15) judge(p, "260");
        } else if ((type.contains("glass") || type.contains("_door") || type.endsWith("_bed") || type.contains("bookshelf"))
                && nearVillager(level, pos)) {
            judge(p, "167");
        }
    }

    // ---------- Сундуки и тротил ----------
    private void onUseItem(PlayerInteractEvent.RightClickItem e) {
        if (e.getEntity() instanceof ServerPlayer p && Court.jailed(p)) {
            e.setCancellationResult(InteractionResult.FAIL);
            e.setCanceled(true);
        }
    }

    private void onUseBlock(PlayerInteractEvent.RightClickBlock e) {
        if (!(e.getEntity() instanceof ServerPlayer p) || !(e.getLevel() instanceof ServerLevel level)) return;
        if (Court.jailed(p)) {
            e.setCancellationResult(InteractionResult.FAIL);
            e.setCanceled(true);
            return;
        }
        BlockPos pos = e.getPos();
        Block block = level.getBlockState(pos).getBlock();

        if (block == Blocks.TNT) {
            var stack = e.getItemStack();
            if ((stack.is(Items.FLINT_AND_STEEL) || stack.is(Items.FIRE_CHARGE))
                    && nearVillager(level, p.blockPosition())) {
                judge(p, "167_2");
            }
            return;
        }

        if (!(block instanceof ChestBlock || block instanceof BarrelBlock) || watching.containsKey(p.getUUID())) return;
        CourtData data = CourtData.get(level.getServer());
        List<BlockPos> halves = new ArrayList<>();
        halves.add(pos);
        BlockState state = level.getBlockState(pos);
        if (block instanceof ChestBlock && state.getValue(ChestBlock.TYPE) != ChestType.SINGLE) {
            halves.add(pos.relative(ChestBlock.getConnectedDirection(state)));
        }
        List<String> owners = halves.stream().map(h -> data.owners.getString(posKey(level, h)))
                .filter(o -> !o.isEmpty()).toList();
        // Чужой — владелец хотя бы одной половины, не давший разрешения
        Set<String> strangers = owners.stream().filter(o -> !data.allowed(o, p.getStringUUID()))
                .collect(Collectors.toSet());
        if (strangers.isEmpty() && (!owners.isEmpty() || !nearVillager(level, pos))) return;
        if (level.getBlockEntity(pos) instanceof RandomizableContainer loot) loot.unpackLootTable(p);
        Container box = HopperBlockEntity.getContainerAt(level, pos);
        if (box == null) return;

        // Открытое хищение: хозяин или житель видит кражу
        boolean seen = level.getServer().getPlayerList().getPlayers().stream().anyMatch(o ->
                strangers.contains(o.getStringUUID()) && o.serverLevel() == level
                        && Math.hypot(o.getX() - pos.getX(), o.getZ() - pos.getZ()) < 12)
                || !level.getEntitiesOfClass(Villager.class, new AABB(pos).inflate(5),
                        v -> v.blockPosition().closerThan(pos, 5)).isEmpty();
        watching.put(p.getUUID(), new Watch(p.getUUID(), level.dimension(), pos.immutable(), count(box), seen));
    }

    private static int count(Container c) {
        int n = 0;
        for (int i = 0; i < c.getContainerSize(); i++) n += c.getItem(i).getCount();
        return n;
    }

    private void checkThefts(MinecraftServer server) {
        for (Watch w : List.copyOf(watching.values())) {
            ServerPlayer p = server.getPlayerList().getPlayer(w.player());
            boolean far = p == null || p.serverLevel().dimension() != w.dim()
                    || Math.hypot(p.getX() - w.pos().getX(), p.getZ() - w.pos().getZ()) > 6;
            if (!far) continue;
            watching.remove(w.player());
            ServerLevel level = server.getLevel(w.dim());
            if (p == null || level == null) continue;
            Container now = HopperBlockEntity.getContainerAt(level, w.pos());
            if (now == null || count(now) >= w.before()) continue;
            boolean violent = attacks.entrySet().stream()
                    .anyMatch(a -> a.getKey().attacker().equals(w.player()) && since(a.getValue()) < 600);
            judge(p, violent ? "162" : w.seen() ? "161" : "158");
        }
    }
}
