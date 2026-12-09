# Angus SMTP PIPELINING status (#699)

The SSLEngine approach was accepted for SJM #699. Angus PR #220 is open and pending merge as of 8 December 2026. [SJM #699](https://github.com/bbottema/simple-java-mail/issues/699) · [Angus PR #220](https://github.com/eclipse-ee4j/angus-mail/pull/220)

The Angus maintainer asked to merge #251 and #252 first. #252 has merged and #251 is open. [Maintainer’s comment](https://github.com/eclipse-ee4j/angus-mail/pull/220#issuecomment-7425139608) · [#251](https://github.com/eclipse-ee4j/angus-mail/pull/251) · [#252](https://github.com/eclipse-ee4j/angus-mail/pull/252)

The patch adds opt-in PIPELINING for `MAIL FROM` and `RCPT TO`, based on the server's advertised capabilities.
`DATA` and `BDAT` remain sequential. SJM adoption and the remaining CHUNKING work are still tracked in #699.

The verification report records tested revisions, commands and retained evidence. [SSLEngine verification report](../research/699-angus-sslengine-completion-results.md)
