package org.simplejavamail.mailer.internal;

import org.simplejavamail.api.SimpleJavaMail;
import org.simplejavamail.api.mailer.config.ConnectionPoolConfig;
import org.simplejavamail.api.mailer.config.FailoverPolicy;
import testutil.ConfigLoaderTestHelper;
import testutil.smtp.RecordingSmtpServer;

import java.lang.management.LockInfo;
import java.lang.management.ManagementFactory;
import java.util.Arrays;
import java.util.Properties;
import java.util.concurrent.FutureTask;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowable;
import static org.simplejavamail.mailer.internal.ReplayBarrier.await;
import static org.simplejavamail.mailer.internal.ReplayBarrier.awaitMonitor;
import static org.simplejavamail.mailer.internal.ReplayBarrier.awaitState;

/** A supplied settings getter owns its monitor while another thread holds the Mailer's diagnostic lock. */
@SuppressWarnings({"try", "serial"})
final class ProbeCaptureRace {
    enum Capture { LIVE, PREVIEW, VIA_OTHER }

    private ProbeCaptureRace() {
    }

    static void check(final ExecutionScenario.Replay replay) throws Exception {
        final var facts = IsolatedDiagnostic.run(ProbeCaptureRace.class, Capture.LIVE.name(), replay);
        replay.observe("checks", facts.get("checks"));
        assertThat(facts).containsEntry("nested", "refused").containsEntry("checks", "done");
    }

    public static void main(final String[] args) {
        try {
            runChecks(Capture.valueOf(args[0]));
        } catch (Throwable failure) {
            failure.printStackTrace();
            System.exit(1);
        }
    }

    private static void runChecks(final Capture capture) throws Exception {
        final var settings = new SynchronizedSettings();
        final var factory = SimpleJavaMail.withConfig(ConfigLoaderTestHelper.emptyConfig());
        final var cold = ConnectionPoolConfig.builder().withCoreSize(0).build();
        final var invoice = factory.emailBuilder().startingBlank().from("orders@example.org").to("buyer@example.org").buildEmail();
        try (var relay = new RecordingSmtpServer(); var otherRelay = new RecordingSmtpServer();
             var mailer = factory.mailerBuilder(ProbeSessionTest.session(relay, settings)).withConnectionPoolConfig(cold).buildMailer();
             var other = factory.mailerBuilder(ProbeSessionTest.session(otherRelay, new Properties())).withConnectionPoolConfig(cold)
                     .withFailoverMailer(mailer, FailoverPolicy.builder().build()).buildMailer()) {
            final var outer = new FutureTask<>(() -> capture == Capture.LIVE
                    ? mailer.sync().probe().allRoutes().connection().isSuccessful()
                    : mailer.previewDeliveryEnvelope(invoice).getRecipients().size() == 1);
            final var caller = new Thread(outer, "capturing routes");
            final Runnable nested = capture == Capture.VIA_OTHER
                    ? () -> other.sync().probe().allRoutes().recipients(invoice)
                    : () -> mailer.sync().probe().connection();
            settings.arm(caller, (MailerImpl) mailer, nested);
            caller.start();
            awaitState(() -> outer.isDone() || settings.deadlocked(caller), "route capture or a confirmed cycle");
            if (!outer.isDone()) {
                // Both monitors are still owned. Shutdown cannot make progress in this JVM.
                System.out.println("CHECK nested waiting");
                System.exit(1);
            }
            assertThat(await(outer, "outer inspection")).isTrue();
            assertThat(settings.refusal).isInstanceOf(IllegalStateException.class);
            System.out.println("CHECK nested refused");
            assertThat(await(settings.independent, "independent check")).isTrue();
            assertThat(relay.connectionCount()).isEqualTo(capture == Capture.LIVE ? 2 : 1);
            assertThat(otherRelay.connectionCount()).as("refuse before visiting even the first independent relay").isZero();
            System.out.println("CHECK checks done");
        }
    }

    private static boolean identifies(final LockInfo lock, final Object monitor) {
        return lock != null && lock.getIdentityHashCode() == System.identityHashCode(monitor)
                && lock.getClassName().equals(monitor.getClass().getName());
    }

    private static final class SynchronizedSettings extends Properties {
        private Thread owner;
        private Object turn;
        private Runnable nested;
        private Thread other;
        private FutureTask<Boolean> independent;
        private Throwable refusal;

        private void arm(final Thread caller, final MailerImpl target, final Runnable nested) {
            owner = caller;
            turn = target.operations().connectionCheckLock;
            this.nested = nested;
            independent = new FutureTask<>(() -> target.sync().probe().connection().isSuccessful());
            other = new Thread(independent, "independent check");
        }

        private boolean deadlocked(final Thread caller) {
            final var threads = ManagementFactory.getThreadMXBean();
            final long[] blocked = threads.findMonitorDeadlockedThreads();
            if (blocked == null || Arrays.stream(blocked).noneMatch(id -> id == caller.getId())) {
                return false;
            }
            final var waiting = threads.getThreadInfo(caller.getId());
            final var competing = threads.getThreadInfo(other.getId());
            return waiting.getLockOwnerId() == other.getId() && identifies(waiting.getLockInfo(), turn)
                    && competing.getLockOwnerId() == caller.getId() && identifies(competing.getLockInfo(), this);
        }

        @Override public synchronized Object get(final Object key) {
            return super.get(key);
        }

        @Override public synchronized String getProperty(final String key) {
            if (Thread.currentThread() == owner && "mail.transport.protocol".equals(key)) {
                owner = null;
                other.start();
                try {
                    awaitMonitor(other, this, SynchronizedSettings.class, "get");
                } catch (InterruptedException stopped) {
                    Thread.currentThread().interrupt();
                    throw new AssertionError(stopped);
                }
                // A shortened critical section could leave the other reader blocked here without owning its turn.
                final var competing = ManagementFactory.getThreadMXBean().getThreadInfo(new long[]{other.getId()}, true, false)[0];
                assertThat(competing.getLockedMonitors()).as("independent probe still owns the diagnostic turn")
                        .anyMatch(lock -> identifies(lock, turn));
                refusal = catchThrowable(nested::run);
            }
            return super.getProperty(key);
        }
    }
}
