package org.simplejavamail.api.mailer;

import jakarta.mail.Session;
import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;
import org.simplejavamail.MailException;
import org.simplejavamail.api.email.Email;
import org.simplejavamail.api.mailer.config.EmailGovernance;
import org.simplejavamail.api.mailer.config.OperationalConfig;
import org.simplejavamail.api.mailer.config.ProxyConfig;
import org.simplejavamail.api.mailer.config.ServerConfig;
import org.simplejavamail.api.mailer.config.TransportStrategy;

import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;

/**
 * Mailing tool created exclusively using {@link MailerRegularBuilder}. This class is the facade to most Simple Java Mail functionality
 * which is related to doing things with an email (server not always relevant, like with validation, S/MIME encryption etc.).
 * <p>
 * The e-mail message structure is built to work with all e-mail clients and has been tested with many different webclients as well as some desktop
 * applications. You can <a href="https://www.simplejavamail.org/rfc-compliant.html#section-explore-multipart">experiment</a>
 * with the various types of emails and resulting mime structure on the Simple Java mail website.
 * <p>
 * <strong>Note: </strong>if the <a href="https://www.simplejavamail.org/modules.html#batch-module">batch-module</a>
 * is loaded when building a mailer, it will also register itself with the cluster using the provided or random cluster key, so other mailers using the same cluster key immediately start having
 * access to this new server.
 * <p>
 * <a href="https://www.simplejavamail.org">simplejavamail.org</a>
 *
 * Asynchronous send operations expose {@link MailSend#getCompletion()} and optional {@link MailSend#requestCancellation()} control. Cancelling a detached
 * completion view does not cancel sending. A configured {@link MailerGenericBuilder#withMailSendTimeout(java.time.Duration) total timeout}
 * includes preparation, queue admission, execution and cleanup, but not observer work. Cancellation and timeout describe why work stopped,
 * not whether SMTP accepted the message: inspect any receipt on {@link MailSendCancelledException} or {@link MailSendTimeoutException}.
 * <p>
 * An inline result observer runs before completion. With
 * {@link MailSendHandlers.Builder#withResultObserver(MailSendResultObserver, java.util.concurrent.Executor)},
 * only the handoff is attempted before completion; the application owns callback execution and its executor.
 *
 * @see MailerRegularBuilder
 * @see Email
 */
public interface Mailer extends AutoCloseable {
	/**
	 * Use this to find out why a busy Mailer is turning work away. For example, the queue might look empty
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
	 * Returns this Mailer's cached calling-thread execution view. Obtaining the view does not start work or allocate execution resources.
	 * The view shares this Mailer's configuration, connections and lifecycle; close the Mailer, not the view.
	 *
	 * @return The same synchronous view on every call, safe to retain and use alongside {@link #async()}.
	 */
	@NotNull Sync sync();

	/**
	 * Returns this Mailer's cached executor-backed execution view. Obtaining the view does not start workers or register another connection pool.
	 * Admission can wait on the caller thread. Preparation runs during executor execution, which may use the caller with a direct/caller-runs executor.
	 *
	 * @return The same asynchronous view on every call, sharing this Mailer's resources and lifecycle with {@link #sync()}.
	 */
	@NotNull Async async();

	/**
	 * Find out when to take more work from your queue. You can check for room now or ask the Mailer
	 * to {@link Capacity#listener() notify your dispatcher} when it has room again.
	 * This lets you build a pull-based batch workflow around the queue your application already uses.
	 * <p>
	 * You can keep this view and share it across threads. Each check reads current availability.
	 * Getting the view starts no workers and opens no connections.
	 *
	 * @return the same capacity view on every call, sharing this Mailer's resources and lifetime
	 * @see Async#sendReservation()
	 */
	@NotNull Capacity capacity();

	/**
	 * Calling-thread operations on the owning Mailer. Failures are thrown directly, not wrapped in completion exceptions.
	 * This view does not own separate connections or lifecycle state and can be used concurrently with the asynchronous view.
	 */
	interface Sync {
		/**
		 * Prepares and sends one email on the calling thread, returning after sending and cleanup.
		 * Composed emails receive defaults and overrides, validation, MIME conversion and configured message-security processing.
		 * Exact emails validate their explicit envelope and reuse their authoritative EML without content governance or rebuilding.
		 * The configured transport adapter owns provider-specific submission and exact-byte preservation.
		 * <p>
		 * The returned receipt describes SMTP submission, not final delivery to the recipient's mailbox. It is fine to ignore it when only completion
		 * matters; failures still throw. Logging-only and CustomMailer sends have {@link MailSubmissionStatus#UNKNOWN} receipts because no SMTP
		 * acceptance is observable. A failed or partial submission throws {@link MailSubmissionException} with that attempt's receipt and original cause.
		 * An unknown result may already have reached the server; do not blindly retry it.
		 * Library-owned operational failures share {@link MailException}; its kind, original cause and optional receipt can be inspected without
		 * downcasting. Specific catches, including {@link EmailTooBigException} and {@link MailSendRejectedException}, remain available.
		 * A cleanup failure can retain an accepted receipt. Application callbacks, invalid arguments and programming errors retain their own
		 * documented failure boundaries and are not blanket-wrapped as library failures.
		 * <p>
		 * Ordinary pooled sends release or invalidate their lease before reporting the outcome. An inline observer runs before this call returns or
		 * throws; an application-executor observer is handed off first, but its execution is not awaited. Total send deadlines exclude observer work.
		 *
		 * @param email The email to prepare and send.
		 * @return The exact successful receipt supplied to the configured observer.
		 * @throws IllegalArgumentException If {@code email} is {@code null}.
		 * @throws MailException If validation, size, preparation, admission, connection, submission, cleanup, cancellation or the total send deadline fails.
		 * @throws MailSubmissionException If submission fails or only partially succeeds; inspect its receipt for known recipient facts.
		 * @see Async#sendMail(Email)
		 */
		@NotNull MailSubmissionReceipt sendMail(Email email);

		/**
		 * Sends emails sequentially over one shared SMTP connection, consuming the iterable lazily on the calling thread.
		 * Each email follows {@link #sendMail(Email)} preparation and transport-mode rules. The first failure stops iteration;
		 * connection/proxy cleanup finishes before the failure is thrown. An empty iterable opens no connection.
		 * <p>
		 * This is a streaming, completion-only operation: receipts are not collected or retained as batch history.
		 * A configured {@link MailSendResultObserver} receives each attempted email's outcome while the shared connection is still open.
		 * Untouched emails have no outcomes. The total timeout covers the whole batch, excluding inline observer work between emails.
		 * Before entering another lazy-source callback, the operation checks for a pending stop or an expired deadline. A callback already
		 * running is not forcibly interrupted; its return or failure keeps the existing application-callback rules.
		 * <p>
		 * For concurrent pooled sending, submit separate emails through {@link Async#sendMail(Email)} with the optional batch-module.
		 * This simple batch intentionally sends one email at a time. Without configured failover it uses a dedicated connection, outside the pool.
		 * With failover configured, it retains a lease from the selected pool when the batch-module is available; otherwise it owns a direct connection.
		 * A retained lease counts against pool capacity until released and need not close its socket on release. Between emails, the batch may move to
		 * a recovered earlier destination. Failover never replays an email whose provider submission has started. A separately configured
		 * {@link org.simplejavamail.api.mailer.config.MailSendRetryPolicy retry policy} may retry a safely refused email on its selected destination;
		 * the batch proceeds to the next email only after that email finishes successfully.
		 *
		 * @param emails The lazy source of emails, in send order.
		 * @throws IllegalArgumentException If {@code emails} is {@code null}.
		 * @throws MailException If an email cannot be prepared/sent or the total batch deadline expires.
		 * @see Async#sendMailsInSimpleBatch(Iterable)
		 */
		void sendMailsInSimpleBatch(Iterable<Email> emails);

		/**
		 * Connects to the configured SMTP server, including authentication and configured proxy routing, on the calling thread.
		 * This health check also connects in logging-only mode. It sends no email and does not notify the mail-send observer.
		 * Connection/proxy cleanup completes before returning or throwing. Provider connection/read timeouts apply, not total send deadlines.
		 * Failure to close an owned transport after a successful check has kind {@link MailFailureKind#CLEANUP};
		 * an earlier setup failure remains primary, with any secondary cleanup failure suppressed. No submission receipt is produced.
		 * Connection tests and probes take turns on this Mailer. Shutdown lets a running check finish.
		 * Use a new Mailer for further checks once shutdown begins.
		 *
		 * @throws MailException If connecting, authenticating or owned-resource cleanup fails.
		 * @throws IllegalStateException If this Mailer has started shutting down.
		 * @see Async#testConnection()
		 */
		void testConnection();

		/**
		 * Inspects a fresh SMTP connection on the calling thread without SMTP authentication or sending an email.
		 * Does not call a Jakarta Mail authenticator/token provider or use cached SMTP credentials. Configured proxy and TLS client authentication
		 * still apply. This reports a new negotiation with the configured endpoint, not every endpoint in its cluster.
		 *
		 * @return Immutable connection facts, or a safe partial/unsupported report. Connection failures are in the report.
		 * @see #probeConnection(boolean)
		 */
		@NotNull SmtpConnectionReport probeConnection();

		/**
		 * Inspects a dedicated SMTP connection on the calling thread, optionally testing configured credentials.
		 * Authentication is an explicit choice for this call, never a change to ordinary send settings. Successful connection setup is not proof
		 * that authentication occurred; the report records these separately.
		 * <p>
		 * Like {@link #testConnection()}, this connects even in logging-only mode. It never sends an email, borrows a pool lease or notifies
		 * the mail-send observer. CustomMailer and unsupported providers return an unsupported report without connecting.
		 * The original Session's properties/provider are left unchanged.
		 * A supplied Session needs an explicit effective {@code mail.transport.protocol}. Without it, the report is unsupported with a setup
		 * explanation, {@code "unknown"} host/protocol and no port; no transport is created to discover the Session's private address mapping.
		 * <p>
		 * Uses provider connection/read timeouts, not total mail-send deadlines. TLS metadata may be unavailable with custom provider/security hooks.
		 * Advertised capabilities and successful connection setup prove neither future message acceptance nor delivery.
		 * AUTH exchanges and raw exceptions are not exposed. This probe waits for any earlier connection check
		 * on the same Mailer. Shutdown can begin during the probe and waits for it to finish.
		 *
		 * @param authenticate Whether to use the configured password/authenticator or OAuth2 token provider.
		 * @return Immutable facts after dedicated transport/proxy cleanup is attempted, including any connection/cleanup failure and earlier facts.
		 * @throws IllegalStateException If this Mailer has started shutting down.
		 * @see Async#probeConnection(boolean)
		 */
		@NotNull SmtpConnectionReport probeConnection(boolean authenticate);
	}

	/**
	 * Executor-backed operations on the owning Mailer. Accessing this view does not start work.
	 * It shares configuration, admission policy, resources and lifecycle with the synchronous view.
	 */
	interface Async {
		/**
		 * Say it takes ten seconds to render an invoice. Reserve a place first so you can leave the job
		 * in your outbox if the Mailer is already full.
		 * <pre>{@code
		 * var available = mailer.async().sendReservation().reserveIfAvailable();
		 * if (available.isPresent()) {
		 *     try (var place = available.get()) {
		 *         track(place.sendMail(renderInvoice()));
		 *     }
		 * }
		 * }</pre>
		 * If rendering fails, try-with-resources gives the place back. If you send the invoice,
		 * the Mailer uses the place you held for it. Other senders can still use SMTP connections
		 * and sending allowance while you prepare the invoice.
		 *
		 * @return a fresh builder for requesting one place on this Mailer's built-in executor
		 * @throws IllegalStateException if you supplied the send executor
		 * @see CapacityListenerBuilder#onAdmissionGranted(java.util.function.Function)
		 * @see CapacityListenerBuilder#onAdmissionGrantedWhenPoolHasRoom(java.util.function.Function)
		 */
		@NotNull SendReservationBuilder sendReservation();

		/**
		 * Send one email on this Mailer's executor. Your thread first generates the observation ID and creates any
		 * per-send handlers. The send deadline starts after those hooks, before admission. The executor selects the
		 * destination and applies that Mailer's templates and validation.
		 * Admission may wait according to the queue policy. A direct/caller-runs executor can perform execution on the physical caller thread.
		 * The completion covers preparation, admission, connection, submission and cleanup. Operational failures complete it exceptionally;
		 * a null email is an immediate argument error. This method does not promise an immediate return.
		 * <p>
		 * Uses the same composed/exact-email processing and receipt semantics as {@link Sync#sendMail(Email)}.
		 * The successful completion contains the exact receipt reported to the observer. Failed/partial submissions retain
		 * {@link MailSubmissionException} and its receipt. Receipts describe SMTP submission, not mailbox delivery, and are optional to inspect.
		 * Library-owned failures share {@link MailException}, including admission and size rejection; inspect its kind, cause and optional receipt
		 * after normal future unwrapping. Application extension RuntimeExceptions retain their documented propagation and identity.
		 * <p>
		 * An inline observer runs before completion; with an application executor only the observer handoff is attempted first.
		 * Requesting cancellation through {@link MailSend#requestCancellation()} does not immediately complete the send:
		 * cleanup and outcome reporting still run. Cancelling a detached completion future does not cancel sending.
		 * With inline dispatch, admission failures report on the caller thread; preparation and sending report on their execution thread.
		 * Cancelled or expired queued tasks report on this Mailer's completion worker; offloaded callbacks use the configured observer executor.
		 *
		 * @param email The email to prepare and send.
		 * @return The individual send handle. Use {@link MailSubmission#getOutcome()} to record the final outcome
		 *         for this job, including any receipt available after a failure.
		 * @throws IllegalArgumentException If {@code email} is {@code null}.
		 * @see Sync#sendMail(Email)
		 */
		@NotNull MailSubmission sendMail(Email email);

		/**
		 * Schedules a whole sequential simple batch as one task, returning a completion-only send handle.
		 * The queue policy can make admission wait. The executor starts preparation and reads the iterable
		 * as it goes. A direct executor or a caller-runs policy can do that work on the calling thread.
		 * Rejection or cancellation before execution does not open the iterable and produces no per-email outcomes.
		 * <p>
		 * Uses the shared-connection, first-failure and observer rules of {@link Sync#sendMailsInSimpleBatch(Iterable)}.
		 * It does not make the batch itself concurrent and does not collect receipt history. Completion succeeds after all sends and cleanup,
		 * or fails with the first failure after cleanup. Null is an immediate argument error; operational and scheduling failures are on completion.
		 * <p>
		 * Cancellation and the total timeout cover the whole batch, including admission; inline observer work is excluded from its deadline.
		 * Untouched emails have no observer outcomes. Cancellation requested by the final email's inline observer still cancels the batch
		 * without asking the source whether it is exhausted; already completed individual sends retain their successful outcomes.
		 * Lazy-source callbacks use the cooperative stop boundaries described by {@link Sync#sendMailsInSimpleBatch(Iterable)}.
		 *
		 * @param emails The lazy source of emails, in send order.
		 * @return One handle for the whole batch, without a receipt collection.
		 * @throws IllegalArgumentException If {@code emails} is {@code null}.
		 * @see Sync#sendMailsInSimpleBatch(Iterable)
		 */
		@NotNull MailSend<Void> sendMailsInSimpleBatch(Iterable<Email> emails);

		/**
		 * Run the same health check as {@link Sync#testConnection()} on this Mailer's executor. The future completes
		 * after cleanup and reports scheduling, connection or authentication failures.
		 * <p>
		 * A closing Mailer reports {@link IllegalStateException} before scheduling. If shutdown starts while the
		 * check is queued, the check skips the connection. When the executor refuses a task, the future reports
		 * {@link MailSendRejectedException} and retains the original rejection from a borrowed executor.
		 * <p>
		 * The check runs without send observers or a total send deadline. Cancelling the future cannot abort socket
		 * I/O. Use the provider's connection and read timeouts to bound those waits.
		 *
		 * @return Completion of the full connection test, or its failure.
		 */
		@NotNull CompletableFuture<Void> testConnection();

		/**
		 * Schedules the unauthenticated equivalent of {@link Sync#probeConnection()} on this Mailer's executor.
		 * @return A report after cleanup; scheduling or shutdown failures complete the future exceptionally.
		 * @see #probeConnection(boolean)
		 */
		@NotNull CompletableFuture<SmtpConnectionReport> probeConnection();

		/**
		 * Schedules the dedicated connection inspection described by {@link Sync#probeConnection(boolean)}.
		 * Connection failures are returned as safe reports; scheduling or Mailer-shutdown failures complete the future exceptionally.
		 * As with {@link #testConnection()}, a closing Mailer reports {@link IllegalStateException} before scheduling.
		 * An executor rejection reports {@link MailSendRejectedException} and retains the original cause.
		 * Timing in the report starts when execution begins, excluding executor queue time. Cancelling this future does not abort network I/O;
		 * configure the provider's connection/read timeouts. No send observers or total send deadlines are involved.
		 *
		 * @param authenticate Whether this probe should test configured credentials.
		 * @return The report after dedicated transport/proxy cleanup is attempted.
		 */
		@NotNull CompletableFuture<SmtpConnectionReport> probeConnection(boolean authenticate);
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
		 * Use this when you have more emails ready than you want to keep in memory. For example, a newsletter
		 * dispatcher can stop reading its mailing list as soon as the Mailer runs out of room.
		 * <p>
		 * The built-in executor can accept another operation if a worker or a waiting place is available
		 * and nobody is ahead of you. A cancelled send can still hold a place while it
		 * {@link AsyncQueueSnapshot#getPendingCompletionCount() waits for reporting}.
		 * With the default unbounded queue, even a busy Mailer can take more work
		 * until it starts closing. Another caller can take the last place after you check. If preparing an
		 * email is expensive, you can {@link Async#sendReservation() reserve a place} first.
		 *
		 * @return whether the built-in executor could admit a new operation immediately
		 * @throws IllegalStateException if you supplied the send executor and control admission yourself
		 * @see CapacityListenerBuilder#onAsyncCapacity(Runnable)
		 */
		boolean hasAsyncCapacity();

		/**
		 * Say login codes and newsletters share a queue. You can leave both in the queue while every SMTP
		 * connection is busy, then pick the most urgent email when a pool has room.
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
		 * Use this when you want the Mailer to wake your dispatcher as soon as it has room for more work.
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
		 * @throws IllegalStateException if the Mailer has closed admission
		 */
		@NotNull CapacityListenerBuilder listener();
	}

	/**
	 * Runs caller-managed send logic while one SMTP connection is open.
	 * <p>
	 * Use this API when the caller owns the source queue and needs to run work between successful sends, for example marking a database-backed message
	 * as sent before fetching the next pending message:
	 * <pre>{@code
	 * mailer.withOpenConnection(sender -> {
	 *     while (database.hasMorePendingMails()) {
	 *         PersistentMail mail = database.nextPendingMail();
	 *         sender.sendMail(mail.toEmail());
	 *         database.setPending(mail, false);
	 *     }
	 * });
	 * }</pre>
	 * Without configured failover, Simple Java Mail opens a dedicated connection outside the pool and closes it when the callback returns or fails.
	 * With failover configured, initial acquisition follows that route and retains a lease from the selected pool when the batch-module is available;
	 * otherwise it owns a direct connection. The callback runs once, pinned to that connection. Cleanup releases or invalidates a lease rather than
	 * necessarily closing its socket. A live lease counts against pool capacity even during application work between sends.
	 * If a deadline aborts the pooled connection just as the server accepts an email, that receipt still stands.
	 * Leave the callback and open a new connection for the remaining emails. The sender rejects further calls on the aborted lease.
	 * Do not wait inside the callback for an independent send that needs the same exhausted pool; use this callback's sender or finish the scope first.
	 * The delegate does not queue emails and does not run asynchronously. Each {@link MailSender#sendMail(Email)} call
	 * applies the same defaults, validation, MIME conversion, and transport mode behavior as {@link Sync#sendMail(Email)}.
	 * Use the receipt returned by {@link MailSender#sendMail(Email)} when caller code needs the SMTP submission result before checkpointing.
	 * Use the sender only on the callback's thread and while the callback is running. Calls from another thread or after the callback ends are rejected;
	 * use {@link #async()} for independent asynchronous sends rather than passing the scoped sender to an executor.
	 * A custom mailer cannot be used with this API because Simple Java Mail does not own the underlying connection in that configuration.
	 * A configured total timeout applies separately to opening the connection and to each send, not to application work between sends or final scope cleanup.
	 *
	 * @param openConnectionCallback The caller-managed send logic to run while the SMTP connection is open.
	 * @param <E>                    The checked exception type the callback may throw.
	 * @throws E             Any checked exception thrown by caller code.
	 * @throws MailException Can be thrown if opening the SMTP connection fails, an email isn't valid, or sending fails.
	 */
	<E extends Exception> void withOpenConnection(@NotNull OpenConnectionCallback<E> openConnectionCallback) throws E;

	/**
	 * Previews how this Mailer prepares the supplied {@link Email}, without opening an SMTP connection.
	 * <p>
	 * For a composed email, defaults and overrides are applied to a separate effective Email, ordinary client-side validation runs, the complete MIME
	 * message is rendered, configured S/MIME, OpenPGP and DKIM processing runs, and the final encoded size is checked against the configured maximum. For
	 * an exact email, those transforming steps are deliberately bypassed: its explicit envelope is validated, its authoritative EML is parsed without
	 * alteration, and its supplied byte length is checked against the configured maximum. The returned snapshot
	 * exposes the effective Email, defensive EML bytes, encoded size, Message-ID and transport envelope addresses.
	 * This offline preview uses the Mailer you call. It does not choose a cluster or failover destination; an actual send through another member
	 * can therefore apply different defaults, overrides, validation or security settings.
	 * <p>
	 * <strong>When to use:</strong> choose rehearsal when the caller will inspect or retain any of those prepared facts, for example for a preview, EML
	 * export, size diagnostics or transport-envelope inspection. A successful rehearsal already performs the same preparation and checks as
	 * {@link #validate(Email)}; do not call {@code validate(email)} before this method, because that prepares the message twice. Use
	 * {@code validate(email)} instead when the caller needs only a success-or-exception gate and will discard the prepared result.
	 * <p>
	 * The supplied Email is not changed. A later send prepares a composed message again, so generated dates, MIME boundaries, Message-IDs and
	 * cryptographic output can differ unless the caller fixes those inputs. Exact email is the exception: its authoritative bytes remain identical.
	 * To keep the version you inspected for a later send, pass the full rehearsal to
	 * {@link org.simplejavamail.api.integration.MailIntegration#finalizeForQueue(MailRehearsal) mail.integration().finalizeForQueue(rehearsal)}.
	 * <p>
	 * Rehearsal and validation remain available while this Mailer is closing and after it has closed. Each preparation retains this Mailer's
	 * rules and a stable view of its MIME settings. Open calls observe effective Session settings; calls during or after shutdown use the view
	 * retained when shutdown began. Reusing the sending Session with another Mailer cannot change these preparations.
	 * Preparation itself does not delay sending-resource cleanup. Work explicitly run inside an accepted send or on this Mailer's owned executor
	 * still follows that enclosing lifetime. Keep borrowed content available and stable until its preparation finishes.
	 *
	 * @param email The email to rehearse with this mailer's configuration.
	 * @return The immutable result of this preparation.
	 * @throws MailException If validation, MIME construction or security processing fails.
	 * @throws EmailTooBigException If the final encoded message exceeds the configured maximum size.
	 * @see #rehearse(Email, boolean)
	 * @see #validate(Email)
	 */
	@NotNull
	MailRehearsal rehearse(Email email) throws MailException;

	/**
	 * Prepares the supplied {@link Email} without opening an SMTP connection, with control over expensive final-message processing.
	 * <p>
	 * For a composed email, defaults, overrides, ordinary validation and base MIME construction always run. When
	 * {@code processSecurityAndValidateSize} is {@code true},
	 * configured S/MIME, OpenPGP and DKIM processing also runs and the final encoded size is checked. When it is {@code false}, the returned bytes and
	 * encoded size describe the unsecured base MIME message and the configured maximum size is not enforced. All other snapshot fields remain available.
	 * Exact email is never transformed in either mode; the flag controls only validation of its supplied byte length against the configured maximum.
	 * Automatically reused confidential reply/forward content retains its output safeguard in either mode. Without deliberate helper permission,
	 * unsecured base output is refused. A helper-required draft with encryption configured must use secured rehearsal even when disclosure permission
	 * was supplied: that permission does not authorize skipping configured encryption.
	 * Neither mode invokes transport-mode logging or a custom mailer.
	 * Both use this Mailer's configuration, without selecting or validating a future cluster/failover route.
	 * Both remain available during and after sending-resource shutdown, with the lifetime and retained MIME settings described by
	 * {@link #rehearse(Email)}.
	 * <p>
	 * Choose this result-returning overload instead of {@link #validate(Email, boolean)} when the caller needs the base or final EML, size, effective
	 * Email, Message-ID or envelope facts. A successful call has already validated to the requested depth.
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
	 * Checks whether the supplied {@link Email} can be prepared for sending through this mailer, without opening an SMTP connection.
	 * <p>
	 * <strong>When to use:</strong> choose this method when the caller needs only a success-or-exception gate, such as rejecting an invalid request or
	 * asserting in a test that this Mailer can prepare the message. It delegates to {@link #rehearse(Email)} and discards that method's snapshot; it is
	 * not a cheaper or less thorough preparation path. If the caller needs the effective Email, EML bytes, size, Message-ID or envelope addresses, call
	 * {@code rehearse(email)} directly instead of validating first.
	 * <p>
	 * For composed email, the mailer's defaults and overrides are applied first. In normal validation mode this method then:
	 * <ul>
	 *     <li>requires a From recipient and at least one To, Cc or Bcc recipient;</li>
	 *     <li>rejects encoded-word content in address fields and applies the mailer's configured {@link com.sanctionco.jmail.EmailValidator}, if any;</li>
	 *     <li>scans the subject, headers, address fields, attachment metadata and embedded-image metadata for CRLF injection.</li>
	 *     <li>builds the complete MIME message, including configured S/MIME, OpenPGP and DKIM processing;</li>
	 *     <li>checks the final encoded message size against the configured maximum, if any.</li>
	 * </ul>
	 * Completeness here means a sender and recipient; an empty subject or body is permitted.
	 * Address validation includes typed delivery-recipient overrides supplied through {@code withOverrideReceivers(...)} as well as visible
	 * typed recipients. Raw custom To/Cc/Bcc headers remain an expert escape from mailbox validation; general header injection scanning and
	 * mandatory configuration locks still apply.
	 * Exact email instead requires canonical, parseable EML and at least one explicit SMTP-envelope recipient. It deliberately bypasses mailer defaults,
	 * overrides, composed-content validation, and configured security processing; full validation checks the supplied byte length against the configured
	 * maximum without changing the message.
	 * <p>
	 * The supplied Email is not changed. Validation creates a separate governed Email and MIME message for composed mail; exact mail retains its original
	 * Email and bytes. Sending still performs its own size check. When all client validation is disabled, ordinary validation findings are logged instead
	 * of being thrown, but MIME construction, security processing, encoded-size failures, and exact-mail invariants still fail this rehearsal.
	 *
	 * Returns normally after {@link #rehearse(Email)} succeeds; invalid preparation is reported by exception.
	 * This preparation remains available during and after sending-resource shutdown under the same retained settings as rehearsal.
	 *
	 * @param email The email to validate with this mailer's configuration.
	 * @throws MailException If validation, MIME construction or security processing fails.
	 * @throws EmailTooBigException If the final encoded message exceeds the configured maximum size.
	 * @see com.sanctionco.jmail.EmailValidator
	 * @see #rehearse(Email)
	 */
	void validate(Email email) throws MailException;

	/**
	 * Checks whether the supplied {@link Email} can be prepared for sending through this mailer, with control over expensive final-message processing.
	 * <p>
	 * For a composed email, defaults, overrides, ordinary validation and base MIME construction always run. When
	 * {@code processSecurityAndValidateSize} is {@code true},
	 * configured S/MIME, OpenPGP and DKIM processing also runs and the final encoded message size is checked. When it is {@code false}, validation stops
	 * after constructing the unsecured base MIME message and does not enforce the configured maximum size.
	 * Exact email is never transformed in either mode; the flag controls only its supplied-byte size check.
	 * <p>
	 * Neither mode opens an SMTP connection or changes the supplied Email.
	 * Use this success-or-exception overload when the caller does not need the prepared result. If it needs any result fields, call
	 * {@link #rehearse(Email, boolean)} directly; validating first would prepare the message twice.
	 *
	 * Returns normally after {@link #rehearse(Email, boolean)} succeeds; invalid preparation is reported by exception.
	 * Both modes remain available during and after sending-resource shutdown under the same retained settings as rehearsal.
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
	 * Releases the resources owned by this {@link Mailer}. This initiates an orderly shutdown of an internally created executor service and, when the
	 * {@value org.simplejavamail.internal.modules.BatchModule#NAME} is present, closes the connection pool registered for this Mailer's {@link Session}.
	 * <p>
	 * New sends are rejected, accepted sends are drained, and connection pools close afterwards. This includes blocking sends and this Mailer's sends on
	 * a caller-owned executor, but not arbitrary work on that executor. Inspect individual completions for their results; a successful close does not
	 * mean every email succeeded. Inline observers and observer handoffs are drained; offloaded callbacks are not. Graceful close is not cancellation.
	 * A running connection test or probe also finishes before cleanup. Calling this blocking method
	 * from a send, an inline observer or a running connection check on this Mailer would wait for itself and is rejected.
	 * The same protection applies when closing a parent would shut down the privately owned Mailer doing the work.
	 * <p>
	 * Suppose another Mailer borrows this Mailer's built-in executor. If you close the borrower from a worker, its queued sends
	 * may need that very worker. Simple Java Mail refuses a blocking wait that would use the last worker needed by a borrower
	 * or make callbacks on that executor wait on one another. From a callback, use {@link #closeAsync()} and return.
	 * Wait for cleanup on an independent thread, especially when a retry or a custom executor can introduce other dependencies.
	 * <p>
	 * A connection pool might call your code while registering its workers, obtaining a token or checking
	 * or closing a connection. Another Mailer may need the same pool to finish an accepted send.
	 * In these callbacks, call {@link #closeAsync()} and return, even if you are shutting down a different
	 * Mailer. If shutdown has already finished, {@code close()} reports its result immediately.
	 * <p>
	 * Rehearsal and validation remain available during and after shutdown and do not add accepted send work. Application work explicitly placed
	 * on the owned executor, or inside an accepted send, retains that enclosing lifetime and its existing self-wait guard.
	 * <p>
	 * An executor service provided through {@link org.simplejavamail.api.mailer.config.AsyncExecutionConfig.Builder#withExecutorService(java.util.concurrent.ExecutorService)} remains caller-owned
	 * and is not shut down.
	 *
	 * @throws ExecutionException If resource cleanup fails; the original failure is retained as the cause.
	 * @throws InterruptedException If the calling thread is interrupted while waiting. Shutdown continues; interruption does not mean cleanup is complete.
	 * @throws IllegalStateException If the caller would wait for its own shutdown, the shared executor cannot safely accept
	 * the wait, or a connection pool callback tries to start or wait for unfinished shutdown.
	 * @see <a href="https://www.simplejavamail.org/sending-and-execution.html#section-mailer-lifecycle">Mailer lifecycle and resource ownership</a>
	 */
	@Override
	void close() throws ExecutionException, InterruptedException;

	/**
	 * Gracefully closes this Mailer without waiting for its accepted sends and resource cleanup to finish.
	 * <p>
	 * The returned future represents draining this Mailer's accepted sends (including those on a caller-owned executor), observer handoffs, and
	 * connection-pool cleanup. It also waits for any running connection check and termination of the built-in executor.
	 * A queued check that reaches the Mailer after shutdown begins fails before connecting. New sends are rejected as soon as shutdown begins; running
	 * work is not cancelled. A supplied executor is never shut down. Offloaded observer callbacks and their downstream processing are not awaited.
	 * It is safe to initiate cleanup from a Mailer worker, but do not wait for the returned future there: that would wait for the current task itself.
	 * Rehearsal and validation remain available and do not delay this cleanup unless application code runs them inside work this Mailer already owns.
	 * <p>
	 * In a cluster, call this method or {@link #close()} on every Mailer so every pool registration is removed. An executor service provided through
	 * {@link org.simplejavamail.api.mailer.config.AsyncExecutionConfig.Builder#withExecutorService(java.util.concurrent.ExecutorService)} remains caller-owned and is not shut down.
	 * <p>
	 * Prefer {@link #close()} for normal application lifecycle management.
	 * <p>
	 * Each call returns a separate completion view of the same cleanup operation. Cancelling or completing that view cannot interrupt cleanup,
	 * reopen this Mailer, or change what {@link #close()} waits for.
	 *
	 * @return A non-null future completed when this Mailer's graceful resource cleanup finishes, exceptionally if cleanup fails.
	 * @see <a href="https://www.simplejavamail.org/sending-and-execution.html#section-mailer-lifecycle">Mailer lifecycle and resource ownership</a>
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
