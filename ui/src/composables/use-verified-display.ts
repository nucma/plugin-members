import { axiosInstance } from "@halo-dev/api-client";
import { useQuery } from "@tanstack/vue-query";
import { computed, type ComputedRef, type Ref } from "vue";
import type { Member } from "@/types";
import { QK_MEMBER_VERIFIED } from "@/api/query-keys";

/**
 * 成员卡「认证呼吸灯」的判定：这位成员在前台到底会不会显示「已认证」徽标，
 * 以及用的是哪一款（决定呼吸灯颜色）。
 *
 * 三级取值与主题 cards.html / 认证标识页保持一致：
 *   spec.verified = true  → 显示；false → 不显示；null → 跟随全局默认。
 * 款式同理：成员设过 verifiedStyle 就听成员的，否则跟随全局默认。
 *
 * 全局设置用和认证标识页完全相同的 queryKey（[QK_MEMBER_VERIFIED, "default"]），
 * vue-query 会自动去重共享——每个成员卡都调这个 composable，实际也只发一次设置请求。
 */

interface SettingField {
  name?: string;
  value?: unknown;
}
interface SettingForm {
  formSchema?: SettingField[];
}

export type VerifiedTone = "gold" | "green" | null;

export interface VerifiedDisplay {
  /** 是否处于「已认证」状态（前台会显示徽标） */
  verified: boolean;
  /** 呼吸灯颜色：gold=黑金款、green=默认绿款、null=没认证不亮 */
  tone: VerifiedTone;
}

export function useVerifiedDisplay(member: Ref<Member>): {
  display: ComputedRef<VerifiedDisplay>;
} {
  const { data: globalSetting } = useQuery<{ show: boolean; style: string }>({
    queryKey: [QK_MEMBER_VERIFIED, "default"],
    staleTime: 60_000,
    queryFn: async () => {
      try {
        const { data } = await axiosInstance.get(
          "/apis/api.console.halo.run/v1alpha1/plugins/PluginMembers/setting"
        );
        const forms: SettingForm[] = data?.spec?.forms || [];
        const fields = forms.flatMap((form) => form.formSchema || []);
        const pick = (name: string) => fields.find((item) => item.name === name)?.value;
        return {
          show: pick("showVerifiedBadge") !== false,
          style: String(pick("verifiedStyle") || "classic") === "gold" ? "gold" : "classic",
        };
      } catch {
        // 读不到设置时与插件侧默认一致：显示 + 默认款
        return { show: true, style: "classic" };
      }
    },
  });

  const display = computed<VerifiedDisplay>(() => {
    const spec = member.value?.spec;
    const globalShow = globalSetting.value?.show !== false;
    const globalStyle = globalSetting.value?.style || "classic";

    const verified = spec?.verified == null ? globalShow : spec.verified;
    if (!verified) {
      return { verified: false, tone: null };
    }
    const style = spec?.verifiedStyle || globalStyle;
    return { verified: true, tone: style === "gold" ? "gold" : "green" };
  });

  return { display };
}
