package org.simplejavamail.internal.util;

import jakarta.mail.Address;
import jakarta.mail.internet.AddressException;
import jakarta.mail.internet.HeaderTokenizer;
import jakarta.mail.internet.InternetAddress;
import jakarta.mail.internet.ParseException;
import org.jetbrains.annotations.ApiStatus;
import org.jetbrains.annotations.Nullable;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

/** Expand explicit Jakarta Mail groups in place in the delivery order, leaving header addresses intact. */
@ApiStatus.Internal
public final class SmtpMailboxes {
	private SmtpMailboxes() { }

	/** A null result keeps the original address. An empty group contributes no SMTP recipients. */
	public static InternetAddress @Nullable [] groupMembers(final Address address) throws AddressException {
		return address instanceof InternetAddress ? groupMembers(((InternetAddress) address).getAddress()) : null;
	}

	public static InternetAddress @Nullable [] groupMembers(@Nullable final String address) throws AddressException {
		if (address == null || (address.indexOf(':') < 0 && address.indexOf(';') < 0)) {
			return null;
		}
		// getGroup alone takes everything before the first colon as the name, even a preceding mailbox.
		// Parse the whole entry first. This also separates trailing comments and quoted mailbox punctuation.
		final InternetAddress[] entries = InternetAddress.parse(address, true);
		if (entries.length != 1) {
			throw new AddressException("Supply one mailbox or one named address group per recipient.");
		}
		final InternetAddress group = entries[0];
		if (!group.getAddress().endsWith(";")) {
			// A comment in an unterminated group's label can cause the list parser to return just that label.
			checkRetainedMailboxes(address, entries, false);
			return null;
		}
		return parseMembers(address, group.getAddress());
	}

	/** Jakarta Mail can stop at a comment or closing angle bracket and still return a valid mailbox. */
	public static void checkParsedList(final String original, final InternetAddress[] entries) throws AddressException {
		if (original.indexOf(':') >= 0 || original.indexOf('(') >= 0 || original.indexOf('>') >= 0) {
			checkRetainedMailboxes(original, entries, true);
		}
	}

	private static void checkRetainedMailboxes(final String source, final InternetAddress[] entries,
			final boolean groupsAllowed) throws AddressException {
		final List<String> retained = new ArrayList<>();
		for (InternetAddress entry : entries) {
			appendAddressTokens(retained, entry.getAddress(), groupsAllowed);
		}
		final List<String> supplied = new ArrayList<>();
		appendAddressTokens(supplied, source, groupsAllowed);
		if (!retained.equals(supplied)) {
			throw new AddressException("Separate the mailboxes with commas and end each named group with a semicolon.");
		}
	}

	/** Compare the address text that survived parsing. A local mailbox such as "auditor" has no @ to count.
	 * HeaderTokenizer skips comments and keeps quoted punctuation together. Only an angle address can replace a display name. */
	private static void appendAddressTokens(final List<String> result, final String text, final boolean groupsAllowed)
			throws AddressException {
		final HeaderTokenizer tokens = new HeaderTokenizer(text);
		boolean domainLiteral = false;
		boolean angleAddress = false;
		int entryStart = result.size();
		try {
			for (var token = tokens.next(); token.getType() != HeaderTokenizer.Token.EOF; token = tokens.next()) {
				final int type = token.getType();
				if (type == '[') {
					domainLiteral = true;
				} else if (type == ']') {
					domainLiteral = false;
				}
				if (angleAddress && !domainLiteral && type == '>') {
					angleAddress = false;
				} else if (domainLiteral || angleAddress) {
					result.add(token.getValue());
				} else if (type == '<') {
					result.subList(entryStart, result.size()).clear();
					angleAddress = true;
				} else if (type == ',') {
					entryStart = result.size();
				} else if (!groupsAllowed && (type == ':' || type == ';')) {
					throw new AddressException("Supply a complete named address group ending in a semicolon.");
				} else {
					result.add(token.getValue());
					if (type == ':' || type == ';' || type == '@') {
						// Never discard an earlier mailbox as part of an unquoted display name.
						entryStart = result.size();
					}
				}
			}
		} catch (AddressException incomplete) {
			throw incomplete;
		} catch (ParseException malformed) {
			throw new AddressException("Cannot parse the address group.");
		}
	}

	private static InternetAddress[] parseMembers(final String original, final String group) throws AddressException {
		// The Jakarta list parser ignores extra separators. A single recipient may only have comments and whitespace around it.
		try {
			final String entry = skipLeadingComments(original);
			if (!entry.startsWith(group) || new HeaderTokenizer(entry.substring(group.length())).next().getType() != HeaderTokenizer.Token.EOF) {
				throw new AddressException("Supply one named address group without list separators.");
			}
			// A quoted group name may itself contain a colon. getGroup() would split at that colon.
			final HeaderTokenizer name = new HeaderTokenizer(group);
			HeaderTokenizer.Token token = name.next();
			boolean named = false;
			while (token.getType() != ':' && token.getType() != HeaderTokenizer.Token.EOF) {
				if (token.getType() == '@' || token.getType() == '<' || token.getType() == '>') {
					throw new AddressException("Separate the mailbox from the group or quote the group name.");
				}
				named |= !token.getValue().isBlank();
				token = name.next();
			}
			final String contents = name.getRemainder();
			if (!named || contents == null) {
				throw new AddressException("Give the address group a name before the colon or supply individual mailboxes.");
			}
			return parseMemberList(contents.substring(0, contents.length() - 1));
		} catch (AddressException invalidGroup) {
			throw invalidGroup;
		} catch (ParseException malformed) {
			throw new AddressException("Cannot parse the address group.");
		}
	}

	/** Even strict header parsing can discard an address after a comment or angle address if a comma is missing. */
	private static InternetAddress[] parseMemberList(final String contents) throws AddressException {
		final InternetAddress[] members = InternetAddress.parseHeader(contents, true);
		for (InternetAddress member : members) {
			if (member.getAddress().endsWith(";")) {
				throw new AddressException("Address groups cannot contain other groups. Supply individual mailboxes.");
			}
		}
		checkRetainedMailboxes(contents, members, false);
		return members;
	}

	private static String skipLeadingComments(final String text) throws ParseException {
		final String entry = text.stripLeading();
		if (!entry.startsWith("(")) {
			return entry;
		}
		final HeaderTokenizer tokens = new HeaderTokenizer(entry, HeaderTokenizer.RFC822, false);
		String remaining = entry;
		while (tokens.next().getType() == HeaderTokenizer.Token.COMMENT) {
			remaining = tokens.getRemainder();
		}
		return remaining == null ? "" : remaining.stripLeading();
	}

	public static Address[] expand(final Address[] addresses) throws AddressException {
		return resolve(addresses).addresses();
	}

	/** Preserve the position in the original SPI list alongside every mailbox used in an SMTP command. */
	public static Resolved resolve(final Address[] addresses) throws AddressException {
		List<Address> expanded = null;
		final List<Integer> positions = new ArrayList<>();
		for (int index = 0; index < addresses.length; index++) {
			final Address address = addresses[index];
			final InternetAddress[] members = groupMembers(address);
			if (members != null) {
				if (expanded == null) {
					expanded = new ArrayList<>(addresses.length);
					expanded.addAll(Arrays.asList(addresses).subList(0, index));
					for (int previous = 0; previous < index; previous++) {
						positions.add(previous);
					}
				}
				for (InternetAddress member : members) {
					expanded.add(member);
					positions.add(index);
				}
			} else if (expanded != null) {
				expanded.add(address);
				positions.add(index);
			}
		}
		return new Resolved(expanded == null ? addresses : expanded.toArray(new Address[0]), positions);
	}

	/** A view local to one operation. Ordinary address lists retain their original array and order. */
	public static final class Resolved {
		private final Address[] addresses;
		private final List<Integer> positions;

		private Resolved(final Address[] addresses, final List<Integer> positions) {
			this.addresses = addresses;
			this.positions = positions;
		}

		public Address[] addresses() {
			return addresses;
		}

		public int sourceIndex(final int mailboxIndex) {
			return positions.isEmpty() ? mailboxIndex : positions.get(mailboxIndex);
		}
	}
}
