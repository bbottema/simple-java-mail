package org.simplejavamail.api.mailer;

import jakarta.mail.Session;
import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;
import org.simplejavamail.MailException;
import org.simplejavamail.api.email.Email;
import org.simplejavamail.api.email.SmtpDeliveryEnvelope;
import org.simplejavamail.api.mailer.config.EmailGovernance;
import org.simplejavamail.api.mailer.config.OperationalConfig;
import org.simplejavamail.api.mailer.config.ProxyConfig;
import org.simplejavamail.api.mailer.config.ServerConfig;
import org.simplejavamail.api.mailer.config.TransportStrategy;

import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;

/**
 * Send email, check the connection to your mail server or preview a message before sending it.
 * Reuse one Mailer for a job or service. You can share it across threads.
 * <pre>{@code
 * try (Mailer mailer = mailerBuilder.buildMailer()) {
 *     mailer.sync().sendMail(invoice);
 * }
 * }</pre>
 * Use {@link #sync()} to wait for each result or {@link #async()} to follow a send while you do other work.
 * If your application already has a queue, {@link #capacity()} helps you decide when to fetch another job.
 * <p>
 * With the <a href="https://www.simplejavamail.org/modules.html#batch-module">batch module</a>,
 * Mailers with the same cluster key can use each other's SMTP servers as soon as they register.
 * Close each Mailer you build when you're done with it.
 *
 * @see MailerRegularBuilder
 * @see Email
 * @see #close()
 * @see <a href="https://www.simplejavamail.org/rfc-compliant.html#section-explore-multipart">Explore how email clients read a MIME message</a>
 */
public interface Mailer extends AutoCloseable {
	/**
	 * Find out why a busy Mailer is turning work away. For example, the queue might look empty
	 * while other callers hold places for reports they are still preparing. The snapshot shows those
	 * reservations alongside waiting tasks, active workers, limits, rejection counts and shutdown state.
	 * <p>
	 * The counts are estimates for this Mailer's built-in executor alone. They exclude message content,
	 * SMTP pool activity and work submitted to a standalone BatchTransportExecutor.
	 *
	 * @return a fresh snapshot, or empty if your application supplied the executor
	 * @see Capacity#hasAsyncCapacity()
	 * @see Async#sendReservation()
	 * @see org.simplejavamail.api.mailer.config.AsyncExecutionConfig.Builder#withQueueCapacity(int)
	 */
	@NotNull
	Optional<AsyncQueueSnapshot> getAsyncQueueSnapshot();

	/**
	 * Returns the Jakarta Mail {@link Session} used by this mailer.
	 * <p>
	 * This provides direct access for integrations that need provider APIs or Session features not surfaced by the builder. The Session is shared by the
	 * mailer, so apply changes before starting concurrent mail operations.
	 */
	Session getSession();
	
	/**
	 * Wait for the result before continuing. For example, save the receipt before reading
	 * the next invoice. The call runs on your thread and throws directly if it fails.
	 *
	 * @return the same view on each call, safe to share with callers using {@link #async()}
	 * @see #close()
	 */
	@NotNull Sync sync();

	/**
	 * Submit work now and check the result later. For example, start sending the sales report
	 * while you prepare the stock report.
	 * Getting this view starts no workers and opens no connections.
	 * <p>
	 * Submitting work can still take time. A full queue can make you wait, and an executor you supply
	 * can run the work on the calling thread.
	 *
	 * @return the same view on each call, sharing the Mailer's resources and lifetime with {@link #sync()}
	 * @see #close()
	 */
	@NotNull Async async();

	/**
	 * Decide when to take the next job from your queue. Check for room when your scheduler runs,
	 * or use a {@link Capacity#listener() listener} for pull-based batch processing.
	 * If a job takes time to prepare, {@link Async#sendReservation() reserve a place} first.
	 * <p>
	 * You can keep this view and share it across threads. Each check reads current availability.
	 * Getting the view starts no workers and opens no connections.
	 *
	 * @return the same capacity view on every call, sharing this Mailer's resources and lifetime
	 * @see Async#sendReservation()
	 */
	@NotNull Capacity capacity();

	/**
	 * Run an operation on the calling thread. You can keep using {@link Mailer#async()} on the same Mailer.
	 * Close the Mailer when you're done with both views.
	 */
	interface Sync {
		/**
		 * Send one email and wait for cleanup. You can ignore the receipt if you only need to know
		 * whether the call succeeded. For example, keep it when you need to check which recipients
		 * the server accepted. Acceptance does not guarantee delivery.
		 * <p>
		 * For a composed email, the selected Mailer applies its defaults, overrides, validation and
		 * message security before sending. For an exact email, it checks the envelope and preserves
		 * the supplied EML bytes. Logging-only sends and {@link CustomMailer} return
		 * {@link MailSubmissionStatus#UNKNOWN} because Simple Java Mail cannot confirm SMTP acceptance.
		 * <p>
		 * If a send fails, check {@link MailException#getSubmissionReceipt()} before trying again.
		 * The server may have accepted the email even if cleanup failed or its final reply was lost.
		 * You can also inspect the failure kind and cause, or catch specific failures such as
		 * {@link EmailTooBigException} and {@link MailSendRejectedException}. Application exceptions
		 * keep their documented behavior.
		 * <p>
		 * An ordinary pooled send returns or discards its connection before notifying the
		 * {@link MailSendResultObserver}. An inline observer finishes before this call returns or
		 * throws. When you supply an observer executor, the Mailer submits the notification first.
		 * Time spent notifying observers is outside the send timeout.
		 *
		 * @param email the email to prepare and send
		 * @return the same receipt supplied to the result observer
		 * @throws IllegalArgumentException if {@code email} is {@code null}
		 * @throws MailException if the Mailer cannot accept, prepare, send or clean up the email, or the send stops or times out
		 * @throws MailSubmissionException if submission fails or succeeds for only some recipients
		 * @see Async#sendMail(Email)
		 */
		@NotNull MailSubmissionReceipt sendMail(Email email);

		/**
		 * Send emails one at a time, reading the next one only after the previous send succeeds.
		 * For example, stream invoices from a database without collecting a list of receipts.
		 * An empty source opens no connection. To send several emails concurrently, use
		 * {@link Async#sendMail(Email)} for each email.
		 * <p>
		 * Each email follows {@link #sendMail(Email)}. An inline {@link MailSendResultObserver} can record
		 * each result while the connection is still open. The first failure stops the batch. The Mailer
		 * cleans up before throwing and reports nothing for emails it never reached.
		 * <p>
		 * One timeout covers the batch, excluding inline result observers. If cancellation or timeout
		 * occurs while your source is loading an email, that call can finish or throw. The Mailer
		 * checks whether to stop before calling the source again.
		 * <p>
		 * The batch normally opens a dedicated connection outside the pool. With failover and the
		 * batch module, it borrows a connection that counts against the pool limit until returned.
		 * The pool may reuse it afterward. Without the module, the batch always connects directly.
		 * If you need a connection test or probe, run it before or after the batch. Even between
		 * emails, your source or result observer may still be holding a pooled connection.
		 * <p>
		 * The batch can switch back to a recovered server between emails. Failover never repeats a
		 * submission. A {@link org.simplejavamail.api.mailer.config.MailSendRetryPolicy retry policy}
		 * can retry a safe refusal on the same server before the batch continues.
		 *
		 * @param emails the emails to read on the calling thread, in send order
		 * @throws IllegalArgumentException if {@code emails} is {@code null}
		 * @throws MailException if preparation, sending or cleanup fails, or the batch times out
		 * @see Async#sendMailsInSimpleBatch(Iterable)
		 */
		void sendMailsInSimpleBatch(Iterable<Email> emails);

		/**
		 * Check that you can connect and log in with the configured settings, including any proxy.
		 * This uses a real connection even in logging-only mode. It can reuse a pooled connection.
		 * For a fresh connection, use {@link #probe()}. Neither check sends an email or calls
		 * send observers. A {@link CustomMailer} provides its own connection test.
		 * <p>
		 * If you want to check a server before a batch, do it before borrowing a connection.
		 * A test inside the batch could wait for the very connection you need to return.
		 * If the pool calls your code to open a connection, let that call finish first too.
		 * <p>
		 * The call waits for connection and proxy cleanup. A cleanup failure after a successful
		 * check has kind {@link MailFailureKind#CLEANUP}. If setup also failed, its exception
		 * remains primary and the cleanup failure is suppressed.
		 * <p>
		 * Checks and probes take turns on this Mailer. Use the provider's connection and read
		 * timeouts to limit the wait. The total send timeout does not apply. Closing the Mailer
		 * lets a running check finish. Let a check or a custom Session settings callback return
		 * before testing another connection, even on a different Mailer.
		 *
		 * @throws MailException if connection, authentication or cleanup fails
		 * @throws java.util.concurrent.CancellationException if the calling thread is interrupted before the check starts
		 * @throws IllegalStateException if the Mailer has started closing, or this thread is already
		 *         running a connection check, reading route or preparation settings, holding a pooled
		 *         SMTP connection or working on behalf of a connection pool, even for another Mailer
		 * @see Async#testConnection()
		 */
		void testConnection();

		/**
		 * Check one server or a sample of recipients before enabling a customer’s mail route.
		 * <pre>{@code
		 * var report = mailer.sync().probe().withAuthentication().recipients(invoice);
		 * }</pre>
		 * The check opens a dedicated connection to this Mailer's own server, even in a cluster
		 * or logging-only mode. Choose {@link SmtpProbe.Sync#allRoutes()} to inspect the other
		 * destinations too. By default it skips SMTP credentials, authenticators and token suppliers.
		 * Run the probe outside pool callbacks and before borrowing a connection or after returning it.
		 * Use connection and read timeouts to limit waits. The send timeout and observers do not apply.
		 *
		 * @return a fresh diagnostic request. Running it after shutdown starts throws {@link IllegalStateException}.
		 * @see Async#probe()
		 */
		@NotNull SmtpProbe.Sync probe();
	}

	/**
	 * Submit work through {@link Mailer#async()} and follow its completion. These operations share
	 * the Mailer's settings, resources and lifetime with {@link Mailer#sync()}.
	 */
	interface Async {
		/**
		 * Reserve room for one email before you start preparing it. If rendering an invoice takes
		 * ten seconds, you can leave it in the outbox until the Mailer has room.
		 * <pre>{@code
		 * var available = mailer.async().sendReservation().reserveIfAvailable();
		 * if (available.isPresent()) {
		 *     try (var place = available.get()) {
		 *         track(place.sendMail(renderInvoice()));
		 *     }
		 * }
		 * }</pre>
		 * Sending uses the reserved place. If rendering fails, try-with-resources gives it back.
		 * Other senders can still use SMTP connections and sending allowance while you prepare
		 * the invoice. If you'd like the Mailer to call you when a place opens, use
		 * {@link CapacityListenerBuilder#onAdmissionGranted(java.util.function.Function) onAdmissionGranted}.
		 *
		 * @return a fresh builder for requesting one place on this Mailer's built-in executor
		 * @throws IllegalStateException if you supplied the send executor
		 * @see CapacityListenerBuilder#onAdmissionGranted(java.util.function.Function)
		 * @see CapacityListenerBuilder#onAdmissionGrantedWhenPoolHasRoom(java.util.function.Function)
		 */
		@NotNull SendReservationBuilder sendReservation();

		/**
		 * Send one email and keep its handle so you can check the result later.
		 * <pre>{@code
		 * MailSubmission send = mailer.async().sendMail(invoice);
		 * send.getCompletion().thenAccept(this::recordReceipt);
		 * }</pre>
		 * Use {@link MailSubmission#getOutcome()} to record failures as well as successes.
		 * The same preparation and receipt rules apply as for {@link Sync#sendMail(Email)}.
		 * A receipt describes SMTP submission. Delivery can still fail later.
		 * <p>
		 * Your thread generates the observation ID and creates any per-send handlers. The
		 * {@link MailerGenericBuilder#withMailSendTimeout(java.time.Duration) send timeout} then starts,
		 * including any wait for a place in the queue. The executor selects the destination and uses
		 * that Mailer's templates and validation. An executor you supply may do that work on your thread.
		 * <p>
		 * The send completes after cleanup. For a failed or partial submission, check the receipt on
		 * {@link MailSubmissionException}. Other library failures also extend {@link MailException}.
		 * Application exceptions keep their original identity. To ask the Mailer to stop this send, use
		 * {@link MailSend#requestCancellation()}. Cancelling a future alone leaves the send running.
		 *
		 * @param email the email to prepare and send
		 * @return a handle whose completion gives you the same receipt or failure as the result observer
		 * @throws IllegalArgumentException if {@code email} is {@code null}
		 * @see MailSendResultObserver
		 * @see Sync#sendMail(Email)
		 */
		@NotNull MailSubmission sendMail(Email email);

		/**
		 * Submit the whole batch as one job, sending one email at a time. Even a thousand invoices take one place
		 * in the queue. The Mailer reads the next invoice only after the previous send succeeds.
		 * See {@link Sync#sendMailsInSimpleBatch(Iterable)} for connection reuse and per-email results.
		 * <p>
		 * Submitting the batch can wait for room. An executor you supply may run the batch on your thread.
		 * If the batch is rejected or cancelled before it starts, the Mailer never opens the iterable.
		 * Only emails it attempts produce observer results.
		 * <p>
		 * Cancellation and the timeout apply to the whole batch, including time waiting for room.
		 * Time in inline result observers is excluded. Even if the last observer cancels the batch,
		 * the Mailer stops without asking for another item. Completed emails keep their own results.
		 *
		 * @param emails the emails to read in send order
		 * @return one handle for the batch, without a list of receipts. Its future reports scheduling failures
		 *         or the first failure during the batch after cleanup.
		 * @throws IllegalArgumentException if {@code emails} is {@code null}
		 * @see Sync#sendMailsInSimpleBatch(Iterable)
		 */
		@NotNull MailSend<Void> sendMailsInSimpleBatch(Iterable<Email> emails);

		/**
		 * Check the connection while your application continues working. The future completes
		 * normally if {@link Sync#testConnection()} succeeds. For details about the server,
		 * use {@link #probe()}.
		 * <p>
		 * If shutdown starts before the check runs, the future reports {@link IllegalStateException}
		 * without connecting. If the executor refuses the check, the future reports
		 * {@link MailSendRejectedException} and keeps the original rejection from a supplied executor.
		 * <p>
		 * Avoid waiting for the result while holding a pooled connection. The test may need it.
		 * If your executor runs the test on the borrowing thread or directly inside a pool
		 * or Session settings callback, the future reports {@link IllegalStateException}.
		 * <p>
		 * Send observers and the total send timeout do not apply. Use the provider's connection
		 * and read timeouts to limit network waits. Cancelling the future cannot stop network I/O.
		 *
		 * @return a future that completes after cleanup or reports why the check failed
		 */
		@NotNull CompletableFuture<Void> testConnection();

		/**
		 * Inspect a connection or try recipients on this Mailer’s executor, as in {@link Sync#probe()}.
		 * The future completes with the report after cleanup. The report measures the check itself,
		 * excluding queue time. Connection problems remain available in the report.
		 * <p>
		 * Return the connection or finish the pool or Session settings callback before waiting for a probe.
		 * If your executor runs the probe inline there, the future reports {@link IllegalStateException}.
		 * <p>
		 * Shutdown before execution fails the future with {@link IllegalStateException}. Executor
		 * rejection reports {@link MailSendRejectedException} with the original cause. Use the
		 * provider’s timeouts to limit network waits. Cancelling the future cannot stop network I/O.
		 *
		 * @return a fresh diagnostic request
		 */
		@NotNull SmtpProbe.Async probe();
	}

	/**
	 * Check the Mailer's ability to accept asynchronous work and the SMTP pool's ability to supply
	 * a connection independently. For example, a Mailer can still accept an invoice for preparation
	 * while every SMTP connection is busy.
	 *
	 * @see Mailer#capacity()
	 * @see Async#sendReservation()
	 */
	interface Capacity {
		/**
		 * Check whether the Mailer can accept another asynchronous send right now.
		 * A newsletter service can stop reading its mailing list while the Mailer is full.
		 * <p>
		 * A caller already waiting gets the next place first. With the default unbounded queue,
		 * the Mailer can still accept work until shutdown. If preparing a message is expensive,
		 * {@link Async#sendReservation() reserve a place} so another sender can't take it first.
		 *
		 * @return whether the built-in executor can accept another operation immediately
		 * @throws IllegalStateException if you supplied the send executor
		 * @see CapacityListenerBuilder#onAsyncCapacity(Runnable)
		 * @see AsyncQueueSnapshot#getPendingCompletionCount()
		 */
		boolean hasAsyncCapacity();

		/**
		 * Check whether an eligible SMTP pool can reuse or open a connection right now.
		 * If login codes and newsletters share a queue, wait for room before choosing the next
		 * email so a login code that just arrived can go first.
		 * <p>
		 * This checks the eligible pools in the current cluster without opening a connection or advancing
		 * the load balancer. A pool can report room before it has opened its first connection. Another sender
		 * can get there first, and connection setup or sending limits can still delay your email.
		 *
		 * @return whether any eligible pool can reuse a connection or start opening one
		 * @throws IllegalStateException if this Mailer sends without an SMTP pool
		 * @see CapacityListenerBuilder#onPoolCapacity(Runnable)
		 * @see CapacityListenerBuilder#onAdmissionGrantedWhenPoolHasRoom(java.util.function.Function)
		 */
		boolean hasPoolCapacity();

		/**
		 * Ask the Mailer to wake your dispatcher when it has room for more work.
		 * For example, a newsletter service can wait for an SMTP pool to have room before fetching another
		 * page of recipients.
		 * <pre>{@code
		 * var newsletters = mailer.capacity().listener()
		 *     .onPoolCapacity(dispatcher::fillCapacity)
		 *     .register();
		 * }</pre>
		 * Keep the {@link CapacityRegistration} so you can wake the dispatcher when new work arrives,
		 * pause it during maintenance or close it when the campaign ends. If your outbox needs the handle
		 * before the first callback, use {@link CapacityListenerBuilder#registerPaused()}, connect the
		 * outbox and call {@link CapacityRegistration#resume()}.
		 *
		 * @return a fresh builder for immediate or paused registration
		 * @see CapacityListenerBuilder#register()
		 * @throws IllegalStateException if the Mailer has started closing
		 */
		@NotNull CapacityListenerBuilder listener();
	}

	/**
	 * Keep one connection open while you send emails and update your own records between sends.
	 * For example, mark each message as submitted before fetching the next one.
	 * <pre>{@code
	 * mailer.withOpenConnection(sender -> {
	 *     while (database.hasMorePendingMails()) {
	 *         PersistentMail mail = database.nextPendingMail();
	 *         sender.sendMail(mail.toEmail());
	 *         database.setPending(mail, false);
	 *     }
	 * });
	 * }</pre>
	 * The callback runs once on the selected connection. Each {@link MailSender#sendMail(Email)}
	 * waits for its result and follows {@link Sync#sendMail(Email)}. Check the returned receipt
	 * before updating your records if you need confirmation of SMTP acceptance.
	 * <p>
	 * Use the sender only on the callback thread and before returning. Other calls are rejected.
	 * For independent sends use {@link #async()}. Avoid waiting here for a send that needs the
	 * connection you're holding.
	 * <p>
	 * The Mailer normally opens a dedicated connection and closes it when the callback exits.
	 * With failover, it selects a server up front and borrows a pooled connection if the batch
	 * module is available. That connection counts against the pool limit even between sends.
		 * The pool can reuse it afterward. Run connection tests and probes outside the callback
		 * so the checks can finish even if the pool has just one connection.
		 * {@link CustomMailer} cannot provide this operation.
	 * <p>
	 * The send timeout applies separately to opening the connection and to each send. Work between
	 * sends and final cleanup are outside those limits. If a timeout closes a pooled connection,
	 * keep any receipt, even if the server accepted the email just as the timeout expired.
	 * You can't send again on that connection. Leave the callback and open a new connection
	 * for emails you haven't attempted.
	 *
	 * @param openConnectionCallback work to run with the connected sender
	 * @param <E> checked exception type the callback may throw
	 * @throws E if the callback throws a checked exception
	 * @throws MailException if opening the connection, preparing an email or sending fails
	 */
	<E extends Exception> void withOpenConnection(@NotNull OpenConnectionCallback<E> openConnectionCallback) throws E;

	/**
	 * Find out who would receive this email before you open attachments or sign it.
	 * For example, an invoice addressed to one customer can cost two recipient places
	 * when your company requires an archive copy.
	 * <pre>{@code
	 * int places = mailer.previewDeliveryEnvelope(invoice).getRecipients().size();
	 * }</pre>
	 * This checks every configured route, including failover. Each must agree on delivery addresses,
	 * their order and the other envelope choices. The sender can be absent when the provider chooses it.
	 * A later send selects its own route, so recheck any application limits before submitting.
	 * If you supply custom Session settings, let the preview finish reading them before starting
	 * a connection test or probe from the same thread.
	 *
	 * @return the shared delivery instructions at the time of inspection
	 * @throws MailException if any route is unavailable, cannot resolve the envelope or disagrees
	 * @see #previewDeliveryRoutes(Email)
	 * @see #rehearse(Email)
	 */
	@NotNull SmtpDeliveryEnvelope previewDeliveryEnvelope(@NotNull Email email);

	/**
	 * See why a cluster member or failover destination would send a different copy.
	 * Inspect each route’s result or failure, even when another route cannot be evaluated.
	 * The preview uses local configuration, including busy and recovering destinations.
	 * It leaves connections, sending allowance and load balancing available for actual sends.
	 *
	 * @return a detached snapshot of this Mailer’s possible routes
	 * @see #previewDeliveryEnvelope(Email)
	 */
	@NotNull MailDeliveryRoutePreview previewDeliveryRoutes(@NotNull Email email);

	/**
	 * Preview the email, check its encoded size or inspect the recipients before sending.
	 * For example, see which addresses this Mailer would use for an invoice.
	 * <pre>{@code
	 * MailRehearsal preview = mailer.rehearse(invoice);
	 * long bytes = preview.getEncodedSize();
	 * var recipients = preview.getEnvelopeRecipients();
	 * }</pre>
	 * Rehearsal includes all the checks in {@link #validate(Email)}. Choose that method if
	 * you only need to know whether preparation succeeds. Calling both prepares the email twice.
	 * <p>
	 * The Mailer prepares a copy of your draft without connecting to SMTP. It applies defaults
	 * and overrides, validates the result and builds the MIME message. It then applies any
	 * configured S/MIME, OpenPGP and DKIM protection and checks the final size.
	 * For an exact email it checks the envelope, parses the EML and checks its size without
	 * changing the supplied bytes.
	 * A different Mailer selected during a clustered send or failover may use different settings.
	 * <p>
	 * Sending a draft later prepares it again. Generated dates, MIME boundaries, Message-IDs
	 * and signatures can change. To send the version you inspected, pass the full rehearsal to
	 * {@link org.simplejavamail.api.integration.MailIntegration#finalizeForQueue(MailRehearsal) mail.integration().finalizeForQueue(preview)}.
	 * <p>
	 * While the Mailer is open, previews and validation use its current Session settings.
	 * During and after shutdown they use the settings the Mailer kept when it started closing,
	 * even if another Mailer reuses the Session.
	 * A separate preview can outlast shutdown, so keep its attachments available and unchanged
	 * until it finishes. Work inside an accepted send or on the Mailer's own executor still
	 * finishes before the Mailer closes.
	 *
	 * @param email The email to rehearse with this mailer's configuration.
	 * @return an immutable snapshot with the effective Email, a copy of the EML bytes, the encoded
	 *         size, the Message-ID and the delivery envelope
	 * @throws MailException If validation, MIME construction or security processing fails.
	 * @throws EmailTooBigException If the final encoded message exceeds the configured maximum size.
	 * @see #rehearse(Email, boolean)
	 * @see #validate(Email)
	 */
	@NotNull
	MailRehearsal rehearse(Email email) throws MailException;

	/**
	 * Pass {@code false} to inspect the base MIME message before signing, encryption and the final size check.
	 * Use {@link #rehearse(Email)} for the finished message. It is equivalent to passing {@code true}.
	 * <p>
	 * Both options apply this Mailer's templates, validate the composed email and build the MIME message.
	 * With {@code false}, the bytes and size describe the unsecured message. The Mailer skips the
	 * configured size limit. All other preview fields remain available. For exact EML the flag
	 * controls only the size check.
	 * <p>
	 * If a reply or forward automatically includes confidential content, an unsecured preview
	 * requires explicit permission to disclose it. When that draft requires protection and has
	 * encryption configured, the Mailer requires full rehearsal even with that permission.
	 * <p>
	 * The preview uses this Mailer's settings, including during and after shutdown. It skips server
	 * selection, transport logging and any {@link CustomMailer}.
	 * <p>
	 * To check preparation and discard the result, use {@link #validate(Email, boolean)}.
	 * Both methods work offline and perform the same checks for the option you choose.
	 *
	 * @param email The email to rehearse with this mailer's configuration.
	 * @param processSecurityAndValidateSize Whether to run configured message security and validate the resulting encoded size.
	 * @return The immutable result of this preparation.
	 * @throws MailException If validation, MIME construction or requested security processing fails.
	 * @throws EmailTooBigException If final-size validation is requested and the encoded message exceeds the configured maximum size.
	 * @see #rehearse(Email)
	 * @see #validate(Email, boolean)
	 */
	@NotNull
	MailRehearsal rehearse(Email email, boolean processSecurityAndValidateSize) throws MailException;
	
	/**
	 * Check whether this Mailer can prepare the email without contacting the mail server.
	 * For example, call {@code mailer.validate(invoice)} in a test for a new invoice template.
	 * The call succeeds or throws an exception. If you also need the message, size or recipients,
	 * call {@link #rehearse(Email)} instead. It already includes these checks.
	 * <p>
	 * For a composed email, the Mailer applies its defaults and overrides to a copy of your draft.
	 * In normal validation mode it performs these checks and preparation steps.
	 * <ul>
	 *     <li>Requires a sender and at least one To, Cc or Bcc recipient. The subject and body may be empty.</li>
	 *     <li>Rejects encoded words in addresses and applies your configured {@link com.sanctionco.jmail.EmailValidator}, if any.
	 *         This includes To, Cc and Bcc recipients supplied through {@code withHeader(...)}
	 *         and delivery addresses supplied through {@code withOverrideReceivers(...)}.</li>
	 *     <li>Scans the subject, headers, addresses, attachment metadata and embedded image metadata for CRLF injection.</li>
	 *     <li>Builds the MIME message, applies configured S/MIME, OpenPGP and DKIM protection and checks the encoded size.</li>
	 * </ul>
	 * Exact emails require canonical, parseable EML and at least one explicit SMTP envelope recipient.
	 * The Mailer checks the original byte length against the configured maximum. It skips templates,
	 * composed-message checks and security processing. Applicable configuration locks still apply.
	 * <p>
	 * In warnings-only mode, ordinary validation problems are logged. MIME construction, protection,
	 * size checks and exact-email requirements can still fail. Sending checks the size again.
	 * Validation remains available during and after shutdown, as described by {@link #rehearse(Email)}.
	 *
	 * @param email The email to validate with this mailer's configuration.
	 * @throws MailException If validation, MIME construction or security processing fails.
	 * @throws EmailTooBigException If the final encoded message exceeds the configured maximum size.
	 * @see com.sanctionco.jmail.EmailValidator
	 * @see #rehearse(Email)
	 */
	void validate(Email email) throws MailException;

	/**
	 * Pass {@code false} to check a draft before signing, encryption and the final size check.
	 * For the full checks use {@link #validate(Email)}, which is equivalent to passing {@code true}.
	 * <p>
	 * Both options apply the Mailer's defaults and overrides, validate the composed email and build
	 * the base MIME message. For an exact email, the flag controls only the size check.
	 * To inspect the prepared message, use {@link #rehearse(Email, boolean)}. Validation performs
	 * the same offline preparation and discards the result. Both methods preserve your original
	 * Email and remain available during and after shutdown.
	 *
	 * @param email The email to validate with this mailer's configuration.
	 * @param processSecurityAndValidateSize Whether to run configured message security and validate the resulting encoded size.
	 * @throws MailException If validation, MIME construction or requested security processing fails.
	 * @throws EmailTooBigException If final-size validation is requested and the encoded message exceeds the configured maximum size.
	 * @see #validate(Email)
	 * @see #rehearse(Email, boolean)
	 */
	void validate(Email email, boolean processSecurityAndValidateSize) throws MailException;

	/**
	 * Close the Mailer and wait for accepted sends and cleanup to finish.
	 * For a nightly invoice run, let try-with-resources do this for you.
	 * <pre>{@code
	 * try (Mailer mailer = mailerBuilder.buildMailer()) {
	 *     mailer.sync().sendMailsInSimpleBatch(invoices);
	 * }
	 * }</pre>
	 * The Mailer stops accepting new sends. It waits for retries, inline result observers and
	 * running connection checks. When this method returns normally, you can reuse a supplied {@link Session}.
	 * To see which invoices succeeded, use a {@link MailSendResultObserver}.
	 * <p>
	 * With pooling, the Mailer waits for all connection close attempts to finish and reports pool
	 * shutdown failures. Shutdown can still succeed if an individual connection failed to close.
	 * <p>
	 * Keep any executor you supplied running until the Mailer closes. Your application is responsible
	 * for finishing queued observer callbacks and closing that executor. Inside a callback, use
	 * {@link #closeAsync()} and return.
	 *
	 * @throws ExecutionException if cleanup fails. Inspect the cause for the original failure.
	 * @throws InterruptedException if interrupted while waiting. Cleanup continues.
	 * @throws IllegalStateException if the Mailer detects that waiting here would prevent shutdown,
	 *         or if a pool callback tries to wait for unfinished cleanup, even on another Mailer
	 * @see #closeAsync()
	 * @see CapacityRegistration#closeAsync()
	 * @see <a href="https://www.simplejavamail.org/sending-and-execution.html#section-mailer-lifecycle">What shutdown waits for</a>
	 */
	@Override
	void close() throws ExecutionException, InterruptedException;

	/**
	 * Start shutdown now and wait for cleanup later. For example, close the Billing and Orders
	 * Mailers together when the application stops.
	 * <pre>{@code
	 * var billingClosed = billing.closeAsync();
	 * var ordersClosed = orders.closeAsync();
	 * CompletableFuture.allOf(billingClosed, ordersClosed).get();
	 * }</pre>
	 * Inside a callback, save the future and return. Wait elsewhere because the Mailer may
	 * need that callback to finish before it can close.
	 * <p>
	 * As with {@link #close()}, the Mailer refuses new sends immediately. Even a callback triggered
	 * while shutdown starts can call this method to follow the same cleanup. Each caller gets its
	 * own future. Cancelling, completing or timing out one future affects only your copy.
	 * Wait for successful cleanup before reusing a Session you supplied.
	 *
	 * @return a future that completes normally after cleanup or exceptionally if cleanup fails
	 * @see #close()
	 * @see <a href="https://www.simplejavamail.org/sending-and-execution.html#section-mailer-lifecycle">What shutdown waits for</a>
	 */
	@NotNull
	CompletableFuture<Void> closeAsync();

	/**
	 * @return The server connection details. Will be {@code null} in case a custom fixed {@link Session} instance is used.
	 * @see MailerRegularBuilder#withSMTPServer(String, Integer, String, String)
	 */
	@Nullable
	ServerConfig getServerConfig();

	/**
	 * @return The transport strategy to be used. Will be {@code null} in case a custom fixed {@link Session} instance is used.
	 * @see org.simplejavamail.api.mailer.MailerRegularBuilder#withTransportStrategy(TransportStrategy)
	 * @see com.sanctionco.jmail.EmailValidator
	 */
	@Nullable
	TransportStrategy getTransportStrategy();

	/**
	 * @return The proxy connection details. Will be empty if no proxy is required.
	 */
	@NotNull
	ProxyConfig getProxyConfig();

	/**
	 * @return The effective operational parameters of this built Mailer, including builder overrides and generated defaults.
	 * @see org.simplejavamail.config.SimpleJavaMailConfig#getDiagnostics()
	 */
	@NotNull
	OperationalConfig getOperationalConfig();

	/**
	 * @return The effective governance applied to each email (default S/MIME signing, email validator etc.).
	 */
	@NotNull
	EmailGovernance getEmailGovernance();
}
