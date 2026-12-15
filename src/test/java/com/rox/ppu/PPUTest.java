package com.rox.ppu;

import com.rox.TestRoms;
import com.rox.cartridge.Cartridge;
import com.rox.cartridge.INesRom;
import com.rox.cartridge.Mapper;
import com.rox.cartridge.MapperSnapshot;
import com.rox.cartridge.Mirroring;
import com.rox.cartridge.NromMapperSnapshot;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import static com.rox.ppu.PPU.FrameTiming.DOTS_PER_CPU_CYCLE;
import static com.rox.ppu.PPU.FrameTiming.DOTS_PER_SCANLINE;
import static com.rox.ppu.PPU.FrameTiming.SCANLINES_PER_FRAME;
import static com.rox.ppu.PPU.FrameTiming.TICKS_UNTIL_VBLANK_END;
import static com.rox.ppu.PPU.FrameTiming.TICKS_UNTIL_VBLANK_START;
import static com.rox.ppu.PPU.FrameTiming.VBLANK_END_SCANLINE;
import static com.rox.RecordAssertions.assertRecordsEqual;
import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.fail;

public class PPUTest {
    private static final int PPUCTRL = 0x2000;
    private static final int PPUMASK = 0x2001;
    private static final int PPUSTATUS = 0x2002;
    private static final int OAMADDR = 0x2003;
    private static final int OAMDATA = 0x2004;
    private static final int PPUSCROLL = 0x2005;
    private static final int PPUADDR = 0x2006;
    private static final int PPUDATA = 0x2007;

    private static final int NMI_ENABLE = 0x80;
    private static final int VRAM_INCREMENT_32 = 0x04;
    private static final int VBLANK_BIT = 0x80;

    private static final int SHOW_BACKGROUND_LEFT = 0x02;
    private static final int SHOW_SPRITES_LEFT = 0x04;
    private static final int SHOW_BACKGROUND = 0x08;
    private static final int SHOW_SPRITES = 0x10;
    private static final int HORIZONTAL_SCROLL_MASK = 0x041F; //coarse X (bits 0-4) + nametable-X bit (10)
    private static final int VERTICAL_SCROLL_MASK = 0x7BE0; //fine Y (12-14) + nametable-Y bit (11) + coarse Y (5-9)

    private static final int TALL_SPRITES = 0x20; //PPUCTRL bit 5
    private static final int SPRITE_PATTERN_TABLE_SELECT = 0x08; //PPUCTRL bit 3
    private static final int SPRITE_FLIP_HORIZONTAL = 0x40;
    private static final int SPRITE_FLIP_VERTICAL = 0x80;
    private static final int SPRITE_PRIORITY_BEHIND_BACKGROUND = 0x20;
    private static final int SPRITE_ZERO_HIT_BIT = 0x40;
    private static final int SPRITE_OVERFLOW_BIT = 0x20;

    /**
     * A hand-rolled {@link Mapper} test double behaving like an 8KB CHR-RAM board with a
     * per-test-overridable mirroring mode - {@link Cartridge} is final, so it can't be mocked
     * directly; wrapping this in a real {@code Cartridge} keeps these tests focused on the PPU's own
     * address-space wiring without needing a real {@code INesRom}-backed {@code Mapper}.
     */
    private static final class FakeMapper implements Mapper {
        private final int[] chr = new int[0x2000];
        private final int[] prgRam = new int[0x2000];
        private Mirroring mirroring = Mirroring.HORIZONTAL;
        private int readChrCallCount;

        @Override public int read(final int address){ return 0; }
        @Override public void write(final int address, final int value){ }
        @Override public int readChr(final int address){ readChrCallCount++; return chr[address & 0x1FFF]; }
        @Override public void writeChr(final int address, final int value){ chr[address & 0x1FFF] = value & 0xFF; }
        @Override public Mirroring nametableMirroring(){ return mirroring; }
        @Override public int[] prgRam(){ return prgRam.clone(); }
        @Override public void restorePrgRam(final int[] prgRam){ System.arraycopy(prgRam, 0, this.prgRam, 0, prgRam.length); }
        @Override public MapperSnapshot snapshot(){ return new NromMapperSnapshot(prgRam.clone(), chr.clone()); }
        @Override public void checkRestorable(final MapperSnapshot snapshot){ }
        @Override public void restore(final MapperSnapshot snapshot){
            System.arraycopy(snapshot.prgRam(), 0, prgRam, 0, prgRam.length);
            System.arraycopy(snapshot.chrRam(), 0, chr, 0, chr.length);
        }
    }

    private FakeMapper mapper;
    private PPU ppu;
    private long ticksIssued; //tracks cumulative ticks so tickTo()/tickThroughScanline() can be called more than once per test

    @BeforeEach
    public void setup(){
        final INesRom rom = TestRoms.nrom().rom();
        mapper = new FakeMapper();
        ppu = new PPU(new Cartridge(rom, mapper));
    }

    /** A second, independent PPU over a fresh {@link FakeMapper} holding the same CHR data as {@link #mapper}. */
    private PPU freshPpuSharingChr(){
        final FakeMapper otherMapper = new FakeMapper();
        System.arraycopy(mapper.chr, 0, otherMapper.chr, 0, mapper.chr.length);
        return new PPU(new Cartridge(TestRoms.nrom().rom(), otherMapper));
    }

    private void tick(final int times){
        for (int i = 0; i < times; i++){
            ppu.tick();
        }
    }

    @Test
    public void vblankFlagStartsClear(){
        assertEquals(0, ppu.read(PPUSTATUS) & VBLANK_BIT);
    }

    @Test
    public void vblankFlagSetsAtExactlyTheDocumentedTick(){
        tick(TICKS_UNTIL_VBLANK_START - 1);
        assertEquals(0, ppu.read(PPUSTATUS) & VBLANK_BIT, "not yet - one tick early");

        tick(1);
        assertEquals(VBLANK_BIT, ppu.read(PPUSTATUS) & VBLANK_BIT, "should be set now");
    }

    @Test
    public void readingStatusClearsTheVblankFlag(){
        tick(TICKS_UNTIL_VBLANK_START);
        assertEquals(VBLANK_BIT, ppu.read(PPUSTATUS) & VBLANK_BIT, "first read should observe it set");
        assertEquals(0, ppu.read(PPUSTATUS) & VBLANK_BIT, "second read should observe it already cleared");
    }

    @Test
    public void vblankFlagClearsAutomaticallyAtPreRenderScanlineWithoutBeingRead(){
        tick(TICKS_UNTIL_VBLANK_END);
        assertEquals(0, ppu.read(PPUSTATUS) & VBLANK_BIT, "should have cleared itself, never having been read");
    }

    @Test
    public void nmiFiresOnVblankStartWhenEnabled(){
        ppu.write(PPUCTRL, NMI_ENABLE);

        tick(TICKS_UNTIL_VBLANK_START);

        assertTrue(ppu.consumeNmiEdge());
    }

    @Test
    public void nmiDoesNotFireWhenDisabled(){
        tick(TICKS_UNTIL_VBLANK_START);

        assertFalse(ppu.consumeNmiEdge());
    }

    @Test
    public void consumeNmiEdgeIsOneShot(){
        ppu.write(PPUCTRL, NMI_ENABLE);
        tick(TICKS_UNTIL_VBLANK_START);

        assertTrue(ppu.consumeNmiEdge());
        assertFalse(ppu.consumeNmiEdge(), "the same edge must not be reported twice");
    }

    @Test
    public void enablingNmiWhileAlreadyInVblankFiresImmediately(){
        //enter vblank first, with NMI still disabled - no edge yet
        tick(TICKS_UNTIL_VBLANK_START);
        assertFalse(ppu.consumeNmiEdge());

        //now enable NMI while the vblank flag is still set - real hardware fires immediately here too
        ppu.write(PPUCTRL, NMI_ENABLE);

        assertTrue(ppu.consumeNmiEdge());
    }

    @Test
    public void disablingNmiThenReenablingDuringTheSameVblankFiresAgain(){
        ppu.write(PPUCTRL, NMI_ENABLE);
        tick(TICKS_UNTIL_VBLANK_START);
        assertTrue(ppu.consumeNmiEdge());

        ppu.write(PPUCTRL, 0); //disable
        ppu.write(PPUCTRL, NMI_ENABLE); //re-enable, still within the same vblank

        assertTrue(ppu.consumeNmiEdge(), "re-enabling within the same vblank is a fresh rising edge");
    }

    @Test
    public void registersMirrorEveryEightBytes(){
        ppu.write(PPUCTRL + 8, NMI_ENABLE); //$2008 mirrors $2000
        tick(TICKS_UNTIL_VBLANK_START);

        assertTrue(ppu.consumeNmiEdge(), "the mirrored write should have the same effect as writing $2000 directly");
    }

    @Test
    public void controlRegisterCapturesRawValue(){
        ppu.write(PPUCTRL, 0x55);

        assertEquals(0x55, ppu.controlRegister());
    }

    @Test
    public void controlRegisterDecodedReflectsTheLastWrite(){
        ppu.write(PPUCTRL, NMI_ENABLE);

        assertTrue(ppu.controlRegisterDecoded().nmiEnabled());
    }

    @Test
    public void maskRegisterIsCapturedButOtherwiseUnused(){
        ppu.write(PPUMASK, 0x1E);

        assertEquals(0x1E, ppu.maskRegister());
    }

    @Test
    public void vramIncrementDefaultsToOne(){
        writeAddress(0x0000);
        ppu.write(PPUDATA, 0x11);

        assertEquals(1, ppu.vramAddress(), "default increment is 1");
    }

    @Test
    public void vramIncrementStaysOneWhenControlBitExplicitlyClear(){
        //writes $2000 with every bit *except* the increment bit set, to distinguish "bit correctly
        //read as clear" from a mutant that ORs it in regardless of the written value
        ppu.write(PPUCTRL, 0xFF & ~VRAM_INCREMENT_32);
        writeAddress(0x0000);

        ppu.write(PPUDATA, 0x11);

        assertEquals(1, ppu.vramAddress());
    }

    @Test
    public void vramIncrementIsThirtyTwoWhenControlBitSet(){
        ppu.write(PPUCTRL, VRAM_INCREMENT_32);
        writeAddress(0x0000);

        ppu.write(PPUDATA, 0x11);

        assertEquals(32, ppu.vramAddress());
    }

    @Test
    public void dataRegisterReadWriteRoundTripsThroughTheReadBufferDelay(){
        writeAddress(0x1234); //within CHR space ($0000-$1FFF)
        ppu.write(PPUDATA, 0x77);

        writeAddress(0x1234);
        ppu.read(PPUDATA); //primes the read buffer - see readBufferQuirkDelaysNonPaletteReadsByOneRead
        assertEquals(0x77, ppu.read(PPUDATA), "second read at the address should return the buffered byte");
    }

    @Test
    public void addressRegisterMasksToFourteenBits(){
        //$4321 & $3FFF = $0321 - the top bits of the first (high) byte write are discarded
        ppu.write(PPUADDR, 0x43);
        ppu.write(PPUADDR, 0x21);
        ppu.write(PPUDATA, 0x99);

        writeAddress(0x0321);
        ppu.read(PPUDATA); //prime the read buffer
        assertEquals(0x99, ppu.read(PPUDATA));
    }

    @Test
    public void scrollRegisterCapturesXThenYInOrder(){
        ppu.write(PPUSCROLL, 0x12); //first write -> X
        ppu.write(PPUSCROLL, 0x34); //second write -> Y

        assertEquals(0x12, ppu.scrollX());
        assertEquals(0x34, ppu.scrollY());
    }

    @Test
    public void scrollAndAddressRegistersShareTheSameWriteLatch(){
        //$2005 and $2006 toggle one shared first/second-write latch, not independent per-register
        //state - a $2006 write followed by a $2005 write must land in $2005's "second write" slot (Y)
        ppu.write(PPUADDR, 0x12); //first write overall -> $2006's high byte
        ppu.write(PPUSCROLL, 0x34); //second write overall -> lands in $2005's Y slot, not its X slot

        assertEquals(0, ppu.scrollX(), "X was never actually written to");
        assertEquals(0x34, ppu.scrollY(), "the shared latch routed this write to Y, since it was the 2nd overall");
    }

    @Test
    public void statusReadResetsTheSharedWriteLatchMidSequence(){
        ppu.write(PPUADDR, 0x12); //first write (high byte)
        ppu.read(PPUSTATUS); //resets the latch
        ppu.write(PPUADDR, 0x34); //should now be treated as a fresh first write (high byte), not the low byte
        ppu.write(PPUADDR, 0x56); //this is the real second write (low byte)

        ppu.write(PPUDATA, 0xAB);
        writeAddress(0x3456);
        ppu.read(PPUDATA); //prime the read buffer
        assertEquals(0xAB, ppu.read(PPUDATA), "address should be $3456, proving the mid-sequence reset worked");
    }

    @Test
    public void oamAddressAndDataRoundTripWithAutoIncrementOnWriteOnly(){
        ppu.write(OAMADDR, 0x10);
        ppu.write(OAMDATA, 0x9A); //auto-increments OAMADDR to 0x11
        ppu.write(OAMDATA, 0x9B);

        ppu.write(OAMADDR, 0x10);
        assertEquals(0x9A, ppu.read(OAMDATA), "read must not itself advance OAMADDR");
        assertEquals(0x9A, ppu.read(OAMDATA), "reading twice at the same address should be stable");

        ppu.write(OAMADDR, 0x11);
        assertEquals(0x9B, ppu.read(OAMDATA));
    }

    @Test
    public void dotAndScanlineAdvanceTogetherAndWrapAtScanlineEnd(){
        assertEquals(0, ppu.dot());
        assertEquals(0, ppu.scanline());

        tick(1); //3 dots: 0->1->2->3
        assertEquals(3, ppu.dot());
        assertEquals(0, ppu.scanline());

        //341 dots/scanline isn't a multiple of 3, so 341 individual dot advances (114 ticks - one
        //dot short of 342, since we've already done 3) lands 1 dot past the wrap: 3 + 339 = 342
        //total dots = 341 (one full scanline) + 1, i.e. scanline 1, dot 1
        tick(113);
        assertEquals(1, ppu.dot());
        assertEquals(1, ppu.scanline());
    }

    @Test
    public void scanlineNeverVisiblyReachesScanlinesPerFrame(){
        //scanline must wrap to 0 the instant it would reach SCANLINES_PER_FRAME (262), never letting
        //that value itself be observed - a boundary bug (e.g. off-by-one) would show up as scanline
        //visibly holding 262 for one scanline's worth of ticks before wrapping late
        final int maxTicks = (2 * SCANLINES_PER_FRAME * DOTS_PER_SCANLINE) / DOTS_PER_CPU_CYCLE + 10;
        for (int i = 0; i < maxTicks; i++){
            ppu.tick();
            assertTrue(ppu.scanline() < SCANLINES_PER_FRAME,
                    "scanline should never reach " + SCANLINES_PER_FRAME + ", was " + ppu.scanline());
        }
    }

    @Test
    public void vblankClearsAtPreRenderSoTheNextFramesVblankFiresAFreshNmiEdge(){
        //proves the pre-render-scanline clear (not just the vblank-start set) actually runs: if it
        //didn't, previousNmiLine would stay stale from the first edge and the second frame's vblank
        //start would be silently missed instead of firing a fresh edge
        ppu.write(PPUCTRL, NMI_ENABLE);
        tick(TICKS_UNTIL_VBLANK_START);
        assertTrue(ppu.consumeNmiEdge(), "first vblank should fire");

        final int maxTicks = 2 * SCANLINES_PER_FRAME * DOTS_PER_SCANLINE;
        for (int i = 0; i < maxTicks; i++){
            ppu.tick();
            if (ppu.consumeNmiEdge()){
                return; //second edge found - success
            }
        }
        fail("second vblank (next frame) never fired a fresh NMI edge");
    }

    @Test
    public void readDataRegisterAutoIncrementsAfterEachRead(){
        writeAddress(0x0000);
        ppu.write(PPUDATA, 0x11);
        ppu.write(PPUDATA, 0x22);

        writeAddress(0x0000);
        ppu.read(PPUDATA); //prime the read buffer with the byte at address 0
        assertEquals(0x11, ppu.read(PPUDATA), "first real read returns address 0's byte");
        assertEquals(0x22, ppu.read(PPUDATA), "second real read auto-increments to address 1");
    }

    @Test
    public void vramAddressReflectsTheLastAddressWritten(){
        writeAddress(0x1234);

        assertEquals(0x1234, ppu.vramAddress());
    }

    @Test
    public void writeOnlyRegistersReadAsZero(){
        assertEquals(0, ppu.read(PPUCTRL));
        assertEquals(0, ppu.read(PPUMASK));
        assertEquals(0, ppu.read(OAMADDR));
        assertEquals(0, ppu.read(PPUSCROLL));
        assertEquals(0, ppu.read(PPUADDR));
    }

    @Test
    public void chrReadsAndWritesPassThroughToTheCartridge(){
        writeAddress(0x0ABC);
        ppu.write(PPUDATA, 0x42);

        verifyChrByte(0x0ABC, 0x42);
    }

    @Test
    public void readBufferQuirkDelaysNonPaletteReadsByOneRead(){
        writeAddress(0x0100);
        ppu.write(PPUDATA, 0xAA);
        writeAddress(0x0101);
        ppu.write(PPUDATA, 0xBB);

        writeAddress(0x0100);
        final int primed = ppu.read(PPUDATA); //returns stale pre-existing buffer content, not 0xAA
        assertEquals(0, primed, "a fresh PPU's read buffer starts at 0, not the byte just addressed");
        assertEquals(0xAA, ppu.read(PPUDATA), "this read now returns the byte buffered by the previous read");
    }

    @Test
    public void paletteReadsAreImmediateWithNoBufferDelay(){
        ppu.write(PPUADDR, 0x3F);
        ppu.write(PPUADDR, 0x05);
        ppu.write(PPUDATA, 0x2C);

        writeAddress(0x3F05);
        assertEquals(0x2C, ppu.read(PPUDATA), "palette reads bypass the read-buffer delay entirely");
    }

    @Test
    public void paletteBackdropColourIsMirroredEveryFourEntries(){
        writeAddress(0x3F00);
        ppu.write(PPUDATA, 0x0F);

        writeAddress(0x3F10);
        assertEquals(0x0F, ppu.read(PPUDATA), "$3F10 mirrors $3F00's backdrop colour");

        writeAddress(0x3F14);
        ppu.write(PPUDATA, 0x21);
        writeAddress(0x3F04);
        assertEquals(0x21, ppu.read(PPUDATA), "the mirror also holds writing the other way round");
    }

    @Test
    public void paletteEntriesOtherThanTheBackdropAreNotMirrored(){
        writeAddress(0x3F01);
        ppu.write(PPUDATA, 0x11);
        writeAddress(0x3F11);
        ppu.write(PPUDATA, 0x22);

        writeAddress(0x3F01);
        assertEquals(0x11, ppu.read(PPUDATA), "$3F01 and $3F11 are independent, non-backdrop entries");
    }

    @Test
    public void horizontalMirroringAliasesTheTopTwoLogicalNametablesTogether(){
        mapper.mirroring = Mirroring.HORIZONTAL;

        writeAddress(0x2000);
        ppu.write(PPUDATA, 0x55);

        writeAddress(0x2400); //horizontal mirroring: $2000 and $2400 are the same physical nametable
        ppu.read(PPUDATA); //prime
        assertEquals(0x55, ppu.read(PPUDATA), "$2400 should alias $2000 under horizontal mirroring");
    }

    @Test
    public void horizontalMirroringDoesNotAliasTopAndBottomNametables(){
        mapper.mirroring = Mirroring.HORIZONTAL;

        writeAddress(0x2000);
        ppu.write(PPUDATA, 0x55);

        writeAddress(0x2800); //different physical nametable under horizontal mirroring
        ppu.read(PPUDATA); //prime
        assertEquals(0, ppu.read(PPUDATA), "$2800 must not alias $2000 under horizontal mirroring");
    }

    @Test
    public void verticalMirroringAliasesTheLeftTwoLogicalNametablesTogether(){
        mapper.mirroring = Mirroring.VERTICAL;

        writeAddress(0x2000);
        ppu.write(PPUDATA, 0x66);

        writeAddress(0x2800); //vertical mirroring: $2000 and $2800 are the same physical nametable
        ppu.read(PPUDATA); //prime
        assertEquals(0x66, ppu.read(PPUDATA), "$2800 should alias $2000 under vertical mirroring");
    }

    @Test
    public void verticalMirroringDoesNotAliasLeftAndRightNametables(){
        mapper.mirroring = Mirroring.VERTICAL;

        writeAddress(0x2000);
        ppu.write(PPUDATA, 0x66);

        writeAddress(0x2400); //different physical nametable under vertical mirroring
        ppu.read(PPUDATA); //prime
        assertEquals(0, ppu.read(PPUDATA), "$2400 must not alias $2000 under vertical mirroring");
    }

    @Test
    public void singleScreenLowerMirroringAliasesAllFourLogicalNametablesToTheFirstPhysicalTable(){
        mapper.mirroring = Mirroring.SINGLE_SCREEN_LOWER;

        writeAddress(0x2C00);
        ppu.write(PPUDATA, 0x77);

        writeAddress(0x2000);
        ppu.read(PPUDATA); //prime
        assertEquals(0x77, ppu.read(PPUDATA), "every logical nametable maps to the same physical table");
    }

    @Test
    public void singleScreenUpperMirroringUsesTheSecondPhysicalTableInsteadOfTheFirst(){
        mapper.mirroring = Mirroring.SINGLE_SCREEN_UPPER;

        writeAddress(0x2000);
        ppu.write(PPUDATA, 0x88);

        mapper.mirroring = Mirroring.SINGLE_SCREEN_LOWER;
        writeAddress(0x2000);
        ppu.read(PPUDATA); //prime
        assertEquals(0, ppu.read(PPUDATA), "single-screen-upper's physical table must differ from lower's");
    }

    @Test
    public void nametableMirrorRegionAboveThreeThousandFoldsDownToTwoThousand(){
        mapper.mirroring = Mirroring.HORIZONTAL;

        writeAddress(0x2000);
        ppu.write(PPUDATA, 0x99);

        writeAddress(0x3000); //$3000-$3EFF mirrors $2000-$2EFF
        ppu.read(PPUDATA); //prime
        assertEquals(0x99, ppu.read(PPUDATA), "$3000 should mirror $2000");
    }

    @Test
    public void ctrlWriteLatchesNametableSelectBitsIntoT(){
        ppu.write(PPUCTRL, 0x03); //NN = 11, and t started at 0 - so t must end up as exactly 0x03<<10

        assertEquals(0x03 << 10, ppu.temporaryVramAddress());
    }

    @Test
    public void ctrlWriteOnlyLatchesTheLowTwoNametableSelectBitsFromValue(){
        //every bit *except* NN (bits 0-1) set - a mutant that ORs the value in instead of masking it
        //to 2 bits first would smear these other bits into t as well, not just NN into bits 10-11
        ppu.write(PPUCTRL, 0xFC);

        assertEquals(0, ppu.temporaryVramAddress(), "NN=00 here, so t must be completely untouched");
    }

    @Test
    public void scrollFirstWriteClearsAnyPriorCoarseXBitsOfT(){
        //t starts at 0, so a mutant that ORs COARSE_X_CLEAR_MASK into t instead of ANDing it would
        //leave t non-zero even though this write's own coarse X (from value 0) is itself zero
        ppu.write(PPUSCROLL, 0x00);

        assertEquals(0, ppu.temporaryVramAddress());
    }

    @Test
    public void addressFirstWriteClearsTheUnusedFifteenthBitOfT(){
        ppu.write(PPUADDR, 0xFF); //top 2 bits of this byte must be discarded, not just the value written

        assertEquals(0x3F00, ppu.temporaryVramAddress() & 0x7F00, "only bits 8-13 may be set by the first write");
    }

    @Test
    public void paletteReadBoundaryIsExactlyAtThreeFHundred(){
        writeAddress(0x3EFF); //still nametable-mirrored space - buffered (delayed) read
        ppu.write(PPUDATA, 0x11);
        writeAddress(0x3F00); //first immediate (unbuffered) palette address
        ppu.write(PPUDATA, 0x22);

        writeAddress(0x3EFF);
        final int primed = ppu.read(PPUDATA); //buffered path: returns stale content, not 0x11 yet
        assertEquals(0, primed);
        writeAddress(0x3EFF); //the read above auto-incremented v past $3EFF - reset it before reading again
        assertEquals(0x11, ppu.read(PPUDATA), "$3EFF must still use the buffered (delayed) read path");

        writeAddress(0x3F00);
        assertEquals(0x22, ppu.read(PPUDATA), "$3F00 must use the immediate (unbuffered) read path");
    }

    @Test
    public void readMemoryRoutesExactlyThreeFHundredToPaletteNotNametable(){
        writeAddress(0x3F00);
        ppu.write(PPUDATA, 0x2A);

        writeAddress(0x3F00);
        assertEquals(0x2A, ppu.read(PPUDATA), "exactly $3F00 must be palette RAM, read immediately");
    }

    @Test
    public void paletteReadRefreshesTheBufferFromTheNametableByteUnderneathNotAbove(){
        //"underneath" $3F00 is $2F00 (address - $1000) - a mutant using address + $1000 instead would
        //instead read from an unrelated location, distinguishable via these two different sentinel values
        writeAddress(0x2F00);
        ppu.write(PPUDATA, 0x5A); //the correct "underneath" nametable byte
        writeAddress(0x3F00);
        ppu.write(PPUDATA, 0x99); //palette value itself - must differ from the sentinel above

        writeAddress(0x3F00);
        ppu.read(PPUDATA); //immediate palette read; its side effect (buffer refresh) is what's under test

        writeAddress(0x0000); //any non-palette address, just to surface the current buffer via a plain read
        assertEquals(0x5A, ppu.read(PPUDATA), "the read buffer must be refreshed from $2F00, not $3F00 + $1000");
    }

    @Test
    public void writeOamDmaCopiesTheWholePageStartingAtTheCurrentOamAddressWrappingModTwoFiftySix(){
        ppu.write(OAMADDR, 0xFE); //non-zero, near the wrap boundary

        final int[] page = new int[0x100];
        for (int i = 0; i < page.length; i++){
            page[i] = i;
        }
        ppu.writeOamDma(page);

        ppu.write(OAMADDR, 0xFE);
        assertEquals(0, ppu.read(OAMDATA), "byte 0 of the page should land at the pre-DMA OAM address");
        ppu.write(OAMADDR, 0xFF);
        assertEquals(1, ppu.read(OAMDATA));
        ppu.write(OAMADDR, 0x00); //wrapped around
        assertEquals(2, ppu.read(OAMDATA), "OAM address should wrap mod 256 partway through the page");
    }

    @Test
    public void consumeOamDmaStallCyclesIsOneShotFiringOnlyAfterADma(){
        assertEquals(0, ppu.consumeOamDmaStallCycles(), "no DMA has happened yet");

        ppu.writeOamDma(new int[0x100]);

        assertEquals(514, ppu.consumeOamDmaStallCycles());
        assertEquals(0, ppu.consumeOamDmaStallCycles(), "the same DMA must not be reported twice");
    }

    @Test
    public void vblankFlagReflectsTheFlagWithoutTheReadAndClearSideEffect(){
        tick(TICKS_UNTIL_VBLANK_START);

        assertTrue(ppu.vblankFlag(), "first peek should observe it set");
        assertTrue(ppu.vblankFlag(), "unlike read($2002), peeking must not clear it - still set on a second peek");
        assertEquals(VBLANK_BIT, ppu.read(PPUSTATUS) & VBLANK_BIT, "the real register read must still see it too");
    }

    @Test
    public void vblankFlagStartsFalse(){
        assertFalse(ppu.vblankFlag());
    }

    @Test
    public void oamAddressReflectsTheLastAddressWritten(){
        ppu.write(OAMADDR, 0x42);

        assertEquals(0x42, ppu.oamAddress());
    }

    @Test
    public void nametableSnapshotReflectsWrittenData(){
        writeAddress(0x2000);
        ppu.write(PPUDATA, 0x37);

        assertEquals(0x37, ppu.nametableSnapshot()[0]);
    }

    @Test
    public void nametableSnapshotIsADefensiveCopy(){
        final int[] snapshot = ppu.nametableSnapshot();
        snapshot[0] = 0xFF;

        assertEquals(0, ppu.nametableSnapshot()[0], "mutating a returned snapshot must not affect the PPU's own state");
    }

    @Test
    public void oamSnapshotReflectsWrittenData(){
        ppu.write(OAMADDR, 0x00);
        ppu.write(OAMDATA, 0x64);

        assertEquals(0x64, ppu.oamSnapshot()[0]);
    }

    @Test
    public void oamSnapshotIsADefensiveCopy(){
        final int[] snapshot = ppu.oamSnapshot();
        snapshot[0] = 0xFF;

        assertEquals(0, ppu.oamSnapshot()[0], "mutating a returned snapshot must not affect the PPU's own state");
    }

    @Test
    public void frameReadyFiresAtVblankStart(){
        tick(TICKS_UNTIL_VBLANK_START);

        assertTrue(ppu.consumeFrameReady());
    }

    @Test
    public void frameReadyDoesNotFireBeforeVblankStart(){
        tick(TICKS_UNTIL_VBLANK_START - 1);

        assertFalse(ppu.consumeFrameReady());
    }

    @Test
    public void consumeFrameReadyIsOneShot(){
        tick(TICKS_UNTIL_VBLANK_START);

        assertTrue(ppu.consumeFrameReady());
        assertFalse(ppu.consumeFrameReady(), "the same frame must not be reported ready twice");
    }

    @Test
    public void frameReadyFiresAgainEveryFrame(){
        tick(TICKS_UNTIL_VBLANK_START);
        assertTrue(ppu.consumeFrameReady());

        //ceiling division, same reasoning as TICKS_UNTIL_VBLANK_START/END: 341*262 dots isn't a multiple
        //of 3, so round up to guarantee the tick whose 3-dot span reaches (or passes) the next vblank start
        final int dotsPerFrame = SCANLINES_PER_FRAME * DOTS_PER_SCANLINE;
        tick((dotsPerFrame + DOTS_PER_CPU_CYCLE - 1) / DOTS_PER_CPU_CYCLE);

        assertTrue(ppu.consumeFrameReady(), "the next frame's vblank start should fire a fresh frame-ready signal");
    }

    @Test
    public void framebufferStartsAllZero(){
        for (final int paletteIndex : ppu.framebuffer()){
            assertEquals(0, paletteIndex);
        }
    }

    @Test
    public void framebufferIsTheDocumentedSize(){
        assertEquals(PPU.FRAMEBUFFER_WIDTH * PPU.FRAMEBUFFER_HEIGHT, ppu.framebuffer().length);
    }

    @Test
    public void framebufferIsADefensiveCopy(){
        final int[] snapshot = ppu.framebuffer();
        snapshot[0] = 0xFF;

        assertEquals(0, ppu.framebuffer()[0], "mutating a returned snapshot must not affect the PPU's own state");
    }

    // --- Palette + colour (Phase 4) ---

    @Test
    public void rgbFramebufferIsTheDocumentedSize(){
        assertEquals(PPU.FRAMEBUFFER_WIDTH * PPU.FRAMEBUFFER_HEIGHT, ppu.rgbFramebuffer().length);
    }

    @Test
    public void rgbFramebufferConvertsEveryRawIndexThroughNesPalette(){
        for (final int rgb : ppu.rgbFramebuffer()){
            assertEquals(NesPalette.rgb(0), rgb, "the framebuffer starts all-zero (backdrop index)");
        }
    }

    @Test
    public void rgbFramebufferTracksTheUnderlyingPaletteIndices(){
        writeChrTilePixelRow0(0, 0xFF, 0x00); //pixel value 1 everywhere
        writeNametableTile(0, 0, 0);
        writeBackgroundPaletteEntry(0, 1, 0x16);
        writeAddress(0);
        enableBackgroundRendering();

        tickThroughScanline(1, 0);

        assertEquals(NesPalette.rgb(0x16), ppu.rgbFramebuffer()[0]);
    }

    @Test
    public void paletteSnapshotIsTheDocumentedSize(){
        assertEquals(32, ppu.paletteSnapshot().length);
    }

    @Test
    public void paletteSnapshotReflectsDirectlyWrittenEntries(){
        writeAddress(0x3F01);
        ppu.write(PPUDATA, 0x11);
        writeAddress(0x3F1D);
        ppu.write(PPUDATA, 0x2A);

        final int[] snapshot = ppu.paletteSnapshot();
        assertEquals(0x11, snapshot[0x01]);
        assertEquals(0x2A, snapshot[0x1D]);
    }

    @Test
    public void paletteSnapshotResolvesTheBackdropMirrorQuirkBothWays(){
        writeAddress(0x3F00);
        ppu.write(PPUDATA, 0x0F);
        writeAddress(0x3F14);
        ppu.write(PPUDATA, 0x21);

        final int[] snapshot = ppu.paletteSnapshot();
        assertEquals(0x0F, snapshot[0x10], "$3F10 mirrors $3F00's backdrop colour");
        assertEquals(0x21, snapshot[0x04], "the mirror holds writing the other way round too");
    }

    @Test
    public void paletteSnapshotIsADefensiveCopy(){
        final int[] snapshot = ppu.paletteSnapshot();
        snapshot[0] = 0xFF;

        assertEquals(0, ppu.paletteSnapshot()[0], "mutating a returned snapshot must not affect the PPU's own state");
    }

    // --- Background rendering (Phase 3) ---

    @Test
    public void backgroundPixelsDecodeTileDataAtFineXZero(){
        writeChrTilePixelRow0(0, 0xF0, 0xCC); //pixel values, left to right: 3,3,1,1,2,2,0,0
        writeNametableTile(0, 0, 0);
        writeBackgroundPaletteEntry(0, 0, 0x3F); //backdrop (pixel value 0)
        writeBackgroundPaletteEntry(0, 1, 0x11);
        writeBackgroundPaletteEntry(0, 2, 0x22);
        writeBackgroundPaletteEntry(0, 3, 0x33);
        writeAddress(0); //reset v/t: the CHR/palette writes above left currentVramAddress pointing elsewhere
        enableBackgroundRendering();

        tickThroughScanline(1, 0);

        final int[] fb = ppu.framebuffer();
        assertEquals(0x33, fb[0]);
        assertEquals(0x33, fb[1]);
        assertEquals(0x11, fb[2]);
        assertEquals(0x11, fb[3]);
        assertEquals(0x22, fb[4]);
        assertEquals(0x22, fb[5]);
        assertEquals(0x3F, fb[6], "pixel value 0 falls back to the backdrop colour");
        assertEquals(0x3F, fb[7]);
    }

    @Test
    public void tileBoundaryAtColumnEightShowsTheNextTile(){
        writeChrTilePixelRow0(0, 0x00, 0x00); //tile 0: pixel value 0 (backdrop) everywhere
        writeChrTilePixelRow0(1, 0xFF, 0x00); //tile 1: pixel value 1 everywhere
        writeNametableTile(0, 0, 0);
        writeNametableTile(1, 0, 1);
        writeBackgroundPaletteEntry(0, 0, 0x05);
        writeBackgroundPaletteEntry(0, 1, 0x15);
        writeAddress(0);
        enableBackgroundRendering();

        tickThroughScanline(1, 0);

        final int[] fb = ppu.framebuffer();
        assertEquals(0x05, fb[7], "still tile 0's backdrop pixel");
        assertEquals(0x15, fb[8], "tile 1's first pixel, not tile 0's or a stale fetch");
    }

    @Test
    public void fetchPipelineFetchesTwoTilesAheadNotTheWrongTile(){
        writeChrTilePixelRow0(0, 0xFF, 0x00); //pixel value 1
        writeChrTilePixelRow0(1, 0x00, 0xFF); //pixel value 2
        writeChrTilePixelRow0(2, 0xFF, 0xFF); //pixel value 3
        writeNametableTile(0, 0, 0);
        writeNametableTile(1, 0, 1);
        writeNametableTile(2, 0, 2);
        writeBackgroundPaletteEntry(0, 1, 0x01);
        writeBackgroundPaletteEntry(0, 2, 0x02);
        writeBackgroundPaletteEntry(0, 3, 0x03);
        writeAddress(0);
        enableBackgroundRendering();

        tickThroughScanline(1, 0);

        final int[] fb = ppu.framebuffer();
        for (int x = 0; x < 8; x++){
            assertEquals(0x01, fb[x], "column 0-7 must show tile 0's own colour, not a tile being pre-fetched");
        }
        for (int x = 8; x < 16; x++){
            assertEquals(0x02, fb[x]);
        }
        for (int x = 16; x < 24; x++){
            assertEquals(0x03, fb[x]);
        }
    }

    @Test
    public void attributeQuadrantsWithinOneAttributeCellSelectDifferentPaletteGroups(){
        writeChrTilePixelRow0(0, 0xFF, 0x00); //pixel value 1 everywhere
        for (int row = 0; row < 4; row++){
            for (int col = 0; col < 4; col++){
                writeNametableTile(col, row, 0);
            }
        }
        writeAttributeByte(0, 0, 0xE4); //TL=group0, TR=group1, BL=group2, BR=group3 (see javadoc derivation)
        writeBackgroundPaletteEntry(0, 1, 0xA);
        writeBackgroundPaletteEntry(1, 1, 0xB);
        writeBackgroundPaletteEntry(2, 1, 0xC);
        writeBackgroundPaletteEntry(3, 1, 0xD);
        writeAddress(0);
        enableBackgroundRendering();

        tickThroughScanline(1, 16);

        final int[] fb = ppu.framebuffer();
        for (int x = 0; x < 8; x++){
            assertEquals(0xA, fb[x], "top-left quadrant (all 8 pixels of its tile) must use group 0");
        }
        assertEquals(0xB, fb[16], "top-right quadrant (x=16,y=0) uses group 1");
        assertEquals(0xC, fb[16 * PPU.FRAMEBUFFER_WIDTH], "bottom-left quadrant (x=0,y=16) uses group 2");
        assertEquals(0xD, fb[16 * PPU.FRAMEBUFFER_WIDTH + 16], "bottom-right quadrant (x=16,y=16) uses group 3");
    }

    @Test
    public void universalBackgroundColourOverridesANonZeroAttributeGroup(){
        writeChrTilePixelRow0(0, 0x00, 0x00); //pixel value 0 (transparent) everywhere
        writeNametableTile(0, 0, 0);
        writeAttributeByte(0, 0, 0x55); //group1 for every quadrant
        writeBackgroundPaletteEntry(0, 0, 0x09); //the real backdrop, $3F00
        writeBackgroundPaletteEntry(1, 0, 0x15); //decoy at $3F04 - must never be selected
        writeBackgroundPaletteEntry(2, 0, 0x16); //decoy at $3F08
        writeBackgroundPaletteEntry(3, 0, 0x17); //decoy at $3F0C
        writeAddress(0); //reset v/t: the palette writes above left currentVramAddress pointing elsewhere
        enableBackgroundRendering();

        tickThroughScanline(1, 0);

        assertEquals(0x09, ppu.framebuffer()[0], "a transparent pixel always shows $3F00, regardless of the active palette group");
    }

    @Test
    public void disablingBackgroundRenderingShowsTheBackdropEverywhere(){
        writeChrTilePixelRow0(0, 0xFF, 0xFF); //pixel value 3 - would be clearly visible if shown
        writeNametableTile(0, 0, 0);
        writeBackgroundPaletteEntry(0, 0, 0x07);
        writeBackgroundPaletteEntry(0, 3, 0x2A);
        ppu.write(PPUMASK, 0); //background rendering left off

        tickThroughScanline(1, 0);

        final int[] fb = ppu.framebuffer();
        for (int x = 0; x < PPU.FRAMEBUFFER_WIDTH; x++){
            assertEquals(0x07, fb[x]);
        }
    }

    @Test
    public void leftEightPixelClipHidesTheBackgroundOnlyInThatRegion(){
        writeChrTilePixelRow0(0, 0xFF, 0xFF); //tile 0: pixel value 3
        writeChrTilePixelRow0(1, 0xFF, 0xFF); //tile 1: pixel value 3
        writeNametableTile(0, 0, 0);
        writeNametableTile(1, 0, 1);
        writeBackgroundPaletteEntry(0, 0, 0x01);
        writeBackgroundPaletteEntry(0, 3, 0x2B);
        writeAddress(0);
        ppu.write(PPUMASK, SHOW_BACKGROUND); //enabled, but left-8px clip bit left off

        tickThroughScanline(1, 0);

        final int[] fb = ppu.framebuffer();
        assertEquals(0x01, fb[7], "still clipped to the backdrop");
        assertEquals(0x2B, fb[8], "past the clip region, the real tile shows");
    }

    @Test
    public void fineXScrollShiftsTheTileBoundaryEarlierAcrossTiles(){
        writeChrTilePixelRow0(0, 0b10000000, 0x00); //tile 0: only pixel 0 is value 1, rest value 0
        writeChrTilePixelRow0(1, 0x00, 0xFF); //tile 1: pixel value 2 everywhere
        writeNametableTile(0, 0, 0);
        writeNametableTile(1, 0, 1);
        writeBackgroundPaletteEntry(0, 2, 0x2C);
        writeAddress(0); //reset v/t before staging the scroll below
        ppu.write(PPUSCROLL, 1); //fineX=1, coarseX=0
        ppu.write(PPUSCROLL, 0);
        enableBackgroundRendering();

        tickThroughScanline(1, 0);

        assertEquals(0x2C, ppu.framebuffer()[7],
                "fineX=1 shifts the tile-0/tile-1 boundary one pixel earlier, so column 7 already shows tile 1");
    }

    @Test
    public void coarseXScrollFromDollarTwoZeroZeroFiveSelectsADifferentStartingTile(){
        writeChrTilePixelRow0(5, 0xFF, 0x00); //tile A: pixel value 1
        writeChrTilePixelRow0(6, 0x00, 0xFF); //tile B: pixel value 2
        writeNametableTile(0, 0, 5);
        writeNametableTile(1, 0, 6);
        writeBackgroundPaletteEntry(0, 2, 0x0B);
        writeAddress(0); //reset v/t before staging the scroll below - v itself only picks it up via the pre-render hori-copy
        ppu.write(PPUSCROLL, 8); //coarseX=1: the viewport's left edge starts at nametable column 1
        ppu.write(PPUSCROLL, 0);
        enableBackgroundRendering();

        tickThroughScanline(1, 0);

        assertEquals(0x0B, ppu.framebuffer()[0], "screen column 0 should show tile B (nametable column 1), not tile A");
    }

    @Test
    public void coarseXIncrementWrapsAtThirtyOneAndTogglesTheNametableXBit(){
        writeAddress(31); //v = t = coarseX 31, everything else 0
        enableBackgroundRendering();

        tickTo(0, 0, 9); //past dot 8's coarse-X increment

        assertEquals(0, ppu.vramAddress() & 0x1F, "coarse X wraps to 0");
        assertTrue((ppu.vramAddress() & 0x0400) != 0, "the nametable-X-select bit toggles");
    }

    @Test
    public void fineYIncrementBelowSevenLeavesCoarseYUntouched(){
        writeAddress(10 * 32); //coarseY=10, fineY=0
        enableBackgroundRendering();

        tickThroughScanline(0, 0); //one dot-256 crossing

        assertEquals(1, (ppu.vramAddress() >> 12) & 0x07, "fine Y incremented");
        assertEquals(10, (ppu.vramAddress() >> 5) & 0x1F, "coarse Y untouched");
    }

    @Test
    public void fineYWrapAtCoarseYTwentyNineTogglesTheNametableYBit(){
        writeAddress(29 * 32); //coarseY=29, fineY=0
        enableBackgroundRendering();

        tickThroughScanline(0, 7); //8 dot-256 crossings: fineY 0->7, then the 8th wraps coarseY

        assertEquals(0, (ppu.vramAddress() >> 5) & 0x1F, "coarse Y wraps to 0");
        assertEquals(0, (ppu.vramAddress() >> 12) & 0x07, "fine Y resets to 0");
        assertTrue((ppu.vramAddress() & 0x0800) != 0, "row 29 is the real last row of tiles: the nametable-Y bit toggles");
    }

    @Test
    public void fineYWrapAtCoarseYThirtyOneDoesNotToggleTheNametableYBit(){
        writeAddress(31 * 32); //coarseY=31 (an out-of-bounds value a game deliberately set), fineY=0
        enableBackgroundRendering();

        tickThroughScanline(0, 7); //8 dot-256 crossings

        assertEquals(0, (ppu.vramAddress() >> 5) & 0x1F, "coarse Y wraps to 0");
        assertEquals(0, ppu.vramAddress() & 0x0800, "row 31 was never really on the next nametable, so no toggle");
    }

    @Test
    public void fineYWrapAtAMidRangeCoarseYJustIncrementsCoarseY(){
        //fine Y's top bit (worth 4) is unreachable via a direct $2006 write (real hardware always clears
        //it there too) - so to reach fineY=7, let it accumulate through 7 real dot-256 increments from a
        //reachable fineY=0 starting point, exactly like the coarseY 29/31 wrap tests below; the 8th
        //crossing (scanline 7) is the one that actually wraps
        writeAddress(10 * 32); //coarseY=10, fineY=0
        enableBackgroundRendering();

        tickThroughScanline(0, 7);

        assertEquals(11, (ppu.vramAddress() >> 5) & 0x1F, "a non-special coarse Y just increments");
        assertEquals(0, (ppu.vramAddress() >> 12) & 0x07, "fine Y resets to 0");
        assertEquals(0, ppu.vramAddress() & 0x0800, "not one of the special wrap rows, so no nametable toggle");
    }

    @Test
    public void horizontalCopyAtDotTwoFiveSevenCopiesOnlyCoarseXAndTheNametableXBit(){
        writeAddress(0x31E0); //v = t: coarseX=0, coarseY=15, fineY=3, nametable select=0
        ppu.write(PPUCTRL, 1); //t: nametable-X bit set
        ppu.write(PPUSCROLL, 40); //t: coarseX=5 (fineX=0) - v itself is untouched by $2005/$2000
        final int tAfterSetup = ppu.temporaryVramAddress();
        enableBackgroundRendering();

        tickTo(0, 0, 258); //just past dot 257's hori(v)=hori(t) - dot 256's own fine-Y increment also
        //legitimately fires in this window (see the dedicated fine-Y tests above), so this deliberately
        //doesn't assert fine Y stays put - only the fields hori-copy itself is documented to touch

        assertEquals(tAfterSetup & HORIZONTAL_SCROLL_MASK, ppu.vramAddress() & HORIZONTAL_SCROLL_MASK,
                "coarse X and the nametable-X bit are copied from t");
        assertEquals(15, (ppu.vramAddress() >> 5) & 0x1F, "coarse Y untouched by hori-copy");
    }

    @Test
    public void verticalCopyDoesNotHappenOnAnOrdinaryVisibleScanline(){
        writeAddress(0x31E0); //coarseY=15, nametable-Y bit=0
        ppu.write(PPUCTRL, 2); //t: nametable-Y bit set - if vert-copy wrongly fired here, v's would flip too
        ppu.write(PPUSCROLL, 0);
        ppu.write(PPUSCROLL, 163); //t: coarseY=20 (deliberately different from v's 15), fineY=3
        enableBackgroundRendering();

        tickThroughScanline(0, 0); //scanline 0's own dot 257 fires hori-copy, but never vert-copy

        //coarseY/nametable-Y are immune to a single non-wrapping dot-256 crossing (only fine Y visibly
        //moves there - see the fine-Y tests above), so unlike fine Y, these two staying at v's ORIGINAL
        //values (not jumping to t's deliberately-different ones) is a genuine proof that no
        //vert(v)=vert(t) copy happened
        assertEquals(15, (ppu.vramAddress() >> 5) & 0x1F, "coarse Y unchanged");
        assertEquals(0, ppu.vramAddress() & 0x0800, "nametable-Y bit unchanged");
    }

    @Test
    public void verticalCopyDuringPreRenderCopiesFineYCoarseYAndTheNametableYBit(){
        writeAddress(0x31E0);
        ppu.write(PPUCTRL, 2);
        ppu.write(PPUSCROLL, 0);
        ppu.write(PPUSCROLL, 123); //t: coarseY=15, fineY=3
        final int tAfterSetup = ppu.temporaryVramAddress();
        enableBackgroundRendering();

        tickTo(0, VBLANK_END_SCANLINE, 305); //just past pre-render's dot-280-304 vert(v)=vert(t) window

        //the copy unconditionally overwrites the whole vertical field from t, so it doesn't matter that
        //240 scanlines' worth of natural fine-Y/coarse-Y churn happened to v in between
        assertEquals(tAfterSetup & VERTICAL_SCROLL_MASK, ppu.vramAddress() & VERTICAL_SCROLL_MASK);
    }

    @Test
    public void renderingIsEnabledByEitherShowBackgroundOrShowSpritesNotJustBackground(){
        //real, non-blank tile data - not just relying on CHR/nametable defaults - so a bug that made
        //background pixels show up despite bit 3 being off would actually be visible in the assertion
        //below, rather than trivially matching an all-zero framebuffer either way
        writeChrTilePixelRow0(0, 0xFF, 0xFF); //pixel value 3
        writeNametableTile(0, 0, 0);
        writeBackgroundPaletteEntry(0, 3, 0x2E);
        writeAddress(0);
        ppu.write(PPUMASK, SHOW_SPRITES); //background itself is off, but "rendering" is still enabled

        tickThroughScanline(1, 0);

        assertEquals(0, ppu.framebuffer()[0], "background pixels stay backdrop since bit 3 is off, even though the shift registers hold real tile data");
    }

    @Test
    public void renderingDisabledEntirelyFreezesTheVRegister(){
        writeAddress(31); //coarseX=31, ready to wrap on the very first fetch group if the machinery ran
        ppu.write(PPUMASK, 0); //neither show-background nor show-sprites

        tickTo(0, 0, 9); //past where the coarse-X increment would fire if rendering were enabled

        assertEquals(31, ppu.vramAddress() & 0x1F, "coarse X must not move - the whole v-register pipeline is frozen");
    }

    @Test
    public void lastVisibleScanlineTwoThirtyNineStillRenders(){
        writeChrTileUniform(0, 0xFF, 0xFF); //pixel value 3 - tile 0 covers every nametable cell by default (0)
        writeBackgroundPaletteEntry(0, 3, 0x2F);
        writeAddress(0);
        enableBackgroundRendering();

        tickThroughScanline(1, 239);

        assertEquals(0x2F, ppu.framebuffer()[239 * PPU.FRAMEBUFFER_WIDTH], "scanline 239 is still a visible scanline, not off-by-one excluded");
    }

    @Test
    public void patternByteAddressUsesTheCorrectFineYRowNotAnAdjacentOne(){
        //row 0 and row 1 deliberately different - a fine-Y address miscomputation (e.g. the wrong shift
        //direction) would fetch the wrong row's bytes instead of just returning coincidentally-matching data
        writeAddress(0);
        ppu.write(PPUDATA, 0xFF); //tile 0 row 0 low plane: pixel value 1
        writeAddress(8);
        ppu.write(PPUDATA, 0x00); //row 0 high plane
        writeAddress(1);
        ppu.write(PPUDATA, 0x00); //tile 0 row 1 low plane
        writeAddress(9);
        ppu.write(PPUDATA, 0xFF); //row 1 high plane: pixel value 2
        writeBackgroundPaletteEntry(0, 1, 0x31);
        writeBackgroundPaletteEntry(0, 2, 0x32);
        writeAddress(0);
        enableBackgroundRendering();

        tickThroughScanline(1, 1);

        assertEquals(0x31, ppu.framebuffer()[0], "row 0's own pixel value");
        assertEquals(0x32, ppu.framebuffer()[PPU.FRAMEBUFFER_WIDTH], "row 1 must use row 1's CHR bytes, not row 0's");
    }

    @Test
    public void attributeAddressUsesTheCorrectCellNotAnAdjacentOne(){
        //two different 32x32px attribute cells (0,0) and (1,0), each with a tile referencing the same
        //pattern but a different palette group - an attribute-address miscomputation (e.g. the wrong
        //shift direction on the coarse X/Y terms) would read the wrong cell's byte
        writeChrTilePixelRow0(0, 0xFF, 0x00); //pixel value 1
        writeNametableTile(0, 0, 0); //cell (0,0): tile columns 0-3
        writeNametableTile(4, 0, 0); //cell (1,0): tile columns 4-7
        writeAttributeByte(0, 0, 0x00); //cell (0,0): group 0 everywhere
        writeAttributeByte(1, 0, 0xFF); //cell (1,0): group 3 everywhere
        writeBackgroundPaletteEntry(0, 1, 0x21);
        writeBackgroundPaletteEntry(3, 1, 0x23);
        writeAddress(0);
        enableBackgroundRendering();

        tickThroughScanline(1, 0);

        assertEquals(0x21, ppu.framebuffer()[0], "cell (0,0)'s own group");
        assertEquals(0x23, ppu.framebuffer()[32], "cell (1,0) (tile column 4, x=32) must use its own attribute byte, not cell (0,0)'s");
    }

    @Test
    public void frameReadyAndFramebufferAreBothCorrectWithRenderingActive(){
        //every one of tile 0's 8 rows (not just fine-Y 0): row 5's framebuffer pixel below is fed by
        //fine Y 5's own CHR row, not row 0's
        writeChrTileUniform(0, 0xFF, 0xFF);
        writeNametableTile(0, 0, 0);
        writeBackgroundPaletteEntry(0, 3, 0x2D);
        writeAddress(0);
        enableBackgroundRendering();

        tick(TICKS_UNTIL_VBLANK_START);

        assertTrue(ppu.consumeFrameReady());
        //row 5, not row 0: the very first frame's row 0 has no preceding pre-render prefetch to seed
        //it (a real, harmless startup artifact - see the cross-scanline continuity reasoning elsewhere
        //in this file), so pick a row that's guaranteed to already be correctly seeded by this point
        assertEquals(0x2D, ppu.framebuffer()[5 * PPU.FRAMEBUFFER_WIDTH]);
    }

    // --- Sprite rendering (Phase 5) ---

    @Test
    public void spritePixelAppearsAtItsOamXYPosition(){
        pushAllSpritesOffscreen();
        writeChrTileUniform(0, 0xFF, 0x00); //pixel value 1 everywhere
        writeSpritePaletteEntry(0, 1, 0x27);
        writeSprite(0, 20, 0, 0x00, 10); //OAM Y is "top row minus one" - this sprite's first row is 21
        enableSpriteRendering();

        tickThroughScanline(1, 21);

        assertEquals(0x27, ppu.framebuffer()[21 * PPU.FRAMEBUFFER_WIDTH + 10]);
        assertEquals(0, ppu.framebuffer()[21 * PPU.FRAMEBUFFER_WIDTH + 9], "one column left of the sprite must stay backdrop");
        assertEquals(0, ppu.framebuffer()[21 * PPU.FRAMEBUFFER_WIDTH + 18], "one column past the sprite's 8px width must stay backdrop");
    }

    @Test
    public void spriteNeverAppearsOnScanlineZero(){
        pushAllSpritesOffscreen();
        writeChrTileUniform(0, 0xFF, 0x00); //pixel value 1 everywhere
        writeSpritePaletteEntry(0, 1, 0x11);
        writeSprite(0, 0, 0, 0x00, 0); //Y=0 is the minimum possible OAM Y
        enableSpriteRendering();

        tickThroughScanline(1, 0);

        assertEquals(0, ppu.framebuffer()[0], "real hardware never displays a sprite on the first line of the picture, regardless of Y");
    }

    @Test
    public void spriteUsesItsOwnAttributePaletteGroupNotAlwaysGroupZero(){
        pushAllSpritesOffscreen();
        writeChrTileUniform(0, 0xFF, 0x00); //pixel value 1 everywhere
        writeSpritePaletteEntry(2, 1, 0x1B);
        writeSprite(0, 0, 0, 0x02, 0); //attribute 0x02: palette group 2; Y=0 -> first row is 1
        enableSpriteRendering();

        tickThroughScanline(1, 1);

        assertEquals(0x1B, ppu.framebuffer()[PPU.FRAMEBUFFER_WIDTH], "attribute bits 0-1 must select palette group 2, not group 0");
    }

    @Test
    public void spriteStillRendersOnTheLastVisibleScanlineTwoThirtyNine(){
        pushAllSpritesOffscreen();
        writeChrTileUniform(0, 0xFF, 0x00);
        writeSpritePaletteEntry(0, 1, 0x11);
        writeSprite(0, 238, 0, 0x00, 0); //Y=238 -> first (only, for this test) visible row is 239
        enableSpriteRendering();

        tickThroughScanline(1, 239);

        assertEquals(0x11, ppu.framebuffer()[239 * PPU.FRAMEBUFFER_WIDTH], "scanline 239 is still a visible scanline, not off-by-one excluded");
    }

    @Test
    public void spriteOnlyAppearsForItsOwnEightRowRange(){
        pushAllSpritesOffscreen();
        writeChrTileUniform(0, 0xFF, 0x00); //pixel value 1 everywhere
        writeSpritePaletteEntry(0, 1, 0x27);
        writeSprite(0, 20, 0, 0x00, 10); //OAM Y is "top row minus one" - visible rows are 21-28
        enableSpriteRendering();

        tickThroughScanline(1, 20);
        assertEquals(0, ppu.framebuffer()[20 * PPU.FRAMEBUFFER_WIDTH + 10], "row above the sprite's first row must stay backdrop");

        tickThroughScanline(1, 28);
        assertEquals(0x27, ppu.framebuffer()[28 * PPU.FRAMEBUFFER_WIDTH + 10], "row 28 is the sprite's 8th (last) row");

        tickThroughScanline(1, 29);
        assertEquals(0, ppu.framebuffer()[29 * PPU.FRAMEBUFFER_WIDTH + 10], "row 29 is past the sprite's 8 rows");
    }

    @Test
    public void frontPrioritySpriteDrawsOverAnOpaqueBackgroundPixel(){
        pushAllSpritesOffscreen();
        writeChrTileUniform(0, 0xFF, 0xFF); //background tile: pixel value 3 everywhere
        writeChrTileUniform(1, 0xFF, 0x00); //sprite tile: pixel value 1 everywhere
        writeNametableTile(0, 0, 0);
        writeBackgroundPaletteEntry(0, 3, 0x11);
        writeSpritePaletteEntry(0, 1, 0x22);
        writeSprite(0, 0, 1, 0x00, 0); //attribute 0x00: front priority; Y=0 -> first row is 1
        writeAddress(0);
        enableBackgroundAndSpriteRendering();

        tickThroughScanline(1, 1);

        assertEquals(0x22, ppu.framebuffer()[PPU.FRAMEBUFFER_WIDTH], "a front-priority sprite must win over an opaque background pixel");
    }

    @Test
    public void behindPrioritySpriteHidesBehindAnOpaqueBackgroundPixel(){
        pushAllSpritesOffscreen();
        writeChrTileUniform(0, 0xFF, 0xFF); //background tile: pixel value 3 everywhere
        writeChrTileUniform(1, 0xFF, 0x00); //sprite tile: pixel value 1 everywhere
        writeNametableTile(0, 0, 0);
        writeBackgroundPaletteEntry(0, 3, 0x11);
        writeSpritePaletteEntry(0, 1, 0x22);
        writeSprite(0, 0, 1, SPRITE_PRIORITY_BEHIND_BACKGROUND, 0); //Y=0 -> first row is 1
        writeAddress(0);
        enableBackgroundAndSpriteRendering();

        tickThroughScanline(1, 1);

        assertEquals(0x11, ppu.framebuffer()[PPU.FRAMEBUFFER_WIDTH], "a behind-priority sprite must lose to an opaque background pixel");
    }

    @Test
    public void behindPrioritySpriteStillShowsOverATransparentBackgroundPixel(){
        pushAllSpritesOffscreen();
        writeChrTileUniform(0, 0x00, 0x00); //background tile: pixel value 0 (transparent) everywhere
        writeChrTileUniform(1, 0xFF, 0x00); //sprite tile: pixel value 1 everywhere
        writeNametableTile(0, 0, 0);
        writeSpritePaletteEntry(0, 1, 0x22);
        writeSprite(0, 0, 1, SPRITE_PRIORITY_BEHIND_BACKGROUND, 0); //Y=0 -> first row is 1
        writeAddress(0);
        enableBackgroundAndSpriteRendering();

        tickThroughScanline(1, 1);

        assertEquals(0x22, ppu.framebuffer()[PPU.FRAMEBUFFER_WIDTH], "the behind-priority bit only loses to an *opaque* background pixel");
    }

    @Test
    public void spriteZeroHitFlagSetsOnOverlapOfOpaqueSpriteAndBackground(){
        pushAllSpritesOffscreen();
        writeChrTileUniform(0, 0xFF, 0xFF); //background tile: pixel value 3 everywhere
        writeChrTileUniform(1, 0xFF, 0x00); //sprite tile: pixel value 1 everywhere
        writeNametableTile(0, 0, 0);
        writeBackgroundPaletteEntry(0, 3, 0x01);
        writeSpritePaletteEntry(0, 1, 0x02);
        writeSprite(0, 0, 1, 0x00, 0); //Y=0 -> first row is 1
        writeAddress(0);
        enableBackgroundAndSpriteRendering();

        tickThroughScanline(1, 1);

        assertEquals(SPRITE_ZERO_HIT_BIT, ppu.read(PPUSTATUS) & SPRITE_ZERO_HIT_BIT);
    }

    @Test
    public void spriteZeroHitFlagDoesNotSetForANonZeroIndexSprite(){
        pushAllSpritesOffscreen();
        writeChrTileUniform(0, 0xFF, 0xFF); //background tile: pixel value 3 everywhere
        writeChrTileUniform(1, 0xFF, 0x00); //sprite tile: pixel value 1 everywhere
        writeNametableTile(0, 0, 0);
        writeBackgroundPaletteEntry(0, 3, 0x01);
        writeSpritePaletteEntry(0, 1, 0x02);
        writeSprite(0, 200, 1, 0x00, 0); //OAM sprite 0 kept well out of range this scanline
        writeSprite(1, 0, 1, 0x00, 0); //the overlapping sprite is index 1, not index 0; Y=0 -> first row is 1
        writeAddress(0);
        enableBackgroundAndSpriteRendering();

        tickThroughScanline(1, 1);

        assertEquals(0, ppu.read(PPUSTATUS) & SPRITE_ZERO_HIT_BIT, "only OAM index 0 can set the sprite-0-hit flag");
    }

    @Test
    public void spriteZeroHitFlagStaysClearAtColumnTwoFiftyFive(){
        pushAllSpritesOffscreen();
        //background is transparent everywhere except tile column 31 (pixels 248-255), which is opaque only
        //at its own rightmost pixel (x=255) - isolates the x=255 exclusion so an *earlier* opaque overlap
        //(e.g. x=248) can't set the flag before the dot we actually care about is ever reached
        writeChrTileUniform(0, 0x00, 0x00); //background tile 0 (the nametable default): transparent
        writeChrTileUniform(2, 0b00000001, 0x00); //background tile 2: opaque only at its offset 7
        writeChrTileUniform(1, 0xFF, 0x00); //sprite tile: pixel value 1 everywhere
        writeNametableTile(31, 0, 2); //tile column 31 covers background pixels 248-255
        writeBackgroundPaletteEntry(0, 1, 0x01);
        writeSpritePaletteEntry(0, 1, 0x02);
        writeSprite(0, 0, 1, 0x00, 248); //sprite's last column (offset 7) lands exactly on x=255; Y=0 -> first row is 1
        writeAddress(0);
        enableBackgroundAndSpriteRendering();

        tickThroughScanline(1, 1);

        assertEquals(0, ppu.read(PPUSTATUS) & SPRITE_ZERO_HIT_BIT, "real hardware never sets sprite-0-hit at x=255");
    }

    @Test
    public void spriteZeroHitFlagDoesNotSetWithoutBothBackgroundAndSpritesEnabled(){
        pushAllSpritesOffscreen();
        writeChrTileUniform(1, 0xFF, 0x00); //sprite tile: pixel value 1 everywhere
        writeSpritePaletteEntry(0, 1, 0x02);
        writeSprite(0, 0, 1, 0x00, 0); //Y=0 -> first row is 1
        enableSpriteRendering(); //background rendering deliberately left off

        tickThroughScanline(1, 1);

        assertEquals(0, ppu.read(PPUSTATUS) & SPRITE_ZERO_HIT_BIT);
    }

    @Test
    public void spriteZeroHitFlagClearsAtThePreRenderScanline(){
        pushAllSpritesOffscreen();
        writeChrTileUniform(0, 0xFF, 0xFF);
        writeChrTileUniform(1, 0xFF, 0x00);
        writeNametableTile(0, 0, 0);
        writeBackgroundPaletteEntry(0, 3, 0x01);
        writeSpritePaletteEntry(0, 1, 0x02);
        writeSprite(0, 0, 1, 0x00, 0); //Y=0 -> first row is 1
        writeAddress(0);
        enableBackgroundAndSpriteRendering();

        tickThroughScanline(1, 1);
        assertEquals(SPRITE_ZERO_HIT_BIT, ppu.read(PPUSTATUS) & SPRITE_ZERO_HIT_BIT, "hit flag must be set right after the overlap renders");

        tickTo(1, VBLANK_END_SCANLINE, 2); //just past the pre-render scanline's dot-1 flag clear
        assertEquals(0, ppu.read(PPUSTATUS) & SPRITE_ZERO_HIT_BIT, "the pre-render scanline must clear the hit flag for the next frame");
    }

    @Test
    public void onlyEightSpritesRenderPerScanlineAndTheNinthSetsOverflow(){
        pushAllSpritesOffscreen();
        writeChrTileUniform(0, 0xFF, 0x00); //pixel value 1 everywhere
        writeSpritePaletteEntry(0, 1, 0x11);
        for (int i = 0; i < 9; i++){
            writeSprite(i, 0, 0, 0x00, i * 8); //9 sprites, same row, non-overlapping columns; Y=0 -> first row is 1
        }
        enableSpriteRendering();

        tickThroughScanline(1, 1);

        for (int i = 0; i < 8; i++){
            assertEquals(0x11, ppu.framebuffer()[PPU.FRAMEBUFFER_WIDTH + i * 8], "sprite " + i + " is within the 8-sprite-per-scanline limit");
        }
        assertEquals(0, ppu.framebuffer()[PPU.FRAMEBUFFER_WIDTH + 8 * 8], "the 9th in-range sprite (OAM-index order) must not render");
        assertEquals(SPRITE_OVERFLOW_BIT, ppu.read(PPUSTATUS) & SPRITE_OVERFLOW_BIT, "a 9th in-range sprite must set the overflow flag");
    }

    @Test
    public void overflowFlagStaysClearWithEightOrFewerSpritesInRange(){
        pushAllSpritesOffscreen();
        writeChrTileUniform(0, 0xFF, 0x00);
        writeSpritePaletteEntry(0, 1, 0x11);
        for (int i = 0; i < 8; i++){
            writeSprite(i, 0, 0, 0x00, i * 8); //Y=0 -> first row is 1
        }
        enableSpriteRendering();

        tickThroughScanline(1, 1);

        assertEquals(0, ppu.read(PPUSTATUS) & SPRITE_OVERFLOW_BIT);
    }

    @Test
    public void spriteOverflowFlagClearsAtThePreRenderScanline(){
        pushAllSpritesOffscreen();
        writeChrTileUniform(0, 0xFF, 0x00);
        writeSpritePaletteEntry(0, 1, 0x11);
        for (int i = 0; i < 9; i++){
            writeSprite(i, 0, 0, 0x00, i * 8); //9 sprites, same row, non-overlapping columns; Y=0 -> first row is 1
        }
        enableSpriteRendering();

        tickThroughScanline(1, 1);
        assertEquals(SPRITE_OVERFLOW_BIT, ppu.read(PPUSTATUS) & SPRITE_OVERFLOW_BIT, "overflow flag must be set right after a 9th in-range sprite is evaluated");

        tickTo(1, VBLANK_END_SCANLINE, 2); //just past the pre-render scanline's dot-1 flag clear
        assertEquals(0, ppu.read(PPUSTATUS) & SPRITE_OVERFLOW_BIT, "the pre-render scanline must clear the overflow flag for the next frame");
    }

    @Test
    public void spriteFetchPerformsTheSameTotalChrReadsWhetherSlotsAreRealOrDummy(){
        //isolating the sprite-fetch dot's own read count from backgroundStep()'s own, unrelated CHR
        //reads (which run every scanline regardless of sprite content, at a cadence that can coincide
        //with dot 257 in the same CPU tick) isn't reliable via a narrow before/after window - instead,
        //compare two scanlines' *whole-scanline* totals, which cancels the identical background
        //contribution from both and isolates just the sprite-fetch difference.
        pushAllSpritesOffscreen(); //0 sprites in range anywhere
        enableSpriteRendering();
        tickThroughScanline(1, 0);
        final int beforeZeroReal = mapper.readChrCallCount;
        tickThroughScanline(1, 1); //0 real sprites -> all 8 slots must be dummy fetches
        final int zeroRealSpriteReads = mapper.readChrCallCount - beforeZeroReal;

        for (int i = 0; i < 8; i++){
            writeSprite(i, 0, 0, 0x00, i * 8); //8 real sprites now in range; Y=0 -> visible on the next scanline
        }
        final int beforeEightReal = mapper.readChrCallCount;
        tickThroughScanline(1, 2); //8 real sprites -> no dummy fetches needed
        final int eightRealSpriteReads = mapper.readChrCallCount - beforeEightReal;

        assertEquals(zeroRealSpriteReads, eightRealSpriteReads, "a scanline with 0 real sprites (8 "
                + "dummy fetches) and one with 8 real sprites (0 dummy fetches) must perform the exact "
                + "same total number of CHR reads - real hardware always fetches all 8 sprite slots "
                + "every scanline, real or dummy, and Mmc3Mapper's IRQ counter depends on the resulting "
                + "once-per-scanline A12 edge even when a scanline has fewer than 8 real sprites");
    }

    @Test
    public void unflippedSpriteKeepsThePixelPatternAsFetched(){
        pushAllSpritesOffscreen();
        //a 2-bit-wide pattern, not a single bit: distinguishes a genuine flip from a no-op mutation of
        //the flip check (a single-bit pattern can't, since reversing one isolated bit and leaving it
        //alone are only distinguishable by *where* the bit ends up, which this still checks, but a wider
        //pattern also rules out a broken bit-reversal that happens to round-trip a lone bit correctly)
        writeChrTilePixelRow0(0, 0b11000000, 0x00); //offsets 0-1: pixel value 1, offsets 2-7: pixel value 0
        writeSpritePaletteEntry(0, 1, 0x11);
        writeSprite(0, 0, 0, 0x00, 0); //no flip; Y=0 -> first row is 1
        enableSpriteRendering();

        tickThroughScanline(1, 1);

        assertEquals(0x11, ppu.framebuffer()[PPU.FRAMEBUFFER_WIDTH]);
        assertEquals(0x11, ppu.framebuffer()[PPU.FRAMEBUFFER_WIDTH + 1]);
        assertEquals(0, ppu.framebuffer()[PPU.FRAMEBUFFER_WIDTH + 7], "unflipped: offset 7 must stay transparent");
    }

    @Test
    public void horizontalFlipReversesThePixelOrder(){
        pushAllSpritesOffscreen();
        writeChrTilePixelRow0(0, 0b11000000, 0x00); //offsets 0-1: pixel value 1, offsets 2-7: pixel value 0
        writeSpritePaletteEntry(0, 1, 0x11);
        writeSprite(0, 0, 0, SPRITE_FLIP_HORIZONTAL, 0); //Y=0 -> first row is 1
        enableSpriteRendering();

        tickThroughScanline(1, 1);

        assertEquals(0, ppu.framebuffer()[PPU.FRAMEBUFFER_WIDTH], "flipped: offset 0 must now be transparent");
        assertEquals(0x11, ppu.framebuffer()[PPU.FRAMEBUFFER_WIDTH + 6], "flipped: offset 6 must now show what was originally offset 1's pixel");
        assertEquals(0x11, ppu.framebuffer()[PPU.FRAMEBUFFER_WIDTH + 7], "flipped: offset 7 must now show what was originally offset 0's pixel");
    }

    @Test
    public void verticalFlipReversesTheRowOrder(){
        pushAllSpritesOffscreen();
        writeAddress(0);
        ppu.write(PPUDATA, 0xFF); //tile 0 row 0 low plane: pixel value 1
        writeAddress(8);
        ppu.write(PPUDATA, 0x00); //row 0 high plane
        writeAddress(7);
        ppu.write(PPUDATA, 0x00); //tile 0 row 7 low plane
        writeAddress(15);
        ppu.write(PPUDATA, 0xFF); //row 7 high plane: pixel value 2
        writeSpritePaletteEntry(0, 1, 0x11);
        writeSpritePaletteEntry(0, 2, 0x12);
        writeSprite(0, 0, 0, SPRITE_FLIP_VERTICAL, 0); //Y=0 -> visible rows 1-8

        enableSpriteRendering();
        tickThroughScanline(1, 1);
        assertEquals(0x12, ppu.framebuffer()[PPU.FRAMEBUFFER_WIDTH], "on-screen row 1 (sprite's top row) must show the tile's row 7 data, flipped");

        tickThroughScanline(1, 8);
        assertEquals(0x11, ppu.framebuffer()[8 * PPU.FRAMEBUFFER_WIDTH], "on-screen row 8 (sprite's last row) must show the tile's row 0 data, flipped");
    }

    @Test
    public void tallSpriteStacksTwoTilesVertically(){
        pushAllSpritesOffscreen();
        ppu.write(PPUCTRL, TALL_SPRITES);
        writeChrTileUniform(4, 0xFF, 0x00); //top tile (even index 4): pixel value 1
        writeChrTileUniform(5, 0x00, 0xFF); //bottom tile (odd index 5): pixel value 2
        writeSpritePaletteEntry(0, 1, 0x13);
        writeSpritePaletteEntry(0, 2, 0x14);
        writeSprite(0, 0, 4, 0x00, 0); //tile index 4: top=4, bottom=5; Y=0 -> visible rows 1-16

        enableSpriteRendering();
        tickThroughScanline(1, 1);
        assertEquals(0x13, ppu.framebuffer()[PPU.FRAMEBUFFER_WIDTH], "rows 1-8 (top half) must use the even tile");

        tickThroughScanline(1, 9);
        assertEquals(0x14, ppu.framebuffer()[9 * PPU.FRAMEBUFFER_WIDTH], "rows 9-16 (bottom half) must use the odd tile");
    }

    @Test
    public void tallSpritePatternTableComesFromTheTileIndexLowBitNotPpuctrl(){
        pushAllSpritesOffscreen();
        ppu.write(PPUCTRL, TALL_SPRITES); //sprite-pattern-table-select bit (0x08) deliberately left 0
        writeAddress(0x1000 + 4 * 16); //top tile (4) written into the $1000 half
        ppu.write(PPUDATA, 0xFF);
        writeAddress(0x1000 + 4 * 16 + 8);
        ppu.write(PPUDATA, 0x00);
        writeSpritePaletteEntry(0, 1, 0x15);
        writeSprite(0, 0, 5, 0x00, 0); //tile index 5 (odd) -> $1000 half; top=4, bottom=5; Y=0 -> first row is 1

        enableSpriteRendering();
        tickThroughScanline(1, 1);

        assertEquals(0x15, ppu.framebuffer()[PPU.FRAMEBUFFER_WIDTH], "the tile index's own low bit, not PPUCTRL bit 3, selects the pattern table in tall mode");
    }

    @Test
    public void shortSpritePatternTableSelectedByPpuctrlBitThree(){
        pushAllSpritesOffscreen();
        ppu.write(PPUCTRL, SPRITE_PATTERN_TABLE_SELECT);
        writeAddress(0x1000); //tile 0 written into the $1000 half
        ppu.write(PPUDATA, 0xFF);
        writeAddress(0x1000 + 8);
        ppu.write(PPUDATA, 0x00);
        writeSpritePaletteEntry(0, 1, 0x16);
        writeSprite(0, 0, 0, 0x00, 0); //Y=0 -> first row is 1

        enableSpriteRendering();
        tickThroughScanline(1, 1);

        assertEquals(0x16, ppu.framebuffer()[PPU.FRAMEBUFFER_WIDTH]);
    }

    @Test
    public void spritesInTheLeftEightPixelsAreClippedWhenTheirShowLeftBitIsOff(){
        pushAllSpritesOffscreen();
        writeChrTileUniform(0, 0xFF, 0x00);
        writeSpritePaletteEntry(0, 1, 0x17);
        writeSprite(0, 0, 0, 0x00, 3); //x=3, inside the left-8px clip region; Y=0 -> first row is 1
        ppu.write(PPUMASK, SHOW_SPRITES); //SHOW_SPRITES_LEFT deliberately not set

        tickThroughScanline(1, 1);

        assertEquals(0, ppu.framebuffer()[PPU.FRAMEBUFFER_WIDTH + 3], "the left-8px clip must hide sprites there when their show-left bit is off");
    }

    @Test
    public void spriteRenderingDisabledLeavesTheFramebufferAtBackdrop(){
        pushAllSpritesOffscreen();
        writeChrTileUniform(0, 0xFF, 0x00);
        writeSpritePaletteEntry(0, 1, 0x17);
        writeSprite(0, 0, 0, 0x00, 0);
        ppu.write(PPUMASK, 0); //neither background nor sprites enabled

        tickThroughScanline(1, 0);

        assertEquals(0, ppu.framebuffer()[0]);
    }

    @Test
    public void lowerOamIndexWinsPriorityOverAHigherIndexAtTheSameSlotPosition(){
        pushAllSpritesOffscreen();
        writeChrTileUniform(0, 0xFF, 0x00); //sprite tile: pixel value 1 everywhere
        writeSpritePaletteEntry(0, 1, 0x18);
        writeSpritePaletteEntry(1, 1, 0x19);
        writeSprite(0, 0, 0, 0x00, 0); //palette group 0; Y=0 -> first row is 1
        writeSprite(1, 0, 0, 0x01, 0); //same X/Y, palette group 1 - would show a different colour if it won
        enableSpriteRendering();

        tickThroughScanline(1, 1);

        assertEquals(0x18, ppu.framebuffer()[PPU.FRAMEBUFFER_WIDTH], "the lower OAM index must win when two sprites overlap the same pixel");
    }

    private void verifyChrByte(final int address, final int expectedValue){
        writeAddress(address);
        ppu.read(PPUDATA); //prime the read buffer
        assertEquals(expectedValue, ppu.read(PPUDATA));
    }

    private void writeAddress(final int address){
        ppu.write(PPUADDR, (address >> 8) & 0xFF);
        ppu.write(PPUADDR, address & 0xFF);
    }

    /** Writes one 8x8 tile's fine-Y-0 row (both bitplane bytes) via real $2006/$2007 writes - the only row these tests need. */
    private void writeChrTilePixelRow0(final int tileId, final int lowPlaneByte, final int highPlaneByte){
        final int tileBase = tileId * 16;
        writeAddress(tileBase);
        ppu.write(PPUDATA, lowPlaneByte);
        writeAddress(tileBase + 8);
        ppu.write(PPUDATA, highPlaneByte);
    }

    /** Writes the same pixel row to all 8 fine-Y rows of a tile - for tests that check a scanline whose fine Y isn't 0. */
    private void writeChrTileUniform(final int tileId, final int lowPlaneByte, final int highPlaneByte){
        final int tileBase = tileId * 16;
        for (int fineY = 0; fineY < 8; fineY++){
            writeAddress(tileBase + fineY);
            ppu.write(PPUDATA, lowPlaneByte);
            writeAddress(tileBase + 8 + fineY);
            ppu.write(PPUDATA, highPlaneByte);
        }
    }

    /** Writes a tile ID into logical nametable 0 at (col, row). */
    private void writeNametableTile(final int col, final int row, final int tileId){
        writeAddress(0x2000 + row * 32 + col);
        ppu.write(PPUDATA, tileId);
    }

    /** Writes an attribute byte for logical nametable 0's (attrCol, attrRow) 32x32px cell (0-7 each). */
    private void writeAttributeByte(final int attrCol, final int attrRow, final int value){
        writeAddress(0x23C0 + attrRow * 8 + attrCol);
        ppu.write(PPUDATA, value);
    }

    /** Writes one background palette entry: group 0-3, entry 0-3 (entry 0 of every group aliases $3F00, see the universal-backdrop tests). */
    private void writeBackgroundPaletteEntry(final int group, final int entry, final int colorIndex){
        writeAddress(0x3F00 + group * 4 + entry);
        ppu.write(PPUDATA, colorIndex);
    }

    private void enableBackgroundRendering(){
        ppu.write(PPUMASK, SHOW_BACKGROUND | SHOW_BACKGROUND_LEFT);
    }

    private void enableSpriteRendering(){
        ppu.write(PPUMASK, SHOW_SPRITES | SHOW_SPRITES_LEFT);
    }

    private void enableBackgroundAndSpriteRendering(){
        ppu.write(PPUMASK, SHOW_BACKGROUND | SHOW_BACKGROUND_LEFT | SHOW_SPRITES | SHOW_SPRITES_LEFT);
    }

    /** Writes one sprite palette entry ($3F10-$3F1F): group 0-3, entry 0-3. */
    private void writeSpritePaletteEntry(final int group, final int entry, final int colorIndex){
        writeAddress(0x3F10 + group * 4 + entry);
        ppu.write(PPUDATA, colorIndex);
    }

    /** Writes one OAM sprite entry (4 bytes) via real $2003/$2004 writes. */
    private void writeSprite(final int index, final int y, final int tileIndex, final int attributes, final int x){
        ppu.write(OAMADDR, index * 4);
        ppu.write(OAMDATA, y);
        ppu.write(OAMDATA, tileIndex);
        ppu.write(OAMDATA, attributes);
        ppu.write(OAMDATA, x);
    }

    /**
     * Moves every OAM sprite's Y to 255 (off-screen for every real scanline) so a fresh PPU's
     * all-zero OAM - which would otherwise put 64 phantom sprites in range at Y=0 - can't contaminate
     * a sprite test that only cares about a handful of explicitly-written sprites.
     */
    private void pushAllSpritesOffscreen(){
        ppu.write(OAMADDR, 0);
        for (int i = 0; i < 64; i++){
            ppu.write(OAMDATA, 0xFF);
            ppu.write(OAMDATA, 0);
            ppu.write(OAMDATA, 0);
            ppu.write(OAMDATA, 0);
        }
    }

    /**
     * Ticks from a fresh (dot 0, scanline 0) start to at-or-just-past the given absolute frame/
     * scanline/dot - safe to call more than once per test, each call only ticking the remaining delta.
     * Landing a dot or two past the exact target (ceiling division, same reasoning as
     * {@code TICKS_UNTIL_VBLANK_START}) is fine everywhere this is used: every call site targets "has
     * this dot's effect already happened", never an exact mid-scanline instant - the PPU's own dot
     * granularity is only ever observable in multiples of {@link com.rox.ppu.PPU.FrameTiming#DOTS_PER_CPU_CYCLE}
     * anyway, exactly like a real CPU polling it.
     */
    private void tickTo(final int frame, final int scanline, final int dot){
        final long targetDot = (long) SCANLINES_PER_FRAME * DOTS_PER_SCANLINE * frame
                + (long) scanline * DOTS_PER_SCANLINE + dot;
        final long targetTicks = (targetDot + DOTS_PER_CPU_CYCLE - 1) / DOTS_PER_CPU_CYCLE;
        final long delta = targetTicks - ticksIssued;
        if (delta > 0){
            tick((int) delta);
            ticksIssued = targetTicks;
        }
    }

    /** Ticks past the end of the given scanline (dot 341), guaranteeing every one of its pixels (dots 1-256) was drawn. */
    private void tickThroughScanline(final int frame, final int scanline){
        tickTo(frame, scanline + 1, 0);
    }

    // --- snapshot/restore ---

    /**
     * Background tiles, 10 sprites on one line (so sprite overflow sets) including sprite 0 over an
     * opaque background pixel (so sprite-0 hit sets), fine/coarse scroll, NMI enabled, both layers on.
     */
    private void buildBusyScene(){
        writeChrTileUniform(1, 0xF0, 0x0F); //every pixel opaque, so sprite 0 is guaranteed to hit
        writeChrTileUniform(3, 0x3C, 0xC3);
        writeChrTileUniform(2, 0xFF, 0xAA);
        for (int row = 0; row < 30; row++){
            for (int col = 0; col < 32; col++){
                writeNametableTile(col, row, (col + row) % 2 == 0 ? 1 : 3);
            }
        }
        writeAttributeByte(1, 3, 0xE4);
        for (int group = 0; group < 4; group++){
            for (int entry = 1; entry < 4; entry++){
                writeBackgroundPaletteEntry(group, entry, group * 4 + entry);
                writeSpritePaletteEntry(group, entry, 0x20 + group * 4 + entry);
            }
        }
        pushAllSpritesOffscreen();
        for (int sprite = 0; sprite < 10; sprite++){
            writeSprite(sprite, 100, 2, sprite % 4 | (sprite % 2 == 0 ? SPRITE_FLIP_HORIZONTAL : SPRITE_FLIP_VERTICAL), 8 + sprite * 20);
        }
        ppu.write(PPUSCROLL, 0x0B); //coarse X 1, fine X 3
        ppu.write(PPUSCROLL, 0x05);
        ppu.write(PPUCTRL, NMI_ENABLE);
        enableBackgroundAndSpriteRendering();
    }

    /** Restores {@link #ppu}'s current state into a fresh PPU, then runs both for a frame and a bit, checking they never drift apart. */
    private void assertRestoredPpuRunsInLockstep(){
        final PPU restored = freshPpuSharingChr();
        restored.restore(ppu.snapshot());
        assertRecordsEqual(ppu.snapshot(), restored.snapshot());

        final int ticksPerFrame = SCANLINES_PER_FRAME * DOTS_PER_SCANLINE / DOTS_PER_CPU_CYCLE;
        for (int i = 0; i < ticksPerFrame + 1000; i++){
            ppu.tick();
            restored.tick();
            assertEquals(ppu.consumeNmiEdge(), restored.consumeNmiEdge(), "NMI edge at tick " + i);
            assertEquals(ppu.consumeFrameReady(), restored.consumeFrameReady(), "frame-ready at tick " + i);
        }
        assertRecordsEqual(ppu.snapshot(), restored.snapshot());
        //a whole frame has been redrawn since the restore, so even the framebuffer (not in the snapshot) agrees
        assertArrayEquals(ppu.framebuffer(), restored.framebuffer());
    }

    @Test
    public void restoredMidScanlineWithSpritesInFlightRunsInLockstep(){
        buildBusyScene();
        tickTo(1, 101, 150); //sprites on this line already evaluated and part-drawn
        final PpuSnapshot.SpritePipeline sprites = ppu.snapshot().sprites();
        assertTrue(sprites.spriteOverflow() && sprites.spriteZeroHitFlag() && sprites.activeSpriteCount() == 8,
                "test setup: expected a full, overflowing sprite line with a sprite-0 hit");

        assertRestoredPpuRunsInLockstep();
    }

    @Test
    public void restoredInVblankWithLatchesAndPendingFlagsSetRunsInLockstep(){
        buildBusyScene();
        tickTo(1, 241, 10); //vblank: NMI edge pending, frame ready, neither consumed yet
        writeAddress(0x0010);
        ppu.read(PPUDATA); //read buffer now holds CHR byte $0010
        ppu.write(PPUADDR, 0x21); //write toggle left mid-pair
        ppu.writeOamDma(new int[256]); //OAM DMA pending, stall not yet consumed
        final PpuSnapshot.Timing timing = ppu.snapshot().timing();
        assertTrue(timing.vblankFlag() && timing.nmiEdgePending() && timing.frameReady() && timing.oamDmaPending(),
                "test setup: expected vblank with every one-shot flag still set");

        assertRestoredPpuRunsInLockstep();
    }

    @Test
    public void snapshotArraysAreCopiesNotLiveViews(){
        final PpuSnapshot snapshot = ppu.snapshot();

        writeSprite(0, 1, 2, 3, 4);
        writeNametableTile(0, 0, 9);
        writeBackgroundPaletteEntry(0, 1, 0x11);

        assertEquals(0, snapshot.oam()[0]);
        assertEquals(0, snapshot.nametableRam()[0]);
        assertEquals(0, snapshot.paletteRam()[1]);
    }

    @Test
    public void restoreRejectsWronglySizedArrays(){
        final PpuSnapshot valid = ppu.snapshot();
        final PpuSnapshot.SpritePipeline s = valid.sprites();

        assertThrows(IllegalArgumentException.class, () -> ppu.restore(new PpuSnapshot(new int[10], valid.nametableRam(),
                valid.paletteRam(), valid.timing(), valid.registers(), valid.background(), s)));
        assertThrows(IllegalArgumentException.class, () -> ppu.restore(new PpuSnapshot(valid.oam(), valid.nametableRam(),
                valid.paletteRam(), valid.timing(), valid.registers(), valid.background(),
                new PpuSnapshot.SpritePipeline(s.secondaryOam(), s.secondaryOamCount(), s.secondaryOamSpriteZeroSlot(),
                        s.spriteOverflow(), s.spriteZeroHitFlag(), s.patternLowBytes(), s.patternHighBytes(),
                        s.attributes(), s.xPositions(), new boolean[3], s.activeSpriteCount()))));
    }

    /** {@code snapshot} with just one of its arrays, named by {@code which}, one element too short. */
    private static PpuSnapshot withOneArrayTooShort(final PpuSnapshot snapshot, final String which){
        final PpuSnapshot.SpritePipeline s = snapshot.sprites();
        final java.util.function.UnaryOperator<int[]> shortenIf = array -> java.util.Arrays.copyOf(array, array.length - 1);
        final PpuSnapshot.SpritePipeline sprites = new PpuSnapshot.SpritePipeline(
                which.equals("secondaryOam") ? shortenIf.apply(s.secondaryOam()) : s.secondaryOam(),
                s.secondaryOamCount(), s.secondaryOamSpriteZeroSlot(), s.spriteOverflow(), s.spriteZeroHitFlag(),
                which.equals("patternLowBytes") ? shortenIf.apply(s.patternLowBytes()) : s.patternLowBytes(),
                which.equals("patternHighBytes") ? shortenIf.apply(s.patternHighBytes()) : s.patternHighBytes(),
                which.equals("attributes") ? shortenIf.apply(s.attributes()) : s.attributes(),
                which.equals("xPositions") ? shortenIf.apply(s.xPositions()) : s.xPositions(),
                which.equals("isSpriteZero") ? java.util.Arrays.copyOf(s.isSpriteZero(), s.isSpriteZero().length - 1) : s.isSpriteZero(),
                s.activeSpriteCount());
        return new PpuSnapshot(
                which.equals("oam") ? shortenIf.apply(snapshot.oam()) : snapshot.oam(),
                which.equals("nametableRam") ? shortenIf.apply(snapshot.nametableRam()) : snapshot.nametableRam(),
                which.equals("paletteRam") ? shortenIf.apply(snapshot.paletteRam()) : snapshot.paletteRam(),
                snapshot.timing(), snapshot.registers(), snapshot.background(), sprites);
    }

    /**
     * CodeRabbit's PR #41 finding: whichever array is wrong, the restore is rejected before anything -
     * including OAM, copied first - is overwritten. The snapshot's other contents differ from the
     * PPU's current state, so a part-applied restore would show.
     */
    @ParameterizedTest
    @ValueSource(strings = {"oam", "nametableRam", "paletteRam", "secondaryOam", "patternLowBytes",
            "patternHighBytes", "attributes", "xPositions", "isSpriteZero"})
    public void rejectedRestoreChangesNothingWhicheverArrayIsWrong(final String which){
        final PpuSnapshot freshState = ppu.snapshot();
        writeSprite(0, 1, 2, 3, 4);
        writeNametableTile(0, 0, 9);
        final PpuSnapshot before = ppu.snapshot();

        assertThrows(IllegalArgumentException.class, () -> ppu.restore(withOneArrayTooShort(freshState, which)));
        assertRecordsEqual(before, ppu.snapshot());
    }

    // --- odd-frame dot skip. nesdev PPU_frame_timing: "With rendering enabled, each odd PPU frame is one PPU
    // clock shorter than normal" - "by jumping directly from (339,261) on the pre-render scanline to (0,0)".
    // "The PPU has an even/odd flag that is toggled every frame, regardless of whether rendering is enabled".

    /** 60000 ticks = 180000 dots: frames 0 (even) and 1 (odd), then into frame 2 */
    private static final int TWO_FRAMES_AND_A_BIT = 60_000;
    private static final int FRAME_DOTS = SCANLINES_PER_FRAME * DOTS_PER_SCANLINE;

    private int beamPosition(){
        return ppu.scanline() * DOTS_PER_SCANLINE + ppu.dot();
    }

    /** Puts the beam at (scanline, dot) - the last dot processed - on an odd or even frame */
    private void placeBeam(final int scanline, final int dot, final boolean oddFrame){
        final PpuSnapshot s = ppu.snapshot();
        final PpuSnapshot.Timing t = s.timing();
        ppu.restore(new PpuSnapshot(s.oam(), s.nametableRam(), s.paletteRam(),
                new PpuSnapshot.Timing(dot, scanline, t.vblankFlag(), t.previousNmiLine(), t.nmiEdgePending(),
                        t.frameReady(), t.oamDmaPending(), oddFrame, false),
                s.registers(), s.background(), s.sprites()));
    }

    @ParameterizedTest
    @ValueSource(ints = {SHOW_BACKGROUND, SHOW_SPRITES, SHOW_BACKGROUND | SHOW_SPRITES})
    public void oddFrameWithRenderingOnIsOneDotShort(final int mask){
        ppu.write(PPUMASK, mask);

        tick(TWO_FRAMES_AND_A_BIT);

        assertEquals(3 * TWO_FRAMES_AND_A_BIT - (FRAME_DOTS + FRAME_DOTS - 1), beamPosition(),
                "frame 0 (even) full length, frame 1 (odd) one dot short");
    }

    @Test
    public void framesWithRenderingOffAreAllFullLength(){
        tick(TWO_FRAMES_AND_A_BIT);

        assertEquals(3 * TWO_FRAMES_AND_A_BIT - 2 * FRAME_DOTS, beamPosition());
    }

    @Test
    public void parityTogglesWithRenderingOff(){
        tick(FRAME_DOTS / 3 + 1); //rendering off through frame 0, now just into frame 1

        assertTrue(ppu.snapshot().timing().oddFrame());
    }

    @Test
    public void oddFrameSkipsAfterRenderingOffFrames(){
        tick(FRAME_DOTS / 3 + 1); //frame 0 with rendering off - still counts as a frame
        ppu.write(PPUMASK, SHOW_BACKGROUND);

        tick(TWO_FRAMES_AND_A_BIT - (FRAME_DOTS / 3 + 1));

        assertEquals(3 * TWO_FRAMES_AND_A_BIT - (FRAME_DOTS + FRAME_DOTS - 1), beamPosition());
    }

    @Test
    public void evenFrameNeverSkips(){
        placeBeam(VBLANK_END_SCANLINE, 334, false);
        ppu.write(PPUMASK, SHOW_BACKGROUND);

        tick(2); //335-337, 338-340

        assertEquals(VBLANK_END_SCANLINE, ppu.scanline());
        assertEquals(340, ppu.dot());
    }

    @Test
    public void renderingEnabledBeforeDot338SkipsDot340(){
        placeBeam(VBLANK_END_SCANLINE, 334, true);
        tick(1); //335-337
        ppu.write(PPUMASK, SHOW_BACKGROUND);

        tick(1); //338 (decides), 339, then straight to (0,0)

        assertEquals(0, beamPosition());
    }

    @Test
    public void renderingEnabledAfterDot338DoesNotSkip(){
        placeBeam(VBLANK_END_SCANLINE, 335, true);
        tick(1); //336-338, decided with rendering off
        ppu.write(PPUMASK, SHOW_BACKGROUND);

        tick(1); //339, 340, (0,0)

        assertEquals(0, beamPosition());
        assertFalse(ppu.snapshot().timing().oddFrame(), "into the next, even, frame");
    }

    @Test
    public void renderingDisabledBeforeDot338DoesNotSkip(){
        placeBeam(VBLANK_END_SCANLINE, 334, true);
        ppu.write(PPUMASK, SHOW_BACKGROUND);
        tick(1); //335-337
        ppu.write(PPUMASK, 0);

        tick(1); //338 (decides), 339, 340

        assertEquals(VBLANK_END_SCANLINE, ppu.scanline());
        assertEquals(340, ppu.dot());
    }

    @Test
    public void renderingDisabledAfterDot338StillSkips(){
        placeBeam(VBLANK_END_SCANLINE, 335, true);
        ppu.write(PPUMASK, SHOW_BACKGROUND);
        tick(1); //336-338, decided with rendering on
        ppu.write(PPUMASK, 0);

        tick(1); //339, straight to (0,0), (0,1)

        assertEquals(1, beamPosition());
    }

    @Test
    public void restoredPpuKeepsAPendingOddFrameSkip(){
        placeBeam(VBLANK_END_SCANLINE, 335, true);
        ppu.write(PPUMASK, SHOW_BACKGROUND);
        tick(1); //skip decided at 338
        ppu.write(PPUMASK, 0);

        assertRestoredPpuRunsInLockstep();
    }
}
