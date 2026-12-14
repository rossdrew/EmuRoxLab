package com.rox.clock;

import java.util.function.BooleanSupplier;

/**
 * The run/pause/stop handshake between a clock's {@code run()} thread and the threads controlling it.
 * Every method locks this object; {@link #isRunning()} and {@link #isPauseRequested()} are lock-free so
 * the run loop can check them every tick.
 */
final class RunControl {
    private volatile boolean running = false;
    /** Volatile so the run loop can check it every tick without the lock */
    private volatile boolean pauseRequested = false;
    /** The run loop is waiting in {@link #parkUntilResumed()} */
    private boolean parked = false;
    /** {@link #prepare()} called and {@link #begin()} not yet */
    private boolean runPrepared = false;
    /** A {@link #stop()} arrived while {@link #runPrepared} */
    private boolean runCancelled = false;
    /** Between {@link #begin()} and {@link #end()} */
    private boolean inRun = false;

    boolean isRunning(){
        return running;
    }

    boolean isPauseRequested(){
        return pauseRequested;
    }

    /**
     * Start of {@code run()}.
     *
     * @return false if a {@link #stop()} cancelled this run, which must then not start
     * @throws IllegalStateException if already running
     */
    synchronized boolean begin(){
        if (running){
            throw new IllegalStateException("Clock already running");
        }
        final boolean cancelled = runCancelled;
        runPrepared = false;
        runCancelled = false;
        if (cancelled){
            return false;
        }
        running = true;
        inRun = true;
        return true;
    }

    /** End of {@code run()}, however it ended: releases a {@link #pauseAndAwaitParked()} or {@link #stopAndAwaitEnded()} */
    synchronized void end(){
        inRun = false;
        stop();
    }

    /** A {@code run()} is coming: a {@link #requestPause()} before it starts sticks */
    synchronized void prepare(){
        runPrepared = true;
        runCancelled = false;
    }

    /** Ends the run loop, or cancels a prepared run that hasn't begun */
    synchronized void stop(){
        running = false;
        runCancelled = runPrepared;
        //a stale request would otherwise park a later run straight away with nobody to resume it
        pauseRequested = false;
        notifyAll(); //release a parked run loop, and a pause still waiting on one
    }

    /** {@link #stop()}, then waits (ignoring interrupts) until {@link #end()} */
    synchronized void stopAndAwaitEnded(){
        stop();
        awaitUninterruptibly(() -> !inRun);
    }

    /** Only while running or prepared to (and not cancelled) */
    synchronized void requestPause(){
        if (running || runPrepared && !runCancelled){
            pauseRequested = true;
        }
    }

    /**
     * {@link #requestPause()}, then waits (ignoring interrupts) until the run loop is parked or the pause is dropped.
     *
     * @return true if parked - nothing is ticking
     */
    synchronized boolean pauseAndAwaitParked(){
        requestPause();
        awaitUninterruptibly(() -> !pauseRequested || parked);
        return parked;
    }

    synchronized void resume(){
        pauseRequested = false;
        notifyAll();
    }

    /** Run loop side: waits while a pause is requested */
    synchronized void parkUntilResumed() throws InterruptedException {
        parked = true;
        notifyAll(); //release pauseAndAwaitParked()
        try {
            //no separate running check needed: stop() clears pauseRequested
            while (pauseRequested){
                wait();
            }
        } finally {
            parked = false;
        }
    }

    /** Waits until {@code until}, holding the lock; an interrupt is kept for the caller rather than ending the wait */
    private void awaitUninterruptibly(final BooleanSupplier until){
        boolean interrupted = false;
        while (!until.getAsBoolean()){
            try {
                wait();
            } catch (InterruptedException e){
                interrupted = true;
            }
        }
        if (interrupted){
            Thread.currentThread().interrupt();
        }
    }
}
