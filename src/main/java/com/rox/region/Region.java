package com.rox.region;

/**
 * The console's TV system, and the timing that follows from it. Figures from nesdev's Cycle reference chart.
 * Dendy is out of scope.
 */
public enum Region {
    NTSC(1_789_773, 60, 262, 3, 1),
    PAL(1_662_607, 50, 312, 16, 5);

    /** CPU clock rate */
    public final long cpuHz;
    /** Frames per second, rounded (60.0988 / 50.0070 Hz) */
    public final int framesPerSecond;
    public final int scanlinesPerFrame;
    /** PPU dots per CPU cycle as {@link #ppuDots} / {@link #cpuCycles}: 3/1 NTSC, 16/5 (3.2) PAL */
    public final int ppuDots;
    public final int cpuCycles;

    Region(final long cpuHz, final int framesPerSecond, final int scanlinesPerFrame, final int ppuDots, final int cpuCycles){
        this.cpuHz = cpuHz;
        this.framesPerSecond = framesPerSecond;
        this.scanlinesPerFrame = scanlinesPerFrame;
        this.ppuDots = ppuDots;
        this.cpuCycles = cpuCycles;
    }

    /** The scanline after the 240-line picture and one post-render line */
    public int vblankStartScanline(){
        return 241;
    }

    /** The last scanline of the frame */
    public int preRenderScanline(){
        return scanlinesPerFrame - 1;
    }
}
