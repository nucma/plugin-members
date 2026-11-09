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
}
