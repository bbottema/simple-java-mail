package org.simplejavamail.email.internal;

import jakarta.activation.DataSource;
import jakarta.mail.MessagingException;
import jakarta.mail.Session;
import jakarta.mail.internet.MimeMessage;
import org.junit.jupiter.api.Test;
import org.simplejavamail.api.SimpleJavaMail;
import org.simplejavamail.api.email.Email;
import org.simplejavamail.api.email.ValueAvailability;
import org.simplejavamail.api.mailer.Mailer;
import org.simplejavamail.config.ConfigLoader;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.ObjectInputStream;
import java.io.ObjectOutputStream;
import java.io.OutputStream;
import java.lang.reflect.Field;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import java.util.Properties;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class EmailSerializationSnapshotTest {
    static final SimpleJavaMail MAIL = SimpleJavaMail.withConfig(ConfigLoader.builder().load());
    static final byte[] EXACT = ("From: sender@example.org\r\nTo: recipient@example.org\r\n"
            + "Subject: exact\r\n\r\nOriginal exact bytes\r\n").getBytes(StandardCharsets.US_ASCII);

    @Test
    void attachmentCaptureDoesNotBlockSendingOrCopyingTheOriginal() throws Exception {
        final ContentCapture capture = new ContentCapture();
        final BlockingSource source = new BlockingSource(capture);
        final Email original = MAIL.emailBuilder().startingBlank().from("sender@example.org").to("recipient@example.org")
                .withSubject("blocked attachment").withPlainText("body").fixingMessageId(null)
                .withAttachment("data.txt", source).buildEmail();
        assertThat(original.getAttachments().get(0).getDataSource()).isSameAs(source);
        final Email snapshot = sendAndCopyWhileSerializationReadsContent(original, capture);
        assertThat(snapshot.getAttachments().get(0).readAllBytes()).isEqualTo(BlockingSource.BYTES);
        assertThat(snapshot.getAttachments().get(0).getDataSource()).isNotSameAs(source);
    }

    @Test
    void forwardedMimeCaptureDoesNotBlockSendingOrCopyingTheOriginal() throws Exception {
        final ContentCapture capture = new ContentCapture();
        final MimeMessage forwarded = new MimeMessage(Session.getInstance(new Properties()), new ByteArrayInputStream(EXACT)) {
            @Override
            public void writeTo(final OutputStream output) throws IOException, MessagingException {
                capture.awaitReleaseInSerializer();
                super.writeTo(output);
            }
        };
        final Email original = MAIL.emailBuilder().forwarding(forwarded).from("sender@example.org").to("recipient@example.org")
                .withPlainText("body").fixingMessageId(null).buildEmail();
        final Email snapshot = sendAndCopyWhileSerializationReadsContent(original, capture);
        assertThat(snapshot.getEmailToForward().getSubject()).isEqualTo("exact");
        assertThat(snapshot.getEmailToForward()).isNotSameAs(forwarded);
    }

    private static Email sendAndCopyWhileSerializationReadsContent(final Email original, final ContentCapture capture) throws Exception {
        final FutureTask<Email> serialization = new FutureTask<>(() -> roundTrip(original));
        final Thread serializer = new Thread(serialization, "blocked-snapshot-content");
        serializer.setDaemon(true);
        capture.serializer = serializer;
        try (Mailer mailer = MAIL.mailerBuilder().withTransportModeLoggingOnly(true).buildMailer()) {
            serializer.start();
            try {
                assertThat(capture.reading.await(10, TimeUnit.SECONDS)).isTrue();
                final Email copied = CompletableFuture.supplyAsync(() -> {
                    mailer.sync().sendMail(original);
                    return MAIL.emailBuilder().copying(original).buildEmail();
                }).get(15, TimeUnit.SECONDS);
                assertThat(original.getId()).isNotNull();
                assertThat(copied.getId()).isEqualTo(original.getId());
                assertThat(copied.getInspection().getId().getAvailability()).isEqualTo(ValueAvailability.PRESENT);
                assertThat(serialization.isDone()).isFalse();
            } finally {
                capture.release.countDown();
                serializer.join(10000);
            }
        }
        assertThat(serializer.isAlive()).isFalse();
        final Email snapshot = serialization.get(10, TimeUnit.SECONDS);
        assertThat(snapshot.getId()).isNull();
        assertThat(snapshot.getInspection().getId().getAvailability()).isEqualTo(ValueAvailability.ABSENT);
        return snapshot;
    }

    @Test
    void repeatedReferencesAndTheRetainedOriginalSurviveEitherTraversalOrder() throws Exception {
        for (boolean originalFirst : new boolean[]{true, false}) {
            final InternalEmail original = (InternalEmail) draft();
            try (Mailer mailer = MAIL.mailerBuilder().withTransportModeLoggingOnly(true).buildMailer()) {
                final InternalEmail completed = (InternalEmail) mailer.getEmailGovernance().produceEmailApplyingDefaultsAndOverrides(original);
                final Object[] graph = originalFirst ? new Object[]{original, original, completed, completed}
                        : new Object[]{completed, completed, original, original};
                final Object[] restored = roundTrip(graph);
                assertThat(restored[0]).isSameAs(restored[1]);
                assertThat(restored[2]).isSameAs(restored[3]);
                final Email restoredOriginal = (Email) restored[originalFirst ? 0 : 2];
                final Email restoredCompleted = (Email) restored[originalFirst ? 2 : 0];
                assertThat(retainedOriginal(restoredCompleted)).isSameAs(restoredOriginal);
                assertThat(restoredOriginal).isEqualTo(original);
                assertThat(restoredCompleted).isEqualTo(completed);
                mailer.sync().sendMail(restoredCompleted);
                assertThat(restoredOriginal.getId()).isNotNull().isEqualTo(restoredCompleted.getId());
                assertThat(restoredOriginal.getInspection().getId().getAvailability()).isEqualTo(ValueAvailability.PRESENT);
                assertThat(original.getId()).isNull();
            }
        }
    }

    @Test
    void aSelfReferenceRemainsACycleWithoutRepeatedReplacement() throws Exception {
        final InternalEmail original = (InternalEmail) draft();
        // This synthetic cycle exercises serialization only. Sending it would recurse through ID writeback.
        original.setUserProvidedEmail(original);
        final Email restored = roundTrip(original);
        assertThat(retainedOriginal(restored)).isSameAs(restored);
        assertThat(restored.getClass()).isEqualTo(original.getClass());
    }

    @Test
    void exactPlainSignedAndEncryptedSourcesRetainTheirBytesAndEnvelope() throws Exception {
        for (byte[] bytes : List.of(EXACT, resource("/openpgpjs/signed-mixed.eml"), resource("/openpgpjs/encrypted-mixed.eml"))) {
            final Email original = exact(bytes);
            final Email restored = roundTrip(original);
            assertThat(restored.getClass()).isEqualTo(InternalEmail.class);
            assertThat(((InternalEmail) restored).isExactEml()).isTrue();
            assertThat(MAIL.converter().fromEmail(restored).toEmlBytes()).isEqualTo(bytes);
            assertThat(restored.getDeliveryEnvelope()).isEqualTo(original.getDeliveryEnvelope());
        }
    }

    @Test
    void requiredArchivesAndNotificationSurviveSerializationAndAnotherWorker() throws Exception {
        final Email required = requiredTemplate();
        final Email restored = roundTrip(required);
        assertThat(restored.isDeliveryStatusNotificationRequired()).isTrue();
        assertThat(((InternalEmail) restored).getEnvelopeOnlyBcc()).containsExactly("archive@example.org");
        ((InternalEmail) restored).verifyDefaultsAndOverridesApplied();
        final Email redirected = MAIL.emailBuilder().copying(restored).from("sender@example.org").to("recipient@example.org")
                .withPlainText("body").withOverrideReceivers(MAIL.recipientBuilder().to("delivery@example.org")).buildEmail();
        try (Mailer worker = MAIL.mailerBuilder().withTransportModeLoggingOnly(true).buildMailer()) {
            final var rehearsed = worker.rehearse(redirected);
            assertThat(rehearsed.getEnvelopeRecipients()).containsExactly("delivery@example.org", "archive@example.org");
            assertThat(rehearsed.getDeliveryEnvelope().isDeliveryStatusNotificationRequired()).isTrue();
            assertThat(new String(rehearsed.getEmlBytes(), StandardCharsets.US_ASCII)).doesNotContain("Bcc:", "archive@example.org");
        }
    }

    @Test
    void confidentialStateAndPublicSubjectSurviveSerialization() throws Exception {
        final InternalEmail original = confidentialDraft();
        final InternalEmail restored = roundTrip(original);
        assertThat(restored.getConfidentialContentState()).isEqualTo(original.getConfidentialContentState());
        assertThat(restored.getPublicSubject()).isEqualTo("Public subject");
        assertThatThrownBy(() -> MAIL.converter().fromEmail(restored).toEmlBytes()).hasMessageContaining("confidential");
        assertThat(MAIL.converter().fromEmail(restored).allowUnencryptedContent().toEmlBytes()).isNotEmpty();
    }

    @Test
    void supportedConstructionPathsRetainTheirRuntimeClassAfterRestoration() throws Exception {
        final Email original = draft();
        final Email received = MAIL.converter().fromEml(EXACT).toEmail();
        try (Mailer mailer = MAIL.mailerBuilder().withTransportModeLoggingOnly(true).buildMailer()) {
            for (Email email : List.of(original, received, exact(EXACT), requiredTemplate(),
                    MAIL.emailBuilder().copying(original).buildEmail(),
                    mailer.getEmailGovernance().produceEmailApplyingDefaultsAndOverrides(original))) {
                assertThat(email.getClass()).isEqualTo(InternalEmail.class);
                assertThat(roundTrip(email).getClass()).isEqualTo(email.getClass());
            }
        }
    }

    static Email draft() {
        return MAIL.emailBuilder().startingBlank().from("sender@example.org").to("recipient@example.org")
                .withSubject("graph").withPlainText("body").fixingMessageId(null).buildEmail();
    }

    static Email exact(byte[] bytes) {
        return MAIL.emailBuilder().startingFromExactEml(bytes).withEnvelopeSender("bounce@example.org")
                .withEnvelopeRecipients("recipient@example.org").buildEmail();
    }

    static Email requiredTemplate() {
        return SimpleJavaMail.withConfig(ConfigLoader.builder().withMap(Map.of(
                "simplejavamail.locked.defaults.bcc.address", "archive@example.org",
                "simplejavamail.locked.defaults.delivery.status.notification.notify", "FAILURE")).load())
                .emailBuilder().startingBlank().buildEmailCompletedWithDefaultsAndOverrides();
    }

    static InternalEmail confidentialDraft() {
        final InternalEmailPopulatingBuilder builder = (InternalEmailPopulatingBuilder) MAIL.emailBuilder().startingBlank()
                .from("sender@example.org").to("recipient@example.org").withPlainText("confidential body");
        builder.retainConfidentialContentState(ConfidentialContentState.requiring(Set.of(ConfidentialContentState.Component.PLAIN_TEXT), false));
        builder.retainPublicSubject("Public subject");
        return (InternalEmail) builder.buildEmail();
    }

    static Object retainedOriginal(Email email) throws Exception {
        final Field field = InternalEmail.class.getDeclaredField("userProvidedEmail");
        field.setAccessible(true);
        return field.get(email);
    }

    static byte[] resource(String path) throws Exception {
        try (InputStream input = EmailSerializationSnapshotTest.class.getResourceAsStream(path)) {
            if (input == null) throw new AssertionError("Missing fixture " + path);
            return input.readAllBytes();
        }
    }

    @SuppressWarnings("unchecked")
    private static <T> T roundTrip(T value) throws Exception {
        final ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        try (ObjectOutputStream output = new ObjectOutputStream(bytes)) { output.writeObject(value); }
        try (ObjectInputStream input = new ObjectInputStream(new ByteArrayInputStream(bytes.toByteArray()))) {
            return (T) input.readObject();
        }
    }

    private static final class ContentCapture {
        private final CountDownLatch reading = new CountDownLatch(1);
        private final CountDownLatch release = new CountDownLatch(1);
        private Thread serializer;

        private void awaitReleaseInSerializer() throws IOException {
            if (Thread.currentThread() == serializer) {
                reading.countDown();
                try {
                    if (!release.await(25, TimeUnit.SECONDS)) {
                        throw new IOException("Content capture never released");
                    }
                } catch (InterruptedException interrupted) {
                    Thread.currentThread().interrupt();
                    throw new IOException(interrupted);
                }
            }
        }
    }

    private static final class BlockingSource implements DataSource {
        private static final byte[] BYTES = "borrowed attachment".getBytes(StandardCharsets.UTF_8);
        private final ContentCapture capture;

        private BlockingSource(final ContentCapture capture) {
            this.capture = capture;
        }

        @Override public InputStream getInputStream() throws IOException {
            capture.awaitReleaseInSerializer();
            return new ByteArrayInputStream(BYTES);
        }
        @Override public OutputStream getOutputStream() throws IOException { throw new IOException("read-only test input"); }
        @Override public String getContentType() { return "text/plain"; }
        @Override public String getName() { return "data.txt"; }
    }
}
