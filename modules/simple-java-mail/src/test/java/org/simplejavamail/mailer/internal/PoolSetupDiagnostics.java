package org.simplejavamail.mailer.internal;

import jakarta.mail.Session;
import org.simplejavamail.api.SimpleJavaMail;
import org.simplejavamail.api.mailer.Mailer;
import org.simplejavamail.api.mailer.config.ConnectionPoolConfig;
import testutil.ConfigLoaderTestHelper;
import testutil.smtp.RecordingSmtpServer;

import javax.net.SocketFactory;
import java.lang.management.ManagementFactory;
import java.net.InetAddress;
import java.net.Socket;
import java.time.Duration;
import java.util.Arrays;
import java.util.Properties;
import java.util.concurrent.FutureTask;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowable;
import static org.simplejavamail.mailer.internal.ReplayBarrier.await;
import static org.simplejavamail.mailer.internal.ReplayBarrier.awaitState;

/** Reproduce a callback before handoff. A regressed allocator wait cannot be interrupted, so isolate the pool. */
final class PoolSetupDiagnostics {
    private PoolSetupDiagnostics() { }

    static void check(final int places, final ExecutionScenario.Replay replay) throws Exception {
        final var observations = IsolatedDiagnostic.run(PoolSetupDiagnostics.class, Integer.toString(places), replay);
        if (replay != null) {
            replay.observe("health", observations.get("health"));
            replay.observe("later", observations.get("later"));
        }
        assertThat(observations).containsEntry("nested", "refused").containsEntry("health", "finished")
                .containsEntry("later", "allowed");
    }

    public static void main(final String[] args) {
        try {
            exercise(Integer.parseInt(args[0]));
        } catch (Throwable failure) {
            failure.printStackTrace();
            System.exit(1);
        }
    }

    private static void exercise(final int places) throws Exception {
        final var mail = SimpleJavaMail.withConfig(ConfigLoaderTestHelper.emptyConfig());
        final var invoice = mail.emailBuilder().startingBlank().from("orders@example.org").to("buyer@example.org")
                .withPlainText("Invoice").buildEmail();
        final var sockets = new FirstSocket();
        try (var relay = new RecordingSmtpServer(); var mailer = mail.mailerBuilder(sockets.session(relay.port()))
                .withConnectionPoolConfig(ConnectionPoolConfig.builder().withCoreSize(0).withMaxSize(places)
                        .withClaimTimeout(Duration.ofSeconds(12)).build()).buildMailer()) {
            final var health = new FutureTask<Void>(() -> {
                mailer.sync().testConnection();
                return null;
            });
            final var competitor = new Thread(health, "health");
            sockets.first.set(() -> checkDuringSetup(mailer, competitor, places));
            final var work = new FutureTask<Void>(() -> {
                mailer.sync().sendMail(invoice);
                await(health, "competing health check");
                System.out.println("CHECK health finished");
                final boolean later = mailer.sync().probe().connection().isSuccessful();
                System.out.println("CHECK later " + (later ? "allowed" : "failed"));
                return null;
            });
            final var allocator = new Thread(work, "allocator");
            allocator.start();
            awaitState(() -> work.isDone() || waitingForDiagnostic(allocator, competitor), "nested check decision");
            if (!work.isDone()) {
                // Closing the Mailer here would wait for the very cycle under test.
                System.out.println("CHECK nested waiting");
                System.err.println("Pool setup is waiting for the diagnostic monitor held by the competing health check");
                System.exit(1);
            }
            await(work, "send after the nested check");
            assertThat(relay.messages()).hasSize(1);
            assertThat(relay.connectionCount()).isEqualTo(places + 1);
        }
    }

    private static void checkDuringSetup(final Mailer mailer, final Thread competitor, final int places) {
        competitor.start();
        try {
            // With a spare place the check can reserve it, but still needs this same allocator.
            final String wait = places == 1 ? "waitForAvailability" : "prepareResource";
            awaitState(() -> waitingInPool(competitor, wait), "health check waiting in " + wait);
        } catch (InterruptedException stopped) {
            Thread.currentThread().interrupt();
            throw new AssertionError(stopped);
        }
        final Throwable nested = catchThrowable(() -> mailer.sync().probe().allRoutes().connection());
        System.out.println("CHECK nested " + (nested instanceof IllegalStateException ? "refused" : "other"));
    }

    private static boolean waitingInPool(final Thread thread, final String wait) {
        final StackTraceElement[] frames = thread.getStackTrace();
        return Arrays.stream(frames).anyMatch(frame -> frame.getMethodName().equals("withConnectionCheck"))
                && Arrays.stream(frames).anyMatch(frame -> frame.getMethodName().equals(wait)
                        && frame.getClassName().equals("org.bbottema.genericobjectpool.GenericObjectPool"));
    }

    private static boolean waitingForDiagnostic(final Thread allocator, final Thread competitor) {
        final var info = ManagementFactory.getThreadMXBean().getThreadInfo(allocator.getId(), 1);
        return info != null && info.getThreadState() == Thread.State.BLOCKED && info.getLockOwnerId() == competitor.getId()
                && info.getStackTrace().length == 1 && info.getStackTrace()[0].getMethodName().equals("withConnectionCheck");
    }

    private static final class FirstSocket extends SocketFactory {
        private final AtomicReference<Runnable> first = new AtomicReference<>();

        Session session(final int port) {
            final Properties properties = new Properties();
            properties.setProperty("mail.transport.protocol", "smtp");
            properties.setProperty("mail.smtp.host", "localhost");
            properties.setProperty("mail.smtp.port", Integer.toString(port));
            properties.setProperty("mail.smtp.localhost", "probe.example.test");
            properties.put("mail.smtp.socketFactory", this);
            properties.setProperty("mail.smtp.socketFactory.fallback", "false");
            return Session.getInstance(properties);
        }

        @Override public Socket createSocket() {
            final Runnable callback = first.getAndSet(null);
            if (callback != null) {
                callback.run();
            }
            return new Socket();
        }

        @Override public Socket createSocket(String host, int port) { throw new AssertionError(); }
        @Override public Socket createSocket(InetAddress host, int port) { throw new AssertionError(); }
        @Override public Socket createSocket(String host, int port, InetAddress local, int localPort) { throw new AssertionError(); }
        @Override public Socket createSocket(InetAddress host, int port, InetAddress local, int localPort) { throw new AssertionError(); }
    }
}
