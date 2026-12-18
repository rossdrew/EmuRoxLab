package com.rox;

import com.rox.apu.APU;
import com.rox.audio.AudioOutput;
import com.rox.cartridge.Cartridge;
import com.rox.debug.BeamPosition;
import com.rox.debug.breakpoints.BreakHit;
import com.rox.debug.breakpoints.WatchKind;
import com.rox.cartridge.NromMapperSnapshot;
import com.rox.clock.Clock;
import com.rox.clock.FPSClock;
import com.rox.time.SystemTimeSource;
import com.rox.time.ThreadSleeper;
import com.rox.input.Controller;
import com.rox.input.ControllerConfiguration;
import com.rox.ppu.PpuSnapshot;
import com.rox.region.Region;
import com.rox.save.SystemSnapshot;
import com.rox.video.VideoOutput;
import org.junit.jupiter.api.Test;
import org.mockito.InOrder;

import java.util.Optional;
import java.util.concurrent.atomic.AtomicLong;

import static com.rox.RecordAssertions.assertRecordsEqual;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.fail;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyDouble;
import static org.mockito.Mockito.after;
import static org.mockito.Mockito.clearInvocations;
import static org.mockito.Mockito.atLeastOnce;
import static org.mockito.Mockito.calls;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.mockingDetails;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.timeout;
import static org.mockito.Mockito.verify;

/**
 * Wiring-level checks only, using a mocked {@link AudioOutput} rather than the real
 * {@code SpeakerAudioOutput} - a unit test shouldn't depend on audio hardware being present (e.g.
 * in CI). Whether the audio actually sounds correct is a manual smoke test, not something a unit
 * test can a
 * ssert.
 */
public class NESTest {
    /** A minimal single-bank NROM (mapper 0) cartridge, PRG-ROM all zero - enough to plug into an NES. */
    private static Cartridge blankCartridge(){
        return TestRoms.nrom().cartridge();
    }

    /** A cartridge whose PRG-ROM (and so $C000, the default DMC sample address) reads back {@code $FF}. */
    private static Cartridge cartridgeWithNonZeroByteAtDmcSampleAddress(){
        return TestRoms.nrom().at(0xC000, 0xFF).cartridge();
    }

    /** A minimal MMC3-mapped (mapper 4) cartridge, for {@link #mapperIrqReachesTheCpusRealIrqLine()}. */
    private static Cartridge mmc3Cartridge(){
        return TestRoms.mapper(4).prgSize(4 * 0x2000).cartridge(); //4 PRG banks (32KB)
    }

    /** A cartridge whose reset vector points at a single "JMP $9000" instruction, looping on itself. */
    private static Cartridge selfLoopingCartridge(){
        return TestRoms.nrom()
                .at(0x9000, 0x4C, 0x00, 0x90) //JMP $9000 (itself)
                .resetVector(0x9000)
                .cartridge();
    }

    /**
     * A cartridge whose reset vector points at a "JMP $9000" self-loop, and whose NMI vector points
     * at a separate "JMP $9100" self-loop - lets a test tell "still waiting for NMI" and "NMI was
     * serviced" apart just by watching where the CPU's PC settles.
     */
    private static Cartridge nmiSelfLoopingCartridge(){
        return TestRoms.nrom()
                .at(0x9000, 0x4C, 0x00, 0x90) //JMP $9000 (itself)
                .at(0x9100, 0x4C, 0x00, 0x91) //JMP $9100 (itself)
                .resetVector(0x9000)
                .nmiVector(0x9100)
                .cartridge();
    }

    /**
     * Reset vector -> $9000: INX; STX $10 (RAM); STX $2001 (PPUMASK); STX $6000 (PRG-RAM); JMP $9000 -
     * every loop changes CPU, RAM, PPU and mapper state.
     * {@code variant} only changes an unused PRG byte, giving a different ROM with identical behaviour.
     */
    private static Cartridge busyLoopCartridge(final int variant){
        return TestRoms.nrom()
                .at(0x9000, 0xE8, 0x86, 0x10, 0x8E, 0x01, 0x20, 0x8E, 0x00, 0x60, 0x4C, 0x00, 0x90)
                .resetVector(0x9000)
                .prg(0x100, variant)
                .cartridge();
    }

    /** $9000: LDA #$02; STA $4014 (OAM DMA - stalls the CPU ~514 cycles); NOP; JMP $9000. */
    private static Cartridge oamDmaLoopCartridge(){
        return TestRoms.nrom().at(0x9000, 0xA9, 0x02, 0x8D, 0x14, 0x40, 0xEA, 0x4C, 0x00, 0x90).resetVector(0x9000).cartridge();
    }

    /** An NES on a manually-ticked clock, reset to its cartridge's reset vector as powerOn() would. */
    private static NES manuallyTickedNes(final Cartridge cartridge){
        final NES nes = new NES(mock(AudioOutput.class), cartridge, new ManuallyTickedClock());
        nes.cpu().reset();
        return nes;
    }

    @Test
    public void constructsWithCpuAndApuWiredOntoTheSharedClock(){
        new NES(mock(AudioOutput.class), blankCartridge());
    }

    @Test
    public void constructsWithVideoOutputWiredOntoTheSharedClockWithoutThrowing(){
        new NES(mock(AudioOutput.class), mock(VideoOutput.class), blankCartridge());
    }

    /**
     * Wiring-level only, mirroring {@link #vblankNmiReachesTheCpusRealNmiLine()}'s style: drives the
     * real clock (single-stepped via {@code tick()}, not real-time-throttled {@code run()}) until a
     * frame genuinely completes, then checks the videoOutput listener fired - not what the frame
     * actually looks like (that's {@code PPUTest}'s job for {@code rgbFramebuffer()} itself).
     */
    @Test
    public void frameReadyPresentsTheFramebufferToVideoOutput(){
        final VideoOutput videoOutput = mock(VideoOutput.class);
        final NES nes = new NES(mock(AudioOutput.class), videoOutput, blankCartridge());

        //generously bounded poll (real requirement is PPU.FrameTiming.TICKS_UNTIL_VBLANK_START, ~27,394
        //ticks) rather than a hand-derived exact count, so this isn't fragile against timing details
        final int maxTicks = 100_000;
        for (int i = 0; i < maxTicks; i++){
            nes.clock().tick();
        }

        verify(videoOutput, atLeastOnce()).present(any());
    }

    /**
     * Same wiring-level style as {@link #frameReadyPresentsTheFramebufferToVideoOutput()}: a physical
     * gamepad has no push-based events, so its {@code Controller} must be actively polled once a frame
     * completes - this proves all 4 configured slots get polled, not just player 1.
     */
    @Test
    public void frameReadyPollsAllFourConfiguredControllers(){
        final Controller player1 = mock(Controller.class);
        final Controller player2 = mock(Controller.class);
        final Controller player3 = mock(Controller.class);
        final Controller player4 = mock(Controller.class);
        final ControllerConfiguration controllers = new ControllerConfiguration(player1, player2, player3, player4, false);
        final NES nes = new NES(mock(AudioOutput.class), mock(VideoOutput.class), controllers, blankCartridge());

        final int maxTicks = 100_000;
        for (int i = 0; i < maxTicks; i++){
            nes.clock().tick();
        }

        verify(player1, atLeastOnce()).poll();
        verify(player2, atLeastOnce()).poll();
        verify(player3, atLeastOnce()).poll();
        verify(player4, atLeastOnce()).poll();
    }

    @Test
    public void powerOnStartsAudioOutputRunsAndFeedsItSamplesUntilPoweredOff() throws InterruptedException {
        final AudioOutput audioOutput = mock(AudioOutput.class);
        final NES nes = new NES(audioOutput, blankCartridge());

        final Thread thread = new Thread(nes::powerOn);
        thread.start();

        verify(audioOutput, timeout(2000).atLeastOnce()).write(anyDouble());
        //wait until start() has actually happened, then give it a moment: powerOn() must still be
        //blocked (parked on the internal clock thread) at this point, not merely between calls
        verify(audioOutput, timeout(2000)).start();
        Thread.sleep(200);
        assertTrue(thread.isAlive(), "powerOn() should still be blocking (waiting on the clock thread) until powerOff() is called");

        nes.powerOff();
        thread.join(5000);

        assertFalse(thread.isAlive(), "clock thread should have stopped within the join budget");
        verify(audioOutput).stop();
    }

    /**
     * SpeakerAudioOutput drains a ring buffer that {@link AudioOutput#write} feeds and
     * {@link AudioOutput#start()}'s writer thread empties - starting playback before any samples
     * exist immediately underruns (audible clicks). powerOn() must let the clock tick (and so
     * start feeding samples) for a warm-up period *before* starting audio output, giving the
     * buffer a cushion.
     */
    @Test
    public void powerOnLetsTheClockWarmUpBeforeStartingAudioOutput() throws InterruptedException {
        final AudioOutput audioOutput = mock(AudioOutput.class);
        final long[] firstWriteNanos = {-1};
        final long[] startNanos = {-1};
        doAnswer(invocation -> {
            if (firstWriteNanos[0] == -1){
                firstWriteNanos[0] = System.nanoTime();
            }
            return null;
        }).when(audioOutput).write(anyDouble());
        doAnswer(invocation -> {
            startNanos[0] = System.nanoTime();
            return null;
        }).when(audioOutput).start();

        final NES nes = new NES(audioOutput, blankCartridge());
        final Thread thread = new Thread(nes::powerOn);
        thread.start();

        verify(audioOutput, timeout(2000)).start();
        verify(audioOutput, atLeastOnce()).write(anyDouble());

        nes.powerOff();
        thread.join(5000);

        assertTrue(firstWriteNanos[0] > 0 && startNanos[0] > 0, "expected both write() and start() to have been invoked");
        assertTrue(firstWriteNanos[0] < startNanos[0],
                "the clock should begin producing samples before audio output starts, giving the ring buffer a cushion");
        final long warmUpGapMillis = (startNanos[0] - firstWriteNanos[0]) / 1_000_000;
        assertTrue(warmUpGapMillis >= 100,
                "expected a substantial warm-up gap before audio output starts, was " + warmUpGapMillis + "ms");
    }

    /**
     * Interrupting the thread running powerOn() before warm-up completes must not start audio (the
     * caller has effectively asked to cancel) and must not return until the internal clock thread is
     * genuinely stopped - not just have the calling thread finish quickly while secretly leaving the
     * clock running in the background for some later powerOff() call that might never come.
     */
    @Test
    public void powerOnGracefullyHandlesInterruptionDuringWarmUpInsteadOfStartingAudioOrLeakingTheClock() throws InterruptedException {
        final AudioOutput audioOutput = mock(AudioOutput.class);
        final NES nes = new NES(audioOutput, blankCartridge());

        final Thread thread = new Thread(nes::powerOn);
        thread.start();
        thread.interrupt();

        thread.join(5000);
        assertFalse(thread.isAlive(), "powerOn() should return within a bounded time even when interrupted");
        assertFalse(nes.clock().isRunning(),
                "an interrupted powerOn() must stop the clock before returning, not leave it running silently");
        verify(audioOutput, never()).start();
    }

    /**
     * An interrupt that lands before the clock's {@code run()} has got going: the resulting {@code stop()} must still
     * end that run rather than be undone by it starting late (which would leave powerOn() joining forever).
     */
    @Test
    public void powerOnClosesTheRaceBetweenClockThreadStartingAndClockRunFlippingRunning() throws InterruptedException {
        final AudioOutput audioOutput = mock(AudioOutput.class);
        final RaceReproducingClock clock = new RaceReproducingClock(50);
        final NES nes = new NES(audioOutput, blankCartridge(), clock);

        final Thread thread = new Thread(nes::powerOn);
        thread.start();
        thread.interrupt(); //lands well before the fake clock's 50ms startup delay elapses

        thread.join(5000);
        assertFalse(thread.isAlive(), "powerOn() must not hang even if stop() races ahead of run()'s startup");
        assertFalse(clock.isRunning(),
                "a stop() that raced ahead of run()'s startup must still end up stopped, not silently undone");
        verify(audioOutput, never()).start();
    }

    /** CodeRabbit's PR #48 finding: powerOff() while the clock is still starting mustn't return with frames still to come. */
    @Test
    public void powerOffWhileTheClockIsStillStartingLeavesNothingTickingAfterwards() throws InterruptedException {
        final AudioOutput audioOutput = mock(AudioOutput.class);
        final RaceReproducingClock clock = new RaceReproducingClock(200);
        final NES nes = new NES(audioOutput, blankCartridge(), clock);
        final AtomicLong ticks = new AtomicLong();
        clock.addListener(ticks::incrementAndGet);
        final Thread thread = new Thread(nes::powerOn);
        thread.start();
        clock.awaitRunCalled();

        nes.powerOff();
        final long ticksAtPowerOff = ticks.get();

        thread.join(5000);
        assertFalse(thread.isAlive(), "powerOn() should return once powered off");
        assertEquals(ticksAtPowerOff, ticks.get(), "nothing ticks after powerOff() returns");
        assertEquals(0, ticks.get(), "the run was cancelled before it started");
        verify(audioOutput, never()).start();
        verify(audioOutput).stop();
    }

    /**
     * Interrupting powerOn() after audio has already legitimately started exercises a third, later
     * catch site: the final clockThread.join(). An interrupt caught only there previously never
     * triggered clock.stop() (that only happened using interrupted's state from before this late
     * interrupt arrived) - powerOn() would block forever waiting for a clock thread nobody ever told
     * to stop, since nothing else would.
     */
    @Test
    public void powerOnGracefullyHandlesInterruptionAfterAudioHasAlreadyStarted() throws InterruptedException {
        final AudioOutput audioOutput = mock(AudioOutput.class);
        final NES nes = new NES(audioOutput, blankCartridge());

        final Thread thread = new Thread(nes::powerOn);
        thread.start();
        verify(audioOutput, timeout(2000)).start(); //wait until well past the warm-up decision point
        thread.interrupt();

        thread.join(5000);
        assertFalse(thread.isAlive(), "powerOn() should return within a bounded time even when interrupted late");
        assertFalse(nes.clock().isRunning(),
                "an interrupt caught only in the final join() must still stop the clock, not leave it running silently");
    }

    /**
     * The test above interrupts immediately after thread.start(), which in practice always lands
     * during the near-instant clockStarted latch wait (its own catch block), never during the much
     * longer 300ms warm-up sleep - so the sleep's own catch block never runs. A short real delay
     * before interrupting reliably lands inside the sleep instead, exercising that code path too.
     */
    @Test
    public void powerOnGracefullyHandlesInterruptionDuringTheWarmUpSleepItself() throws InterruptedException {
        final AudioOutput audioOutput = mock(AudioOutput.class);
        final NES nes = new NES(audioOutput, blankCartridge());

        final Thread thread = new Thread(nes::powerOn);
        thread.start();
        //wait for proof the clock has genuinely started ticking (the latch has fired and we're now
        //inside the warm-up sleep) rather than guessing at timing with an arbitrary sleep
        verify(audioOutput, timeout(2000).atLeastOnce()).write(anyDouble());
        thread.interrupt();

        thread.join(5000);
        assertFalse(thread.isAlive(), "powerOn() should return within a bounded time even when interrupted mid-sleep");
        assertFalse(nes.clock().isRunning(),
                "an interrupted warm-up sleep must stop the clock before returning, not leave it running silently");
        verify(audioOutput, never()).start();
    }

    /**
     * powerOff() called partway through the warm-up sleep must prevent audioOutput.start() from
     * running afterward - without this, playback would come back up right after the caller had
     * already asked to shut it down.
     */
    @Test
    public void powerOffDuringWarmUpPreventsAudioFromStartingAfterShutdown() throws InterruptedException {
        final AudioOutput audioOutput = mock(AudioOutput.class);
        final NES nes = new NES(audioOutput, blankCartridge());

        final Thread thread = new Thread(nes::powerOn);
        thread.start();
        //wait for proof the clock has genuinely started ticking rather than guessing at timing with
        //an arbitrary sleep - reliably lands during the warm-up sleep, not before it or after it ends
        verify(audioOutput, timeout(2000).atLeastOnce()).write(anyDouble());
        nes.powerOff();

        thread.join(5000);
        assertFalse(thread.isAlive(), "powerOn() should return once the clock has stopped");
        verify(audioOutput, never()).start();
        verify(audioOutput).stop();
    }

    /**
     * powerOff() as soon as powerOn() has begun (cpu.reset() has run) must still stop the clock, however
     * far the clock thread has got - this used to leak both threads. A powerOff() before powerOn() has
     * run at all is out of scope: powerOn() starts afresh after it.
     */
    @Test
    public void powerOffCalledImmediatelyAfterPowerOnStillStopsTheClockRatherThanLeakingBothThreads() throws InterruptedException {
        final AudioOutput audioOutput = mock(AudioOutput.class);
        final NES nes = new NES(audioOutput, selfLoopingCartridge());

        final Thread thread = new Thread(nes::powerOn);
        thread.start();

        final long deadline = System.currentTimeMillis() + 2000;
        while (System.currentTimeMillis() < deadline && nes.cpu().getEnvironmentSnapshot().getPC() != 0x9000){
            //busy-wait for proof powerOn() has genuinely begun executing (cpu.reset() has run)
        }
        nes.powerOff();

        thread.join(5000);
        assertFalse(thread.isAlive(), "powerOn() should return even when powerOff() races ahead of the clock thread starting");
        assertFalse(nes.clock().isRunning(), "the clock must not be left running just because powerOff() arrived before it started");
        verify(audioOutput, never()).start();
    }

    @Test
    public void powerOnResetsTheCpuToTheCartridgesResetVector() throws InterruptedException {
        final NES nes = new NES(mock(AudioOutput.class), selfLoopingCartridge());

        final Thread thread = new Thread(nes::powerOn);
        thread.start();

        //bounded busy-poll rather than a fixed sleep - the CPU should reach and then keep re-hitting
        //$9000 almost immediately if (and only if) powerOn() actually called cpu.reset()
        final long deadline = System.currentTimeMillis() + 2000;
        boolean reachedResetTarget = false;
        while (System.currentTimeMillis() < deadline){
            if (nes.cpu().getEnvironmentSnapshot().getPC() == 0x9000){
                reachedResetTarget = true;
                break;
            }
        }

        nes.powerOff();
        thread.join(5000);

        assertTrue(reachedResetTarget, "PC never reached $9000 - powerOn() should reset the CPU to the cartridge's reset vector");
    }

    /**
     * DMC's own sample-address generator only ever produces addresses in $8000-$FFFF (see
     * DMCChannel), so a real DMC sample always lives in cartridge PRG-ROM - proves the APU's DMA
     * reads actually reach the cartridge rather than the NES's internal RAM (which starts, and for
     * this cartridge's PRG-ROM content would coincidentally also be, all zero).
     *
     * Compares against a captured baseline rather than an absolute 0 - TriangleChannel's
     * outputSample() intentionally never returns exactly 0 (it freezes at its last sequence value,
     * defaulting to a nonzero 15, matching a documented real-hardware quirk), so the mixed
     * apu.outputSample() is never 0.0 even with every channel otherwise silent/disabled.
     */
    @Test
    public void dmcSampleFetchesReadFromCartridgePrgRomNotInternalRam(){
        final NES nes = new NES(mock(AudioOutput.class), cartridgeWithNonZeroByteAtDmcSampleAddress());
        final APU apu = nes.apu();
        final double baseline = apu.outputSample();

        apu.write(0x4010, 0x00); //IRQ off, loop off, rate index 0 (period 428)
        apu.write(0x4012, 0x00); //sample address $C000
        apu.write(0x4013, 0x00); //sample length: 1 byte
        apu.write(0x4015, 0x10); //enable DMC - starts playback, fetching the single ($FF) byte immediately

        //generously bounded poll (real requirement is ~2*(428+1) ticks for one shift-register clock,
        //which is enough for the sample byte's first ('1') bit to move the delta counter off zero)
        final int maxTicks = 5_000;
        int ticks = 0;
        while (apu.outputSample() == baseline){
            if (++ticks > maxTicks){
                fail("DMC output never moved off baseline - sample byte wasn't read as $FF, so it isn't coming from the cartridge");
            }
            nes.clock().tick();
        }
    }

    /**
     * End-to-end proof that the phase-3 PPU vblank/NMI wiring in the constructor actually reaches
     * the real {@code MOS6502} - {@code PPUTest} only proves {@code consumeNmiEdge()} in isolation.
     */
    @Test
    public void vblankNmiReachesTheCpusRealNmiLine(){
        final NES nes = new NES(mock(AudioOutput.class), nmiSelfLoopingCartridge());
        nes.cpu().reset(); //lands at $9000, the reset self-loop
        nes.ppu().write(0x2000, 0x80); //enable NMI generation on vblank

        //generously bounded poll (real requirement is PPU.FrameTiming.TICKS_UNTIL_VBLANK_START, ~27,394 ticks)
        //rather than a hand-derived exact count, so this isn't fragile against timing details
        final int maxTicks = 100_000;
        int ticks = 0;
        while (nes.cpu().getEnvironmentSnapshot().getPC() != 0x9100){
            if (++ticks > maxTicks){
                fail("PPU vblank NMI never reached the CPU's real NMI line within " + maxTicks + " ticks");
            }
            nes.clock().tick();
        }
    }

    /**
     * Companion to {@link #vblankNmiReachesTheCpusRealNmiLine()}: proves NMI does NOT fire on just
     * any tick - only a real edge should trigger it. Without this, a broken "fire on every tick
     * instead of just on an edge" wiring bug would still pass the other test (it would just reach
     * $9100 even sooner) without ever being caught.
     */
    @Test
    public void vblankNmiDoesNotFireBeforeTheRealVblankEdge(){
        final NES nes = new NES(mock(AudioOutput.class), nmiSelfLoopingCartridge());
        nes.cpu().reset(); //lands at $9000
        nes.ppu().write(0x2000, 0x80); //enable NMI generation on vblank

        //real vblank start is ~27,394 ticks away - PC must still be cycling within the reset loop's
        //own 3 bytes (JMP $9000 fetches its opcode at $9000, then operand bytes at $9001/$9002
        //before landing back on $9000) well before that, not off in the NMI target ($9100)
        for (int i = 0; i < 1000; i++){
            nes.clock().tick();
        }

        final int pc = nes.cpu().getEnvironmentSnapshot().getPC();
        assertTrue(pc >= 0x9000 && pc <= 0x9002,
                "PC should still be cycling within the reset loop (was $" + Integer.toHexString(pc)
                        + ") - NMI must not fire before the real vblank edge");
    }

    /**
     * End-to-end proof that the phase-7 IRQ wiring in the constructor actually reaches the real
     * {@code MOS6502} - APUTest only proves the wiring logic in isolation against a mocked APU.
     * Drives the real clock (single-stepped via {@code tick()}, not the real-time-throttled
     * {@code run()}) directly, rather than re-deriving the listener wiring in the test itself.
     */
    @Test
    public void dmcExhaustionIrqReachesTheCpusRealIrqLine(){
        final NES nes = new NES(mock(AudioOutput.class), blankCartridge());
        final APU apu = nes.apu();

        apu.write(0x4010, 0x80); //DMC: IRQ enable, rate index 0 (period 428)
        apu.write(0x4012, 0x00); //sample address $C000
        apu.write(0x4013, 0x00); //sample length: 1 byte
        apu.write(0x4015, 0x10); //enable DMC - starts playback, fetching the single byte immediately

        assertFalse(nes.cpu().getEnvironmentSnapshot().isIRQLineAsserted(), "not pending until that one byte's 8 bits have shifted out");

        //generously bounded poll (real requirement is ~2*(428+1)*8 ticks) rather than a hand-derived
        //exact count, so this isn't fragile against the ticker's own timing details
        final int maxTicks = 100_000;
        int ticks = 0;
        while (!nes.cpu().getEnvironmentSnapshot().isIRQLineAsserted()){
            if (++ticks > maxTicks){
                fail("DMC IRQ never reached the CPU's IRQ line within " + maxTicks + " ticks");
            }
            nes.clock().tick();
        }
    }

    /**
     * Same wiring-level proof as {@link #dmcExhaustionIrqReachesTheCpusRealIrqLine()}, this time for a
     * mapper-driven IRQ (MMC3's scanline counter) - {@code Mmc3MapperTest} already proves the counter
     * logic itself in isolation; this only proves {@code NES}'s own constructor actually ORs
     * {@code cartridge.isIrqAsserted()} into the CPU's IRQ line.
     */
    @Test
    public void mapperIrqReachesTheCpusRealIrqLine(){
        final Cartridge cartridge = mmc3Cartridge();
        final NES nes = new NES(mock(AudioOutput.class), cartridge);

        cartridge.write(0xC000, 0x00); //IRQ latch = 0
        cartridge.write(0xC001, 0x00); //request a reload
        cartridge.write(0xE001, 0x00); //enable IRQs
        assertFalse(nes.cpu().getEnvironmentSnapshot().isIRQLineAsserted());

        cartridge.readChr(0x1000); //A12 rising edge: counter reloads to 0 (already latched) -> IRQ asserted at the mapper
        nes.clock().tick(); //one tick is enough for the IRQ-line listener to re-evaluate and pick it up

        assertTrue(nes.cpu().getEnvironmentSnapshot().isIRQLineAsserted());
    }

    @Test
    public void pauseBeforePowerOnHasNothingToPauseAndLeavesAudioAlone(){
        final AudioOutput audioOutput = mock(AudioOutput.class);
        final NES nes = new NES(audioOutput, blankCartridge());

        assertFalse(nes.pause());
        verify(audioOutput, never()).pause();
    }

    /**
     * A real-time clock's frame boundary only lands mid-instruction some of the time, so this drives a
     * manually-ticked clock to a known mid-instruction point first: pause() must then finish that
     * instruction itself rather than leaving the CPU somewhere its state can't be fully captured.
     */
    @Test
    public void pauseFinishesTheInstructionTheCpuWasPartWayThroughBeforeSilencingAudio(){
        final AudioOutput audioOutput = mock(AudioOutput.class);
        final NES nes = new NES(audioOutput, blankCartridge(), new ManuallyTickedClock());
        nes.clock().tick(); //fetches BRK (all-zero PRG-ROM) - 6 cycles still to go
        assertFalse(nes.cpu().isAtInstructionBoundary(), "test setup: expected to be mid-instruction");

        assertTrue(nes.pause());

        assertTrue(nes.cpu().isAtInstructionBoundary());
        verify(audioOutput).pause();
    }

    @Test
    public void resumeUnpausesAudioBeforeTheClockStartsFeedingItAgain(){
        final AudioOutput audioOutput = mock(AudioOutput.class);
        final Clock clock = mock(Clock.class);
        final NES nes = new NES(audioOutput, blankCartridge(), clock);

        nes.resume();

        final var order = inOrder(audioOutput, clock);
        order.verify(audioOutput).resume();
        order.verify(clock).resume();
    }

    /**
     * End to end with the real clock: no samples are produced while paused, and production carries
     * on after resume. Samples are the progress signal because the APU emits one roughly every 40
     * CPU cycles - a still-running clock would produce thousands within the negative-check window.
     */
    @Test
    public void pauseFreezesARunningNesAndResumeCarriesOn() throws InterruptedException {
        final AudioOutput audioOutput = mock(AudioOutput.class);
        final AtomicLong samplesWritten = new AtomicLong();
        doAnswer(invocation -> {
            samplesWritten.incrementAndGet();
            return null;
        }).when(audioOutput).write(anyDouble());
        final NES nes = new NES(audioOutput, selfLoopingCartridge());
        final Thread thread = new Thread(nes::powerOn);
        thread.start();
        verify(audioOutput, timeout(2000)).start();

        assertTrue(nes.pause());
        assertTrue(nes.cpu().isAtInstructionBoundary());
        verify(audioOutput).pause();
        final long samplesWhilePaused = samplesWritten.get();
        verify(audioOutput, after(200).never()).resume();
        assertEquals(samplesWhilePaused, samplesWritten.get(), "no samples should be produced while paused");
        assertTrue(thread.isAlive(), "pausing must not end powerOn()");

        nes.resume();
        verify(audioOutput).resume();
        final long deadline = System.currentTimeMillis() + 2000;
        while (samplesWritten.get() == samplesWhilePaused && System.currentTimeMillis() < deadline){
            Thread.onSpinWait();
        }
        assertTrue(samplesWritten.get() > samplesWhilePaused, "emulation should carry on after resume()");

        nes.powerOff();
        thread.join(5000);
        assertFalse(thread.isAlive());
    }

    @Test
    public void powerOffWhilePausedStillShutsDown() throws InterruptedException {
        final AudioOutput audioOutput = mock(AudioOutput.class);
        final NES nes = new NES(audioOutput, selfLoopingCartridge());
        final Thread thread = new Thread(nes::powerOn);
        thread.start();
        verify(audioOutput, timeout(2000)).start();
        assertTrue(nes.pause());

        nes.powerOff();
        thread.join(5000);

        assertFalse(thread.isAlive(), "a parked clock must not keep powerOn() blocked after powerOff()");
        verify(audioOutput).stop();
    }

    @Test
    public void pauseAtEndOfFrameRunsOnToTheNextPresentedFrameThenFinishesTheInstruction(){
        final VideoOutput videoOutput = mock(VideoOutput.class);
        final NES nes = new NES(mock(AudioOutput.class), videoOutput, selfLoopingCartridge(), new ManuallyTickedClock());
        nes.cpu().reset();

        assertTrue(nes.pause(NES.PauseAt.END_OF_FRAME));

        verify(videoOutput).present(any());
        assertTrue(nes.cpu().isAtInstructionBoundary());
    }

    @Test
    public void pauseAtNextInstructionDoesNotRunOnToTheEndOfTheFrame(){
        final VideoOutput videoOutput = mock(VideoOutput.class);
        final NES nes = new NES(mock(AudioOutput.class), videoOutput, selfLoopingCartridge(), new ManuallyTickedClock());
        nes.cpu().reset();
        nes.clock().tick();

        assertTrue(nes.pause());

        verify(videoOutput, never()).present(any());
        assertTrue(nes.cpu().isAtInstructionBoundary());
    }

    /** Counts ticks, and calls {@code nes.pause(where)} from inside tick number {@code pauseOnTick}. */
    private static AtomicLong pauseFromInsideTick(final NES nes, final long pauseOnTick, final NES.PauseAt where){
        final AtomicLong ticks = new AtomicLong();
        nes.clock().addListener(() -> {
            if (ticks.incrementAndGet() == pauseOnTick){
                assertTrue(nes.pause(where), "returns straight away, rather than waiting on its own tick");
            }
        });
        return ticks;
    }

    @Test
    public void aPauseFromInsideASteppedTickEndsTheStepAtTheNextInstruction(){
        final NES nes = manuallyTickedNes(selfLoopingCartridge());
        final AtomicLong ticks = pauseFromInsideTick(nes, 5, NES.PauseAt.NEXT_INSTRUCTION);

        nes.stepCycles(1_000);

        assertTrue(ticks.get() >= 5 && ticks.get() < 10, "JMP is 3 cycles - stopped just after tick 5, got " + ticks.get());
        assertTrue(nes.cpu().isAtInstructionBoundary());
        assertFalse(nes.isPaused(), "a step ended early - nothing was running to pause");
    }

    @Test
    public void aPauseFromInsideASteppedFrameEndsItBeforeTheFrame(){
        final VideoOutput videoOutput = mock(VideoOutput.class);
        final NES nes = new NES(mock(AudioOutput.class), videoOutput, selfLoopingCartridge(), new ManuallyTickedClock());
        nes.cpu().reset();
        final AtomicLong ticks = pauseFromInsideTick(nes, 5, NES.PauseAt.NEXT_INSTRUCTION);

        nes.stepFrame();

        assertTrue(ticks.get() < 10, "stopped just after tick 5, got " + ticks.get());
        verify(videoOutput, never()).present(any());
    }

    @Test
    public void anEndOfFramePauseFromInsideASteppedTickEndsTheStepJustAfterTheFrame(){
        final VideoOutput videoOutput = mock(VideoOutput.class);
        final NES nes = new NES(mock(AudioOutput.class), videoOutput, selfLoopingCartridge(), new ManuallyTickedClock());
        nes.cpu().reset();
        final AtomicLong ticks = pauseFromInsideTick(nes, 5, NES.PauseAt.END_OF_FRAME);
        final AtomicLong ticksAtFrame = new AtomicLong();
        doAnswer(invocation -> {
            ticksAtFrame.set(ticks.get());
            return null;
        }).when(videoOutput).present(any());

        nes.stepCycles(NES.MAX_CYCLES_PER_STEPPED_FRAME);

        verify(videoOutput).present(any());
        assertTrue(ticks.get() - ticksAtFrame.get() <= 3, "stopped at the instruction after the frame, not "
                + (ticks.get() - ticksAtFrame.get()) + " ticks on");
        assertTrue(nes.cpu().isAtInstructionBoundary());
    }

    @Test
    public void aPauseNotReachedByTheEndOfAStepDoesNotCarryOverIntoTheNext(){
        final NES nes = manuallyTickedNes(selfLoopingCartridge());
        final AtomicLong ticks = pauseFromInsideTick(nes, 1, NES.PauseAt.END_OF_FRAME);
        nes.stepInstruction(); //asks for the end of a frame it never reaches

        final long before = ticks.get();
        nes.stepCycles(100);

        assertEquals(before + 100, ticks.get());
    }

    // --- breakpoints ---

    /** $9000: NOP; NOP; JMP $9000. */
    private static Cartridge nopLoopCartridge(){
        return TestRoms.nrom().at(0x9000, 0xEA, 0xEA, 0x4C, 0x00, 0x90).resetVector(0x9000).cartridge();
    }

    @Test
    public void aBreakpointStopsAStepWithThePcOnIt(){
        final NES nes = manuallyTickedNes(nopLoopCartridge());
        nes.breakpoints().addBreakpoint(0x9001);

        nes.stepFrame();

        assertEquals(0x9001, nes.cpu().programCounter());
        assertTrue(nes.cpu().isAtInstructionBoundary());
        assertEquals(Optional.of(new BreakHit(BreakHit.Cause.BREAKPOINT, 0x9001, 0, 0x9001,
                new BeamPosition(nes.ppu().scanline(), nes.ppu().dot()))), nes.lastHit(), "stopped where the beam is now");
    }

    @Test
    public void aWatchedWriteStopsAStepOnceTheWritingInstructionFinishes(){
        final NES nes = manuallyTickedNes(busyLoopCartridge(0)); //$9000: INX; $9001: STX $10; $9003: STX $2001...
        nes.breakpoints().addWatch(0x0810, WatchKind.WRITE); //a mirror of $10

        nes.stepFrame();

        final BreakHit hit = nes.lastHit().orElseThrow();
        assertEquals(new BreakHit(BreakHit.Cause.WRITE, 0x0010, 1, 0x9001, hit.beam()), hit);
        assertTrue(hit.beam().isKnown());
        assertTrue(hit.beam().scanline() * 341 + hit.beam().dot() < nes.ppu().scanline() * 341 + nes.ppu().dot(),
                "the beam at the write itself, before the instruction finished");
        assertEquals(0x9003, nes.cpu().programCounter());
        assertTrue(nes.cpu().isAtInstructionBoundary());
    }

    @Test
    public void aWatchedReadStopsAStep(){
        final NES nes = manuallyTickedNes(nopLoopCartridge());
        nes.breakpoints().addWatch(0x9002, WatchKind.READ); //JMP's opcode fetch

        nes.stepFrame();

        assertEquals(BreakHit.Cause.READ, nes.lastHit().orElseThrow().cause());
        assertEquals(0x9000, nes.cpu().programCounter(), "after the JMP");
    }

    @Test
    public void noBreakpointsMeansNoHit(){
        final NES nes = manuallyTickedNes(nopLoopCartridge());

        nes.stepFrame();

        assertEquals(Optional.empty(), nes.lastHit());
    }

    @Test
    public void aBreakpointPausesARunningNesAndResumeClearsTheHitAndCarriesOn() throws InterruptedException {
        final AudioOutput audioOutput = mock(AudioOutput.class);
        final NES nes = new NES(audioOutput, nopLoopCartridge());
        nes.breakpoints().addBreakpoint(0x9001);
        final Thread thread = new Thread(nes::powerOn);
        thread.start();
        try {
            awaitPaused(nes);
            assertEquals(0x9001, nes.cpu().programCounter());
            assertEquals(BreakHit.Cause.BREAKPOINT, nes.lastHit().orElseThrow().cause());
            verify(audioOutput).pause();

            nes.breakpoints().removeBreakpoint(0x9001);
            nes.breakpoints().addBreakpoint(0x9002);
            nes.resume();
            assertEquals(Optional.empty(), nes.lastHit());

            awaitPaused(nes);
            assertEquals(0x9002, nes.cpu().programCounter(), "ran on to the next breakpoint");
        } finally {
            nes.powerOff();
            thread.join(5000);
        }
        assertFalse(thread.isAlive());
    }

    @Test
    public void poweringOnPausedStopsBeforeTheFirstInstructionUntilResumed() throws InterruptedException {
        final AudioOutput audio = mock(AudioOutput.class);
        final NES nes = new NES(audio, TestRoms.nrom().at(0x9000, 0xE8, 0x4C, 0x00, 0x90).resetVector(0x9000).cartridge());
        final AtomicLong ticks = new AtomicLong();
        nes.clock().addListener(ticks::incrementAndGet);
        final Thread thread = new Thread(() -> nes.powerOn(true));
        thread.start();
        try {
            awaitPaused(nes);
            assertTrue(nes.pause(), "the clock is parked");
            assertEquals(0, ticks.get(), "not one tick ran");
            assertEquals(0x9000, nes.cpu().programCounter(), "at the reset vector");
            verify(audio, timeout(5000)).start();
            final InOrder silentStart = inOrder(audio);
            silentStart.verify(audio, calls(1)).pause(); //at least one pause before it starts (the test's own pause() comes later)
            silentStart.verify(audio).start(); //after the pause, so the speaker starts silent

            nes.resume();
            final long deadline = System.currentTimeMillis() + 5000;
            while (ticks.get() == 0 && System.currentTimeMillis() < deadline){
                Thread.onSpinWait();
            }
            assertTrue(ticks.get() > 0, "running once resumed");
            assertFalse(nes.isPaused());
        } finally {
            nes.powerOff();
            thread.join(5000);
        }
        assertFalse(thread.isAlive());
    }

    private static void awaitPaused(final NES nes){
        final long deadline = System.currentTimeMillis() + 5000;
        while (!nes.isPaused() && System.currentTimeMillis() < deadline){
            Thread.onSpinWait();
        }
        assertTrue(nes.isPaused(), "a breakpoint should have paused it");
    }

    /** A breakpoint's case: the clock's own thread asks, so it can't wait - the run must still park, and resume. */
    @Test
    public void aPauseFromTheClockThreadParksItAtTheNextInstruction() throws InterruptedException {
        final AudioOutput audioOutput = mock(AudioOutput.class);
        final NES nes = new NES(audioOutput, selfLoopingCartridge());
        final AtomicLong ticks = pauseFromInsideTick(nes, 100_000, NES.PauseAt.NEXT_INSTRUCTION);
        final Thread thread = new Thread(nes::powerOn);
        thread.start();
        try {
            final long deadline = System.currentTimeMillis() + 5000;
            while (!nes.isPaused() && System.currentTimeMillis() < deadline){
                Thread.onSpinWait();
            }
            assertTrue(nes.isPaused());
            verify(audioOutput).pause();
            verify(audioOutput, after(200).never()).resume(); //and the clock thread's had time to park
            final long ticksWhenPaused = ticks.get();
            assertTrue(ticksWhenPaused - 100_000 < 10, "parked at the next instruction, not the frame's end: " + ticksWhenPaused);
            Thread.sleep(100);
            assertEquals(ticksWhenPaused, ticks.get(), "no ticks while paused");
            assertTrue(nes.cpu().isAtInstructionBoundary());

            nes.resume();
            final long resumeDeadline = System.currentTimeMillis() + 2000;
            while (ticks.get() == ticksWhenPaused && System.currentTimeMillis() < resumeDeadline){
                Thread.onSpinWait();
            }
            assertTrue(ticks.get() > ticksWhenPaused, "emulation should carry on after resume()");
        } finally {
            nes.powerOff();
            thread.join(5000);
        }
        assertFalse(thread.isAlive());
    }

    // --- snapshots ---

    /**
     * Behavioural proof the whole-system snapshot is complete: a second NES restored from it runs in
     * lockstep with the original - CPU, RAM, PPU, APU and mapper all compared again afterwards.
     */
    @Test
    public void restoredNesRunsInLockstepWithTheOriginal(){
        final NES original = manuallyTickedNes(busyLoopCartridge(0));
        for (int i = 0; i < 50_000 || !original.cpu().isAtInstructionBoundary(); i++){
            original.clock().tick();
        }
        final NES restored = manuallyTickedNes(busyLoopCartridge(0));

        restored.restoreSnapshot(original.captureSnapshot());
        assertRecordsEqual(original.captureSnapshot(), restored.captureSnapshot());

        for (int i = 0; i < 100_000 || !original.cpu().isAtInstructionBoundary(); i++){
            original.clock().tick();
            restored.clock().tick();
        }
        final SystemSnapshot after = original.captureSnapshot();
        assertRecordsEqual(after, restored.captureSnapshot());
        assertTrue(after.ram()[0x10] != 0 && after.mapper().prgRam()[0] != 0,
                "test setup: expected the program to have been writing RAM and PRG-RAM");
    }

    @Test
    public void restoreRefusesASnapshotFromADifferentCartridge(){
        final SystemSnapshot snapshot = manuallyTickedNes(busyLoopCartridge(1)).captureSnapshot();
        final NES nes = manuallyTickedNes(busyLoopCartridge(2));

        assertThrows(IllegalArgumentException.class, () -> nes.restoreSnapshot(snapshot));
    }

    @Test
    public void captureAndRestoreAreRefusedWhileRunningButAllowedOncePaused() throws InterruptedException {
        final AudioOutput audioOutput = mock(AudioOutput.class);
        final NES nes = new NES(audioOutput, busyLoopCartridge(0));
        final Thread thread = new Thread(nes::powerOn);
        thread.start();
        verify(audioOutput, timeout(2000)).start();
        try {
            //checked by message: the CPU's own "not at an instruction boundary" refusal is the same type
            assertTrue(assertThrows(IllegalStateException.class, nes::captureSnapshot).getMessage().contains("Pause"));

            assertTrue(nes.pause());
            final SystemSnapshot snapshot = nes.captureSnapshot();
            nes.restoreSnapshot(snapshot);
            nes.resume();

            assertTrue(assertThrows(IllegalStateException.class, () -> nes.restoreSnapshot(snapshot)).getMessage().contains("Pause"));
        } finally {
            nes.powerOff();
            thread.join(5000);
        }
        assertFalse(thread.isAlive());
    }

    /** Same PRG-ROM, one CHR-ROM bank whose first byte is {@code chrByte}. */
    private static Cartridge cartridgeWithChrRom(final int chrByte){
        return TestRoms.nrom().chrSize(0x2000).chr(0, chrByte).cartridge();
    }

    @Test
    public void restoreRefusesASnapshotFromACartridgeDifferingOnlyInChrRom(){
        final SystemSnapshot snapshot = new NES(mock(AudioOutput.class), cartridgeWithChrRom(1), new ManuallyTickedClock()).captureSnapshot();
        final NES nes = new NES(mock(AudioOutput.class), cartridgeWithChrRom(2), new ManuallyTickedClock());

        assertThrows(IllegalArgumentException.class, () -> nes.restoreSnapshot(snapshot));
    }

    /**
     * CodeRabbit's PR #41 finding: a CRC-valid save file can still decode to wrongly-shaped parts. Every
     * part is checked before any is restored, so the mapper/RAM restored ahead of the bad part must
     * not have been touched.
     */
    @Test
    public void restoreRejectingAMalformedPartChangesNothing(){
        final NES nes = manuallyTickedNes(busyLoopCartridge(0));
        for (int i = 0; i < 20_000 || !nes.cpu().isAtInstructionBoundary(); i++){
            nes.clock().tick();
        }
        final SystemSnapshot before = nes.captureSnapshot();
        final SystemSnapshot fresh = manuallyTickedNes(busyLoopCartridge(0)).captureSnapshot();
        final PpuSnapshot ppu = fresh.ppu();
        final SystemSnapshot badRam = new SystemSnapshot(fresh.romCrc32(), fresh.cpu(), fresh.ppu(), fresh.apu(),
                new int[0x400], fresh.mapper());
        final SystemSnapshot badPpu = new SystemSnapshot(fresh.romCrc32(), fresh.cpu(),
                new PpuSnapshot(new int[3], ppu.nametableRam(), ppu.paletteRam(), ppu.timing(), ppu.registers(),
                        ppu.background(), ppu.sprites()),
                fresh.apu(), fresh.ram(), fresh.mapper());

        final SystemSnapshot badMapper = new SystemSnapshot(fresh.romCrc32(), fresh.cpu(), fresh.ppu(), fresh.apu(),
                fresh.ram(), new NromMapperSnapshot(new int[0x1000], new int[0x2000]));

        assertThrows(IllegalArgumentException.class, () -> nes.restoreSnapshot(badRam));
        assertThrows(IllegalArgumentException.class, () -> nes.restoreSnapshot(badPpu));
        assertThrows(IllegalArgumentException.class, () -> nes.restoreSnapshot(badMapper));

        assertRecordsEqual(before, nes.captureSnapshot());
    }

    /** CodeRabbit's PR #41 aside: a merely-stopped clock (unlike a pause) can leave the CPU mid-instruction. */
    @Test
    public void captureWithTheClockStoppedMidInstructionFinishesThatInstructionFirst(){
        final NES nes = manuallyTickedNes(busyLoopCartridge(0));
        nes.clock().tick(); //INX fetched - 1 cycle still to go
        assertFalse(nes.cpu().isAtInstructionBoundary(), "test setup: expected to be mid-instruction");

        final SystemSnapshot snapshot = nes.captureSnapshot();

        assertTrue(nes.cpu().isAtInstructionBoundary());
        assertEquals(1, snapshot.cpu().x(), "the in-flight INX should have completed");
    }

    // --- CPU debug hooks ---

    @Test
    public void tickRateMonitorSeesEveryClockTick(){
        final NES nes = manuallyTickedNes(busyLoopCartridge(0));

        for (int i = 0; i < 1234; i++){
            nes.clock().tick();
        }

        assertEquals(1234, nes.tickRateMonitor().ticks());
    }

    @Test
    public void aNesIsNtscUnlessToldOtherwise(){
        assertEquals(Region.NTSC, new NES(mock(AudioOutput.class), blankCartridge()).region());
    }

    @Test
    public void aNesRemembersItsRegion(){
        final NES nes = new NES(mock(AudioOutput.class), VideoOutput.NO_OP, ControllerConfiguration.NONE, blankCartridge(), Region.PAL);

        assertEquals(Region.PAL, nes.region());
    }

    @Test
    public void intendedCpuHzIsTheNtscCpuClock(){
        assertEquals(1_789_773, NES.intendedCpuHz());
    }

    @Test
    public void ramIsTheCpuRamTheProgramWrites(){
        final NES nes = manuallyTickedNes(busyLoopCartridge(0));
        for (int i = 0; i < 1000; i++){
            nes.clock().tick();
        }

        assertEquals(nes.captureSnapshot().ram()[0x10], nes.ram().read(0x10));
        assertTrue(nes.ram().read(0x10) != 0, "test setup: expected the program to have written $10");
    }

    /**
     * $9000: LDA #$02; STA $4014 (OAM DMA - stalls the CPU ~514 cycles); NOP; JMP $9000. The stall
     * starts on the very tick STA finishes, so the trace must record the NOP once, after the stall,
     * not also on that tick - which it would if it ran before NES's DMA-stall listener.
     */
    @Test
    public void instructionTraceRecordsEachInstructionOnceEvenAcrossAnOamDmaStall(){
        final NES nes = manuallyTickedNes(oamDmaLoopCartridge());

        for (int i = 0; i < 3 * 600; i++){ //a few loops, each ~525 cycles
            nes.clock().tick();
        }

        final int[] recent = nes.instructionTrace().recent();
        assertTrue(recent.length >= 8, "test setup: expected a few loops recorded");
        final int[] loop = {0x9000, 0x9002, 0x9005, 0x9006};
        final int offset = java.util.stream.IntStream.range(0, 4).filter(i -> recent[i] == 0x9000).findFirst().orElseThrow();
        for (int i = offset; i < recent.length; i++){
            assertEquals(loop[(i - offset) % loop.length], recent[i], "trace entry " + i);
        }
    }

    // --- stepping ---

    @Test
    public void stepInstructionRunsExactlyOneInstruction(){
        final NES nes = manuallyTickedNes(busyLoopCartridge(0)); //$9000: INX; STX $10; STX $2001; STX $6000; JMP

        nes.stepInstruction();
        assertEquals(0x9001, nes.cpu().programCounter());
        assertEquals(1, nes.cpu().liveState().x());

        nes.stepInstruction();
        assertEquals(0x9003, nes.cpu().programCounter());
        assertEquals(1, nes.ram().read(0x10));
        assertTrue(nes.cpu().isAtInstructionBoundary());
    }

    @Test
    public void stepInstructionFromMidInstructionJustFinishesIt(){
        final NES nes = manuallyTickedNes(busyLoopCartridge(0));
        nes.clock().tick(); //INX fetched, 1 cycle to go

        nes.stepInstruction();

        assertEquals(0x9001, nes.cpu().programCounter(), "finished INX, didn't also run STX");
        assertEquals(2, nes.tickRateMonitor().ticks(), "INX is 2 cycles in total");
    }

    /** $9000: LDA #$02; STA $4014 (OAM DMA); NOP; JMP $9000 - stepping over the STA includes its whole stall. */
    @Test
    public void stepInstructionIncludesAnOamDmaStallThatFollows(){
        final NES nes = manuallyTickedNes(oamDmaLoopCartridge());
        nes.stepInstruction(); //LDA #$02
        final long before = nes.tickRateMonitor().ticks();

        nes.stepInstruction(); //STA $4014, then the DMA stall

        assertEquals(0x9005, nes.cpu().programCounter());
        assertTrue(nes.tickRateMonitor().ticks() - before >= 514, "the 514-cycle DMA stall belongs to this step");
        assertTrue(nes.cpu().isAtInstructionBoundary());
    }

    @Test
    public void stepInstructionGivesUpRatherThanHangingOnAnInstructionThatNeverEnds(){
        final NES nes = manuallyTickedNes(busyLoopCartridge(0));
        nes.cpu().stall(NES.MAX_CYCLES_PER_STEPPED_INSTRUCTION + 1);

        assertThrows(IllegalStateException.class, nes::stepInstruction);
        assertEquals(NES.MAX_CYCLES_PER_STEPPED_INSTRUCTION, nes.tickRateMonitor().ticks(), "gives up at exactly the cap");
    }

    /** A stall taking exactly the cap still completes - the cap is "more than this many cycles", not "this many". */
    @Test
    public void stepInstructionCompletesAStepTakingExactlyTheCap(){
        final NES nes = manuallyTickedNes(busyLoopCartridge(0));
        nes.cpu().stall(NES.MAX_CYCLES_PER_STEPPED_INSTRUCTION); //a stall between instructions is a step of its own

        nes.stepInstruction();

        assertEquals(NES.MAX_CYCLES_PER_STEPPED_INSTRUCTION, nes.tickRateMonitor().ticks());
        assertTrue(nes.cpu().isAtInstructionBoundary());
    }

    @Test
    public void stepCyclesRunsExactlyThatManyCycles(){
        final NES nes = manuallyTickedNes(busyLoopCartridge(0));

        nes.stepCycles(1);
        assertEquals(1, nes.tickRateMonitor().ticks());
        assertFalse(nes.cpu().isAtInstructionBoundary(), "can leave the CPU mid-instruction");

        nes.stepCycles(29_781);
        assertEquals(29_782, nes.tickRateMonitor().ticks());
    }

    @Test
    public void stepCyclesRejectsNothingOrLess(){
        final NES nes = manuallyTickedNes(busyLoopCartridge(0));

        assertThrows(IllegalArgumentException.class, () -> nes.stepCycles(0));
        assertThrows(IllegalArgumentException.class, () -> nes.stepCycles(-1));
        assertEquals(0, nes.tickRateMonitor().ticks());
    }

    @Test
    public void steppingIsRefusedWhileRunningUnpaused(){
        final Clock runningClock = mock(Clock.class);
        org.mockito.Mockito.when(runningClock.isRunning()).thenReturn(true);
        final NES nes = new NES(mock(AudioOutput.class), busyLoopCartridge(0), runningClock);

        assertTrue(assertThrows(IllegalStateException.class, nes::stepInstruction).getMessage().contains("Pause"));
        assertTrue(assertThrows(IllegalStateException.class, () -> nes.stepCycles(1)).getMessage().contains("Pause"));
        org.mockito.Mockito.verify(runningClock, never()).tick();
    }

    @Test
    public void stepFrameRunsToTheNextPresentedFrameThenFinishesTheInstruction(){
        final VideoOutput videoOutput = mock(VideoOutput.class);
        final NES nes = new NES(mock(AudioOutput.class), videoOutput, busyLoopCartridge(0), new ManuallyTickedClock());
        nes.cpu().reset();

        nes.stepFrame();
        verify(videoOutput, org.mockito.Mockito.times(1)).present(any());
        assertTrue(nes.cpu().isAtInstructionBoundary());
        final long afterFirst = nes.tickRateMonitor().ticks();
        //frames end at varying points in this 16-cycle loop, so check a few - each must stop between instructions
        for (int frame = 2; frame <= 6; frame++){
            nes.stepFrame();
            assertTrue(nes.cpu().isAtInstructionBoundary(), "frame " + frame);
        }

        verify(videoOutput, org.mockito.Mockito.times(6)).present(any());
        final double averageFrameCycles = (nes.tickRateMonitor().ticks() - afterFirst) / 5.0;
        //one NTSC frame (29,780.5 cycles), give or take the few cycles of finishing an instruction
        assertTrue(averageFrameCycles >= 29_775 && averageFrameCycles <= 29_790, "a frame step averaged " + averageFrameCycles + " cycles");
    }

    @Test
    public void stepFrameGivesUpRatherThanHangingIfNoFrameFinishes(){
        final VideoOutput videoOutput = mock(VideoOutput.class);
        final NES nes = new NES(mock(AudioOutput.class), videoOutput, busyLoopCartridge(0), new ManuallyTickedClock());

        assertThrows(IllegalStateException.class, () -> nes.stepFrame(100));
        assertEquals(100, nes.tickRateMonitor().ticks(), "gives up at exactly the cap");
        verify(videoOutput, never()).present(any());
    }

    @Test
    public void stepFrameIsRefusedWhileRunningUnpaused(){
        final Clock runningClock = mock(Clock.class);
        org.mockito.Mockito.when(runningClock.isRunning()).thenReturn(true);
        final NES nes = new NES(mock(AudioOutput.class), busyLoopCartridge(0), runningClock);

        assertTrue(assertThrows(IllegalStateException.class, nes::stepFrame).getMessage().contains("Pause"));
        org.mockito.Mockito.verify(runningClock, never()).tick();
    }

    // --- memory editing ---

    @Test
    public void pokeWhileNotRunningAppliesImmediatelyIncludingThroughMirrors(){
        final NES nes = manuallyTickedNes(busyLoopCartridge(0));

        nes.pokeMemory(0x0010, 5);
        assertEquals(5, nes.ram().read(0x0010));

        nes.pokeMemory(0x1810, 6);
        assertEquals(6, nes.ram().read(0x0010), "a mirror edits the real byte");
    }

    @Test
    public void pokeWhileRunningWaitsForTheClockThreadsNextTick(){
        final ManuallyTickedClock clock = new ManuallyTickedClock();
        final NES nes = new NES(mock(AudioOutput.class), busyLoopCartridge(0), clock);
        nes.cpu().reset();
        clock.setRunning(true);

        nes.pokeMemory(0x0300, 7); //an address the program never writes

        assertEquals(0, nes.ram().read(0x0300), "not written from this thread while running");
        clock.tick();
        assertEquals(7, nes.ram().read(0x0300));
    }

    @Test
    public void pokeWhilePausedAppliesImmediately(){
        final NES nes = manuallyTickedNes(busyLoopCartridge(0));
        assertTrue(nes.pause()); //ManuallyTickedClock "pauses" fine

        nes.pokeMemory(0x0300, 8);

        assertEquals(8, nes.ram().read(0x0300));
    }

    @Test
    public void prgRamEditsDoNotTriggerABatterySave(){
        final NES nes = manuallyTickedNes(busyLoopCartridge(0));
        final Runnable onPrgRamWrite = mock(Runnable.class);
        nes.cartridge().setOnPrgRamWrite(onPrgRamWrite);

        nes.pokeMemory(0x6123, 9);

        assertEquals(9, nes.cartridge().read(0x6123));
        verify(onPrgRamWrite, never()).run();
    }

    @Test
    public void pokeRefusesRegistersAndRomWithoutTouchingAnything(){
        final NES nes = manuallyTickedNes(busyLoopCartridge(0));
        final int romByte = nes.cartridge().read(0x9000);

        assertThrows(IllegalArgumentException.class, () -> nes.pokeMemory(0x9000, 0x00));
        assertThrows(IllegalArgumentException.class, () -> nes.pokeMemory(0x2000, 0x00));
        assertEquals(romByte, nes.cartridge().read(0x9000));
    }

    /** The busy loop stores X to $10 every 16 cycles - a lock must win over that while it lasts. */
    @Test
    public void aLockHoldsAgainstTheGamesOwnWritesUntilUnlocked(){
        final ManuallyTickedClock clock = new ManuallyTickedClock();
        final NES nes = new NES(mock(AudioOutput.class), busyLoopCartridge(0), clock);
        nes.cpu().reset();
        clock.setRunning(true);

        nes.lockMemory(0x0010, 0x77);
        for (int i = 0; i < 1000; i++){
            clock.tick();
            assertEquals(0x77, nes.ram().read(0x0010), "after tick " + i);
        }
        assertEquals(java.util.Map.of(0x0010, 0x77), nes.lockedMemory());

        nes.unlockMemory(0x0010);
        for (int i = 0; i < 100; i++){
            clock.tick();
        }
        assertTrue(nes.ram().read(0x0010) != 0x77, "the game's own writes stick again");
        assertTrue(nes.lockedMemory().isEmpty());
    }

    @Test
    public void lockingWhileNotRunningSetsTheValueStraightAway(){
        final NES nes = manuallyTickedNes(busyLoopCartridge(0));

        nes.lockMemory(0x0300, 0x42);

        assertEquals(0x42, nes.ram().read(0x0300));
    }

    /**
     * CodeRabbit's PR #48 finding: stop() alone lets the clock thread finish its current frame after
     * powerOff() returns, while pokeMemory()/captureSnapshot()/steps already treat it as stopped. The
     * negative check is a fixed window - a still-running frame (~30,000 ticks) shows within microseconds.
     */
    @Test
    public void powerOffReturnsOnlyOnceTheClockHasStoppedTicking() throws InterruptedException {
        final AudioOutput audioOutput = mock(AudioOutput.class);
        final NES nes = new NES(audioOutput, busyLoopCartridge(0));
        final Thread thread = new Thread(nes::powerOn);
        thread.start();
        verify(audioOutput, timeout(2000)).start();

        nes.powerOff();
        final long ticksAtPowerOff = nes.tickRateMonitor().ticks();
        Thread.sleep(100);

        assertEquals(ticksAtPowerOff, nes.tickRateMonitor().ticks(), "nothing may tick after powerOff() returns");
        thread.join(5000);
        assertFalse(thread.isAlive());
    }

    // --- speed ---

    @Test
    public void speedStartsAtRealTime(){
        assertEquals(1.0, manuallyTickedNes(blankCartridge()).speed());
    }

    @Test
    public void setSpeedPacesTheClock(){
        final NES nes = new NES(mock(AudioOutput.class), blankCartridge(), new FPSClock(1_789_773, 60, new SystemTimeSource(), new ThreadSleeper()));

        nes.setSpeed(2);

        assertEquals(2.0, nes.speed());
        assertEquals(2.0, nes.clock().speed());
    }

    @Test
    public void speedIsLimitedToTheSupportedRange(){
        final NES nes = manuallyTickedNes(blankCartridge());

        nes.setSpeed(NES.MIN_SPEED);
        nes.setSpeed(NES.MAX_SPEED);
        for (final double outOfRange : new double[]{NES.MIN_SPEED - 0.01, NES.MAX_SPEED + 0.01, Double.NaN}){
            assertThrows(IllegalArgumentException.class, () -> nes.setSpeed(outOfRange), String.valueOf(outOfRange));
        }
        assertEquals(NES.MAX_SPEED, nes.speed(), "a rejected speed changes nothing");
    }

    /**
     * Pitch-shifting: at 2x the CPU runs twice the cycles per real second, so each 44.1kHz output sample has to
     * cover twice as many - half as many samples per frame. Takes effect from the frame after the change.
     */
    @Test
    public void doubleSpeedRetunesAudioSoEachFrameMakesHalfTheSamples(){
        final AudioOutput audio = mock(AudioOutput.class);
        final NES nes = new NES(audio, busyLoopCartridge(0), new ManuallyTickedClock());
        nes.cpu().reset();
        nes.stepFrame(); //settle into whole frames
        final long atRealTime = audioSamplesDuring(audio, nes::stepFrame);

        nes.setSpeed(2);
        nes.stepFrame(); //retunes at this frame's end
        final long atDouble = audioSamplesDuring(audio, nes::stepFrame);

        assertEquals(atRealTime / 2.0, atDouble, 3, "real time: " + atRealTime + " samples a frame, double: " + atDouble);
    }

    private static long audioSamplesDuring(final AudioOutput audio, final Runnable action){
        clearInvocations(audio);
        action.run();
        return mockingDetails(audio).getInvocations().stream().filter(i -> i.getMethod().getName().equals("write")).count();
    }
}
