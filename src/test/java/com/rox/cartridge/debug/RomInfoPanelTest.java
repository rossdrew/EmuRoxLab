package com.rox.cartridge.debug;

import com.rox.cartridge.INesRom;
import com.rox.region.Region;
import com.rox.region.RegionChoice;
import org.junit.jupiter.api.Test;

import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;

public class RomInfoPanelTest {

    private static INesRom rom(final int flags7, final int byte8, final int byte12){
        final byte[] file = {'N', 'E', 'S', 0x1A, 1, 0, 0, (byte) flags7, (byte) byte8, 0, 0, 0, (byte) byte12, 0, 0, 0};
        return INesRom.parse(java.util.Arrays.copyOf(file, 16 + 16384));
    }

    @Test
    public void iNesRomShowsINesAndNoTiming(){
        final INesRom rom = rom(0x00, 0x30, 0x01);

        assertEquals("iNES", RomInfoPanel.headerFormat(rom));
        assertEquals("not in header", RomInfoPanel.timing(rom));
    }

    @Test
    public void nes2RomShowsSubmapperAndHeaderTiming(){
        final INesRom rom = rom(0x08, 0x30, 0x01);

        assertEquals("NES 2.0 (submapper 3)", RomInfoPanel.headerFormat(rom));
        assertEquals("PAL", RomInfoPanel.timing(rom));
    }

    @Test
    public void regionShowsWhatChoseIt(){
        assertEquals("PAL (filename)", RomInfoPanel.region(new RegionChoice(Region.PAL, RegionChoice.Source.FILENAME)));
    }

    @Test
    public void regionShowsAnyWarning(){
        assertEquals("PAL (header) - Dendy timing isn't emulated",
                RomInfoPanel.region(new RegionChoice(Region.PAL, RegionChoice.Source.HEADER, Optional.of("Dendy timing isn't emulated"))));
    }
}
