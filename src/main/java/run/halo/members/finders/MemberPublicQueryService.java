package run.halo.members.finders;

import java.time.Duration;
import java.util.List;

import org.springframework.stereotype.Component;

import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import run.halo.app.extension.ListResult;
import run.halo.app.theme.finders.Finder;
import run.halo.members.service.SettingConfigMember;

/**
 * 成员查询服务 - 供主题模板使用
 * @since 1.0.0
 */
@Finder("memberFinder")
@Component
@RequiredArgsConstructor
@Slf4j
public class MemberPublicQueryService {

    /** Finder 在模板渲染线程里同步调用，外部存储卡住时必须限时降级而不是无限等待。 */
    private static final Duration BLOCK_TIMEOUT = Duration.ofSeconds(10);

    private final MemberFinder memberFinder;
    private final SettingConfigMember settingConfigMember;

    /**
     * 获取已审核通过的成员列表（按分组）
     * 在模板中使用: ${memberFinder.listApprovedMembers()}
     */
    public Object listApprovedMembers() {
        try {
            return memberFinder.listApprovedMembers().block(BLOCK_TIMEOUT);
        } catch (RuntimeException error) {
            log.warn("memberFinder.listApprovedMembers 超时或失败，降级为空列表: {}", error.toString());
            return new ListResult<>(List.of());
        }
    }

    /**
     * 获取所有分组
     * 在模板中使用: ${memberFinder.listAllGroups()}
     */
    public Object listAllGroups() {
        try {
            return memberFinder.listAllGroups().collectList().block(BLOCK_TIMEOUT);
        } catch (RuntimeException error) {
            log.warn("memberFinder.listAllGroups 超时或失败，降级为空列表: {}", error.toString());
            return List.of();
        }
    }

    /**
     * 成员卡学校显示方式：school=全名 / alias=简名 / name_school=名称+全称 / name_alias=名称+简称（默认 name_school）。
     * 在模板中使用: ${memberFinder.schoolDisplayMode()}
     */
    public String schoolDisplayMode() {
        try {
            return settingConfigMember.getBasicConfig()
                .map(SettingConfigMember.BasicConfig::effectiveSchoolDisplayMode)
                .block(BLOCK_TIMEOUT);
        } catch (RuntimeException error) {
            log.warn("memberFinder.schoolDisplayMode 读取配置失败，使用默认值: {}", error.toString());
            return "name_school";
        }
    }

    /**
     * 卡片每行列数（1-6，默认 4）。
     * 在模板中使用: ${memberFinder.cardColumns()}
     */
    public Integer cardColumns() {
        try {
            return settingConfigMember.getBasicConfig()
                .map(SettingConfigMember.BasicConfig::effectiveCardColumns)
                .block(BLOCK_TIMEOUT);
        } catch (RuntimeException error) {
            log.warn("memberFinder.cardColumns 读取配置失败，使用默认值: {}", error.toString());
            return 4;
        }
    }

    /**
     * 成员卡是否显示「已认证」徽标（默认 true）。成员多时逐个挂徽标会显得杂乱，后台可关。
     * 在模板中使用: ${memberFinder.showVerifiedBadge()}
     *
     * <p>注意：这是 0.0.33 新增的 finder 方法，主题侧必须先
     * {@code pluginFinder.available('PluginMembers', '>=0.0.33')} 再调，否则老插件会渲染失败。
     */
    public Boolean showVerifiedBadge() {
        try {
            return settingConfigMember.getBasicConfig()
                .map(SettingConfigMember.BasicConfig::effectiveShowVerifiedBadge)
                .block(BLOCK_TIMEOUT);
        } catch (RuntimeException error) {
            log.warn("memberFinder.showVerifiedBadge 读取配置失败，使用默认值: {}", error.toString());
            return true;
        }
    }

    /**
     * 「已认证」徽标的默认模板：{@code classic}（绿，默认）或 {@code gold}（黑金）。
     * 在模板中使用: ${memberFinder.verifiedStyle()}
     *
     * <p>成员自己设过 {@code spec.verifiedStyle} 就听成员的，没设过才落到这里。
     * 返回值已收敛为两个合法值之一，主题可以直接拿去拼 class。
     *
     * <p>注意：这是 0.0.34 新增的 finder 方法，主题侧必须先
     * {@code pluginFinder.available('PluginMembers', '>=0.0.34')} 再调，否则老插件会渲染失败。
     */
    public String verifiedStyle() {
        try {
            return settingConfigMember.getBasicConfig()
                .map(SettingConfigMember.BasicConfig::effectiveVerifiedStyle)
                .block(BLOCK_TIMEOUT);
        } catch (RuntimeException error) {
            log.warn("memberFinder.verifiedStyle 读取配置失败，使用默认值: {}", error.toString());
            return "classic";
        }
    }
}
