package testutil;

import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;
import org.simplejavamail.api.email.EmailPopulatingBuilder;
import org.simplejavamail.api.email.Recipient;
import org.simplejavamail.recipient.internal.RecipientsBuilderImpl;

import java.io.InputStream;
import java.util.Collection;

import static org.simplejavamail.converter.EmailConverter.emlToEmailBuilder;
import static org.simplejavamail.converter.EmailConverter.outlookMsgToEmailBuilderWithOutlookData;
import static org.simplejavamail.internal.util.Preconditions.checkNonEmptyArgument;

public class EmailHelper {

	@NotNull
	public static Collection<Recipient> parsedRecipients(@Nullable String name, boolean fixedName,
			@Nullable jakarta.mail.Message.RecipientType recipientType, @NotNull String @NotNull ... oneOrMoreAddressesEach) {
		return new RecipientsBuilderImpl()
				.withRecipients(name, fixedName, recipientType, oneOrMoreAddressesEach)
				.buildRecipients();
	}

	public static EmailPopulatingBuilder readOutlookMessage(final String filePath) {
		InputStream resourceAsStream = EmailHelper.class.getClassLoader().getResourceAsStream(filePath);
		return outlookMsgToEmailBuilderWithOutlookData(checkNonEmptyArgument(resourceAsStream, "resourceAsStream")).getEmailBuilder();
	}

	public static EmailPopulatingBuilder readEmlMessage(final String filePath) {
		InputStream resourceAsStream = EmailHelper.class.getClassLoader().getResourceAsStream(filePath);
		return emlToEmailBuilder(checkNonEmptyArgument(resourceAsStream, "resourceAsStream"));
	}
}
