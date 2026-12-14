package com.rox.cpu.mos6502;

import com.rox.mem.Latched8BitMemoryBus;
import com.rox.mem.Memory;
import com.rox.mem.MemoryBus8Bit;
import com.rox.mem.RAM;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * When the CPU polls for interrupts, per https://www.nesdev.org/wiki/CPU_interrupts:
 * "it's really the status of the interrupt lines at the end of the second-to-last cycle that matters."
 * <p>
 * A line raised before tick {@code k} is seen by a poll at the end of tick {@code k}.
 */
public class MOS6502InterruptPollingTest {
    private static final int HANDLER = 0x9000;
    private static final int NOP = MOS6502OpCode.NOP_IMP.getId();
    private static final int BNE = MOS6502OpCode.BNE_REL.getId();
    private static final int MAX_TICKS = 100;

    private Memory ram;
    private MOS6502Environment env;
    private MOS6502 cpu;

    @BeforeEach
    public void setup(){
        ram = new RAM(65536);
        for (int address = 0x8000; address < 0x8200; address++){
            ram.write(address, NOP);
        }
        ram.write(HANDLER, NOP);
        ram.write(0xFFFA, HANDLER & 0xFF);
        ram.write(0xFFFB, HANDLER >> 8);
        ram.write(0xFFFE, HANDLER & 0xFF);
        ram.write(0xFFFF, HANDLER >> 8);
        env = new MOS6502Environment();
        env.setPC(0x8000);
        cpu = new MOS6502(new Latched8BitMemoryBus(new MemoryBus8Bit(ram)), env);
    }

    private void tick(final int ticks){
        for (int i = 0; i < ticks; i++){
            cpu.tick();
        }
    }

    /** Ticks until the interrupt sequence has loaded the handler address, returning how many it took */
    private int ticksUntilHandler(){
        int ticks = 0;
        while (env.getPC() != HANDLER && ticks < MAX_TICKS){
            cpu.tick();
            ticks++;
        }
        assertEquals(HANDLER, env.getPC(), "interrupt never taken");
        return ticks;
    }

    /** The return address the interrupt sequence pushed (PCH, PCL, then P) */
    private int pushedReturnAddress(){
        final int sp = env.getStackPointer();
        return (ram.read(0x0100 | ((sp + 3) & 0xFF)) << 8) | ram.read(0x0100 | ((sp + 2) & 0xFF));
    }

    private int pushedStatus(){
        return ram.read(0x0100 | ((env.getStackPointer() + 1) & 0xFF));
    }

    @Test
    public void nmiBeforeTheSecondToLastCycleEndsIsTakenAfterThisInstruction(){
        ram.write(0x8000, MOS6502OpCode.LDA_Z.getId()); //3 cycles
        ram.write(0x8001, 0x10);
        cpu.tick();

        cpu.signalNMI(); //seen at the end of cycle 2, the second-to-last
        assertEquals(1 + 2 + 7, 1 + ticksUntilHandler());
        assertEquals(0x8002, pushedReturnAddress());
    }

    @Test
    public void nmiDuringTheLastCycleWaitsForOneMoreInstruction(){
        ram.write(0x8000, MOS6502OpCode.LDA_Z.getId());
        ram.write(0x8001, 0x10);
        tick(2);

        cpu.signalNMI(); //only seen during the last cycle - too late for this instruction
        assertEquals(1 + 2 + 7, ticksUntilHandler(), "LDA's last cycle, a whole NOP, then the sequence");
        assertEquals(0x8003, pushedReturnAddress());
    }

    @Test
    public void irqRaisedAtAnInstructionBoundaryWaitsForOneMoreInstruction(){
        tick(2); //NOP done
        env.setIRQLine(true);

        assertEquals(2 + 7, ticksUntilHandler());
        assertEquals(0x8002, pushedReturnAddress());
    }

    @Test
    public void cliWithIrqPendingRunsTheNextInstructionFirst(){
        //"CLI, SEI, and PLP all change the I flag after polling for interrupts"
        ram.write(0x8000, MOS6502OpCode.CLI_IMP.getId());
        env.setI(true);
        env.setIRQLine(true);

        assertEquals(2 + 2 + 7, ticksUntilHandler(), "CLI, then a NOP, then the sequence");
        assertEquals(0x8002, pushedReturnAddress());
    }

    @Test
    public void seiWithIrqPendingIsStillInterruptedOnce(){
        ram.write(0x8000, MOS6502OpCode.SEI_IMP.getId());
        env.setIRQLine(true);

        assertEquals(2 + 7, ticksUntilHandler());
        assertEquals(0x8001, pushedReturnAddress());
        assertEquals(0x04, pushedStatus() & 0x04, "SEI had already set I when the status was pushed");
    }

    @Test
    public void rtiRestoresIBeforePollingSoAPendingIrqIsTakenStraightAfter(){
        //"RTI ... restoring the I flag from the stack before polling for interrupts"
        ram.write(0x8000, MOS6502OpCode.RTI_IMP.getId());
        env.setStackPointer(0xFC);
        ram.write(0x01FD, 0x00); //P: I clear
        ram.write(0x01FE, 0x00); //PCL
        ram.write(0x01FF, 0x81); //PCH -> $8100
        env.setI(true);
        env.setIRQLine(true);

        assertEquals(6 + 7, ticksUntilHandler(), "RTI, then straight into the sequence");
        assertEquals(0x8100, pushedReturnAddress());
    }

    @Test
    public void notTakenBranchPollsAtTheEndOfItsFirstCycle(){
        //"Interrupts are always polled before the second CPU cycle (the operand fetch)"
        ram.write(0x8000, BNE);
        ram.write(0x8001, 0x02);
        env.setZ(true); //not taken, 2 cycles

        cpu.signalNMI();
        assertEquals(2 + 7, ticksUntilHandler());
        assertEquals(0x8002, pushedReturnAddress());
    }

    @Test
    public void notTakenBranchMissesAnNmiDuringItsOperandFetch(){
        ram.write(0x8000, BNE);
        ram.write(0x8001, 0x02);
        env.setZ(true);
        cpu.tick();

        cpu.signalNMI();
        assertEquals(1 + 2 + 7, ticksUntilHandler());
        assertEquals(0x8003, pushedReturnAddress());
    }

    @Test
    public void takenBranchIsInterruptedByWhatItPolledInItsFirstCycle(){
        ram.write(0x8000, BNE);
        ram.write(0x8001, 0x02); //-> $8004, same page, 3 cycles

        cpu.signalNMI();
        assertEquals(3 + 7, ticksUntilHandler());
        assertEquals(0x8004, pushedReturnAddress());
    }

    @Test
    public void takenBranchDoesNotPollBeforeItsThirdCycle(){
        //"but not before the third CPU cycle on a taken branch"
        ram.write(0x8000, BNE);
        ram.write(0x8001, 0x02);
        cpu.tick();

        cpu.signalNMI(); //seen at the end of cycle 2, which a taken branch doesn't poll
        assertEquals(2 + 2 + 7, ticksUntilHandler(), "branch's last 2 cycles, the NOP at $8004, then the sequence");
        assertEquals(0x8005, pushedReturnAddress());
    }

    @Test
    public void pageCrossingTakenBranchAlsoPollsBeforeItsPchFixup(){
        //"polled before the PCH fixup cycle"
        ram.write(0x80FA, BNE);
        ram.write(0x80FB, 0x10); //-> $810C, page cross, 4 cycles
        env.setPC(0x80FA);
        tick(2);

        cpu.signalNMI(); //seen at the end of cycle 3, before the PCH fixup
        assertEquals(2 + 7, ticksUntilHandler());
        assertEquals(0x810C, pushedReturnAddress());
    }

    @Test
    public void pageCrossingTakenBranchKeepsWhatItPolledInItsFirstCycle(){
        //"An interrupt being detected at either of these polling points ... will trigger a CPU interrupt"
        ram.write(0x80FA, BNE);
        ram.write(0x80FB, 0x10);
        env.setPC(0x80FA);
        env.setIRQLine(true);
        cpu.tick();
        env.setIRQLine(false); //gone by the second polling point

        assertEquals(4 + 7, 1 + ticksUntilHandler());
        assertEquals(0x810C, pushedReturnAddress());
    }

    @Test
    public void pageCrossingTakenBranchMissesAnNmiDuringItsPchFixup(){
        ram.write(0x80FA, BNE);
        ram.write(0x80FB, 0x10);
        env.setPC(0x80FA);
        tick(3);

        cpu.signalNMI();
        assertEquals(1 + 2 + 7, ticksUntilHandler());
        assertEquals(0x810D, pushedReturnAddress());
    }

    @Test
    public void pageCrossingInstructionPollsAtItsRealSecondToLastCycle(){
        ram.write(0x8000, MOS6502OpCode.LDA_ABS_X.getId());
        ram.write(0x8001, 0xFF);
        ram.write(0x8002, 0x20); //$20FF + X crosses a page: 5 cycles
        env.setX(1);
        tick(3);

        cpu.signalNMI(); //seen at the end of cycle 4, the second-to-last once the page cross is known
        assertEquals(2 + 7, ticksUntilHandler());
        assertEquals(0x8003, pushedReturnAddress());
    }

    @Test
    public void handlersFirstInstructionAlwaysRuns(){
        //"The interrupt sequences themselves do not perform interrupt polling"
        cpu.signalNMI();
        tick(2 + 3); //NOP, then part-way into the sequence
        cpu.signalNMI();
        tick(4);
        assertEquals(HANDLER, env.getPC());

        tick(2 + 7);

        assertEquals(HANDLER, env.getPC());
        assertEquals(HANDLER + 1, pushedReturnAddress(), "the handler's first instruction ran before the second NMI");
    }

    /** Ticks for {@code cpu} to reach the handler, capped */
    private static int ticksUntilHandler(final MOS6502 cpu){
        int ticks = 0;
        while (cpu.programCounter() != HANDLER && ticks < MAX_TICKS){
            cpu.tick();
            ticks++;
        }
        return ticks;
    }

    /** Ticks to the handler from where {@link #cpu} stands, with and without a snapshot/restore first */
    private void assertRestoreKeepsTheInterruptOnTime(final int expectedTicks){
        final MOS6502Snapshot boundary = cpu.snapshot();
        final MOS6502 restored = new MOS6502(new Latched8BitMemoryBus(new MemoryBus8Bit(ram)));
        restored.restore(boundary);

        assertEquals(expectedTicks, ticksUntilHandler(cpu), "uninterrupted");
        assertEquals(expectedTicks, ticksUntilHandler(restored), "restored");
    }

    @Test
    public void restoringAtABoundaryKeepsAnUnpolledNmiWaitingOneInstruction(){
        tick(2); //NOP done
        cpu.signalNMI();

        assertRestoreKeepsTheInterruptOnTime(2 + 7);
    }

    @Test
    public void restoringAfterSeiKeepsTheIrqItAlreadyPolled(){
        ram.write(0x8000, MOS6502OpCode.SEI_IMP.getId());
        env.setIRQLine(true);
        tick(2); //SEI polled the IRQ, then set I

        assertRestoreKeepsTheInterruptOnTime(7);
    }
}
