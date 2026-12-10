package org.simplejavamail.springsupport;

import org.jetbrains.annotations.NotNull;
import org.simplejavamail.api.integration.MailJobWorker;
import org.simplejavamail.api.mailer.MailSubmissionReceipt;
import org.springframework.integration.handler.AbstractReplyProducingMessageHandler;
import org.springframework.messaging.Message;
import org.springframework.messaging.MessageHandlingException;

import static java.util.Objects.requireNonNull;

/** Sends the payload of a Spring Integration message with a Simple Java Mail worker and gives the flow its submission receipt. */
public final class SpringMailJobEndpoint<T> extends AbstractReplyProducingMessageHandler {

	private final Class<T> jobType;
	private final MailJobWorker<? super T> worker;

	private SpringMailJobEndpoint(final Class<T> jobType, final MailJobWorker<? super T> worker) {
		this.jobType = requireNonNull(jobType, "jobType");
		this.worker = requireNonNull(worker, "worker");
		setRequiresReply(true);
	}

	/**
	 * Creates a reply-producing handler you can register with {@code @ServiceActivator} or add to an existing Spring Integration flow.
	 * Set the handler's output channel through its setter or supply a reply channel with the request. Spring keeps request headers for correlation and
	 * routes worker failures through the flow's normal error handling. The original throwable, including any receipt, remains accessible
	 * as the failure itself or its cause. The application owns the channel, its store, its poller and its acknowledgement policy.
	 *
	 * @param <T> The payload type handled by the worker.
	 * @param jobType The type a message payload must already satisfy. Configure a Spring converter upstream when the queue delivers another type.
	 * @param worker The worker supplying the mail submission result. The application owns the worker's Mailer and manages its lifecycle.
	 * @return A Spring Integration handler to wire into the application's flow.
	 * @see MailJobWorker#send(Object)
	 */
	@NotNull
	public static <T> SpringMailJobEndpoint<T> forWorker(@NotNull final Class<T> jobType, @NotNull final MailJobWorker<? super T> worker) {
		return new SpringMailJobEndpoint<>(jobType, worker);
	}

	@Override
	protected MailSubmissionReceipt handleRequestMessage(final Message<?> request) {
		final Object payload = request.getPayload();
		if (!jobType.isInstance(payload)) {
			throw new MessageHandlingException(request, "The mail job endpoint expected a payload of type " + jobType.getName()
					+ " but received " + payload.getClass().getName() + ". Convert the payload before sending it to this endpoint.");
		}
		return worker.send(jobType.cast(payload));
	}
}
