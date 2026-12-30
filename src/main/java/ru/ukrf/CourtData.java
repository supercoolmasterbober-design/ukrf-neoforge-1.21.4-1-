package ru.ukrf;

import net.minecraft.core.HolderLookup;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.server.MinecraftServer;
import net.minecraft.world.level.saveddata.SavedData;

/** Всё, что переживает перезапуск: судимости, сроки, владельцы блоков. */
public class CourtData extends SavedData {
    final CompoundTag records; // uuid -> "105,158,..."
    final CompoundTag jails;   // uuid -> данные срока
    final CompoundTag access;  // uuid хозяина -> { uuid допущенного: ник }
    final CompoundTag owners;  // измерение:x,y,z -> uuid

    private CourtData(CompoundTag tag) {
        records = tag.getCompound("records");
        jails = tag.getCompound("jails");
        owners = tag.getCompound("owners");
        access = tag.getCompound("access");
    }

    static CourtData get(MinecraftServer server) {
        return server.overworld().getDataStorage().computeIfAbsent(
                new SavedData.Factory<>(
                        () -> new CourtData(new CompoundTag()),
                        (tag, registries) -> new CourtData(tag),
                        null),
                "ukrf");
    }

    /** Может ли user пользоваться собственностью owner. */
    boolean allowed(String owner, String user) {
        return owner.equals(user) || access.getCompound(owner).contains(user);
    }

    @Override
    public CompoundTag save(CompoundTag tag, HolderLookup.Provider registries) {
        tag.put("records", records);
        tag.put("jails", jails);
        tag.put("owners", owners);
        tag.put("access", access);
        return tag;
    }
}
