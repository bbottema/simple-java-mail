package org.simplejavamail.api.integration;

import org.jetbrains.annotations.NotNull;
import org.simplejavamail.api.converter.ConfiguredEmailConverter;
import org.simplejavamail.api.email.Email;
import org.simplejavamail.api.email.EmailPopulatingBuilder;
import org.simplejavamail.api.email.EmailStartingBuilder;
import org.simplejavamail.api.email.ExactEmailBuilder;
import org.simplejavamail.api.mailer.Mailer;

import java.util.function.BiConsumer;
import java.util.function.Consumer;
import java.util.function.Function;

/**
 * Binds application code to mail operations. A producer hands a composed email to your save function. A worker sends a payload from your queue
 * or messaging flow through the Mailer you supply. Obtain these bindings from your configured factory with {@code mail.integration()}.
 * When sharing a producer or worker among threads, supply callbacks that can run concurrently.
 */
public interface MailIntegration {

	/**
	 * Sends a job whose payload is already an {@link Email} through the supplied Mailer. Use a compatible Java deployment when restoring a saved Email.
	 *
	 * @param mailer The application-owned Mailer used for submission.
	 * @return A worker that sends the supplied Email directly.
	 * @see #worker(Mailer, Function)
	 */
	@NotNull MailJobWorker<Email> worker(@NotNull Mailer mailer);

	/**
	 * Creates a worker that composes and sends an email from an application job. For example, a job can carry an order number and the revision
	 * of the confirmation to render. The worker calls the composer once, then submits the completed Email using the supplied Mailer.
	 *
	 * @param <T> The application's job type.
	 * @param mailer The application-owned Mailer used for each submission.
	 * @param composer Obtains the complete Email from a claimed job. Composition runs on the thread calling the worker.
	 * @return A worker with the supplied composer and Mailer.
	 * @see MailJobWorker#send(Object)
	 */
	@NotNull <T> MailJobWorker<T> worker(@NotNull Mailer mailer, @NotNull Function<? super T, ? extends Email> composer);

	/**
	 * Imports EML as editable content, then sends it through the supplied Mailer. The resulting Email goes through normal send preparation.
	 *
	 * @param <T> The application's job type.
	 * @param mailer The application-owned Mailer used for submission.
	 * @param eml Reads the EML bytes from the claimed job.
	 * @return A worker that imports and sends the EML as a composed Email.
	 * @see #editableEmlWorker(Mailer, Function, BiConsumer)
	 */
	@NotNull <T> MailJobWorker<T> editableEmlWorker(@NotNull Mailer mailer, @NotNull Function<? super T, byte[]> eml);

	/**
	 * Imports EML and lets the application edit the resulting Email builder before submission. For example, the worker can add a localized footer.
	 * It uses this factory's configured converter and the supplied Mailer's ordinary preparation. Send finalized, signed bytes with
	 * {@link #exactEmlWorker(Mailer, Function, BiConsumer)} when those bytes must be preserved.
	 *
	 * @param <T> The application's job type.
	 * @param mailer The application-owned Mailer used for submission.
	 * @param eml Reads the EML bytes from the claimed job.
	 * @param edit Edits the fresh Email builder for this job. The worker builds the Email after the callback returns.
	 * @return A worker that imports, edits and sends the EML as a composed Email.
	 * @see ConfiguredEmailConverter#fromEml(byte[])
	 */
	@NotNull <T> MailJobWorker<T> editableEmlWorker(@NotNull Mailer mailer, @NotNull Function<? super T, byte[]> eml,
			@NotNull BiConsumer<? super T, ? super EmailPopulatingBuilder> edit);

	/**
	 * Submits finalized EML with a delivery envelope supplied by the application. For example, a job can send a signed invoice to its customer
	 * and a hidden archive mailbox while preserving every supplied message byte. Set at least one recipient on the exact builder for each job.
	 * Add an envelope sender or delivery options there when needed. The Mailer applies its existing exact-email rules, including applicable locks.
	 *
	 * @param <T> The application's job type.
	 * @param mailer The application-owned Mailer used for submission.
	 * @param eml Reads the finalized, outbound-safe EML bytes from the claimed job.
	 * @param envelope Supplies explicit SMTP recipients and any optional envelope settings on the fresh exact Email builder.
	 * @return A worker that sends the exact EML and its explicitly configured envelope.
	 * @see EmailStartingBuilder#startingFromExactEml(byte[])
	 * @see ExactEmailBuilder#withEnvelopeRecipients(String...)
	 */
	@NotNull <T> MailJobWorker<T> exactEmlWorker(@NotNull Mailer mailer, @NotNull Function<? super T, byte[]> eml,
			@NotNull BiConsumer<? super T, ? super ExactEmailBuilder> envelope);

	/**
	 * Binds a composed-email producer to the application's save function. The producer passes the same Email instance to that function and returns its result
	 * directly. The function can return a job ID or its own acknowledgement stage. The application's queue or transaction determines when the job is durable.
	 *
	 * @param <T> The result supplied by the save function.
	 * @param save The application callback that packages or saves the Email.
	 * @return A producer that forwards the save function's result.
	 * @see #producerForVoidSave(Consumer)
	 */
	@NotNull <T> MailJobProducer<T> producer(@NotNull Function<? super Email, ? extends T> save);

	/**
	 * Binds a composed-email producer to a save operation that returns no value. {@link MailJobProducer#enqueue(Email)} returns {@code null}
	 * when the save completes normally. An exception thrown by the save reaches the caller directly.
	 *
	 * @param save The application callback that packages or saves the Email.
	 * @return A producer for a save operation with no result.
	 * @see #producer(Function)
	 */
	@NotNull MailJobProducer<Void> producerForVoidSave(@NotNull Consumer<? super Email> save);
}
