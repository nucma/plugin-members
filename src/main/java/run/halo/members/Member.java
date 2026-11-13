package run.halo.members;

import io.swagger.v3.oas.annotations.media.Schema;
import lombok.Data;
import lombok.EqualsAndHashCode;
import run.halo.app.extension.AbstractExtension;
import run.halo.app.extension.GVK;

/**
 * 成员实体
 * @since 1.0.0
 */
@Data
@EqualsAndHashCode(callSuper = true)
@GVK(group = "member.plugin.halo.run", version = "v1alpha1",
        kind = "Member", plural = "members", singular = "member")
public class Member extends AbstractExtension {

    private MemberSpec spec;

    @Data
    public static class MemberSpec {
        @Schema(requiredMode = Schema.RequiredMode.REQUIRED, description = "账号名称")
        private String displayName;

        @Schema(description = "联系邮箱")
        private String email;

        @Schema(description = "账号所属学校")
        private String school;

        @Schema(description = "学校简名（成员卡优先展示；为空时前台回落显示 school 全名）")
        private String schoolAlias;

        @Schema(description = "QQ号")
        private String qq;



        @Schema(description = "头像地址")
        private String avatar;

        @Schema(description = "背景图地址")
        private String background;

        @Schema(description = "QQ加好友链接")
        private String qqFriendLink;

        @Schema(description = "优先级")
        @Deprecated
        private Integer priority;

        @Schema(description = "所属分组")
        private String groupName;

        @Schema(description = "审核状态: PENDING(待审核), APPROVED(已通过), REJECTED(已拒绝), WITHDRAW_REQUESTED(申请撤回中)")
        private String status = "PENDING";

        @Schema(description = "加入时间（ISO-8601），由管理员自定义；为空时回退到创建时间")
        private String joinedAt;

        @Schema(description = "记录来源: FORM(前台自助提交), CONSOLE(后台创建), 历史数据为空")
        private String origin;

        // 保留旧字段以兼容现有数据
        @Schema(description = "个人网站（已废弃）")
        @Deprecated
        private String website;

        @Schema(description = "个人简介（已废弃）")
        @Deprecated
        private String description;

        @Schema(description = "备注信息（仅工作证背面展示，前台成员卡不显示）")
        private String remark;

        /**
         * 工作证版式。历史数据没有这个字段，读出来是 null，一律按品牌红处理。
         * 之前是主题设置里填一份「黑金工牌成员」名单来判定，名单要另外维护、
         * 而且成员改名就失效，所以改成挂在成员自己身上。
         */
        @Schema(description = "工作证版式: red(品牌红，默认) / gold(黑金)")
        private String badgeStyle;
    }
}
