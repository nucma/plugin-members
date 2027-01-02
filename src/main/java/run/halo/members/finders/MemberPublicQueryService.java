package run.halo.members.finders;

import org.springframework.stereotype.Component;

import lombok.RequiredArgsConstructor;
import run.halo.app.theme.finders.Finder;
import run.halo.members.service.SettingConfigMember;

/**
 * 成员查询服务 - 供主题模板使用
 * @since 1.0.0
 */
@Finder("memberFinder")
@Component
@RequiredArgsConstructor
public class MemberPublicQueryService {

    private final MemberFinder memberFinder;
    private final SettingConfigMember settingConfigMember;

    /**
     * 获取已审核通过的成员列表（按分组）
     * 在模板中使用: ${memberFinder.listApprovedMembers()}
     */
    public Object listApprovedMembers() {
        return memberFinder.listApprovedMembers().block();
    }

    /**
     * 获取所有分组
     * 在模板中使用: ${memberFinder.listAllGroups()}
     */
    public Object listAllGroups() {
        return memberFinder.listAllGroups().collectList().block();
    }

    /**
     * 成员卡学校显示方式：school=全名 / alias=简名 / name_school=名称+全称 / name_alias=名称+简称（默认 name_school）。
     * 在模板中使用: ${memberFinder.schoolDisplayMode()}
     */
    public String schoolDisplayMode() {
        return settingConfigMember.getBasicConfig()
            .map(SettingConfigMember.BasicConfig::effectiveSchoolDisplayMode)
            .block();
    }

    /**
     * 卡片每行列数（1-6，默认 4）。
     * 在模板中使用: ${memberFinder.cardColumns()}
     */
    public Integer cardColumns() {
        return settingConfigMember.getBasicConfig()
            .map(SettingConfigMember.BasicConfig::effectiveCardColumns)
            .block();
    }

    /**
     * 成员卡是否显示「已认证」徽标（默认 true）。成员多时逐个挂徽标会显得杂乱，后台可关。
     * 在模板中使用: ${memberFinder.showVerifiedBadge()}
     *
     * <p>注意：这是 0.0.33 新增的 finder 方法，主题侧必须先
     * {@code pluginFinder.available('PluginMembers', '>=0.0.33')} 再调，否则老插件会渲染失败。
     */
    public Boolean showVerifiedBadge() {
        return settingConfigMember.getBasicConfig()
            .map(SettingConfigMember.BasicConfig::effectiveShowVerifiedBadge)
            .block();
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
        return settingConfigMember.getBasicConfig()
            .map(SettingConfigMember.BasicConfig::effectiveVerifiedStyle)
            .block();
    }
}
