# ADR 0010: Adapt authenticated SOCKS through a Mailer-owned loopback bridge

This is the historical bridge design. [ADR 0043](0043-direct-authenticated-socks-sockets.md) supersedes it with direct authenticated sockets and removal of the listener, relay and bridge-port settings. On 2026-11-06 the maintainer authorized source-code retirement immediately on the dedicated branch, superseding the earlier plan to wait for final Angus dependency adoption. That dependency checkpoint remains under [#922](https://github.com/bbottema/simple-java-mail/issues/922).

- Status: Superseded by ADR 0043, 2026-11-06; retained as a retrospective record
- Decision recorded: 2026-09-16; this is not the original decision date
- Applies to: The former local authenticated SOCKS bridge
- Implementation status: Bridge retirement in development under #922; anonymous remote SOCKS continues to use the provider path

## Context

JavaMail's SOCKS integration did not provide the authenticated proxy connection the library needed. [#38](https://github.com/bbottema/simple-java-mail/issues/38) describes the architectural workaround: let JavaMail connect anonymously to a local SOCKS listener, then relay through a client that can authenticate to the real proxy. It also explicitly rejects ballooning the library's dependencies for the proxy feature. The [completion comment](https://github.com/bbottema/simple-java-mail/issues/38#issuecomment-225968895) records adapting a minimal part of sockslib for authenticated SOCKS; its broader initial HTTP ambition is not the implemented bridge contract.

Fixed local ports introduced a second problem: independent authenticated-proxy Mailers could collide even though their SMTP/proxy configurations were otherwise independent. The listener's lifetime also differs from accepted sockets that a pooled transport may continue using.

## Managed endpoints and setup validation (accepted 2 November 2026)

Library-owned managed Angus connections retain complete anonymous IPv6 SOCKS hosts. Preserve raw hostname:inline-port grammar, separate-port/HTTP precedence, authenticated routing and supplied Session/custom-factory authority. Carry the already resolved anonymous endpoint through the existing synchronous owned-Session adapter preparation, with Session-qualified bounded context restored on return. The managed factory captures only the inert endpoint and its corresponding property snapshot; later raw property changes use existing provider interpretation. Probe rebinding retains applicable endpoint identity without a new Session property, registry, configuration key or provider SPI. This completes unreleased managed connection work under #726.

Validate effective active remote ports in 1..65535 and authenticated bridge ports in 0..65535 at completed Mailer construction before resource allocation. Zero retains automatic bridge allocation. Setters/getters remain passive; inactive/overridden choices retain resolution timing. Close partially prepared sockets on unchecked setup failures while retaining primary/suppressed causes. #955 tracks the bridge setup bug present in released 9.3.9; ADRs 0038/0039 own the resolved validation boundary.

## Decision

Keep authenticated proxy support in its optional module. Configure the selected Session's SOCKS settings to connect to a loopback-only anonymous bridge, and let that bridge authenticate to the configured remote SOCKS proxy. Bind the generated local hop to IPv4 loopback `127.0.0.1`, as clarified by the 29 October protocol-boundary decision below; this listener is an internal adapter, not an externally reachable proxy service. Destination addresses and connections to the remote proxy can still use IPv6.

Each Mailer owns its bridge and tracks in-flight SMTP requests. Synchronize bridge start/stop, start the listener before the transport connection, and stop accepting when the last request finishes. Stopping the listener must allow already accepted bridge sockets to continue carrying pooled SMTP connections until those transports close.

In the former implementation, `MailerImpl` supplies the `AtomicInteger` request counter and start/stop synchronizes on the proxy server instance. `AuthenticatedSocksHelper` assembles `AnonymousSocks5ServerImpl` with an `AuthenticatingSocks5Bridge`. A bounded executor handles local handshake and remote setup; established tunnels transfer to their client reader and reserved remote forwarding thread. Their lifetime no longer occupies a setup worker, as clarified by the capacity decision below.

Use configured bridge port `0` by default so the operating system selects an available port at each start. Read the bound port and publish it to the effective Session before connecting. Positive configured ports remain an explicit compatibility option. A later listener restart may choose another port; refresh the Session again. The public configured-port getter continues to report the requested value, not a changing runtime allocation.

## Rationale and evidence

- [d61baa63](https://github.com/bbottema/simple-java-mail/commit/d61baa63f4d90e2c776ef1f327f1d49b49657776) completed anonymous and authenticated SOCKS support following #38's bridge design. [ADR 0006](0006-optional-modules.md) records the later optional-module organization.
- [4d554280](https://github.com/bbottema/simple-java-mail/commit/4d5542800b75821d2aca3a575b0cb1608524b864) explicitly changed binding to loopback and aligned Session routing with that address. Keeping the listener local follows its internal-adapter role; the commit and code establish the scope, without claiming it authenticates other local processes.
- [PR #563](https://github.com/bbottema/simple-java-mail/pull/563) introduced `getLocalPort()` to expose an OS-allocated port. Its initial rationale was reuse of the server in other projects; it did not by itself change the Mailer default.
- [38b119d9](https://github.com/bbottema/simple-java-mail/commit/38b119d9633434256e403900f5ee209e778a4ced) changes the default from `1081` to `0`. Its migration text explicitly explains independent Mailer port collisions and updating the Session after a restart. The same change's server shutdown path preserves accepted sockets because pooled SMTP transports still use them.

The counter and synchronized start/stop make request lifetime the listener's ownership boundary. That explanation is derived from the implementation and its concurrency tests; the original issue mainly explains why the bridge exists, not every later synchronization choice.

## Alternatives

**Use JavaMail's anonymous SOCKS support directly** remains the right path for an unauthenticated remote proxy, but did not meet #38's authenticated requirement. **Import a large general-purpose proxy stack** was explicitly disfavored there. **One fixed default bridge port** was the previous design and is superseded for 10.0.0 by automatic allocation. **Close all accepted sockets when stopping the listener** would break pooled transport reuse, as documented beside the current graceful shutdown.

## Consequences

Callers retain the normal Mailer, pooling, and proxy APIs without implementing another transport. The adaptation costs a local listener, socket forwarding, and threads. Loopback limits network exposure but the local hop remains anonymous; it is not a per-process access-control boundary.

Automatic allocation removes routine port coordination between Mailers. An explicitly fixed port can still fail to bind, which must surface before an SMTP attempt uses an unusable bridge. Runtime diagnostics must distinguish configured port `0` from the actual selected Session port: inspect `mail.smtp.socks.port` or `mail.smtps.socks.port` on the effective Session for the current allocation. Listener shutdown and pooled transport shutdown must remain separate responsibilities.

## Implementation anchors

At the retained bridge revision, [MailerImpl](https://github.com/bbottema/simple-java-mail/blob/831714f9f23157426b434cf0696a5a71f9d0e659/modules/simple-java-mail/src/main/java/org/simplejavamail/mailer/internal/MailerImpl.java) configured routing, [AbstractProxyServerSyncingClosure](https://github.com/bbottema/simple-java-mail/blob/831714f9f23157426b434cf0696a5a71f9d0e659/modules/simple-java-mail/src/main/java/org/simplejavamail/mailer/internal/AbstractProxyServerSyncingClosure.java) coordinated request lifetime and port publication, and [AnonymousSocks5ServerImpl](https://github.com/bbottema/simple-java-mail/blob/831714f9f23157426b434cf0696a5a71f9d0e659/modules/authenticated-socks-module/src/main/java/org/simplejavamail/internal/authenticatedsockssupport/socks5server/AnonymousSocks5ServerImpl.java) owned binding and graceful listener shutdown. The former [proxy closure contracts](https://github.com/bbottema/simple-java-mail/blob/831714f9f23157426b434cf0696a5a71f9d0e659/modules/simple-java-mail/src/test/java/org/simplejavamail/mailer/internal/AbstractProxyServerSyncingClosureTest.java) and [SOCKS integration contracts](https://github.com/bbottema/simple-java-mail/blob/831714f9f23157426b434cf0696a5a71f9d0e659/modules/simple-java-mail/src/test/java/org/simplejavamail/mailer/MailerSocksIntegrationTest.java) describe that ownership boundary.

## Connection conflict policy (accepted 24 October 2026)

ADR 0038 resolves compatible raw SOCKS endpoints and SJM credentials into one remote proxy configuration before deriving bridge routing. This extends previous SJM-only endpoint inheritance. Compare user declarations before creating generated loopback routing; retain the listener, socket, optional-module and allocated-port lifecycle described here. See [ADR 0038](0038-connection-configuration-conflicts.md), accepted under [#867](https://github.com/bbottema/simple-java-mail/issues/867). Implementation is tracked separately from design acceptance.

## Authentication logging and reply boundaries (accepted 29 October 2026)

Keep username/password authentication packet contents out of logging, including TRACE output. The bridge sends the supplied credentials to the remote proxy, but diagnostics may describe only the authentication phase and non-sensitive response facts. Hexadecimal encoding does not make a credential safe to publish. This correction is tracked under [#901](https://github.com/bbottema/simple-java-mail/issues/901).

Treat the two-byte username/password authentication response as one complete protocol frame, independently of socket read boundaries. Require subnegotiation version 1 and the actual success status before issuing CONNECT; reject malformed versions, authentication rejection and EOF before either byte. Consume no bytes from the following exchange. Close the current socket after a rejected, malformed or truncated authentication response, retaining the original failure and suppressing any secondary close failure. This applies the bridge's existing protocol responsibility without changing public configuration or listener/socket ownership; [#902](https://github.com/bbottema/simple-java-mail/issues/902) tracks the correction.

## Established tunnels have no independent timeout (accepted 29 October 2026)

Keep the local socket's ten-second read guard while handling the anonymous SOCKS handshake. After a successful CONNECT, remove that guard before starting transparent forwarding. An established bridge tunnel has no independent read or idle timeout: Angus enforces the application's configured SMTP client timeout from its end of the connection.

This preserves the separation between listener and established-socket lifetimes, including retained and pooled connections. It adds no public configuration and does not change pending remote-proxy setup ownership. [#907](https://github.com/bbottema/simple-java-mail/issues/907) tracks this correction.

## Pending setup belongs to one tunnel (accepted 29 October 2026)

Own each accepted local socket and its raw remote proxy socket through `PENDING`, `FORWARDING` and `CLOSED`. Publish the remote handle before constructing the remote proxy address or starting its TCP connect, method selection, authentication or CONNECT. A new handle first published after closure is rejected and closed; an already owned handle remains with its single closer. Close both peers idempotently, preserve the first non-null operational failure even when peer EOF retired the sockets first, and suppress secondary cleanup failures. Failure writing the local success response also retires the remote handle.

After parsing the local SOCKS command, one local-input reader observes peer EOF while the handler performs remote setup. That same reader continues into forwarding, without a competing socket reader or a port-based lookup. Buffer at most 8 KiB of premature application bytes; overflow fails that tunnel instead of blocking the only EOF observer or growing without a bound. Write the local CONNECT success before switching to `FORWARDING`, then flush the buffered bytes once, in order, before later client bytes. Network reads, writes and socket closure stay outside the lifecycle monitor. A separate output-order lock cannot prevent closure.

The SMTP client's existing socket-connect budget remains authoritative across the entire SOCKS negotiation. Its failed-connect cleanup or explicit physical abort closes the client-to-loopback peer, which closes that tunnel's exact pending remote handle. A zero connect timeout remains unlimited even when an ordinary SMTP read timeout is configured. Do not add another bridge timer, renew a budget per phase, or apply the ordinary SMTP read timeout to proxy setup. Native DNS resolution remains subject to the non-cooperative-code boundary in ADR 0017; socket ownership does not promise to interrupt the resolver itself.

This refines the local guard timing described above: the ten-second parsing guard ends once the local request is parsed, before pending remote setup begins. Pending peer observation and established forwarding have no independent read or idle timer. Both forwarding sockets have read timeout zero; the SMTP client still enforces its own configured read settings.

Each listener generation registers accepted owners before worker submission. Ordinary listener retirement closes its pending owners while preserving established pooled or retained tunnels. Restart uses a separate registry; an old tunnel cannot close a newer generation. An unexpected listener failure closes its generation's owned sockets before interrupting its workers. This ownership correction originally left remote-to-local forwarding on the handler worker; the capacity decision below transfers that direction to a reserved forwarding thread while retaining the original client reader. The old polling handler and additional pair of forwarding threads remain outside the bridge path.

This is an internal lifetime correction under [#909](https://github.com/bbottema/simple-java-mail/issues/909). It introduces no public timeout option, Session-global cancellation authority, new configuration interpretation, or automatic abort support for otherwise unsupported providers. IPv6, hostname resolution policy, CONNECT response validation and credential length handling remain separate decisions.

## SOCKS destination and frame boundaries (accepted 29 October 2026)

Preserve the address kind supplied by the local SOCKS client through the internal bridge. Numeric IPv4 and IPv6 requests retain their address bytes; a domain-form request retains its hostname for resolution by the remote proxy. Do not resolve that domain again in the bridge or require an `InetAddress` before dispatching it. The provider/JDK's initial destination lookup remains unchanged, so this restores forwarding of unresolved names without introducing an always-remote-DNS policy. Keep the original SMTP hostname for TLS identity and existing configuration decisions. [#911](https://github.com/bbottema/simple-java-mail/issues/911) tracks this correction.

Recognize address type 4 and serialize complete four- or sixteen-octet addresses with their matching type and two-byte port. This applies independently to the requested SMTP destination and the bound address returned after connecting to the remote proxy. The generated local listener and Session route both use numeric IPv4 loopback `127.0.0.1`: Angus 2.0.5 interprets a colon in its SOCKS-host property as an inline port separator, so a JVM-selected IPv6 literal cannot safely describe that internal hop. This clarifies the earlier JVM-loopback wording while retaining loopback-only binding, automatic/fixed bridge ports and IPv6 for destination and remote-proxy connections. It adds no public address-family setting. [#910](https://github.com/bbottema/simple-java-mail/issues/910) tracks this correction.

Treat a CONNECT reply as a complete protocol frame before entering forwarding. Require version 5, reserved byte zero, a recognized address type and every mandatory address, length and port byte. Reject premature EOF, preserve the proxy's failure status and consume no following application data. This applies the authentication framing principle to the next protocol exchange without making any SMTP-acceptance claim. [#912](https://github.com/bbottema/simple-java-mail/issues/912) tracks this correction.

Effective authenticated SOCKS usernames and passwords each require 1 through 255 UTF-8 octets under RFC 1929. Reject unframeable effective credentials at Mailer construction before connection effects; supplied-choice builders and getters remain passive under [ADR 0031](0031-public-api-and-internal-construction.md). Retain the same defensive bound before serializing credential bytes. Keep the existing UTF-8 encoding and original valid credentials. Length-validation diagnostics identify the member and permitted bound without echoing its value; authentication packet contents remain excluded from logging under the earlier decision. [ADR 0038](0038-connection-configuration-conflicts.md) continues to own source composition, conflicts and locks. [#913](https://github.com/bbottema/simple-java-mail/issues/913) tracks this correction.

These protocol corrections retain the pending setup owner, setup budgets, cancellation and established-tunnel handoff under #909. Listener shutdown remains separate from established pooled/retained tunnel lifetime. They do not add BIND, UDP, proxy chaining or a general-purpose SOCKS service. The issues track implementation and delivery for unreleased 10.0.0.

## Local anonymous greeting and request validation (accepted 29 October 2026)

The loopback adapter retains the client's complete offered method list and selects anonymous method 00 only when offered. For a complete version-5 greeting with no acceptable method, send 05 FF and close only that peer before a remote connection is attempted. Wrong versions or truncated mandatory framing fail without selecting a method. The subsequent CONNECT request must carry version 5 and reserved byte zero before remote effects.

Keep the anonymous, CONNECT-only internal adapter contract, exact address framing, pending owner and existing handoff/cleanup boundaries. Supported Angus/JDK clients already offer anonymous and send valid request headers, so their current behavior remains unchanged. The maintainer approved this optional local hardening as issue-free maintenance; it adds no authentication method, configuration, public API or private preface.

## Setup capacity is separate from established forwarding (accepted 29 October 2026)

Use the bounded worker pool for local handshake and remote setup rather than the lifetime of established tunnels. After successful setup, transfer forwarding and final closure responsibility explicitly so the setup worker can serve another connection. Keep a single reader for each direction, exact raw-handle ownership, ordered pending-byte handoff and failure preservation. A failed or late forwarding handoff closes that tunnel; it cannot leave an acknowledged unusable connection or a surviving owner.

Bound pending setup admission and any waiting queue. The internal executor permits at most 100 simultaneous setup workers, uses direct task handoff without a waiting queue and retires idle workers after 30 seconds. Ordinary submission refusal closes only the new registered peer and continues the listener; it is not a listener crash. These are internal resource choices, not public configuration settings or a limit on established tunnel count.

Reserve and start the remote forwarding thread behind a gate before writing local CONNECT success. The complete response precedes the atomic forwarding/cleanup ownership transfer. A sticky transfer fact survives subsequent closure, so handler cleanup cannot reclaim an already transferred owner. The forwarding side flushes bounded early bytes in order before later client writes, pumps remote traffic, closes both exact peers and joins the original client reader. Pending EOF observation continues before transfer; closing releases handoff/readiness gates without acquiring the output-order lock. A failed start or late handoff retires that owner, and fatal forwarding errors still propagate after cleanup with their original identity and suppressed cleanup failures.

Preserve client timeout authority, pooled/retained connection lifetimes and listener-generation isolation. This capacity correction does not broaden the established-write backpressure cancellation guarantee documented in [ADR 0017](0017-deadlines-and-physical-cancellation.md#alternatives-and-consequences). [#921](https://github.com/bbottema/simple-java-mail/issues/921) owns implementation and delivery for unreleased 10.0.0. The [bridge concurrency guide](../concurrency/14-authenticated-socks-bridge.md) maps these actors and transitions.

## Direct physical disposal of an established tunnel (accepted 29 October 2026)

The subsequent [ADR 0017 decision](0017-deadlines-and-physical-cancellation.md#established-authenticated-socks-physical-disposal-accepted-29-october-2026), tracked under [#922](https://github.com/bbottema/simple-java-mail/issues/922), associates a supported library-owned Angus physical connection with its exact tunnel owner. This lets physical disposal close both peers even while forwarding is blocked on remote output. It extends supported disposal rather than adding another reader or timer, changing setup admission, or promising immediate observation of arbitrary local peer EOF. Existing per-tunnel and listener-generation ownership remain authoritative. Implementation and delivery are pending separately from this accepted decision.
