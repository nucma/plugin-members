<script lang="ts" setup>
import {
  Dialog,
  IconLink,
  IconRefreshLine,
  VButton,
  VLoading,
  VPageHeader,
  VSpace,
  Toast,
} from "@halo-dev/components";
import { useQuery, useMutation, useQueryClient } from "@tanstack/vue-query";
import { computed, ref } from "vue";
import { axiosInstance } from "@halo-dev/api-client";
import { errorMessage } from "@/utils/error";
import { formatDatetime } from "@/utils/date";

// 认领管理是站内接口（api.member 分组需要登录 + 成员管理权限）；
// 匿名认领流程仍在 api.plugin 分组的 /plugins/PluginMembers/claim*。
const CLAIM_API_BASE = "/apis/api.member.plugin.halo.run/v1alpha1";

interface ClaimToken {
  memberName: string;
  displayName: string;
  qq: string;
  token: string;
  claimUrl: string;
  expiresAt: string | null;
  expired: boolean;
  groupName?: string;
  groupDisplayName?: string;
}

interface IncompleteMember {
  memberName: string;
  displayName: string;
  qq: string;
  school: string;
  hasEmail: boolean;
  targetEmail?: string;
  groupName?: string;
  groupDisplayName?: string;
  contactMode?: "FALLBACK" | "UNREACHABLE";
  contactMobileUrl?: string;
  contactPcUrl?: string;
}

type IncompleteTypeFilter = "all" | "fallback" | "unreachable";

const queryClient = useQueryClient();
const selectedIncomplete = ref<string[]>([]);
const selectedClaims = ref<string[]>([]);

const { data: incompleteData, isLoading: incompleteLoading, isError: incompleteError, refetch: refetchIncomplete } = useQuery<IncompleteMember[]>({
  queryKey: ["plugin:members:incomplete"],
  queryFn: async () => {
    const { data } = await axiosInstance.get(`${CLAIM_API_BASE}/members/-/incomplete`);
    return data.items || [];
  },
});

const incompleteMembers = computed(() => incompleteData.value || []);

// 补全类型筛选：插件 0.0.97+ 未填 qm.qq.com 主链接的成员分两类——
// FALLBACK 有合法 QQ 号（前台与普通卡一致、可直接点兜底链接跳 QQ）；
// UNREACHABLE 连 QQ 号也没有（前台显示「待补全」，整卡开补全弹窗）。
// 兜底协议未来存在被 QQ 收紧的风险，这里让管理员能单独把 FALLBACK 筛出来批量发补链接邮件。
const incompleteFilter = ref<IncompleteTypeFilter>("all");

const modeOf = (m: IncompleteMember): "FALLBACK" | "UNREACHABLE" => {
  if (m.contactMode === "FALLBACK" || m.contactMode === "UNREACHABLE") return m.contactMode;
  return /^\d{5,12}$/.test((m.qq || "").trim()) ? "FALLBACK" : "UNREACHABLE";
};

const fallbackCount = computed(() => incompleteMembers.value.filter((m) => modeOf(m) === "FALLBACK").length);
const unreachableCount = computed(() => incompleteMembers.value.filter((m) => modeOf(m) === "UNREACHABLE").length);

const filteredIncompleteMembers = computed(() => {
  if (incompleteFilter.value === "all") return incompleteMembers.value;
  return incompleteMembers.value.filter((m) =>
    incompleteFilter.value === "fallback" ? modeOf(m) === "FALLBACK" : modeOf(m) === "UNREACHABLE"
  );
});

const handleFilterChange = () => {
  // 切换分组后清空已勾选，避免把隐藏分组的成员一起批量发信
  selectedIncomplete.value = [];
};

const { data: claimsData, isLoading: claimsLoading, isError: claimsError, refetch: refetchClaims } = useQuery<ClaimToken[]>({
  queryKey: ["plugin:members:claims"],
  queryFn: async () => {
    const { data } = await axiosInstance.get(`${CLAIM_API_BASE}/members/-/claims`);
    return data.items || [];
  },
  refetchInterval: 5000,
});

const claims = computed(() => claimsData.value || []);

interface PendingClaim {
  memberName: string;
  displayName: string;
  qq: string;
  pendingProfile: Record<string, string>;
}

const { data: pendingData, isLoading: pendingLoading, refetch: refetchPending } = useQuery<PendingClaim[]>({
  queryKey: ["plugin:members:claim-pending"],
  queryFn: async () => {
    const { data } = await axiosInstance.get(`${CLAIM_API_BASE}/members/-/claim-pending`);
    return data.items || [];
  },
});

const pendingClaims = computed(() => pendingData.value || []);

// 官方直通口令后台生成入口与审计查询（HALO-048）：仅成员管理角色可见
const bypassPassword = ref("");
const generatedBypassHash = ref("");
const { data: bypassAuditData, refetch: refetchBypassAudit } = useQuery<{ events: string[] }>({
  queryKey: ["plugin:members:official-bypass-audit"],
  queryFn: async () => {
    const { data } = await axiosInstance.get(`${CLAIM_API_BASE}/members/-/official-bypass-audit`);
    return data;
  },
});
const bypassAuditEvents = computed(() => bypassAuditData.value?.events || []);

const generateBypassHashMutation = useMutation({
  mutationFn: async (password: string) => {
    const { data } = await axiosInstance.post(
      `${CLAIM_API_BASE}/members/-/official-bypass-hash`,
      { password },
    );
    return data.hash as string;
  },
  onSuccess: (hash: string) => {
    generatedBypassHash.value = hash;
    bypassPassword.value = "";
    Toast.success("已生成 pbkdf2 摘要，请填入后台设置的官方直通密码");
    refetchBypassAudit();
  },
  onError: (error: any) => {
    Toast.error(errorMessage(error, "生成失败"));
  },
});

const reviewPendingMutation = useMutation({
  mutationFn: async ({ memberName, approve }: { memberName: string; approve: boolean }) => {
    await axiosInstance.post(
      `${CLAIM_API_BASE}/members/${encodeURIComponent(memberName)}/claim-pending/review`,
      { approve },
    );
  },
  onSuccess: (_data, variables) => {
    Toast.success(variables.approve ? "认领资料已通过并生效" : "认领资料已驳回");
    queryClient.invalidateQueries({ queryKey: ["plugin:members:claim-pending"] });
    queryClient.invalidateQueries({ queryKey: ["plugin:members:incomplete"] });
  },
  onError: (error: any) => {
    Toast.error(errorMessage(error, "复核失败"));
  },
});

const generateMutation = useMutation({
  mutationFn: async (memberNames: string[]) => {
    const { data } = await axiosInstance.post(`${CLAIM_API_BASE}/members/-/claims-generate`, { memberNames });
    return data;
  },
  onSuccess: (data) => {
    const generated = data.generated || 0;
    const failed = (data.items?.length || 0) - generated;
    if (failed > 0) {
      Toast.warning(`生成了 ${generated} 个链接，${failed} 个失败`);
    } else {
      Toast.success(`成功生成 ${generated} 个认领链接`);
    }
    queryClient.invalidateQueries({ queryKey: ["plugin:members:claims"] });
    queryClient.invalidateQueries({ queryKey: ["plugin:members:incomplete"] });
    selectedIncomplete.value = [];
  },
  onError: (error: any) => {
    Toast.error(errorMessage(error, "生成失败"));
  },
});

const invalidateMutation = useMutation({
  mutationFn: async (memberName: string) => {
    await axiosInstance.delete(`${CLAIM_API_BASE}/members/${memberName}/claim`);
  },
  onSuccess: () => {
    Toast.success("认领链接已作废");
    queryClient.invalidateQueries({ queryKey: ["plugin:members:claims"] });
    queryClient.invalidateQueries({ queryKey: ["plugin:members:incomplete"] });
  },
  onError: (error: any) => {
    Toast.error(errorMessage(error, "作废失败"));
  },
});

/**
 * 批量作废。后端只有单条 DELETE，这里并发下发再用 allSettled 汇总：
 * 一条失败不该把已经作废成功的链接重新变回有效，也不该让其余请求中止。
 */
const batchInvalidateMutation = useMutation({
  mutationFn: async (memberNames: string[]) => {
    const results = await Promise.allSettled(
      memberNames.map((memberName) => axiosInstance.delete(`${CLAIM_API_BASE}/members/${memberName}/claim`))
    );
    return {
      total: results.length,
      failed: results.filter((result) => result.status === "rejected").length,
    };
  },
  onSuccess: ({ total, failed }) => {
    if (failed > 0) {
      Toast.warning(`已作废 ${total - failed} 个认领链接，${failed} 个失败，请刷新后重试`);
    } else {
      Toast.success(`已作废 ${total} 个认领链接`);
    }
    selectedClaims.value = [];
    queryClient.invalidateQueries({ queryKey: ["plugin:members:claims"] });
    queryClient.invalidateQueries({ queryKey: ["plugin:members:incomplete"] });
  },
  onError: (error: any) => {
    Toast.error(errorMessage(error, "批量作废失败"));
  },
});

const distributeMutation = useMutation({
  mutationFn: async (memberNames: string[]) => {
    const { data } = await axiosInstance.post(`${CLAIM_API_BASE}/members/-/claims-distribute`, { memberNames });
    return data;
  },
  onSuccess: (data) => {
    const items = data.items || [];
    const emailed = items.filter((item: any) => item.emailed).length;
    const failures = items.filter((item: any) => !item.emailed);
    if (failures.length > 0) {
      const reasons = [...new Set(failures.map((item: any) => item.error || "未知错误"))];
      Toast.warning(
        `${emailed} 位成员的认领链接邮件已提交，${failures.length} 位未提交：${reasons.join("；")}`
      );
    } else {
      Toast.success(`已提交 ${emailed} 位成员的认领链接邮件，实际送达取决于站点邮件通知配置`);
    }
    queryClient.invalidateQueries({ queryKey: ["plugin:members:claims"] });
    queryClient.invalidateQueries({ queryKey: ["plugin:members:incomplete"] });
    selectedIncomplete.value = [];
  },
  onError: (error: any) => {
    Toast.error(errorMessage(error, "分发失败"));
  },
});

const handleGenerateSelected = () => {
  if (selectedIncomplete.value.length === 0) {
    Toast.warning("请先选择要生成认领链接的成员");
    return;
  }
  generateMutation.mutate(selectedIncomplete.value);
};

const handleDistributeSelected = () => {
  if (selectedIncomplete.value.length === 0) {
    Toast.warning("请先选择要分发认领链接的成员");
    return;
  }
  Dialog.warning({
    title: `向 ${selectedIncomplete.value.length} 位成员发送认领链接邮件？`,
    description:
      "邮件发送到成员可用的邮箱（登记邮箱或 QQ 号派生的 QQ 邮箱）；既无邮箱也无 QQ 号的成员会被跳过并在结果中列出。",
    onConfirm: async () => {
      try {
        await distributeMutation.mutateAsync([...selectedIncomplete.value]);
      } catch {
        // onError 已提示，别把拒绝再抛回对话框
      }
    },
  });
};

const handleInvalidate = (memberName: string) => {
  Dialog.warning({
    title: "作废该认领链接？",
    description: "作废后成员手里的旧链接立即失效，需要重新生成才能认领。",
    confirmType: "danger",
    onConfirm: async () => {
      try {
        await invalidateMutation.mutateAsync(memberName);
      } catch {
        // onError 已提示
      }
    },
  });
};

const handleBatchInvalidate = () => {
  if (selectedClaims.value.length === 0) {
    Toast.warning("请先选择要作废的认领链接");
    return;
  }
  const count = selectedClaims.value.length;
  Dialog.warning({
    title: `作废选中的 ${count} 个认领链接？`,
    description: "作废后成员手里的旧链接立即失效，需要重新生成才能认领。",
    confirmType: "danger",
    // 返回 Promise，对话框会一直显示加载态直到请求结束；失败已由 onError 提示
    onConfirm: async () => {
      try {
        await batchInvalidateMutation.mutateAsync([...selectedClaims.value]);
      } catch {
        // onError 已提示，别把拒绝再抛回对话框
      }
    },
  });
};

const copyLink = (claim: ClaimToken) => {
  // 链接由服务端按站点外部地址生成，控制台域名可能与前台站点不同。
  // 令牌只存 SHA-256 摘要，列表不再返回明文（HALO-152）：没有可复制链接时引导重新生成。
  const link = claim.claimUrl || (claim.token ? `${window.location.origin}/claim?token=${claim.token}` : "");
  if (!link) {
    Toast.warning("令牌已哈希存储，旧链接无法再次查看；请点「重新生成」签发新链接");
    return;
  }
  const done = () => Toast.success("链接已复制到剪贴板");
  // 非安全上下文（http 站点或非 localhost）下 navigator.clipboard 是 undefined，
  // 直接调用会抛 TypeError，先判存在再降级 execCommand。
  if (navigator.clipboard && navigator.clipboard.writeText) {
    navigator.clipboard.writeText(link).then(done, () => copyViaExecCommand(link));
  } else {
    copyViaExecCommand(link);
  }
};

function copyViaExecCommand(link: string) {
  const textarea = document.createElement("textarea");
  textarea.value = link;
  textarea.setAttribute("readonly", "");
  textarea.style.position = "fixed";
  textarea.style.opacity = "0";
  document.body.appendChild(textarea);
  textarea.select();
  let copied = false;
  try {
    copied = document.execCommand("copy");
  } catch {
    copied = false;
  }
  document.body.removeChild(textarea);
  if (copied) {
    Toast.success("链接已复制到剪贴板");
  } else {
    Toast.warning("复制失败，请从列表中手动复制链接");
  }
}

const handleSelectAllIncomplete = () => {
  const visible = filteredIncompleteMembers.value;
  if (selectedIncomplete.value.length === visible.length) {
    selectedIncomplete.value = [];
  } else {
    selectedIncomplete.value = visible.map((m) => m.memberName);
  }
};

const handleSelectAllClaims = () => {
  if (selectedClaims.value.length === claims.value.length) {
    selectedClaims.value = [];
  } else {
    selectedClaims.value = claims.value.map((c) => c.memberName);
  }
};

const refreshAll = () => {
  refetchIncomplete();
  refetchClaims();
  refetchPending();
  refetchBypassAudit();
};

// 分组展示名缺失时回退到分组标识，两者都没有才算未分组
const groupLabel = (item: { groupName?: string; groupDisplayName?: string }) =>
  item.groupDisplayName || item.groupName || "-";
</script>

<template>
  <VPageHeader title="认领链接管理">
    <template #icon>
      <IconLink />
    </template>
    <template #actions>
      <VSpace>
        <VButton size="sm" type="secondary" @click="refreshAll">
          <template #icon>
            <IconRefreshLine />
          </template>
          刷新
        </VButton>
      </VSpace>
    </template>
  </VPageHeader>

  <div class="m-4 space-y-4">
    <!-- 官方直通口令：后台生成 pbkdf2 摘要并查询落库审计（HALO-048） -->
    <div class="bg-white rounded-lg shadow-sm p-4">
      <h3 class="text-lg font-medium">官方直通口令（内部代录）</h3>
      <p class="text-sm text-gray-500 mt-1">
        输入 12-128 位且至少 3 类字符的口令生成带盐慢哈希（pbkdf2:），把摘要填入「验证策略 → 官方直通密码」即可避免明文落库。
      </p>
      <div class="flex flex-wrap items-center gap-2 mt-3">
        <input
          v-model="bypassPassword"
          type="password"
          autocomplete="new-password"
          placeholder="输入原始口令（不会回显或保存）"
          class="rounded-md border border-gray-300 px-3 py-1.5 text-sm flex-1 min-w-[240px]"
        />
        <VButton
          size="xs"
          type="primary"
          :loading="generateBypassHashMutation.isPending.value"
          :disabled="!bypassPassword"
          @click="generateBypassHashMutation.mutate(bypassPassword)"
        >
          生成摘要
        </VButton>
      </div>
      <div v-if="generatedBypassHash" class="mt-2 text-xs font-mono bg-gray-50 rounded p-2 break-all">
        {{ generatedBypassHash }}
      </div>
      <div class="mt-4">
        <h4 class="text-sm font-medium">爆破审计记录（最近 {{ bypassAuditEvents.length }} 条）</h4>
        <ul v-if="bypassAuditEvents.length" class="mt-2 text-xs font-mono text-gray-600 space-y-1 max-h-40 overflow-y-auto">
          <li v-for="(line, index) in [...bypassAuditEvents].reverse()" :key="index">{{ line }}</li>
        </ul>
        <p v-else class="text-xs text-gray-400 mt-1">暂无审计记录</p>
      </div>
    </div>

    <!-- 认领待复核资料：autoApprove=false 时拟改昵称/学校/头像/QQ 链接不直接公示（HALO-196/247） -->
    <div class="bg-white rounded-lg shadow-sm">
      <div class="p-4 border-b">
        <h3 class="text-lg font-medium">
          认领资料待复核
          <span class="text-sm text-gray-500 ml-2">({{ pendingClaims.length }})</span>
        </h3>
        <p class="text-sm text-gray-500 mt-1">
          成员自助认领提交的拟改昵称、学校、头像与 QQ 链接，复核通过后才会写入公开资料。
        </p>
      </div>
      <VLoading v-if="pendingLoading" />
      <div v-else-if="pendingClaims.length === 0" class="p-6 text-center text-gray-500">
        暂无待复核的认领资料
      </div>
      <div v-else class="overflow-x-auto">
        <table class="w-full">
          <thead class="bg-gray-50 text-xs text-gray-500 uppercase">
            <tr>
              <th class="px-4 py-3 text-left">成员</th>
              <th class="px-4 py-3 text-left">拟改资料</th>
              <th class="px-4 py-3 text-right">操作</th>
            </tr>
          </thead>
          <tbody class="divide-y">
            <tr v-for="item in pendingClaims" :key="item.memberName" class="hover:bg-gray-50">
              <td class="px-4 py-3">
                <div class="font-medium">{{ item.displayName }}</div>
                <div class="text-xs text-gray-500">{{ item.memberName }} · QQ {{ item.qq || "-" }}</div>
              </td>
              <td class="px-4 py-3 text-sm font-mono">
                {{ JSON.stringify(item.pendingProfile) }}
              </td>
              <td class="px-4 py-3 text-right">
                <VSpace>
                  <VButton
                    size="xs"
                    type="primary"
                    :loading="reviewPendingMutation.isPending.value"
                    @click="reviewPendingMutation.mutate({ memberName: item.memberName, approve: true })"
                  >
                    通过
                  </VButton>
                  <VButton
                    size="xs"
                    type="danger"
                    :loading="reviewPendingMutation.isPending.value"
                    @click="reviewPendingMutation.mutate({ memberName: item.memberName, approve: false })"
                  >
                    驳回
                  </VButton>
                </VSpace>
              </td>
            </tr>
          </tbody>
        </table>
      </div>
    </div>

    <!-- 信息不完善的成员 -->
    <div class="bg-white rounded-lg shadow-sm">
      <div class="p-4 border-b">
        <div class="flex flex-wrap items-center justify-between gap-3">
          <h3 class="text-lg font-medium">
            信息不完善的成员
            <span class="text-sm text-gray-500 ml-2">({{ filteredIncompleteMembers.length }} / {{ incompleteMembers.length }})</span>
          </h3>
          <div class="flex flex-wrap items-center gap-3">
            <label class="flex items-center gap-2 text-sm text-gray-600">
              <span>链接类型</span>
              <select
                v-model="incompleteFilter"
                class="rounded-md border border-gray-300 bg-white px-3 py-1.5 text-sm text-gray-800 focus:border-primary-500 focus:outline-none"
                @change="handleFilterChange"
              >
                <option value="all">全部未填主链接（{{ incompleteMembers.length }}）</option>
                <option value="fallback">QQ 兜底可跳（前台同正常卡）（{{ fallbackCount }}）</option>
                <option value="unreachable">无 QQ 无链接（前台显示待补全）（{{ unreachableCount }}）</option>
              </select>
            </label>
            <VButton
              v-if="selectedIncomplete.length > 0"
              size="xs"
              type="secondary"
              :loading="distributeMutation.isPending.value"
              @click="handleDistributeSelected"
            >
              邮件分发选中 ({{ selectedIncomplete.length }})
            </VButton>
            <VButton
              v-if="selectedIncomplete.length > 0"
              size="xs"
              type="primary"
              :loading="generateMutation.isPending.value"
              @click="handleGenerateSelected"
            >
              生成链接选中 ({{ selectedIncomplete.length }})
            </VButton>
            <label class="flex items-center gap-2 text-sm">
              <input
                type="checkbox"
                :checked="filteredIncompleteMembers.length > 0 && selectedIncomplete.length === filteredIncompleteMembers.length"
                @change="handleSelectAllIncomplete"
              />
              全选本组
            </label>
          </div>
        </div>
        <p v-if="incompleteFilter === 'fallback'" class="text-sm text-amber-700 bg-amber-50 rounded-md px-3 py-2 mt-2">
          这组「QQ 兜底可跳」成员在前台与普通成员卡<strong>没有任何外观区别</strong>，点击直接唤起 QQ（不显示「待补全」，也没有补链接按钮）。
          但 QQ 兜底协议（ti.qq.com / tencent://ntqq-open）未来可能随 QQ 收紧失效，建议定期从这里勾选并邮件分发认领链接，引导换成 qm.qq.com 主链接。
        </p>
        <p v-else-if="incompleteFilter === 'unreachable'" class="text-sm text-gray-500 mt-2">
          这组「无 QQ 无链接」成员在前台显示「待补全」徽章，点击整卡会打开补全弹窗，点击上方按钮可邮件通知他们补全。
        </p>
        <p v-else class="text-sm text-gray-500 mt-2">
          以下成员尚未填写 qm.qq.com 主链接：「QQ 兜底可跳」在前台可正常点击（与正常卡无差别），「无 QQ 无链接」在前台显示待补全。可按右上角链接类型筛选后勾选，全选与批量操作只作用于当前筛出的分组。
        </p>
      </div>

      <VLoading v-if="incompleteLoading" />

      <div v-else-if="incompleteError" class="p-8 text-center">
        <p class="text-gray-500">加载失败：可能是无权限或服务异常</p>
        <VButton size="sm" class="mt-3" @click="refetchIncomplete()">重试</VButton>
      </div>

      <div v-else-if="filteredIncompleteMembers.length === 0" class="p-8 text-center text-gray-500">
        {{ incompleteMembers.length === 0 ? "所有成员的 QQ 链接信息已完善" : "当前筛选分组下没有成员" }}
      </div>

      <div v-else class="overflow-x-auto">
        <table class="w-full">
          <thead class="bg-gray-50 text-xs text-gray-500 uppercase">
            <tr>
              <th class="px-4 py-3 text-left w-8"></th>
              <th class="px-4 py-3 text-left">成员</th>
              <th class="px-4 py-3 text-left">QQ</th>
              <th class="px-4 py-3 text-left">链接类型 / 前台表现</th>
              <th class="px-4 py-3 text-left">邮箱</th>
              <th class="px-4 py-3 text-left">学校</th>
              <th class="px-4 py-3 text-left">分组</th>
            </tr>
          </thead>
          <tbody class="divide-y">
            <tr v-for="member in filteredIncompleteMembers" :key="member.memberName" class="hover:bg-gray-50">
              <td class="px-4 py-3">
                <input
                  type="checkbox"
                  :value="member.memberName"
                  v-model="selectedIncomplete"
                />
              </td>
              <td class="px-4 py-3">
                <div class="font-medium">{{ member.displayName }}</div>
                <div class="text-xs text-gray-500">{{ member.memberName }}</div>
              </td>
              <td class="px-4 py-3 text-sm">{{ member.qq || "-" }}</td>
              <td class="px-4 py-3 text-sm">
                <template v-if="modeOf(member) === 'FALLBACK'">
                  <span class="inline-block px-2 py-0.5 text-xs rounded-full bg-amber-100 text-amber-800">QQ 兜底链接</span>
                  <div class="text-xs text-gray-500 mt-1">前台与正常卡一致，点击跳 QQ</div>
                </template>
                <template v-else>
                  <span class="inline-block px-2 py-0.5 text-xs rounded-full bg-rose-100 text-rose-700">无联系方式</span>
                  <div class="text-xs text-gray-500 mt-1">前台显示「待补全」，开补全弹窗</div>
                </template>
              </td>
              <td class="px-4 py-3 text-sm font-mono">
                <span v-if="member.targetEmail">{{ member.targetEmail }}</span>
                <span v-else class="text-red-600">无可用邮箱</span>
              </td>
              <td class="px-4 py-3 text-sm">{{ member.school || "-" }}</td>
              <td class="px-4 py-3 text-sm">{{ groupLabel(member) }}</td>
            </tr>
          </tbody>
        </table>
      </div>
    </div>

    <!-- 已生成的认领链接 -->
    <div class="bg-white rounded-lg shadow-sm">
      <div class="p-4 border-b">
        <div class="flex items-center justify-between">
          <h3 class="text-lg font-medium">
            已生成的认领链接
            <span class="text-sm text-gray-500 ml-2">({{ claims.length }})</span>
          </h3>
          <div class="flex items-center gap-3">
            <VButton
              v-if="selectedClaims.length > 0"
              size="xs"
              type="danger"
              :loading="batchInvalidateMutation.isPending.value"
              @click="handleBatchInvalidate"
            >
              作废选中 ({{ selectedClaims.length }})
            </VButton>
            <label class="flex items-center gap-2 text-sm">
              <input
                type="checkbox"
                :checked="selectedClaims.length === claims.length && claims.length > 0"
                @change="handleSelectAllClaims"
              />
              全选
            </label>
          </div>
        </div>
      </div>

      <VLoading v-if="claimsLoading" />

      <div v-else-if="claimsError" class="p-8 text-center">
        <p class="text-gray-500">加载失败：可能是无权限或服务异常</p>
        <VButton size="sm" class="mt-3" @click="refetchClaims()">重试</VButton>
      </div>

      <div v-else-if="claims.length === 0" class="p-8 text-center text-gray-500">
        暂无已生成的认领链接
      </div>

      <div v-else class="overflow-x-auto">
        <table class="w-full">
          <thead class="bg-gray-50 text-xs text-gray-500 uppercase">
            <tr>
              <th class="px-4 py-3 text-left w-8"></th>
              <th class="px-4 py-3 text-left">成员</th>
              <th class="px-4 py-3 text-left">分组</th>
              <th class="px-4 py-3 text-left">QQ</th>
              <th class="px-4 py-3 text-left">过期时间</th>
              <th class="px-4 py-3 text-left">状态</th>
              <th class="px-4 py-3 text-right">操作</th>
            </tr>
          </thead>
          <tbody class="divide-y">
            <tr v-for="claim in claims" :key="claim.memberName" class="hover:bg-gray-50">
              <td class="px-4 py-3">
                <input
                  type="checkbox"
                  :value="claim.memberName"
                  v-model="selectedClaims"
                />
              </td>
              <td class="px-4 py-3">
                <div class="font-medium">{{ claim.displayName }}</div>
                <div class="text-xs text-gray-500">{{ claim.memberName }}</div>
              </td>
              <td class="px-4 py-3 text-sm">{{ groupLabel(claim) }}</td>
              <td class="px-4 py-3 text-sm">{{ claim.qq || "-" }}</td>
              <td class="px-4 py-3 text-sm">
                {{ claim.expiresAt ? formatDatetime(claim.expiresAt) : "-" }}
              </td>
              <td class="px-4 py-3">
                <span
                  v-if="claim.expired"
                  class="px-2 py-1 text-xs rounded-full bg-red-100 text-red-700"
                >
                  已过期
                </span>
                <span v-else class="px-2 py-1 text-xs rounded-full bg-green-100 text-green-700">
                  有效
                </span>
              </td>
              <td class="px-4 py-3 text-right">
                <VSpace>
                  <VButton
                    size="xs"
                    type="secondary"
                    :disabled="!claim.claimUrl && !claim.token"
                    @click="copyLink(claim)"
                  >
                    复制链接
                  </VButton>
                  <VButton
                    v-if="!claim.claimUrl && !claim.token"
                    size="xs"
                    type="secondary"
                    :loading="generateMutation.isPending.value"
                    @click="generateMutation.mutate([claim.memberName])"
                  >
                    重新生成
                  </VButton>
                  <VButton
                    size="xs"
                    type="danger"
                    @click="handleInvalidate(claim.memberName)"
                  >
                    作废
                  </VButton>
                </VSpace>
              </td>
            </tr>
          </tbody>
        </table>
      </div>
    </div>
  </div>
</template>
