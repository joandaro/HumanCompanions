package com.github.justinwon777.humancompanions.archive;

import com.github.justinwon777.humancompanions.entity.AbstractHumanCompanionEntity;
import net.minecraft.commands.CommandSourceStack;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.network.chat.Component;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.EntityType;
import net.minecraft.world.entity.EquipmentSlot;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.entity.Mob;
import net.minecraft.world.entity.OwnableEntity;
import net.minecraft.world.entity.TamableAnimal;
import net.minecraft.world.entity.animal.Cat;
import net.minecraft.world.entity.animal.horse.AbstractHorse;
import net.minecraft.world.entity.monster.CrossbowAttackMob;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.phys.Vec3;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.lang.ref.WeakReference;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

/** Save loaded pets; recover without loading chunks, searching region files or background IO. */
public final class PetRecovery {
    private static final Logger LOGGER = LoggerFactory.getLogger(PetRecovery.class);
    private static final Map<MinecraftServer, PetRecovery> SERVICES = new IdentityHashMap<>();
    private final MinecraftServer server;
    private final PetArchiveData data;
    private final Map<UUID, WeakReference<Entity>> live = new HashMap<>();
    private final List<WeakReference<Entity>> joining = new ArrayList<>();
    private final Map<UUID, PendingHeal> finishHealing = new HashMap<>();
    private final Set<UUID> recovering = new HashSet<>();
    private boolean closing;

    private PetRecovery(MinecraftServer server) {
        this.server = server;
        this.data = PetArchiveData.get(server);
    }

    public static PetRecovery get(MinecraftServer server) {
        return SERVICES.computeIfAbsent(server, PetRecovery::new);
    }

    public static void stopped(MinecraftServer server) {
        SERVICES.remove(server);
    }

    public static boolean isTamedPet(Entity entity) {
        if (!(entity instanceof LivingEntity) || entity instanceof Player) {
            return false;
        }
        if (entity instanceof TamableAnimal pet) {
            return pet.isTame();
        }
        if (entity instanceof AbstractHorse horse) {
            return horse.isTamed() && horse.getOwnerUUID() != null;
        }
        return entity instanceof OwnableEntity owned && owned.getOwnerUUID() != null;
    }

    public boolean isRetired(Entity entity) {
        PetArchiveData.Entry entry = data.get(entity.getUUID());
        return data.isAvailable() && entity instanceof LivingEntity && !(entity instanceof Player)
                && entry != null && generation(entity) < entry.generation();
    }

    private static long generation(Entity entity) {
        return Math.max(0L, entity.getPersistentData().getLong(PetArchiveData.GENERATION_KEY));
    }

    public List<PetArchiveData.Entry> suggestions(UUID owner) {
        return data.entriesForOwner(owner).toList();
    }

    /** Defer bookkeeping until the join event's cancellation and actual registration have finished. */
    public void joined(Entity entity) {
        if (!closing && potentialPet(entity) && !recovering.contains(entity.getUUID())) {
            joining.add(new WeakReference<>(entity));
        }
    }

    private static boolean potentialPet(Entity entity) {
        return entity instanceof TamableAnimal || entity instanceof AbstractHorse
                || entity instanceof LivingEntity && !(entity instanceof Player) && entity instanceof OwnableEntity;
    }

    public void tick() {
        if (closing) {
            return;
        }
        List<WeakReference<Entity>> pending = new ArrayList<>(joining);
        joining.clear();
        for (WeakReference<Entity> reference : pending) {
            Entity entity = reference.get();
            if (entity != null && !entity.isRemoved() && isRetired(entity)) {
                entity.discard();
                continue;
            }
            if (entity != null && !entity.isRemoved() && entity.level() instanceof ServerLevel level
                    && level.getEntity(entity.getUUID()) == entity && !isRetired(entity)) {
                live.put(entity.getUUID(), reference);
            }
        }
        // Equipment/capability attribute modifiers may settle on the first living tick.
        for (Map.Entry<UUID, PendingHeal> entry : new ArrayList<>(finishHealing.entrySet())) {
            PendingHeal pendingHeal = entry.getValue();
            if (server.getTickCount() == pendingHeal.queuedAt()) {
                continue;
            }
            finishHealing.remove(entry.getKey(), pendingHeal);
            LivingEntity pet = pendingHeal.pet().get();
            if (pet != null && !pet.isRemoved() && pet.getHealth() > 0 && !isRetired(pet)) {
                pet.setHealth(pet.getMaxHealth());
                remember(pet, false);
            }
        }
    }

    /** Tracking ends before normal unload completes, while the entity's capability data is still available. */
    public void leaving(Entity entity) {
        if (!potentialPet(entity)) {
            return;
        }
        if (!recovering.contains(entity.getUUID())) {
            Entity.RemovalReason reason = entity.getRemovalReason();
            if (reason == null || reason == Entity.RemovalReason.UNLOADED_TO_CHUNK) {
                remember(entity, true);
            }
        }
        WeakReference<Entity> previous = live.get(entity.getUUID());
        if (entity.isRemoved()) {
            if (previous != null && previous.get() == entity) {
                live.remove(entity.getUUID());
            }
        } else if (!isRetired(entity)) {
            // Hidden sections can still be resident in memory; do not force-load their chunks later.
            live.put(entity.getUUID(), new WeakReference<>(entity));
        }
    }

    /** Called once during a normal overworld save; includes every currently loaded dimension. */
    public void worldSaved() {
        if (!data.isAvailable()) {
            return;
        }
        Set<Entity> captured = java.util.Collections.newSetFromMap(new IdentityHashMap<>());
        List<Entity> retired = new ArrayList<>();
        for (ServerLevel level : server.getAllLevels()) {
            for (Entity entity : level.getAllEntities()) {
                if (potentialPet(entity) && !entity.isRemoved()) {
                    if (isRetired(entity)) {
                        retired.add(entity);
                        continue;
                    }
                    live.put(entity.getUUID(), new WeakReference<>(entity));
                    remember(entity, false);
                    captured.add(entity);
                }
            }
        }
        for (Map.Entry<UUID, WeakReference<Entity>> entry : new ArrayList<>(live.entrySet())) {
            Entity entity = entry.getValue().get();
            if (entity == null || entity.isRemoved()) {
                live.remove(entry.getKey(), entry.getValue());
            } else if (isRetired(entity)) {
                live.remove(entry.getKey(), entry.getValue());
                retired.add(entity);
            } else if (!captured.contains(entity)) {
                remember(entity, false);
            }
        }
        for (Entity entity : retired) {
            entity.discard();
        }
        flush();
    }

    public void stopping() {
        worldSaved();
        closing = true;
        joining.clear();
        finishHealing.clear();
    }

    private void flush() {
        if (data.isDirty()) {
            try {
                data.saveNow(server);
            } catch (IOException exception) {
                LOGGER.error("Could not save automatic pet archive; keeping it dirty for retry", exception);
            }
        }
    }

    private PetArchiveData.Entry record(Entity entity) {
        CompoundTag saved = entity.saveWithoutId(new CompoundTag());
        saved.putString("id", BuiltInRegistries.ENTITY_TYPE.getKey(entity.getType()).toString());
        saved.remove("Passengers");
        CompoundTag forge = saved.getCompound("ForgeData");
        forge.putLong(PetArchiveData.GENERATION_KEY, generation(entity));
        saved.put("ForgeData", forge);
        return new PetArchiveData.Entry(entity.getUUID(), saved, generation(entity),
                System.currentTimeMillis(), entity.level().dimension().location().toString(),
                entity instanceof OwnableEntity owned ? owned.getOwnerUUID() : null);
    }

    private void remember(Entity entity, boolean unloading) {
        if (!data.isAvailable() || recovering.contains(entity.getUUID()) || !isTamedPet(entity)
                || !(((LivingEntity) entity).getHealth() > 0) || isRetired(entity)
                || entity.isRemoved() && !(unloading && entity.getRemovalReason() == Entity.RemovalReason.UNLOADED_TO_CHUNK)) {
            return;
        }
        try {
            data.putLatest(record(entity));
        } catch (RuntimeException exception) {
            LOGGER.error("Could not archive pet {}; keeping its previous record", entity.getUUID(), exception);
        }
    }

    private Entity findInMemory(UUID uuid) {
        for (ServerLevel level : server.getAllLevels()) {
            Entity entity = level.getEntity(uuid);
            if (entity != null && !entity.isRemoved()) {
                if (isRetired(entity)) {
                    entity.discard();
                } else {
                    return entity;
                }
            }
        }
        WeakReference<Entity> reference = live.get(uuid);
        Entity entity = reference == null ? null : reference.get();
        if (entity != null && !entity.isRemoved() && !isRetired(entity)) {
            return entity;
        }
        live.remove(uuid);
        return null;
    }

    public int recover(CommandSourceStack source, UUID uuid, ServerPlayer player) {
        if (closing) {
            source.sendFailure(Component.translatable("commands.humancompanions.recover.server_stopping"));
            return 0;
        }
        if (!source.hasPermission(2)) {
            source.sendFailure(Component.translatable("commands.humancompanions.recover.permission"));
            return 0;
        }
        if (!recovering.add(uuid)) {
            source.sendFailure(Component.translatable("commands.humancompanions.recover.already_recovering"));
            return 0;
        }
        try {
            Entity existing = findInMemory(uuid);
            if (existing != null && isTamedPet(existing) && ((LivingEntity) existing).getHealth() > 0) {
                return teleportExisting(source, existing, player);
            }
            if (existing != null && (!(existing instanceof LivingEntity living) || living.getHealth() > 0)) {
                source.sendFailure(Component.translatable("commands.humancompanions.recover.not_pet"));
                return 0;
            }
            if (!data.isAvailable()) {
                source.sendFailure(Component.translatable("commands.humancompanions.recover.archive_unavailable"));
                return 0;
            }
            PetArchiveData.Entry archived = data.get(uuid);
            if (archived == null) {
                source.sendFailure(Component.translatable("commands.humancompanions.recover.no_archive"));
                return 0;
            }
            if (existing != null) {
                existing.discard(); // A dying body must not occupy the UUID during resurrection.
            }
            return regenerate(source, uuid, player, archived);
        } catch (RuntimeException exception) {
            LOGGER.error("Pet recovery failed for {}", uuid, exception);
            source.sendFailure(Component.translatable("commands.humancompanions.recover.failed"));
            return 0;
        } finally {
            recovering.remove(uuid);
        }
    }

    private int teleportExisting(CommandSourceStack source, Entity entity, ServerPlayer player) {
        UUID uuid = entity.getUUID();
        entity.stopRiding();
        entity.ejectPassengers();
        // Waking can move an entity beside its bed; do this in the original level before teleporting.
        if (entity instanceof LivingEntity living && living.isSleeping()) {
            living.stopSleeping();
        }
        if (!entity.teleportTo(player.serverLevel(), player.getX(), player.getY(), player.getZ(),
                Set.of(), player.getYRot(), player.getXRot())) {
            source.sendFailure(Component.translatable("commands.humancompanions.recover.teleport_rejected"));
            return 0;
        }
        Entity moved = findInMemory(uuid);
        if (!(moved instanceof LivingEntity living)) {
            source.sendFailure(Component.translatable("commands.humancompanions.recover.teleport_missing"));
            return 0;
        }
        resetForRecall(living);
        live.put(uuid, new WeakReference<>(moved));
        finishHealing.put(uuid, new PendingHeal(new WeakReference<>(living), server.getTickCount()));
        if (data.isAvailable()) {
            data.putLatest(record(moved));
            flush();
        }
        source.sendSuccess(() -> Component.translatable("commands.humancompanions.recover.teleported", uuid.toString()), false);
        return 1;
    }

    private int regenerate(CommandSourceStack source, UUID uuid, ServerPlayer player, PetArchiveData.Entry archived) {
        Entity candidate = null;
        boolean committed = false;
        try {
            CompoundTag saved = archived.copyEntity();
            saved.remove("Passengers");
            saved.remove("SleepingX");
            saved.remove("SleepingY");
            saved.remove("SleepingZ");
            candidate = EntityType.loadEntityRecursive(saved, player.serverLevel(), entity -> {
                entity.moveTo(player.getX(), player.getY(), player.getZ(), player.getYRot(), player.getXRot());
                return entity;
            });
            if (!(candidate instanceof LivingEntity living) || !uuid.equals(candidate.getUUID()) || !isTamedPet(candidate)) {
                source.sendFailure(Component.translatable("commands.humancompanions.recover.invalid_archive_entity"));
                return 0;
            }
            long next = Math.addExact(archived.generation(), 1L);
            candidate.getPersistentData().putLong(PetArchiveData.GENERATION_KEY, next);
            resetForRecall(living);
            if (!player.serverLevel().addFreshEntity(candidate)) {
                source.sendFailure(Component.translatable("commands.humancompanions.recover.spawn_rejected"));
                return 0;
            }
            if (candidate.isRemoved() || candidate.level() != player.serverLevel()
                    || player.serverLevel().getEntity(uuid) != candidate) {
                source.sendFailure(Component.translatable("commands.humancompanions.recover.spawn_missing"));
                return 0;
            }
            resetForRecall(living);
            candidate.moveTo(player.getX(), player.getY(), player.getZ(), player.getYRot(), player.getXRot());
            PetArchiveData.Entry replacement = record(candidate);
            data.commitReplacement(PetArchiveData.file(server), replacement);
            committed = true;
            live.put(uuid, new WeakReference<>(candidate));
            finishHealing.put(uuid, new PendingHeal(new WeakReference<>(living), server.getTickCount()));
            discardRetiredLoadedCopies(uuid, candidate);
            source.sendSuccess(() -> Component.translatable("commands.humancompanions.recover.regenerated", uuid.toString()), false);
            return 1;
        } catch (IOException | RuntimeException exception) {
            LOGGER.error("Could not regenerate pet {} (committed={})", uuid, committed, exception);
            source.sendFailure(Component.translatable(committed
                    ? "commands.humancompanions.recover.post_recovery_failed"
                    : "commands.humancompanions.recover.regeneration_failed"));
            return committed ? 1 : 0;
        } finally {
            if (!committed && candidate != null) {
                candidate.discard();
            }
        }
    }

    private void discardRetiredLoadedCopies(UUID uuid, Entity keep) {
        for (ServerLevel level : server.getAllLevels()) {
            Entity entity = level.getEntity(uuid);
            if (entity != null && entity != keep && isRetired(entity)) {
                entity.discard();
            }
        }
    }

    private record PendingHeal(WeakReference<LivingEntity> pet, int queuedAt) {
    }

    public static void resetForRecall(LivingEntity pet) {
        boolean wasEating = pet instanceof AbstractHumanCompanionEntity companion && companion.isEating();
        pet.stopRiding();
        pet.ejectPassengers();
        pet.stopUsingItem();
        if (pet.isSleeping()) {
            pet.stopSleeping();
        }
        pet.removeAllEffects();
        pet.setAbsorptionAmount(0);
        pet.clearFire();
        pet.setTicksFrozen(0);
        pet.setAirSupply(pet.getMaxAirSupply());
        pet.setDeltaMovement(Vec3.ZERO);
        pet.fallDistance = 0;
        pet.hurtTime = 0;
        pet.deathTime = 0;
        pet.invulnerableTime = 0;
        pet.setLastHurtByMob(null);
        pet.setLastHurtByPlayer(null);
        pet.setLastHurtMob(null);
        if (pet instanceof Mob mob) {
            mob.getNavigation().stop();
            mob.setTarget(null);
            mob.setAggressive(false);
        }
        if (pet instanceof TamableAnimal tamable) {
            tamable.setOrderedToSit(false);
            tamable.setInSittingPose(false);
        }
        if (pet instanceof Cat cat) {
            cat.setLying(false);
            cat.setRelaxStateOne(false);
        }
        if (pet instanceof CrossbowAttackMob crossbow) {
            crossbow.setChargingCrossbow(false);
        }
        if (pet instanceof AbstractHumanCompanionEntity companion) {
            if (wasEating) {
                companion.setItemSlot(EquipmentSlot.OFFHAND, ItemStack.EMPTY);
            }
            companion.setEating(false);
            companion.setAlert(false);
            companion.removeAlertGoals();
            companion.setHunting(false);
            companion.removeHuntingGoals();
            companion.setPatrolling(false);
            companion.setGuarding(false);
            companion.setStationery(false);
            companion.setPatrolPos(null);
            companion.setFollowing(true);
        }
        pet.setHealth(pet.getMaxHealth());
    }
}
