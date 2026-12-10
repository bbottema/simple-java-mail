package org.simplejavamail.springsupport;

import jakarta.mail.MessagingException;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.simplejavamail.api.integration.MailJobWorker;
import org.simplejavamail.api.mailer.MailSubmissionException;
import org.simplejavamail.api.mailer.MailSubmissionReceipt;
import org.springframework.context.annotation.AnnotationConfigApplicationContext;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.support.GenericApplicationContext;
import org.springframework.integration.annotation.ServiceActivator;
import org.springframework.integration.channel.DirectChannel;
import org.springframework.integration.channel.ExecutorChannel;
import org.springframework.integration.channel.QueueChannel;
import org.springframework.integration.config.EnableIntegration;
import org.springframework.messaging.MessageHandlingException;
import org.springframework.messaging.MessageHeaders;
import org.springframework.messaging.support.ErrorMessage;
import org.springframework.messaging.support.MessageBuilder;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowable;
import static org.mockito.Mockito.mock;

class SpringMailJobEndpointTest {

	private final GenericApplicationContext context = new GenericApplicationContext();
	private final DirectChannel jobs = new DirectChannel();
	private final QueueChannel replies = new QueueChannel();
	private final MailSubmissionReceipt receipt = mock(MailSubmissionReceipt.class);

	@BeforeEach
	void startSpringContext() {
		context.registerBean("errorChannel", QueueChannel.class, () -> new QueueChannel());
		context.refresh();
	}

	@AfterEach
	void stopSpringContext() {
		context.close();
	}

	@Test
	void serviceActivatorBeanReceivesJobsAndPublishesReceiptsOnTheNamedChannel() {
		try (var application = new AnnotationConfigApplicationContext()) {
			application.getBeanFactory().registerSingleton("receipt", receipt);
			application.register(EndpointFlow.class);
			application.refresh();
			application.getBean("claimedConfirmations", DirectChannel.class).send(MessageBuilder.withPayload("invoice-42").build());
			assertThat(application.getBean("smtpReceipts", QueueChannel.class).receive(0).getPayload()).isSameAs(receipt);
		}
	}

	@Test
	void returnsTheExactReceiptToSpringsReplyChannelWithJobCorrelation() {
		connect(job -> {
			assertThat(job).isEqualTo("invoice-42");
			return receipt;
		});
		jobs.send(MessageBuilder.withPayload("invoice-42")
				.setHeader(MessageHeaders.REPLY_CHANNEL, replies).setHeader("jobId", "42").build());

		assertThat(replies.receive(0)).satisfies(reply -> {
			assertThat(reply.getPayload()).isSameAs(receipt);
			assertThat(reply.getHeaders().get("jobId")).isEqualTo("42");
		});
	}

	@Test
	void preservesTheFailureAndCapturedReceiptOnSpringsErrorPath() {
		final MailSubmissionException failure = new MailSubmissionException("One address refused", new MessagingException("450"), receipt);
		connect(job -> { throw failure; });
		final var request = MessageBuilder.withPayload("invoice-42").setHeader(MessageHeaders.REPLY_CHANNEL, replies).build();

		assertThat(catchThrowable(() -> jobs.send(request))).isInstanceOfSatisfying(MessageHandlingException.class, rejected -> {
			assertThat(rejected.getFailedMessage()).isSameAs(request);
			assertThat(rejected.getCause()).isSameAs(failure);
			assertThat(failure.getSubmissionReceipt()).containsSame(receipt);
		});
		assertThat(replies.receive(0)).isNull();
	}

	@Test
	void publishesSubmissionFailureToTheRequestsSpringErrorChannel() {
		final MailSubmissionException failure = new MailSubmissionException("Final reply unavailable", new MessagingException("EOF"), receipt);
		final QueueChannel errors = new QueueChannel();
		final ExecutorChannel dispatchedJobs = new ExecutorChannel(Runnable::run);
		dispatchedJobs.setBeanFactory(context.getBeanFactory());
		dispatchedJobs.afterPropertiesSet();
		dispatchedJobs.subscribe(endpoint(job -> { throw failure; }));

		final var request = MessageBuilder.withPayload("invoice-42")
				.setHeader(MessageHeaders.REPLY_CHANNEL, replies).setHeader(MessageHeaders.ERROR_CHANNEL, errors).build();
		dispatchedJobs.send(request);

		assertThat(errors.receive(0)).isInstanceOfSatisfying(ErrorMessage.class, error -> {
			assertThat(error.getPayload()).isInstanceOfSatisfying(MessageHandlingException.class, rejected -> {
				assertThat(rejected.getFailedMessage()).isSameAs(request);
				assertThat(rejected.getCause()).isSameAs(failure);
			});
			assertThat(failure.getSubmissionReceipt()).containsSame(receipt);
		});
		assertThat(replies.receive(0)).isNull();
	}

	@Test
	void rejectsTheWrongPayloadTypeBeforeInvokingTheWorker() {
		connect(job -> { throw new AssertionError("Worker was invoked with a wrong payload"); });
		final var request = MessageBuilder.withPayload(42).setHeader(MessageHeaders.REPLY_CHANNEL, replies).build();

		assertThat(catchThrowable(() -> jobs.send(request))).isInstanceOf(MessageHandlingException.class).hasMessageContaining(String.class.getName());
		assertThat(replies.receive(0)).isNull();
	}

	private void connect(final MailJobWorker<String> worker) {
		jobs.subscribe(endpoint(worker));
	}

	private SpringMailJobEndpoint<String> endpoint(final MailJobWorker<String> worker) {
		final var handler = SpringMailJobEndpoint.forWorker(String.class, worker);
		handler.setBeanFactory(context.getBeanFactory());
		handler.afterPropertiesSet();
		return handler;
	}

	@Configuration(proxyBeanMethods = false)
	@EnableIntegration
	static class EndpointFlow {
		@Bean DirectChannel claimedConfirmations() { return new DirectChannel(); }
		@Bean QueueChannel smtpReceipts() { return new QueueChannel(); }

		@Bean
		@ServiceActivator(inputChannel = "claimedConfirmations")
		SpringMailJobEndpoint<String> sendConfirmation(final MailSubmissionReceipt receipt) {
			final var endpoint = SpringMailJobEndpoint.forWorker(String.class, job -> {
				assertThat(job).isEqualTo("invoice-42");
				return receipt;
			});
			endpoint.setOutputChannelName("smtpReceipts");
			return endpoint;
		}
	}
}
