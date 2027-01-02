package org.simplejavamail.internal.clisupport.daemon;

import com.sun.nio.file.ExtendedOpenOption;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledOnOs;
import org.junit.jupiter.api.condition.OS;
import org.junit.jupiter.api.io.TempDir;
import org.simplejavamail.api.internal.clisupport.CliFailoverMailerBuilder;
import org.simplejavamail.api.internal.clisupport.model.CliBuilderApiType;
import org.simplejavamail.api.internal.clisupport.model.CliDeclaredOptionSpec;
import org.simplejavamail.api.internal.clisupport.model.CliReceivedOptionData;
import org.simplejavamail.api.SimpleJavaMail;
import org.simplejavamail.api.mailer.Mailer;
import org.simplejavamail.api.mailer.config.ConnectionPoolConfig;
import org.simplejavamail.api.mailer.config.ConnectionConfig;
import org.simplejavamail.api.mailer.config.TlsConfig;
import org.simplejavamail.config.ConfigLoader;
import org.simplejavamail.config.SimpleJavaMailConfig;
import org.simplejavamail.internal.clisupport.CliExecutionEnvironment;
import org.simplejavamail.internal.clisupport.CliExecutionResult;
import org.simplejavamail.internal.clisupport.CliMailerProfile;
import org.simplejavamail.internal.clisupport.CliSupport;
import org.simplejavamail.internal.clisupport.MailerProvider;
import org.simplejavamail.internal.clisupport.OneShotMailerProvider;

import javax.net.ssl.KeyManagerFactory;
import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLPeerUnverifiedException;
import javax.net.ssl.SSLServerSocket;
import javax.net.ssl.SSLSocket;
import javax.net.ssl.TrustManagerFactory;
import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.PrintWriter;
import java.net.InetAddress;
import java.nio.charset.StandardCharsets;
import java.security.KeyStore;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.nio.channels.FileChannel;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.time.Duration;
import java.util.List;
import java.util.Properties;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Supplier;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;

class CliSelectedMailerProfileTest {
    @TempDir Path directory;

    @Test
    void aChangedKeyCannotBorrowAnAuthenticatedConnection() throws Exception {
        String current = "sha256/PbY9nxBE0ZWy589mZrWaQyVVpWCiu5hDuCPXSiKZIgk=";
        String next = "sha256/AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA=";
        var context = loopbackIdentity();
        var peers = Executors.newFixedThreadPool(2);
        try (var listener = (SSLServerSocket) context.getServerSocketFactory()
                .createServerSocket(0, 2, InetAddress.getByName("localhost"))) {
            listener.setSoTimeout(10000);
            var exchange = peers.submit(() -> {
                checkOriginal(listener);
                return null;
            });
            var original = relay(listener.getLocalPort(), current);
            var changed = relay(listener.getLocalPort(), next);
            var message = SimpleJavaMail.withConfig(original).emailBuilder().startingBlank().from("sender@example.org")
                    .to("customer@example.org").withPlainText("Invoice").buildEmail();
            try (var registry = new DaemonMailerRegistry(2, Duration.ofMinutes(1))) {
                final Mailer authenticated;
                try (var lease = registry.acquire(profile(original), () -> sender(original, context))) {
                    authenticated = lease.mailer();
                    authenticated.sync().sendMail(message);
                }
                try (var retained = registry.acquire(profile(relay(listener.getLocalPort(), current)),
                        () -> { throw new AssertionError("Identical pins should reuse the entry"); })) {
                    assertThat(retained.mailer()).isSameAs(authenticated);
                    retained.mailer().sync().sendMail(message);
                }
                assertThat(registry.tryAcquireExisting(profile(changed))).isEmpty();
                var rejected = peers.submit(() -> {
                    try (var socket = (SSLSocket) listener.accept()) {
                        socket.setSoTimeout(10000);
                        socket.startHandshake();
                        assertThat(socket.getInputStream().read()).as("no login with the rejected key").isEqualTo(-1);
                    }
                    return null;
                });
                try (var replacement = registry.acquire(profile(changed), () -> sender(changed, context))) {
                    assertThat(replacement.mailer()).isNotSameAs(authenticated);
                    assertThatThrownBy(() -> replacement.mailer().sync().sendMail(message))
                            .hasRootCauseInstanceOf(SSLPeerUnverifiedException.class);
                    rejected.get(10, TimeUnit.SECONDS);
                }
            }
            exchange.get(10, TimeUnit.SECONDS);
        } finally {
            peers.shutdownNow();
        }
    }

    private static Mailer sender(SimpleJavaMailConfig settings, SSLContext context) {
        return SimpleJavaMail.withConfig(settings).mailerBuilder()
                .withConnectionConfig(ConnectionConfig.builder().withSmtpClientHostname("lease.example.test")
                        .withSessionTimeout(Duration.ofSeconds(4)).build())
                .withTlsConfig(TlsConfig.builder().withCustomSSLFactoryInstance(context.getSocketFactory()).build())
                .withConnectionPoolConfig(ConnectionPoolConfig.builder().withCoreSize(0).withMaxSize(1).build())
                .buildMailer();
    }

    private static SimpleJavaMailConfig relay(int port, String pin) {
        return ConfigLoader.builder().withMap(java.util.Map.of(
                "simplejavamail.smtp.host", "localhost", "simplejavamail.smtp.port", port,
                "simplejavamail.smtp.username", "sender", "simplejavamail.smtp.password", "fixture",
                "simplejavamail.transportstrategy", "SMTPS", "simplejavamail.smtp.tls.publickeypins", pin)).load();
    }

    private static SSLContext loopbackIdentity() throws Exception {
        var store = KeyStore.getInstance("JKS");
        char[] password = "changeit".toCharArray();
        try (var file = Files.newInputStream(Path.of("../simple-java-mail/src/test/resources/smtp_test_server.jks"))) {
            store.load(file, password);
        }
        var keys = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm());
        keys.init(store, password);
        var trust = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm());
        trust.init(store);
        var context = SSLContext.getInstance("TLS");
        context.init(keys.getKeyManagers(), trust.getTrustManagers(), null);
        return context;
    }

    private static void checkOriginal(SSLServerSocket listener) throws Exception {
        try (var original = (SSLSocket) listener.accept()) {
            original.setSoTimeout(10000);
            var commands = new BufferedReader(new InputStreamReader(original.getInputStream(), StandardCharsets.US_ASCII));
            var replies = new PrintWriter(original.getOutputStream(), true, StandardCharsets.US_ASCII);
            replies.print("220 localhost\r\n");
            replies.flush();
            assertThat(commands.readLine()).startsWith("EHLO ");
            replies.print("250-localhost\r\n250 AUTH LOGIN\r\n");
            replies.flush();
            assertThat(commands.readLine()).isEqualTo("AUTH LOGIN");
            for (String challenge : List.of("VXNlcm5hbWU6", "UGFzc3dvcmQ6")) {
                replies.print("334 " + challenge + "\r\n");
                replies.flush();
                assertThat(commands.readLine()).isNotBlank();
            }
            replies.print("235 accepted\r\n");
            replies.flush();
            int accepted = 0;
            for (String command; (command = commands.readLine()) != null; ) {
                if (command.equals("QUIT")) {
                    replies.print("221 bye\r\n");
                } else if (command.equals("DATA")) {
                    replies.print("354 continue\r\n");
                    replies.flush();
                    String line;
                    do {
                        line = commands.readLine();
                        assertThat(line).isNotNull();
                    } while (!line.equals("."));
                    ++accepted;
                    replies.print("250 accepted\r\n");
                } else {
                    assertThat(command).matches("NOOP|MAIL FROM:.*|RCPT TO:.*|RSET");
                    replies.print("250 OK\r\n");
                }
                replies.flush();
            }
            assertThat(accepted).isEqualTo(2);
        }
    }

    @Test
    void unusedKeyContentsDoNotDisplaceARetainedMailer() throws Exception {
        final Path key = Files.writeString(directory.resolve("unused.pem"), "first key");
        final Properties properties = new Properties();
        properties.setProperty("simplejavamail.smtp.host", "primary.example.org");
        namedKey(properties, "unused", key.getFileName().toString());
        final SimpleJavaMailConfig configuration = config(properties);
        final CliMailerProfile first = profile(configuration);
        final AtomicInteger constructions = new AtomicInteger();
        final Mailer mailer = mock(Mailer.class);
        final Supplier<Mailer> unexpectedFactory = () -> {
            constructions.incrementAndGet();
            return mock(Mailer.class);
        };
        try (DaemonMailerRegistry registry = new DaemonMailerRegistry(2, Duration.ofMinutes(1))) {
            final CliMailerProfile later;
            try (MailerProvider.Lease firstLease = registry.acquire(first, () -> {
                constructions.incrementAndGet();
                return mailer;
            })) {
                Files.writeString(key, "replacement key");
                later = profile(configuration);
                assertThat(later).isEqualTo(first);
                try (MailerProvider.Lease simultaneous = registry.acquire(later, unexpectedFactory)) {
                    assertThat(simultaneous.mailer()).isSameAs(firstLease.mailer());
                    assertThat(registry.activeLeaseCount()).isEqualTo(2);
                }
            }
            try (MailerProvider.Lease idleReuse = registry.acquire(later, unexpectedFactory)) {
                assertThat(idleReuse.mailer()).isSameAs(mailer);
            }
            assertThat(constructions).hasValue(1);
            assertThat(registry.entryCount()).isEqualTo(1);
        }
        verify(mailer, times(1)).close();
    }

    @Test
    void lastExplicitSelectionReplacesConfiguredAndEarlierCliRoutes() throws Exception {
        final Path unused = Files.writeString(directory.resolve("unused.pem"), "unused");
        final Path earlier = Files.writeString(directory.resolve("earlier.pem"), "earlier");
        final Path selected = Files.writeString(directory.resolve("selected.pem"), "selected");
        final Properties properties = route("unused");
        namedKey(properties, "unused", unused.getFileName().toString());
        namedKey(properties, "earlier", earlier.getFileName().toString());
        namedKey(properties, "selected", selected.getFileName().toString());
        final SimpleJavaMailConfig configuration = config(properties);
        final List<CliReceivedOptionData> options = List.of(select("earlier"), select("selected"));
        final CliMailerProfile first = profile(configuration, options);
        Files.writeString(unused, "unused changed");
        Files.writeString(earlier, "earlier changed");
        assertThat(profile(configuration, options)).isEqualTo(first);
        Files.writeString(selected, "selected changed");
        assertThat(profile(configuration, options)).isNotEqualTo(first);
        assertThat(profile(configuration, List.of(select("selected"), select("earlier")))).isNotEqualTo(first);
    }

    @Test
    void relativeSelectedKeysUseConfigurationDirectoryInsteadOfRequestDirectory() throws Exception {
        final Properties properties = route("selected");
        namedKey(properties, "selected", "key.pem");
        final SimpleJavaMailConfig configuration = config(properties);
        final Path other = Files.createDirectory(directory.resolve("other"));
        Files.writeString(directory.resolve("key.pem"), "configuration key");
        Files.writeString(other.resolve("key.pem"), "other key");
        assertThat(profile(configuration)).isNotEqualTo(CliMailerProfile.create(configuration, List.of(), new byte[32], other));
    }

    @Test
    @EnabledOnOs(OS.WINDOWS)
    void unreadableUnusedKeyIsIgnoredButSelectedKeyStillFails() throws Exception {
        final Path key = Files.writeString(directory.resolve("locked.pem"), "key");
        final Properties properties = new Properties();
        namedKey(properties, "locked", key.getFileName().toString());
        try (FileChannel ignored = FileChannel.open(key, StandardOpenOption.READ, ExtendedOpenOption.NOSHARE_READ)) {
            assertThat(Files.isRegularFile(key)).isTrue();
            assertThatThrownBy(() -> Files.newInputStream(key)).isInstanceOf(IOException.class);
            assertThatCode(() -> profile(config(properties))).doesNotThrowAnyException();
            properties.setProperty("simplejavamail.failover.mailer", "locked");
            assertThatThrownBy(() -> profile(config(properties)))
                    .isInstanceOf(IllegalStateException.class).hasMessage("Unable to derive Mailer identity");
        }
    }

    @Test
    void unknownAndCyclicSelectionsKeepTheOrdinaryBuilderErrors() {
        final Properties missing = route("missing");
        final Properties cyclic = route("first");
        cyclic.setProperty("simplejavamail.mailers.first.smtp.host", "first.example.org");
        cyclic.setProperty("simplejavamail.mailers.first.failover.mailer", "last");
        cyclic.setProperty("simplejavamail.mailers.last.smtp.host", "last.example.org");
        cyclic.setProperty("simplejavamail.mailers.last.failover.mailer", "first");
        for (final boolean daemon : List.of(false, true)) {
            assertValidationFails(missing, daemon, "The failover Mailer has no definition");
            assertValidationFails(cyclic, daemon, "The named failover Mailers form a cycle");
        }
    }

    @Test
    void cliSelectionStillEnforcesALockedConfiguredDestination() {
        final Properties properties = route("first");
        properties.setProperty("simplejavamail.locked.failover.mailer", "first");
        properties.setProperty("simplejavamail.mailers.first.smtp.host", "first.example.org");
        properties.setProperty("simplejavamail.mailers.other.smtp.host", "other.example.org");
        try (CliExecutionEnvironment environment = new CliExecutionEnvironment(config(properties), new OneShotMailerProvider(), directory)) {
            final CliExecutionResult result = CliSupport.execute(new String[] {"validate", "--email:startingBlank",
                    "--email:from", "sender@example.org", "--email:to", "recipient@example.org",
                    "--mailer:withFailoverMailerName", "other"}, directory, UUID.randomUUID(), environment, null);
            assertThat(result.exitCode()).isNotZero();
            assertThat(result.stderr()).contains("simplejavamail.locked.failover.mailer");
        }
    }

    private void assertValidationFails(final Properties properties, final boolean daemon, final String message) {
        final MailerProvider provider = daemon ? new DaemonMailerRegistry(2, Duration.ofMinutes(1)) : new OneShotMailerProvider();
        try (CliExecutionEnvironment environment = new CliExecutionEnvironment(config(properties), provider, directory)) {
            final CliExecutionResult result = CliSupport.execute(new String[] {"validate", "--email:startingBlank",
                    "--email:from", "sender@example.org", "--email:to", "recipient@example.org"}, directory,
                    UUID.randomUUID(), environment, daemon ? new byte[32] : null);
            assertThat(result.exitCode()).isNotZero();
            assertThat(result.stderr()).contains(message);
        }
    }

    private CliMailerProfile profile(final SimpleJavaMailConfig configuration, final CliReceivedOptionData... options) {
        return profile(configuration, List.of(options));
    }

    private CliMailerProfile profile(final SimpleJavaMailConfig configuration, final List<CliReceivedOptionData> options) {
        return CliMailerProfile.create(configuration, options, new byte[32], directory);
    }

    private static CliReceivedOptionData select(final String name) throws Exception {
        return new CliReceivedOptionData(new CliDeclaredOptionSpec("--mailer:withFailoverMailerName", List.of(), List.of(),
                CliBuilderApiType.MAILER, CliFailoverMailerBuilder.class.getMethod("withFailoverMailerName", String.class)), List.of(name));
    }

    private static Properties route(final String name) {
        final Properties properties = new Properties();
        properties.setProperty("simplejavamail.smtp.host", "primary.example.org");
        properties.setProperty("simplejavamail.failover.mailer", name);
        return properties;
    }

    private static void namedKey(final Properties properties, final String name, final String file) {
        properties.setProperty("simplejavamail.mailers." + name + ".smtp.host", name + ".example.org");
        properties.setProperty("simplejavamail.mailers." + name + ".dkim.signing.private_key_file_or_data", file);
    }

    private static SimpleJavaMailConfig config(final Properties properties) {
        return ConfigLoader.builder().withProperties(properties).load();
    }
}
