package org.simplejavamail.mailer.internal;

import jakarta.mail.Provider;
import jakarta.mail.Session;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.simplejavamail.api.SimpleJavaMail;
import org.simplejavamail.api.mailer.Mailer;
import org.simplejavamail.api.mailer.SmtpConnectionPhase;
import org.simplejavamail.api.mailer.SmtpRecipientStatus;
import org.simplejavamail.api.mailer.config.TransportStrategy;
import org.simplejavamail.api.mailer.config.ConnectionConflictPolicy;
import org.simplejavamail.api.mailer.config.TlsConfig;
import org.simplejavamail.config.ConfigKeys;
import org.simplejavamail.config.ConfigLoader;

import javax.net.ssl.HostnameVerifier;
import java.security.cert.X509Certificate;
import java.util.Map;
import java.util.Set;

import static org.assertj.core.api.Assertions.*;
import static org.simplejavamail.api.mailer.config.TransportStrategy.SMTP_TLS;
import static testutil.smtp.SmtpTestTls.testKeyStore;

class ServerPublicKeyPinConfigurationTest {
    static final String PROPERTY = "simplejavamail.smtp.tls.publickeypins";
    static final String LOCK = "simplejavamail.locked.smtp.tls.publickeypins";
    static final String CURRENT = "sha256/PbY9nxBE0ZWy589mZrWaQyVVpWCiu5hDuCPXSiKZIgk=";
    static final String OTHER = "sha256/AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA=";

    @Test
    void replacementCopiesAndClearingPreserveAnIndependentChoice() throws Exception {
        X509Certificate certificate = (X509Certificate) testKeyStore().getCertificate("smtp-test-server");
        String[] input = {CURRENT, OTHER, CURRENT};
        TlsConfig.Builder draft = TlsConfig.builder().withServerPublicKeyPins(input);
        input[0] = OTHER;
        TlsConfig both = draft.build();
        assertThat(both.getServerPublicKeyPins()).containsExactly(CURRENT, OTHER);
        assertThatThrownBy(() -> both.getServerPublicKeyPins().clear()).isInstanceOf(UnsupportedOperationException.class);
        assertThat(draft.withServerPublicKeysFromCertificates(certificate).getServerPublicKeyPins()).containsExactly(CURRENT);
        assertThat(draft.build()).isEqualTo(TlsConfig.builder().withServerPublicKeyPins(CURRENT).build());
        assertThatThrownBy(() -> draft.withServerPublicKeyPins(OTHER, "bad")).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> draft.withServerPublicKeysFromCertificates(certificate, null)).isInstanceOf(NullPointerException.class);
        assertThatThrownBy(draft::withServerPublicKeyPins).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(draft::withServerPublicKeysFromCertificates).isInstanceOf(IllegalArgumentException.class);
        assertThat(draft.getServerPublicKeyPins()).containsExactly(CURRENT);
        assertThat(both.toBuilder().clearServerPublicKeyPins().build().getServerPublicKeyPins()).isEmpty();
        assertThat(both.toBuilder().useConfiguredServerPublicKeyPins().build().getServerPublicKeyPins()).isNull();
        assertThat(both.getServerPublicKeyPins()).hasSize(2);
        assertThat(both.toString()).doesNotContain(CURRENT);
    }

    @ParameterizedTest
    @ValueSource(strings = {"", " ", "sha256/", "sha256/eA==", CURRENT + ";", ";" + CURRENT, CURRENT + "x", "SHA256/AA=="})
    void invalidDeploymentInputsIdentifyTheirSourceWithoutPrintingValues(String value) {
        assertThatThrownBy(() -> ConfigLoader.builder().withMap("production", Map.of(LOCK, value)).load())
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining(LOCK).hasMessageContaining("production")
                .hasMessageNotContaining(CURRENT);
    }

    @Test
    void propertySourceSurvivesCopyAndLockedMembershipIsIndependentOfOrder() throws Exception {
        var config = ConfigLoader.builder().withMap("deployment", Map.of(LOCK, CURRENT + ";" + OTHER)).load();
        var key = ConfigKeys.SMTP_TLS_PUBLIC_KEY_PINS;
        assertThat(key.key()).isEqualTo(ConnectionCoverageCatalogue.RELAY_KEY_POLICY.key());
        assertThat(config.get(key)).isEqualTo(Set.of(CURRENT, OTHER));
        assertThat(config.getPropertySource(key)).isEqualTo("deployment");
        assertThat(config.toString()).doesNotContain(CURRENT);
        assertThat(config.getDiagnostics().toString()).contains(LOCK).doesNotContain(CURRENT);
        var mail = SimpleJavaMail.withConfig(config);
        var builder = mail.mailerBuilder().withSMTPServer("localhost", 587).withTransportStrategy(SMTP_TLS)
                .withTlsConfig(TlsConfig.builder().withServerPublicKeyPins(OTHER, CURRENT).build());
        try (Mailer accepted = builder.buildMailer()) {
            assertThat(accepted.getOperationalConfig().getServerPublicKeyPins()).isEqualTo(config.get(key));
            assertThat(accepted.getOperationalConfig().toString()).doesNotContain(CURRENT);
        }
        builder.withConnectionConflictPolicy(ConnectionConflictPolicy.ALLOW_EXPLICIT_OVERRIDES);
        assertThatThrownBy(() -> builder.withTlsConfig(TlsConfig.builder().clearServerPublicKeyPins().build()).buildMailer())
                .hasMessageContaining(LOCK).hasMessageNotContaining(CURRENT);
        assertThatThrownBy(() -> builder.withTlsConfig(TlsConfig.builder().withServerPublicKeyPins(CURRENT).build()).buildMailer())
                .hasMessageContaining(LOCK);
    }

    @ParameterizedTest
    @ValueSource(strings = {"smtp", "smtps"})
    void suppliedImplicitTlsRejectsFallbackBeforeTouchingTheSession(String protocol) throws Exception {
        String prefix = "mail." + protocol;
        String fallback = prefix + ".socketFactory.fallback";
        var defaults = new java.util.Properties();
        var properties = new java.util.Properties(defaults);
        properties.setProperty("mail.transport.protocol", protocol);
        properties.setProperty(prefix + ".host", "localhost");
        properties.setProperty(prefix + ".ssl.enable", "true");
        properties.put(prefix + ".ssl.socketFactory", javax.net.ssl.SSLSocketFactory.getDefault());
        Session session = Session.getInstance(properties);
        var original = Map.copyOf(properties);
        var builder = SimpleJavaMail.withConfig(ConfigLoader.builder().load()).mailerBuilder(session)
                .withTlsConfig(TlsConfig.builder().withServerPublicKeyPins(CURRENT).build());
        for (String value : new String[]{null, "true"}) {
            if (value != null) { defaults.setProperty(fallback, value); }
            assertThatThrownBy(() -> {
                try (Mailer ignored = builder.buildMailer()) { }
            }).isInstanceOf(IllegalArgumentException.class).hasMessageContaining(fallback).hasMessageContaining("false");
            assertThat(Map.copyOf(properties)).isEqualTo(original);
        }
        defaults.setProperty(fallback, "false");
        try (Mailer approved = builder.buildMailer()) {
            assertThat(approved.getOperationalConfig().getServerPublicKeyPins()).containsOnly(CURRENT);
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"socketFactory.class", "ssl.socketFactory.class"})
    void ownedImplicitTlsRejectsExplicitFallbackForLegacyFactories(String suffix) throws Exception {
        var builder = SimpleJavaMail.withConfig(ConfigLoader.builder().withMap(Map.of(PROPERTY, CURRENT)).load())
                .mailerBuilder().withSMTPServer("localhost", 465).withTransportStrategy(TransportStrategy.SMTPS)
                .withProperty("mail.smtps." + suffix, "javax.net.ssl.SSLSocketFactory");
        try (Mailer ignored = builder.buildMailer()) { }
        assertThatThrownBy(() -> {
            try (Mailer ignored = builder.withProperty("mail.smtps.socketFactory.fallback", "true").buildMailer()) { }
        }).isInstanceOf(IllegalArgumentException.class).hasMessageContaining("mail.smtps.socketFactory.fallback");
    }

    @ParameterizedTest
    @ValueSource(strings = {"smtp", "smtps"})
    void pinningFollowsTheApprovedProviderReplacement(String protocol) throws Exception {
        var settings = (protocol.equals("smtp") ? SMTP_TLS : TransportStrategy.SMTPS).generateProperties();
        settings.setProperty("mail." + protocol + ".host", "localhost");
        var session = Session.getInstance(settings);
        var original = session.getProvider(protocol);
        var other = new Provider(Provider.Type.TRANSPORT, protocol, "test.Unsupported", "test", null);
        session.addProvider(other);
        session.setProvider(other);
        var factory = SimpleJavaMail.withConfig(ConfigLoader.builder().withMap(Map.of(LOCK, CURRENT)).load());
        var builder = factory.mailerBuilder(session).withConnectionConflictPolicy(ConnectionConflictPolicy.ALLOW_EXPLICIT_OVERRIDES);
        String selector = "mail." + protocol + ".class";
        try (Mailer selected = builder.withProperty(selector, original.getClassName()).buildMailer()) {
            assertThat(selected.getSession().getProvider(protocol).getClassName()).isEqualTo(original.getClassName());
        }
        session.setProvider(original);
        assertThatThrownBy(() -> builder.withProperty(selector, other.getClassName()).buildMailer())
                .hasMessageContaining("provider").hasMessageContaining("pins");
        assertThat(session.getProvider(protocol).getClassName()).isEqualTo(original.getClassName());
    }

    @ParameterizedTest
    @ValueSource(strings = {"mailers.east.", "locked.mailers.east."})
    void malformedNamedPinIdentifiesTheEntireDeclaration(String scope) {
        String key = "simplejavamail." + scope + "smtp.tls.publickeypins";
        assertThatThrownBy(() -> ConfigLoader.builder().withMap("production", Map.of(key, "malformed")).load())
                .hasMessageContaining(key).hasMessageContaining("production").hasMessageNotContaining("malformed");
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void aNamedSocketFallbackIdentifiesItsOwnSource(boolean nested) {
        var settings = new java.util.HashMap<String, Object>();
        String prefix = "simplejavamail.mailers.east.";
        String fallback = prefix + "extraproperties.mail.smtps.socketFactory.fallback";
        settings.put("simplejavamail.failover.mailer", nested ? "middle" : "east");
        settings.put("simplejavamail.mailers.middle.smtp.host", "localhost");
        settings.put("simplejavamail.mailers.middle.failover.mailer", "east");
        settings.put(prefix + "smtp.host", "localhost");
        settings.put(prefix + "transportstrategy", "SMTPS");
        settings.put(prefix + "smtp.tls.publickeypins", CURRENT);
        settings.put(prefix + "custom.sslfactory.class", "javax.net.ssl.SSLSocketFactory");
        settings.put(fallback, "true");
        var factory = SimpleJavaMail.withConfig(ConfigLoader.builder().withMap("tenant", settings).load());
        assertThatThrownBy(() -> factory.mailerBuilder().withSMTPServer("localhost", 25).buildMailer())
                .hasMessageContaining(fallback).hasMessageContaining("tenant").hasMessageNotContaining(CURRENT);
    }

    @ParameterizedTest
    @ValueSource(strings = {"defaults.trustedhosts", "locked.defaults.trustedhosts", "extraproperties.mail.smtp.ssl.trust",
            "locked.extraproperties.mail.smtp.ssl.trust"})
    void aCompatibleTrustLockCannotOwnASeparateTrustException(String setting) {
        String key = "simplejavamail." + setting;
        String compatible = "simplejavamail.locked.defaults.trustallhosts";
        var config = ConfigLoader.builder().withMap("tenant", Map.of(PROPERTY, CURRENT, compatible, false, key, "relay.example.test")).load();
        var builder = SimpleJavaMail.withConfig(config).mailerBuilder().withSMTPServer("localhost", 587).withTransportStrategy(SMTP_TLS);
        var failure = assertThatThrownBy(builder::buildMailer).hasMessageNotContaining(compatible);
        if (setting.startsWith("locked.")) { failure.hasMessageContaining(key).hasMessageContaining("tenant"); }
        else { failure.hasMessageContaining("ssl.trust"); }
    }

    @ParameterizedTest
    @ValueSource(strings = {"", "mailers.east."})
    void onlyTheTransportOwnerCanRequireAnUpgrade(String scope) throws Exception {
        String compatible = "simplejavamail.locked." + scope + "opportunistic.tls";
        String strategy = "simplejavamail." + scope + "transportstrategy";
        String lockedStrategy = "simplejavamail.locked." + scope + "transportstrategy";
        var settings = new java.util.HashMap<String, Object>();
        if (!scope.isEmpty()) {
            settings.put("simplejavamail.failover.mailer", "east");
            settings.put("simplejavamail.smtp.host", "localhost");
        }
        settings.put("simplejavamail." + scope + "smtp.host", "localhost");
        settings.put("simplejavamail." + scope + "smtp.tls.publickeypins", CURRENT);
        settings.put(compatible, false);
        settings.put(strategy, "SMTP_TLS");
        try (Mailer valid = SimpleJavaMail.withConfig(ConfigLoader.builder().withMap("tenant", settings).load())
                .mailerBuilder().buildMailer()) {
            assertThat(valid).isNotNull();
        }
        for (String owner : java.util.List.of(strategy, lockedStrategy)) {
            settings.remove(strategy);
            settings.put(owner, "SMTP");
            var builder = SimpleJavaMail.withConfig(ConfigLoader.builder().withMap("tenant", settings).load()).mailerBuilder();
            assertThatThrownBy(builder::buildMailer).hasMessageNotContaining(compatible).hasMessageContaining(owner)
                    .hasMessageContaining("tenant").hasMessageNotContaining(CURRENT);
        }
    }

    @ParameterizedTest
    @CsvSource({"defaults.trustedhosts,localhost", "defaults.trustallhosts,true", "defaults.verifyserveridentity,false",
            "extraproperties.mail.smtp.ssl.trust,localhost", "extraproperties.mail.smtp.ssl.checkserveridentity,false"})
    void theNamedTlsConflictIdentifiesItsWinningDeclaration(String tail, String option) {
        String prefix = "simplejavamail.mailers.east.";
        String key = prefix + tail;
        var settings = Map.of("simplejavamail.failover.mailer", "middle", "simplejavamail.mailers.middle.smtp.host", "localhost",
                "simplejavamail.mailers.middle.failover.mailer", "east", prefix + "smtp.host", "localhost",
                prefix + "transportstrategy", "SMTP_TLS", prefix + "smtp.tls.publickeypins", CURRENT, key, option);
        var factory = SimpleJavaMail.withConfig(ConfigLoader.builder().withMap("tenant", settings).load());
        assertThatThrownBy(() -> factory.mailerBuilder().withSMTPServer("localhost", 25).buildMailer())
                .hasMessageContaining(key).hasMessageContaining("tenant").hasMessageNotContaining(CURRENT);
    }

    @Test
    void pinConflictsNameTheDeclaredMailerEvenWhenBuildingItSeparately() {
        String key = "simplejavamail.mailers.east.smtp.tls.publickeypins";
        var config = ConfigLoader.builder().withMap("tenant", Map.of(key, CURRENT)).load();
        var east = config.get(org.simplejavamail.config.ConfigKeys.NAMED_MAILERS).get("east");
        var builder = SimpleJavaMail.withConfig(east).mailerBuilder().withSMTPServer("localhost", 587)
                .withTransportStrategy(SMTP_TLS).withConnectionConflictPolicy(ConnectionConflictPolicy.REJECT_CONFLICTS)
                .withTlsConfig(TlsConfig.builder().withServerPublicKeyPins(OTHER).build());
        assertThatThrownBy(builder::buildMailer).hasMessageContaining(key).hasMessageContaining("tenant")
                .hasMessageNotContaining(CURRENT).hasMessageNotContaining(OTHER);
    }

    @Test
    void fallbackFromConfigurationNamesItsSourceWithoutPrintingPins() {
        String fallback = "simplejavamail.extraproperties.mail.smtps.socketFactory.fallback";
        var config = ConfigLoader.builder().withMap("production settings", Map.of(fallback, "true", PROPERTY, CURRENT)).load();
        var builder = SimpleJavaMail.withConfig(config).mailerBuilder().withSMTPServer("localhost", 465)
                .withTransportStrategy(TransportStrategy.SMTPS)
                .withProperty("mail.smtps.ssl.socketFactory.class", "javax.net.ssl.SSLSocketFactory");
        assertThatThrownBy(builder::buildMailer).hasMessageContaining("production settings")
                .hasMessageContaining(fallback).hasMessageNotContaining(CURRENT);
    }

    @Test
    void fallbackLockIdentifiesTheOwnerWhoCanChangeIt() {
        var lock = "simplejavamail.locked.extraproperties.mail.smtps.socketFactory.fallback";
        var config = ConfigLoader.builder().withMap("operations", Map.of(lock, "true", PROPERTY, CURRENT)).load();
        var builder = SimpleJavaMail.withConfig(config).mailerBuilder().withSMTPServer("localhost", 465)
                .withTransportStrategy(TransportStrategy.SMTPS)
                .withProperty("mail.smtps.ssl.socketFactory.class", "javax.net.ssl.SSLSocketFactory");
        assertThatThrownBy(builder::buildMailer).hasMessageContaining(lock)
                .hasMessageContaining("operations").hasMessageContaining("owner");
    }

    @ParameterizedTest
    @CsvSource({"defaults.verifyserveridentity,false", "defaults.trustallhosts,true",
            "defaults.trustedhosts,localhost", "transportstrategy,SMTP"})
    void incompatibleLockGivesAnActionableRemedy(String tail, String option) {
        String key = "simplejavamail.locked." + tail;
        var properties = new java.util.HashMap<>(Map.of(key, option, PROPERTY, CURRENT));
        if (!tail.equals("transportstrategy")) { properties.put("simplejavamail.transportstrategy", "SMTP_TLS"); }
        var config = ConfigLoader.builder().withMap("operations", properties).load();
        var builder = SimpleJavaMail.withConfig(config).mailerBuilder().withSMTPServer("localhost", 587);
        assertThatThrownBy(builder::buildMailer).hasMessageContaining("owner").hasMessageContaining("operations")
                .hasMessageContaining(key).hasMessageNotContaining(CURRENT);
    }

    @Test
    void fallbackChecksRespectTheProtocolAndTheFactoryThatWillActuallyBeUsed() throws Exception {
        var mail = SimpleJavaMail.withConfig(ConfigLoader.builder().withMap(Map.of(PROPERTY, CURRENT)).load());
        var builder = mail.mailerBuilder().withSMTPServer("localhost", 587)
                .withTransportStrategy(SMTP_TLS).withProperty("mail.smtp.socketFactory.fallback", "true")
                .withProperty("mail.smtp.ssl.socketFactory.class", "javax.net.ssl.SSLSocketFactory")
                .withProperty("mail.smtps.socketFactory.fallback", "true");
        try (Mailer upgrade = builder.buildMailer()) {
            assertThat(upgrade.getSession().getProperty("mail.smtp.socketFactory.fallback")).isEqualTo("true");
        }
        var settings = TransportStrategy.SMTPS.generateProperties();
        settings.setProperty("mail.smtps.host", "localhost");
        settings.setProperty("mail.smtps.socketFactory.fallback", "true");
        var session = Session.getInstance(settings);
        var custom = mail.mailerBuilder(session);
        settings.put("mail.smtps.ssl.socketFactory", javax.net.ssl.SSLSocketFactory.getDefault());
        try (Mailer plain = custom.buildMailer()) {
            assertThat(plain.getOperationalConfig().getServerPublicKeyPins()).isEmpty();
        }
        settings.remove("mail.smtps.ssl.socketFactory");
        try (Mailer pinned = custom.withTlsConfig(TlsConfig.builder().withServerPublicKeyPins(CURRENT).build()).buildMailer()) {
            assertThat(pinned.getSession().getProperty("mail.smtps.socketFactory.fallback")).isEqualTo("true");
            settings.put("mail.smtps.ssl.socketFactory", javax.net.ssl.SSLSocketFactory.getDefault());
            assertThatThrownBy(() -> pinned.sync().testConnection()).hasStackTraceContaining("public key pin");
        }
    }

    @Test
    void callerSessionRequiresExplicitPinsOrALock() throws Exception {
        var config = ConfigLoader.builder().withMap(Map.of(PROPERTY, CURRENT)).load();
        var mail = SimpleJavaMail.withConfig(config);
        var properties = SMTP_TLS.generateProperties();
        properties.setProperty("mail.smtp.host", "localhost");
        Session session = Session.getInstance(properties);
        var builder = mail.mailerBuilder(session);
        try (Mailer inherited = builder.buildMailer()) {
            assertThat(inherited.getOperationalConfig().getServerPublicKeyPins()).isEmpty();
        }
        try (Mailer explicit = builder.withTlsConfig(TlsConfig.builder().withServerPublicKeyPins(CURRENT).build()).buildMailer()) {
            assertThat(explicit.getOperationalConfig().getServerPublicKeyPins()).containsOnly(CURRENT);
        }
        try (Mailer restored = builder.useConfiguredTlsConfig().buildMailer()) {
            assertThat(restored.getOperationalConfig().getServerPublicKeyPins()).isEmpty();
        }
    }

    @Test
    void aVerifierBelongsToOneSessionOwnerAndCannotBeReplacedDuringUse() throws Exception {
        String key = "mail.smtp.ssl.hostnameverifier";
        var properties = SMTP_TLS.generateProperties();
        properties.setProperty("mail.smtp.host", "localhost");
        properties.setProperty(key + ".class", "legacy");
        var session = Session.getInstance(properties);
        var mail = SimpleJavaMail.withConfig(ConfigLoader.builder().withMap(Map.of(LOCK, CURRENT)).load());
        var before = properties.clone();
        assertThatThrownBy(() -> mail.mailerBuilder(session).buildMailer()).hasMessageContaining(key + ".class");
        assertThat(properties).isEqualTo(before);

        HostnameVerifier existing = (host, tls) -> true;
        properties.put(key, existing);
        try (Mailer first = mail.mailerBuilder(session).buildMailer()) {
            Object installed = properties.get(key);
            assertThat(installed).isInstanceOf(HostnameVerifier.class).isNotSameAs(existing);
            properties.put(key, existing);
            assertThat(((MailerImpl) first).connectionObserver().isBackgroundConnectionAllowed()).isFalse();
            assertThatThrownBy(() -> first.sync().testConnection()).hasStackTraceContaining("public key pin");
            properties.put(key, installed);
            assertThat(((MailerImpl) first).connectionObserver().isBackgroundConnectionAllowed()).isTrue();
        }
        assertThat(properties.get(key)).isSameAs(existing);
        try (Mailer second = SimpleJavaMail.withConfig(ConfigLoader.builder().load()).mailerBuilder(session).buildMailer()) {
            assertThat(second.getOperationalConfig().getServerPublicKeyPins()).isEmpty();
            assertThat(properties.get(key)).isSameAs(existing);
        }
    }

    @ParameterizedTest
    @CsvSource({"smtp,ssl.protocols", "smtps,ssl.ciphersuites", "smtp,usesocketchannels",
            "smtp,starttls.required", "smtps,proxy.host", "smtp,ssl.checkserveridentity", "smtp,socks.port"})
    void aProbeRejectsChangedInheritedSettingsEvenWithoutPins(String protocol, String suffix) throws Exception {
        var key = "mail." + protocol + "." + suffix;
        var defaults = new java.util.Properties();
        defaults.setProperty(key, "socks.port".equals(suffix) ? "1080" : "true");
        var settings = new java.util.Properties(defaults) {
            boolean change;
            @Override public Object clone() {
                var copy = (java.util.Properties) super.clone();
                if (change) { copy.setProperty(key, "socks.port".equals(suffix) ? "1081" : "false"); }
                return copy;
            }
        };
        settings.setProperty("mail.transport.protocol", protocol);
        settings.setProperty("mail." + protocol + ".host", "localhost");
        settings.setProperty("mail." + protocol + ".port", "0");
        var mail = SimpleJavaMail.withConfig(ConfigLoader.builder().load());
        try (Mailer sender = mail.mailerBuilder(Session.getInstance(settings)).buildMailer()) {
            settings.change = true;
            var report = sender.async().probe().allRoutes().connection().get().getRoutes().get(0).getResult().orElseThrow();
            assertThat(report.getFailurePhase()).as(report.toString()).isEqualTo(SmtpConnectionPhase.SETUP);
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void aProbeMustKeepTheProvidersInheritedTextEvenBehindAnOpaqueEntry(boolean duringWrite) throws Exception {
        var defaults = new java.util.Properties();
        String key = "mail.smtp.ssl.protocols";
        defaults.setProperty(key, "TLSv1.3");
        var settings = new java.util.Properties(defaults) {
            private boolean armed;
            @Override public Object clone() {
                if (!armed) { return super.clone(); }
                var replacement = new java.util.Properties() {
                    @Override public Object setProperty(String property, String value) {
                        if (duringWrite && "mail.debug".equals(property)) { remove(key); }
                        return super.setProperty(property, value);
                    }
                };
                replacement.putAll(this);
                if (duringWrite) { replacement.setProperty(key, "TLSv1.3"); }
                return replacement;
            }
        };
        settings.putAll(SMTP_TLS.generateProperties());
        settings.setProperty("mail.smtp.host", "localhost");
        settings.setProperty("mail.smtp.port", "0");
        settings.put(key, new Object());
        var mail = SimpleJavaMail.withConfig(ConfigLoader.builder().load());
        try (Mailer sender = mail.mailerBuilder(Session.getInstance(settings)).buildMailer()) {
            settings.armed = true;
            var report = sender.sync().probe().connection();
            assertThat(report.getFailurePhase()).as(report.toString()).isEqualTo(SmtpConnectionPhase.SETUP);
            assertThat(settings.getProperty(key)).isEqualTo("TLSv1.3");
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"same", "selector", "protocol"})
    void theProbeMustOwnItsCopyAndKeepTheSelectedProvider(String change) throws Exception {
        var settings = new java.util.Properties() {
            boolean armed;
            @Override public Object clone() {
                return armed && "same".equals(change) ? this : super.clone();
            }
            @Override public Object put(Object key, Object value) {
                if (armed && "mail.smtp.class".equals(key)) {
                    if ("selector".equals(change)) { return super.put(key, "org.eclipse.angus.mail.smtp.SMTPSSLTransport"); }
                    if ("protocol".equals(change)) { super.put("mail.transport.protocol", "smtps"); }
                }
                return super.put(key, value);
            }
        };
        settings.putAll(SMTP_TLS.generateProperties());
        settings.setProperty("mail.smtp.host", "localhost");
        settings.setProperty("mail.smtp.port", "0");
        var sender = SimpleJavaMail.withConfig(ConfigLoader.builder().load());
        try (var mailer = sender.mailerBuilder(Session.getInstance(settings)).buildMailer()) {
            var before = Map.copyOf(settings);
            settings.armed = true;
            var connection = mailer.sync().probe().connection();
            var invoice = SmtpPublicKeyPinningTest.invoice(sender);
            // Give the probe a known envelope even if the caller's settings prevent resolving an Email.
            var results = mailer.sync().probe().recipients(invoice.getRecipients());
            if ("same".equals(change)) {
                assertThat(mailer.sync().probe().recipients(invoice).getRecipientResults()).isEmpty();
            }
            settings.armed = false;
            assertThat(settings).isEqualTo(before);
            assertThat(connection.getFailurePhase()).isEqualTo(SmtpConnectionPhase.SETUP);
            assertThat(results.getConnectionReport().getFailurePhase()).isEqualTo(SmtpConnectionPhase.SETUP);
            assertThat(results.getRecipientResults().get(0).getRcptStatus()).isEqualTo(SmtpRecipientStatus.NOT_ATTEMPTED);
        }
    }

    @Test
    void aProbeRejectsACopyThatDoesNotRetainTheVerifier() throws Exception {
        var settings = new java.util.Properties() {
            @Override public Object clone() {
                var copy = (java.util.Properties) super.clone();
                copy.remove("mail.smtp.ssl.hostnameverifier");
                return copy;
            }
        };
        settings.putAll(SMTP_TLS.generateProperties());
        settings.setProperty("mail.smtp.host", "localhost");
        settings.setProperty("mail.smtp.port", "0");
        var mail = SimpleJavaMail.withConfig(ConfigLoader.builder().load());
        try (Mailer pinned = mail.mailerBuilder(Session.getInstance(settings))
                .withTlsConfig(TlsConfig.builder().withServerPublicKeyPins(CURRENT).build()).buildMailer()) {
            var report = pinned.sync().probe().connection();
            assertThat(report.isSuccessful()).isFalse();
            assertThat(report.getFailurePhase()).isEqualTo(SmtpConnectionPhase.SETUP);
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"mail.smtps.socketFactory.fallback", "mail.smtps.ssl.socketFactory",
            "mail.smtps.ssl.engineFactory", "mail.smtps.pipelining"})
    void aProbeRejectsACopyThatChangesTheTlsPath(String missing) throws Exception {
        var settings = new java.util.Properties() {
            @Override public Object clone() {
                var copy = (java.util.Properties) super.clone();
                if (containsKey("mail.smtps.ssl.hostnameverifier")) { copy.remove(missing); }
                return copy;
            }
        };
        settings.putAll(TransportStrategy.SMTPS.generateProperties());
        settings.setProperty("mail.smtps.host", "localhost");
        settings.setProperty("mail.smtps.port", "0");
        settings.setProperty("mail.smtps.socketFactory.fallback", "false");
        settings.put("mail.smtps.ssl.socketFactory", javax.net.ssl.SSLSocketFactory.getDefault());
        settings.setProperty("mail.smtps.pipelining", "true");
        settings.put("mail.smtps.ssl.engineFactory", (java.util.function.BiFunction<String, Integer, javax.net.ssl.SSLEngine>)
                (host, port) -> { throw new AssertionError("A changed copy cannot be used"); });
        var mail = SimpleJavaMail.withConfig(ConfigLoader.builder().withMap(Map.of(LOCK, CURRENT)).load());
        try (Mailer pinned = mail.mailerBuilder(Session.getInstance(settings)).buildMailer()) {
            var report = pinned.sync().probe().connection();
            assertThat(report.isSuccessful()).isFalse();
            assertThat(report.getFailurePhase()).as(report.toString()).isEqualTo(SmtpConnectionPhase.SETUP);
        }
    }

    @Test
    void explicitCustomMailerCannotClaimItEnforcesRelayKeys() {
        var mail = SimpleJavaMail.withConfig(ConfigLoader.builder().withMap(Map.of(LOCK, CURRENT)).load());
        var builder = mail.mailerBuilder().withCustomMailer(org.mockito.Mockito.mock(org.simplejavamail.api.mailer.CustomMailer.class));
        assertThatThrownBy(builder::buildMailer).hasMessageContaining("CustomMailer").hasMessageContaining("pin");
    }

    @Test
    void unsupportedProviderCannotTakeOwnershipOfAPinnedSession() throws Exception {
        var settings = SMTP_TLS.generateProperties();
        var session = Session.getInstance(settings);
        var unsupported = new Provider(Provider.Type.TRANSPORT, "smtp", "test.OtherTransport", "test", null);
        session.addProvider(unsupported);
        session.setProvider(unsupported);
        var before = settings.clone();
        var mail = SimpleJavaMail.withConfig(ConfigLoader.builder().load());
        assertThatThrownBy(() -> mail.mailerBuilder(session)
                .withTlsConfig(TlsConfig.builder().withServerPublicKeyPins(CURRENT).build()).buildMailer())
                .hasMessageContaining("provider").hasMessageContaining("pins");
        assertThat(settings).isEqualTo(before);
        try (Mailer compatible = mail.mailerBuilder(session).buildMailer()) {
            assertThat(compatible.getSession().getProvider("smtp")).isSameAs(unsupported);
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"mail.smtp.ssl.checkserveridentity", "mail.smtp.starttls.required"})
    void inheritedAndMalformedSettingsCannotMakeVerificationOptional(String key) {
        var inherited = SMTP_TLS.generateProperties();
        var settings = new java.util.Properties(inherited);
        var session = Session.getInstance(settings);
        var mail = SimpleJavaMail.withConfig(ConfigLoader.builder().load());
        var builder = mail.mailerBuilder(session).withTlsConfig(TlsConfig.builder().withServerPublicKeyPins(CURRENT).build());
        for (Object value : java.util.List.of("false", "invalid", Boolean.FALSE)) {
            settings.put(key, value);
            assertThatThrownBy(builder::buildMailer).hasMessageContaining("pinning");
        }
        settings.remove(key);
        inherited.setProperty("mail.smtp.ssl.trust", "*");
        settings.put("mail.smtp.ssl.trust", Boolean.FALSE);
        assertThatThrownBy(builder::buildMailer).hasMessageContaining("ssl.trust");
    }

    @Test
    void failedInstallationRestoresTheEntireSuppliedSession() {
        String key = "mail.smtp.ssl.hostnameverifier";
        HostnameVerifier caller = (host, tls) -> true;
        var properties = new java.util.Properties() {
            @Override public Object put(Object name, Object value) {
                Object original = super.put(name, value);
                if (name.equals(key) && value != caller) { throw new IllegalStateException("write failed"); }
                return original;
            }
        };
        properties.putAll(SMTP_TLS.generateProperties());
        properties.put(key, caller);
        Session session = Session.getInstance(properties);
        var before = properties.clone();
        assertThatThrownBy(() -> SimpleJavaMail.withConfig(ConfigLoader.builder().load()).mailerBuilder(session)
                .withTlsConfig(TlsConfig.builder().withServerPublicKeyPins(CURRENT).build()).buildMailer())
                .hasMessageContaining("write failed");
        assertThat(properties).isEqualTo(before);
        assertThat(properties.get(key)).isSameAs(caller);
    }

    @Test
    void onlyAnExplicitOverrideCanRemoveAnOrdinaryConfiguredSet() throws Exception {
        var config = ConfigLoader.builder().withMap(Map.of(PROPERTY, CURRENT)).load();
        var builder = SimpleJavaMail.withConfig(config).mailerBuilder().withSMTPServer("localhost", 587)
                .withTransportStrategy(SMTP_TLS).withTlsConfig(TlsConfig.builder().clearServerPublicKeyPins().build());
        assertThatThrownBy(builder::buildMailer).hasMessageContaining(PROPERTY).hasMessageNotContaining(CURRENT);
        builder.withConnectionConflictPolicy(ConnectionConflictPolicy.ALLOW_EXPLICIT_OVERRIDES);
        try (Mailer removed = builder.buildMailer()) {
            assertThat(removed.getOperationalConfig().getServerPublicKeyPins()).isEmpty();
        }
        try (Mailer restored = builder.useConfiguredTlsConfig().buildMailer()) {
            assertThat(restored.getOperationalConfig().getServerPublicKeyPins()).containsExactly(CURRENT);
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"SMTP_OAUTH2", "SMTPS_OAUTH2"})
    void oauth2StrategiesRetainPinsWithoutRequestingCredentialsAtBuildTime(String strategy) throws Exception {
        var mail = SimpleJavaMail.withConfig(ConfigLoader.builder().withMap(Map.of(PROPERTY, CURRENT)).load());
        var builder = mail.mailerBuilder().withSMTPServer("localhost", 587, "sender")
                .withTransportStrategy(TransportStrategy.valueOf(strategy))
                .withOAuth2AccessTokenProvider(() -> { throw new AssertionError("Premature token lookup"); });
        try (Mailer pinned = builder.buildMailer()) {
            assertThat(pinned.getOperationalConfig().getServerPublicKeyPins()).containsExactly(CURRENT);
        }
    }

    @ParameterizedTest
    @CsvSource({"true,true", "true,false", "false,true", "false,false"})
    void anInactiveEngineDoesNotOwnTrustOrIdentity(boolean pinned, boolean lockTrust) throws Exception {
        String lock = "simplejavamail.locked.defaults." + (lockTrust ? "trustallhosts" : "verifyserveridentity");
        var deployment = new java.util.HashMap<String, Object>();
        deployment.put(lock, !lockTrust);
        if (pinned) { deployment.put(LOCK, CURRENT); }
        var factory = SimpleJavaMail.withConfig(ConfigLoader.builder().withMap(deployment).load());
        var settings = new java.util.Properties();
        settings.setProperty("mail.smtp.pipelining", "false");
        settings.put("mail.smtp.ssl.engineFactory", (java.util.function.BiFunction<String, Integer, javax.net.ssl.SSLEngine>)
                (host, port) -> { throw new AssertionError("Construction cannot ask for an engine"); });
        var owned = factory.mailerBuilder().withSMTPServer("localhost", 587).withTransportStrategy(SMTP_TLS).withProperties(settings);
        try (Mailer managed = owned.buildMailer()) {
            assertThat(managed.getOperationalConfig().getServerPublicKeyPins().isEmpty()).isEqualTo(!pinned);
        }
        settings.putAll(SMTP_TLS.generateProperties());
        settings.setProperty("mail.smtp.host", "localhost");
        settings.setProperty("mail.smtp.pipelining", "true");
        var supplied = Session.getInstance(settings);
        assertThatThrownBy(() -> factory.mailerBuilder(supplied).buildMailer()).hasMessageContaining(lock);
        settings.setProperty("mail.smtp.pipelining", "false");
        try (Mailer inactive = factory.mailerBuilder(supplied).buildMailer()) {
            assertThat(inactive.getSession()).isSameAs(supplied);
        }
    }

    @Test
    void pinsPermitACustomEngineButAnIndependentIdentityLockStillApplies() throws Exception {
        var settings = SMTP_TLS.generateProperties();
        settings.setProperty("mail.smtp.host", "localhost");
        settings.setProperty("mail.smtp.pipelining", "true");
        settings.put("mail.smtp.ssl.engineFactory", (java.util.function.BiFunction<String, Integer, javax.net.ssl.SSLEngine>)
                (host, port) -> { throw new AssertionError("Premature creation"); });
        var session = Session.getInstance(settings);
        var pins = SimpleJavaMail.withConfig(ConfigLoader.builder().withMap(Map.of(LOCK, CURRENT)).load());
        try (Mailer pinned = pins.mailerBuilder(session).buildMailer()) {
            assertThat(pinned.getOperationalConfig().getServerPublicKeyPins()).containsExactly(CURRENT);
        }
        String lock = "simplejavamail.locked.defaults.verifyserveridentity";
        var both = SimpleJavaMail.withConfig(ConfigLoader.builder().withMap(Map.of(LOCK, CURRENT, lock, true)).load());
        settings.setProperty("mail.smtp.pipelining", "false");
        try (Mailer inactive = both.mailerBuilder(session).buildMailer()) {
            assertThat(inactive.getOperationalConfig().getServerPublicKeyPins()).containsExactly(CURRENT);
        }
        settings.setProperty("mail.smtp.pipelining", "true");
        assertThatThrownBy(() -> both.mailerBuilder(session).buildMailer()).hasMessageContaining(lock);
    }

    @Test
    void namedDestinationsResolveTheirOwnLockedSetWhenThePrimaryIsUnpinned() throws Exception {
        var config = ConfigLoader.builder().withMap("bank", Map.of(
                "simplejavamail.failover.mailer", "east",
                "simplejavamail.mailers.east.smtp.host", "east.example.test",
                "simplejavamail.mailers.east.transportstrategy", "SMTP_TLS",
                "simplejavamail.locked.mailers.east.smtp.tls.publickeypins", CURRENT + ";" + OTHER)).load();
        var mail = SimpleJavaMail.withConfig(config);
        try (var primary = mail.mailerBuilder().withSMTPServer("localhost", 25).buildMailer()) {
            var east = ((MailerImpl) primary).failoverMailer();
            assertThat(primary.getOperationalConfig().getServerPublicKeyPins()).isEmpty();
            assertThat(east.getOperationalConfig().getServerPublicKeyPins()).containsExactlyInAnyOrder(CURRENT, OTHER);
            assertThat(config.getDiagnostics().toString()).contains("mailers.east.smtp.tls.publickeypins").doesNotContain(CURRENT, OTHER);
        }
    }

    @Test
    void pinsNeedMandatoryTlsAndNormalVerificationEvenWithOverrides() {
        var mail = SimpleJavaMail.withConfig(ConfigLoader.builder().withMap(Map.of(PROPERTY, CURRENT)).load());
        var builder = mail.mailerBuilder().withSMTPServer("localhost", 587)
                .withConnectionConflictPolicy(ConnectionConflictPolicy.ALLOW_EXPLICIT_OVERRIDES);
        assertThatThrownBy(builder::buildMailer).hasMessageContaining("SMTP_TLS");
        builder.withTransportStrategy(SMTP_TLS);
        assertThatThrownBy(() -> builder.withTlsConfig(TlsConfig.builder().trustingAllHosts(true).build()).buildMailer())
                .hasMessageContaining("pin");
        assertThatThrownBy(() -> builder.withTlsConfig(TlsConfig.builder().trustingSSLHosts("localhost").build()).buildMailer())
                .hasMessageContaining("pin");
        assertThatThrownBy(() -> builder.withTlsConfig(TlsConfig.builder().verifyingServerIdentity(false).build()).buildMailer())
                .hasMessageContaining("pin");
    }
}
