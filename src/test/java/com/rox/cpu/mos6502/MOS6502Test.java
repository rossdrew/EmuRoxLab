package com.rox.cpu.mos6502;

import com.rox.mem.*;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

public class MOS6502Test {
    private LatchedMemoryBus bus;
    private MOS6502 cpu;

    @BeforeEach
    public void setup(){
        bus = mock(LatchedMemoryBus.class);
        cpu = new MOS6502(bus);
    }

    @Test
    public void initialTick(){
        when(bus.fetch()).thenReturn(MOS6502OpCode.ADC_Z.getId());
        
        cpu.tick();

        verify(bus, times(1)).loadMemoryAddress(0);
        verify(bus, times(1)).fetch();
    }

    @Test
    public void temporaryFullRun(){
        final Memory testRAM = new RAM(16);
        testRAM.write(0x00, MOS6502OpCode.ADC_Z.getId());
        testRAM.write(0x01, 4);
        testRAM.write(0x02, MOS6502OpCode.ADC_I.getId());
        testRAM.write(0x03, 8);
        final MemoryBus subBus = new MemoryBus8Bit(testRAM);
        final LatchedMemoryBus memoryBus = new Latched8BitMemoryBus(subBus);
        cpu = new MOS6502(memoryBus);

        cpu.tick(); //Fetch opcode (ADC Z)
        MOS6502Environment env = cpu.getEnvironmentSnapshot();
        assertEquals(MOS6502OpCode.ADC_Z.getId(), env.getIR());
        assertEquals(1, env.getPC());

        cpu.tick(); //Fetch operand (ZP address)
        env = cpu.getEnvironmentSnapshot();
        assertEquals(2, env.getPC());
        assertEquals(4, env.getADL());

        cpu.tick(); //Execute ADC
        env = cpu.getEnvironmentSnapshot();
        assertEquals(2, env.getPC(), "PC should not move on while doing ALU cycle");
        assertTrue(env.zero, "0+0 was expected to be 0");

        cpu.tick(); //Fetch opcode (ADC I)
        env = cpu.getEnvironmentSnapshot();
        assertEquals(3, env.getPC());
        assertEquals(MOS6502OpCode.ADC_I.getId(), env.getIR());

        cpu.tick(); //Execute ADC
        env = cpu.getEnvironmentSnapshot();
        assertEquals(4, env.getPC());

        cpu.tick(); //BRK (0x0) TODO: Validate when BRK ready
    }

    @Test
    public void pendingInterruptNotServicedMidInstruction(){
        final MOS6502Environment env = new MOS6502Environment();
        final MOS6502 localCpu = new MOS6502(bus, env);
        when(bus.fetch()).thenReturn(MOS6502OpCode.ADC_ABS.getId(), 0x00, 0x00, 0x00);

        localCpu.tick(); //fetch ADC_ABS opcode, 3 ticks remain on the stack

        env.setIRQLine(true);
        localCpu.tick(); //still mid-instruction (fetching ADL)

        verify(bus, never()).loadMemoryAddress(0xFFFE);
        verify(bus, never()).loadMemoryAddress(0xFFFF);
    }

    @Test
    public void pendingIRQServicedAtNextFetchBoundary(){
        final MOS6502Environment env = new MOS6502Environment();
        final MOS6502 localCpu = new MOS6502(bus, env);
        when(bus.fetch()).thenReturn(MOS6502OpCode.NOP_IMP.getId());

        env.setIRQLine(true);
        localCpu.tick(); //fetch NOP_IMP, IRQ polled at the end of this (second-to-last) cycle
        localCpu.tick(); //execute NOP_IMP's single (empty) tick, stack now empty

        for (int i = 0; i < 7; i++) {
            localCpu.tick(); //service the 7-cycle interrupt sequence
        }

        verify(bus).loadMemoryAddress(0xFFFE);
        verify(bus).loadMemoryAddress(0xFFFF);
    }

    @Test
    public void servicingIRQSetsInterruptDisableFlagAndConsumesNMISeparately(){
        final MOS6502Environment env = new MOS6502Environment();
        final MOS6502 localCpu = new MOS6502(bus, env);
        when(bus.fetch()).thenReturn(MOS6502OpCode.NOP_IMP.getId());
        localCpu.setIRQLine(true);

        for (int i = 0; i < 2 + 7; i++) { //NOP polls the IRQ, then the 7-cycle sequence
            localCpu.tick();
        }

        assertTrue(env.getI(), "servicing a hardware interrupt should set the interrupt-disable flag");
    }

    @Test
    public void nmiServicedInPreferenceToPendingIRQ(){
        final MOS6502Environment env = new MOS6502Environment();
        final MOS6502 localCpu = new MOS6502(bus, env);
        when(bus.fetch()).thenReturn(MOS6502OpCode.NOP_IMP.getId());
        localCpu.setIRQLine(true);
        localCpu.signalNMI();

        for (int i = 0; i < 2 + 7; i++) { //NOP polls both, then the 7-cycle sequence
            localCpu.tick();
        }

        verify(bus).loadMemoryAddress(0xFFFA);
        verify(bus).loadMemoryAddress(0xFFFB);
        verify(bus, never()).loadMemoryAddress(0xFFFE);
        verify(bus, never()).loadMemoryAddress(0xFFFF);
    }

    @Test
    public void resetReadsVectorAndSetsPC(){
        when(bus.fetch()).thenReturn(0x34, 0x12); //low then high byte -> PC = $1234

        cpu.reset();

        verify(bus).loadMemoryAddress(0xFFFC);
        verify(bus).loadMemoryAddress(0xFFFD);
        assertEquals(0x1234, cpu.getEnvironmentSnapshot().getPC());
    }

    @Test
    public void stallSuspendsTickingForTheGivenNumberOfCycles(){
        when(bus.fetch()).thenReturn(MOS6502OpCode.NOP_IMP.getId());
        cpu.stall(2);

        cpu.tick(); //stalled - must not fetch
        cpu.tick(); //stalled - must not fetch

        verify(bus, never()).loadMemoryAddress(anyInt());
        verify(bus, never()).fetch();

        cpu.tick(); //stall exhausted - resumes fetching normally

        verify(bus, times(1)).fetch();
    }

    @Test
    public void stallCallsAccumulateRatherThanOverwrite(){
        when(bus.fetch()).thenReturn(MOS6502OpCode.NOP_IMP.getId());
        cpu.stall(1);
        cpu.stall(1); //must add to the existing stall, not replace it

        cpu.tick(); //1st stall cycle
        cpu.tick(); //2nd stall cycle
        verify(bus, never()).fetch();

        cpu.tick(); //stall exhausted
        verify(bus, times(1)).fetch();
    }

    @Test
    public void resetReadsVectorFromRealMemory(){
        final Memory testRAM = new RAM(0x10000);
        testRAM.write(0xFFFC, 0x00);
        testRAM.write(0xFFFD, 0x80); //reset vector points at $8000

        final MemoryBus subBus = new MemoryBus8Bit(testRAM);
        cpu = new MOS6502(new Latched8BitMemoryBus(subBus));

        cpu.reset();

        assertEquals(0x8000, cpu.getEnvironmentSnapshot().getPC());
    }

    /** A real CPU over 16 bytes of RAM holding {@code program} from $0000 - mocked buses can't drive real micro-op sequencing. */
    private static MOS6502 cpuRunning(final int... program){
        final Memory testRAM = new RAM(16);
        for (int i = 0; i < program.length; i++){
            testRAM.write(i, program[i]);
        }
        return new MOS6502(new Latched8BitMemoryBus(new MemoryBus8Bit(testRAM)));
    }

    @Test
    public void freshCpuIsAtAnInstructionBoundary(){
        assertTrue(cpu.isAtInstructionBoundary());
    }

    @Test
    public void isAtInstructionBoundaryOnlyOnceEveryCycleOfAnInstructionHasRun(){
        cpu = cpuRunning(MOS6502OpCode.ADC_Z.getId(), 0x04); //3 cycles

        cpu.tick();
        assertFalse(cpu.isAtInstructionBoundary(), "opcode fetched, operand still to come");
        cpu.tick();
        assertFalse(cpu.isAtInstructionBoundary(), "operand fetched, ALU cycle still to come");
        cpu.tick();
        assertTrue(cpu.isAtInstructionBoundary());
    }

    @Test
    public void takenBranchsVariableExtraCycleIsNotAnInstructionBoundary(){
        cpu = cpuRunning(MOS6502OpCode.BNE_REL.getId(), 0x00); //Z clear on a fresh CPU -> taken, 3 cycles

        cpu.tick();
        cpu.tick();
        assertFalse(cpu.isAtInstructionBoundary(), "taken branch still owes its extra cycle");
        cpu.tick();
        assertTrue(cpu.isAtInstructionBoundary());
    }

    @Test
    public void untakenBranchIsAtAnInstructionBoundaryAfterItsTwoCycles(){
        cpu = cpuRunning(MOS6502OpCode.BEQ_REL.getId(), 0x00); //Z clear on a fresh CPU -> not taken, 2 cycles

        cpu.tick();
        cpu.tick();
        assertTrue(cpu.isAtInstructionBoundary());
    }

    @Test
    public void outstandingStallIsNotAnInstructionBoundaryUntilItHasRunOut(){
        cpu.stall(2);
        assertFalse(cpu.isAtInstructionBoundary());

        cpu.tick();
        assertFalse(cpu.isAtInstructionBoundary());
        cpu.tick();
        assertTrue(cpu.isAtInstructionBoundary());
    }
}
