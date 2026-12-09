package org.simplejavamail.converter;

import jakarta.activation.DataContentHandler;
import jakarta.activation.DataHandler;
import jakarta.activation.DataSource;
import jakarta.activation.MailcapCommandMap;
import jakarta.mail.Message.RecipientType;
import jakarta.mail.Session;
import jakarta.mail.internet.MimeBodyPart;
import jakarta.mail.internet.MimeMessage;
import jakarta.mail.internet.MimeMultipart;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.MockedStatic;
import org.mockito.Mockito;
import org.simplejavamail.api.SimpleJavaMail;
import org.simplejavamail.api.email.Email;
import org.simplejavamail.api.email.EmailProblem;
import org.simplejavamail.api.email.EmailSourceContent;
import org.simplejavamail.api.email.EmailSourcePart;
import org.simplejavamail.config.ConfigLoader;
import org.simplejavamail.internal.moduleloader.ModuleLoader;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.Charset;
import java.util.Properties;
import java.util.stream.Stream;

import static java.nio.charset.StandardCharsets.ISO_8859_1;
import static java.nio.charset.StandardCharsets.UTF_8;
import static org.assertj.core.api.Assertions.assertThat;

class TextBodyStreamImportTest {
    private static final String BODY = "R\u00e9union au caf\u00e9";
    private final SimpleJavaMail mail = SimpleJavaMail.withConfig(ConfigLoader.builder().load());

    @ParameterizedTest
    @MethodSource("bodySources")
    void decodesProviderStreamsThroughPublicImportRoutes(final String type, final boolean fluent,
            final boolean nested, final Charset charset) throws Exception {
        final BodySource source = new BodySource(BODY.getBytes(charset), type, charset.name());
        try (MockedStatic<ModuleLoader> ignored = Mockito.mockStatic(ModuleLoader.class)) {
            final Email imported = convert(message(source, nested), fluent);
            assertThat(body(imported, type)).isEqualTo(BODY);
        }
        assertThat(source.opened).isEqualTo(1);
        assertThat(source.closed).isEqualTo(1);
    }

    private static Stream<Arguments> bodySources() {
        // Exercise both charsets and placements through the shared reader, with a static route check for each placement.
        return Stream.of("text/plain", "text/html").flatMap(type -> Stream.of(false, true).flatMap(nested -> Stream.of(
                Arguments.of(type, true, nested, UTF_8),
                Arguments.of(type, true, nested, ISO_8859_1),
                Arguments.of(type, false, nested, nested ? ISO_8859_1 : UTF_8))));
    }

    @ParameterizedTest
    @ValueSource(strings = {"text/plain", "text/html"})
    void absentCharsetMatchesTheOrdinaryTextHandlersEffectiveDefault(final String type) throws Exception {
        final byte[] bytes = BODY.getBytes(ISO_8859_1);
        final BodySource source = new BodySource(bytes, type, null);
        try (MockedStatic<ModuleLoader> ignored = Mockito.mockStatic(ModuleLoader.class)) {
            assertThat(body(convert(message(source, false), true), type)).isEqualTo(BODY);
        }
        assertThat(source.closed).isEqualTo(source.opened).isEqualTo(1);
    }

    @ParameterizedTest
    @MethodSource("mimeAliases")
    void declaredMimeCharsetAliasesRetainOrdinaryHandlerInterpretation(final String type, final String charset) throws Exception {
        final BodySource source = new BodySource(BODY.getBytes(ISO_8859_1), type, charset);
        try (MockedStatic<ModuleLoader> ignored = Mockito.mockStatic(ModuleLoader.class)) {
            assertThat(body(convert(message(source, false), true), type)).isEqualTo(BODY);
        }
        assertThat(source.closed).isEqualTo(source.opened).isEqualTo(1);
    }

    // Both text types share the provider stream decoder and its Jakarta Mail charset aliases.
    private static Stream<Arguments> mimeAliases() {
        return Stream.of(Arguments.of("text/plain", "us-ascii"), Arguments.of("text/html", "x-us-ascii"));
    }

    @ParameterizedTest
    @ValueSource(strings = {"text/plain", "text/html"})
    void emptyBodyStreamsRemainPresentAsEmptyText(final String type) throws Exception {
        final BodySource source = new BodySource(new byte[0], type, "UTF-8");
        try (MockedStatic<ModuleLoader> ignored = Mockito.mockStatic(ModuleLoader.class)) {
            assertThat(body(convert(message(source, false), true), type)).isEmpty();
        }
        assertThat(source.closed).isEqualTo(source.opened).isEqualTo(1);
    }

    @ParameterizedTest
    @MethodSource("invalidCharsets")
    void invalidCharsetRetainsTheAlreadyAcquiredBodyAndClosesItsStream(final String type, final String charset) throws Exception {
        final BodySource source = new BodySource(BODY.getBytes(UTF_8), type, charset);
        try (MockedStatic<ModuleLoader> ignored = Mockito.mockStatic(ModuleLoader.class)) {
            final MimeMessage incoming = message(source, false);
            final Email imported = convert(incoming, true);
            assertThat(body(imported, type)).isNull();
            assertThat(imported.getProblems()).singleElement().satisfies(problem -> {
                assertThat(problem.getCode()).isEqualTo(EmailProblem.Code.VALUE_NOT_DECODED);
                assertThat(problem.getMessage()).contains("UnsupportedEncodingException");
            });
            assertThat(retainedContent(imported).readAllBytes()).isEqualTo(BODY.getBytes(UTF_8));
            assertThat(retainedContent(imported).isFullyCaptured()).isTrue();
        }
        assertThat(source.opened).isEqualTo(1);
        assertThat(source.closed).isEqualTo(1);
    }

    private static Stream<Arguments> invalidCharsets() {
        return Stream.of(
                Arguments.of("text/plain", "X-NO-SUCH-CHARSET"),
                Arguments.of("text/plain", "invalid charset"),
                Arguments.of("text/plain", ""),
                Arguments.of("text/html", "X-NO-SUCH-CHARSET"));
    }

    @ParameterizedTest
    @ValueSource(strings = {"text/plain", "text/html"})
    void readFailureKeepsItsCauseAndSuppressedCloseFailure(final String type) throws Exception {
        final BodySource source = new BodySource(BODY.getBytes(UTF_8), type, "UTF-8");
        source.readFailure = new IOException("body read failed");
        source.closeFailure = new IOException("body close failed");
        try (MockedStatic<ModuleLoader> ignored = Mockito.mockStatic(ModuleLoader.class)) {
            final MimeMessage incoming = message(source, false);
            final Email imported = convert(incoming, false);
            assertThat(body(imported, type)).isNull();
            assertThat(imported.getProblems()).singleElement().satisfies(problem -> {
                assertThat(problem.getCode()).isEqualTo(EmailProblem.Code.CONTENT_READ_FAILED);
                assertThat(problem.getMessage()).contains("body read failed", "body close failed");
            });
            assertThat(source.readFailure.getSuppressed()).containsExactly(source.closeFailure);
            assertThat(retainedContent(imported).isFullyCaptured()).isFalse();
        }
        assertThat(source.closed).isEqualTo(1);
    }

    @Test
    void successfulReadStillReportsAClosingFailure() throws Exception {
        final BodySource source = new BodySource(BODY.getBytes(UTF_8), "text/plain", "UTF-8");
        source.closeFailure = new IOException("cannot close body");
        try (MockedStatic<ModuleLoader> ignored = Mockito.mockStatic(ModuleLoader.class)) {
            final MimeMessage incoming = message(source, false);
            final Email imported = convert(incoming, true);
            assertThat(imported.getPlainText()).isEqualTo(BODY);
            assertThat(imported.getProblems()).singleElement().satisfies(problem -> {
                assertThat(problem.getCode()).isEqualTo(EmailProblem.Code.RESOURCE_CLOSE_FAILED);
                assertThat(problem.getMessage()).contains("cannot close body");
            });
            assertThat(retainedContent(imported)).isNull();
        }
        assertThat(source.closed).isEqualTo(1);
    }

    @Test
    void invalidCharsetKeepsAClosingFailureSuppressed() throws Exception {
        final BodySource source = new BodySource(BODY.getBytes(UTF_8), "text/html", "X-NO-SUCH-CHARSET");
        source.closeFailure = new IOException("cannot close rejected body");
        try (MockedStatic<ModuleLoader> ignored = Mockito.mockStatic(ModuleLoader.class)) {
            final MimeMessage incoming = message(source, false);
            final Email imported = convert(incoming, true);
            assertThat(imported.getHTMLText()).isNull();
            assertThat(imported.getProblems()).singleElement().satisfies(problem -> {
                assertThat(problem.getCode()).isEqualTo(EmailProblem.Code.VALUE_NOT_DECODED);
                assertThat(problem.getMessage()).contains("X-NO-SUCH-CHARSET", "cannot close rejected body");
            });
            assertThat(retainedContent(imported).readAllBytes()).isEqualTo(BODY.getBytes(UTF_8));
        }
        assertThat(source.closed).isEqualTo(1);
    }

    @ParameterizedTest
    @ValueSource(strings = {"text/plain", "text/html"})
    void alreadyDecodedStringsDoNotAcquireNewCharsetValidation(final String type) throws Exception {
        final MimeMessage incoming = new MimeMessage(Session.getInstance(new Properties()));
        incoming.setDataHandler(new DataHandler(BODY, type));
        incoming.setHeader("Content-Type", type + "; charset=X-NO-SUCH-CHARSET");
        try (MockedStatic<ModuleLoader> ignored = Mockito.mockStatic(ModuleLoader.class)) {
            assertThat(body(convert(incoming, true), type)).isEqualTo(BODY);
        }
    }

    @Test
    void normalHandlerAndOptionalProtectionInspectionRetainReadableText() throws Exception {
        final BodySource normal = new BodySource(BODY.getBytes(UTF_8), "text/plain", "UTF-8");
        final MimeMessage incoming = message(normal, false);
        incoming.getDataHandler().setCommandMap(null);
        assertThat(convert(incoming, true).getPlainText()).isEqualTo(BODY);
        assertThat(normal.closed).isEqualTo(normal.opened);

        final BodySource fallback = new BodySource(BODY.getBytes(UTF_8), "text/plain", "UTF-8");
        assertThat(convert(message(fallback, false), true).getPlainText()).isEqualTo(BODY);
        assertThat(fallback.closed).isEqualTo(fallback.opened);
    }

    @Test
    void lazyAttachmentsRemainUnreadWhileTheirBodyStreamIsConsumed() throws Exception {
        final BodySource source = new BodySource(BODY.getBytes(UTF_8), "text/plain", "UTF-8");
        final BodySource attachment = new BodySource(new byte[] {1, 2, 3}, "application/octet-stream", null);
        final MimeMessage incoming = message(source, true);
        final MimeBodyPart part = new MimeBodyPart();
        part.setDataHandler(new DataHandler(attachment));
        part.setHeader("Content-Type", attachment.getContentType());
        part.setDisposition("attachment");
        part.setFileName("data.bin");
        ((MimeMultipart) incoming.getContent()).addBodyPart(part);
        try (MockedStatic<ModuleLoader> ignored = Mockito.mockStatic(ModuleLoader.class)) {
            final Email imported = mail.converter().fromMimeMessage(incoming).withFetchAttachmentData(false).toEmail();
            assertThat(imported.getPlainText()).isEqualTo(BODY);
            assertThat(attachment.opened).isZero();
            assertThat(imported.getAttachments().get(0).readAllBytes()).containsExactly(1, 2, 3);
        }
        assertThat(source.closed).isEqualTo(1);
        assertThat(attachment.closed).isEqualTo(attachment.opened).isEqualTo(1);
    }

    @Test
    void fluentEmlImportLeavesTheApplicationsTopLevelStreamOpen() {
        final byte[] eml = ("From: sender@example.org\r\nTo: reader@example.org\r\nContent-Type: text/plain; charset=UTF-8\r\n\r\nReadable body").getBytes(UTF_8);
        final int[] closed = {0};
        final InputStream input = new ByteArrayInputStream(eml) {
            @Override public void close() { closed[0]++; }
        };
        assertThat(mail.converter().fromEml(input).toEmail().getPlainText()).isEqualTo("Readable body");
        assertThat(closed[0]).isZero();
    }

    private Email convert(final MimeMessage incoming, final boolean fluent) {
        return fluent ? mail.converter().fromMimeMessage(incoming).toEmail() : EmailConverter.mimeMessageToEmail(incoming);
    }

    private static String body(final Email email, final String type) {
        return "text/html".equals(type) ? email.getHTMLText() : email.getPlainText();
    }

    private static EmailSourceContent retainedContent(final Email email) {
        return ((EmailSourcePart) email.getProblems().get(0).getSources().get(0)).getContent();
    }

    private static MimeMessage message(final BodySource source, final boolean nested) throws Exception {
        final DataHandler content = new DataHandler(source);
        content.setCommandMap(new MailcapCommandMap() {
            @Override public DataContentHandler createDataContentHandler(final String type) { return null; }
        });
        final MimeMessage incoming = new MimeMessage(Session.getInstance(new Properties()));
        incoming.setFrom("sender@example.org");
        incoming.setRecipients(RecipientType.TO, "reader@example.org");
        if (nested) {
            final MimeBodyPart body = new MimeBodyPart();
            body.setDataHandler(content);
            body.setHeader("Content-Type", source.getContentType());
            final MimeMultipart alternatives = new MimeMultipart("alternative");
            alternatives.addBodyPart(body);
            incoming.setContent(alternatives);
            incoming.setHeader("Content-Type", alternatives.getContentType());
        } else {
            incoming.setDataHandler(content);
            incoming.setHeader("Content-Type", source.getContentType());
        }
        return incoming;
    }

    private static final class BodySource implements DataSource {
        private final byte[] bytes;
        private final String type;
        private final String charset;
        private IOException readFailure;
        private IOException closeFailure;
        private int opened;
        private int closed;

        private BodySource(final byte[] bytes, final String type, final String charset) {
            this.bytes = bytes;
            this.type = type;
            this.charset = charset;
        }

        @Override public InputStream getInputStream() {
            opened++;
            final ByteArrayInputStream data = new ByteArrayInputStream(bytes);
            return new InputStream() {
                @Override public int read() throws IOException {
                    if (readFailure != null) throw readFailure;
                    return data.read();
                }
                @Override public int read(final byte[] buffer, final int offset, final int length) throws IOException {
                    if (readFailure != null) throw readFailure;
                    return data.read(buffer, offset, length);
                }
                @Override public void close() throws IOException {
                    closed++;
                    if (closeFailure != null) throw closeFailure;
                }
            };
        }
        @Override public OutputStream getOutputStream() { throw new UnsupportedOperationException(); }
        @Override public String getContentType() { return type + (charset == null ? "" : "; charset=\"" + charset + "\""); }
        @Override public String getName() { return "body"; }
    }
}
