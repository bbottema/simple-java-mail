package org.simplejavamail.email.internal;

import jakarta.mail.Message.RecipientType;
import org.jetbrains.annotations.ApiStatus;
import org.simplejavamail.api.email.Recipient;

import java.io.Serializable;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.function.Predicate;

import static java.util.stream.Collectors.toList;
import static java.util.stream.Collectors.toUnmodifiableSet;

/** Delivery obligations that must travel with an Email even when a converter stages its content on a copy. */
@ApiStatus.Internal
public final class SubmissionRestrictions implements Serializable {
    private static final long serialVersionUID = 1L;
    private static final SubmissionRestrictions NONE = new SubmissionRestrictions(false, List.of());

    private final boolean notificationRequired;
    private final List<Recipient> archives;
    // Header suppression applies to the whole mailbox. Delivery preserves individual occurrences.
    private final Set<String> envelopeOnlyBcc;

    private SubmissionRestrictions(final boolean notificationRequired, final List<Recipient> archives) {
        this.notificationRequired = notificationRequired;
        this.archives = List.copyOf(archives);
        this.envelopeOnlyBcc = archives.stream().map(Recipient::getAddress).collect(toUnmodifiableSet());
    }

    public static SubmissionRestrictions none() {
        return NONE;
    }

    /** Template selection has already removed duplicates. Keep each surviving copy in envelope order. */
    public SubmissionRestrictions withSelectedArchives(final List<Recipient> overrides, final List<Recipient> defaults) {
        if (overrides.isEmpty() && defaults.isEmpty()) {
            return this;
        }
        final List<Recipient> combined = new ArrayList<>(overrides);
        combined.addAll(archives);
        combined.addAll(defaults);
        return new SubmissionRestrictions(notificationRequired, combined);
    }

    /** A later Bcc name lock changes the selected archive values and their carried requirement together. */
    public SubmissionRestrictions withArchiveDisplayName(final String name) {
        if (archives.isEmpty()) {
            return this;
        }
        final List<Recipient> renamed = new ArrayList<>(archives.size());
        for (final Recipient archive : archives) {
            renamed.add(new Recipient(name, archive.getAddress(), archive.getType(),
                    archive.getSmimeCertificate(), archive.getDeliveryStatusNotificationNotifyOptions()));
        }
        return new SubmissionRestrictions(notificationRequired, renamed);
    }

    /** Restore obligations recorded before the archive's individual recipient settings were retained. */
    public static SubmissionRestrictions fromLegacyFields(final boolean requireNotification, final Set<String> archiveAddresses) {
        return new SubmissionRestrictions(requireNotification, archiveAddresses.stream()
                .map(address -> new Recipient(null, address, RecipientType.BCC, null)).collect(toList()));
    }

    /** The same mailbox can be locked twice. Only additional required occurrences need a new preference. */
    public SubmissionRestrictions withLocalArchives(final List<Recipient> recipients, final List<Recipient> required) {
        if (required.isEmpty()) {
            return this;
        }
        // Each earlier requirement already satisfies one occurrence of the local lock.
        final List<Recipient> missing = new ArrayList<>(required);
        for (final Recipient inherited : archives) {
            takeMatchingMailbox(missing, inherited);
        }

        // Match carried preferences to their own Bcc occurrences first. A different Bcc for the same
        // mailbox can satisfy an extra local copy, but cannot take the carried copy's place.
        final List<Recipient> carried = new ArrayList<>(archives);
        final List<Recipient> selected = new ArrayList<>();
        for (final Recipient recipient : recipients) {
            if (!RecipientType.BCC.equals(recipient.getType())) {
                continue;
            }
            if (carried.remove(recipient)) {
                selected.add(recipient);
            } else if (takeMatchingMailbox(missing, recipient) != null) {
                selected.add(recipient);
            }
        }
        // A visible To or Cc may already satisfy a lock. Keep its private requirement for redirection.
        selected.addAll(carried);
        selected.addAll(missing);
        return new SubmissionRestrictions(notificationRequired, inDeliveryOrder(required, selected));
    }

    private static List<Recipient> inDeliveryOrder(final List<Recipient> required, final List<Recipient> selected) {
        final List<Recipient> ordered = new ArrayList<>();
        for (final Recipient local : required) {
            ordered.add(java.util.Objects.requireNonNull(takeMatchingMailbox(selected, local), "Missing resolved archive occurrence"));
        }
        ordered.addAll(selected);
        return ordered;
    }

    public SubmissionRestrictions requiringNotification() {
        return notificationRequired ? this : new SubmissionRestrictions(true, archives);
    }

    /** Match a copy to its own notification choice before another requirement can claim the same mailbox. */
    public static void includeMissing(final List<Recipient> target, final List<Recipient> required) {
        if (required.isEmpty()) {
            return;
        }
        final List<Recipient> unmatched = new ArrayList<>(target);
        final List<Recipient> remaining = new ArrayList<>();
        for (final Recipient recipient : required) {
            final Recipient matchingCopy = takeMatchingMailbox(unmatched, recipient, candidate ->
                    candidate.getDeliveryStatusNotificationNotifyOptions().equals(recipient.getDeliveryStatusNotificationNotifyOptions()));
            if (matchingCopy == null) {
                remaining.add(recipient);
            }
        }
        // A visible recipient or an explicit delivery override can satisfy one remaining address requirement.
        for (final Recipient recipient : remaining) {
            if (takeMatchingMailbox(unmatched, recipient) == null) {
                target.add(recipient);
            }
        }
    }

    private static Recipient takeMatchingMailbox(final List<Recipient> unmatched, final Recipient required) {
        return takeMatchingMailbox(unmatched, required, candidate -> true);
    }

    private static Recipient takeMatchingMailbox(final List<Recipient> unmatched, final Recipient required,
            final Predicate<Recipient> matchesPreference) {
        for (int index = 0; index < unmatched.size(); index++) {
            final Recipient candidate = unmatched.get(index);
            if (required.getAddress().equals(candidate.getAddress()) && matchesPreference.test(candidate)) {
                return unmatched.remove(index);
            }
        }
        return null;
    }

    SubmissionRestrictions withoutNotification() {
        return notificationRequired ? new SubmissionRestrictions(false, archives) : this;
    }

    SubmissionRestrictions withoutArchiveAddresses() {
        return archives.isEmpty() ? this : new SubmissionRestrictions(notificationRequired, List.of());
    }

    boolean requiresNotification() {
        return notificationRequired;
    }

    Set<String> envelopeOnlyBcc() {
        return envelopeOnlyBcc;
    }

    public List<Recipient> archiveRecipients() {
        return archives;
    }

    private Object readResolve() {
        return archives == null ? fromLegacyFields(notificationRequired, envelopeOnlyBcc) : this;
    }
}
