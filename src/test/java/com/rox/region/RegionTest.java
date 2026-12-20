package com.rox.region;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;

/** Quotes are from nesdev's Cycle reference chart, "Clock rates" table */
public class RegionTest {

    /** "21.47~ MHz ÷ 12 = 1.789773 MHz" / "26.60~ MHz ÷ 16 = 1.662607 MHz" */
    @Test
    public void cpuClockRates(){
        assertEquals(1_789_773, Region.NTSC.cpuHz);
        assertEquals(1_662_607, Region.PAL.cpuHz);
    }

    /** "60.0988 Hz" / "50.0070 Hz" */
    @Test
    public void frameRatesRounded(){
        assertEquals(60, Region.NTSC.framesPerSecond);
        assertEquals(50, Region.PAL.framesPerSecond);
    }

    /** "341 × 262 = 89342" / "341 × 312 = 106392" */
    @Test
    public void scanlinesPerFrame(){
        assertEquals(262, Region.NTSC.scanlinesPerFrame);
        assertEquals(312, Region.PAL.scanlinesPerFrame);
    }

    /** "PPU dots per CPU cycle": "3" / "3.2" */
    @Test
    public void ppuDotsPerCpuCycle(){
        assertEquals(3.0, (double) Region.NTSC.ppuDots / Region.NTSC.cpuCycles);
        assertEquals(3.2, (double) Region.PAL.ppuDots / Region.PAL.cpuCycles);
    }

    /** "Post-render" "1 scanline", then vblank: "20 scanlines" / "70 scanlines" */
    @Test
    public void vblankStartsAfterThePictureAndOnePostRenderLine(){
        assertEquals(241, Region.NTSC.vblankStartScanline());
        assertEquals(241, Region.PAL.vblankStartScanline());
    }

    /** vblank flag "cleared at the start of the pre-render scanline" - the frame's last */
    @Test
    public void preRenderIsTheLastScanline(){
        assertEquals(261, Region.NTSC.preRenderScanline());
        assertEquals(311, Region.PAL.preRenderScanline());
    }

    /** NTSC must match what's hard-coded until Phase 2 switches to Region */
    @Test
    public void ntscMatchesTheEmulatorsCurrentTiming(){
        assertEquals(com.rox.ppu.PPU.FrameTiming.SCANLINES_PER_FRAME, Region.NTSC.scanlinesPerFrame);
    }
}
