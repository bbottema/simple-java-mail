package org.simplejavamail.mailer.internal;

import java.util.concurrent.CountDownLatch;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.TimeUnit;

import static org.simplejavamail.mailer.internal.ReplayBarrier.await;

/** Hold schedule() outside admission. Even an accepted alarm fires only when the test advances it. */
final class PausedAlarm extends ScheduledThreadPoolExecutor {
    final RejectedExecutionException refusal = new RejectedExecutionException("Timer unavailable");
    final CountDownLatch installing = new CountDownLatch(1);
    private final CountDownLatch respond = new CountDownLatch(1);
    private boolean reject;
    private Runnable alarm;
    private ScheduledFuture<?> installed;

    PausedAlarm() {
        super(1);
        setRemoveOnCancelPolicy(true);
    }

    @Override
    public ScheduledFuture<?> schedule(final Runnable task, final long delay, final TimeUnit unit) {
        alarm = task;
        installing.countDown();
        await(respond, "reply to scheduler");
        if (reject) {
            throw refusal;
        }
        installed = super.schedule(task, 1, TimeUnit.DAYS);
        return installed;
    }

    void reject() {
        reject = true;
        respond.countDown();
    }

    void install() {
        respond.countDown();
    }

    void fire() {
        alarm.run();
    }

    boolean detached() {
        return installed != null && installed.isCancelled() && getQueue().isEmpty();
    }
}
