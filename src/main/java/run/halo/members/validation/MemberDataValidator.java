package run.halo.members.validation;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

import org.apache.commons.lang3.StringUtils;

import run.halo.app.extension.ExtensionClient;
import run.halo.app.extension.ListOptions;
import run.halo.members.Member;
import run.halo.members.MemberGroup;

/**
 * 成员 / 分组模型层统一口径与存量脏数据巡检（HALO-079）。
 *
 * <p>分组名、显示名、状态在模型字段上用 Bean Validation 约束，导入/提交等写入口
 * 共用本类做前置校验；存量数据由定时任务输出清单，便于管理员逐条清理。
 */
public final class MemberDataValidator {

    public static final int MAX_GROUP_NAME = 50;
    public static final int MAX_DISPLAY_NAME = 100;
    public static final Set<String> VALID_STATUSES = Set.of(
        "PENDING", "APPROVED", "REJECTED", "WITHDRAW_REQUESTED");

    private MemberDataValidator() {
    }

    /** 分组名：1–50 字符，不含任何控制字符（允许含空格的分组名往返，HALO-066）。 */
    public static boolean validGroupName(String groupName) {
        return StringUtils.isNotBlank(groupName)
            && groupName.length() <= MAX_GROUP_NAME
            && !groupName.matches(".*\\p{Cntrl}.*");
    }

    /** 账号显示名：1–100 字符，不含任何控制字符。 */
    public static boolean validDisplayName(String displayName) {
        return StringUtils.isNotBlank(displayName)
            && displayName.length() <= MAX_DISPLAY_NAME
            && !displayName.matches(".*\\p{Cntrl}.*");
    }

    public static boolean validStatus(String status) {
        return status != null && VALID_STATUSES.contains(status);
    }

    /**
     * 存量脏数据清单：伪分组（引用不存在的分组资源）、分组显示名重复、
     * 非法显示名与非法状态。只读巡检，不改数据。
     */
    public static List<String> dirtyDataReport(ExtensionClient client) {
        List<String> issues = new ArrayList<>();
        List<MemberGroup> groups = client.listAll(MemberGroup.class,
            new ListOptions(), run.halo.app.extension.ExtensionUtil.defaultSort());
        Set<String> groupNames = new HashSet<>();
        var displayNames = new HashMap<String, String>();
        for (MemberGroup group : groups) {
            String name = group.getMetadata() == null ? "" : group.getMetadata().getName();
            if (StringUtils.isNotBlank(name)) {
                groupNames.add(name);
            }
            String display = group.getSpec() == null ? null : group.getSpec().getDisplayName();
            if (!StringUtils.isNotBlank(display)) {
                issues.add("分组 " + name + " 缺少显示名");
            } else {
                String previous = displayNames.putIfAbsent(display, name);
                if (previous != null) {
                    issues.add("分组显示名「" + display + "」重复：" + previous + " / " + name);
                }
            }
            if (display != null && !validDisplayName(display)) {
                issues.add("分组 " + name + " 显示名不合法（长度或控制字符）");
            }
        }
        List<Member> members = client.listAll(Member.class,
            new ListOptions(), run.halo.app.extension.ExtensionUtil.defaultSort());
        for (Member member : members) {
            String name = member.getMetadata() == null ? "?" : member.getMetadata().getName();
            var spec = member.getSpec();
            if (spec == null) {
                issues.add("成员 " + name + " 缺少 spec");
                continue;
            }
            if (spec.getGroupName() != null && !spec.getGroupName().isEmpty()
                && !groupNames.contains(spec.getGroupName())) {
                issues.add("成员 " + name + " 引用了不存在的分组：" + spec.getGroupName());
            }
            if (spec.getStatus() != null && !validStatus(spec.getStatus())) {
                issues.add("成员 " + name + " 状态非法：" + spec.getStatus());
            }
            if (spec.getDisplayName() != null && !validDisplayName(spec.getDisplayName())) {
                issues.add("成员 " + name + " 显示名不合法");
            }
        }
        return issues;
    }
}
