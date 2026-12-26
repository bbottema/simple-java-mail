package org.simplejavamail.mailer.internal;

import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.core.LogEvent;
import org.apache.logging.log4j.core.Logger;
import org.apache.logging.log4j.core.appender.AbstractAppender;
import org.apache.logging.log4j.core.config.Property;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.simplejavamail.api.SimpleJavaMail;
import org.simplejavamail.api.mailer.MailSendRejectedException;
import org.simplejavamail.api.mailer.Mailer;
import org.simplejavamail.api.mailer.config.AsyncExecutionConfig;
import org.simplejavamail.api.mailer.config.ConnectionPoolConfig;
import testutil.ConfigLoaderTestHelper;

import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.atomic.AtomicInteger;

import static java.util.concurrent.TimeUnit.SECONDS;
import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.spy;
import static org.simplejavamail.api.mailer.PullResult.CONTINUE;
import static org.simplejavamail.api.mailer.PullResult.WAIT_FOR_WORK;
import static org.simplejavamail.mailer.internal.ReplayBarrier.await;

/** Real dispatcher workers connect the bounded registration and watch schedules to public callbacks. */
@Timeout(30)
@SuppressWarnings("try")
class DispatchProgressTest {
    @Test
    void aPositivePoolCheckPreservesTheTurnOfTheOutboxThatSawAFullGate() throws Exception {
        new DispatchAdmissionJoinTest().runSchedule(ExecutionScenario.load("join-dispatch-opening"), true);
    }

    private final SimpleJavaMail mail = SimpleJavaMail.withConfig(ConfigLoaderTestHelper.emptyConfig());
    private final ConcurrentHashMap<Thread, CountDownLatch> arrivals = new ConcurrentHashMap<>();

    @Test
    void anOpeningBeforeSubscriptionStillReachesTheNewRegistration() throws Exception {
        final var calls = new AtomicInteger();
        final var tasks = new LinkedBlockingQueue<Runnable>();
        try (var owner = singleWorker();
             var incumbent = owner.async().sendReservation().reserveIfAvailable().orElseThrow();
             var dispatcher = new CapacityDispatcher((MailerImpl) owner)) {
            final var options = spy(dispatcher.builder().withExecutor(tasks::add).onAdmissionGranted(grant -> {
                calls.incrementAndGet();
                return WAIT_FOR_WORK;
            }));
            // The registration copies the application's options before publication.
            // Release the last place in this gap, when nobody can receive the opening.
            doAnswer(call -> {
                incumbent.close();
                return call.callRealMethod();
            }).when(options).getExecutor();
            try (var registration = dispatcher.register(options, false)) {
                assertThat(owner.capacity().hasAsyncCapacity()).isTrue();
                take(tasks).run();
                assertThat(calls).hasValue(1);
            }
        }
    }

    @Test
    void aReofferedTaskMustJoinBehindTheFirstWaiter() throws Exception {
        final var visits = new LinkedBlockingQueue<String>();
        final var billingTasks = new LinkedBlockingQueue<Runnable>();
        final var ordersTasks = new LinkedBlockingQueue<Runnable>();
        final var ordersCalls = new AtomicInteger();
        final var callers = Executors.newFixedThreadPool(2);
        final var gate = new MailSendAdmission(1, 0, MailSendRejectedException::new, this::clock);
        try (var owner = singleWorker()) {
            final var mailer = spy((MailerImpl) owner);
            doReturn(gate).when(mailer).requireAdmission();
            try (var dispatcher = new CapacityDispatcher(mailer);
                 var billing = dispatcher.builder().withExecutor(billingTasks::add).onAdmissionGranted(grant -> {
                     visits.add("Billing");
                     return WAIT_FOR_WORK;
                 }).register()) {
                final var delayed = take(billingTasks);
                try (var orders = dispatcher.builder().withExecutor(ordersTasks::add).onAdmissionGranted(grant -> {
                    visits.add("Orders");
                    return ordersCalls.incrementAndGet() == 1 ? CONTINUE : WAIT_FOR_WORK;
                }).register()) {
                    // Both registrations have real tasks. Orders has already run once,
                    // while Billing's executor still holds its very first task.
                    take(ordersTasks).run();
                    final var again = take(ordersTasks);
                    final var request = new SendReservationBuilderImpl(mailer);
                    try (var incumbent = request.reserveIfAvailable().orElseThrow()) {
                        final var first = join(callers, delayed);
                        final var second = join(callers, again);
                        synchronized (gate) {
                            incumbent.close();
                            assertThat(request.reserveIfAvailable()).isEmpty();
                        }
                        await(first, "Billing returned the grant");
                        await(second, "Orders returned the grant");
                    }
                    assertThat(visits).containsExactly("Orders", "Billing", "Orders");
                    assertThat(gate.availablePlaces()).isOne();
                }
            }
        } finally {
            gate.stop();
            callers.shutdownNow();
            ReplayBarrier.awaitTermination(callers);
        }
    }

    private long clock() {
        // Only FIFO callers read the clock. The next request cannot pass
        // this ticket until the caller has joined and released the gate.
        final var joined = arrivals.remove(Thread.currentThread());
        if (joined != null) {
            joined.countDown();
        }
        return System.nanoTime();
    }

    private Future<?> join(final ExecutorService workers, final Runnable task) {
        final var joined = new CountDownLatch(1);
        final var future = workers.submit(() -> {
            arrivals.put(Thread.currentThread(), joined);
            task.run();
        });
        await(joined, "real listener entered FIFO");
        return future;
    }

    @Test
    void aNewPoolRegistrationCanInspectWhileThePreviousWatchIsStillReading() throws Exception {
        final var reading = new CountDownLatch(1);
        final var allowOldReply = new CountDownLatch(1);
        final var newEntry = new CountDownLatch(1);
        final var oldEntries = new AtomicInteger();
        final var reads = new AtomicInteger();
        try (var owner = ObservedPool.build(() -> {
            if (reads.incrementAndGet() == 2) {
                reading.countDown();
                await(allowOldReply, "let the retired watch return");
            }
        }, () -> mail.mailerBuilder().withSMTPServer("localhost", 1)
                .withConnectionPoolConfig(ConnectionPoolConfig.builder().withCoreSize(0).withMaxSize(1).build())
                .buildMailer());
             var old = owner.capacity().listener().onPoolCapacity(oldEntries::incrementAndGet).register()) {
            try {
                await(reading, "old watch's second snapshot");
                await(old.closeAsync(), "last listener retired");
                try (var fresh = owner.capacity().listener().onPoolCapacity(newEntry::countDown).register()) {
                    await(newEntry, "a new pool watch completed an independent inspection");
                    assertThat(oldEntries).hasValue(0);
                }
            } finally {
                allowOldReply.countDown();
            }
        }
    }

    @Test
    void aBlockedWarningCannotOwnTheLastGrantOrStopAnIndependentSource() throws Exception {
        final var logging = new CountDownLatch(1);
        final var finish = new CountDownLatch(1);
        final var next = new CountDownLatch(1);
        final var failure = new IllegalStateException("outbox refused a read");
        final var logger = (Logger) LogManager.getLogger(CapacityInvocation.class);
        final var sink = new AbstractAppender("publication-progress", null, null, false, Property.EMPTY_ARRAY) {
            @Override
            public void append(final LogEvent event) {
                if (event.getThrown() == failure) {
                    logging.countDown();
                    await(finish, "let the warning finish");
                }
            }
        };
        sink.start();
        logger.addAppender(sink);
        try (var mailer = singleWorker();
             var first = mailer.capacity().listener().onAdmissionGranted(grant -> {
                 throw failure;
             }).register()) {
            try {
                await(logging, "synchronous warning");
                assertThat(first.closeAsync()).isCompleted();
                try (var other = mailer.capacity().listener().onAdmissionGranted(grant -> {
                    next.countDown();
                    return WAIT_FOR_WORK;
                }).register()) {
                    await(next, "independent source took the last place");
                }
            } finally {
                finish.countDown();
            }
        } finally {
            logger.removeAppender(sink);
            sink.stop();
        }
    }

    private Mailer singleWorker() {
        return mail.mailerBuilder().withTransportModeLoggingOnly(true)
                .withAsyncExecutionConfig(AsyncExecutionConfig.builder().withThreadPoolSize(1).withQueueCapacity(0).build())
                .buildMailer();
    }

    private static Runnable take(final LinkedBlockingQueue<Runnable> tasks) throws InterruptedException {
        final var task = tasks.poll(8, SECONDS);
        if (task == null) {
            throw ReplayBarrier.timeout("listener offer");
        }
        return task;
    }
}
