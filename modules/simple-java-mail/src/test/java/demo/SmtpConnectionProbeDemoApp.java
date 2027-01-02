package demo;

import org.simplejavamail.api.SimpleJavaMail;
import org.simplejavamail.api.mailer.Mailer;
import org.simplejavamail.api.mailer.SmtpConnectionReport;
import org.simplejavamail.api.mailer.config.ConnectionConfig;
import org.simplejavamail.api.mailer.config.TlsConfig;
import org.simplejavamail.config.ConfigLoader;

import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.io.PrintWriter;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;

/**
 * Show how a relay can accept a buyer and refuse a warehouse without uploading an email. The default demo uses only loopback.
 * Run with {@code --configured} to inspect DemoAppBase's configured TLS endpoint, optionally followed by
 * {@code --authenticate} to test its credentials. A probe connects even when DemoAppBase's logging-only mode is on.
 * This demo is compiled by CI but is manually runnable; it never submits an email.
 */
public final class SmtpConnectionProbeDemoApp extends DemoAppBase {
    private SmtpConnectionProbeDemoApp() {
    }

    public static void main(final String[] args) throws Exception {
        if (args.length > 0 && args[0].equals("--configured")) {
            try (Mailer mailer = mailerTLSBuilder.buildMailer()) {
                final var probe = mailer.sync().probe();
                if (args.length > 1 && args[1].equals("--authenticate")) {
                    probe.withAuthentication();
                }
                printReport(probe.connection());
            }
        } else {
            runLocalDemo();
        }
    }

    private static void runLocalDemo() throws Exception {
        try (ServerSocket endpoint = new ServerSocket(0, 1, InetAddress.getLoopbackAddress())) {
            endpoint.setSoTimeout(10000);
            final CompletableFuture<Void> peer = CompletableFuture.runAsync(() -> serveLocalGreeting(endpoint));
            final SimpleJavaMail mail = SimpleJavaMail.withConfig(ConfigLoader.builder().load());
            try (Mailer mailer = mail.mailerBuilder()
                    .withSMTPServer(endpoint.getInetAddress().getHostAddress(), endpoint.getLocalPort())
                    .withTlsConfig(TlsConfig.builder().withOpportunisticTLS(false).build())
                    .withConnectionConfig(ConnectionConfig.builder().withSessionTimeout(Duration.ofMillis(5000)).build())
                    .buildMailer()) {
                final var sample = mail.emailBuilder().startingBlank().from("orders@example.org")
                        .to("buyer@example.org").cc("warehouse@example.org").buildEmail();
                System.out.println("Mailboxes in the preview: " + mailer.previewDeliveryEnvelope(sample).getRecipients().size());
                final var report = mailer.async().probe().recipients(sample).get(10, TimeUnit.SECONDS);
                printReport(report.getConnectionReport());
                System.out.println(report);
            }
            peer.get(10, TimeUnit.SECONDS);
        }
    }

    private static void printReport(final SmtpConnectionReport report) {
        System.out.println(report);
        report.getTlsDetails().ifPresent(tls -> {
            if (tls.getServerPublicKeyPin() != null) {
                System.out.println("Key observed on this connection only: " + tls.getServerPublicKeyPin());
                System.out.println("Check against this Mailer's approved keys: " + tls.getPublicKeyPinningStatus());
                System.out.println("Confirm new keys independently with your relay operator before approving them.");
            }
        });
        report.getEffectiveCapabilities().ifPresent(capabilities -> {
            System.out.println("DSN advertised: " + capabilities.supports("DSN"));
            final Long maximum = capabilities.getMaximumMessageSize();
            if (maximum != null) {
                System.out.println("Advertised size limit: " + maximum + " bytes");
            }
        });
        System.out.println("No email was submitted. Advertisements are not a guarantee that a later send will succeed.");
    }

    private static void answer(final BufferedReader commands, final PrintWriter responses, final String expected,
            final String reply) throws java.io.IOException {
        final String command = commands.readLine();
        if (command == null || !(command.equals(expected) || command.startsWith(expected + " "))) {
            throw new IllegalStateException("Expected " + expected + " during the loopback check.");
        }
        responses.print(reply + "\r\n");
        responses.flush();
    }

    private static void serveLocalGreeting(final ServerSocket endpoint) {
        try (Socket connection = endpoint.accept();
             BufferedReader commands = new BufferedReader(new InputStreamReader(connection.getInputStream(), StandardCharsets.US_ASCII));
             PrintWriter responses = new PrintWriter(connection.getOutputStream(), true, StandardCharsets.US_ASCII)) {
            connection.setSoTimeout(10000);
            responses.print("220 loopback Simple Java Mail probe demo\r\n");
            responses.flush();
            final String greeting = commands.readLine();
            if (greeting == null || !greeting.startsWith("EHLO ")) {
                throw new IllegalStateException("The local demo expected EHLO, not a mail transaction.");
            }
            responses.print("250-loopback\r\n250-SIZE 10485760\r\n250-DSN\r\n250-8BITMIME\r\n250 SMTPUTF8\r\n");
            responses.flush();
            answer(commands, responses, "MAIL FROM:<orders@example.org>", "250 OK");
            answer(commands, responses, "RCPT TO:<buyer@example.org>", "250 2.1.5 OK");
            answer(commands, responses, "RCPT TO:<warehouse@example.org>", "550 5.7.1 denied");
            answer(commands, responses, "RSET", "250 reset");
            if (!"QUIT".equals(commands.readLine())) {
                throw new IllegalStateException("The probe should close without submitting mail.");
            }
            responses.print("221 bye\r\n");
            responses.flush();
        } catch (Exception failure) {
            throw new IllegalStateException("The local SMTP probe demo failed", failure);
        }
    }
}
