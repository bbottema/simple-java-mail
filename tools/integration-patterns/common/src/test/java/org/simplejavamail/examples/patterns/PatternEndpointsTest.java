package org.simplejavamail.examples.patterns;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.simplejavamail.api.SimpleJavaMail;
import org.simplejavamail.config.ConfigLoader;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.jdbc.core.JdbcTemplate;

import java.nio.charset.StandardCharsets;
import java.util.Map;
import java.util.List;
import java.util.function.Consumer;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.startsWith;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

class PatternEndpointsTest {
    private final JobStore jobs = mock(JobStore.class);
    private final PatternPorts.FeedbackSink sink = mock(PatternPorts.FeedbackSink.class);
    private final ObjectProvider<PatternPorts.FeedbackSink> feedback = mock(ObjectProvider.class);
    private final PatternEndpoints endpoints = new PatternEndpoints(SimpleJavaMail.withConfig(ConfigLoader.builder().load()),
            jobs, mock(PatternPorts.WorkTrigger.class), feedback);

    @Test
    void aMatchingEnvelopeAloneCannotSettleAnotherMailboxOrAnUnsentJob() {
        JdbcTemplate database = mock(JdbcTemplate.class);
        var reports = reportsFor(database);
        when(database.queryForMap(anyString(), eq("job-1"))).thenReturn(
                Map.of("state", "SUBMITTED", "submission_status", "ACCEPTED", "accepted", "other@example.test"),
                Map.of("state", "READY"),
                Map.of("state", "HELD", "submission_status", "UNKNOWN", "accepted", ""));

        for (int i = 0; i < 3; i++) {
            assertEquals("REVIEW", reports.report(report()).get("result"));
        }
        verify(database, times(3)).update(startsWith("INSERT INTO application_events"), eq("job-1"), eq("FEEDBACK_NEEDS_REVIEW"), anyString());
        verify(database, never()).update(startsWith("UPDATE mail_jobs"), any(Object[].class));
        verifyNoInteractions(feedback, sink);
    }

    @Test
    void aSingleExpandedAddressCanRepresentSeveralMailboxes() {
        JdbcTemplate database = mock(JdbcTemplate.class);
        var reports = reportsFor(database);
        when(database.queryForMap(anyString(), eq("job-1"))).thenReturn(Map.of(
                "state", "SUBMITTED", "submission_status", "ACCEPTED", "accepted", "reader@example.test"));
        String content = new String(report(), StandardCharsets.US_ASCII)
                .replace("failed", "expanded").replace("5.1.1", "2.0.0");

        assertEquals("REVIEW", reports.report(content.getBytes(StandardCharsets.US_ASCII)).get("result"));
        verifyNoInteractions(feedback, sink);
    }

    @Test
    void forwardingNeedsReviewBeforeAMailboxCanDecideTheJob() {
        String content = new String(report(), StandardCharsets.US_ASCII)
                .replace("Final-Recipient:", "Original-Recipient: rfc822; other@example.test\r\nFinal-Recipient:");
        assertEquals("REVIEW", endpoints.report(content.getBytes(StandardCharsets.US_ASCII)).get("result"));
        verify(jobs).event(eq(null), eq("REPORT_NEEDS_REVIEW"), anyString());
        verifyNoInteractions(feedback, sink);
    }

    @ParameterizedTest
    @CsvSource({"delivered,5.1.1", "relayed,4.4.1", "delayed,2.0.0", "delayed,5.1.1", "failed,2.0.0"})
    void inconsistentReportsCannotChangeTheJob(String action, String code) {
        JdbcTemplate database = mock(JdbcTemplate.class);
        var reports = reportsFor(database);
        when(database.queryForMap(anyString(), eq("job-1"))).thenReturn(accepted(null));
        assertEquals("REVIEW", reports.report(report(action, code)).get("result"));
        verify(database, never()).update(startsWith("UPDATE mail_jobs"), any(Object[].class));
        verifyNoInteractions(feedback, sink);
    }

    @Test
    void aRewrappedDelayAfterARelayReportCannotTriggerTheSameHandoffAgain() {
        JdbcTemplate database = mock(JdbcTemplate.class);
        var reports = reportsFor(database);
        invokeAvailableSink();
        when(database.queryForMap(anyString(), eq("job-1"))).thenReturn(accepted(null), accepted("DELAYED"), accepted("RELAYED"));
        when(database.update(startsWith("INSERT INTO projected_actions"), any(Object[].class))).thenReturn(1, 1, 0);
        assertEquals("RECORDED", reports.report(report("delayed", "4.4.1")).get("result"));
        assertEquals("RECORDED", reports.report(report("relayed", "2.0.0")).get("result"));
        assertEquals("DUPLICATE", reports.report(report("delayed", "4.2.2")).get("result"));
        verify(sink).accept("job-1", "DELAYED");
        verify(sink).accept("job-1", "RELAYED");
        verify(database, times(2)).update(startsWith("UPDATE mail_jobs"), any(Object[].class));
    }

    @Test
    void aTemporaryProblemMayEndInAbandonedDelivery() {
        JdbcTemplate database = mock(JdbcTemplate.class);
        var reports = reportsFor(database);
        when(database.queryForMap(anyString(), eq("job-1"))).thenReturn(accepted(null));
        assertEquals("RECORDED", reports.report(report("failed", "4.4.1")).get("result"));
    }

    private Map<String, Object> accepted(String action) {
        var row = new java.util.HashMap<String, Object>();
        row.put("state", "SUBMITTED");
        row.put("submission_status", "ACCEPTED");
        row.put("accepted", "reader@example.test");
        row.put("delivery_action", action);
        return row;
    }

    private byte[] report(String action, String code) {
        return new String(report(), StandardCharsets.US_ASCII)
                .replace("failed", action).replace("5.1.1", code).getBytes(StandardCharsets.US_ASCII);
    }

    @Test
    void onlyOneBusinessEventForTheAcceptedMailboxEvenAfterRepeatedOrLateReports() {
        JdbcTemplate database = mock(JdbcTemplate.class);
        var reports = reportsFor(database);
        invokeAvailableSink();
        Map<String, Object> partial = Map.of("state", "HELD", "submission_status", "PARTIALLY_ACCEPTED", "accepted", "reader@example.test");
        Map<String, Object> settled = Map.of("state", "HELD", "submission_status", "PARTIALLY_ACCEPTED",
                "accepted", "reader@example.test", "delivery_action", "FAILED", "delivery_status", "5.1.1");
        when(database.queryForMap(anyString(), eq("job-1"))).thenReturn(partial, settled);
        when(database.update(startsWith("INSERT INTO received_reports"), any(Object[].class))).thenReturn(1, 0, 1, 1, 1);
        String content = new String(report(), StandardCharsets.US_ASCII);

        assertEquals("RECORDED", reports.report(report()).get("result"));
        assertEquals("DUPLICATE", reports.report(report()).get("result"));
        assertEquals("DUPLICATE", reports.report(("Subject: Reposted\r\n" + content).getBytes(StandardCharsets.US_ASCII)).get("result"));
        assertEquals("IGNORED_OUT_OF_ORDER", reports.report(content.replace("failed", "delayed").replace("5.1.1", "4.4.1")
                .getBytes(StandardCharsets.US_ASCII)).get("result"));
        assertEquals("REVIEW", reports.report(content.replace("reader@", "reject@").getBytes(StandardCharsets.US_ASCII)).get("result"));
        verify(sink).accept("job-1", "FAILED");
        verify(database, times(2)).update(startsWith("INSERT INTO application_events"), eq("job-1"), eq("DUPLICATE_REPORT"), anyString());
        verify(database, times(2)).update(startsWith("INSERT INTO application_events"), eq("job-1"), eq("FEEDBACK_NEEDS_REVIEW"), anyString());
    }

    private PatternEndpoints reportsFor(JdbcTemplate database) {
        when(database.update(startsWith("INSERT INTO received_reports"), any(Object[].class))).thenReturn(1);
        when(database.update(startsWith("INSERT INTO projected_actions"), any(Object[].class))).thenReturn(1);
        when(database.queryForList(anyString(), eq(String.class), eq("attempt-1"))).thenReturn(List.of("job-1"));
        return new PatternEndpoints(SimpleJavaMail.withConfig(ConfigLoader.builder().load()), new JobStore(database),
                mock(PatternPorts.WorkTrigger.class), feedback);
    }

    @Test
    void failedHandoffIsVisibleAndDuplicateReportsDoNotSilentlyRepublishIt() {
        when(jobs.recordFeedback(anyString(), eq("attempt-1"), eq("reader@example.test"), eq("FAILED"), eq("5.1.1")))
                .thenReturn(new JobStore.FeedbackResult("RECORDED", "job-1"), new JobStore.FeedbackResult("DUPLICATE", null));
        invokeAvailableSink();
        doThrow(new IllegalStateException("Workflow service is unavailable")).when(sink).accept("job-1", "FAILED");

        Map<String, Object> first = endpoints.report(report());
        Map<String, Object> duplicate = endpoints.report(report());

        assertEquals("RECORDED_HANDOFF_FAILED", first.get("result"));
        assertEquals("DUPLICATE", duplicate.get("result"));
        verify(jobs).event(eq("job-1"), eq("FEEDBACK_HANDOFF_FAILED"), anyString());
        verify(sink, times(1)).accept("job-1", "FAILED");
    }

    @Test
    void failedReportPersistenceNeverCallsTheDownstreamSink() {
        RuntimeException unavailable = new IllegalStateException("SQL is unavailable");
        when(jobs.recordFeedback(anyString(), anyString(), anyString(), anyString(), anyString())).thenThrow(unavailable);

        assertSame(unavailable, assertThrows(RuntimeException.class, () -> endpoints.report(report())));

        verifyNoInteractions(feedback, sink);
    }

    @SuppressWarnings("unchecked")
    private void invokeAvailableSink() {
        doAnswer(call -> {
            Consumer<PatternPorts.FeedbackSink> consumer = call.getArgument(0);
            consumer.accept(sink);
            return null;
        }).when(feedback).ifAvailable(any(Consumer.class));
    }

    private byte[] report() {
        return ("From: postmaster@example.test\r\n"
                + "To: sender@example.test\r\n"
                + "MIME-Version: 1.0\r\n"
                + "Content-Type: multipart/report; report-type=delivery-status; boundary=report\r\n\r\n"
                + "--report\r\nContent-Type: text/plain\r\n\r\nSynthetic failure\r\n"
                + "--report\r\nContent-Type: message/delivery-status\r\n\r\n"
                + "Reporting-MTA: dns; smtp.example.test\r\nOriginal-Envelope-ID: attempt-1\r\n\r\n"
                + "Final-Recipient: rfc822; reader@example.test\r\nAction: failed\r\nStatus: 5.1.1\r\n\r\n"
                + "--report--\r\n").getBytes(StandardCharsets.US_ASCII);
    }
}
