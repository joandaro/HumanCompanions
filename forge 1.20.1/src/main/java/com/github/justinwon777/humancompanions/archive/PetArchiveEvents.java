package com.github.justinwon777.humancompanions.archive;

import com.github.justinwon777.humancompanions.HumanCompanions;
import net.minecraft.commands.Commands;
import net.minecraft.commands.SharedSuggestionProvider;
import net.minecraft.commands.arguments.UuidArgument;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.level.Level;
import net.minecraftforge.event.RegisterCommandsEvent;
import net.minecraftforge.event.TickEvent;
import net.minecraftforge.event.entity.EntityJoinLevelEvent;
import net.minecraftforge.event.entity.EntityLeaveLevelEvent;
import net.minecraftforge.event.level.LevelEvent;
import net.minecraftforge.event.server.ServerStartedEvent;
import net.minecraftforge.event.server.ServerStoppedEvent;
import net.minecraftforge.event.server.ServerStoppingEvent;
import net.minecraftforge.eventbus.api.EventPriority;
import net.minecraftforge.eventbus.api.SubscribeEvent;
import net.minecraftforge.fml.common.Mod;

@Mod.EventBusSubscriber(modid = HumanCompanions.MOD_ID, bus = Mod.EventBusSubscriber.Bus.FORGE)
public final class PetArchiveEvents {
    private PetArchiveEvents() {
    }

    @SubscribeEvent
    public static void commands(RegisterCommandsEvent event) {
        event.getDispatcher().register(Commands.literal("humancompanions")
                .then(Commands.literal("recover").requires(source -> source.hasPermission(2))
                        .then(Commands.argument("uuid", UuidArgument.uuid())
                                .suggests((context, builder) -> {
                                    ServerPlayer player = context.getSource().getPlayer();
                                    return SharedSuggestionProvider.suggest(
                                            PetRecovery.get(context.getSource().getServer()).suggestions(
                                                    player == null ? null : player.getUUID()),
                                            builder, entry -> entry.uuid().toString(), PetArchiveData.Entry::tooltip);
                                })
                                .executes(context -> PetRecovery.get(context.getSource().getServer()).recover(
                                        context.getSource(), UuidArgument.getUuid(context, "uuid"),
                                        context.getSource().getPlayerOrException())))));
    }

    @SubscribeEvent
    public static void started(ServerStartedEvent event) {
        PetRecovery.get(event.getServer());
    }

    @SubscribeEvent
    public static void saved(LevelEvent.Save event) {
        if (event.getLevel() instanceof ServerLevel level && level.dimension().equals(Level.OVERWORLD)) {
            PetRecovery.get(level.getServer()).worldSaved();
        }
    }

    @SubscribeEvent(priority = EventPriority.HIGHEST)
    public static void rejectOldCopy(EntityJoinLevelEvent event) {
        if (event.getLevel() instanceof ServerLevel level && level.getServer().overworld() != null
                && PetRecovery.get(level.getServer()).isRetired(event.getEntity())) {
            event.setCanceled(true);
            event.getEntity().discard();
        }
    }

    @SubscribeEvent(priority = EventPriority.LOWEST)
    public static void joined(EntityJoinLevelEvent event) {
        if (event.getLevel() instanceof ServerLevel level && level.getServer().overworld() != null) {
            PetRecovery.get(level.getServer()).joined(event.getEntity());
        }
    }

    @SubscribeEvent
    public static void left(EntityLeaveLevelEvent event) {
        if (event.getLevel() instanceof ServerLevel level && level.getServer().overworld() != null) {
            PetRecovery.get(level.getServer()).leaving(event.getEntity());
        }
    }

    @SubscribeEvent
    public static void tick(TickEvent.ServerTickEvent event) {
        if (event.phase == TickEvent.Phase.END && event.getServer().overworld() != null) {
            PetRecovery.get(event.getServer()).tick();
        }
    }

    @SubscribeEvent
    public static void stopping(ServerStoppingEvent event) {
        PetRecovery.get(event.getServer()).stopping();
    }

    @SubscribeEvent
    public static void stopped(ServerStoppedEvent event) {
        PetRecovery.stopped(event.getServer());
    }
}
