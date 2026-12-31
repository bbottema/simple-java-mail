package org.simplejavamail.mailer.internal;

import org.simplejavamail.api.email.SmtpDeliveryEnvelope;
import org.simplejavamail.api.mailer.MailDeliveryRoutePreview;
import org.simplejavamail.api.mailer.MailRouteResult;

import java.util.List;
import java.util.Optional;

final class MailDeliveryRoutePreviewImpl implements MailDeliveryRoutePreview {
    private static final long serialVersionUID = 1L;
    private final List<MailRouteResult<SmtpDeliveryEnvelope>> routes;

    MailDeliveryRoutePreviewImpl(final List<MailRouteResult<SmtpDeliveryEnvelope>> routes) {
        this.routes = List.copyOf(routes);
    }

    @Override
    public List<MailRouteResult<SmtpDeliveryEnvelope>> getRoutes() {
        return routes;
    }

    @Override
    public Optional<SmtpDeliveryEnvelope> getCommonDeliveryEnvelope() {
        if (routes.isEmpty()) {
            return Optional.empty();
        }
        final Optional<SmtpDeliveryEnvelope> first = routes.get(0).getResult();
        return first.filter(envelope -> routes.stream().allMatch(route -> first.equals(route.getResult())));
    }
}
