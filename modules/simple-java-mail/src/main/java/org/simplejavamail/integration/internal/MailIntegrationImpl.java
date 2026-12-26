package org.simplejavamail.integration.internal;

import jakarta.mail.internet.MimeMessage;
import lombok.RequiredArgsConstructor;
import org.jetbrains.annotations.ApiStatus;
import org.jetbrains.annotations.NotNull;
import org.simplejavamail.api.SimpleJavaMail;
import org.simplejavamail.api.email.Email;
import org.simplejavamail.api.email.EmailPopulatingBuilder;
import org.simplejavamail.api.email.ExactEmailBuilder;
import org.simplejavamail.api.email.SmtpDeliveryEnvelope;
import org.simplejavamail.api.integration.MailIntegration;
import org.simplejavamail.api.integration.MailJobPreparationException;
import org.simplejavamail.api.integration.MailJobPreparer;
import org.simplejavamail.api.integration.MailJobProducer;
import org.simplejavamail.api.integration.MailJobWorker;
import org.simplejavamail.api.mailer.MailRehearsal;
import org.simplejavamail.api.mailer.Mailer;
import org.simplejavamail.mailer.internal.SessionBasedEmailToMimeMessageConverter;

import java.util.function.BiConsumer;
import java.util.function.Consumer;
import java.util.function.Function;

import static java.util.Objects.requireNonNull;
import static org.simplejavamail.internal.util.InterruptedIoGuard.rethrowIfInterrupted;

@ApiStatus.Internal
@RequiredArgsConstructor
public final class MailIntegrationImpl implements MailIntegration {

	private final SimpleJavaMail mail;

	/** @see MailIntegration#preparer(Function) */
	@Override
	public @NotNull <T> MailJobPreparer<T> preparer(@NotNull final Function<? super T, ? extends Email> composer) {
		requireNonNull(composer, "composer");
		return job -> {
			requireNonNull(job, "job");
			try {
				return requireNonNull(composer.apply(job), "The mail job composer must return an Email");
			} catch (final MailJobPreparationException alreadyReported) {
				throw alreadyReported;
			} catch (final RuntimeException preparationFailure) {
				rethrowIfInterrupted(preparationFailure);
				throw new MailJobPreparationException(preparationFailure);
			}
		};
	}

	/** @see MailIntegration#preparerForEditableEml(Function) */
	@Override
	public @NotNull <T> MailJobPreparer<T> preparerForEditableEml(@NotNull final Function<? super T, byte[]> eml) {
		requireNonNull(eml, "eml");
		return preparer(job -> mail.converter().fromEml(eml.apply(job)).toEmail());
	}

	/** @see MailIntegration#preparerForEditableEml(Function, BiConsumer) */
	@Override
	public @NotNull <T> MailJobPreparer<T> preparerForEditableEml(@NotNull final Function<? super T, byte[]> eml,
			@NotNull final BiConsumer<? super T, ? super EmailPopulatingBuilder> edit) {
		requireNonNull(eml, "eml");
		requireNonNull(edit, "edit");
		return preparer(job -> {
			final EmailPopulatingBuilder draft = mail.converter().fromEml(eml.apply(job)).toEmailBuilder();
			edit.accept(job, draft);
			return draft.buildEmail();
		});
	}

	/** @see MailIntegration#preparerForExactEml(Function, BiConsumer) */
	@Override
	public @NotNull <T> MailJobPreparer<T> preparerForExactEml(@NotNull final Function<? super T, byte[]> eml,
			@NotNull final BiConsumer<? super T, ? super ExactEmailBuilder> envelope) {
		requireNonNull(eml, "eml");
		requireNonNull(envelope, "envelope");
		return preparer(job -> {
			final ExactEmailBuilder exact = mail.emailBuilder().startingFromExactEml(eml.apply(job));
			envelope.accept(job, exact);
			return exact.buildEmail();
		});
	}

	/** @see MailIntegration#preparerForExactEml(Function, Function) */
	@Override
	public @NotNull <T> MailJobPreparer<T> preparerForExactEml(@NotNull final Function<? super T, byte[]> eml,
			@NotNull final Function<? super T, SmtpDeliveryEnvelope> envelope) {
		requireNonNull(envelope, "envelope");
		return preparerForExactEml(eml, (job, exact) -> exact.withDeliveryEnvelope(envelope.apply(job)));
	}

	/** @see MailIntegration#finalizeForQueue(Mailer, Email) */
	@Override
	public @NotNull Email finalizeForQueue(@NotNull final Mailer mailer, @NotNull final Email email) {
		return finalizeForQueue(mailer.rehearse(email));
	}

	/** @see MailIntegration#finalizeForQueue(MailRehearsal) */
	@Override
	public @NotNull Email finalizeForQueue(@NotNull final MailRehearsal rehearsal) {
		return QueuedEmailFinalizer.finalizeForQueue(mail, rehearsal);
	}

	/** @see MailIntegration#resolveDeliveryEnvelope(Email, MimeMessage) */
	@Override
	public @NotNull SmtpDeliveryEnvelope resolveDeliveryEnvelope(@NotNull final Email email, @NotNull final MimeMessage message) {
		return SessionBasedEmailToMimeMessageConverter.resolveDeliveryEnvelope(
				requireNonNull(email, "email"), requireNonNull(message, "message"));
	}

	/** @see MailIntegration#worker(Mailer) */
	@Override
	public @NotNull MailJobWorker<Email> worker(@NotNull final Mailer mailer) {
		return worker(mailer, Function.identity());
	}

	/** @see MailIntegration#worker(Mailer, Function) */
	@Override
	public @NotNull <T> MailJobWorker<T> worker(@NotNull final Mailer mailer, @NotNull final Function<? super T, ? extends Email> composer) {
		return bind(mailer, preparer(composer));
	}

	/** @see MailIntegration#editableEmlWorker(Mailer, Function) */
	@Override
	public @NotNull <T> MailJobWorker<T> editableEmlWorker(@NotNull final Mailer mailer, @NotNull final Function<? super T, byte[]> eml) {
		return bind(mailer, preparerForEditableEml(eml));
	}

	/** @see MailIntegration#editableEmlWorker(Mailer, Function, BiConsumer) */
	@Override
	public @NotNull <T> MailJobWorker<T> editableEmlWorker(@NotNull final Mailer mailer, @NotNull final Function<? super T, byte[]> eml,
			@NotNull final BiConsumer<? super T, ? super EmailPopulatingBuilder> edit) {
		return bind(mailer, preparerForEditableEml(eml, edit));
	}

	/** @see MailIntegration#exactEmlWorker(Mailer, Function, BiConsumer) */
	@Override
	public @NotNull <T> MailJobWorker<T> exactEmlWorker(@NotNull final Mailer mailer, @NotNull final Function<? super T, byte[]> eml,
			@NotNull final BiConsumer<? super T, ? super ExactEmailBuilder> envelope) {
		return bind(mailer, preparerForExactEml(eml, envelope));
	}

	/** @see MailIntegration#exactEmlWorker(Mailer, Function, Function) */
	@Override
	public @NotNull <T> MailJobWorker<T> exactEmlWorker(@NotNull final Mailer mailer, @NotNull final Function<? super T, byte[]> eml,
			@NotNull final Function<? super T, SmtpDeliveryEnvelope> envelope) {
		return bind(mailer, preparerForExactEml(eml, envelope));
	}

	private static <T> MailJobWorker<T> bind(final Mailer mailer, final MailJobPreparer<T> preparer) {
		requireNonNull(mailer, "mailer");
		return job -> {
			final Email email = preparer.prepare(job);
			return mailer.sync().sendMail(email);
		};
	}

	/** @see MailIntegration#producer(Function) */
	@Override
	public @NotNull <T> MailJobProducer<T> producer(@NotNull final Function<? super Email, ? extends T> save) {
		requireNonNull(save, "save");
		return email -> save.apply(requireNonNull(email, "email"));
	}

	/** @see MailIntegration#producerForVoidSave(Consumer) */
	@Override
	public @NotNull MailJobProducer<Void> producerForVoidSave(@NotNull final Consumer<? super Email> save) {
		requireNonNull(save, "save");
		return producer(email -> {
			save.accept(email);
			return null;
		});
	}
}
