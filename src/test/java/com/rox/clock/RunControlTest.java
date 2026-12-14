package com.rox.clock;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.BooleanSupplier;

import static org.junit.jupiter.api.Assertions.*;

@Timeout(value = 10, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
class RunControlTest {
    private final RunControl control = new RunControl();

    private static void awaitTrue(final BooleanSupplier condition, final String what) throws InterruptedException {
        final long deadline = System.nanoTime() + 5_000_000_000L;
        while (!condition.getAsBoolean()){
            assertTrue(System.nanoTime() < deadline, "timed out waiting for " + what);
            Thread.sleep(1);
        }
    }

    /** A run loop on another thread that parks as soon as a pause is requested, then ends */
    private Thread startRunLoopThatParksOnce(){
        assertTrue(control.begin());
        final Thread loop = new Thread(() -> {
            try {
                while (!control.isPauseRequested()){
                    Thread.onSpinWait();
                }
                control.parkUntilResumed();
            } catch (InterruptedException e){
                Thread.currentThread().interrupt();
            } finally {
                control.end();
            }
        });
        loop.start();
        return loop;
    }

    @Test
    void beginStartsRunning(){
        assertFalse(control.isRunning());
        assertTrue(control.begin());
        assertTrue(control.isRunning());
    }

    @Test
    void beginWhileRunningThrows(){
        control.begin();
        assertThrows(IllegalStateException.class, control::begin);
    }

    @Test
    void stopWhilePreparedCancelsThatRunOnly(){
        control.prepare();
        control.stop();

        assertFalse(control.begin(), "cancelled run must not start");
        assertFalse(control.isRunning());
        assertTrue(control.begin(), "the cancel is used up");
    }

    @Test
    void stopWithoutPrepareCancelsNothing(){
        control.stop();

        assertTrue(control.begin());
    }

    @Test
    void prepareClearsAnEarlierCancel(){
        control.prepare();
        control.stop();
        control.prepare();

        assertTrue(control.begin());
    }

    @Test
    void endStopsAndClearsAPauseRequest(){
        control.begin();
        control.requestPause();

        control.end();

        assertFalse(control.isRunning());
        assertFalse(control.isPauseRequested());
    }

    @Test
    void pauseRequestIgnoredWhenIdle(){
        control.requestPause();

        assertFalse(control.isPauseRequested());
    }

    @Test
    void pauseRequestSticksWhenPrepared(){
        control.prepare();
        control.requestPause();

        assertTrue(control.isPauseRequested());
    }

    @Test
    void pauseRequestIgnoredWhenThePreparedRunWasCancelled(){
        control.prepare();
        control.stop();
        control.requestPause();

        assertFalse(control.isPauseRequested());
    }

    @Test
    void pauseRequestSticksWhenRunning(){
        control.begin();
        control.requestPause();

        assertTrue(control.isPauseRequested());
    }

    @Test
    void stopClearsAPauseRequest(){
        control.begin();
        control.requestPause();

        control.stop();

        assertFalse(control.isPauseRequested());
    }

    @Test
    void resumeClearsAPauseRequest(){
        control.begin();
        control.requestPause();

        control.resume();

        assertFalse(control.isPauseRequested());
    }

    @Test
    void pauseWhenIdleReturnsAtOnceUnparked(){
        assertFalse(control.pauseAndAwaitParked());
    }

    @Test
    void parkWithoutAPauseRequestReturnsAtOnce() throws InterruptedException {
        control.parkUntilResumed();

        assertFalse(control.pauseAndAwaitParked(), "not left parked");
    }

    @Test
    void pauseWaitsUntilTheRunLoopParksThenResumeReleasesIt() throws InterruptedException {
        final Thread loop = startRunLoopThatParksOnce();

        assertTrue(control.pauseAndAwaitParked());
        assertTrue(loop.isAlive(), "parked, not ended");

        control.resume();
        loop.join();
        assertFalse(control.isRunning());
    }

    @Test
    void stopReleasesAParkedRunLoop() throws InterruptedException {
        final Thread loop = startRunLoopThatParksOnce();
        assertTrue(control.pauseAndAwaitParked());

        control.stop();

        loop.join();
    }

    @Test
    void pauseWaitsOutAnInterruptAndKeepsIt() throws InterruptedException {
        final Thread loop = startRunLoopThatParksOnce();

        Thread.currentThread().interrupt();
        final boolean parked = control.pauseAndAwaitParked();

        assertTrue(Thread.interrupted(), "interrupt kept for the caller");
        assertTrue(parked, "didn't give up waiting on the interrupt");
        control.resume();
        loop.join();
    }

    @Test
    void stopAndAwaitEndedReturnsAtOnceWhenNotInARun(){
        control.stopAndAwaitEnded();

        assertFalse(control.isRunning());
    }

    @Test
    void stopAndAwaitEndedWaitsForEnd() throws InterruptedException {
        control.begin();
        final AtomicBoolean returned = new AtomicBoolean();
        final Thread stopper = new Thread(() -> {
            control.stopAndAwaitEnded();
            returned.set(true);
        });
        stopper.start();

        awaitTrue(() -> stopper.getState() == Thread.State.WAITING, "stopper to wait");
        assertFalse(returned.get());
        assertFalse(control.isRunning(), "stopped before waiting");

        control.end();
        stopper.join();
        assertTrue(returned.get());
    }

    @Test
    void stopAndAwaitEndedWaitsOutAnInterruptAndKeepsIt() throws InterruptedException {
        control.begin();
        final AtomicBoolean keptInterrupt = new AtomicBoolean();
        final Thread stopper = new Thread(() -> {
            control.stopAndAwaitEnded();
            keptInterrupt.set(Thread.currentThread().isInterrupted());
        });
        stopper.start();
        awaitTrue(() -> stopper.getState() == Thread.State.WAITING, "stopper to wait");

        stopper.interrupt();
        awaitTrue(() -> stopper.getState() == Thread.State.WAITING && !stopper.isInterrupted(), "stopper to wait again");
        assertTrue(stopper.isAlive(), "didn't give up waiting on the interrupt");

        control.end();
        stopper.join();
        assertTrue(keptInterrupt.get());
    }
}
