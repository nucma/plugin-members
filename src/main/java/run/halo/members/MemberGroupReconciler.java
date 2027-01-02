package run.halo.members;

import org.springframework.stereotype.Component;

import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import run.halo.app.extension.ExtensionClient;
import run.halo.app.extension.ListOptions;
import run.halo.app.extension.controller.Controller;
import run.halo.app.extension.controller.ControllerBuilder;
import run.halo.app.extension.controller.Reconciler;
import run.halo.members.finders.impl.MemberFinderImpl;

/**
 * Keeps public member query cache in sync with group changes.
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class MemberGroupReconciler implements Reconciler<Reconciler.Request> {

    private final MemberFinderImpl memberFinder;
    private final ExtensionClient client;

    @Override
    public Result reconcile(Request request) {
        log.debug("Reconciling member group cache: {}", request.name());
        auditDuplicateDisplayName(request.name());
        // 分组变更只需要重算「分组定义」与「按分组聚合」两个视图；
        // 成员自身的列表查询（flat / by-group）只依赖成员数据，不必跟着清。
        memberFinder.evictGroupDefinitionsCache();
        return Result.doNotRetry();
    }

    /** 分组显示名重复会让导入按别名解析出现歧义，任意入口写入后都由 Reconciler 审计告警（HALO-079）。 */
    private void auditDuplicateDisplayName(String changedName) {
        try {
            var groups = run.halo.members.validation.MemberDataValidator.scanGroups(client);
            var seen = new java.util.HashMap<String, String>();
            for (MemberGroup group : groups) {
                String name = group.getMetadata() == null ? "" : group.getMetadata().getName();
                String display = group.getSpec() == null ? null : group.getSpec().getDisplayName();
                if (display == null || display.isBlank()) {
                    continue;
                }
                String previous = seen.putIfAbsent(display, name);
                if (previous != null && (changedName.equals(name) || changedName.equals(previous))) {
                    log.warn("[AUDIT][DUPLICATE-GROUP] 分组显示名「{}」重复：{} / {}，请重命名其中一个",
                        run.halo.members.validation.MemberDataValidator.sanitizeLog(display),
                        previous, name);
                }
            }
        } catch (RuntimeException error) {
            log.warn("分组显示名唯一性巡检失败: {}", error.toString());
        }
    }

    @Override
    public Controller setupWith(ControllerBuilder builder) {
        return builder
            .extension(new MemberGroup())
            .build();
    }
}
