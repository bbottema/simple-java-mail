package org.simplejavamail.integration.internal;

import org.jetbrains.annotations.ApiStatus;
import org.jetbrains.annotations.NotNull;
import org.simplejavamail.api.SimpleJavaMail;
import org.simplejavamail.api.email.Email;
import org.simplejavamail.api.email.EmailPopulatingBuilder;
import org.simplejavamail.api.email.ExactEmailBuilder;
import org.simplejavamail.api.integration.MailIntegration;
import org.simplejavamail.api.integration.MailJobPreparationException;
import org.simplejavamail.api.integration.MailJobProducer;
import org.simplejavamail.api.integration.MailJobWorker;
import org.simplejavamail.api.mailer.Mailer;

import java.util.function.BiConsumer;
import java.util.function.Consumer;
import java.util.function.Function;

import static java.util.Objects.requireNonNull;
import static org.simplejavamail.internal.util.InterruptedIoGuard.rethrowIfInterrupted;

@ApiStatus.Internal
public final class MailIntegrationImpl implements MailIntegration {

	private final SimpleJavaMail mail;

	public MailIntegrationImpl(@NotNull final SimpleJavaMail mail) {
		this.mail = requireNonNull(mail, "mail");
	}

	/** @see MailIntegration#worker(Mailer) */
	@Override
	public @NotNull MailJobWorker<Email> worker(@NotNull final Mailer mailer) {
		return worker(mailer, Function.identity());
	}

	/** @see MailIntegration#worker(Mailer, Function) */
	@Override
	public @NotNull <T> MailJobWorker<T> worker(@NotNull final Mailer mailer, @NotNull final Function<? super T, ? extends Email> composer) {
		requireNonNull(mailer, "mailer");
		requireNonNull(composer, "composer");
		return job -> {
			requireNonNull(job, "job");
			final Email email;
			try {
				email = requireNonNull(composer.apply(job), "The mail job composer must return an Email");
			} catch (final RuntimeException preparationFailure) {
				rethrowIfInterrupted(preparationFailure);
				throw new MailJobPreparationException(preparationFailure);
			}
			return mailer.sync().sendMail(email);
		};
	}

	/** @see MailIntegration#editableEmlWorker(Mailer, Function) */
	@Override
	public @NotNull <T> MailJobWorker<T> editableEmlWorker(@NotNull final Mailer mailer, @NotNull final Function<? super T, byte[]> eml) {
		requireNonNull(eml, "eml");
		return worker(mailer, job -> mail.converter().fromEml(eml.apply(job)).toEmail());
	}

	/** @see MailIntegration#editableEmlWorker(Mailer, Function, BiConsumer) */
	@Override
	public @NotNull <T> MailJobWorker<T> editableEmlWorker(@NotNull final Mailer mailer, @NotNull final Function<? super T, byte[]> eml,
			@NotNull final BiConsumer<? super T, ? super EmailPopulatingBuilder> edit) {
		requireNonNull(eml, "eml");
		requireNonNull(edit, "edit");
		return worker(mailer, job -> {
			final EmailPopulatingBuilder draft = mail.converter().fromEml(eml.apply(job)).toEmailBuilder();
			edit.accept(job, draft);
			return draft.buildEmail();
		});
	}

	/** @see MailIntegration#exactEmlWorker(Mailer, Function, BiConsumer) */
	@Override
	public @NotNull <T> MailJobWorker<T> exactEmlWorker(@NotNull final Mailer mailer, @NotNull final Function<? super T, byte[]> eml,
			@NotNull final BiConsumer<? super T, ? super ExactEmailBuilder> envelope) {
		requireNonNull(eml, "eml");
		requireNonNull(envelope, "envelope");
		return worker(mailer, job -> {
			final ExactEmailBuilder exact = mail.emailBuilder().startingFromExactEml(eml.apply(job));
			envelope.accept(job, exact);
			return exact.buildEmail();
		});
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
