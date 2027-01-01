package run.halo.members;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.time.Instant;
import org.junit.jupiter.api.Test;

class CronMemberSubmitReconcilerTest {

    private static final Instant NOW = Instant.parse("2026-08-03T00:00:00Z");

    @Test
    void cleansOnlyExpiredRejectedSubmissionsByDefault() {
        var spec = new CronMemberSubmit.Spec();

        assertTrue(CronMemberSubmitReconciler.shouldClean(
            "REJECTED", NOW.minusSeconds(31L * 24 * 60 * 60), spec, NOW));
        assertFalse(CronMemberSubmitReconciler.shouldClean(
            "REJECTED", NOW.minusSeconds(29L * 24 * 60 * 60), spec, NOW));
        assertFalse(CronMemberSubmitReconciler.shouldClean(
            "PENDING", NOW.minusSeconds(120L * 24 * 60 * 60), spec, NOW));
        assertFalse(CronMemberSubmitReconciler.shouldClean(
            "APPROVED", NOW.minusSeconds(365L * 24 * 60 * 60), spec, NOW));
    }

    @Test
    void pendingCleanupRequiresExplicitOptIn() {
        var spec = new CronMemberSubmit.Spec();
        spec.setCleanupPending(true);
        spec.setPendingRetentionDays(90);

        assertTrue(CronMemberSubmitReconciler.shouldClean(
            "PENDING", NOW.minusSeconds(91L * 24 * 60 * 60), spec, NOW));
        assertFalse(CronMemberSubmitReconciler.shouldClean(
            "PENDING", NOW.minusSeconds(89L * 24 * 60 * 60), spec, NOW));
    }

    @Test
    void backoffFollowsDocumentedLadder() {
        org.junit.jupiter.api.Assertions.assertArrayEquals(
            new int[]{30, 60, 120, 240, 300, 300},
            new int[]{
                CronMemberSubmitReconciler.backoffSeconds(0),
                CronMemberSubmitReconciler.backoffSeconds(30),
                CronMemberSubmitReconciler.backoffSeconds(60),
                CronMemberSubmitReconciler.backoffSeconds(120),
                CronMemberSubmitReconciler.backoffSeconds(240),
                CronMemberSubmitReconciler.backoffSeconds(300)
            });
    }

    @Test
    void reconciliationRetrySequenceIsThirtySixtyOneTwentyTwoFortyThreeHundred() {
        var client = org.mockito.Mockito.mock(run.halo.app.extension.ExtensionClient.class);
        var reconciler = new CronMemberSubmitReconciler(client);
        reconciler.setClock(java.time.Clock.fixed(NOW, java.time.ZoneOffset.UTC));

        var metadata = new run.halo.app.extension.Metadata();
        metadata.setName("cleanup-task");
        metadata.setCreationTimestamp(NOW.minusSeconds(3600));
        var task = new CronMemberSubmit();
        task.setMetadata(metadata);
        var spec = new CronMemberSubmit.Spec();
        spec.setEnabled(true);
        spec.setCron("0 0 0 * * *");
        spec.setCleanupRejected(true);
        task.setSpec(spec);
        var status = new CronMemberSubmit.Status();
        status.setLastScheduledTimestamp(NOW.minusSeconds(24L * 3600));
        task.setStatus(status);

        var memberMetadata = new run.halo.app.extension.Metadata();
        memberMetadata.setName("expired-member");
        memberMetadata.setCreationTimestamp(NOW.minusSeconds(40L * 24 * 60 * 60));
        var member = new Member();
        member.setMetadata(memberMetadata);
        var memberSpec = new Member.MemberSpec();
        memberSpec.setStatus("REJECTED");
        member.setSpec(memberSpec);

        org.mockito.Mockito.when(client.fetch(CronMemberSubmit.class, "cleanup-task"))
            .thenReturn(java.util.Optional.of(task));
        org.mockito.Mockito.when(client.listBy(
            org.mockito.ArgumentMatchers.eq(Member.class),
            org.mockito.ArgumentMatchers.any(),
            org.mockito.ArgumentMatchers.any()))
            .thenReturn(new run.halo.app.extension.ListResult<>(1, 200, 1, java.util.List.of(member)));
        org.mockito.Mockito.doThrow(new RuntimeException("delete failed"))
            .when(client).delete(member);

        var actual = new java.util.ArrayList<Long>();
        for (int i = 0; i < 5; i++) {
            var result = reconciler.reconcile(
                new run.halo.app.extension.controller.Reconciler.Request("cleanup-task"));
            assertTrue(result.reEnqueue(), "第 " + (i + 1) + " 次退避应重入: " + result);
            actual.add(result.retryAfter().getSeconds());
        }
        org.junit.jupiter.api.Assertions.assertEquals(
            java.util.List.of(30L, 60L, 120L, 240L, 300L), actual);
    }
}
