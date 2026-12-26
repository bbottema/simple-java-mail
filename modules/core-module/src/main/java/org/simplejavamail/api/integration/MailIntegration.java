package org.simplejavamail.api.integration;

import jakarta.mail.internet.MimeMessage;
import org.jetbrains.annotations.NotNull;
import org.simplejavamail.api.converter.ConfiguredEmailConverter;
import org.simplejavamail.api.email.Email;
import org.simplejavamail.api.email.EmailPopulatingBuilder;
import org.simplejavamail.api.email.EmailStartingBuilder;
import org.simplejavamail.api.email.ExactEmailBuilder;
import org.simplejavamail.api.email.SmtpDeliveryEnvelope;
import org.simplejavamail.api.mailer.CustomMailer;
import org.simplejavamail.api.mailer.MailRehearsal;
import org.simplejavamail.api.mailer.Mailer;

import java.util.function.BiConsumer;
import java.util.function.Consumer;
import java.util.function.Function;

/**
 * Connect your queue to Simple Java Mail through {@code mail.integration()}. A producer hands an email to your save function.
 * At the other end, a worker prepares and sends one job. Choose a preparer if you want to handle the send yourself.
 * When sharing these helpers among threads, supply callbacks that can run concurrently.
 */
public interface MailIntegration {

	/**
	 * Turn a job into an email you can send through any of the usual send paths. Say you've already reserved a place
	 * for an invoice. You can hand the result straight to that reservation.
	 * <pre>{@code
	 * MailJobPreparer<Invoice> invoices = mail.integration().preparer(this::composeInvoice);
	 * grant.sendMail(invoices.prepare(invoice));
	 * }</pre>
	 * If you want one call to compose and submit the email synchronously, use {@link #worker(Mailer, Function)}.
	 *
	 * @param <T> The application's job type.
	 * @param composer Builds one Email when you call {@link MailJobPreparer#prepare(Object) prepare}.
	 * @return A reusable preparer that leaves submission to you.
	 */
	@NotNull <T> MailJobPreparer<T> preparer(@NotNull Function<? super T, ? extends Email> composer);

	/**
	 * Read a saved EML as a draft. Choose this when you want the sending Mailer's usual defaults and overrides to apply.
	 *
	 * @param <T> The application's job type.
	 * @param eml Reads the EML bytes from the job.
	 * @return A preparer that imports a fresh Email for each job.
	 * @see #preparerForEditableEml(Function, BiConsumer)
	 */
	@NotNull <T> MailJobPreparer<T> preparerForEditableEml(@NotNull Function<? super T, byte[]> eml);

	/**
	 * Edit the imported draft before handing it to a sender. For example, you can add a footer in the customer's language
	 * without changing the saved EML. Each call to prepare starts with a fresh builder.
	 *
	 * @param <T> The application's job type.
	 * @param eml Reads the EML bytes from the job.
	 * @param edit Edits the draft for this job before the preparer builds it.
	 * @return A preparer that imports and edits a draft.
	 * @see #preparerForExactEml(Function, BiConsumer)
	 */
	@NotNull <T> MailJobPreparer<T> preparerForEditableEml(@NotNull Function<? super T, byte[]> eml,
			@NotNull BiConsumer<? super T, ? super EmailPopulatingBuilder> edit);

	/**
	 * Restore a finished message whose bytes must stay intact. For example, a signed invoice may need a hidden archive copy.
	 * Supply all delivery recipients in the envelope callback, including anyone absent from the message headers.
	 *
	 * @param <T> The application's job type.
	 * @param eml Reads the finalized, outbound-safe EML bytes from the job.
	 * @param envelope Supplies at least one recipient and any sender and delivery options on a fresh builder.
	 * @return A preparer that pairs the original bytes with the supplied delivery envelope.
	 * @see EmailStartingBuilder#startingFromExactEml(byte[])
	 * @see #preparerForExactEml(Function, Function)
	 * @see #finalizeForQueue(MailRehearsal)
	 */
	@NotNull <T> MailJobPreparer<T> preparerForExactEml(@NotNull Function<? super T, byte[]> eml,
			@NotNull BiConsumer<? super T, ? super ExactEmailBuilder> envelope);

	/**
	 * Reunite a stored EML file with the envelope saved alongside it. For example, an outbox worker can fetch
	 * a signed invoice and its delivery instructions after the Mailer grants a place.
	 * <pre>{@code
	 * MailJobPreparer<StoredMail> invoices = integration.preparerForExactEml(
	 *     StoredMail::eml, StoredMail::deliveryEnvelope);
	 * grant.sendMail(invoices.prepare(job));
	 * }</pre>
	 * @param <T> the application's job type
	 * @param eml reads the exact outbound EML
	 * @param envelope reads the delivery instructions saved for that same message
	 * @return a preparer that leaves submission to your chosen sender
	 * @see ExactEmailBuilder#withDeliveryEnvelope(SmtpDeliveryEnvelope)
	 * @see Email#getDeliveryEnvelope()
	 */
	@NotNull <T> MailJobPreparer<T> preparerForExactEml(@NotNull Function<? super T, byte[]> eml,
			@NotNull Function<? super T, SmtpDeliveryEnvelope> envelope);

	/**
	 * Finish a message before saving it to your queue. Use this when the worker must send the version you sign or approve today.
	 * This runs one full {@link Mailer#rehearse(Email) rehearsal} with the supplied Mailer's settings and hands the result to
	 * {@link #finalizeForQueue(MailRehearsal)}. You still own the save and the later send.
	 *
	 * @param mailer The Mailer whose settings should shape the saved message.
	 * @param email The message to rehearse.
	 * @return An exact Email with its delivery envelope.
	 * @see #finalizeForQueue(MailRehearsal)
	 */
	@NotNull Email finalizeForQueue(@NotNull Mailer mailer, @NotNull Email email);

	/**
	 * Keep the version you just inspected. This uses the full rehearsal's bytes and envelope without reading the original
	 * attachment sources or signing the message again. A composed message can need one final CRLF to end its last SMTP line.
	 * If you also keep an archive, take the bytes from the returned Email.
	 * <pre>{@code
	 * Email ready = mail.integration().finalizeForQueue(rehearsal);
	 * byte[] archive = mail.converter().fromEmail(ready).toEmlBytes();
	 * SmtpDeliveryEnvelope envelope = ready.getDeliveryEnvelope();
	 * }</pre>
	 * The Email keeps recipient order, duplicates, notification choices, onward TLS requirements and the choice to continue
	 * after a recipient rejection. An absent envelope sender still lets the provider choose one. Store the envelope alongside
	 * the EML if you save them separately. The later send uses the usual exact-email rules, including applicable locks.
	 * Rehearsal uses the Mailer you call. If you send through a cluster or use failover, make sure the finished message
	 * is appropriate for every possible destination since the selected Mailer's ordinary templates won't run again.
	 * <p>
	 * Exact sends preserve headers that ordinary transports can omit. To keep hidden addresses out of the content,
	 * use {@link EmailPopulatingBuilder#withOverrideReceivers(java.util.List)} to supply the complete delivery list.
	 * A mandatory archive Bcc address is already kept in the envelope when composing the message. Other Bcc
	 * headers still prevent finalization. A separately locked Bcc display name cannot be applied to an exact message.
	 * A newsgroup can look like a mailbox. If the draft contains a Newsgroups header, supply the intended SMTP
	 * addresses with {@link EmailPopulatingBuilder#withOverrideReceivers(java.util.List)} before rehearsing it.
	 *
	 * @param rehearsal The full rehearsal you approved.
	 * @return An exact Email ready for the application's queue.
	 * @throws IllegalArgumentException For a preview outside Simple Java Mail, a base preview, a top-level {@code Bcc}, {@code Resent-Bcc} or {@code Content-Length}
	 *         header, invalid line endings or an envelope that cannot be represented as individual mailboxes.
	 * @throws org.simplejavamail.api.mailer.EmailTooBigException If the final line ending would exceed the Mailer's size limit.
	 * @see Email#getDeliveryEnvelope()
	 * @see ExactEmailBuilder#withDeliveryEnvelope(SmtpDeliveryEnvelope)
	 */
	@NotNull Email finalizeForQueue(@NotNull MailRehearsal rehearsal);

	/**
	 * Find out who should receive the message your {@link CustomMailer} is about to hand to a gateway.
	 * For example, an invoice might have a private archive recipient missing from the visible headers.
	 * Pass the Email and MIME message from the same callback, before editing either one.
	 * <pre>{@code
	 * SmtpDeliveryEnvelope envelope = mail.integration().resolveDeliveryEnvelope(email, message);
	 * gateway.submit(message, envelope);
	 * }</pre>
	 * This reads the prepared addresses, including explicit delivery overrides and mandatory copies.
	 * Each occurrence keeps its notification choices. The snapshot also carries the explicit bounce
	 * address and the shared delivery settings. Your gateway must honor the requested options or
	 * refuse the handoff. A provider can still choose the sender if the bounce address is absent.
	 * <p>
	 * This reads no attachments and performs no signing or submission. To preview a draft before
	 * sending, use {@link Mailer#rehearse(Email)}.
	 *
	 * @param email the effective Email supplied to the callback
	 * @param message the prepared MIME message supplied with that Email
	 * @return the intended SMTP delivery envelope at the time of this call
	 * @throws IllegalArgumentException if the addresses cannot be read as SMTP destinations or matched
	 *         to their notification preferences
	 * @see MailRehearsal#getDeliveryEnvelope()
	 * @see Email#getDeliveryEnvelope()
	 */
	@NotNull SmtpDeliveryEnvelope resolveDeliveryEnvelope(@NotNull Email email, @NotNull MimeMessage message);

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
	 * @see #exactEmlWorker(Mailer, Function, Function)
	 */
	@NotNull <T> MailJobWorker<T> exactEmlWorker(@NotNull Mailer mailer, @NotNull Function<? super T, byte[]> eml,
			@NotNull BiConsumer<? super T, ? super ExactEmailBuilder> envelope);

	/**
	 * Send a job whose EML and delivery instructions were saved separately. The worker restores the exact content
	 * and envelope, then submits once through the supplied Mailer on the caller's thread.
	 *
	 * @param <T> the application's job type
	 * @param mailer the Mailer that will send each claimed job
	 * @param eml reads the exact outbound EML
	 * @param envelope reads the envelope stored for that same message
	 * @return a synchronous worker that preserves the saved instructions
	 * @see #preparerForExactEml(Function, Function)
	 */
	@NotNull <T> MailJobWorker<T> exactEmlWorker(@NotNull Mailer mailer, @NotNull Function<? super T, byte[]> eml,
			@NotNull Function<? super T, SmtpDeliveryEnvelope> envelope);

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
