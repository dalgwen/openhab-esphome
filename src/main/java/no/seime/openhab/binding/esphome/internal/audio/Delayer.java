package no.seime.openhab.binding.esphome.internal.audio;

import org.openhab.core.common.ThreadPoolManager;

import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.ReentrantLock;

/**
 * Delay into the future.
 * And allows locking less often by using a periodicity check.
 */
public class Delayer {

    protected final static ScheduledExecutorService scheduler = ThreadPoolManager
            .getScheduledPool(ThreadPoolManager.THREAD_POOL_NAME_COMMON);

    int currentPeriod = 0;
    //will check the Future only once in a while
    private final int periodicityCheck;
    private final TimeUnit timeUnit;
    private final int delay;
    ScheduledFuture future;
    ReentrantLock lock = new ReentrantLock();

    public Delayer(int delay, TimeUnit unit, int periodicityCheck) {
        this.periodicityCheck = periodicityCheck;
        this.delay = delay;
        this.timeUnit = unit;
    }

    public Delayer(int delay, TimeUnit unit) {
        this(delay, unit, 0); // 0 means everytime
    }

    public void delay(Runnable runnable) {
        if(currentPeriod >= periodicityCheck || future == null) {
            lock.lock();
            try {
                if(currentPeriod >= periodicityCheck || future == null) {
                    currentPeriod = 0;
                    if (future != null) {
                        future.cancel(true);
                    }
                    // reschedule later
                    this.future = scheduler.schedule(() -> runAndForget(runnable), delay, timeUnit);
                }
            } finally {
                lock.unlock();
            }
        } else {
            currentPeriod++;
        }
    }

    private void runAndForget(Runnable runnable) {
        runnable.run();
        future = null;
    }

}
