package org.simplejavamail.api.mailer;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.ObjectInputStream;
import java.io.ObjectOutputStream;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class SmtpConnectionReportTest {
    @Test
    void oldAndNewTlsEvidenceRemainDistinctAfterSerialization() throws Exception {
        String observed = "sha256/AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA=";
        // Produced by the pre-pinning SmtpTlsDetails class, serialVersionUID 1, with neither pin field.
        String fixture = "rO0ABXNyACxvcmcuc2ltcGxlamF2YW1haWwuYXBpLm1haWxlci5TbXRwVGxzRGV0YWlscwAAAAAAAAABAgAFWgAac2VydmVySWRlbnRpdH"
                + "lDaGVja0VuYWJsZWRMAAtjaXBoZXJTdWl0ZXQAEkxqYXZhL2xhbmcvU3RyaW5nO0wAHmN1c3RvbUhvc3RuYW1lVmVyaWZpZXJBY2NlcHRl"
                + "ZHQAE0xqYXZhL2xhbmcvQm9vbGVhbjtMAA5wZWVySWRlbnRpdGllc3QAEExqYXZhL3V0aWwvTGlzdDtMAAhwcm90b2NvbHEAfgABeHABdA"
                + "AGY2lwaGVyc3IAEWphdmEubGFuZy5Cb29sZWFuzSBygNWc+u4CAAFaAAV2YWx1ZXhwAXNyABFqYXZhLnV0aWwuQ29sbFNlcleOq7Y6G6gR"
                + "AwABSQADdGFneHAAAAABdwQAAAABdAAMQ049bG9jYWxob3N0eHQAB1RMU3YxLjM=";
        final SmtpTlsDetails legacy;
        try (var input = new ObjectInputStream(new ByteArrayInputStream(Base64.getDecoder().decode(fixture)))) {
            legacy = (SmtpTlsDetails) input.readObject();
        }
        assertThat(legacy.getCustomHostnameVerifierAccepted()).isTrue();
        assertThat(legacy.getPublicKeyPinningStatus()).isEqualTo(PublicKeyPinningStatus.UNAVAILABLE);
        assertThat(legacy.getServerPublicKeyPin()).isNull();
        var tls = SmtpTlsDetails.builder().protocol("TLSv1.3").cipherSuite("cipher").peerIdentities(List.of())
                .serverIdentityCheckEnabled(true).serverPublicKeyPin(observed).publicKeyPinningStatus(PublicKeyPinningStatus.MATCHED).build();
        var copy = (SmtpConnectionReport) roundTrip(report().tlsDetails(tls).build());
        assertThat(copy.getTlsDetails().orElseThrow().getPublicKeyPinningStatus()).isEqualTo(PublicKeyPinningStatus.MATCHED);
        assertThat(copy.toString()).contains("MATCHED", observed);
    }

    @Test
    void startTlsRenderingUsesTheObservedPhaseAndUpgradeState() {
        final var plain = SmtpConnectionReport.builder().host("localhost").port(587).protocol("smtp")
                .startedAt(Instant.EPOCH).completedAt(Instant.EPOCH).supported(true).build();
        final var unfinished = plain.toBuilder().startTlsAttempted(true).failureDescription("Stopped locally.").build();
        assertThat(plain.toString()).contains("STARTTLS: not attempted");
        assertThat(unfinished.toString()).contains("STARTTLS: not completed");
        assertThat(unfinished.toBuilder().failurePhase(SmtpConnectionPhase.CLOSE).build().toString()).contains("STARTTLS: not completed");
        assertThat(unfinished.toBuilder().failurePhase(SmtpConnectionPhase.STARTTLS).build().toString()).contains("STARTTLS: failed");
        assertThat(unfinished.toBuilder().startTlsCompleted(true).tlsActive(true).failurePhase(SmtpConnectionPhase.EHLO)
                .build().toString()).contains("STARTTLS: completed");
    }

    @Test
    void interruptionIsIndependentOfTheFailureAndSurvivesCopies() throws Exception {
        final var refused = report().failurePhase(SmtpConnectionPhase.AUTHENTICATION)
                .failureDescription("Authentication did not complete.").build();
        assertThat(refused.isInterrupted()).isFalse();
        final var stopped = refused.toBuilder().interrupted(true).build();
        final var copy = (SmtpConnectionReport) roundTrip(stopped);
        assertThat(copy.isInterrupted()).isTrue();
        assertThat(copy.getFailurePhase()).isEqualTo(SmtpConnectionPhase.AUTHENTICATION);
        assertThat(copy.getFailureDescription()).isEqualTo(refused.getFailureDescription());
        assertThat(copy.toBuilder().interrupted(false).build().isInterrupted()).isFalse();
        assertThat(refused.isInterrupted()).isFalse();
        final var incomplete = SmtpRecipientProbeReport.builder().connectionReport(copy).recipientResults(List.of()).build();
        assertThat(incomplete.isInterrupted()).isTrue();
        assertThat(incomplete.isSuccessful()).isFalse();
    }

    @Test
    void aCompleteRecipientListCanOutliveAnInterruptedCheck() throws Exception {
        final var connection = report().connected(true).build();
        final var accepted = new SmtpServerResponse(250, "250 OK");
        final var recipient = new SmtpRecipientProbeReport.RecipientResult("buyer@example.org", true, accepted);
        final var complete = SmtpRecipientProbeReport.builder().connectionReport(connection)
                .envelopeSender("sender@example.org").senderResponse(accepted)
                .recipientResults(List.of(recipient)).resetResponse(accepted).build();
        assertThat(complete.isSuccessful()).isTrue();
        assertThat(complete.isInterrupted()).isFalse();
        final var stopped = complete.toBuilder().interrupted(true).build();
        final var copy = (SmtpRecipientProbeReport) roundTrip(stopped.toBuilder().build());
        assertThat(copy.isInterrupted()).isTrue();
        assertThat(copy.isSuccessful()).isFalse();
        assertThat(copy.isComplete()).isTrue();
        assertThat(copy.areAllRecipientsAccepted()).isTrue();
        assertThat(copy.getConnectionReport().isInterrupted()).isFalse();
        assertThat(copy.getConnectionReport().isSuccessful()).isTrue();
        assertThat(connection.toBuilder().interrupted(true).build().isSuccessful()).isFalse();
        assertThat(copy.toBuilder().interrupted(false).build().isSuccessful()).isTrue();
    }

    @Test
    void olderReportsHaveNoRecordedInterruptionEvenWhenTheTextMentionsIt() throws Exception {
        // The earlier recipient and connection reports both used serialVersionUID 1 and had no interruption field.
        final String fixture = "rO0ABXNyADZvcmcuc2ltcGxlamF2YW1haWwuYXBpLm1haWxlci5TbXRwUmVjaXBpZW50UHJvYmVSZXBvcnQAAAAAAAAAAQIABkwAEGNvbm5l"
                + "Y3Rpb25SZXBvcnR0ADRMb3JnL3NpbXBsZWphdmFtYWlsL2FwaS9tYWlsZXIvU210cENvbm5lY3Rpb25SZXBvcnQ7TAAOZW52ZWxvcGVTZW5k"
                + "ZXJ0ABJMamF2YS9sYW5nL1N0cmluZztMABJmYWlsdXJlRGVzY3JpcHRpb25xAH4AAkwAEHJlY2lwaWVudFJlc3VsdHN0ABBMamF2YS91dGls"
                + "L0xpc3Q7TAANcmVzZXRSZXNwb25zZXQAMkxvcmcvc2ltcGxlamF2YW1haWwvYXBpL21haWxlci9TbXRwU2VydmVyUmVzcG9uc2U7TAAOc2Vu"
                + "ZGVyUmVzcG9uc2VxAH4ABHhwc3IAMm9yZy5zaW1wbGVqYXZhbWFpbC5hcGkubWFpbGVyLlNtdHBDb25uZWN0aW9uUmVwb3J0AAAAAAAAAAEC"
                + "ABRaAA1hdXRoZW50aWNhdGVkWgAXYXV0aGVudGljYXRpb25SZXF1ZXN0ZWRaAAljb25uZWN0ZWRJAARwb3J0WgARc3RhcnRUbHNBdHRlbXB0"
                + "ZWRaABFzdGFydFRsc0NvbXBsZXRlZFoACXN1cHBvcnRlZFoACXRsc0FjdGl2ZUwACGFmdGVyVGxzdAAwTG9yZy9zaW1wbGVqYXZhbWFpbC9h"
                + "cGkvbWFpbGVyL1NtdHBDYXBhYmlsaXRpZXM7TAAXYXV0aGVudGljYXRpb25NZWNoYW5pc21xAH4AAkwACWJlZm9yZVRsc3EAfgAHTAALY29t"
                + "cGxldGVkQXR0ABNMamF2YS90aW1lL0luc3RhbnQ7TAASZmFpbHVyZURlc2NyaXB0aW9ucQB+AAJMAAxmYWlsdXJlUGhhc2V0ADNMb3JnL3Np"
                + "bXBsZWphdmFtYWlsL2FwaS9tYWlsZXIvU210cENvbm5lY3Rpb25QaGFzZTtMAAhncmVldGluZ3EAfgACTAAEaG9zdHEAfgACTAAIcHJvdG9j"
                + "b2xxAH4AAkwACXN0YXJ0ZWRBdHEAfgAITAAKdGxzRGV0YWlsc3QALkxvcmcvc2ltcGxlamF2YW1haWwvYXBpL21haWxlci9TbXRwVGxzRGV0"
                + "YWlscztMAAh3YXJuaW5nc3EAfgADeHAAAAEAAAJLAAABAHBwcHNyAA1qYXZhLnRpbWUuU2VylV2EuhsiSLIMAAB4cHcNAgAAAAAAAAAFAAAA"
                + "AHhwcHB0ABJsZWdhY3kuZXhhbXBsZS5vcmd0AARzbXRwc3EAfgAMdw0CAAAAAAAAAAAAAAAAeHBzcgARamF2YS51dGlsLkNvbGxTZXJXjqu2"
                + "OhuoEQMAAUkAA3RhZ3hwAAAAAXcEAAAAAXQAIEFuIGVhcmxpZXIgdGVzdCB3YXMgaW50ZXJydXB0ZWQueHB0ACRUaGUgcmVjaXBpZW50IGNo"
                + "ZWNrIHdhcyBpbnRlcnJ1cHRlZC5zcQB+ABEAAAABdwQAAAAAeHBw";
        try (var input = new ObjectInputStream(new ByteArrayInputStream(Base64.getDecoder().decode(fixture)))) {
            final var sample = (SmtpRecipientProbeReport) input.readObject();
            assertThat(sample.isInterrupted()).isFalse();
            assertThat(sample.getFailureDescription()).contains("interrupted");
            assertThat(sample.getConnectionReport().isInterrupted()).isFalse();
            assertThat(sample.getConnectionReport().getWarnings()).containsExactly("An earlier test was interrupted.");
            assertThat(sample.getConnectionReport().isSuccessful()).isTrue();
        }
    }

    @Test
    void generatedBuilderDefaultsAndReplacementsPreserveIndependentSnapshots() {
        final SmtpConnectionReport initial = SmtpConnectionReport.builder().host("localhost").port(25).protocol("smtp")
                .startedAt(Instant.EPOCH).completedAt(Instant.EPOCH).build();
        assertThat(initial.getWarnings()).isEmpty();
        final List<String> warnings = new ArrayList<>(List.of("first"));
        final SmtpConnectionReport withWarning = initial.toBuilder().warnings(warnings).build();
        warnings.clear();
        assertThat(withWarning.getWarnings()).containsExactly("first");
        assertThat(withWarning.toBuilder().warnings(List.of("replacement")).build().getWarnings()).containsExactly("replacement");
        assertThat(withWarning.getWarnings()).containsExactly("first");
        assertThat(initial.getWarnings()).isEmpty();
    }

    @Test
    void copiesAndSortsCapabilitiesWithoutLosingDuplicates() {
        final List<String> sizes = new ArrayList<>(List.of("123", "123"));
        final Map<String, List<String>> input = new LinkedHashMap<>();
        input.put("size", sizes);
        input.put("X-UNKNOWN", List.of("one\ntwo"));
        input.put("dsn", List.of(""));
        final SmtpCapabilities capabilities = new SmtpCapabilities(input);
        sizes.clear();
        input.clear();
        assertThat(capabilities.getExtensions().keySet()).containsExactly("DSN", "SIZE", "X-UNKNOWN");
        assertThat(capabilities.getExtensions().get("SIZE")).containsExactly("123", "123");
        assertThat(capabilities.getMaximumMessageSize()).isEqualTo(123);
        assertThat(capabilities.supports("dSn")).isTrue();
        assertThat(capabilities.toString()).contains("one\\ntwo").doesNotContain("\n");
        assertThatThrownBy(() -> capabilities.getExtensions().clear()).isInstanceOf(UnsupportedOperationException.class);
        assertThatThrownBy(() -> capabilities.getExtensions().get("SIZE").clear()).isInstanceOf(UnsupportedOperationException.class);
    }

    @ParameterizedTest
    @ValueSource(strings = {"", "1 2", "no limit"})
    void doesNotInventAFixedSizeLimit(final String parameter) {
        final SmtpCapabilities capabilities = new SmtpCapabilities(Map.of("SIZE", List.of(parameter)));
        assertThat(capabilities.supports("SIZE")).isTrue();
        assertThat(capabilities.getMaximumMessageSize()).isNull();
    }

    @Test
    void contradictorySizeAndAbsentSizeAreNotReportedAsLimits() {
        assertThat(new SmtpCapabilities(Map.of("SIZE", List.of("1", "2"))).getMaximumMessageSize()).isNull();
        assertThat(new SmtpCapabilities(Map.of()).getMaximumMessageSize()).isNull();
        assertThat(new SmtpCapabilities(Map.of("SIZE", List.of("9223372036854775807"))).getMaximumMessageSize()).isEqualTo(Long.MAX_VALUE);
    }

    @Test
    void reportKeepsOnlyTheApplicableCapabilities() throws Exception {
        final SmtpCapabilities before = new SmtpCapabilities(Map.of("STARTTLS", List.of("")));
        final SmtpCapabilities after = new SmtpCapabilities(Map.of("DSN", List.of("")));
        final SmtpConnectionReport plain = report().connected(true).beforeTls(before).build();
        assertThat(plain.getEffectiveCapabilities()).contains(before);
        assertThat(plain.toBuilder().tlsActive(true).afterTls(after).build().getEffectiveCapabilities()).contains(after);
        assertThat(plain.toBuilder().tlsActive(true).build().getEffectiveCapabilities()).isEmpty();
        assertThat(plain.toBuilder().startTlsAttempted(true).build().getEffectiveCapabilities()).isEmpty();
        final SmtpConnectionReport original = plain.toBuilder().connected(false).greeting("A".repeat(10000)).build();
        assertThat(original.getEffectiveCapabilities()).isEmpty();
        assertThat(original.getGreeting()).hasSizeLessThanOrEqualTo(2055);
        final SmtpConnectionReport copy = (SmtpConnectionReport) roundTrip(original);
        assertThat(copy.toString()).isEqualTo(original.toString());
        assertThatThrownBy(() -> copy.getBeforeTls().orElseThrow().getExtensions().clear())
                .isInstanceOf(UnsupportedOperationException.class);
    }

    @Test
    void authenticationAndCleanupArePartOfSuccessWithoutErasingEarlierFacts() {
        final SmtpConnectionReport connected = report().connected(true).build();
        assertThat(connected.isSuccessful()).isTrue();
        assertThat(connected.toBuilder().authenticationRequested(true).build().isSuccessful()).isFalse();
        assertThat(connected.toBuilder().authenticationRequested(true).authenticated(true).build().isSuccessful()).isTrue();
        final SmtpConnectionReport cleanupFailed = connected.toBuilder().failurePhase(SmtpConnectionPhase.CLOSE)
                .failureDescription("Could not close").build();
        assertThat(cleanupFailed.isSuccessful()).isFalse();
        assertThat(cleanupFailed.isConnected()).isTrue();
    }

    @Test
    void escapesAllDisplayFieldsAndCopiesWarningsAndTlsIdentities() {
        final List<String> identities = new ArrayList<>(List.of("CN=peer\nforged log line"));
        final SmtpTlsDetails tls = new SmtpTlsDetails("TLSv1.3", "cipher\u001b[31m", identities, true, null);
        identities.clear();
        final List<String> warnings = new ArrayList<>(List.of("note\r\nforged\u202e"));
        final SmtpConnectionReport report = report().host("host\nforged").greeting("220 hello\tworld\u2028")
                .tlsDetails(tls).warnings(warnings).failurePhase(SmtpConnectionPhase.EHLO)
                .failureDescription("bad\u0000reply").build();
        warnings.clear();
        assertThat(report.getHost()).isEqualTo("host\\nforged");
        assertThat(report.getGreeting()).isEqualTo("220 hello\\tworld\\u2028");
        assertThat(report.getWarnings()).containsExactly("note\\r\\nforged\\u202e");
        assertThat(report.getFailureDescription()).isEqualTo("bad\\u0000reply");
        assertThat(report.toString()).doesNotContain("\u001b", "\u0000", "\u2028", "\u202e", "\r");
        assertThat(tls.getPeerIdentities()).containsExactly("CN=peer\\nforged log line");
        assertThatThrownBy(() -> report.getWarnings().clear()).isInstanceOf(UnsupportedOperationException.class);
        assertThatThrownBy(() -> tls.getPeerIdentities().clear()).isInstanceOf(UnsupportedOperationException.class);
    }

    @Test
    void oversizedThirdPartySnapshotsAreOmittedWithoutTurningSuccessfulSetupIntoAFailure() throws Exception {
        final SmtpCapabilities oversized = new SmtpCapabilities(Map.of("X-REMOTE", List.of("é".repeat(40000))));
        final SmtpCapabilities small = new SmtpCapabilities(Map.of("SIZE", List.of("123")));
        final SmtpConnectionReport report = report().connected(true).beforeTls(oversized).afterTls(small).tlsActive(true).build();
        assertThat(report.isSuccessful()).isTrue();
        assertThat(report.getBeforeTls()).isEmpty();
        assertThat(report.getEffectiveCapabilities()).containsSame(small);
        assertThat(report.getWarnings()).singleElement().asString().contains("Before TLS", "64 KiB");
        final SmtpConnectionReport copy = (SmtpConnectionReport) roundTrip(report);
        assertThat(copy.toString()).isEqualTo(report.toString());
        assertThat(copy.toBuilder().build().getWarnings()).containsExactlyElementsOf(report.getWarnings());
        assertThat(report().connected(true).beforeTls(oversized).afterTls(oversized).build().getWarnings()).hasSize(2);
    }

    @Test
    void beforeAndAfterTlsHaveIndependentBudgets() {
        final SmtpCapabilities capabilities = new SmtpCapabilities(Map.of("X", List.of("x".repeat(65530))));
        final SmtpConnectionReport report = report().connected(true).tlsActive(true).beforeTls(capabilities).afterTls(capabilities).build();
        assertThat(report.getBeforeTls()).containsSame(capabilities);
        assertThat(report.getAfterTls()).containsSame(capabilities);
        assertThat(report.getWarnings()).isEmpty();
    }

    @Test
    void typedSizeAndCompleteEscapedParametersSurviveSerialization() throws Exception {
        final String longNumber = "0".repeat(5000) + "123";
        final SmtpCapabilities original = new SmtpCapabilities(Map.of("SIZE", List.of(longNumber), "X-TEXT", List.of("one\ntwo\u202e😀")));
        final SmtpCapabilities copy = (SmtpCapabilities) roundTrip(original);
        assertThat(copy.getMaximumMessageSize()).isEqualTo(123);
        assertThat(copy.getExtensions()).isEqualTo(original.getExtensions());
        assertThat(copy.getExtensions().get("SIZE")).containsExactly(longNumber);
        assertThat(((SmtpCapabilities) roundTrip(copy)).toString()).isEqualTo(original.toString());
        assertThatThrownBy(() -> copy.getExtensions().get("SIZE").clear()).isInstanceOf(UnsupportedOperationException.class);
    }

    @Test
    void readsSnapshotsWrittenBeforeTypedSizeFactsWereStored() throws Exception {
        // Written with the original serialVersionUID=1 class, whose only field was the escaped extensions map.
        final String fixture = "rO0ABXNyAC5vcmcuc2ltcGxlamF2YW1haWwuYXBpLm1haWxlci5TbXRwQ2FwYWJpbGl0aWVzAAAAAAAAAAECAAFMAApleHRlbnNpb25z"
                + "dAAPTGphdmEvdXRpbC9NYXA7eHBzcgAlamF2YS51dGlsLkNvbGxlY3Rpb25zJFVubW9kaWZpYWJsZU1hcPGlqP509QdCAgABTAABbXEAfgAB"
                + "eHBzcgARamF2YS51dGlsLlRyZWVNYXAMwfY+LSVq5gMAAUwACmNvbXBhcmF0b3J0ABZMamF2YS91dGlsL0NvbXBhcmF0b3I7eHBwdwQAAAAC"
                + "dAAEU0laRXNyABFqYXZhLnV0aWwuQ29sbFNlcleOq7Y6G6gRAwABSQADdGFneHAAAAABdwQAAAACdAAFMDAxMjN0AAMxMjN4dAAFWC1PTERz"
                + "cQB+AAkAAAABdwQAAAABdAAIb25lXG50d294eA==";
        try (ObjectInputStream input = new ObjectInputStream(new ByteArrayInputStream(Base64.getDecoder().decode(fixture)))) {
            final SmtpCapabilities capabilities = (SmtpCapabilities) input.readObject();
            assertThat(capabilities.getMaximumMessageSize()).isEqualTo(123);
            assertThat(capabilities.getExtensions().get("X-OLD")).containsExactly("one\\ntwo");
            assertThatThrownBy(() -> capabilities.getExtensions().clear()).isInstanceOf(UnsupportedOperationException.class);
        }
    }

    private static Object roundTrip(final Object value) throws Exception {
        final ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        try (ObjectOutputStream output = new ObjectOutputStream(bytes)) {
            output.writeObject(value);
        }
        try (ObjectInputStream input = new ObjectInputStream(new ByteArrayInputStream(bytes.toByteArray()))) {
            return input.readObject();
        }
    }

    private static SmtpConnectionReport.SmtpConnectionReportBuilder report() {
        return SmtpConnectionReport.builder().host("localhost").port(25).protocol("smtp").supported(true)
                .startedAt(Instant.EPOCH).completedAt(Instant.EPOCH.plusSeconds(1)).warnings(List.of());
    }
}
