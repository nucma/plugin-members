import { definePlugin } from "@halo-dev/ui-shared";
import TeamLineIcon from "@/components/TeamLineIcon";

import { markRaw } from "vue";
import "uno.css";

export default definePlugin({
  components: {},
  routes: [
    {
      parentName: "Root",
      route: {
        path: "/members",
        name: "Members",
        component: () => import("@/views/MemberList.vue"),
        meta: {
          permissions: ["plugin:members:view"],
          title: "成员",
          menu: {
            name: "成员",
            group: "content",
            icon: markRaw(TeamLineIcon),
            priority: 30,
            mobile: true,
          },
        },
      },
    },
    {
      parentName: "Root",
      route: {
        path: "/members/submits",
        name: "MemberSubmits",
        component: () => import("@/views/MemberSubmitManagement.vue"),
        meta: { permissions: ["plugin:members:view"], title: "申请记录" },
      },
    },
    {
      parentName: "Root",
      route: {
        path: "/members/withdrawals",
        name: "MemberWithdrawals",
        redirect: "/members/submits?tab=withdrawals",
        meta: { permissions: ["plugin:members:manage"], title: "撤回审核" },
      },
    },
    {
      parentName: "Root",
      route: {
        path: "/members/claims",
        name: "MemberClaims",
        component: () => import("@/views/MemberClaimManagement.vue"),
        meta: { permissions: ["plugin:members:manage"], title: "认领链接" },
      },
    },
    {
      // 「已认证」徽标的统一开关页：逐个成员勾选，不用挨个进编辑弹窗。
      // 要写库，所以走 manage 权限而不是 view。
      parentName: "Root",
      route: {
        path: "/members/verified",
        name: "MemberVerifiedBadge",
        component: () => import("@/views/MemberVerifiedBadge.vue"),
        meta: { permissions: ["plugin:members:manage"], title: "认证标识" },
      },
    },
    {
      // 手动关联配置：维护成员之间的关系，校墙联相关关系以这里为准。
      parentName: "Root",
      route: {
        path: "/members/links",
        name: "ManualLinks",
        component: () => import("@/views/ManualLinks.vue"),
        meta: { permissions: ["plugin:members:manage"], title: "关联配置" },
      },
    },
    {
      // 黑金工作证金箔（飘落彩带）设置：电脑 / 手机各自播放方式。
      parentName: "Root",
      route: {
        path: "/members/badge-foil",
        name: "MemberBadgeFoil",
        component: () => import("@/views/MemberBadgeFoil.vue"),
        meta: { permissions: ["plugin:members:manage"], title: "工作证金箔" },
      },
    },
    {
      parentName: "Root",
      route: {
        path: "/members/mail-templates",
        name: "MailTemplates",
        component: () => import("@/views/MailTemplates.vue"),
        meta: { permissions: ["plugin:members:manage"], title: "邮件模板" },
      },
    },
  ],
  // 控制台导航入口
  extensionPoints: {},
});
