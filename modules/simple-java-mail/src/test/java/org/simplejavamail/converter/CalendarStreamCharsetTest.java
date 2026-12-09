package org.simplejavamail.converter;

import jakarta.activation.DataHandler;
import jakarta.activation.DataSource;
import jakarta.mail.Message.RecipientType;
import jakarta.mail.internet.MimeMessage;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.Arguments;
import org.mockito.MockedStatic;
import org.mockito.Mockito;
import org.simplejavamail.api.SimpleJavaMail;
import org.simplejavamail.api.email.CalendarMethod;
import org.simplejavamail.api.email.Email;
import org.simplejavamail.api.email.EmailProblem;
import org.simplejavamail.api.email.EmailSourcePart;
import org.simplejavamail.config.ConfigLoader;
import org.simplejavamail.internal.moduleloader.ModuleLoader;
import org.simplejavamail.internal.util.JakartaMailImplementation;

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

class CalendarStreamCharsetTest {

	private static final String CALENDAR = "BEGIN:VCALENDAR\r\nVERSION:2.0\r\nMETHOD:REQUEST\r\nSUMMARY:R\u00e9union au caf\u00e9\r\nEND:VCALENDAR\r\n";
	private final SimpleJavaMail mail = SimpleJavaMail.withConfig(ConfigLoader.builder().load());

	@ParameterizedTest
	@MethodSource("declaredCharsets")
	void readsTheDeclaredCharsetThroughBothPublicImportRoutes(final ContentPath contentPath, final boolean fluent,
			final Charset charset) throws Exception {
		final CalendarSource source = new CalendarSource(CALENDAR.getBytes(charset), charset.name());
		try (MockedStatic<ModuleLoader> modules = Mockito.mockStatic(ModuleLoader.class)) {
			final Email imported = convert(message(source, contentPath), fluent);
			assertThat(imported.getCalendarText()).isEqualTo(CALENDAR);
			assertThat(imported.getCalendarMethod()).isEqualTo(CalendarMethod.REQUEST);
		}
		assertThat(source.opened).isEqualTo(1);
		assertThat(source.closed).isEqualTo(1);
	}

	private static Stream<Arguments> declaredCharsets() {
		// Exercise both charsets on each content path and successful reads through each public route.
		return Stream.of(
				Arguments.of(ContentPath.LOCAL_HANDLER, false, UTF_8),
				Arguments.of(ContentPath.LOCAL_HANDLER, true, ISO_8859_1),
				Arguments.of(ContentPath.PROVIDER_STREAM, false, ISO_8859_1),
				Arguments.of(ContentPath.PROVIDER_STREAM, true, UTF_8));
	}

	@ParameterizedTest
	@MethodSource("invalidCharsets")
	void reportsUnsupportedAndIllegalDeclarationsWithoutOpeningContent(final ContentPath contentPath,
			final boolean fluent, final String charset) throws Exception {
		final CalendarSource source = new CalendarSource(CALENDAR.getBytes(UTF_8), charset);
		try (MockedStatic<ModuleLoader> modules = Mockito.mockStatic(ModuleLoader.class)) {
			final MimeMessage incoming = message(source, contentPath);
			final Email imported = convert(incoming, fluent);
            assertThat(imported.getCalendarText()).isNull();
            assertThat(imported.getProblems()).singleElement().satisfies(problem -> {
                assertThat(problem.getCode()).isEqualTo(EmailProblem.Code.VALUE_NOT_DECODED);
                assertThat(problem.getMessage()).contains(charset);
			});
		}
		assertThat(source.opened).as("invalid charset declarations must not acquire content streams").isZero();
		assertThat(source.closed).isZero();
	}

	private static Stream<Arguments> invalidCharsets() {
		// Both content paths validate before reading. Keep every failure shape and both import entry points.
		return Stream.of(
				Arguments.of(ContentPath.LOCAL_HANDLER, false, "X-NOT-A-CHARSET"),
				Arguments.of(ContentPath.LOCAL_HANDLER, true, "invalid charset"),
				Arguments.of(ContentPath.PROVIDER_STREAM, false, "X-NOT-A-CHARSET"),
				Arguments.of(ContentPath.PROVIDER_STREAM, true, ""));
	}

	@ParameterizedTest
	@EnumSource(ContentPath.class)
	void retainsEachContentPathsExistingDefaultWhenTheCharsetIsAbsent(final ContentPath contentPath) throws Exception {
		final byte[] bytes = CALENDAR.getBytes(UTF_8);
		final CalendarSource source = new CalendarSource(bytes, null);
		try (MockedStatic<ModuleLoader> modules = Mockito.mockStatic(ModuleLoader.class)) {
			final Email imported = convert(message(source, contentPath), true);
            if (contentPath == ContentPath.PROVIDER_STREAM) {
                assertThat(imported.getCalendarText()).isEqualTo(CALENDAR);
                assertThat(imported.getProblems()).isEmpty();
            } else {
                // The handler's US-ASCII default is unchanged; malformed input is no longer silently replaced.
                assertThat(imported.getCalendarText()).isNull();
                assertThat(imported.getProblems()).singleElement().satisfies(problem -> {
                    assertThat(problem.getCode()).isEqualTo(EmailProblem.Code.VALUE_NOT_DECODED);
                    assertThat(((EmailSourcePart) problem.getSources().get(0)).getContent().readAllBytes()).isEqualTo(bytes);
                });
            }
		}
		assertThat(source.opened).isEqualTo(1);
		assertThat(source.closed).isEqualTo(1);
	}

    @ParameterizedTest @EnumSource(ContentPath.class)
    void asciiCalendarContentRemainsReadableUnderEitherAbsentCharsetDefault(final ContentPath contentPath) throws Exception {
        final String ascii = "BEGIN:VCALENDAR\r\nMETHOD:REQUEST\r\nEND:VCALENDAR\r\n";
        final CalendarSource source = new CalendarSource(ascii.getBytes(UTF_8), null);
        try (MockedStatic<ModuleLoader> modules = Mockito.mockStatic(ModuleLoader.class)) {
            final Email imported = convert(message(source, contentPath), true);
            assertThat(imported.getCalendarText()).isEqualTo(ascii);
            assertThat(imported.getProblems()).isEmpty();
        }
        assertThat(source.opened).isEqualTo(1);
        assertThat(source.closed).isEqualTo(1);
    }

	private Email convert(final MimeMessage incoming, final boolean fluent) {
		return fluent ? mail.converter().fromMimeMessage(incoming).toEmail() : EmailConverter.mimeMessageToEmail(incoming);
	}

	private static MimeMessage message(final CalendarSource source, final ContentPath contentPath) throws Exception {
		final MimeMessage incoming = new MimeMessage(JakartaMailImplementation.createSession(new Properties())) {
			@Override
			public Object getContent() throws IOException, jakarta.mail.MessagingException {
				return contentPath == ContentPath.PROVIDER_STREAM ? source.getInputStream() : super.getContent();
			}
		};
		incoming.setFrom("sender@example.org");
		incoming.setRecipients(RecipientType.TO, "reader@example.org");
		incoming.setDataHandler(new DataHandler(source));
		incoming.setHeader("Content-Type", source.getContentType());
		return incoming;
	}

	private enum ContentPath { LOCAL_HANDLER, PROVIDER_STREAM }

	private static final class CalendarSource implements DataSource {
		private final byte[] bytes;
		private final String charset;
		private int opened;
		private int closed;

		private CalendarSource(final byte[] bytes, final String charset) {
			this.bytes = bytes;
			this.charset = charset;
		}

		@Override
		public InputStream getInputStream() {
			opened++;
			return new ByteArrayInputStream(bytes) {
				@Override public void close() { closed++; }
			};
		}

		@Override public OutputStream getOutputStream() { throw new UnsupportedOperationException(); }
		@Override public String getContentType() {
			return "text/calendar; method=REQUEST" + (charset == null ? "" : "; charset=\"" + charset + "\"");
		}
		@Override public String getName() { return "calendar.ics"; }
	}
}
