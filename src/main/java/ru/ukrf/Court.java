package ru.ukrf;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Set;

import net.minecraft.core.BlockPos;
import net.minecraft.core.registries.Registries;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.network.chat.Component;
import net.minecraft.resources.ResourceKey;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.effect.MobEffectInstance;
import net.minecraft.world.effect.MobEffects;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.level.GameType;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.Blocks;

/** Суд, штрафы и тюрьма. */
final class Court {
    private static final int YEAR = 60;   // секунд игры в одном «году» срока
    private static final int RUB = 10000; // рублей в одном изумруде
    static final BlockPos CELL = new BlockPos(30000, 200, 30000);

    static void say(ServerPlayer p, String text) {
        p.sendSystemMessage(Component.literal(text));
    }

    static boolean jailed(ServerPlayer p) {
        return CourtData.get(p.getServer()).jails.contains(p.getStringUUID());
    }

    static List<String> record(ServerPlayer p) {
        String raw = CourtData.get(p.getServer()).records.getString(p.getStringUUID());
        return raw.isEmpty() ? new ArrayList<>() : new ArrayList<>(Arrays.asList(raw.split(",")));
    }

    private static boolean takeEmeralds(ServerPlayer p, int need) {
        var inv = p.getInventory();
        int have = 0;
        for (int i = 0; i < inv.getContainerSize(); i++) {
            if (inv.getItem(i).is(Items.EMERALD)) have += inv.getItem(i).getCount();
        }
        if (have < need) return false;
        for (int i = 0; i < inv.getContainerSize() && need > 0; i++) {
            ItemStack stack = inv.getItem(i);
            if (!stack.is(Items.EMERALD)) continue;
            int n = Math.min(stack.getCount(), need);
            stack.shrink(n);
            need -= n;
        }
        inv.setChanged();
        return true;
    }

    static void judge(ServerPlayer p, String article) {
        Law law = Law.ALL.get(article);
        CourtData data = CourtData.get(p.getServer());
        List<String> record = record(p);
        boolean repeat = !record.isEmpty();
        record.add(article);
        if (record.size() > 30) record = record.subList(record.size() - 30, record.size());
        data.records.putString(p.getStringUUID(), String.join(",", record));
        data.setDirty();

        p.getServer().getPlayerList().broadcastSystemMessage(Component.literal(
                "§6[Суд] §f" + p.getGameProfile().getName() + ": ст. " + Law.number(article)
                        + " УК РФ — " + law.name()), false);

        if (law.fine() > 0 && !repeat) {
            int cost = (law.fine() + RUB - 1) / RUB;
            if (takeEmeralds(p, cost)) {
                say(p, "§eПриговор: штраф " + law.fine() + " ₽ (" + cost + " изумр.)");
                return;
            }
            say(p, "§cНечем платить штраф — назначено лишение свободы.");
        }
        double low = repeat ? (law.min() + law.max()) / 2 : law.min();
        double years = Math.round((low + Math.random() * (law.max() - low)) * 10) / 10.0;
        imprison(p, years);
    }

    private static void imprison(ServerPlayer p, double years) {
        CourtData data = CourtData.get(p.getServer());
        String id = p.getStringUUID();
        CompoundTag jail;
        if (data.jails.contains(id)) {
            jail = data.jails.getCompound(id);
        } else {
            jail = new CompoundTag();
            jail.putString("mode", p.gameMode.getGameModeForPlayer().getName());
            jail.putString("dim", p.serverLevel().dimension().location().toString());
            jail.putDouble("x", p.getX());
            jail.putDouble("y", p.getY());
            jail.putDouble("z", p.getZ());
        }
        jail.putInt("left", jail.getInt("left") + (int) Math.ceil(years * YEAR));
        data.jails.put(id, jail);
        data.setDirty();
        say(p, "§cПриговор: лишение свободы, лет: " + years);
        toCell(p);
    }

    /** Камера из бедрока с морским фонарём; чанк всегда загружен. */
    static void buildCell(MinecraftServer server) {
        ServerLevel level = server.overworld();
        level.setChunkForced(CELL.getX() >> 4, CELL.getZ() >> 4, true);
        for (int dx = -3; dx <= 3; dx++) {
            for (int dy = 0; dy <= 4; dy++) {
                for (int dz = -3; dz <= 3; dz++) {
                    boolean wall = Math.abs(dx) == 3 || Math.abs(dz) == 3 || dy == 0 || dy == 4;
                    var block = dx == 0 && dz == 0 && dy == 4 ? Blocks.SEA_LANTERN
                            : wall ? Blocks.BEDROCK : Blocks.AIR;
                    level.setBlock(CELL.offset(dx, dy, dz), block.defaultBlockState(), 3);
                }
            }
        }
    }

    static void toCell(ServerPlayer p) {
        buildCell(p.getServer());
        p.stopRiding();
        p.closeContainer();
        p.addEffect(new MobEffectInstance(MobEffects.DAMAGE_RESISTANCE, 200, 4, false, false));
        p.teleportTo(p.getServer().overworld(), CELL.getX() + 0.5, CELL.getY() + 1, CELL.getZ() + 0.5,
                Set.of(), p.getYRot(), p.getXRot(), true);
        p.fallDistance = 0;
        p.setGameMode(GameType.ADVENTURE);
    }

    private static void release(ServerPlayer p) {
        CourtData data = CourtData.get(p.getServer());
        CompoundTag jail = data.jails.getCompound(p.getStringUUID());
        data.jails.remove(p.getStringUUID());
        data.setDirty();
        ResourceKey<Level> key = ResourceKey.create(Registries.DIMENSION, ResourceLocation.parse(jail.getString("dim")));
        ServerLevel level = p.getServer().getLevel(key);
        if (level == null) level = p.getServer().overworld();
        p.teleportTo(level, jail.getDouble("x"), jail.getDouble("y"), jail.getDouble("z"),
                Set.of(), p.getYRot(), p.getXRot(), true);
        p.fallDistance = 0;
        p.setGameMode(GameType.byName(jail.getString("mode"), GameType.SURVIVAL));
        say(p, "§aСрок отбыт. Вы свободны.");
    }

    /** Раз в секунду: отсчёт срока и возврат в камеру. */
    static void serveSecond(ServerPlayer p) {
        if (!p.isAlive() || !jailed(p)) return;
        CourtData data = CourtData.get(p.getServer());
        CompoundTag jail = data.jails.getCompound(p.getStringUUID());
        int left = jail.getInt("left") - 1;
        jail.putInt("left", left);
        data.setDirty();
        if (left <= 0) {
            release(p);
            return;
        }
        p.displayClientMessage(Component.literal("§cОсталось сидеть: " + left + " сек."), true);
        if (p.serverLevel().dimension() != Level.OVERWORLD
                || Math.abs(p.getX() - CELL.getX()) > 4
                || Math.abs(p.getZ() - CELL.getZ()) > 4
                || Math.abs(p.getY() - CELL.getY() - 2) > 3) {
            toCell(p);
        }
    }
}
