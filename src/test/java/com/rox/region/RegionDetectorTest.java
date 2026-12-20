package com.rox.region;

import com.rox.TestRoms;
import com.rox.cartridge.INesRom;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;

public class RegionDetectorTest {

    private static byte[] iNes(){
        return TestRoms.mapper(0).bytes();
    }

    /** NES 2.0 header (flags 7 bits 2-3 = 10) with byte 12's timing bits */
    private static INesRom nes2(final int timing){
        final byte[] fileBytes = iNes();
        fileBytes[7] |= 0x08;
        fileBytes[12] = (byte) timing;
        return INesRom.parse(fileBytes);
    }

    private static INesRom iNesWithPalBit(){
        final byte[] fileBytes = iNes();
        fileBytes[9] = 0x01;
        return INesRom.parse(fileBytes);
    }

    /**
     * nesdev NES_2.0 byte 12: "0: RP2C02 ("NTSC NES")", "1: RP2C07 ("Licensed PAL NES")", "2: Multiple-region" - "runs as
     * intended either with RP2C02 or RP2C07 timing", "3: UA6538 ("Dendy")"
     */
    @ParameterizedTest
    @CsvSource({"0,NTSC", "1,PAL", "2,NTSC", "3,PAL"})
    public void nes2TimingChoosesTheRegion(final int timing, final Region expected){
        assertEquals(new RegionChoice(expected, RegionChoice.Source.HEADER, timing == 3 ? Optional.of(RegionDetector.DENDY_WARNING) : Optional.empty()),
                RegionDetector.detect("game.nes", nes2(timing)));
    }

    @Test
    public void nes2TimingBeatsAFilenameTag(){
        assertEquals(new RegionChoice(Region.NTSC, RegionChoice.Source.HEADER), RegionDetector.detect("game (E).nes", nes2(0)));
    }

    /** nesdev iNES flags 9: "TV system (0: NTSC; 1: PAL)" */
    @Test
    public void iNesTvSystemBitChoosesPal(){
        assertEquals(new RegionChoice(Region.PAL, RegionChoice.Source.HEADER), RegionDetector.detect("game.nes", iNesWithPalBit()));
    }

    @ParameterizedTest
    @ValueSource(strings = {"Battletoads (E).nes", "Shadowgate (E) [!].nes", "Game (Europe).nes", "Game (PAL).nes",
            "Game (EU).nes", "Game (e).nes", "Game ( E ).nes", "Game (Rev 1) (E).nes"})
    public void palFilenameTagChoosesPal(final String fileName){
        assertEquals(new RegionChoice(Region.PAL, RegionChoice.Source.FILENAME), RegionDetector.detect(fileName, INesRom.parse(iNes())));
    }

    @ParameterizedTest
    @ValueSource(strings = {"game.nes", "Battletoads (U).nes", "Elite (UE).nes", "E.nes", "Escape (USA).nes", "Game [E].nes",
            "Game (USA, Europe).nes"})
    public void anythingElseIsNtscByDefault(final String fileName){
        assertEquals(new RegionChoice(Region.NTSC, RegionChoice.Source.DEFAULT), RegionDetector.detect(fileName, INesRom.parse(iNes())));
    }

    @Test
    public void sourcesReadAsLowercaseWords(){
        assertEquals("header", RegionChoice.Source.HEADER.toString());
        assertEquals("filename", RegionChoice.Source.FILENAME.toString());
        assertEquals("default", RegionChoice.Source.DEFAULT.toString());
        assertEquals("override", RegionChoice.Source.OVERRIDE.toString());
    }
}
