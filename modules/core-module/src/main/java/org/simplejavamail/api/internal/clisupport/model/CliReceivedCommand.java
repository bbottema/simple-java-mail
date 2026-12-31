package org.simplejavamail.api.internal.clisupport.model;

import lombok.Builder;
import lombok.Getter;
import org.simplejavamail.api.email.Recipient;

import java.util.List;

/** Only the ordered builder options participate in a reusable Mailer's profile. */
@Getter
@Builder
public final class CliReceivedCommand {
	private final CliCommandType matchedCommand;
	private final List<CliReceivedOptionData> receivedOptions;
	private final boolean authenticationRequested;
	private final boolean allRoutes;
	private final String sender;
	private final List<Recipient> recipients;
}
