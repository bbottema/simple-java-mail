# ADR 0005: Share Spring construction and support Boot generations through one integration

- Status: Accepted (retrospective record of implemented design)
- Recorded: 2026-09-16
- Applies to: Unreleased 10.0.0 Spring integration, Java 11 library baseline
- Implementation: Committed in `fffb32c2`

## Context and historical rationale

Plain Spring integration already read the `Environment` and supplied a Mailer, but required explicit `@Import`. Boot metadata was not auto-configuration: [539e3f23](https://github.com/bbottema/simple-java-mail/commit/539e3f236ef92d9bd17e43423e743743e2e8ce8c), 8 October 2023, describes #475 as IDE property hints with a build-time Boot dependency.

[#714](https://github.com/bbottema/simple-java-mail/issues/714) asks Boot to discover the existing construction path, preserve framework precedence, allow application replacements and clean up the Mailer it creates. It explicitly asks whether one artifact can support Boot 2.7 and 3.x without raising the Java baseline for other users; separate generation-specific artifacts were the fallback if that proved impractical.

[fffb32c2](https://github.com/bbottema/simple-java-mail/commit/fffb32c2c0f70dfc66a41223e1c5532e40582b0b), 1 September 2026, implements the common artifact. The [completion comment](https://github.com/bbottema/simple-java-mail/issues/714#issuecomment-5499266494) confirms individual bean replacement and application-managed Boot, Spring and SLF4J versions.

## Decision

Put auto-configuration in `spring-module`; publish `simple-java-mail-spring-boot-starter` as a dependency-only convenience artifact. Register discovery through `AutoConfiguration.imports`, with no `spring.factories` fallback. Retain manual `SimpleJavaMailSpringSupport` for plain Spring applications.

Both entry points delegate to `SimpleJavaMailSpringBeanFactory`. It loads one context-local immutable snapshot, creates the configured `SimpleJavaMail` factory and builds the default Mailer. `SpringEnvironmentConfigSource` owns property mapping, compatibility aliases and wildcard discovery. Resolve Spring values through `Environment`; do not append a second raw system/environment overlay that could defeat application profiles or placeholders.

For [named relay pins](0048-tls-public-key-pinning.md), first discover the exact dotted property
in the enumerable sources. Then let Spring resolve its value, including any higher-priority alias or
placeholder. An uppercase variable alone does not establish a Mailer name. Reject unresolved or
ambiguous declarations with a dotted example. Boot can resolve two dotted names through
one property, even within a single file. Reject that ambiguity too. When Spring resolves
each name independently, retain both choices and their actual sources. A shared origin
such as one JSON document or a YAML anchor does not imply a shared property. Keep the
environment and metadata model independent.

Apply `@ConditionalOnMissingBean` separately to `SimpleJavaMailConfig`, `SimpleJavaMail` and `Mailer`. Replacing an earlier layer feeds subsequent defaults; replacing only Mailer leaves the other injectable defaults available. Resolve an application `OAuth2AccessTokenProvider` when building the default Mailer. Declare `close` on that default bean's lifecycle. Application replacement beans retain their own lifecycle declarations; Spring may independently infer a close method on a user bean.

Compile production integration against Boot 2.7 APIs with Java 11 bytecode. Keep Boot, Spring and SLF4J dependencies provided, allowing the consuming application's parent/BOM to select its runtime generation. Verify compatibility through a matrix of Boot/Spring/JDK combinations instead of exporting a Maven version range or scattering runtime generation checks.

## Alternatives and consequences

The issue's generation-specific-artifact fallback was not needed for the implemented API surface. One integration avoids duplicate mapping and lifecycle logic, but compatibility remains an explicit tested boundary rather than a promise about every future Boot release.

Putting all logic in the starter would require existing `spring-module` users to change dependencies and split manual and automatic construction. Sharing the factory prevents those paths drifting; that tradeoff is inferred from the implementation structure, not a separately recorded historical debate.

Direct `spring-module` use in a Boot application can now activate auto-configuration. Applications can override the three layers independently or retain explicit plain-Spring setup. The existing lowest-priority Spring `localhost` default remains; automatic discovery does not change SMTP policy or imply that a server exists there.

The metadata-only `SimpleJavaMailProperties` model supplies IDE hints; it is not a parallel runtime configuration binder. New scalar properties flow through the canonical schema and Environment adapter, with packaging tests checking metadata coverage. See [ADR 0003](0003-immutable-configuration-snapshots.md) and the [API expansion workflow](../API_EXPANSION_WORKFLOW.md).

## Optional telemetry integration

[ADR 0034](0034-optional-opentelemetry-integration.md) adds a use of the shared construction route: an explicitly supplied
framework-neutral `MailSendTelemetry` bean selects the integration for the default Mailer, independently of activation. Neither that bean
nor an OpenTelemetry SDK/API bean enables telemetry by itself. `simplejavamail.telemetry.enabled=true` enables every Mailer from the captured
factory. Enabled Mailers without a supplied integration use the application-global instance. Spring acquires no OpenTelemetry dependency.
Activation, endpoint permission and their locked counterparts use the existing Environment loader and metadata-only model. The existing
bean lifecycle and replacement rules remain intact.

When application configuration supplies an existing OpenTelemetry instance, it uses the optional module's typed adapter to create that core
bean. This adaptation belongs in the application wiring, not in SJM's Spring integration. It adds no foreign API dependency or SDK discovery
to the Spring module and does not create another owner for ordinary settings, defaults or locks.

### Explicit Java activation (accepted 22 October 2026)

`@EnableSjmTelemetry` supplies activation true as a context-local fallback through the same ordered configuration loader. Its imported
marker is not component-scanned and does not mutate Spring's Environment or process-global configuration. Explicit classpath and Environment
properties, including false, override the annotation; locked values remain authoritative. Snapshot provenance identifies the annotation when
it supplies the value. Ordinary per-Mailer Java customization retains its existing property/lock precedence.

The annotation activates an existing SJM Spring integration. Plain Spring still imports `SimpleJavaMailSpringSupport`; Boot still discovers
the existing auto-configuration. Do not import the base integration again or create parallel beans from the annotation. Boot's independent
backoff remains intact: an application-provided snapshot, factory or Mailer retains its supplied behavior and is not retroactively modified.
The annotation fallback applies only when SJM loads the snapshot. Activation is inherited by default and fresh factory-created Mailers;
integration-bean selection continues to apply to the default Mailer. Applications can explicitly select an integration on other builders.
Marker lookup is local to each bean factory: a child loading its own snapshot does not inherit its parent's annotation. Intentionally
inheriting the parent's configured SJM factory retains that factory's captured activation and normal Boot backoff.

This follows Spring's `@Enable...`/`@Import` composition pattern while retaining property activation for deployment configuration.
See [#762](https://github.com/bbottema/simple-java-mail/issues/762), the
[Spring configuration composition guide](https://docs.spring.io/spring-framework/reference/core/beans/java/composing-configuration-classes.html)
and [Spring Boot's auto-configuration guidance](https://docs.spring.io/spring-boot/3.4/reference/features/developing-auto-configuration.html).

## Implementation evidence

[ADR 0025](0025-factory-scoped-locked-configuration.md) adds the `simplejavamail.locked.` namespace through the same Environment loader.
`LockedSimpleJavaMailProperties` is a second metadata root reusing ordinary nested types, not another runtime binder or wrapped leaf model.
The packaging test requires a locked counterpart for every canonical property, including metadata aliases and wildcard roots.

- [SimpleJavaMailAutoConfiguration](../../modules/spring-module/src/main/java/org/simplejavamail/springsupport/SimpleJavaMailAutoConfiguration.java), [SimpleJavaMailSpringBeanFactory](../../modules/spring-module/src/main/java/org/simplejavamail/springsupport/SimpleJavaMailSpringBeanFactory.java) and [SpringEnvironmentConfigSource](../../modules/spring-module/src/main/java/org/simplejavamail/springsupport/SpringEnvironmentConfigSource.java).
- [Spring module POM](../../modules/spring-module/pom.xml), [starter POM](../../modules/spring-boot-starter/pom.xml) and the [compatibility workflow](../../.github/workflows/spring-boot-compatibility.yml). At recording, its lanes are Boot 2.7.18/Java 11, Boot 3.0.13/Java 17 and Boot 3.5.16/Java 21; these are repository configuration, not a claim that CI was run during ADR extraction.
- Existing [Boot discovery tests](../../modules/spring-module/src/test/java/org/simplejavamail/springsupport/SimpleJavaMailSpringSupportBootTest.java), [plain-Spring runtime isolation tests](../../modules/spring-module/src/test/java/org/simplejavamail/springsupport/SimpleJavaMailPlainSpringRuntimeIsolationTest.java) and [metadata packaging tests](../../modules/spring-module/src/test/java/org/simplejavamail/springsupport/SpringModulePackagingTest.java).

## Connection conflict policy (accepted 24 October 2026)

ADR 0038 introduces the shared connection conflict policy and its strict 10.0.0 default. Resolve Spring Environment precedence first, retain individual winning origins and apply the policy only when constructing the Mailer. Do not reinterpret overridden Spring source values as additional conflicts or introduce another binder. See [ADR 0038](0038-connection-configuration-conflicts.md), accepted under [#867](https://github.com/bbottema/simple-java-mail/issues/867). Implementation is tracked separately from design acceptance.
