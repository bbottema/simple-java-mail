package org.simplejavamail.mailer.internal;

import org.jetbrains.annotations.Nullable;
import org.simplejavamail.api.mailer.config.AsyncQueueConfig;
import org.simplejavamail.api.mailer.config.AsyncQueueOverflowPolicy;
import org.simplejavamail.api.mailer.config.MailSendRetryPolicy;
import org.simplejavamail.api.mailer.config.MailSendTelemetryConfig;
import org.simplejavamail.api.mailer.config.OperationalConfig;
import org.simplejavamail.api.mailer.config.SessionDebugConfig;
import org.simplejavamail.api.mailer.config.SessionDebugOutput;

import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Properties;
import java.util.Set;
import java.util.UUID;

import static java.util.concurrent.Executors.newSingleThreadExecutor;
import static org.simplejavamail.api.mailer.MailerGenericBuilder.DEFAULT_CONNECTION_CONFLICT_POLICY;
import static org.simplejavamail.api.mailer.MailerGenericBuilder.DEFAULT_MAIL_SEND_TELEMETRY_ENABLED;
import static org.simplejavamail.api.mailer.MailerGenericBuilder.DEFAULT_MAIL_SEND_TELEMETRY_SMTP_ENDPOINT_ATTRIBUTES;
import static org.simplejavamail.api.mailer.MailerGenericBuilder.DEFAULT_RATE_LIMIT_BURSTS_ALLOWED;
import static org.simplejavamail.api.mailer.config.LoadBalancingStrategy.ROUND_ROBIN;

/** Supply completed settings directly so constructor changes are checked during test compilation. */
final class OperationalConfigFixture {
    private OperationalConfigFixture() { }

    static OperationalConfig createDummyOperationalConfig(@Nullable List<String> hosts, boolean trustAll, boolean verifyIdentity) {
        final var telemetry = MailSendTelemetryConfig.builder()
                .withEnabled(DEFAULT_MAIL_SEND_TELEMETRY_ENABLED)
                .withSmtpEndpointAttributes(DEFAULT_MAIL_SEND_TELEMETRY_SMTP_ENDPOINT_ATTRIBUTES)
                .build();
        final var debug = SessionDebugConfig.builder().withEnabled(false).withOutput(SessionDebugOutput.STDOUT).build();
        final var queue = new AsyncQueueConfig(-1, AsyncQueueOverflowPolicy.REJECT, Duration.ofSeconds(1));
        return new OperationalConfigImpl(new Properties(), DEFAULT_CONNECTION_CONFLICT_POLICY,
                Duration.ZERO, Duration.ZERO, Duration.ZERO, null, null, null, false, telemetry,
                10, Duration.ofSeconds(1), UUID.randomUUID(), 0, 1, Duration.ofSeconds(5), Duration.ofSeconds(10),
                null, ROUND_ROBIN, Map.of(), false, debug, false,
                hosts == null ? List.of() : hosts, trustAll, verifyIdentity, Set.of(),
                newSingleThreadExecutor(), false, null, null, queue, null, null, null, null,
                DEFAULT_RATE_LIMIT_BURSTS_ALLOWED, null, MailSendRetryPolicy.builder().build());
    }
}
