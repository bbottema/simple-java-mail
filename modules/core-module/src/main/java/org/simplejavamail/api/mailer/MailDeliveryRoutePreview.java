package org.simplejavamail.api.mailer;

import org.jetbrains.annotations.NotNull;
import org.simplejavamail.api.email.SmtpDeliveryEnvelope;

import java.io.Serializable;
import java.util.List;
import java.util.Optional;

/**
 * Compare what each configured route would do with one Email. A failover Mailer might add an operations
 * copy even when the primary would send only to your customer.
 * @see Mailer#previewDeliveryRoutes
 */
public interface MailDeliveryRoutePreview extends Serializable {
    /** Each captured destination, including those for which the delivery list could not be established. */
    @NotNull List<MailRouteResult<SmtpDeliveryEnvelope>> getRoutes();

    /** Present when every route resolved and agreed on the entire envelope, including notification preferences. */
    @NotNull Optional<SmtpDeliveryEnvelope> getCommonDeliveryEnvelope();
}
