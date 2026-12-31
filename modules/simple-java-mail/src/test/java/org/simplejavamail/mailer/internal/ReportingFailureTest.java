package org.simplejavamail.mailer.internal;

import org.apache.logging.log4j.Level;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.core.LogEvent;
import org.apache.logging.log4j.core.Logger;
import org.apache.logging.log4j.core.appender.AbstractAppender;
import org.apache.logging.log4j.core.config.Property;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.simplejavamail.api.SimpleJavaMail;
import org.simplejavamail.api.email.Email;
import org.simplejavamail.api.mailer.MailSendHandlers;
import org.simplejavamail.api.mailer.MailSendOutcome;
import org.simplejavamail.api.mailer.MailSendProgressStage;
import org.simplejavamail.api.mailer.MailSubmissionException;
import org.simplejavamail.api.mailer.MailSubmissionStatus;
import org.simplejavamail.api.mailer.config.MailSendRetryPolicy;
import org.simplejavamail.mailer.internal.util.TransportRunner;
import testutil.ConfigLoaderTestHelper;
import testutil.retry.RetryProviderTransport;

import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.atomic.AtomicInteger;

import static java.util.concurrent.TimeUnit.SECONDS;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowable;

class ReportingFailureTest {
    private final SimpleJavaMail mail = SimpleJavaMail.withConfig(ConfigLoaderTestHelper.emptyConfig());
    private final Email email = mail.emailBuilder().startingBlank().fixingMessageId("<report@example.org>")
            .from("sender@example.org").to("reader@example.org").withPlainText("invoice").buildEmail();

    @ParameterizedTest
    @CsvSource({"false,false", "false,true", "true,false", "true,true"})
    void theSecondObserverAndCallerKeepTheProviderResult(final boolean reject, final boolean refused) throws Exception {
        final var state = new RetryProviderTransport.State();
        state.temporaryRefusals = refused ? 1 : 0;
        final var results = new ArrayList<MailSendOutcome>();
        final var shared = MailSendHandlers.builder().withResultObserver(outcome -> {
            throw new IllegalStateException("observer failed");
        }, notification -> {
            if (reject) {
                throw new RejectedExecutionException("no room");
            }
            notification.run();
        }).build();
        try (var log = new BrokenAppender(MailSendObserverNotifier.class, Level.WARN);
             var sender = mail.mailerBuilder(RetryProviderTransport.session(state)).withSendHandlers(shared)
                     .withSendHandlersFactory(id -> MailSendHandlers.builder().withResultObserver(results::add).build()).buildMailer()) {
            final Throwable failure = catchThrowable(() -> sender.sync().sendMail(email));
            assertThat(state.invocations).hasValue(1);
            assertThat(results).hasSize(1);
            final var outcome = results.get(0);
            assertThat(log.failures).hasValue(1);
            if (refused) {
                assertThat(failure).isInstanceOf(MailSubmissionException.class);
                assertThat(outcome.getFailure()).containsSame(failure);
                assertThat(outcome.getSubmissionReceipt().orElseThrow().getStatus()).isEqualTo(MailSubmissionStatus.REJECTED);
            } else {
                assertThat(failure).isNull();
                assertThat(outcome.isSuccessfulAndFullyAccepted()).isTrue();
            }
        }
    }

    @ParameterizedTest
    @CsvSource({"WARN,1", "DEBUG,2", "INFO,1"})
    void reportingARefusalOrRecoveryCannotChangeTheRetry(final String level, final int refusals) throws Exception {
        final var state = new RetryProviderTransport.State();
        state.temporaryRefusals = refusals;
        try (var log = new BrokenAppender(MailSendRetryingSubmission.class, Level.valueOf(level));
             var sender = mail.mailerBuilder(RetryProviderTransport.session(state))
                     .withMailSendRetryPolicy(MailSendRetryPolicy.builder()
                             .withMaximumAttempts(3).withRetryDelay(Duration.ofNanos(1)).build()).buildMailer()) {
            final var send = sender.async().sendMail(email);
            final var result = send.getOutcome().get(6, SECONDS);
            assertThat(log.failures).hasValue(1);
            assertThat(state.invocations).hasValue(refusals + 1);
            assertThat(result.getFailure()).isEmpty();
            assertThat(result.isSuccessfulAndFullyAccepted()).isTrue();
            assertThat(result.getSubmissionReceipt()).containsSame(send.getCompletion().get(6, SECONDS));
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void aFailedWarningCannotStrandTheNextProgressObserver(final boolean reject) throws Exception {
        final var delivered = new CountDownLatch(1);
        final var shared = MailSendHandlers.builder().withProgressObserver(progress -> {
            throw new IllegalStateException("observer failed");
        }, notification -> {
            if (reject) {
                throw new RejectedExecutionException("no room");
            }
            notification.run();
        }).build();
        final var local = MailSendHandlers.builder().withProgressObserver(progress -> delivered.countDown()).build();
        try (var log = new BrokenAppender(MailSendProgressDispatcher.class, Level.WARN);
             var dispatcher = new MailSendProgressDispatcher()) {
            final var update = MailSendProgressImpl.builder().observationId(UUID.randomUUID()).sequence(1)
                    .observedAt(Instant.EPOCH).elapsed(Duration.ZERO).stage(MailSendProgressStage.FINISHED).build();
            dispatcher.offer(update, MailSendProgressDispatcher.targets(shared, local));
            assertThat(delivered.await(3, SECONDS)).isTrue();
            assertThat(log.failures).hasValue(1);
        }
    }

    @ParameterizedTest
    @CsvSource({"single,false", "batch,false", "pinned,false", "batch,true", "pinned,true"})
    void tracingCannotUndoAcceptanceOrPreventClosingTheSharedConnection(final String scope, final boolean closeFails)
            throws Exception {
        final var state = new RetryProviderTransport.State();
        state.temporaryRefusals = 0;
        state.failCleanup = closeFails;
        final var results = new ArrayList<MailSendOutcome>();
        final Class<?> owner = scope.equals("single") ? TransportRunner.class
                : scope.equals("batch") ? SendMailsInSimpleBatchClosure.class : SendMailsWithOpenConnectionClosure.class;
        try (var log = new BrokenAppender(owner, Level.TRACE);
             var sender = mail.mailerBuilder(RetryProviderTransport.session(state))
                     .withSendHandlers(MailSendHandlers.builder().withResultObserver(results::add).build()).buildMailer()) {
            final Throwable failure = catchThrowable(() -> {
                switch (scope) {
                    case "single": sender.sync().sendMail(email); break;
                    case "batch": sender.sync().sendMailsInSimpleBatch(List.of(email)); break;
                    case "pinned": sender.withOpenConnection(open -> open.sendMail(email)); break;
                    default: throw new AssertionError(scope);
                }
            });
            assertThat(log.failures.get()).isPositive();
            assertThat(state.invocations).hasValue(1);
            if (closeFails) {
                assertThat(failure).hasRootCauseMessage("fixture cleanup failed");
            } else {
                assertThat(failure).isNull();
            }
            assertThat(results).singleElement().satisfies(outcome -> assertThat(outcome.isSuccessfulAndFullyAccepted()).isTrue());
        }
    }

    private static final class BrokenAppender extends AbstractAppender implements AutoCloseable {
        private final Logger logger;
        private final Level level;
        private final Level previousLevel;
        private final AtomicInteger failures = new AtomicInteger();

        BrokenAppender(final Class<?> owner, final Level level) {
            super("broken-" + owner.getSimpleName(), null, null, false, Property.EMPTY_ARRAY);
            this.level = level;
            logger = (Logger) LogManager.getLogger(owner);
            previousLevel = logger.getLevel();
            start();
            logger.addAppender(this);
            logger.setLevel(level);
        }

        @Override public void append(final LogEvent event) {
            if (event.getLevel() == level && (level != Level.TRACE
                    || !event.getMessage().getFormattedMessage().startsWith("sending emails"))) {
                failures.incrementAndGet();
                throw new IllegalStateException("unavailable log");
            }
        }

        @Override public void close() {
            logger.removeAppender(this);
            logger.setLevel(previousLevel);
            stop();
        }
    }
}
