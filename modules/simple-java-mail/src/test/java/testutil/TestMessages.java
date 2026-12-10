package testutil;

import jakarta.mail.util.ByteArrayDataSource;
import org.simplejavamail.api.SimpleJavaMail;
import org.simplejavamail.api.email.CalendarMethod;
import org.simplejavamail.api.email.Email;
import org.simplejavamail.api.email.EmailPopulatingBuilder;
import org.simplejavamail.api.email.config.DkimConfig;
import org.simplejavamail.converter.EmailConverter;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;

import static java.nio.charset.StandardCharsets.UTF_8;

/** Named test messages. Each call creates a fresh draft or email. Binary fixtures load on first use. */
public final class TestMessages {
	public static final String CANCELLATION_TEXT = "The planning meeting has been cancelled.";
	public static final String CANCELLATION_HTML = "<p>Planning cancelled</p><img src='cid:organizer'><img src='cid:host'>"
			+ "<img src='/test-dynamicembedded-image/br2049.jpg'>";
	public static final String CANCELLATION_CALENDAR = "BEGIN:VCALENDAR\r\nVERSION:2.0\r\nPRODID:-//Planning//EN\r\nMETHOD:CANCEL\r\n"
			+ "BEGIN:VEVENT\r\nUID:planning@example.test\r\nDTSTAMP:20261001T090000Z\r\nDTSTART:20261002T100000Z\r\n"
			+ "SEQUENCE:2\r\nSUMMARY:Planning\r\nEND:VEVENT\r\nEND:VCALENDAR";

	private TestMessages() { }

	public static EmailPopulatingBuilder releaseStatusUpdate(final SimpleJavaMail mail) {
		return mail.emailBuilder().startingBlank()
				.from("Build service", "build@example.test").to("Release team", "releases@example.test")
				.withSubject("Build 42 passed").withPlainText("All release checks passed.\r\n");
	}

	/** The two agenda filenames and two inline CIDs deliberately identify separate occurrences of the same bytes. */
	public static EmailPopulatingBuilder meetingCancellation(final SimpleJavaMail mail) {
		final ByteArrayDataSource agenda = new ByteArrayDataSource("Budget review\r\nNext release".getBytes(UTF_8), "text/plain");
		agenda.setName("source-agenda.txt");
		final ByteArrayDataSource badge = new ByteArrayDataSource(meetingBadge(), "image/png");
		badge.setName("organizer-badge.png");
		return mail.emailBuilder().startingBlank()
				.from("Planning", "planning@example.test").to("Attendee", "attendee@example.test")
				.withSubject("Planning cancelled").withPlainText(CANCELLATION_TEXT).withHTMLText(CANCELLATION_HTML)
				.withCalendarText(CalendarMethod.CANCEL, CANCELLATION_CALENDAR)
				.withAttachment("agenda.txt", agenda)
				.withAttachment("venue.txt", "Room 2".getBytes(UTF_8), "text/plain")
				.withAttachment("agenda-copy", agenda)
				.withEmbeddedImage("organizer", meetingBadge(), "image/png")
				.withEmbeddedImage("host", badge);
	}

	public static byte[] meetingBadge() {
		return Badge.BYTES.clone();
	}

	public static Email noticeWithInvalidDkimKey(final SimpleJavaMail mail) {
		return mail.emailBuilder().startingBlank().from("notices@example.org").to("archive@example.org")
				.withSubject("Archive notice").withPlainText("Archive copy requested.")
				.signWithDomainKey(DkimConfig.builder().dkimSigningDomain("example.org")
						.dkimSelector("notices").dkimPrivateKeyData("invalid signing key").build())
				.buildEmail();
	}

	public static EmailPopulatingBuilder archivedOutlookMeeting() {
		return EmailConverter.outlookMsgToEmailBuilderWithOutlookData(new ByteArrayInputStream(OutlookMeeting.BYTES)).getEmailBuilder();
	}

	private static final class Badge {
		private static final byte[] BYTES = readResource("/test-dynamicembedded-image/excellent.png");
	}

	private static final class OutlookMeeting {
		private static final byte[] BYTES = readResource("/test-messages/HTML mail with replyto and attachment and embedded image.msg");
	}

	private static byte[] readResource(final String name) {
		try (InputStream input = TestMessages.class.getResourceAsStream(name)) {
			if (input == null) {
				throw new IllegalStateException("Missing test resource " + name);
			}
			return input.readAllBytes();
		} catch (IOException failure) {
			throw new UncheckedIOException("Cannot read test resource " + name, failure);
		}
	}
}
