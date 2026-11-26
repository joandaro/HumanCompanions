package com.github.justinwon777.humancompanions.archive;

import net.minecraft.SharedConstants;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.ListTag;
import net.minecraft.nbt.NbtIo;
import net.minecraft.nbt.Tag;
import net.minecraft.network.chat.Component;
import net.minecraft.server.MinecraftServer;
import net.minecraft.world.entity.EntityType;
import net.minecraft.world.level.saveddata.SavedData;
import net.minecraft.world.level.storage.LevelResource;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.File;
import java.io.IOException;
import java.nio.channels.FileChannel;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.UUID;
import java.util.stream.Stream;

/** Latest saved living-pet records. Absence and death never delete an entry. */
public final class PetArchiveData extends SavedData {
    public static final String NAME = "humancompanions_pets";
    public static final String GENERATION_KEY = "humancompanions:pet_archive_generation";
    private static final Logger LOGGER = LoggerFactory.getLogger(PetArchiveData.class);
    private final Map<UUID, Entry> pets = new LinkedHashMap<>();
    private boolean available = true;

    public static PetArchiveData get(MinecraftServer server) {
        return server.overworld().getDataStorage().computeIfAbsent(PetArchiveData::load, () -> {
            PetArchiveData data = new PetArchiveData();
            if (Files.exists(file(server))) {
                data.available = false;
                LOGGER.error("Existing pet archive could not be read; refusing to overwrite {}", file(server));
            }
            return data;
        }, NAME);
    }

    public static Path file(MinecraftServer server) {
        return server.getWorldPath(LevelResource.ROOT).resolve("data").resolve(NAME + ".dat");
    }

    public static PetArchiveData load(CompoundTag root) {
        PetArchiveData data = new PetArchiveData();
        if (root.getInt("Format") != 1 || !(root.get("Pets") instanceof ListTag list)
                || (!list.isEmpty() && list.getElementType() != Tag.TAG_COMPOUND)) {
            data.available = false;
            LOGGER.error("Invalid pet archive format; archive writes and recovery are disabled");
            return data;
        }
        for (int i = 0; i < list.size(); i++) {
            CompoundTag tag = list.getCompound(i);
            CompoundTag entity = tag.getCompound("Entity");
            if (!tag.hasUUID("UUID") || !entity.hasUUID("UUID")
                    || !tag.getUUID("UUID").equals(entity.getUUID("UUID"))
                    || entity.getString("id").isEmpty() || tag.getLong("Generation") < 0
                    || data.pets.containsKey(tag.getUUID("UUID"))) {
                data.available = false;
                data.pets.clear();
                LOGGER.error("Invalid pet archive identity; refusing to replace existing data");
                return data;
            }
            Entry entry = new Entry(tag.getUUID("UUID"), entity, tag.getLong("Generation"),
                    tag.getLong("SavedAt"), tag.getString("Dimension"),
                    tag.hasUUID("Owner") ? tag.getUUID("Owner") : null);
            data.pets.put(entry.uuid(), entry);
        }
        return data;
    }

    public boolean isAvailable() {
        return available;
    }

    public Entry get(UUID uuid) {
        return pets.get(uuid);
    }

    public Stream<Entry> entriesForOwner(UUID owner) {
        if (owner == null) {
            return Stream.empty();
        }
        return pets.values().stream().filter(entry -> owner.equals(entry.owner()));
    }

    /** Never allow a retired copy to overwrite a newer recovery generation. */
    public boolean putLatest(Entry entry) {
        if (!available) {
            return false;
        }
        Entry previous = pets.get(entry.uuid());
        if (previous != null && entry.generation() < previous.generation()) {
            return false;
        }
        pets.put(entry.uuid(), entry);
        setDirty();
        return true;
    }

    /** Only called after the replacement entity has successfully joined the world. */
    void commitReplacement(Path file, Entry replacement) throws IOException {
        Entry previous = pets.get(replacement.uuid());
        boolean wasDirty = isDirty();
        if (previous == null || replacement.generation() <= previous.generation()) {
            throw new IOException("Recovery generation must increase from an existing archive entry");
        }
        pets.put(replacement.uuid(), replacement);
        setDirty();
        try {
            writeAtomically(file);
        } catch (IOException | RuntimeException exception) {
            pets.put(previous.uuid(), previous);
            setDirty(wasDirty);
            throw exception;
        }
    }

    @Override
    public CompoundTag save(CompoundTag root) {
        root.putInt("Format", 1);
        ListTag list = new ListTag();
        for (Entry entry : pets.values()) {
            CompoundTag tag = new CompoundTag();
            tag.putUUID("UUID", entry.uuid());
            tag.put("Entity", entry.copyEntity());
            tag.putLong("Generation", entry.generation());
            tag.putLong("SavedAt", entry.savedAt());
            tag.putString("Dimension", entry.dimension());
            if (entry.owner() != null) {
                tag.putUUID("Owner", entry.owner());
            }
            list.add(tag);
        }
        root.put("Pets", list);
        return root;
    }

    @Override
    public void save(File file) {
        if (!available || !isDirty()) {
            return;
        }
        try {
            writeAtomically(file.toPath());
        } catch (IOException exception) {
            LOGGER.error("Could not save pet archive; keeping it dirty for retry", exception);
        }
    }

    public void saveNow(MinecraftServer server) throws IOException {
        writeAtomically(file(server));
    }

    void writeAtomically(Path file) throws IOException {
        if (!available) {
            throw new IOException("Pet archive is unreadable; refusing to overwrite it");
        }
        Path parent = file.toAbsolutePath().getParent();
        Files.createDirectories(parent);
        Path temporary = Files.createTempFile(parent, NAME + "-", ".tmp");
        try {
            CompoundTag root = new CompoundTag();
            root.put("data", save(new CompoundTag()));
            root.putInt("DataVersion", SharedConstants.getCurrentVersion().getDataVersion().getVersion());
            NbtIo.writeCompressed(root, temporary.toFile());
            try (FileChannel channel = FileChannel.open(temporary, StandardOpenOption.WRITE)) {
                channel.force(true);
            }
            try {
                Files.move(temporary, file, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
            } catch (AtomicMoveNotSupportedException ignored) {
                Files.move(temporary, file, StandardCopyOption.REPLACE_EXISTING);
            }
            setDirty(false);
        } finally {
            Files.deleteIfExists(temporary);
        }
    }

    public record Entry(UUID uuid, CompoundTag entity, long generation, long savedAt, String dimension, UUID owner) {
        public Entry {
            entity = entity.copy();
        }

        public CompoundTag copyEntity() {
            return entity.copy();
        }

        public Component tooltip() {
            String typeId = entity.getString("id");
            Component type = EntityType.byString(typeId).map(EntityType::getDescription)
                    .orElseGet(() -> Component.literal(typeId));
            if (!entity.contains("CustomName", Tag.TAG_STRING)) {
                return type;
            }
            try {
                Component name = Component.Serializer.fromJson(entity.getString("CustomName"));
                if (name != null) {
                    return name.copy().append(" (").append(type).append(")");
                }
            } catch (RuntimeException ignored) {
                // A malformed saved name must not prevent other pets from being suggested.
            }
            return type;
        }
    }
}
