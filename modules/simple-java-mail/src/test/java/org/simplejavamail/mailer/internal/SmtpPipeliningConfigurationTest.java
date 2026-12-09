package org.simplejavamail.mailer.internal;

import jakarta.mail.Session;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.simplejavamail.api.SimpleJavaMail;
import org.simplejavamail.api.mailer.Mailer;
import org.simplejavamail.api.mailer.MailerGenericBuilder;
import org.simplejavamail.api.mailer.config.ConnectionConfig;
import org.simplejavamail.api.mailer.config.ConnectionConflictPolicy;
import org.simplejavamail.api.mailer.config.TransportStrategy;
import org.simplejavamail.config.ConfigLoader;
import testutil.ConfigLoaderTestHelper;

import java.util.Map;
import java.util.Properties;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class SmtpPipeliningConfigurationTest {
    private static final String SMTP_PIPELINING = "mail.smtp.pipelining";
    private static final String SMTPS_PIPELINING = "mail.smtps.pipelining";
    private static final String SJM_PIPELINING = "simplejavamail.smtp.pipelining";

    @ParameterizedTest
    @CsvSource({"SMTP, smtp", "SMTP_TLS, smtp", "SMTP_OAUTH2, smtp", "SMTPS, smtps", "SMTPS_OAUTH2, smtps"})
    void ownedAngusSessionsAllowPipeliningByDefault(final TransportStrategy strategy, final String protocol) throws Exception {
        final SimpleJavaMail mail = SimpleJavaMail.withConfig(ConfigLoaderTestHelper.emptyConfig());
        try (Mailer mailer = mail.mailerBuilder().withTransportStrategy(strategy)
                .withSMTPServer("localhost", 25, "user", "secret").buildMailer()) {
            final Properties properties = mailer.getSession().getProperties();
            assertThat(properties).containsEntry("mail." + protocol + ".pipelining", "true");
            assertThat(properties).doesNotContainKey(protocol.equals("smtp") ? SMTPS_PIPELINING : SMTP_PIPELINING);
            assertThat(mailer.getOperationalConfig().isSmtpPipeliningEnabled()).isTrue();
        }
    }

    @Test
    void inheritedJavaChoiceUsesFactoryConfigurationAndResetUsesTheBuiltInDefault() throws Exception {
        final SimpleJavaMail mail = factory(Map.of(SJM_PIPELINING, false));
        final ConnectionConfig explicit = ConnectionConfig.builder().withSmtpPipelining(true).build();
        final ConnectionConfig inherited = explicit.toBuilder().useConfiguredSmtpPipelining().build();
        assertThat(inherited.getSmtpPipelining()).isNull();
        try (Mailer mailer = mail.mailerBuilder().withSMTPServerHost("localhost").withConnectionConfig(inherited).buildMailer()) {
            assertThat(mailer.getSession().getProperty(SMTP_PIPELINING)).isEqualTo("false");
            assertThat(mailer.getOperationalConfig().isSmtpPipeliningEnabled()).isFalse();
        }
        try (Mailer mailer = mail.mailerBuilder().withSMTPServerHost("localhost")
                .withConnectionConflictPolicy(ConnectionConflictPolicy.ALLOW_EXPLICIT_OVERRIDES)
                .withConnectionConfig(inherited.toBuilder().resetSmtpPipelining().build()).buildMailer()) {
            assertThat(mailer.getSession().getProperty(SMTP_PIPELINING)).isEqualTo("true");
            assertThat(mailer.getOperationalConfig().isSmtpPipeliningEnabled()).isTrue();
        }
    }

    @ParameterizedTest
    @CsvSource({"true, REJECT_CONFLICTS", "false, ALLOW_EXPLICIT_OVERRIDES", ", REJECT_CONFLICTS"})
    void aSuppliedSessionRetainsItsChoiceOrAbsence(final Boolean supplied, final ConnectionConflictPolicy policy) throws Exception {
        final Session session = smtpSession();
        if (supplied != null) {
            session.getProperties().put(SMTP_PIPELINING, supplied);
        }
        try (Mailer mailer = factory(Map.of(SJM_PIPELINING, true)).mailerBuilder(session).withConnectionConflictPolicy(policy).buildMailer()) {
            assertThat(mailer.getSession()).isSameAs(session);
            assertThat(session.getProperties().get(SMTP_PIPELINING)).isEqualTo(supplied);
            assertThat(mailer.getOperationalConfig().isSmtpPipeliningEnabled()).isEqualTo(Boolean.TRUE.equals(supplied));
        }
    }

    @Test
    void aTypedOverrideOfASuppliedSessionRequiresTheOverridePolicy() throws Exception {
        final Session session = smtpSession();
        session.getProperties().put(SMTP_PIPELINING, Boolean.TRUE);
        final MailerGenericBuilder<?> builder = factory(Map.of()).mailerBuilder(session)
                .withConnectionConfig(ConnectionConfig.builder().withSmtpPipelining(false).build());

        assertThatThrownBy(() -> buildAndClose(builder)).isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining(SMTP_PIPELINING);
        assertThat(session.getProperties()).containsEntry(SMTP_PIPELINING, Boolean.TRUE);

        try (Mailer mailer = builder.withConnectionConflictPolicy(ConnectionConflictPolicy.ALLOW_EXPLICIT_OVERRIDES).buildMailer()) {
            assertThat(session.getProperty(SMTP_PIPELINING)).isEqualTo("false");
            assertThat(mailer.getOperationalConfig().isSmtpPipeliningEnabled()).isFalse();
        }
    }

    @Test
    void equivalentRawAndTypedSettingsDoNotConflict() throws Exception {
        try (Mailer mailer = factory(Map.of()).mailerBuilder().withSMTPServerHost("localhost")
                .withProperty(SMTP_PIPELINING, "TRUE")
                .withConnectionConfig(ConnectionConfig.builder().withSmtpPipelining(true).build()).buildMailer()) {
            assertThat(mailer.getOperationalConfig().isSmtpPipeliningEnabled()).isTrue();
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"simplejavamail.locked.smtp.pipelining", "simplejavamail.locked.extraproperties.mail.smtp.pipelining"})
    void locksApplyEvenToASuppliedSessionAndDisallowOverrides(final String lock) throws Exception {
        final SimpleJavaMail mail = factory(Map.of(lock, "false"));
        final Session session = smtpSession();
        final MailerGenericBuilder<?> builder = mail.mailerBuilder(session)
                .withConnectionConflictPolicy(ConnectionConflictPolicy.ALLOW_EXPLICIT_OVERRIDES);
        assertThatThrownBy(() -> buildAndClose(builder.withConnectionConfig(ConnectionConfig.builder().resetSmtpPipelining().build())))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining(lock);
        assertThat(session.getProperties()).doesNotContainKey(SMTP_PIPELINING);

        assertThatThrownBy(() -> buildAndClose(mail.mailerBuilder(session)
                .withConnectionConflictPolicy(ConnectionConflictPolicy.ALLOW_EXPLICIT_OVERRIDES).withProperty(SMTP_PIPELINING, true)))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining(lock);
        assertThat(session.getProperties()).doesNotContainKey(SMTP_PIPELINING);

        try (Mailer mailer = mail.mailerBuilder(session).buildMailer()) {
            assertThat(session.getProperty(SMTP_PIPELINING)).isEqualTo("false");
            assertThat(mailer.getOperationalConfig().isSmtpPipeliningEnabled()).isFalse();
        }
    }

    private static SimpleJavaMail factory(final Map<String, ?> properties) {
        return SimpleJavaMail.withConfig(ConfigLoader.builder().withMap(properties).load());
    }

    private static Session smtpSession() {
        final Properties properties = new Properties();
        properties.setProperty("mail.transport.protocol", "smtp");
        return Session.getInstance(properties);
    }

    private static void buildAndClose(final MailerGenericBuilder<?> builder) throws Exception {
        try (Mailer ignored = builder.buildMailer()) {
            // Close an unexpectedly accepted configuration before failing its assertion.
        }
    }
}
