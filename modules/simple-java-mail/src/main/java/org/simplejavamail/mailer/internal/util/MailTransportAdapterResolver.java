package org.simplejavamail.mailer.internal.util;

import jakarta.mail.MessagingException;
import jakarta.mail.Transport;
import jakarta.mail.internet.MimeMessage;
import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;
import org.simplejavamail.api.mailer.MailFailureKind;
import org.simplejavamail.api.mailer.spi.ContentRequirement;
import org.simplejavamail.api.mailer.spi.DeliveryEnvelope;
import org.simplejavamail.api.mailer.spi.MailTransportAdapter;
import org.simplejavamail.api.mailer.spi.MailTransportProgress;
import org.simplejavamail.api.mailer.spi.MailTransportCompatibilityException;
import org.simplejavamail.api.mailer.spi.MailTransportResult;
import org.simplejavamail.api.mailer.spi.PreparedMail;
import org.simplejavamail.internal.util.MailProviderDiscovery;
import org.simplejavamail.mailer.internal.MailerException;

import java.util.ArrayList;
import java.util.List;
import java.util.ServiceLoader;
import java.util.function.Supplier;

import static java.util.Objects.requireNonNull;
import static java.util.stream.Collectors.joining;

/**
 * Selects the provider-specific submission path for an already prepared email and dispatches it on an already connected {@link Transport}.
 * <p>
 * Despite its name, this class does not resolve or manage the {@code Transport} itself. Its place in the send process is:
 * <pre>{@code
 * Mailer send / batch / open-connection API
 *     -> TransportRunner acquires and connects a Transport
 *     -> SessionBasedEmailToMimeMessageConverter creates PreparedMail
 *     -> MailTransportAdapterResolver selects the submission path and sends
 *     -> TransportRunner converts MailTransportResult to a receipt or exception
 * }</pre>
 * Transport lifecycle remains with the caller: this resolver never connects, closes, releases, or invalidates it.
 * <p>
 * The only production adapter currently shipped by Simple Java Mail is
 * {@code org.simplejavamail.internal.mailprovider.angus.AngusMailTransportAdapter}, defined in the Maven artifact
 * {@code angus-mail-provider-module} under {@code modules/angus-mail-provider-module} (JPMS module
 * {@code org.simplejavamail.mailprovider.angus}). The main {@code simple-java-mail} artifact includes that module as a runtime dependency. It recognizes
 * Angus {@code SMTPTransport} instances, applies envelope-sender and delivery-status-notification options, honors every {@link ContentRequirement}, and
 * captures the final Angus SMTP response. Other {@code MailTransportAdapter} implementations in this repository are test doubles only.
 * <p>
 * Discovery uses the standard {@link ServiceLoader} mechanism. On the classpath, the Angus adapter JAR registers its implementation in
 * {@code META-INF/services/org.simplejavamail.api.mailer.spi.MailTransportAdapter}. On the module path, {@code org.simplejavamail.core} declares {@code uses}
 * and {@code org.simplejavamail.mailprovider.angus} declares the corresponding {@code provides ... with ...}. A third-party provider adapter is discovered
 * through either of those same registrations after implementing {@link MailTransportAdapter}.
 * <p>
 * The resolver asks every discovered adapter whether it supports the concrete transport. Exactly one match receives the prepared mail; multiple matches
 * fail rather than depending on classpath order. When no adapter matches, no adapter is involved: the resolver calls the provider-neutral
 * {@link Transport#sendMessage(jakarta.mail.Message, jakarta.mail.Address[])} method directly. That fallback is permitted only for ordinary content and an
 * envelope without provider-specific options.
 * <p>
 * Adapter ambiguity and capability mismatches are detected before submission. Actual submission failures are represented by an unsuccessful
 * {@link MailTransportResult}, allowing {@link TransportRunner} to retain SMTP response and recipient details when it creates the caller-facing result.
 *
 * @see MailTransportAdapter
 * @see PreparedMail
 * @see TransportRunner
 */
final class MailTransportAdapterResolver {

    /** Discovery and capability checks precede provider entry, so even a checked exit supplies no SMTP facts. */
    private static <T> T consult(final Supplier<T> lookup) {
        try {
            return lookup.get();
        } catch (RuntimeException | Error failure) {
            throw failure;
        } catch (Throwable unexpected) {
            throw new MailerException(MailFailureKind.PREPARATION,
                    "The mail provider failed while selecting a submission path. No new submission was started.", unexpected);
        }
    }

    private static Iterable<MailTransportAdapter> discoverAdapters() {
        return consult(() -> MailProviderDiscovery.newProviders(MailTransportAdapter.class));
    }

    @NotNull
    static PreparedMail prepareForRepeatedSubmission(final Transport transport, final PreparedMail original, final MimeMessage frozen)
            throws MessagingException {
        return prepareForRepeatedSubmission(transport, original, frozen, discoverAdapters());
    }

    static PreparedMail prepareForRepeatedSubmission(final Transport transport, final PreparedMail original, final MimeMessage frozen,
            final Iterable<MailTransportAdapter> availableAdapters) throws MessagingException {
        final MailTransportAdapter adapter = selectRepeatableAdapter(transport, original, availableAdapters);
        final PreparedMail repeated;
        try {
            repeated = requireNonNull(adapter.prepareForRepeatedSubmission(transport, original, frozen), "repeatable prepared mail");
        } catch (MessagingException | RuntimeException | Error failure) {
            throw failure;
        } catch (Throwable unexpected) {
            throw new MailerException(MailFailureKind.PREPARATION,
                    "The mail provider failed while preparing repeatable content. No submission was started.", unexpected);
        }
        return withAuthoritativeEnvelope(original, repeated);
    }

    private static MailTransportAdapter selectRepeatableAdapter(final Transport transport, final PreparedMail original,
            final Iterable<MailTransportAdapter> availableAdapters) throws MailTransportCompatibilityException {
        final List<MailTransportAdapter> adapters = findSupportingAdapters(transport, availableAdapters);
        if (adapters.size() > 1) {
            throw buildAmbiguousAdapterException(transport, adapters);
        }
        if (adapters.isEmpty()) {
            throw new MailTransportCompatibilityException("Automatic retries need a provider adapter that keeps the email unchanged between attempts. "
                    + "Install a matching adapter, or call clearMailSendRetryPolicy() on the selected Mailer's builder. No message was submitted.",
                    original.getRecipients());
        }
        return adapters.get(0);
    }

    private static PreparedMail withAuthoritativeEnvelope(final PreparedMail original, final PreparedMail repeated) {
        // The hook resolves provider options, not destinations or recipients. Keep the authoritative envelope and preservation request outside it.
        return PreparedMail.builder()
            .withMimeMessage(repeated.getMimeMessage())
            .withRecipients(original.getRecipients())
            .withDeliveryEnvelope(original.getDeliveryEnvelope())
            .withContentRequirement(original.getContentRequirement() == ContentRequirement.NORMAL ? repeated.getContentRequirement() : original.getContentRequirement())
            .withLegacySmtpContentSupportEnabled(original.isLegacySmtpContentSupportEnabled())
            .build();
    }

    private MailTransportAdapterResolver() {
    }

    /**
     * Reuses discovery for the current thread-context class loader, then constructs fresh adapters and selects against this submission's transport.
     * With the standard runtime dependencies, the candidates include the Angus adapter described above. No adapter instance or match is cached.
     *
     * @param transport A transport that the caller has already acquired and connected.
     * @param preparedMail Finalized MIME content plus its SMTP-envelope and content-preservation requirements.
     * @return The adapter-neutral submission result. SMTP submission failure is returned as an unsuccessful result rather than thrown directly.
     * @throws MessagingException If adapter selection is ambiguous or no available submission path can honor the prepared mail's requirements.
     */
    @NotNull
    static MailTransportResult sendMessage(@NotNull final Transport transport,
                                           @NotNull final PreparedMail preparedMail)
            throws MessagingException {
        return sendMessage(transport, preparedMail, () -> { });
    }

    /** Charge an attempt only after local adapter selection/compatibility checks, immediately before the provider is invoked. */
    @NotNull
    static MailTransportResult sendMessage(final Transport transport, final PreparedMail preparedMail, final Runnable beforeInvocation)
            throws MessagingException {
        return sendMessage(transport, preparedMail, beforeInvocation, null);
    }

    /** Progress is optional provider evidence, never a compatibility requirement. */
    static MailTransportResult sendMessage(final Transport transport, final PreparedMail preparedMail, final Runnable beforeInvocation,
            @Nullable final MailTransportProgress progress) throws MessagingException {
        return sendMessage(transport, preparedMail, discoverAdapters(), beforeInvocation, progress);
    }

    /**
     * Selects from an explicit set of candidate adapters and performs submission. This overload separates service discovery from dispatch and provides a
     * deterministic seam for resolver tests.
     *
     * @param transport A transport that the caller has already acquired and connected.
     * @param preparedMail Finalized MIME content plus its SMTP-envelope and content-preservation requirements.
     * @param availableAdapters Candidate adapters; each is asked once whether it supports the concrete transport.
     * @return The adapter-neutral submission result. SMTP submission failure is returned as an unsuccessful result rather than thrown directly.
     * @throws MessagingException If adapter selection is ambiguous or no available submission path can honor the prepared mail's requirements.
     */
    @NotNull
    static MailTransportResult sendMessage(@NotNull final Transport transport,
                                           @NotNull final PreparedMail preparedMail,
                                           @NotNull final Iterable<MailTransportAdapter> availableAdapters)
            throws MessagingException {
        return sendMessage(transport, preparedMail, availableAdapters, () -> { });
    }

    @NotNull
    static MailTransportResult sendMessage(final Transport transport, final PreparedMail preparedMail,
            final Iterable<MailTransportAdapter> availableAdapters, final Runnable beforeInvocation) throws MessagingException {
        return sendMessage(transport, preparedMail, availableAdapters, beforeInvocation, null);
    }

    static MailTransportResult sendMessage(final Transport transport, final PreparedMail preparedMail,
            final Iterable<MailTransportAdapter> availableAdapters, final Runnable beforeInvocation,
            @Nullable final MailTransportProgress progress) throws MessagingException {
        final List<MailTransportAdapter> supportingAdapters = findSupportingAdapters(transport, availableAdapters);
        if (supportingAdapters.size() > 1) {
            throw buildAmbiguousAdapterException(transport, supportingAdapters);
        }
        if (supportingAdapters.size() == 1) {
            return sendUsingAdapter(supportingAdapters.get(0), transport, preparedMail, beforeInvocation, progress);
        }
        requireProviderNeutralContent(transport, preparedMail.getContentRequirement());
        requireProviderNeutralEnvelope(transport, preparedMail);
        return sendUsingGenericTransport(transport, preparedMail, beforeInvocation);
    }

    @NotNull
    private static List<MailTransportAdapter> findSupportingAdapters(@NotNull final Transport transport,
                                                                     @NotNull final Iterable<MailTransportAdapter> availableAdapters) {
        return consult(() -> {
            final List<MailTransportAdapter> supportingAdapters = new ArrayList<>();
            for (final MailTransportAdapter adapter : availableAdapters) {
                if (adapter.supports(transport)) {
                    supportingAdapters.add(adapter);
                }
            }
            return supportingAdapters;
        });
    }

    @NotNull
    private static MailTransportCompatibilityException buildAmbiguousAdapterException(@NotNull final Transport transport,
                                                                                       @NotNull final List<MailTransportAdapter> supportingAdapters) {
        final String adapterClassNames = supportingAdapters.stream()
                .map(adapter -> adapter.getClass().getName())
                .sorted()
                .collect(joining(", "));
        return new MailTransportCompatibilityException("Multiple mail transport adapters support "
                + transport.getClass().getName() + ": " + adapterClassNames);
    }

    @NotNull
    private static MailTransportResult sendUsingAdapter(@NotNull final MailTransportAdapter adapter,
                                                        @NotNull final Transport transport,
                                                        @NotNull final PreparedMail preparedMail, final Runnable beforeInvocation,
                                                        @Nullable final MailTransportProgress progress)
            throws MessagingException {
        requireSupportedContent(adapter, transport, preparedMail.getContentRequirement());
        requireRecipientRejectionSupport(adapter, preparedMail);
        if (preparedMail.getDeliveryEnvelope().isDeliveryStatusNotificationRequired() && !consult(adapter::supportsRequiredDeliveryStatusNotification)) {
            throw new MailTransportCompatibilityException("This send requires its delivery-notification settings to be honored, "
                    + "but the selected provider adapter does not support mandatory DSN requests. "
                    + "Use a provider adapter that supports this requirement, or remove the mandatory request, "
                    + "including any notification settings fixed by simplejavamail.locked.* properties. No message was submitted.",
                    preparedMail.getRecipients());
        }
        if (!consult(() -> adapter.supportsDeliveryEnvelope(preparedMail.getDeliveryEnvelope()))) {
            throw new MailTransportCompatibilityException(adapter.getClass().getName()
                    + " cannot send the requested SMTP envelope options. Use a matching provider adapter that supports them, "
                    + "or remove the unsupported options (such as REQUIRETLS, a fixed ENVID or recipient-specific NOTIFY preferences).",
                    preparedMail.getRecipients());
        }
        beforeInvocation.run();
        try {
            return requireNonNull(progress == null ? adapter.sendMessage(transport, preparedMail)
                    : adapter.sendMessage(transport, preparedMail, progress), "MailTransportAdapter result");
        } catch (RuntimeException | Error failure) {
            throw failure;
        } catch (Throwable unexpected) {
            // Some adapters throw the Jakarta Mail failure instead of returning it.
            // Capture its recipient facts before the invocation and its telemetry finish.
            if (unexpected instanceof MessagingException) {
                return MailTransportResult.failed((MessagingException) unexpected, null);
            }
            throw new UndeclaredProviderFailure(unexpected);
        }
    }

    private static void requireSupportedContent(@NotNull final MailTransportAdapter adapter,
                                                @NotNull final Transport transport,
                                                @NotNull final ContentRequirement contentRequirement)
            throws MailTransportCompatibilityException {
        if (!consult(() -> adapter.supportsContentRequirement(contentRequirement))) {
            throw new MailTransportCompatibilityException(adapter.getClass().getName() + " supports "
                    + transport.getClass().getName() + " but cannot honor content requirement " + contentRequirement);
        }
    }

    private static void requireRecipientRejectionSupport(final MailTransportAdapter adapter, final PreparedMail preparedMail)
            throws MailTransportCompatibilityException {
        final Boolean choice = preparedMail.getDeliveryEnvelope().getSendingToAcceptedRecipients();
        if (choice != null && !consult(adapter::supportsSendingToAcceptedRecipients)) {
            throw new MailTransportCompatibilityException("This email asks to "
                    + (choice ? "continue sending to accepted recipients" : "withhold content for everyone")
                    + " when another recipient is rejected, but the selected provider adapter does not support that choice. "
                    + "Use an adapter that supports withSendingToAcceptedRecipients(...), or clear the choice and any Email defaults/overrides supplying it. "
                    + "If it comes from simplejavamail.locked.defaults.sendtoacceptedrecipients, change or remove that locked property instead. "
                    + "No message was submitted.", preparedMail.getRecipients());
        }
    }

    private static void requireProviderNeutralContent(@NotNull final Transport transport,
                                                      @NotNull final ContentRequirement contentRequirement)
            throws MailTransportCompatibilityException {
        if (contentRequirement != ContentRequirement.NORMAL) {
            throw new MailTransportCompatibilityException("No mail transport adapter for " + transport.getClass().getName()
                    + " can honor content requirement " + contentRequirement);
        }
    }

    private static void requireProviderNeutralEnvelope(@NotNull final Transport transport,
                                                       @NotNull final PreparedMail preparedMail)
            throws MailTransportCompatibilityException {
        final DeliveryEnvelope deliveryEnvelope = preparedMail.getDeliveryEnvelope();
        if (deliveryEnvelope.getSendingToAcceptedRecipients() != null) {
            throw new MailTransportCompatibilityException("This email asks to "
                    + (deliveryEnvelope.getSendingToAcceptedRecipients() ? "continue sending to accepted recipients" : "withhold content for everyone")
                    + " when another recipient is rejected, but no provider adapter is available to apply that choice. "
                    + "Install an adapter that supports withSendingToAcceptedRecipients(...), "
                    + "or clear the choice and any Email defaults/overrides supplying it. "
                    + "If it comes from simplejavamail.locked.defaults.sendtoacceptedrecipients, change or remove that locked property instead. "
                    + "No message was submitted.", preparedMail.getRecipients());
        }
        if (deliveryEnvelope.hasProviderSpecificOptions()) {
            throw new MailTransportCompatibilityException("No mail transport adapter for " + transport.getClass().getName()
                    + " supports the requested SMTP envelope options, such as REQUIRETLS, an envelope sender or delivery-status notifications. "
                    + "Install a matching MailTransportAdapter or remove those provider-specific options", preparedMail.getRecipients());
        }
    }

    @NotNull
    private static MailTransportResult sendUsingGenericTransport(@NotNull final Transport transport,
                                                                  @NotNull final PreparedMail preparedMail, final Runnable beforeInvocation) {
        beforeInvocation.run();
        try {
            transport.sendMessage(preparedMail.getMimeMessage(), preparedMail.getRecipients());
        } catch (MessagingException failure) {
            return MailTransportResult.failed(failure, null);
        } catch (RuntimeException | Error failure) {
            throw failure;
        } catch (Throwable unexpected) {
            throw new UndeclaredProviderFailure(unexpected);
        }
        return MailTransportResult.accepted(preparedMail.getRecipients(), null);
    }

    /** The provider exited outside its contract. There is no trustworthy reply or connection state. */
    static final class UndeclaredProviderFailure extends MailerException {
        private static final long serialVersionUID = 1L;

        private UndeclaredProviderFailure(final Throwable cause) {
            super(MailFailureKind.SUBMISSION, "The mail provider failed during submission without reporting a result. "
                    + "The server may have accepted the email. Check before sending it again.", cause);
        }
    }
}
