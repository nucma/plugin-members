package run.halo.members.mcp;

import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import org.springframework.beans.factory.ObjectProvider;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.context.ReactiveSecurityContextHolder;
import org.springframework.security.core.context.SecurityContext;

import com.fasterxml.jackson.databind.ObjectMapper;

import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import run.halo.app.core.user.service.RoleService;
import run.halo.app.extension.ListResult;
import run.halo.app.extension.Metadata;
import run.halo.app.extension.ReactiveExtensionClient;
import run.halo.app.infra.ExternalLinkProcessor;
import run.halo.members.Member;
import run.halo.members.MemberConstant;
import run.halo.members.MemberGroup;
import run.halo.members.finders.MemberFinder;
import run.halo.members.service.ClaimTokenService;
import run.halo.members.service.MemberBatchService;
import run.halo.members.service.MemberQueryService;
import run.halo.members.service.MemberStatisticsService;
import run.halo.members.service.MemberWithdrawReviewService;
import run.halo.members.service.SettingConfigMember;
import run.halo.members.utils.AvatarUtils;
import run.halo.members.utils.QqLinkUtils;
import run.halo.members.vo.MemberGroupVo;
import run.halo.members.vo.MemberVo;
import run.halo.mcpserver.api.McpToolAnnotations;
import run.halo.mcpserver.api.McpToolDefinition;
import run.halo.mcpserver.api.McpToolException;
import run.halo.mcpserver.api.McpToolInvocation;
import run.halo.mcpserver.api.McpToolProvider;
import run.halo.mcpserver.api.McpToolResult;

/**
 * 成员 MCP 工具 · 审核域：申请与撤回审核、撤回记录查询、待审核批量通过。
 *
 * @since 1.5.0
 */
public class MemberMcpReviewProvider extends AbstractMemberMcpToolProvider {

    private final MemberBatchService memberBatchService;
    private final MemberWithdrawReviewService withdrawReviewService;
    private final MemberQueryService memberQueryService;

    public MemberMcpReviewProvider(RoleService roleService, ReactiveExtensionClient client,
        MemberFinder memberFinder,
        MemberBatchService memberBatchService,
        MemberWithdrawReviewService withdrawReviewService,
        MemberQueryService memberQueryService
        ) {
        super(roleService, client, memberFinder);
        this.memberBatchService = memberBatchService;
        this.withdrawReviewService = withdrawReviewService;
        this.memberQueryService = memberQueryService;
    }

    @Override
    public Flux<McpToolDefinition> tools() {
        return Flux.just(
            reviewMemberSubmissionsTool(),
            listMemberSubmissionsTool(),
            approveMemberSubmissionTool(),
            rejectMemberSubmissionTool(),
            reviewMemberWithdrawalsTool(),
            listMemberWithdrawalsTool(),
            autoApprovePendingTool());
    }

    private McpToolDefinition reviewMemberSubmissionsTool() {
        return McpToolDefinition.builder()
            .name("review_member_submissions")
            .title("Review member submissions")
            .description("Approve or reject member applications in bulk. Each name must be an "
                + "existing member; rejected members are kept for audit.")
            .displayTitle("审核成员申请")
            .displayDescription("批量通过或拒绝成员申请，需成员管理权限。")
            .category(CATEGORY_REVIEW)
            .inputSchema(objectSchema(Map.of(
                "names", stringArrayProperty("Member account names to review."),
                "approved", booleanProperty("true to approve, false to reject.")),
                List.of("names", "approved")))
            .annotations(McpToolAnnotations.defaults("Review member submissions"))
            .permission(invocation -> canManage())
            .handler(invocation -> execute(invocation, canManage(), args -> {
                var names = requireNames(args);
                var approved = requireBoolean(args, "approved");
                return memberBatchService.batchApprove(names, approved)
                    .map(result -> McpToolResult.success(batchContent(result),
                        result.message()));
            }))
            .build();
    }

    private McpToolDefinition reviewMemberWithdrawalsTool() {
        return McpToolDefinition.builder()
            .name("review_member_withdrawals")
            .title("Review member withdrawals")
            .description("Approve or reject pending withdrawal requests. Approving takes the "
                + "member off the public list; rejecting restores the previous status and "
                + "notifies the member. Find candidates with "
                + "list_members status=WITHDRAW_REQUESTED.")
            .displayTitle("审核撤回申请")
            .displayDescription("批量批准或拒绝成员撤回申请，行为与后台撤回审核一致（含邮件通知）。")
            .category(CATEGORY_REVIEW)
            .inputSchema(objectSchema(Map.of(
                "names", stringArrayProperty("Member account names whose withdrawal requests "
                    + "should be reviewed."),
                "approved", booleanProperty("true to approve the withdrawal, false to reject.")),
                List.of("names", "approved")))
            .annotations(McpToolAnnotations.defaults("Review member withdrawals"))
            .permission(invocation -> canManage())
            .handler(invocation -> execute(invocation, canManage(), args -> {
                var names = requireNames(args);
                var approved = requireBoolean(args, "approved");
                return Flux.fromIterable(names)
                    .concatMap(name -> withdrawReviewService.review(name, approved)
                        .map(result -> reviewItem(name, "REVIEWED", result.message()))
                        .onErrorResume(
                            MemberWithdrawReviewService.MemberNotFoundException.class,
                            error -> Mono.just(reviewItem(name, "NOT_FOUND",
                                error.getMessage())))
                        .onErrorResume(
                            MemberWithdrawReviewService.AlreadyReviewedException.class,
                            error -> Mono.just(reviewItem(name, "ALREADY_REVIEWED",
                                error.getMessage()))))
                    .collectList()
                    .map(items -> {
                        long reviewed = items.stream()
                            .filter(item -> "REVIEWED".equals(item.get("status")))
                            .count();
                        Map<String, Object> content = new LinkedHashMap<>();
                        content.put("approved", approved);
                        content.put("total", items.size());
                        content.put("reviewed", reviewed);
                        content.put("failed", items.size() - reviewed);
                        content.put("items", items);
                        return McpToolResult.success(content,
                            "%d of %d withdrawal requests reviewed"
                                .formatted(reviewed, items.size()));
                    });
            }))
            .build();
    }

    private McpToolDefinition listMemberWithdrawalsTool() {
        return McpToolDefinition.builder()
            .name("list_member_withdrawals")
            .title("List withdrawal requests")
            .description("List members waiting for a withdrawal decision, including the reason "
                + "the member gave and the status to restore if the request is rejected. Use "
                + "review_member_withdrawals afterwards to decide.")
            .displayTitle("撤回申请列表")
            .displayDescription("列出待处理的撤回申请，含撤回理由与撤回前状态，便于审核前先核对。")
            .category(CATEGORY_REVIEW)
            .inputSchema(objectSchema(Map.of(
                "limit", integerProperty("Maximum requests to return. 1-200, default 50.")),
                List.of()))
            .annotations(McpToolAnnotations.readOnly("List withdrawal requests"))
            .permission(invocation -> canView())
            .handler(invocation -> execute(invocation, canView(), args -> {
                final int limit = Math.clamp(intArg(args, "limit", 50), 1, 200);
                return client.list(Member.class, member -> member.getSpec() != null
                        && "WITHDRAW_REQUESTED".equals(member.getSpec().getStatus()), null)
                    .collectList()
                    .map(members -> {
                        var items = members.stream().limit(limit)
                            .map(this::withdrawalItem)
                            .toList();
                        Map<String, Object> content = new LinkedHashMap<>();
                        content.put("pending", members.size());
                        content.put("returned", items.size());
                        content.put("items", items);
                        return McpToolResult.success(content,
                            items.size() + " of " + members.size()
                                + " withdrawal request(s) returned");
                    });
            }))
            .build();
    }

    private Map<String, Object> withdrawalItem(Member member) {
        var spec = member.getSpec();
        Map<String, Object> item = new LinkedHashMap<>();
        item.put("name", member.getMetadata().getName());
        item.put("displayName", spec.getDisplayName());
        item.put("school", spec.getSchool());
        item.put("email",
            run.halo.members.utils.EmailUtils.resolveEmail(spec.getEmail(), spec.getQq()));
        item.put("qq", spec.getQq());
        item.put("groupName", spec.getGroupName());
        item.put("hasFriendLink", spec.getQqFriendLink() != null
            && !spec.getQqFriendLink().isBlank());
        item.put("reason", annotation(member, MemberConstant.WITHDRAW_REASON));
        item.put("statusBefore", annotation(member, MemberConstant.WITHDRAW_STATUS_BEFORE));
        return item;
    }

    private McpToolDefinition autoApprovePendingTool() {
        return McpToolDefinition.builder()
            .name("auto_approve_pending")
            .title("Auto approve pending members")
            .description("Approve pending member applications that match optional school, "
                + "group and creation-time filters, oldest first. Defaults to a dry run that "
                + "only lists candidates; pass dryRun=false to approve them. Use "
                + "review_member_submissions when the member names are already known.")
            .displayTitle("自动通过待审核成员")
            .displayDescription("按学校、分组与申请时间筛选待审核成员，默认先预览，再批量通过。")
            .category(CATEGORY_REVIEW)
            .inputSchema(objectSchema(Map.of(
                "dryRun", booleanProperty("When true (default), only list matching pending "
                    + "members without changing anything."),
                "limit", integerProperty("Maximum applications to approve. 1-100, default 20."),
                "school", stringProperty("Only applications whose school contains this "
                    + "keyword."),
                "groupName", stringProperty("Only applications in this member group."),
                "createdBefore", stringProperty("Only applications created before this instant "
                    + "(ISO 8601, e.g. 2026-01-01T00:00:00Z) or date (2026-01-01).")),
                List.of()))
            .annotations(McpToolAnnotations.defaults("Auto approve pending members"))
            .permission(invocation -> canManage())
            .handler(invocation -> execute(invocation, canManage(), args -> {
                final boolean dryRun = booleanArg(args, "dryRun", true);
                final int limit = Math.clamp(intArg(args, "limit", 20), 1, 100);
                final String school = stringArg(args, "school");
                final String groupName = stringArg(args, "groupName");
                final Instant before = instantArg(args, "createdBefore");

                // 待审总数用 countBy（不拉实体），候选走索引下推的流式查询后按
                // 创建时间升序取前 N 条——和原来的 createdTime-asc + limit 完全等价，
                // 但不再受 MAX_SIZE 分页上限影响。
                var pendingCount = memberQueryService.countMembers("PENDING", groupName);
                var candidateList = memberQueryService.streamMembers("PENDING", groupName)
                    .map(MemberVo::from)
                    .filter(member -> schoolMatches(member, school))
                    .filter(member -> withinRange(member, null, before))
                    .collectSortedList(MemberMcpReviewProvider::compareByCreatedAtAsc)
                    .map(all -> all.stream().limit(limit).toList());
                return Mono.zip(pendingCount, candidateList).flatMap(pair -> {
                    var candidates = pair.getT2();

                    Map<String, Object> content = new LinkedHashMap<>();
                    content.put("dryRun", dryRun);
                    content.put("limit", limit);
                    content.put("pendingScanned", pair.getT1());
                    content.put("matched", candidates.size());
                    content.put("candidates", candidates.stream()
                        .map(this::pendingCandidate)
                        .toList());

                    if (dryRun || candidates.isEmpty()) {
                        String message = dryRun
                            ? "Dry run: %d pending members matched".formatted(candidates.size())
                            : "No pending members matched";
                        return Mono.just(McpToolResult.success(content, message));
                    }

                    var names = candidates.stream()
                        .map(member -> member.getMetadata().getName())
                        .toList();
                    return memberBatchService.batchApprove(names, true).map(batch -> {
                        content.put("result", batchContent(batch));
                        return McpToolResult.success(content, batch.message());
                    });
                });
            }))
            .build();
    }

    private static int compareByCreatedAtAsc(MemberVo left, MemberVo right) {
        var leftTime = left.getMetadata().getCreationTimestamp();
        var rightTime = right.getMetadata().getCreationTimestamp();
        if (leftTime == null && rightTime == null) {
            return 0;
        }
        if (leftTime == null) {
            return -1;
        }
        if (rightTime == null) {
            return 1;
        }
        return leftTime.compareTo(rightTime);
    }


    private McpToolDefinition listMemberSubmissionsTool() {
        return McpToolDefinition.builder()
            .name("list_member_submissions")
            .title("List member submissions")
            .description("List members waiting for an approval decision, newest first. Each "
                + "item returns name, display name, school, QQ, group, status and submit time "
                + "only - claim or withdraw tokens are never exposed. Use "
                + "approve_member_submission or reject_member_submission afterwards.")
            .displayTitle("待审成员申请")
            .displayDescription("列出待审核的成员申请（姓名/学校/QQ/分组/状态/提交时间），不含任何令牌。")
            .category(CATEGORY_REVIEW)
            .inputSchema(objectSchema(Map.of(
                "limit", integerProperty("Maximum applications to return. 1-200, default 50."),
                "groupName", stringProperty("Only applications in this member group."),
                "status", enumProperty(List.of("PENDING", "APPROVED", "REJECTED",
                        "WITHDRAW_REQUESTED"),
                    "Status filter. Default PENDING.")),
                List.of()))
            .annotations(McpToolAnnotations.readOnly("List member submissions"))
            .permission(invocation -> canManage())
            .handler(invocation -> execute(invocation, canManage(), args -> {
                final int limit = Math.clamp(intArg(args, "limit", 50), 1, 200);
                final String groupName = stringArg(args, "groupName");
                final String statusArg = stringArg(args, "status");
                final String status = statusArg == null ? "PENDING" : statusArg;

                var total = memberQueryService.countMembers(status, groupName);
                var items = memberQueryService.streamMembers(status, groupName)
                    .map(MemberVo::from)
                    .take(limit)
                    .map(this::submissionItem)
                    .collectList();
                return Mono.zip(total, items).map(pair -> {
                    Map<String, Object> content = new LinkedHashMap<>();
                    content.put("status", status);
                    content.put("groupName", groupName == null ? "" : groupName);
                    content.put("total", pair.getT1());
                    content.put("returned", pair.getT2().size());
                    content.put("items", pair.getT2());
                    return McpToolResult.success(content,
                        "%d of %d member submissions".formatted(pair.getT2().size(),
                            pair.getT1()));
                });
            }))
            .build();
    }

    private McpToolDefinition approveMemberSubmissionTool() {
        return McpToolDefinition.builder()
            .name("approve_member_submission")
            .title("Approve a member submission")
            .description("Approve one member application by account name. Optionally record a "
                + "review note; the member is notified with the plugin's usual review mail.")
            .displayTitle("通过成员申请")
            .displayDescription("按成员名通过单个申请，可附带审核说明。")
            .category(CATEGORY_REVIEW)
            .inputSchema(objectSchema(Map.of(
                "name", stringProperty("Member account name (metadata.name)."),
                "note", stringProperty("Optional review note shown to the member.")),
                List.of("name")))
            .annotations(McpToolAnnotations.defaults("Approve a member submission"))
            .permission(invocation -> canManage())
            .handler(invocation -> execute(invocation, canManage(), args ->
                reviewOne(requireString(args, "name"), true, stringArg(args, "note"))))
            .build();
    }

    private McpToolDefinition rejectMemberSubmissionTool() {
        return McpToolDefinition.builder()
            .name("reject_member_submission")
            .title("Reject a member submission")
            .description("Reject one member application by account name. The member record is "
                + "kept for audit; provide a reason so the rejection mail is actionable.")
            .displayTitle("拒绝成员申请")
            .displayDescription("按成员名拒绝单个申请，可附拒绝理由（保留记录，仅变更状态）。")
            .category(CATEGORY_REVIEW)
            .inputSchema(objectSchema(Map.of(
                "name", stringProperty("Member account name (metadata.name)."),
                "reason", stringProperty("Why the application is rejected, sent to the "
                    + "member.")),
                List.of("name")))
            .annotations(McpToolAnnotations.defaults("Reject a member submission"))
            .permission(invocation -> canManage())
            .handler(invocation -> execute(invocation, canManage(), args ->
                reviewOne(requireString(args, "name"), false, stringArg(args, "reason"))))
            .build();
    }

    /**
     * 单个申请的通过/拒绝：与后台审核弹窗写入同一组注解，
     * 让通知、状态徽标与审计信息都走既有链路。
     */
    private Mono<McpToolResult> reviewOne(String name, boolean approved, String note) {
        return client.fetch(Member.class, name)
            .switchIfEmpty(Mono.error(new McpToolException("NOT_FOUND",
                "Member '" + name + "' does not exist.")))
            .flatMap(member -> {
                var spec = member.getSpec();
                if (spec == null) {
                    return Mono.error(new McpToolException("INVALID_STATE",
                        "Member '" + name + "' has no spec."));
                }
                // 状态守卫：仅待审（PENDING）可审核，避免覆盖撤回中/已审状态并重复发通知
                if (!"PENDING".equals(spec.getStatus())) {
                    return Mono.error(new McpToolException("INVALID_STATE",
                        "Member '" + name + "' is not PENDING (current: "
                            + spec.getStatus() + "); only pending applications can be reviewed."));
                }
                spec.setStatus(approved ? "APPROVED" : "REJECTED");
                var annotations = run.halo.app.extension.MetadataUtil
                    .nullSafeAnnotations(member);
                annotations.put(MemberConstant.REVIEW_DESCRIPTION,
                    note == null ? "" : note);
                annotations.put(MemberConstant.REVIEW_ACTION,
                    approved ? "APPROVE" : "REJECT");
                annotations.put(MemberConstant.REVIEW_NOTIFICATION,
                    MemberConstant.REVIEW_NOTIFICATION_PENDING);
                // 列表缓存交给 MemberReconciler 的可见态比对处理（与其它 MCP 写工具一致）。
                return client.update(member);
            })
            .map(updated -> {
                Map<String, Object> content = new LinkedHashMap<>();
                content.put("name", updated.getMetadata().getName());
                content.put("displayName", updated.getSpec().getDisplayName());
                content.put("status", updated.getSpec().getStatus());
                content.put("note", note == null ? "" : note);
                return McpToolResult.success(content, approved
                    ? "Member application approved: " + name
                    : "Member application rejected: " + name);
            });
    }

    private Map<String, Object> submissionItem(MemberVo member) {
        var spec = member.getSpec();
        Map<String, Object> item = new LinkedHashMap<>();
        item.put("name", member.getMetadata().getName());
        item.put("displayName", spec.getDisplayName());
        item.put("school", spec.getSchool());
        item.put("qq", spec.getQq());
        item.put("groupName", spec.getGroupName());
        item.put("status", spec.getStatus());
        item.put("submittedAt", member.getMetadata().getCreationTimestamp());
        return item;
    }

    private static boolean schoolMatches(MemberVo member, String keyword) {
        if (keyword == null) {
            return true;
        }
        String school = member.getSpec().getSchool();
        return school != null && school.toLowerCase().contains(keyword.toLowerCase());
    }

    private Map<String, Object> pendingCandidate(MemberVo member) {
        var spec = member.getSpec();
        Map<String, Object> candidate = new LinkedHashMap<>();
        candidate.put("name", member.getMetadata().getName());
        candidate.put("displayName", spec.getDisplayName());
        candidate.put("school", spec.getSchool());
        candidate.put("groupName", spec.getGroupName());
        candidate.put("origin", spec.getOrigin());
        candidate.put("createdAt", member.getMetadata().getCreationTimestamp());
        return candidate;
    }
}
