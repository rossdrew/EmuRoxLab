package com.rox.cartridge;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

public class INesRomTest {

    private static byte[] buildRom(final int prgBanks, final int chrBanks, final int flags6, final int flags7,
                                    final boolean fillWithRecognisablePattern){
        final int trainerSize = (flags6 & 0x04) != 0 ? 512 : 0;
        final int prgSize = prgBanks * 16384;
        final int chrSize = chrBanks * 8192;
        final byte[] fileBytes = new byte[16 + trainerSize + prgSize + chrSize];
        fileBytes[0] = 'N';
        fileBytes[1] = 'E';
        fileBytes[2] = 'S';
        fileBytes[3] = 0x1A;
        fileBytes[4] = (byte) prgBanks;
        fileBytes[5] = (byte) chrBanks;
        fileBytes[6] = (byte) flags6;
        fileBytes[7] = (byte) flags7;
        if (fillWithRecognisablePattern){
            for (int i = 16 + trainerSize; i < fileBytes.length; i++){
                fileBytes[i] = (byte) (i & 0xFF);
            }
        }
        return fileBytes;
    }

    @Test
    public void parsesMapperNumberFromLowNibbleOfFlags6(){
        final byte[] rom = buildRom(1, 1, 0x10, 0x00, false); //mapper low nibble = 1, high nibble = 0
        assertEquals(1, INesRom.parse(rom).mapperNumber());
    }

    @Test
    public void parsesMapperNumberFromHighNibbleOfFlags7(){
        final byte[] rom = buildRom(1, 1, 0x00, 0x10, false); //mapper high nibble = 1<<4, low = 0
        assertEquals(16, INesRom.parse(rom).mapperNumber());
    }

    @Test
    public void combinesBothNibblesForMapper1(){
        final byte[] rom = buildRom(8, 0, 0x10, 0x00, false); //MMC1-shaped header: mapper 1
        assertEquals(1, INesRom.parse(rom).mapperNumber());
    }

    @Test
    public void verticalMirroringBitIsRead(){
        assertTrue(INesRom.parse(buildRom(1, 1, 0x01, 0x00, false)).isVerticalMirroring());
        assertFalse(INesRom.parse(buildRom(1, 1, 0x00, 0x00, false)).isVerticalMirroring());
    }

    @Test
    public void batteryBitIsRead(){
        assertTrue(INesRom.parse(buildRom(1, 1, 0x02, 0x00, false)).hasBattery());
        assertFalse(INesRom.parse(buildRom(1, 1, 0x00, 0x00, false)).hasBattery());
    }

    @Test
    public void extractsPrgRomAtCorrectOffsetAndLength(){
        final byte[] rom = buildRom(2, 0, 0x00, 0x00, true);
        final byte[] prg = INesRom.parse(rom).prgRom();

        assertEquals(2 * 16384, prg.length);
        assertArrayEquals(Arrays.copyOfRange(rom, 16, 16 + prg.length), prg);
    }

    @Test
    public void extractsChrRomAtCorrectOffsetAndLength(){
        final byte[] rom = buildRom(1, 2, 0x00, 0x00, true);
        final byte[] chr = INesRom.parse(rom).chrRom();

        assertEquals(2 * 8192, chr.length);
        assertArrayEquals(Arrays.copyOfRange(rom, 16 + 16384, 16 + 16384 + chr.length), chr);
    }

    @Test
    public void prgRomGetterReturnsADefensiveCopy(){
        final INesRom rom = INesRom.parse(buildRom(1, 0, 0x00, 0x00, true));

        final byte[] firstCall = rom.prgRom();
        firstCall[0] = (byte) ~firstCall[0];

        assertNotEquals(firstCall[0], rom.prgRom()[0], "mutating a returned array must not affect the ROM's own content");
    }

    @Test
    public void chrRomGetterReturnsADefensiveCopy(){
        final INesRom rom = INesRom.parse(buildRom(1, 1, 0x00, 0x00, true));

        final byte[] firstCall = rom.chrRom();
        firstCall[0] = (byte) ~firstCall[0];

        assertNotEquals(firstCall[0], rom.chrRom()[0], "mutating a returned array must not affect the ROM's own content");
    }

    @Test
    public void zeroChrBanksProducesEmptyChrRom(){
        assertEquals(0, INesRom.parse(buildRom(1, 0, 0x00, 0x00, false)).chrRom().length);
    }

    @Test
    public void trainerBitIsRead(){
        assertTrue(INesRom.parse(buildRom(1, 1, 0x04, 0x00, false)).hasTrainer());
        assertFalse(INesRom.parse(buildRom(1, 1, 0x00, 0x00, false)).hasTrainer());
    }

    @Test
    public void trainerShiftsPrgRomOffsetBy512Bytes(){
        final byte[] rom = buildRom(1, 0, 0x04, 0x00, true); //trainer bit set
        final byte[] prg = INesRom.parse(rom).prgRom();

        assertArrayEquals(Arrays.copyOfRange(rom, 16 + 512, 16 + 512 + prg.length), prg);
    }

    @Test
    public void rejectsFileMissingMagic(){
        final byte[] rom = buildRom(1, 1, 0x00, 0x00, false);
        rom[0] = 'X';

        assertThrows(IllegalArgumentException.class, () -> INesRom.parse(rom));
    }

    @ParameterizedTest
    @ValueSource(ints = {0, 1, 2, 3})
    public void rejectsFileWithAnySingleMagicByteWrong(final int wrongByteIndex){
        //hasMagic() short-circuits through 4 &&-chained comparisons - rejectsFileMissingMagic only
        //ever corrupts byte 0, so bytes 1-3 never get evaluated as false in any other test
        final byte[] rom = buildRom(1, 1, 0x00, 0x00, false);
        rom[wrongByteIndex] = (byte) 0x00;

        assertThrows(IllegalArgumentException.class, () -> INesRom.parse(rom));
    }

    @Test
    public void rejectsFileShorterThanHeader(){
        assertThrows(IllegalArgumentException.class, () -> INesRom.parse(new byte[8]));
    }

    /**
     * nesdev NES_2.0: "the byte at offset 7 has bit 2 clear and bit 3 set";
     * "Bytes 0-7 have the same meaning as in iNES"
     */
    @Test
    public void flags7Identifier10IsNes2AndBytes0To7ReadAsINes(){
        final INesRom rom = INesRom.parse(buildRom(2, 1, 0x13, 0x18, true)); //mapper $13, vertical, battery

        assertTrue(rom.isNes2());
        assertEquals(0x11, rom.mapperNumber());
        assertTrue(rom.isVerticalMirroring());
        assertTrue(rom.hasBattery());
        assertEquals(2 * 16384, rom.prgRom().length);
        assertEquals(8192, rom.chrRom().length);
    }

    @ParameterizedTest
    @ValueSource(ints = {0x00, 0x04, 0x0C})
    public void anyOtherFlags7IdentifierIsINes(final int identifierBits){
        assertFalse(INesRom.parse(buildRom(1, 1, 0x00, identifierBits, false)).isNes2());
    }

    /** A NES 2.0 ROM with the given bytes 8-15 */
    private static byte[] buildNes2Rom(final int prgUnits, final int chrUnits, final int flags6, final int... bytes8On){
        final byte[] fileBytes = new byte[16 + prgUnits * 16384 + chrUnits * 8192];
        System.arraycopy(buildRom(0, 0, flags6, 0x08, false), 0, fileBytes, 0, 16);
        fileBytes[4] = (byte) prgUnits;
        fileBytes[5] = (byte) chrUnits;
        for (int i = 0; i < bytes8On.length; i++){
            fileBytes[8 + i] = (byte) bytes8On[i];
        }
        return fileBytes;
    }

    /** nesdev iNES flags 9: "TV system (0: NTSC; 1: PAL)" */
    @Test
    public void iNesByte9Bit0IsTvSystem(){
        final byte[] pal = buildRom(1, 0, 0, 0, false);
        pal[9] = 0x01;

        assertTrue(INesRom.parse(pal).iNesTvSystemIsPal());
        assertFalse(INesRom.parse(buildRom(1, 0, 0, 0, false)).iNesTvSystemIsPal());
    }

    /**
     * nesdev iNES: "If byte 7 AND $0C = $00, and bytes 12-15 are all 0, then iNES" - "Commonly, these will be filled with
     * "DiskDude!"", whose 's' would read as PAL
     */
    @ParameterizedTest
    @ValueSource(ints = {12, 13, 14, 15})
    public void iNesTvSystemIsIgnoredWithTextInBytes12To15(final int textByte){
        final byte[] dirty = buildRom(1, 0, 0, 0, false);
        dirty[9] = 's';
        dirty[textByte] = 'D';

        assertFalse(INesRom.parse(dirty).iNesTvSystemIsPal());
    }

    /** nesdev iNES: byte 7 AND $0C of $04 is "archaic iNES" and $0C "iNES 0.7 or archaic", where byte 9 is unused */
    @ParameterizedTest
    @ValueSource(ints = {0x04, 0x0C})
    public void iNesTvSystemIsIgnoredWithoutINesIdentifier(final int flags7){
        final byte[] archaic = buildRom(1, 0, 0, flags7, false);
        archaic[9] = 0x01;

        assertFalse(INesRom.parse(archaic).iNesTvSystemIsPal());
    }

    /** byte 9 is "PRG-ROM/CHR-ROM size MSB" in NES 2.0, not TV system */
    @Test
    public void nes2HasNoINesTvSystem(){
        final byte[] nes2 = new byte[16 + 0x101 * 16384]; //byte 9 = $01: PRG-ROM MSB 1, so 257 16KB units
        System.arraycopy(buildNes2Rom(1, 0, 0, 0x00, 0x01), 0, nes2, 0, 16);

        assertFalse(INesRom.parse(nes2).iNesTvSystemIsPal());
    }

        /** nesdev NES_2.0 byte 8: "SSSS NNNN" - "Mapper number D11..D8", "Submapper number" */
    @Test
    public void nes2Byte8AddsMapperBits8To11AndSubmapper(){
        final INesRom rom = INesRom.parse(buildNes2Rom(1, 0, 0x40, 0x52)); //mapper low nibble 4, D11..D8 = 2, submapper 5

        assertEquals(0x204, rom.mapperNumber());
        assertEquals(5, rom.nes2Header().orElseThrow().submapper());
    }

    /**
     * nesdev NES_2.0: "If the MSB nibble is $0-E, LSB and MSB together simply specify the PRG-ROM size in
     * 16 KiB units" (byte 9 bits 0-3); CHR the same in "8 KiB units" (byte 9 bits 4-7)
     */
    @Test
    public void nes2Byte9NibblesAreRomSizeMsbs(){
        final byte[] file = buildNes2Rom(0, 0, 0x00, 0x00, 0x11);
        final byte[] sized = Arrays.copyOf(file, 16 + 0x100 * 16384 + 0x100 * 8192);
        final INesRom rom = INesRom.parse(sized);

        assertEquals(0x100 * 16384, rom.prgRom().length);
        assertEquals(0x100 * 8192, rom.chrRom().length);
    }

    /** nesdev NES_2.0: "If the respective nibble is $F, the exponent-multiplier notation is used." - not supported */
    @ParameterizedTest
    @ValueSource(ints = {0x0F, 0xF0})
    public void nes2ExponentMultiplierSizesAreRefused(final int sizeMsbs){
        final byte[] rom = buildNes2Rom(1, 1, 0x00, 0x00, sizeMsbs);

        assertThrows(IllegalArgumentException.class, () -> INesRom.parse(rom));
    }

    /**
     * nesdev NES_2.0 bytes 10/11: "If the shift count is zero, there is no PRG-(NV)RAM." / "If the shift count is
     * non-zero, the actual size is" ""64 << shift count" bytes, i.e. 8192 bytes for a shift count of 7."
     */
    @Test
    public void nes2Bytes10And11AreRamShiftCounts(){
        final INesRom.Nes2Header header = INesRom.parse(buildNes2Rom(1, 0, 0x00, 0x00, 0x00, 0x70, 0x07))
                .nes2Header().orElseThrow();

        assertEquals(0, header.prgRamSize());
        assertEquals(8192, header.prgNvramSize());
        assertEquals(8192, header.chrRamSize());
        assertEquals(0, header.chrNvramSize());
    }

    @Test
    public void nes2RamShiftCountsUseTheirOwnNibble(){
        final INesRom.Nes2Header header = INesRom.parse(buildNes2Rom(1, 0, 0x00, 0x00, 0x00, 0x21, 0x43))
                .nes2Header().orElseThrow();

        assertEquals(128, header.prgRamSize());
        assertEquals(256, header.prgNvramSize());
        assertEquals(512, header.chrRamSize());
        assertEquals(1024, header.chrNvramSize());
    }

    /**
     * nesdev NES_2.0 byte 12 ".... ..VV" - "0: RP2C02 ("NTSC NES")", "1: RP2C07 ("Licensed PAL NES")",
     * "2: Multiple-region", "3: UA6538 ("Dendy")"
     */
    @ParameterizedTest
    @CsvSource({"0, NTSC", "1, PAL", "2, MULTIPLE_REGION", "3, DENDY"})
    public void nes2Byte12IsCpuPpuTiming(final int value, final INesRom.CpuPpuTiming expected){
        final INesRom rom = INesRom.parse(buildNes2Rom(1, 0, 0x00, 0x00, 0x00, 0x00, 0x00, value));

        assertEquals(expected, rom.nes2Header().orElseThrow().timing());
    }

    @Test
    public void nes2TimingIgnoresByte12UpperBits(){
        final INesRom rom = INesRom.parse(buildNes2Rom(1, 0, 0x00, 0x00, 0x00, 0x00, 0x00, 0xFD));

        assertEquals(INesRom.CpuPpuTiming.PAL, rom.nes2Header().orElseThrow().timing());
    }

    /** In NES 2.0 byte 9 is ROM size MSBs, not the iNES TV-system bit - so bit 0 set mustn't mean PAL */
    @Test
    public void nes2Byte9Bit0IsNotTvSystem(){
        final byte[] file = buildNes2Rom(0, 0, 0x00, 0x00, 0x01);
        final INesRom rom = INesRom.parse(Arrays.copyOf(file, 16 + 0x100 * 16384));

        assertEquals(INesRom.CpuPpuTiming.NTSC, rom.nes2Header().orElseThrow().timing());
        assertEquals(0x100 * 16384, rom.prgRom().length);
    }

    static Stream<Path> testRoms() throws IOException {
        try (Stream<Path> files = Files.walk(Path.of("src/test/resources/roms"))){
            return files.filter(path -> path.toString().endsWith(".nes")).sorted().toList().stream();
        }
    }

    /** Every test ROM still parses as iNES, and the same ROM re-headed as plain NES 2.0 parses identically */
    @ParameterizedTest
    @MethodSource("testRoms")
    public void existingRomsParseTheSameWithAnEquivalentNes2Header(final Path path) throws IOException {
        final byte[] iNesFile = Files.readAllBytes(path);
        final byte[] nes2File = iNesFile.clone();
        nes2File[7] = (byte) ((nes2File[7] & 0xF0) | 0x08);
        Arrays.fill(nes2File, 8, 16, (byte) 0);

        final INesRom iNes = INesRom.parse(iNesFile);
        final INesRom nes2 = INesRom.parse(nes2File);

        assertFalse(iNes.isNes2());
        assertTrue(nes2.isNes2());
        assertEquals(iNes.mapperNumber(), nes2.mapperNumber());
        assertEquals(iNes.isVerticalMirroring(), nes2.isVerticalMirroring());
        assertEquals(iNes.hasBattery(), nes2.hasBattery());
        assertEquals(iNes.hasTrainer(), nes2.hasTrainer());
        assertArrayEquals(iNes.prgRom(), nes2.prgRom());
        assertArrayEquals(iNes.chrRom(), nes2.chrRom());
    }

    /** iNES bytes 8-15 are unreliable (often junk) - never read as NES 2.0 fields */
    @Test
    public void iNesIgnoresBytes8To15(){
        final byte[] file = buildRom(1, 1, 0x10, 0x00, false);
        Arrays.fill(file, 8, 16, (byte) 0xFF);
        final INesRom rom = INesRom.parse(file);

        assertEquals(1, rom.mapperNumber());
        assertEquals(16384, rom.prgRom().length);
        assertTrue(rom.nes2Header().isEmpty());
    }

    @Test
    public void acceptsFileExactlyTheHeaderSizeWithNoPrgOrChrBanks(){
        final byte[] rom = buildRom(0, 0, 0x00, 0x00, false);

        assertEquals(16, rom.length, "sanity check: this ROM should be exactly the header size");
        assertEquals(0, INesRom.parse(rom).prgRom().length);
    }

    @Test
    public void rejectsTruncatedPrgData(){
        final byte[] header = {'N', 'E', 'S', 0x1A, 0x02, 0x00, 0x00, 0x00, 0, 0, 0, 0, 0, 0, 0, 0};
        final byte[] truncated = Arrays.copyOf(header, 16 + 100); //claims 2 PRG banks but only has 100 bytes

        assertThrows(IllegalArgumentException.class, () -> INesRom.parse(truncated));
    }

    @Test
    public void rejectsPrgTruncationEvenWhenChrIsAlsoDeclared(){
        //1 PRG bank (16384) + 1 CHR bank (8192) declared, but the file is only 16000 bytes - short
        //enough that PRG alone doesn't fit, but not so short that the subsequent CHR-ROM offset
        //(16400) would *also* land past the end of the file in a way that masks a truncation check
        //bug specifically in the PRG-ROM copy - see git history for why this one needed care
        final byte[] header = {'N', 'E', 'S', 0x1A, 0x01, 0x01, 0x00, 0x00, 0, 0, 0, 0, 0, 0, 0, 0};
        final byte[] truncated = Arrays.copyOf(header, 16_000);

        assertThrows(IllegalArgumentException.class, () -> INesRom.parse(truncated));
    }
}
