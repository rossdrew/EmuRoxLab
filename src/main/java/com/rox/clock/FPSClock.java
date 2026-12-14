package com.rox.clock;

import com.rox.time.Sleeper;
import com.rox.time.TimeSource;

import java.util.ArrayList;
import java.util.List;

/**
 * A clock which generates {@link Clock} ticket to {@link ClockWatcher}s at the
 * specified <cc>hz</cc> in sub second time frame chunks defined by the specified
 * <cc>framesPerSecond</cc>
 *
 * XXX: This cannot deal with fractional FPS such as that of the GameBoy
 */
public final class FPSClock implements Clock, AutoCloseable {
    /** Number of clock ticks per second **/
    private final long HZ;
    /** Number of frames per second at the user level */
    private final int FPS;
    /** The size of a frame in nanoseconds */
    private final long FRAME_TIME_NS;
    /**
     * How far behind schedule the clock may fall and still catch up by running frames back to back.
     * Beyond this the extra lost time is dropped, as real hardware would: a slow stretch plays slowly,
     * then carries on at normal speed rather than fast-forwarding through everything it missed.
     */
    static final int MAX_CATCH_UP_FRAMES = 2;
    /** Whole ticks every frame gets; {@link #LEFTOVER_TICKS_PER_SECOND} frames a second get one more */
    private final long MIN_TICKS_PER_FRAME;
    /** Ticks a second left after {@link #MIN_TICKS_PER_FRAME} - spread over the frames, one each, via {@link #tickRemainderBuffer} */
    private final long LEFTOVER_TICKS_PER_SECOND;
    private final TimeSource timeSource;
    private final Sleeper sleeper;

    /** List of subscribers to this {@link Clock}s <cc>tick()</cc> events **/
    private final List<ClockWatcher> listeners = new ArrayList<>();

    private final RunControl control = new RunControl();

    /** See {@link #setSpeed} - read by the run loop, so volatile. */
    private volatile double speed = 1;
    /** How long a frame takes at the current {@link #speed}; the ticks in it don't change. */
    private volatile long frameTimeNs;

    /** Current total of remainder ticks after rounding */
    private long tickRemainderBuffer = 0;

    public FPSClock(final long hz,
                    final int framesPerSecond,
                    final TimeSource timeSource,
                    final Sleeper sleeper){
        HZ = hz;
        FPS = framesPerSecond;
        FRAME_TIME_NS = 1_000_000_000L / FPS;
        MIN_TICKS_PER_FRAME = HZ / FPS;
        LEFTOVER_TICKS_PER_SECOND = HZ % FPS;
        frameTimeNs = FRAME_TIME_NS;

        this.timeSource = timeSource;
        this.sleeper = sleeper;
    }

    /**
     * Keeps track fo fractional ticks while returning the rounded current set of ticks
     *
     * XXX this is package private to test but it modifies state (tickRemainderBuffer)
     *
     * @return the number of ticks this frame
     */
    long ticksThisFrame(){
        long ticks = MIN_TICKS_PER_FRAME;
        tickRemainderBuffer += LEFTOVER_TICKS_PER_SECOND;
        if (tickRemainderBuffer >= FPS) {
            ticks++;
            tickRemainderBuffer -= FPS;
        }
        return ticks;
    }

    /**
     * Start the execution of this {@link Clock}
     */
    public void run(){
        if (control.begin()){
            try {
                runLoop();
            } finally {
                //however the loop ended (stop(), an interrupt, a listener throwing)
                control.end();
            }
        }
    }

    /**
     * Until {@link #stop()}ped (or interrupted while sleeping): runs a frame, then {@link #throttle(long)}s to the next frame's start.
     * <ul>
     *     <li>Each deadline is the previous one plus a frame ({@link #frameTimeNs}, so speed-adjusted), not re-measured,
     *     so Thread.sleep() oversleeping (tens-hundreds of µs) doesn't accumulate as drift: the next sleep is shortened or skipped.</li>
     *     <li>At most {@link #MAX_CATCH_UP_FRAMES} behind; anything older is let go, see {@link #throttle(long)}.</li>
     *     <li>Re-anchored to now after a pause, so the time spent paused isn't caught up on.</li>
     * </ul>
     */
    private void runLoop(){
        long frameStartTime = timeSource.nanoTime();

        while (control.isRunning()) {
            runFrame();
            try {
                if (control.isPauseRequested()){
                    control.parkUntilResumed();
                    // Paused time isn't lag to catch up on. Re-anchor, or throttle() would run
                    // up to MAX_CATCH_UP_FRAMES frames back to back
                    frameStartTime = timeSource.nanoTime();
                } else {
                    frameStartTime = throttle(frameStartTime);
                }
            } catch (InterruptedException e) {
                /* LOG */System.out.println("Encountered issues using Thread.sleep(), terminating clock!");
                control.stop();
            }
        }
    }

    /**
     * Execute all <cc>tick()</cc>s in this frame - or fewer, stopping after the tick in progress when a pause is asked for
     */
    void runFrame() {
        final long ticks = ticksThisFrame();
        for (long i = 0; i < ticks && !control.isPauseRequested(); i++){
            tick();
        }
    }

    /**
     * Slow the rate of generating tickets by consuming the rest of the frame
     *
     * @param frameStartTime when this frame was scheduled to start
     * @return when the next frame is scheduled to start: one frame on, unless that is more than
     * {@link #MAX_CATCH_UP_FRAMES} behind now, in which case the excess is forgiven. A frame is as long
     * as the current {@link #setSpeed speed} makes it, so a speed change applies from the next frame.
     */
    long throttle(final long frameStartTime) throws InterruptedException {
        final long frameTimeSnapshot = frameTimeNs; //in case it changes mid throttle
        long now = timeSource.nanoTime();
        final long nextFrameStartTime = frameStartTime + frameTimeSnapshot;
        final long timeRemainingInFrame = nextFrameStartTime - now;

        if (timeRemainingInFrame > 0) {
            //XXX Do we want to just throw the exception here?
            sleeper.sleepFor(timeRemainingInFrame);
            //a sleep can overrun by whole frames (a descheduled thread, a suspended machine).
            // Measure the debt after it, or that overrun escapes the catch-up limit below
            now = timeSource.nanoTime();
        }
        return Math.max(nextFrameStartTime, now - MAX_CATCH_UP_FRAMES * frameTimeSnapshot);
    }

    /** Paces frames {@code multiplier} times faster (or slower) than real time; each frame still runs the same ticks. */
    @Override
    public void setSpeed(final double multiplier){
        if (!(multiplier > 0) || Double.isInfinite(multiplier)){
            throw new IllegalArgumentException("Speed must be a positive number, got " + multiplier);
        }
        speed = multiplier;
        frameTimeNs = Math.round(FRAME_TIME_NS / multiplier);
    }

    @Override
    public double speed(){
        return speed;
    }

    /**
     * Stop the execution of this {@link Clock}
     */
    public void stop(){
        control.stop();
    }

    /**
     * {@link #stop()}, then blocks until {@link #run()} has returned, so nothing ticks after - waiting out
     * interrupts, like {@link #pause()}. Never call it from a {@link ClockWatcher}: that's {@code run()}'s own thread.
     */
    @Override
    public void stopAndWait(){
        control.stopAndAwaitEnded();
    }

    @Override
    public void prepareToRun(){
        control.prepare();
    }

    /**
     * Freezes {@link #run()} after the tick in progress, blocking until it's genuinely parked. Like
     * {@code NES.powerOn()}, waits out interrupts rather than returning early - the caller relies on a
     * {@code true} meaning nothing else is ticking.
     */
    @Override
    public boolean pause(){
        return control.pauseAndAwaitParked();
    }

    /**
     * Also sticks once {@link #prepareToRun()} has been called: {@link #run()} then parks before its first tick - unless
     * a {@link #stop()} has since cancelled that run, which never ticks or parks.
     */
    @Override
    public void requestPause(){
        control.requestPause();
    }

    @Override
    public void resume(){
        control.resume();
    }

    public boolean isRunning(){
        return control.isRunning();
    }

    public void addListener(final ClockWatcher listener){
        this.listeners.add(listener);
    }

    public void removeListener(final ClockWatcher listener){
        this.listeners.remove(listener);
    }

    public void tick(){
        listeners.forEach(ClockWatcher::tick);
    }

    public int listeners(){
        return listeners.size();
    }

    @Override
    public void close() throws Exception {
        stop();
    }
}
