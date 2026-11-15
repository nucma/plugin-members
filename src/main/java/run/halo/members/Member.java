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

        /**
         * 手动排序序号（同一分组内）。
         *
         * <p>后台成员管理页长按卡片拖动出来的就是这个值，前台成员卡与它同源，
         * 所以只需要改一处排序比较器，两边就一起跟着走。
         * 与 {@link #priority} 分开是因为那是历史字段、语义不明、老数据里留着各种残值，
         * 复用会让升级瞬间所有人的顺序乱跳；这里宁可新开一个可空字段：
         * 老数据读出来是 {@code null}，排序自动回落到「加入时间 → 名称」，升级前后长相不变。
         */
        @Schema(description = "手动排序序号（分组内），为空时按加入时间与名称排序")
        private Integer sortOrder;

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

        /**
         * 成员卡是否显示「已认证」徽标。
         *
         * <p>三态：<b>null</b>（历史数据 / 没单独设置过）跟随插件设置里的全局默认；
         * {@code true} 强制显示、{@code false} 强制隐藏。放在成员自己身上而不是靠后台名单，
         * 是因为名单要另外维护、成员改名就失效（与 {@link #badgeStyle} 同一个理由）。
         */
        @Schema(description = "前台成员卡是否显示「已认证」标识；为空时跟随全局默认")
        private Boolean verified;

        /**
         * 「已认证」徽标的样式模板。
         *
         * <p>同样是三态：<b>null</b>（历史数据 / 没单独设置过）跟随插件设置里的全局默认模板；
         * {@code classic} 绿色款、{@code gold} 黑金款（与工作证的黑金版同一套配色，
         * 炭黑底 + 金箔字）。只在 {@link #verified} 决定要显示时才有意义。
         */
        @Schema(description = "「已认证」徽标模板: classic(默认绿) / gold(黑金)；为空时跟随全局默认")
        private String verifiedStyle;
    }
}
