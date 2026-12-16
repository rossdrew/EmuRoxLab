package com.rox.cartridge;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;

/** Loads a ".nes" file into a {@link Cartridge}, dispatching to a {@link Mapper} by header mapper number. */
public final class RomLoader {
    private RomLoader(){
    }

    /** Read and parse a ".nes" file from disk. */
    public static Cartridge load(final Path path) throws IOException {
        return fromBytes(Files.readAllBytes(path));
    }

    /** Parse already-in-memory iNES file bytes (e.g. a synthetic ROM built for a test/demo). */
    public static Cartridge fromBytes(final byte[] fileBytes){
        final INesRom rom = INesRom.parse(fileBytes);
        refuseUnemulatedSubmapper(rom);
        final Mapper mapper = switch (rom.mapperNumber()){
            case 0 -> new NromMapper(rom);
            case 1 -> new Mmc1Mapper(rom);
            case 4 -> new Mmc3Mapper(rom);
            case 7 -> new AxromMapper(rom);
            default -> throw new IllegalArgumentException("Unsupported mapper: " + rom.mapperNumber());
        };
        return new Cartridge(rom, mapper);
    }

    /**
     * NES 2.0 submapper 0 is "the default iNES behavour" (nesdev NES_2.0_submappers); any other is refused,
     * except mapper 7 submapper 1 ("No bus conflicts"), which is what {@link AxromMapper} does
     */
    private static void refuseUnemulatedSubmapper(final INesRom rom){
        final int submapper = rom.nes2Header().map(INesRom.Nes2Header::submapper).orElse(0);
        final boolean emulated = submapper == 0 || (rom.mapperNumber() == 7 && submapper == 1);
        if (!emulated){
            throw new IllegalArgumentException("Unsupported submapper: " + rom.mapperNumber() + "." + submapper);
        }
    }
}
