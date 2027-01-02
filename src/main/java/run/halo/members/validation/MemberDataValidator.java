package run.halo.members.validation;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

import org.apache.commons.lang3.StringUtils;

import run.halo.app.extension.ExtensionClient;
import run.halo.app.extension.ExtensionUtil;
import run.halo.app.extension.ListOptions;
import run.halo.app.extension.PageRequestImpl;
import run.halo.members.Member;
import run.halo.members.MemberGroup;

/**
 * 成员 / 分组模型层统一口径与存量脏数据巡检（HALO-079/335/339）。
 *
 * <p>分组名、显示名、状态在模型字段上用 Bean Validation 约束，导入/提交等写入口
 * 共用本类做前置校验；存量数据由定时任务分页限量输出清单，日志单行转义防伪造。</p>
 */
public final class MemberDataValidator {

    public static final int MAX_GROUP_NAME = 100;
    public static final int MAX_DISPLAY_NAME = 100;
    /** 巡检单次最多扫描的成员/分组数，避免大站每小时全表驻留（HALO-339）。 */
    public static final int INSPECTION_SCAN_LIMIT = 20_000;
    /** 巡检最多输出的问题条数，防止一条 warn 拼出无界日志（HALO-079/339）。 */
    public static final int INSPECTION_ISSUE_LIMIT = 50;
    private static final int INSPECTION_PAGE_SIZE = 500;
    public static final Set<String> VALID_STATUSES = Set.of(
        "PENDING", "APPROVED", "REJECTED", "WITHDRAW_REQUESTED");

    private MemberDataValidator() {
    }

    /** 逐字符判定 ISO 控制字符，换行/制表/回车同样拦截（HALO-335）。 */
    public static boolean containsControlChar(String value) {
        if (value == null) {
            return false;
        }
        for (int i = 0; i < value.length(); i++) {
            if (Character.isISOControl(value.charAt(i))) {
                return true;
            }
        }
        return false;
    }

    /** 日志单行化：把换行/回车替换为空格，防止脏数据伪造日志行（HALO-339）。 */
    public static String sanitizeLog(String value) {
        return value == null ? "" : value.replace('\r', ' ').replace('\n', ' ');
    }

    /** 分组名：1–100 字符，不含任何控制字符（与分组显示名上限对齐，HALO-079/335）。 */
    public static boolean validGroupName(String groupName) {
        return StringUtils.isNotBlank(groupName)
            && groupName.length() <= MAX_GROUP_NAME
            && !containsControlChar(groupName);
    }

    /** 账号显示名：1–100 字符，不含任何控制字符。 */
    public static boolean validDisplayName(String displayName) {
        return StringUtils.isNotBlank(displayName)
            && displayName.length() <= MAX_DISPLAY_NAME
            && !containsControlChar(displayName);
    }

    public static boolean validStatus(String status) {
        return status != null && VALID_STATUSES.contains(status);
    }

    /** 写入口校验分组资源是否存在（伪分组一律拒绝，HALO-079）。 */
    public static boolean groupExists(ExtensionClient client, String groupName) {
        if (StringUtils.isBlank(groupName)) {
            return true;
        }
        return client.fetch(MemberGroup.class, groupName).isPresent();
    }

    /** 写入口校验分组显示名唯一（重名一律拒绝，HALO-079）。 */
    public static boolean groupDisplayNameUnique(ExtensionClient client, String displayName,
        String excludeGroupName) {
        if (StringUtils.isBlank(displayName)) {
            return true;
        }
        List<MemberGroup> groups = scan(client, MemberGroup.class);
        for (MemberGroup group : groups) {
            String name = group.getMetadata() == null ? "" : group.getMetadata().getName();
            if (name.equals(excludeGroupName)) {
                continue;
            }
            String existing = group.getSpec() == null ? null : group.getSpec().getDisplayName();
            if (displayName.equals(existing)) {
                return false;
            }
        }
        return true;
    }

    /** 分组显示名唯一性巡检用的有界分页扫描（HALO-339）。 */
    public static List<MemberGroup> scanGroups(ExtensionClient client) {
        return scan(client, MemberGroup.class);
    }

    private static <T extends run.halo.app.extension.Extension> List<T> scan(
        ExtensionClient client, Class<T> type) {
        var result = new ArrayList<T>();
        for (int page = 1; page <= INSPECTION_SCAN_LIMIT / INSPECTION_PAGE_SIZE; page++) {
            var items = client.listBy(type, new ListOptions(),
                PageRequestImpl.of(page, INSPECTION_PAGE_SIZE, ExtensionUtil.defaultSort()))
                .getItems();
            if (items == null || items.isEmpty()) {
                break;
            }
            result.addAll(items);
            if (items.size() < INSPECTION_PAGE_SIZE) {
                break;
            }
        }
        return result;
    }

    /**
     * 存量脏数据清单：伪分组（引用不存在的分组资源）、分组显示名重复、
     * 非法显示名与非法状态。分页限量只读巡检，问题条目已做日志单行化。
     */
    public static List<String> dirtyDataReport(ExtensionClient client) {
        return dirtyDataReport(client, INSPECTION_ISSUE_LIMIT);
    }

    public static List<String> dirtyDataReport(ExtensionClient client, int maxIssues) {
        List<String> issues = new ArrayList<>();
        List<MemberGroup> groups = scan(client, MemberGroup.class);
        Set<String> groupNames = new HashSet<>();
        var displayNames = new HashMap<String, String>();
        for (MemberGroup group : groups) {
            String name = group.getMetadata() == null ? "" : group.getMetadata().getName();
            if (StringUtils.isNotBlank(name)) {
                groupNames.add(name);
            }
            String display = group.getSpec() == null ? null : group.getSpec().getDisplayName();
            if (!StringUtils.isNotBlank(display)) {
                addIssue(issues, maxIssues, "分组 " + sanitizeLog(name) + " 缺少显示名");
            } else {
                String previous = displayNames.putIfAbsent(display, name);
                if (previous != null) {
                    addIssue(issues, maxIssues, "分组显示名「" + sanitizeLog(display)
                        + "」重复：" + sanitizeLog(previous) + " / " + sanitizeLog(name));
                }
            }
            if (display != null && !validDisplayName(display)) {
                addIssue(issues, maxIssues, "分组 " + sanitizeLog(name) + " 显示名不合法（长度或控制字符）");
            }
        }
        List<Member> members = scan(client, Member.class);
        for (Member member : members) {
            String name = member.getMetadata() == null ? "?" : member.getMetadata().getName();
            var spec = member.getSpec();
            if (spec == null) {
                addIssue(issues, maxIssues, "成员 " + sanitizeLog(name) + " 缺少 spec");
                continue;
            }
            if (spec.getGroupName() != null && !spec.getGroupName().isEmpty()
                && !groupNames.contains(spec.getGroupName())) {
                addIssue(issues, maxIssues, "成员 " + sanitizeLog(name)
                    + " 引用了不存在的分组：" + sanitizeLog(spec.getGroupName()));
            }
            if (spec.getStatus() != null && !validStatus(spec.getStatus())) {
                addIssue(issues, maxIssues, "成员 " + sanitizeLog(name)
                    + " 状态非法：" + sanitizeLog(spec.getStatus()));
            }
            if (spec.getDisplayName() != null && !validDisplayName(spec.getDisplayName())) {
                addIssue(issues, maxIssues, "成员 " + sanitizeLog(name) + " 显示名不合法");
            }
        }
        return issues;
    }

    private static void addIssue(List<String> issues, int maxIssues, String message) {
        if (issues.size() < maxIssues) {
            issues.add(message);
        }
    }
}
