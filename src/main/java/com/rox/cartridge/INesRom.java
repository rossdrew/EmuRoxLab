package com.rox.cartridge;

import java.util.Arrays;
import java.util.Optional;

/**
 * A parsed iNES or NES 2.0 (".nes") ROM file: the 16-byte header plus the PRG-ROM/CHR-ROM bytes it describes.
 * Doesn't know anything about mapper banking behaviour - that's {@link Mapper}'s job, built from the
 * data here.
 */
public final class INesRom {
    private static final int HEADER_SIZE = 16;
    private static final int TRAINER_SIZE = 512;
    private static final int PRG_BANK_SIZE = 16384;
    private static final int CHR_BANK_SIZE = 8192;

    private static final int PRG_BANKS_OFFSET = 4;
    private static final int CHR_BANKS_OFFSET = 5;
    private static final int FLAGS_6_OFFSET = 6;
    private static final int FLAGS_7_OFFSET = 7;
    private static final int MAPPER_MSB_SUBMAPPER_OFFSET = 8;
    private static final int ROM_SIZE_MSB_OFFSET = 9;
    private static final int PRG_RAM_SHIFTS_OFFSET = 10;
    private static final int CHR_RAM_SHIFTS_OFFSET = 11;
    private static final int TV_SYSTEM_OFFSET = 9;
    private static final int TV_SYSTEM_PAL_BIT = 0x01;
    private static final int CLEAN_CHECK_START = 12;
    private static final int TIMING_OFFSET = 12;
    private static final int TIMING_MASK = 0x03;

    private static final int TRAINER_BIT = 0x04;
    private static final int BATTERY_BIT = 0x02;
    private static final int VERTICAL_MIRRORING_BIT = 0x01;
    private static final int MAPPER_LOW_NIBBLE_SHIFT = 4;
    private static final int MAPPER_HIGH_NIBBLE_MASK = 0xF0;
    private static final int NES2_IDENTIFICATION_MASK = 0x0C;
    private static final int NES2_IDENTIFICATION_VALUE = 0x08;
    private static final int LOW_NIBBLE = 0x0F;
    private static final int MAPPER_MSB_SHIFT = 8;
    private static final int EXPONENT_MULTIPLIER_NIBBLE = 0x0F;
    private static final int RAM_SIZE_BASE = 64;

    /** Present only for NES 2.0 headers */
    private final Nes2Header nes2Header;
    private final int mapperNumber;
    private final boolean verticalMirroring;
    private final boolean hasBattery;
    private final boolean hasTrainer;
    private final byte[] prgRom;
    private final byte[] chrRom;
    /** iNES byte 9 bit 0 - see {@link #iNesTvSystemIsPal()} */
    private final boolean iNesTvSystemIsPal;

    private INesRom(final Nes2Header nes2Header, final int mapperNumber, final boolean verticalMirroring, final boolean hasBattery,
                     final boolean hasTrainer, final byte[] prgRom, final byte[] chrRom, final boolean iNesTvSystemIsPal){
        this.nes2Header = nes2Header;
        this.iNesTvSystemIsPal = iNesTvSystemIsPal;
        this.mapperNumber = mapperNumber;
        this.verticalMirroring = verticalMirroring;
        this.hasBattery = hasBattery;
        this.hasTrainer = hasTrainer;
        this.prgRom = prgRom;
        this.chrRom = chrRom;
    }

    /** Parse the raw bytes of a ".nes" file. */
    public static INesRom parse(final byte[] fileBytes){
        if (fileBytes.length < HEADER_SIZE || !hasMagic(fileBytes)){
            throw new IllegalArgumentException("Not an iNES ROM (missing 'NES' + $1A header magic)");
        }

        final int flags7 = fileBytes[FLAGS_7_OFFSET] & 0xFF;
        final boolean nes2 = (flags7 & NES2_IDENTIFICATION_MASK) == NES2_IDENTIFICATION_VALUE;
        final int byte8 = nes2 ? fileBytes[MAPPER_MSB_SUBMAPPER_OFFSET] & 0xFF : 0;
        final int sizeMsbs = nes2 ? fileBytes[ROM_SIZE_MSB_OFFSET] & 0xFF : 0;

        final int prgBanks = romUnits(fileBytes[PRG_BANKS_OFFSET] & 0xFF, sizeMsbs & LOW_NIBBLE, "PRG-ROM");
        final int chrBanks = romUnits(fileBytes[CHR_BANKS_OFFSET] & 0xFF, sizeMsbs >> 4, "CHR-ROM");
        final int flags6 = fileBytes[FLAGS_6_OFFSET] & 0xFF;

        final int mapperNumber = ((byte8 & LOW_NIBBLE) << MAPPER_MSB_SHIFT)
                | (flags7 & MAPPER_HIGH_NIBBLE_MASK) | (flags6 >> MAPPER_LOW_NIBBLE_SHIFT);
        final boolean verticalMirroring = (flags6 & VERTICAL_MIRRORING_BIT) != 0;
        final boolean hasBattery = (flags6 & BATTERY_BIT) != 0;
        final boolean hasTrainer = (flags6 & TRAINER_BIT) != 0;

        int offset = HEADER_SIZE + (hasTrainer ? TRAINER_SIZE : 0);

        final int prgSize = prgBanks * PRG_BANK_SIZE;
        final byte[] prgRom = copyRange(fileBytes, offset, prgSize, "PRG-ROM");
        offset += prgSize;

        final int chrSize = chrBanks * CHR_BANK_SIZE;
        final byte[] chrRom = copyRange(fileBytes, offset, chrSize, "CHR-ROM");

        final Nes2Header nes2Header = nes2 ? new Nes2Header(byte8 >> 4,
                ramSize(fileBytes[PRG_RAM_SHIFTS_OFFSET] & LOW_NIBBLE), ramSize((fileBytes[PRG_RAM_SHIFTS_OFFSET] & 0xFF) >> 4),
                ramSize(fileBytes[CHR_RAM_SHIFTS_OFFSET] & LOW_NIBBLE), ramSize((fileBytes[CHR_RAM_SHIFTS_OFFSET] & 0xFF) >> 4),
                CpuPpuTiming.values()[fileBytes[TIMING_OFFSET] & TIMING_MASK]) : null;

        final boolean iNesTvSystemIsPal = !nes2 && (flags7 & NES2_IDENTIFICATION_MASK) == 0 && isClean(fileBytes) && (fileBytes[TV_SYSTEM_OFFSET] & TV_SYSTEM_PAL_BIT) != 0;
        return new INesRom(nes2Header, mapperNumber, verticalMirroring, hasBattery, hasTrainer, prgRom, chrRom, iNesTvSystemIsPal);
    }

    /** LSB + 4-bit MSB in bank units; the exponent-multiplier form (MSB {@code $F}) isn't supported */
    private static int romUnits(final int lsb, final int msbNibble, final String label){
        if (msbNibble == EXPONENT_MULTIPLIER_NIBBLE){
            throw new IllegalArgumentException("NES 2.0 exponent-multiplier " + label + " size is not supported");
        }
        return (msbNibble << MAPPER_MSB_SHIFT) | lsb;
    }

    /** NES 2.0 RAM shift count: 0 = none, else {@code 64 << shift} bytes */
    private static int ramSize(final int shift){
        return shift == 0 ? 0 : RAM_SIZE_BASE << shift;
    }

    /** nesdev iNES: "If byte 7 AND $0C = $00, and bytes 12-15 are all 0, then iNES" - otherwise ripper text, e.g. "DiskDude!" */
    private static boolean isClean(final byte[] fileBytes){
        for (int i = CLEAN_CHECK_START; i < HEADER_SIZE; i++){
            if (fileBytes[i] != 0){
                return false;
            }
        }
        return true;
    }

    private static boolean hasMagic(final byte[] fileBytes){
        return fileBytes[0] == 'N' && fileBytes[1] == 'E' && fileBytes[2] == 'S' && fileBytes[3] == 0x1A;
    }

    private static byte[] copyRange(final byte[] fileBytes, final int offset, final int length, final String label){
        if (offset + length > fileBytes.length){
            throw new IllegalArgumentException("Truncated iNES ROM: expected " + length + " bytes of " + label
                    + " at offset " + offset + ", file is only " + fileBytes.length + " bytes");
        }
        return Arrays.copyOfRange(fileBytes, offset, offset + length);
    }

    /** Whether the header is NES 2.0 (flags7 bits 2-3 = {@code 10}) rather than iNES */
    public boolean isNes2(){
        return nes2Header != null;
    }

    /**
     * iNES byte 9 "TV system (0: NTSC; 1: PAL)" - "virtually no ROM images in circulation make use of it". False for
     * NES 2.0 (byte 9 holds size MSBs) and for headers with text in bytes 12-15, where byte 9 is likely text too
     */
    public boolean iNesTvSystemIsPal(){
        return iNesTvSystemIsPal;
    }

    /** NES 2.0-only header fields, empty for iNES */
    public Optional<Nes2Header> nes2Header(){
        return Optional.ofNullable(nes2Header);
    }

    public int mapperNumber(){
        return mapperNumber;
    }

    public boolean isVerticalMirroring(){
        return verticalMirroring;
    }

    /** Whether this cartridge's PRG-RAM ({@code $6000-$7FFF}) is battery-backed - flags6 bit 1 of the iNES header. */
    public boolean hasBattery(){
        return hasBattery;
    }

    /** Whether the file includes a 512-byte trainer before PRG-ROM - flags6 bit 2 of the iNES header. */
    public boolean hasTrainer(){
        return hasTrainer;
    }

    /** Defensive copy - callers must not be able to mutate ROM content behind PRG-ROM's back. */
    public byte[] prgRom(){
        return Arrays.copyOf(prgRom, prgRom.length);
    }

    /** Defensive copy - callers must not be able to mutate ROM content behind CHR-ROM's back. */
    public byte[] chrRom(){
        return Arrays.copyOf(chrRom, chrRom.length);
    }

    /**
     * Header fields only NES 2.0 has (sizes in bytes, 0 = none)
     *
     * @param submapper byte 8 upper nibble
     * @param prgRamSize volatile PRG-RAM, byte 10 lower nibble
     * @param prgNvramSize battery-backed PRG-NVRAM/EEPROM, byte 10 upper nibble
     * @param chrRamSize volatile CHR-RAM, byte 11 lower nibble
     * @param chrNvramSize battery-backed CHR-NVRAM, byte 11 upper nibble
     * @param timing byte 12 bits 0-1
     */
    public record Nes2Header(int submapper, int prgRamSize, int prgNvramSize, int chrRamSize, int chrNvramSize,
                             CpuPpuTiming timing) {
    }

    /** NES 2.0 byte 12 CPU/PPU timing mode, in header value order (0-3) */
    public enum CpuPpuTiming {
        /** RP2C02 */
        NTSC,
        /** RP2C07 */
        PAL,
        /** runs as intended on NTSC or PAL - detects the console and self-adjusts */
        MULTIPLE_REGION,
        /** UA6538 */
        DENDY
    }
}
