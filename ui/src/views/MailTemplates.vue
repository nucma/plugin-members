<script lang="ts" setup>
import {
  IconRefreshLine,
  Toast,
  VButton,
  VCard,
  VLoading,
  VModal,
  VPageHeader,
} from "@halo-dev/components";
import { useMutation, useQuery, useQueryClient } from "@tanstack/vue-query";
import { ref } from "vue";
import { mailTemplatesApiClient, type MailTemplate } from "@/api";
import { QK_MAIL_TEMPLATES } from "@/api/query-keys";
import { errorMessage } from "@/utils/error";

/** 12 个模板的中文说明，按发信场景排列。 */
const LABELS: Record<string, string> = {
  "user-member-apply-code": "加入申请验证码",
  "user-member-claim-code": "QQ 链接补全验证码",
  "user-member-withdraw-code": "下架验证码",
  "user-member-submit": "成员申请已收到",
  "admin-member-submit": "新成员申请（管理员）",
  "review-member-submit": "申请已通过",
  "review-member-reject": "申请未通过",
  "review-member-offline": "成员信息已下架",
  "admin-member-withdraw": "新下架申请（管理员）",
  "user-member-withdraw-receipt": "下架申请已收到",
  "user-member-withdraw-review": "下架申请已处理",
  "user-member-claim-link": "补全 QQ 好友链接",
};
const ORDER = Object.keys(LABELS);

const queryClient = useQueryClient();
const editing = ref<MailTemplate | null>(null);
const form = ref({ title: "", htmlBody: "", rawBody: "" });
const saving = ref(false);

const { data, isLoading, refetch } = useQuery<Record<string, MailTemplate>>({
  queryKey: [QK_MAIL_TEMPLATES],
  queryFn: async () => {
    const { data } = await mailTemplatesApiClient.list();
    return data || {};
  },
});

const sorted = () => ORDER.filter((n) => data.value?.[n]).map((n) => data.value![n]);

const openEdit = (t: MailTemplate) => {
  editing.value = t;
  form.value = { title: t.title, htmlBody: t.htmlBody, rawBody: t.rawBody };
};

const mutation = useMutation({
  mutationFn: (payload: { name: string; body: typeof form.value }) =>
    mailTemplatesApiClient.update(payload.name, payload.body),
  onSuccess() {
    Toast.success("邮件模板已保存，下次发信即生效");
    editing.value = null;
    queryClient.invalidateQueries({ queryKey: [QK_MAIL_TEMPLATES] });
  },
  onError(error) {
    Toast.error(errorMessage(error, "保存邮件模板失败"));
  },
});

const save = () => {
  if (!editing.value) return;
  saving.value = true;
  mutation.mutate({ name: editing.value.name, body: form.value });
  saving.value = false;
};
</script>

<template>
  <VPageHeader title="邮件模板">
    <template #actions>
      <VButton size="sm" type="secondary" @click="$router.push('/members')">返回成员管理</VButton>
      <VButton size="sm" ghost @click="refetch()">
        <template #icon><IconRefreshLine /></template>
        刷新
      </VButton>
    </template>
  </VPageHeader>

  <div class=":uno: p-4">
    <p class=":uno: mb-4 text-sm text-gray-500">
      这里的 12 个模板用于成员插件的所有邮件。保存后立即生效——插件每次发信都会重新读取这里的内容。
      支持 Thymeleaf 变量，例如 [(${code})]、[(${displayName})]。
    </p>

    <VLoading v-if="isLoading" />

    <div v-else class=":uno: grid grid-cols-1 gap-3 md:grid-cols-2 xl:grid-cols-3">
      <VCard v-for="t in sorted()" :key="t.name">
        <div class=":uno: flex items-start justify-between gap-2 p-4">
          <div class=":uno: min-w-0 flex-1">
            <div class=":uno: text-sm font-semibold text-gray-900">{{ LABELS[t.name] || t.name }}</div>
            <div class=":uno: mt-1 truncate text-xs text-gray-500" :title="t.title">{{ t.title }}</div>
          </div>
          <VButton size="sm" type="secondary" @click="openEdit(t)">编辑</VButton>
        </div>
      </VCard>
      <div v-if="!sorted().length" class=":uno: col-span-full rounded-lg bg-white px-4 py-10 text-center text-sm text-gray-500">
        未找到邮件模板，请确认插件扩展已正确安装
      </div>
    </div>
  </div>

  <VModal
    v-if="editing"
    :centered="false"
    :mount-to-body="true"
    :width="880"
    :title="`编辑邮件模板 · ${LABELS[editing.name] || editing.name}`"
    @close="editing = null"
  >
    <div class="mtpl-form">
      <label class="mtpl-row">
        <span class="mtpl-label">邮件主题</span>
        <input v-model="form.title" type="text" class="mtpl-input" />
      </label>
      <label class="mtpl-row mtpl-row-top">
        <span class="mtpl-label">HTML 正文</span>
        <textarea v-model="form.htmlBody" rows="13" class="mtpl-input mtpl-textarea" spellcheck="false" />
      </label>
      <label class="mtpl-row mtpl-row-top">
        <span class="mtpl-label">纯文本正文</span>
        <textarea v-model="form.rawBody" rows="5" class="mtpl-input mtpl-textarea" spellcheck="false" />
      </label>
      <p class="mtpl-hint">支持 Thymeleaf 变量，如 [(${code})]、[(${displayName})]；保存后下次发信即生效</p>
    </div>
    <template #footer>
      <div class="mtpl-footer">
        <button type="button" class="mtpl-btn-secondary" @click="editing = null">取消</button>
        <button type="button" class="mtpl-btn-primary" :disabled="saving" @click="save">
          {{ saving ? "保存中…" : "保存" }}
        </button>
      </div>
    </template>
  </VModal>
</template>

<style scoped>
/* 与 members 申请表单同一套视觉：浅灰圆角字段块 + 固定宽标签 + 紫主按钮 */
.mtpl-form { display: flex; flex-direction: column; gap: 16px; padding: 4px 2px 8px; }
.mtpl-row { display: flex; align-items: center; gap: 12px; }
.mtpl-row-top { align-items: flex-start; }
.mtpl-label {
  flex: 0 0 84px; font-size: 13px; font-weight: 600; color: #4a4550; line-height: 1.5;
}
.mtpl-row-top .mtpl-label { margin-top: 13px; }
.mtpl-input {
  flex: 1 1 0; min-width: 0; height: 44px; padding: 0 14px;
  border: 1.5px solid transparent; border-radius: 13px;
  background: #f4f2f5; color: #16131a; font-size: 14px; font-family: inherit;
  transition: background 160ms, border-color 160ms;
}
.mtpl-input:hover { background: #efecef; }
.mtpl-input:focus { outline: none; border-color: #16131a; background: #fff; box-shadow: none; }
.mtpl-textarea { height: auto; padding: 12px 14px; line-height: 1.6; resize: vertical; font-family: ui-monospace, SFMono-Regular, Menlo, Consolas, monospace; font-size: 12px; }
.mtpl-hint { margin: 2px 0 0 96px; font-size: 12px; color: #94a3b8; line-height: 1.6; }
/* 按钮与 members 申请表单同款：6px 圆角、8px 16px、14px/500、hover 降透明、按下微缩 */
.mtpl-footer { display: flex; gap: 8px; justify-content: flex-end; }
.mtpl-btn-primary, .mtpl-btn-secondary {
  padding: 8px 16px; border-radius: 6px; font-size: 14px; font-weight: 500;
  cursor: pointer; border: 1px solid transparent; font-family: inherit;
  transition: opacity 160ms ease, transform 160ms ease, background 160ms ease;
}
.mtpl-btn-primary { background: #7E6E9C; color: #fff; border-color: #7E6E9C; }
.mtpl-btn-primary:hover { opacity: 0.88; }
.mtpl-btn-primary:active { transform: scale(0.97); }
.mtpl-btn-primary:disabled { opacity: 0.6; cursor: not-allowed; }
.mtpl-btn-secondary { background: #fff; color: #16131a; border-color: #d6cbe4; }
.mtpl-btn-secondary:hover { background: #faf8fb; }
.mtpl-btn-secondary:active { transform: scale(0.97); }
</style>
