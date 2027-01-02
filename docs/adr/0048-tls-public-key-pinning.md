# ADR 0048: TLS public-key pinning for SMTP relays

- Status: Accepted
- Decision date: 2027-01-01
- Target: 10.0.0
- Implementation: Implemented for 10.0.0
- Tracking: [#1006](https://github.com/bbottema/simple-java-mail/issues/1006)

## Context

A company operates several servers behind one SMTP hostname. During a key rotation, some servers
still use the current key while others already use its replacement. The company wants to approve
both keys during that transition and retire the old one when the rollout finishes.

Ordinary TLS verification checks the certificate chain and the relay hostname. The company
also wants to restrict which keys a valid certificate for that hostname may contain. Today
an application can implement that policy through a provider callback or its own TLS factory.
That leaves each application to coordinate the check across sends, pooled connections and
diagnostic probes.

## Decision drivers

- Keep pinning optional. A deployment needs a trusted way to obtain replacement keys and
  enough control over the relay's rollout to distribute them in time.
- Enforce the policy on the connection that will carry the email, before SMTP login or submission.
- Preserve existing ownership of TLS, configuration locks, pooled resources and failover routes.
- Give operators enough information to diagnose a rotation without automatically approving a key.

## Decision

### Pin the relay's own public key

Each pin identifies the public key in the relay's end-entity (leaf) certificate.
Use the SHA-256 digest of its DER-encoded Subject Public Key Info (SPKI). A relay
passes the pin check when its key matches any one of the configured pins.

Renewing a certificate with the same public key preserves the match. Rotating the key requires
the operator to distribute the replacement pin before the first server switches keys.

[SPKI fingerprint definition](https://www.rfc-editor.org/rfc/rfc7469.html#section-2.4)

### Accept fingerprints and X.509 certificates through TlsConfig

An operator may distribute fingerprints with the application's configuration.
A Java application may already have the relay certificates in a key store.
Support both starting points on `TlsConfig.Builder` so developers who have certificates can
let Simple Java Mail derive the pins.

- `withServerPublicKeyPins(String... pins)` accepts one or more complete `sha256/<Base64>` fingerprints.
- `withServerPublicKeysFromCertificates(X509Certificate... certificates)` accepts one or more JDK
  certificates and extracts the same fingerprints from their public keys. Supplying a certificate
  here grants no trust to its issuer.

Both setters replace the entire pin set, including when switching between input forms. Capture
only the fingerprints in the immutable configuration. Reject missing or malformed entries and
empty input so a configuration mistake cannot silently remove pinning.

`getServerPublicKeyPins()` exposes the same fingerprints for either input. As with other
[TLS configuration choices](0003-immutable-configuration-snapshots.md), an unset choice inherits
configuration. `clearServerPublicKeyPins()` explicitly selects an empty set and
`useConfiguredServerPublicKeyPins()` restores inheritance. The existing
[connection conflict policy](0038-connection-configuration-conflicts.md) and
[configuration locks](0025-factory-scoped-locked-configuration.md) govern replacement and clearing.

Use the fingerprint representation for properties, Spring and CLI configuration.
`simplejavamail.smtp.tls.publickeypins` accepts a semicolon-separated list and
`simplejavamail.locked.smtp.tls.publickeypins` fixes the set for that configuration. Resolve a blank declaration in the usual source order and reject it
if it wins. This prevents a missing deployment value from silently changing the policy. Named Mailers and
[daemon startup](0019-local-cli-daemon.md) follow the same rule.

A named relay needs an explicit dotted property. If a deployment supplies a recognizable named
pin variable that the loader cannot associate with exactly one declared setting, reject the
configuration and show the correct spelling. This applies to ordinary and locked lists.
[Spring](0005-spring-integration-and-boot-compatibility.md) still resolves a declared property's
value and precedence. Never infer the Mailer name by changing its case or punctuation.
If Spring maps one pin declaration to two Mailer names, reject the ambiguity even when their
current values agree. This applies to dotted configuration as well as environment variables. Report the source that supplied the setting. The [CLI](0018-cli-from-builder-contracts.md)
requires one value after a space and rejects the equals spelling in optional Mailer argument slots.

### Require TLS, certificate trust and hostname verification

A relay that omits STARTTLS can leave an opportunistic SMTP connection in plaintext.
In that case the relay presents no certificate and the Mailer has no key to check.
A configured pin set therefore requires TLS on the connection to the relay.

Require mandatory STARTTLS (`SMTP_TLS` or `SMTP_OAUTH2`) or implicit TLS (`SMTPS` or
`SMTPS_OAUTH2`). When building the Mailer, check the effective settings, including additional
Jakarta Mail properties. Reject an opportunistic configuration and explain which transport
strategies require TLS. Leave the choice of strategy and port to the caller.

A matching key is an additional requirement. Keep certificate-chain validation and hostname
verification enabled. Reject trust-all, active host-specific certificate trust exceptions and
disabled server identity checks. An organization can add its private certificate authority to
the JVM trust store and keep all three checks. A matching pin cannot excuse an expired,
untrusted or wrong-host certificate.

These requirements apply under both [connection conflict policies](0038-connection-configuration-conflicts.md),
including `ALLOW_EXPLICIT_OVERRIDES`. This follows [mandatory STARTTLS configuration
consistency](0021-mandatory-starttls-configuration-consistency.md). The Email's
[onward REQUIRETLS setting](0023-per-message-requiretls.md) remains independent.

### Share responsibility when the application supplies TLS

An application may need its own TLS factory to present a client certificate to the relay.
Allow that factory when the provider can still enforce the relay's public-key pins on the
actual connection before SMTP authentication or submission.

The application owns the trust checks inside its socket or engine factory. It must preserve
certificate-chain validation and hostname verification. Simple Java Mail rejects conflicting
settings it can observe and requires its provider to check the negotiated peer key. The peer
certificates exposed by a [Java TLS session](https://docs.oracle.com/en/java/javase/11/docs/api/java.base/javax/net/ssl/SSLSession.html#getPeerCertificates())
alone cannot establish which trust checks a custom factory performed.

Preserve the veto of an existing application verifier. Reject a combination that would displace
that verifier or permit a connection to proceed without the pin check. The Angus verifier runs
after the TLS handshake, so a client certificate may already have been exchanged by that point.

Keep the public choices and result types in core. The [provider integration](0006-optional-modules.md#feature-semantics-stay-with-the-feature-implementation)
owns the check on the negotiated TLS session. Apply explicit choices and applicable locks to a
[caller-supplied Session](0015-execution-views-and-transport-pooling.md#caller-supplied-session-baseline)
only through a supported provider path, preserving its identity and existing checks. A provider
must establish support before opening a connection that requires pins. Check the effective provider after
an approved [provider selection](0038-connection-configuration-conflicts.md). Resolve a supplied Session's
proposed settings without writing to it, then check its baseline again before applying them. A library-owned
Session can acquire its final transport during setup. Bind the verifier before publishing the registration.
Keep provider callbacks within [construction rollback](0039-explicit-configuration-resolution.md). Reject an applicable
requirement that an opaque provider or `CustomMailer` cannot enforce.

A primary and the private Mailers it builds form [one construction attempt](0039-explicit-configuration-resolution.md#complete-session-application-and-route-reservations-accepted-7-november-2026).
Finish provider selection and verify all required settings across that route before any new
registration can start warmup. This also covers a provider callback that fails while confirming
the final class after installing a verifier. Roll back the attempt and retain the original cause.
Once the route has passed these checks, a pool can warm up before another pool fails to start.
Drain the resources already started. Independently constructed Mailers keep their own lifetimes.

### Require compatible socket-factory fallback

Accepted on 1 January 2027 for 10.0.0.

A provider can correctly reject a relay key and then replace that failure while retrying the same
endpoint through a different socket factory. If the second connection fails, the application may
see only a connection outage. A pin requirement must preserve the verification rejection through
that setup path.

Reject the combination at Mailer construction when the selected provider and effective factory
settings can discard a TLS rejection this way. Name the active protocol's fallback property and
explain how to disable it. For Angus implicit TLS this is `mail.smtps.socketFactory.fallback`,
or `mail.smtp.socketFactory.fallback` when SMTP uses implicit SSL.

An omitted setting on a caller-supplied Session retains the provider's default. If that default
permits the incompatible retry, require the caller to disable it explicitly. Do not silently
rewrite supplied settings. Preserve the existing no-fallback default for custom factories on
SJM-owned Sessions and check any explicit value or lock independently. If a lock requires the
incompatible behavior, identify the lock and direct the application to its configuration owner.

Apply the restriction only to the affected pinned setup. Preserve ordinary unpinned behavior and
STARTTLS paths that cannot make that retry. An incompatible declaration is a configuration failure
before network work and cannot authorize another relay. These rules also apply to probes.

The 10.0.0 implementation can enforce this boundary with the current provider. An upstream
correction and a later relaxation for demonstrated compatible providers are separate work.
Keep the [factory ownership rules](0021-mandatory-starttls-configuration-consistency.md) and
[certificate-failure permission](0029-smtp-submission-failover.md#accepted-credentials-and-certificate-verification-choices)
binding in either case.

### Keep the pin lock independent of trust and hostname locks

A bank can centrally lock the relay's public keys while its
application supplies a TLS factory for mutual TLS. Accept the same pins in any order.
Reject attempts to clear the set or change which keys it permits.

The property `simplejavamail.locked.smtp.tls.publickeypins` fixes only the approved set. Allow the
custom factory whenever the provider can enforce that set independently on the actual connection.
The [mandatory TLS, trust and hostname requirements](#require-tls-certificate-trust-and-hostname-verification)
apply equally to ordinary and locked pins.

Apply any separate [configuration locks](0025-factory-scoped-locked-configuration.md#caller-supplied-session-settings)
on certificate trust or server identity independently. If the factory prevents Simple Java Mail
from verifying one of those locks, reject the combination and identify the specific lock in the
error. An engine declaration that the selected transport cannot use has no control over TLS.
If the provider cannot enforce the pin check itself, reject the configuration whether
the pins are locked or supplied by the application.

### Apply each destination's pins and the existing certificate-failure policy

A bank pins the keys of its own relay A and explicitly configures
a hosted failover relay B. The provider rotates B's keys on its own schedule, so the bank
requires verified TLS on B without configuring pins there.

If A presents an unexpected key, reject that connection. A confirmed pin mismatch counts as a
[certificate-verification failure](0029-smtp-submission-failover.md#accepted-credentials-and-certificate-verification-choices).
By default the send stops. With `withFailoverOnCertificateVerificationFailure(true)`, the
Mailer may try B after cleanup. B must pass its own checks. If A is simply unreachable,
the ordinary connection-availability rules apply.

The selected destination owns its pin set and connection locks, including in a pool cluster or
a nested failover route. Locking A's pins leaves B's key policy independent. An organization
requiring pinning throughout must configure and lock the pins on every eligible destination
and [restrict the permitted routes](0025-factory-scoped-locked-configuration.md#accepted-addendum-delegation-to-approved-failover-mailers-2026-10-07).

Retain the certificate-failure classification in shared recovery history and apply each
invoking Mailer's permissions to it. Malformed configuration, lock conflicts and missing
provider support stop the operation. Only a confirmed comparison can establish a mismatch.
Once submission starts, [retries stay with the selected Mailer](0030-safe-bounded-mail-send-retries.md#keep-the-selected-destination-and-prepared-content).
Any fresh connection for a retry must satisfy that Mailer's pins.

### Report the observed key and the pin check separately

During a rotation an operator needs to see which key a relay presented, including before
the first pin is configured and when a replacement key fails the pin check. Use the existing
[connection and recipient probes](0020-dedicated-smtp-connection-diagnostics.md).
Each route reports only what its own connection observed.

A probe that silently drops a TLS restriction can succeed where a send would fail. Both types of
probe must check the final private copy before connecting, including when no pins were configured.
A changed TLS policy gives a setup failure. It provides no verdict on the key or the recipients.
Keep the caller's custom property behavior during copying. As specified in
[ADR 0020](0020-dedicated-smtp-connection-diagnostics.md), check the completed provider setup
after the last diagnostic write. A matching relay key cannot compensate for a different endpoint
or TLS policy. This check also applies to connections without pins.

Expose two facts through `SmtpTlsDetails`. `getServerPublicKeyPin()` returns the full
`sha256/<Base64>` fingerprint when available. `getPublicKeyPinningStatus()` returns a
`PublicKeyPinningStatus` describing the pin check for that connection.

| Status | Meaning |
| --- | --- |
| `NOT_CONFIGURED` | No pins applied to this connection. The probe can still show the observed key. |
| `MATCHED` | The relay presented a key in the approved set. |
| `MISMATCHED` | The relay presented a key outside the approved set. |
| `UNAVAILABLE` | The probe could not establish the result of the check. |

If setup ends before the probe obtains any TLS details, leave the TLS section absent.
Report a mismatch only after comparing the key. A required check that cannot run stops
the connection. A match alone says nothing about later authentication or the overall
probe outcome. Keep any application hostname verifier's result separate.

A probe must preserve the sending transport's TLS choices on its private Session or stop before connecting.
A missing certificate name cannot erase the comparison. If optional details such as the cipher are unavailable,
retain a known key rejection in the failure description and flag missing details in the warnings. Clear that
evidence before the next physical attempt.

Include the full observed fingerprint and status in the explicit probe's `toString()`
when available. Keep fingerprints out of ordinary send logs and telemetry. A probe never
enrolls a key. Operators should compare the fingerprint with one obtained independently
from the relay operator before approving it.

[OWASP guidance on obtaining pins](https://cheatsheetseries.owasp.org/cheatsheets/Pinning_Cheat_Sheet.html#when-to-add-a-pin) · [When to avoid pinning](https://cheatsheetseries.owasp.org/cheatsheets/Pinning_Cheat_Sheet.html#when-do-you-not-pin)

### Rotate keys by replacing the Mailer

Resolve the approved keys from the [configuration snapshot](0003-immutable-configuration-snapshots.md),
builder choices and applicable locks when building the Mailer. Keep that set immutable for
its lifetime.

Check each new physical TLS connection against the selected destination's pins. This includes
background connections, replacements, reconnects, dedicated probes and connections that resume
a previous TLS session. A pooled connection retains the decision made at setup. Borrowing it
or sending another email over it requires no additional handshake or pin comparison.

Tie the policy to the [exact pool registration](0015-execution-views-and-transport-pooling.md#ownership-of-physical-pool-work-accepted-22-december-2026).
Two Mailers that use the same hostname can have different approved keys. A new registration
cannot inherit a retired registration's verification result. A connection created late for a
retiring registration stays under that registration's cleanup rules.

For a planned rotation from key A to key B, use the following order.

| Step | Pins on Mailers taking new work | Keys the relay may present |
| --- | --- | --- |
| Start with the current key. | A | A |
| Deploy Mailers accepting both keys. Retire the A-only Mailers before switching any server. | A and B | A |
| Roll the relay servers over to B. | A and B | A or B |
| Once every server uses B, deploy B-only Mailers and retire the overlapping set. | B | B |

Direct new work to the replacements. Use `close()` or `closeAsync()` to start
[graceful shutdown](0016-bounded-async-admission-and-shutdown.md#one-owner-for-mailer-shutdown)
of the old Mailers. An admitted send can still need a fresh connection, including for a retry.
It uses the original destination's pins while draining. Wait for the old Mailers to finish
before relying on the new set exclusively. A caller-supplied Jakarta Mail Session can transfer
to a new Mailer only after its former owner has closed successfully.

## Alternatives and consequences

- Pinning the entire certificate would require new pins on renewal even when the key stays
  the same. Pinning the issuer would permit other keys certified for the same hostname.
  The relay's own public key gives the operator the intended control.
- Updating pins on a running Mailer would require rules for handshakes in progress, idle
  connections and active submissions. Looking up pins through an application callback would
  also introduce a dependency during background connection creation. Immutable sets let a
  deployment use the existing Mailer and pool lifetimes.
- Graceful rotation lets admitted work finish with the earlier policy. An emergency involving
  a compromised key calls for operational intervention to stop affected traffic and retire
  existing connections. Updating a configuration file alone cannot revoke a live connection.
- A hosted relay may replace its keys without coordinating with the application owner. Pinning
  in that situation can interrupt service. Operators need the replacement key in advance and
  a way to distribute it securely. [OWASP guidance on key rotation](https://cheatsheetseries.owasp.org/cheatsheets/Pinning_Cheat_Sheet.html#what-should-be-pinned)
