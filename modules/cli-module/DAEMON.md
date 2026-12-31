# Simple Java Mail CLI daemon

The daemon is optional. Ordinary `sjm send`, `connect`, `probe`, `probe-recipients` and `validate` commands run once in the current process. Sending and connection commands close their Mailer afterward. Validation prepares the message without constructing sending resources. The CLI requires Java 17 or newer. The non-CLI libraries require Java 11 or newer.

## Metadata and source builds

A distribution includes its CLI command/help metadata. Normal CLI execution only loads that data and never regenerates or writes it.
If an installation reports missing or incompatible metadata, reinstall the complete distribution. Working from source, use the normal
`mvn -pl modules/cli-module -am verify` build on JDK17+; Maven creates or refreshes the ignored module-local `.build-cache/metadata` entry
and stages the files before tests. The persistent entry survives `mvn clean`. Release builds generate fresh data and check the finished
JAR/ZIP/TAR in new JVMs. No separate generation script or editor setup is needed.

## Commands

```text
sjm daemon run                         # foreground, for supervisors and diagnosis
sjm daemon start                       # per-user background process
sjm daemon status
sjm daemon stop
sjm daemon restart

sjm send ...                           # one-shot, the default
sjm send -d ...                        # acquire a daemon
sjm send --daemon=acquire ...          # same, explicit
sjm send --daemon=require ...          # fail if it is not already running
sjm send --daemon=off ...              # explicit one-shot
sjm send --no-daemon ...               # alias for off
```

The selector works the same way for `connect`, `probe`, `probe-recipients` and `validate`. Bare `--daemon` is the same as `-d`. Help and version output are always produced locally. There is no automatic one-shot fallback after a daemon request may have been accepted.

Only actual help options request help. A value such as `--email:withSubject "How to use --help"` stays literal,
keeps following options and honors the selected mode, including `--daemon=require`. Generated option help such as
`--email:withSubject--help` stays local and sends nothing; later arguments are ignored.

In unreleased 10.0.0, retired option spellings also remain usable as message values: `--email:withSubject "--mailer:async=false"`
uses that text as the subject. An actual unmatched `--mailer:async` option retains its migration error. Picocli determines which arguments
are values; no extra escaping is needed. This applies to one-shot and daemon commands.

Daemon selector spellings also remain literal when a builder option consumes them. For example,
`--email:withSubject "--daemon=off disables persistence"` keeps that complete subject without changing the execution mode.
The same rule covers bodies, header values and instance-selector text. Put genuine daemon selectors before builder options
when an earlier option could still consume an optional argument; its normal Picocli argument ownership takes precedence.

The equivalent startup defaults are the JVM property `simplejavamail.cli.daemon` or environment variable `SIMPLEJAVAMAIL_CLI_DAEMON`, plus `simplejavamail.cli.daemon.instance` or `SIMPLEJAVAMAIL_CLI_DAEMON_INSTANCE`. An explicit command-line selector wins.

The unnamed instance is `default`. A name selects a separate process, state, startup configuration, and lifecycle:

```text
sjm daemon start --daemon-instance=work
sjm send -d --daemon-instance=work ...
sjm daemon status --daemon-instance=work
```

You do not need an instance per SMTP account. One daemon keeps a bounded registry and derives a private identity from the complete captured configuration and request Mailer options. Different hosts, credentials, trust, proxy, pool, or Session settings use separate Mailers. Equivalent repeated options can reuse the matching Mailer.

## SMTP diagnostics

`sjm probe` prints the Java API's SMTP connection report without submitting an email. It connects even in logging-only mode. Add `--authenticate` to test configured SMTP credentials for this invocation; later commands keep their own authentication choice. Proxy authentication and TLS client certificates follow the existing Mailer configuration in either mode.

```text
sjm probe --mailer:withSMTPServer smtp.example.org 587 --mailer:withTransportStrategy SMTP_TLS
sjm probe --daemon=require --authenticate  # credentials come from the daemon's configuration
sjm probe-recipients --daemon=require --authenticate --sender returns@example.org --recipient buyer@example.org --recipient warehouse@example.org
```

Use `probe-recipients` when login works and you want to check whether the relay allows a particular sender and recipients.
Omit `--sender` if the provider can supply a return address. Each request uses only its own sample, without adding
message templates or archive copies. The relay sees the addresses. The probe resets a usable transaction without uploading content.

Add `--all-routes` to either command to check each configured cluster member and failover destination in turn.
Choose addresses that every relay may see. The report identifies recipients by position. For large samples it shows
up to 64 positions, prioritizing refusals and incomplete checks, and gives the number omitted.

The daemon can reuse the same Mailer for probes with and without authentication, but each probe uses a fresh dedicated SMTP connection, not a pooled send transport. Reports are returned to the requesting client, including failed and unsupported reports. Exit code 0 means success, 3 means a failed or unsupported probe, and 2 means invalid arguments; daemon routing errors retain the codes below. Execution exceptions go to stderr. See the [CLI diagnostic examples](https://www.simplejavamail.org/cli.html#section-probe) for sample output and report interpretation.

The authentication flag does not control send-pool warm-up. Building a Mailer with a nonzero pool core size can separately open and authenticate pooled connections. Keep the pool core size at 0 (the default), including any per-cluster override, when that is unwanted. A probe does not stop pools already running in the daemon.

## Validation

`sjm validate` applies the selected defaults, overrides and locks, performs client-side checks, renders MIME, processes configured security
and checks the final encoded size. It starts no SMTP connections, sending workers or connection pools, including when a
nonzero pool core size is configured. Ordinary content and key reads keep their existing behavior.

The daemon can lease an already ready, compatible Mailer for validation. Otherwise the command prepares transiently without adding a
sending-cache entry or waiting for another command's Mailer construction. Existing pools continue independently, and a later `send` still
constructs its normal Mailer and activates configured pool settings. The bundled batch module stays available throughout.

## Batch and connection reuse

The official standalone archive includes `batch-module`. Keeping a Mailer alive also keeps its batch registration, executor, and SMTP pool alive. A live transport is reused only while the configured pool retains it. The default five-second idle expiry is deliberately short, so intermittent commands normally need an explicit longer expiry or non-zero core size. The daemon never silently changes those settings.

A custom classpath without `batch-module` remains supported. It still avoids repeated daemon, parser, configuration, and Mailer construction. It does not have an SMTP connection pool to retain.

An active command keeps its Mailer leased. When the cache is full, a new profile can replace the oldest fully constructed idle Mailer.
A Mailer still starting up or in use is retained; it does not prevent another idle Mailer from being replaced. If every retained Mailer is
starting up or in use, the new profile is refused for capacity. Retirement removes the Mailer from lookup before closing it, and shutdown
retains ownership through command draining and cleanup. The registry and request queue are bounded. Status reports anonymous counts,
never configuration values or profile fingerprints.

Slow SMTP commands use separate reply capacity from authentication and management, so command saturation leaves `status` and `stop`
available. When reply capacity is full, another command receives the authenticated busy result before a new request is registered or
submitted. A duplicate observer can also receive busy; that does not change the result of its earlier accepted request or cause a replay.

Completed request identities stay protected throughout the authentication freshness window, including its allowed future timestamps.
The recent-request ledger can refuse a new command as busy when all retained identities are still protected. Replaying an identical
retained request observes its original result or an explicit unavailable-result tombstone; it does not submit the command again.
The ledger is bounded and memory-only, so it is not a durable archive or a promise of exactly-once SMTP delivery.

## Configuration and files

Classpath `simplejavamail.properties`, environment variables, and JVM system properties are captured when the daemon starts. Detached startup
preserves every SJM JVM setting recognized by the normal loader, including named Mailer definitions, their supported fields and locked
counterparts. Explicit CLI Mailer options participate in reuse identity and follow the normal connection-conflict policy and locks.
Blank JVM entries do not erase earlier environment values or locks. Supported typed direct JVM entries retain their authority over inherited
String defaults, and invalid values retain ordinary loader rejection. Startup transfer keeps secrets off the child command line.

For example, these JVM properties define a primary and its named failover:

```properties
simplejavamail.smtp.host=primary.example.org
simplejavamail.failover.mailer=standby
simplejavamail.mailers.standby.smtp.host=backup.example.org
```

Supply them with `-D` when starting the selected instance. Both `daemon start` and an initial `--daemon=acquire` retain the complete route;
`simplejavamail.locked.mailers.*` values are carried along too. In unreleased 10.0.0, this fixes named definitions being lost during detached
startup. Their setting names and values need no edits.

Later client JVM properties do not change an already running daemon's defaults. Acquire reuses that instance. To change startup defaults,
supply the complete desired startup configuration again when invoking `daemon restart`; restart uses that invocation's configuration and
does not recover the old configuration from daemon state. Use a different instance name for independent startup defaults and lifecycle.

Relative request files resolve from the client command's working directory, not the directory in which the daemon was started. This includes argument files, bodies, attachments, EML/MSG input, and certificates. The daemon can read only files granted to its operating-system user; the protocol does not upload file contents to bypass operating-system permissions.

Request-supplied relative filesystem image bases and relative HTML image sources with no configured base use the client directory too.
Configuration-owned image bases retain the configuration directory. Absolute bases, containment, locks and URL/classpath interpretation keep
their ordinary meaning; request context never changes process-wide `user.dir`.

Selected security files contribute their contents to Mailer reuse identity. DKIM `file:` values and legacy filenames both identify the actual
file; `base64:` values remain inline material. Replacing a selected key file prevents reuse of a Mailer retaining its earlier bytes. Unselected
named destinations do not introduce key-file reads for an unrelated request.

Argument files are strict UTF-8, bounded, may be nested four levels, and support comments plus single or double quoting. Relative nested argument files also resolve from the client working directory. Prefix a literal value beginning with `@` with another at sign, such as `@@recipient`, to pass `@recipient`. The existing `picocli.useSimplifiedAtFiles=true` mode still treats each non-comment line as one argument.

An unquoted `#` ends a token before starting its comment. For example, `"Hello"# note` keeps `Hello` as one argument and `""# note`
keeps an empty argument; the next line starts a separate token with LF, CR or CRLF endings. A hash inside quotes remains literal.
Genuine standard or option-specific help ignores later malformed daemon selectors and stays local. A malformed selector before help
or without help still produces its diagnostic.

In unreleased 10.0.0, expansion happens once before routing. Escaped values remain literal even when a matching file exists. A missing or
unreadable argument file also remains literal; a file in the daemon's working directory cannot replace it during execution.

A fixed OAuth2 access token supplied through existing configuration is fixed for that daemon generation. A request-supplied changed token creates a different Mailer entry. The CLI does not execute a token-provider command.

## Local security and state

The daemon is per operating-system user, SJM major version, and instance name. It prefers a short Unix-domain socket on Windows, Linux, and macOS. If the JDK or filesystem cannot provide one safely, it binds only `127.0.0.1` on an ephemeral port. Both transports use the same bounded, HMAC-authenticated protocol.

Default state roots are:

- Windows: `%LOCALAPPDATA%\SimpleJavaMail\daemon`
- Linux with `XDG_RUNTIME_DIR`: `$XDG_RUNTIME_DIR/simple-java-mail`
- macOS: `~/Library/Application Support/SimpleJavaMail/daemon`
- other Unix-like sessions: `~/.local/state/simple-java-mail/daemon`

The existing `SJM_DAEMON_STATE_DIR` environment variable or `simplejavamail.cli.daemon.state-dir` JVM property can select another root.
A relative root resolves from the starting command's working directory. The client and detached child use the same normalized absolute root;
the directory need not exist before startup creates it through the normal private-state checks. When a long state path needs a shorter Unix
socket location, detached startup also preserves the selected temporary directory. Later clients must select the same resulting locations;
an absolute root is convenient when commands run from different working directories.

```sh
export SJM_DAEMON_STATE_DIR=./sjm-state
sjm daemon start
sjm daemon status
sjm daemon stop
```

The instance directory is owner-only. Discovery state contains the endpoint, PID/start identity, versions, random session ID, and authentication secret. It contains no Email, message body, queued mail, SMTP password, or Mailer configuration. Do not copy, publish, or edit it. Startup fails if private permissions cannot be established.

Daemon logs use bounded rolling files in the instance directory. Raw CLI arguments, converted option values, MIME messages, authentication material, and profile identities are not logged by the daemon configuration.

`instance.lock`, `daemon.log` and `daemon-startup.log` must be regular files. Startup refuses symbolic links, including dangling links, and other file types
before changing their content or permissions. A directory at either log path keeps its existing permissions and contents, and a dangling
link does not create its target. Lock acquisition does not follow symbolic links. New and existing regular state files receive owner-only
permissions; only the startup log is cleared for the next child.

## Status and exit codes

`daemon status` prints stable `key=value` lines for the instance, lifecycle state, PID, uptime, product/protocol versions, transport, active and queued requests, Mailer count, active leases, close failures, recent request identities, and retained result bytes. `activeReplies` and `queuedReplies` report execution-reply handling separately from `activeRequests` and `queuedRequests`, which describe application work.

| Code | Meaning |
| ---: | --- |
| 0 | Success |
| 2 | CLI syntax or validation error |
| 3 | Command, builder, validation, or SMTP failure |
| 10 | Required daemon absent |
| 11 | Daemon startup failed |
| 12 | Authentication or private-state failure |
| 13 | Incompatible product/protocol version |
| 14 | Daemon overloaded or shutting down |
| 15 | Request outcome ambiguous after response loss |
| 16 | Management refused because process identity or ownership was not proven |

An ambiguous result does not mean SMTP rejected the message. It means the client cannot prove the terminal result. Inspect the recipient/server side before choosing to run a new command. A new CLI invocation has a new request UUID and is a new delivery decision.

## Installation and keeping the daemon running

`sjm daemon run` is the portable contract. It stays in the foreground and handles authenticated stop plus JVM/operating-system shutdown through one drain path.

The CLI includes the daemon. After installing `sjm`, use `sjm send -d ...` to start or reuse it on demand. The same applies to `connect`, `probe`, `probe-recipients` and `validate`. Use `sjm daemon start` only when you explicitly want to start it before the first command.

The standalone archive includes one optional, tested Linux convenience at `daemon/systemd/sjm-daemon.service`. It is not enabled during installation. Windows users do not need a Scheduled Task or Windows Service: on-demand acquisition launches a hidden per-user process.

Homebrew and Chocolatey distribution is tracked separately in [issue #708](https://github.com/bbottema/simple-java-mail/issues/708). It is not required for the daemon: until those packages are published, use the portable ZIP or tar and rely on `-d` or the normal daemon-management commands.

### Containers

Run `sjm daemon run` as the container's foreground process and let the orchestrator own restart and termination. Do not use `daemon start` or add a second backgrounding layer. A normal orchestrator SIGTERM reaches the shared graceful-drain path; the Java process exits with the conventional signal status 143. Stop the container through the orchestrator rather than relying on a `docker exec ... daemon stop` response, because termination of daemon PID 1 also tears down that exec session.

CLI clients must run in the same container or deliberately share the private state and socket with the same operating-system identity. The daemon never exposes a remote listener merely to cross a container boundary.

### Linux systemd user unit

Copy `daemon/systemd/sjm-daemon.service` to `~/.config/systemd/user/`, replace `@SJM_EXECUTABLE@` with the absolute `sjm` launcher path, then verify and enable it explicitly:

```sh
systemd-analyze --user verify ~/.config/systemd/user/sjm-daemon.service
systemctl --user daemon-reload
systemctl --user enable --now sjm-daemon.service
systemctl --user status sjm-daemon.service
journalctl --user -u sjm-daemon.service
```

To remove it, run `systemctl --user disable --now sjm-daemon.service`, delete the copied unit, and run `systemctl --user daemon-reload`. The user manager normally stops at logout. `loginctl enable-linger "$USER"` changes that behavior and must be an explicit administrator-approved choice. Restart the unit after changing environment-based configuration.

## Shutdown and recovery

Stop first closes intake and refuses commands still awaiting application admission, then gives accepted commands up to 30 seconds to drain.
The standalone daemon has 60 seconds overall to finish shutdown, measured from the first accepted stop. Repeated stop requests and a
disconnected stop client do not reset or cancel that deadline.

After the command grace period, the daemon interrupts workers and makes unresolved accepted results ambiguous. Duplicate observers keep the
same accepted request's result, and completed results stay intact. Closing a reply observer does not cancel or resubmit the command.
Authentication/control handling, execution replies and asynchronous cached-Mailer cleanup share the remaining overall budget.

If command code or cleanup still blocks at the deadline, the standalone daemon terminates its own process. A successful stop means the
process exited; it does not establish that unfinished mail was unsent. The daemon never automatically resends an uncertain command.
Ordinary Java `Mailer.close()` remains graceful, and programmatic bootstrap does not halt its hosting JVM.

The first shutdown origin owns termination. An authenticated stop retains its deadline if JVM shutdown begins later; when JVM shutdown
starts first, its hook keeps the normal signal exit behavior and waits only for the remaining shutdown budget.

Normal shutdown removes owned discovery/socket state and releases the instance lock after work and cleanup finish. Forced termination can
leave stale discovery state, but process exit releases the operating-system lock. A later start uses normal validated stale-state recovery.
A PID is never killed merely because it appears in a file. `restart` performs an authenticated stop, observes actual termination, and then
starts normally. The stop client retains its 75-second exit wait to allow for the daemon deadline and process-exit observation.

If state is stale after a crash, a new daemon must acquire the instance lock before replacing it or deleting its own derived socket. If status reports incompatible or unverifiable state, use the matching old CLI to stop that daemon or terminate it through the supervisor after independently verifying the process identity. Do not delete state and kill the recorded PID blindly.
