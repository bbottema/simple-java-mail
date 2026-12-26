package org.simplejavamail.api.mailer.config;

import com.sanctionco.jmail.EmailValidator;
import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;
import org.simplejavamail.api.email.Email;
import org.simplejavamail.api.email.EmailPopulatingBuilder;
import org.simplejavamail.api.mailer.MailerGenericBuilder;

/**
 * Choose the settings a Mailer applies to outgoing messages. For example, give invoices a default
 * sender or sign every email with the same S/MIME identity. You can inspect the completed Email
 * before rendering it or handing it to the Mailer.
 */
public interface EmailGovernance {
    /**
     * @return The effective JMail address validator. Can be <code>null</code> when the mailer uses its remaining completeness, encoded-word and CRLF
     * checks without a configurable address policy.
     * @see org.simplejavamail.api.mailer.config.ValidationConfig.Builder#withEmailValidator(EmailValidator)
     * @see EmailValidator
     */
    @Nullable EmailValidator getEmailValidator();

    /**
     * @return Determines at what size Simple Java Mail should reject a MimeMessage. Useful if you know your SMTP server has a limit.
     * @see org.simplejavamail.api.mailer.config.ValidationConfig.Builder#withMaximumEmailSize(int)
     */
    @Nullable Integer getMaximumEmailSize();

    /**
     * Apply this Mailer's defaults and overrides to a new Email. The original stays unchanged.
     * The result is a composed Email, including when the supplied Email was built with
     * {@link org.simplejavamail.api.email.EmailStartingBuilder#startingFromExactEml(byte[])}. Explicit completion applies ordinary templates
     * to that Email's parsed view. The result does not guarantee the original EML bytes or the validity of signatures already on the source.
     * The supplied exact Email remains unchanged. Send, rehearse or export that original Email when its authoritative bytes must be preserved;
     * those operations bypass ordinary templates and retain the existing exact-preservation and applicable-lock contracts.
     * <p>
     * Completion chooses outgoing content, delivery requests and signing or encryption settings. MIME preparation applies
     * the protection later. The result retains the submitted message's inspection history, including any captured original
     * bytes and historical S/MIME or OpenPGP findings. Unchanged fields keep their associations. A replacement cannot
     * inherit evidence about the previous value. Inspect the original Email for a received delivery report.
     * Completion leaves that report out of the new message.
     * <p>
     * Each ordinary completion can further enrich an already-completed Email, including with another Mailer's templates. Single values resolve
     * in override, supplied, then default order, subject to the supplied Email's suppression choices. Applicable configuration locks remain
     * binding regardless of suppression or earlier completion; conflicting fixed values are rejected and mandatory additions are enforced.
     * <p>
     * Calendar method and text resolve together from one source in override, supplied, then default order. Either
     * {@link org.simplejavamail.api.email.EmailProperty#CALENDAR_METHOD} or
     * {@link org.simplejavamail.api.email.EmailProperty#CALENDAR_TEXT} excludes that template's entire calendar contribution,
     * without removing the supplied Email's calendar. Calendar transfer encoding retains its independent resolution and lock rules.
     * <p>
     * To, Cc, Bcc, Reply-To, delivery-recipient overrides, attachments and embedded images add only missing template values. New override
     * entries precede every supplied entry; new default entries follow them. Supplied duplicates and their order remain intact. Incoming
     * entries already represented by the supplied collection or an earlier template addition are skipped. Repeating the same completion
     * therefore leaves recognized entries unchanged. Headers still replace the complete value collection of each case-insensitive name,
     * and compound settings such as signing or delivery-notification policies remain whole-value choices.
     * <p>
     * Say you reuse a completed Email as a template. When the template adds a private archive recipient,
     * the address stays in the envelope and out of the Bcc header. If it supplies a mandatory notification
     * request, the request stays mandatory. A repeated archive lock keeps the selected copy's notification preference. Skipping a template value also skips the restriction it carries.
     * A requirement already carried by the submitted Email still applies while it has a shared request.
     * <p>
     * Recipients match by their complete value, including name, role, certificate and notification preferences, accounting for missing names
     * supplied by applicable locks. Explicit conflicting names still fail lock validation. Attachments and images match
     * by metadata and recognized source identity: the same resource or DataSource, the same retained library-owned path, or equal
     * library-owned byte content. Different names, descriptions, Content-IDs, MIME types or encoding choices remain distinct where applicable.
     * Duplicate detection does not read source streams, probe files or inspect arbitrary DataSource metadata. Unknown sources are retained,
     * even when their filenames look alike. This matching does not change public AttachmentResource equality.
     * <p>
     * Global and per-property suppression survives completion and copying. A reference template's own suppression does not create another
     * inheritance layer. Completion does not freeze generated MIME, Message-IDs or signing output. Frozen retry snapshots retain their
     * separate preservation contract.
     * <p>
     * Sending and rehearsing composed Emails apply governance automatically. Ordinary conversion does not: use
     * {@link org.simplejavamail.api.converter.ConfiguredEmailConverter.EmailConversion#withEmailGovernance(EmailGovernance)}
     * when an export should apply these templates. You can also call this method to inspect the governed Email without sending it.
     * <p>
     * Alternatively, you can also use {@link EmailPopulatingBuilder#buildEmailCompletedWithDefaultsAndOverrides()} or
     * {@link EmailPopulatingBuilder#buildEmailCompletedWithDefaultsAndOverrides(EmailGovernance)}.
     *
     * @param provided The email to apply the defaults and overrides to. If <code>null</code>, a new empty email will be created but will still be
     *                 populated with the defaults and overrides.
     */
    @NotNull
    Email produceEmailApplyingDefaultsAndOverrides(@Nullable Email provided);
}
