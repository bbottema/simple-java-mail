package org.simplejavamail.integration;

import jakarta.mail.MessagingException;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.simplejavamail.MailException;
import org.simplejavamail.api.SimpleJavaMail;
import org.simplejavamail.api.email.Email;
import org.simplejavamail.api.email.Recipient;
import org.simplejavamail.api.email.config.SmtpDeliveryOptions;
import org.simplejavamail.api.integration.MailIntegration;
import org.simplejavamail.api.integration.MailJobPreparationException;
import org.simplejavamail.api.integration.MailJobPreparer;
import org.simplejavamail.api.mailer.MailFailureKind;
import org.simplejavamail.api.mailer.MailSubmissionException;
import org.simplejavamail.api.mailer.MailSubmissionReceipt;
import org.simplejavamail.api.mailer.Mailer;
import testutil.ConfigLoaderTestHelper;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CompletableFuture;

import static java.nio.charset.StandardCharsets.US_ASCII;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowable;
import static org.mockito.ArgumentMatchers.same;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.verifyNoMoreInteractions;
import static org.mockito.Mockito.when;

class MailIntegrationTest {

	private static final byte[] EML = ("From: author@example.test\r\nTo: buyer@example.test\r\n"
			+ "Subject: Invoice\r\nContent-Type: text/plain; charset=us-ascii\r\n\r\nOriginal body\r\n").getBytes(US_ASCII);

	private final SimpleJavaMail mail = SimpleJavaMail.withConfig(ConfigLoaderTestHelper.emptyConfig());
	private final MailIntegration integration = mail.integration();
	private final Mailer mailer = mock(Mailer.class);
	private final Mailer.Sync sender = mock(Mailer.Sync.class);
	private final MailSubmissionReceipt receipt = mock(MailSubmissionReceipt.class);
	private final Email email = mail.emailBuilder().startingBlank().withSubject("Saved invoice").buildEmail();

	@BeforeEach
	void supplyMailerView() {
		when(mailer.sync()).thenReturn(sender);
	}

	@Test
	void preparingAJobLeavesSubmissionToTheCaller() {
		final List<String> claims = new ArrayList<>();
		final MailJobPreparer<String> composer = integration.preparer(job -> {
			claims.add(job);
			return email;
		});
		assertThat(claims).isEmpty();
		assertThat(composer.prepare("invoice-42")).isSameAs(email);
		assertThat(claims).containsExactly("invoice-42");
		final MailJobPreparer<String> imported = integration.preparerForEditableEml(job -> EML);
		final MailJobPreparer<String> edited = integration.preparerForEditableEml(job -> EML,
				(job, draft) -> draft.withSubject(draft.getSubject() + " " + job));
		assertThat(edited.prepare("42").getSubject()).isEqualTo("Invoice 42");
		assertThat(edited.prepare("43").getSubject()).isEqualTo("Invoice 43");
		assertThat(imported.prepare("42").getSubject()).isEqualTo("Invoice");
		verifyNoInteractions(mailer, sender);
	}

	@Test
	void exactPreparationKeepsTheMessageAndBuildsAFreshEnvelopePerJob() {
		final MailJobPreparer<String> exact = integration.preparerForExactEml(job -> EML,
				(address, envelope) -> envelope.withEnvelopeRecipients(address));
		assertThat(exact.prepare("first@example.test").getOverrideReceivers())
				.extracting(Recipient::getAddress).containsExactly("first@example.test");
		final Email second = exact.prepare("second@example.test");
		assertThat(second.getOverrideReceivers()).extracting(Recipient::getAddress).containsExactly("second@example.test");
		assertThat(mail.converter().fromEmail(second).toEmlBytes()).isEqualTo(EML);
		verifyNoInteractions(mailer, sender);
	}

	@Test
	void aWorkerPreservesAnExistingPreparationFailureAndItsOriginalCause() {
		final var failure = new IllegalArgumentException("Invoice is missing");
		final var rejection = new MailJobPreparationException(failure);
		final MailJobPreparer<String> prepare = integration.preparer(job -> { throw rejection; });
		assertThat(catchThrowable(() -> integration.worker(mailer, prepare::prepare).send("42"))).isSameAs(rejection);
		assertThat(catchThrowable(() -> integration.preparerForEditableEml(job -> { throw failure; }).prepare(42)))
				.isInstanceOf(MailJobPreparationException.class).hasCause(failure);
		verifyNoInteractions(mailer, sender);
	}

	@Test
	void usesTheSuppliedMailerAndReturnsItsReceiptForBothComposedAndDeferredEmail() {
		when(sender.sendMail(email)).thenReturn(receipt);
		assertThat(integration.worker(mailer).send(email)).isSameAs(receipt);
		assertThat(integration.worker(mailer, (String job) -> {
			assertThat(job).isEqualTo("invoice-42");
			return email;
		}).send("invoice-42")).isSameAs(receipt);
		verify(sender, times(2)).sendMail(same(email));
		verify(mailer, times(2)).sync();
		verifyNoMoreInteractions(mailer, sender);
	}

	@Test
	void editsAnImportedEmlBeforeInvokingTheMailer() {
		final var worker = integration.editableEmlWorker(mailer, (byte[] bytes) -> bytes,
				(bytes, draft) -> draft.withPlainText(draft.getPlainText().trim() + "\r\nLocal footer"));
		worker.send(EML);
		final var submitted = ArgumentCaptor.forClass(Email.class);
		verify(sender).sendMail(submitted.capture());
		assertThat(submitted.getValue().getPlainText()).isEqualTo("Original body\r\nLocal footer");
		assertThat(submitted.getValue().getSubject()).isEqualTo("Invoice");
	}

	@Test
	void exactInputUsesTheExplicitRecipientsSenderAndDeliveryOptions() {
		final var options = SmtpDeliveryOptions.builder().withSendingToAcceptedRecipients(true).build();
		final var worker = integration.exactEmlWorker(mailer, (byte[] bytes) -> bytes,
				(bytes, envelope) -> envelope.withEnvelopeSender("billing@example.test")
						.withEnvelopeRecipients("buyer@example.test", "archive@example.test")
						.withSmtpDeliveryOptions(options));
		worker.send(EML);
		final var submitted = ArgumentCaptor.forClass(Email.class);
		verify(sender).sendMail(submitted.capture());
		assertThat(submitted.getValue().getOverrideReceivers()).extracting(Recipient::getAddress)
				.containsExactly("buyer@example.test", "archive@example.test");
		assertThat(submitted.getValue().getBounceToRecipient().getAddress()).isEqualTo("billing@example.test");
		assertThat(submitted.getValue().getSendingToAcceptedRecipients()).isTrue();
		assertThat(mail.converter().fromEmail(submitted.getValue()).toEmlBytes()).isEqualTo(EML);
	}

	@Test
	void preparationFailuresAreDistinguishableAndNeverInvokeTheMailer() {
		final RuntimeException failure = new IllegalStateException("Order record is missing");
		assertThat(catchThrowable(() -> integration.worker(mailer, job -> { throw failure; }).send("invoice-42")))
				.isInstanceOfSatisfying(MailJobPreparationException.class, rejected -> assertThat(rejected.getCause()).isSameAs(failure));
		assertThat(catchThrowable(() -> integration.worker(mailer, job -> null).send("invoice-42")))
				.isInstanceOf(MailJobPreparationException.class).hasCauseInstanceOf(NullPointerException.class);
		assertThat(catchThrowable(() -> integration.exactEmlWorker(mailer, (byte[] bytes) -> bytes, (bytes, envelope) -> {}).send(EML)))
				.isInstanceOf(MailJobPreparationException.class).hasCauseInstanceOf(IllegalArgumentException.class);
		verifyNoInteractions(mailer, sender);
	}

	@Test
	void preservesTypedCancellationFromPreparationBeforeInvokingTheMailer() {
		final CancellationException cancellation = new CancellationException("Job cancelled");
		assertThat(catchThrowable(() -> integration.worker(mailer, job -> { throw cancellation; }).send("invoice-42"))).isSameAs(cancellation);
		verifyNoInteractions(mailer, sender);
	}

	@Test
	void propagatesTheSameSendFailureAndReceipt() {
		final var failure = new MailSubmissionException("Partial", new MessagingException("Recipient refused"), receipt);
		when(sender.sendMail(email)).thenThrow(failure);
		assertThat(catchThrowable(() -> integration.worker(mailer).send(email))).isSameAs(failure);
		assertThat(failure.getSubmissionReceipt()).containsSame(receipt);
		verify(sender).sendMail(same(email));
		verifyNoMoreInteractions(sender);
	}

	@Test
	void neverAddsAnotherSubmissionWhenSendThrowsAfterAcceptance() {
		final MailException cleanup = new MailException(MailFailureKind.CLEANUP, "Could not release connection", null, receipt) {
			private static final long serialVersionUID = 1L;
		};
		when(sender.sendMail(email)).thenThrow(cleanup);
		assertThat(catchThrowable(() -> integration.worker(mailer).send(email))).isSameAs(cleanup);
		assertThat(cleanup.getSubmissionReceipt()).containsSame(receipt);
		verify(sender).sendMail(same(email));
		verifyNoMoreInteractions(sender);
	}

	@Test
	void gatewayReturnsTheApplicationsValueOrStageAndSupportsVoidSaves() {
		final Object jobId = new Object();
		final CompletableFuture<String> acknowledgement = new CompletableFuture<>();
		final List<Email> saved = new ArrayList<>();
		assertThat(integration.producer(input -> {
			assertThat(input).isSameAs(email);
			return jobId;
		}).enqueue(email)).isSameAs(jobId);
		assertThat(integration.producer(input -> acknowledgement).enqueue(email)).isSameAs(acknowledgement).isNotDone();
		integration.producerForVoidSave(saved::add).enqueue(email);
		assertThat(saved).containsExactly(email);
	}

	@Test
	void gatewayPropagatesSaveFailureAndRejectsNullEmailBeforeSaving() {
		final RuntimeException failure = new IllegalStateException("Storage failed");
		final var producer = integration.producer(input -> { throw failure; });
		assertThat(catchThrowable(() -> producer.enqueue(email))).isSameAs(failure);
		assertThat(catchThrowable(() -> producer.enqueue(null))).isInstanceOf(NullPointerException.class);
	}
}
