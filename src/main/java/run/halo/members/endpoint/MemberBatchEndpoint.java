package run.halo.members.endpoint;

import java.util.List;

import static org.springdoc.webflux.core.fn.SpringdocRouteBuilder.route;
import java.util.Map;

import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.context.ReactiveSecurityContextHolder;
import org.springframework.security.core.context.SecurityContext;
import org.springframework.stereotype.Component;
import org.springframework.web.reactive.function.server.RouterFunction;
import org.springframework.web.reactive.function.server.ServerRequest;
import org.springframework.web.reactive.function.server.ServerResponse;

import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import reactor.core.publisher.Mono;
import run.halo.app.core.extension.endpoint.CustomEndpoint;
import run.halo.app.core.user.service.RoleService;
import run.halo.app.extension.GroupVersion;
import run.halo.members.exception.PayloadTooLargeException;
import run.halo.members.service.MemberBatchService;
import run.halo.members.service.MemberBatchService.BatchOperationResult;
import run.halo.members.service.MemberQueryService;
import run.halo.members.service.MemberQueryService.MemberQuery;
import run.halo.members.vo.MemberVo;

/**
 * 成员批量操作 API 端点
 * 提供批量审核、删除、导出等功能
 * 
 * @author Sky
 * @since 2.1.0
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class MemberBatchEndpoint implements CustomEndpoint {

    private final MemberBatchService batchService;
    private final MemberQueryService memberQueryService;
    private final RoleService roleService;

    private static final String MANAGE_ROLE = "role-template-member-manage";

    /** 请求体字节上限：在解析 JSON 之前先看 Content-Length，超限直接 413，不把大包读进内存。 */
    static final long MAX_REQUEST_BYTES = 9_000_000L;

    private boolean bodyTooLarge(ServerRequest request) {
        return request.headers().contentLength().orElse(0L) > MAX_REQUEST_BYTES;
    }

    private Mono<ServerResponse> bodyTooLargeResponse() {
        return payloadTooLarge(new PayloadTooLargeException("请求体过大"));
    }

    @Override
    public RouterFunction<ServerResponse> endpoint() {
        final var tag = "api.member.plugin.halo.run/v1alpha1/MemberBatch";
        return route()
            .GET("members", this::listMembers,
                builder -> builder.operationId("QueryMembers")
                    .description("分页查询成员")
                    .tag(tag))
            .POST("members/-/batch-approve", this::batchApprove,
                builder -> builder.operationId("BatchApproveMember")
                    .description("批量审核成员")
                    .tag(tag))
            .POST("members/-/batch-delete", this::batchDelete,
                builder -> builder.operationId("BatchDeleteMember")
                    .description("批量删除成员")
                    .tag(tag))
            .POST("members/-/batch-change-group", this::batchChangeGroup,
                builder -> builder.operationId("BatchChangeGroup")
                    .description("批量修改分组")
                    .tag(tag))
            .POST("members/-/export-csv", this::exportCSV,
                builder -> builder.operationId("ExportMembersCSV")
                    .description("导出成员数据（CSV）")
                    .tag(tag))
            .POST("members/-/export-json", this::exportJSON,
                builder -> builder.operationId("ExportMembersJSON")
                    .description("导出成员数据（JSON）")
                    .tag(tag))
            .POST("members/-/import-csv", this::importCSV,
                builder -> builder.operationId("ImportMembersCSV")
                    .description("从 CSV 导入成员")
                    .tag(tag))
            .build();
    }

    @Override
    public GroupVersion groupVersion() {
        return GroupVersion.parseAPIVersion("api.member.plugin.halo.run/v1alpha1");
    }

    /**
     * 查询成员列表
     */
    private Mono<ServerResponse> listMembers(ServerRequest request) {
        MemberQuery query = new MemberQuery(
            queryInt(request, "page", 1),
            queryInt(request, "size", 20),
            queryString(request, "keyword"),
            queryString(request, "status"),
            queryString(request, "groupName"),
            queryString(request, "sort")
        );

        return memberQueryService.listMembers(query)
            .flatMap(result -> hasManageRole()
                .map(manage -> manage ? result : redactForView(result)))
            .flatMap(result -> ServerResponse.ok().bodyValue(result))
            .doOnError(error -> log.error("查询成员列表失败", error));
    }

    /**
     * 「成员查看」只读角色只能拿到裁剪 DTO：不含邮箱、QQ、好友链接、头像与任意注解（HALO-049）。
     * 权限读取失败时按 fail-closed 走脱敏分支。
     */
    private static run.halo.app.extension.ListResult<MemberVo> redactForView(
        run.halo.app.extension.ListResult<MemberVo> result) {
        List<MemberVo> items = result.getItems().stream()
            .map(MemberVo::redactedForView)
            .toList();
        return new run.halo.app.extension.ListResult<>(
            result.getPage(), result.getSize(), result.getTotal(), items);
    }

    private Mono<Boolean> hasManageRole() {
        return ReactiveSecurityContextHolder.getContext()
            .map(SecurityContext::getAuthentication)
            .filter(Authentication::isAuthenticated)
            .map(Authentication::getName)
            .filter(name -> !name.isBlank())
            .flatMap(username -> roleService.getRolesByUsername(username).collectList())
            .flatMap(roles -> roleService.contains(
                new java.util.HashSet<>(roles), java.util.Set.of(MANAGE_ROLE)))
            .defaultIfEmpty(false)
            .onErrorReturn(false);
    }

    /**
     * 批量审核成员
     */
    private Mono<ServerResponse> batchApprove(ServerRequest request) {
        return request.bodyToMono(BatchApproveRequest.class)
            .switchIfEmpty(Mono.error(new IllegalArgumentException("请求内容不能为空")))
            .flatMap(req -> {
                if (req.approved() == null) {
                    return Mono.error(new IllegalArgumentException("缺少 approved 参数"));
                }
                return batchService.batchApprove(req.memberNames(), req.approved());
            })
            .flatMap(result -> ServerResponse.ok().bodyValue(result))
            .doOnError(error -> log.error("批量审核失败", error))
            .onErrorResume(PayloadTooLargeException.class, this::payloadTooLarge);
    }

    /**
     * 批量删除成员
     */
    private Mono<ServerResponse> batchDelete(ServerRequest request) {
        return request.bodyToMono(BatchRequest.class)
            .switchIfEmpty(Mono.error(new IllegalArgumentException("请求内容不能为空")))
            .flatMap(req -> batchService.batchDelete(req.memberNames()))
            .flatMap(result -> ServerResponse.ok().bodyValue(result))
            .doOnError(error -> log.error("批量删除失败", error))
            .onErrorResume(PayloadTooLargeException.class, this::payloadTooLarge);
    }

    /**
     * 批量修改分组
     */
    private Mono<ServerResponse> batchChangeGroup(ServerRequest request) {
        return request.bodyToMono(BatchChangeGroupRequest.class)
            .switchIfEmpty(Mono.error(new IllegalArgumentException("请求内容不能为空")))
            .flatMap(req -> batchService.batchChangeGroup(req.memberNames(), req.groupName()))
            .flatMap(result -> ServerResponse.ok().bodyValue(result))
            .doOnError(error -> log.error("批量修改分组失败", error))
            .onErrorResume(PayloadTooLargeException.class, this::payloadTooLarge);
    }

    /**
     * 导出CSV
     */
    private Mono<ServerResponse> exportCSV(ServerRequest request) {
        if (bodyTooLarge(request)) {
            return bodyTooLargeResponse();
        }
        return request.bodyToMono(ExportRequest.class)
            .defaultIfEmpty(new ExportRequest(List.of()))
            .flatMap(req -> ServerResponse.ok()
                .contentType(MediaType.parseMediaType("text/csv;charset=UTF-8"))
                .header("Content-Disposition", "attachment; filename=members.csv")
                .body(batchService.exportToCSVChunks(req.memberNames()), String.class))
            .doOnError(error -> log.error("导出CSV失败", error))
            .onErrorResume(PayloadTooLargeException.class, this::payloadTooLarge);
    }

    /**
     * 导出JSON
     */
    private Mono<ServerResponse> exportJSON(ServerRequest request) {
        if (bodyTooLarge(request)) {
            return bodyTooLargeResponse();
        }
        return request.bodyToMono(ExportRequest.class)
            .defaultIfEmpty(new ExportRequest(List.of()))
            .flatMap(req -> ServerResponse.ok()
                .contentType(MediaType.APPLICATION_JSON)
                .header("Content-Disposition", "attachment; filename=members.json")
                .body(batchService.exportToJSONChunks(req.memberNames()), String.class))
            .doOnError(error -> log.error("导出JSON失败", error))
            .onErrorResume(PayloadTooLargeException.class, this::payloadTooLarge);
    }

    /**
     * 从 CSV 导入成员
     */
    private Mono<ServerResponse> importCSV(ServerRequest request) {
        if (bodyTooLarge(request)) {
            return bodyTooLargeResponse();
        }
        return request.bodyToMono(ImportCsvRequest.class)
            .flatMap(req -> {
                if (req.csvData() == null || req.csvData().isBlank()) {
                    return ServerResponse.badRequest().bodyValue(
                        BatchOperationResult.failed(0, "CSV 数据为空"));
                }
                return batchService.batchImportFromCSV(req.csvData(), req.defaultGroup())
                    .flatMap(result -> ServerResponse.ok().bodyValue(result));
            })
            .doOnError(error -> log.error("导入CSV失败", error))
            .onErrorResume(PayloadTooLargeException.class, this::payloadTooLarge);
    }

    // 请求对象
    public record BatchRequest(List<String> memberNames) {}
    public record BatchApproveRequest(List<String> memberNames, Boolean approved) {}
    public record BatchChangeGroupRequest(List<String> memberNames, String groupName) {}
    public record ExportRequest(List<String> memberNames) {}
    public record ImportCsvRequest(String csvData, String defaultGroup) {}

    private Mono<ServerResponse> payloadTooLarge(PayloadTooLargeException error) {
        return ServerResponse.status(HttpStatus.PAYLOAD_TOO_LARGE)
            .contentType(MediaType.APPLICATION_JSON)
            .bodyValue(Map.of("message", String.valueOf(error.getMessage())));
    }

    private int queryInt(ServerRequest request, String name, int defaultValue) {
        return request.queryParam(name)
            .map(value -> {
                try {
                    return Integer.parseInt(value);
                } catch (NumberFormatException e) {
                    return defaultValue;
                }
            })
            .orElse(defaultValue);
    }

    private String queryString(ServerRequest request, String name) {
        return request.queryParam(name).orElse(null);
    }
}
