package com.rox.region;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.ValueSource;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;

public class RegionOverrideFileTest {
    private static final RegionChoice DETECTED = new RegionChoice(Region.NTSC, RegionChoice.Source.DEFAULT);

    @TempDir
    Path dir;

    @ParameterizedTest
    @EnumSource(Region.class)
    public void savedRegionLoadsBack(final Region region) throws IOException {
        final Path file = dir.resolve("game/region.txt");
        RegionOverrideFile.save(file, Optional.of(region));

        assertEquals(Optional.of(region), RegionOverrideFile.load(file));
    }

    @Test
    public void savingAutoDeletesTheFile() throws IOException {
        final Path file = dir.resolve("region.txt");
        RegionOverrideFile.save(file, Optional.of(Region.PAL));
        RegionOverrideFile.save(file, Optional.empty());

        assertFalse(Files.exists(file));
        assertEquals(Optional.empty(), RegionOverrideFile.load(file));
    }

    @Test
    public void savingAutoWithNoFileIsFine() throws IOException {
        RegionOverrideFile.save(dir.resolve("region.txt"), Optional.empty());

        assertFalse(Files.exists(dir.resolve("region.txt")));
    }

    @ParameterizedTest
    @ValueSource(strings = {" pal\n", "PAL"})
    public void loadingIgnoresCaseAndWhitespace(final String content) throws IOException {
        final Path file = Files.writeString(dir.resolve("region.txt"), content);

        assertEquals(Optional.of(Region.PAL), RegionOverrideFile.load(file));
    }

    @Test
    public void unknownContentIsAuto() throws IOException {
        final Path file = Files.writeString(dir.resolve("region.txt"), "Dendy");

        assertEquals(Optional.empty(), RegionOverrideFile.load(file));
    }

    @Test
    public void applyUsesTheOverride() throws IOException {
        final Path file = Files.writeString(dir.resolve("region.txt"), "PAL");

        assertEquals(new RegionChoice(Region.PAL, RegionChoice.Source.OVERRIDE), RegionOverrideFile.apply(file, DETECTED));
    }

    @Test
    public void applyKeepsTheDetectedChoiceWithoutAnOverride(){
        assertEquals(DETECTED, RegionOverrideFile.apply(dir.resolve("region.txt"), DETECTED));
    }

    @Test
    public void applyKeepsTheDetectedChoiceWhenTheFileCantBeRead() throws IOException {
        final Path unreadable = Files.write(dir.resolve("region.txt"), new byte[]{(byte) 0xFF}); //not UTF-8: readString throws

        assertEquals(DETECTED, RegionOverrideFile.apply(unreadable, DETECTED));
    }
}
