package com.rox.region;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Optional;

/** A ROM's region override: a file holding {@code NTSC} or {@code PAL}; no file means Auto */
public final class RegionOverrideFile {
    private RegionOverrideFile(){
    }

    /** @return empty for no file, or one that doesn't name a {@link Region} */
    public static Optional<Region> load(final Path file) throws IOException {
        if (!Files.isRegularFile(file)){
            return Optional.empty();
        }
        final String name = Files.readString(file).trim();
        for (final Region region : Region.values()){
            if (region.name().equalsIgnoreCase(name)){
                return Optional.of(region);
            }
        }
        return Optional.empty();
    }

    /** Writes {@code region}, or deletes the file for Auto (empty) */
    public static void save(final Path file, final Optional<Region> region) throws IOException {
        if (region.isEmpty()){
            Files.deleteIfExists(file);
            return;
        }
        Files.createDirectories(file.getParent());
        Files.writeString(file, region.get().name() + System.lineSeparator());
    }

    /** The override in {@code file} if there is one, else {@code detected} */
    public static RegionChoice apply(final Path file, final RegionChoice detected){
        try {
            return load(file).map(region -> new RegionChoice(region, RegionChoice.Source.OVERRIDE)).orElse(detected);
        } catch (IOException e){
            System.err.println("Couldn't read region override " + file + ": " + e.getMessage());
            return detected;
        }
    }
}
