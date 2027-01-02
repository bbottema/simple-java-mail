package org.simplejavamail.thirdpartyprobe;

import jakarta.mail.MessagingException;
import jakarta.mail.Provider;
import jakarta.mail.Session;
import org.simplejavamail.api.email.SmtpDeliveryEnvelope;
import org.simplejavamail.api.mailer.SmtpRecipientProbeReport;
import org.simplejavamail.api.mailer.SmtpRecipientProbeReport.RecipientResult;
import org.simplejavamail.api.mailer.SmtpServerResponse;
import org.simplejavamail.api.mailer.SmtpCapabilities;
import org.simplejavamail.api.mailer.SmtpConnectionPhase;
import org.simplejavamail.api.mailer.SmtpConnectionReport;
import org.simplejavamail.api.mailer.spi.SmtpConnectionProbeAdapter;

import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;

/** Proves a separately compiled adapter can report limited provider facts using only the public SPI, without Angus or internal helpers. */
public final class PartialProbeAdapter implements SmtpConnectionProbeAdapter {
    static final AtomicInteger FACTORY_CALLS = new AtomicInteger();
    static final AtomicInteger SUPPORT_CHECKS = new AtomicInteger();
    private boolean used;
    private boolean checksRecipients;

    /** JPMS calls this factory; the classpath registration continues to use the public constructor. */
    public static PartialProbeAdapter provider() {
        FACTORY_CALLS.incrementAndGet();
        return new PartialProbeAdapter();
    }

    @Override
    public boolean supportsProvider(final Provider provider) {
        SUPPORT_CHECKS.incrementAndGet();
        checksRecipients = "recipient-fixture".equals(provider.getVendor());
        return provider.getType() == Provider.Type.TRANSPORT && "smtp".equals(provider.getProtocol())
                && FixtureTransport.class.getName().equals(provider.getClassName());
    }

    @Override public boolean supportsRecipientProbe() { return checksRecipients; }

    @Override
    public SmtpRecipientProbeReport probeRecipients(final Session session, final boolean authenticate, final Connector connector,
            final SmtpDeliveryEnvelope envelope, final String from, final boolean legacySmtpContentSupport) {
        final String mode = session.getProperty("fixture.replies");
        if (legacySmtpContentSupport != "legacy".equals(mode)) {
            throw new AssertionError("Wrong legacy permission for the inspected Mailer");
        }
        final var connection = probe(session, authenticate, connector);
        final var ok = new SmtpServerResponse(250, "250 2.1.0 accepted for customer@example.org");
        String sender = envelope.getSender();
        final List<RecipientResult> results = new ArrayList<>();
        envelope.getRecipients().forEach(r -> results.add(new RecipientResult(r.getAddress(), true, ok)));
        switch (mode) {
            case "short": results.remove(2); break;
            case "omitted-buyer":
                results.set(2, refused(results.get(2)));
                results.remove(1);
                break;
            case "extra-buyer":
                results.add(1, refused(results.get(1)));
                break;
            case "swapped": java.util.Collections.swap(results, 0, 1); break;
            case "extra": results.add(results.get(1)); break;
            case "other-sender": sender = "other@example.org"; break;
            case "missing-sender": sender = null; break;
            case "inferred": sender = "provider@example.org"; break;
            case "lost-report": throw new IllegalStateException("lost after RCPT");
            default: break;
        }
        return SmtpRecipientProbeReport.builder().connectionReport(connection).envelopeSender(sender)
                .senderResponse(ok).recipientResults(results).resetResponse(ok)
                .interrupted("interrupted-recipient".equals(mode)).build();
    }

    private static RecipientResult refused(final RecipientResult recipient) {
        return new RecipientResult(recipient.getEnvelopeAddress(), true, new SmtpServerResponse(550, "550 5.1.1 rejected"));
    }

    @Override
    public SmtpConnectionReport probe(final Session session, final boolean authenticate, final Connector connector) {
        if (used) {
            throw new AssertionError("Adapter instances must not be shared between probe operations");
        }
        used = true;
        if (Boolean.parseBoolean(session.getProperty("fixture.fail.adapter"))) {
            throw new IllegalStateException("Private adapter failure: " + FixtureTransport.PASSWORD);
        }
        final SmtpConnectionReport.SmtpConnectionReportBuilder report = SmtpConnectionReport.builder()
                .host(session.getProperty("mail.smtp.host"))
                .protocol("smtp").startedAt(Instant.now()).supported(true).authenticationRequested(authenticate);
        final String port = session.getProperty("mail.smtp.port");
        if (port == null) {
            return report.port(2465).supported(false).failurePhase(SmtpConnectionPhase.SETUP)
                    .failureDescription("The fixture provider does not allow probes on its default port.").completedAt(Instant.now()).build();
        }
        report.port(Integer.parseInt(port));
        final List<String> warnings = new ArrayList<>(List.of("This fixture provider does not expose TLS session details or the AUTH mechanism."));
        FixtureTransport transport = null;
        boolean connectionFailed = false;
        try {
            transport = (FixtureTransport) session.getTransport();
            // The SPI promises this is a private Session, so adapter-local state must not leak back to the caller.
            session.getProperties().put("fixture.adapter.local", "not caller configuration");
            connector.connect(transport);
            report.connected(true).authenticated(transport.authenticated).tlsActive(true).greeting("220 fixture\r\nsecond line");
            if (Boolean.parseBoolean(session.getProperty("fixture.capabilities"))) {
                report.afterTls(new SmtpCapabilities(Map.of("SIZE", List.of("4096"), "X-FIXTURE", List.of(""))));
            } else {
                warnings.add("This fixture provider cannot expose its EHLO reply; capabilities are unavailable.");
            }
        } catch (MessagingException failure) {
            connectionFailed = true;
            report.failurePhase(SmtpConnectionPhase.CONNECT).failureDescription("The fixture provider could not establish the connection.");
        } finally {
            closeDedicatedTransport(transport, report, warnings, connectionFailed);
            if (Boolean.parseBoolean(session.getProperty("fixture.consume.interruption")) && Thread.interrupted()) {
                connector.reportInterruption();
            }
        }
        if ("forgot-login".equals(session.getProperty("fixture.replies"))) {
            report.authenticationRequested(false).authenticated(false);
        }
        return report.interrupted("interrupted-connection".equals(session.getProperty("fixture.replies")))
                .completedAt(Instant.now()).warnings(warnings).build();
    }

    private static void closeDedicatedTransport(final FixtureTransport transport,
            final SmtpConnectionReport.SmtpConnectionReportBuilder report, final List<String> warnings, final boolean connectionFailed) {
        if (transport == null) {
            return;
        }
        try {
            transport.close();
        } catch (MessagingException failure) {
            if (connectionFailed) {
                warnings.add("The fixture provider also failed during cleanup; the connection failure is retained.");
            } else {
                report.failurePhase(SmtpConnectionPhase.CLOSE).failureDescription("The fixture provider could not close normally.");
            }
        }
    }
}
