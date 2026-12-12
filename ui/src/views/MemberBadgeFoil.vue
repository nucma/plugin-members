<script lang="ts" setup>
import ListFilterSelect from "@/components/ListFilterSelect.vue";
import { axiosInstance } from "@halo-dev/api-client";
import { Toast, VButton, VCard, VLoading, VPageHeader } from "@halo-dev/components";
import { useQuery, useQueryClient } from "@tanstack/vue-query";
import { ref } from "vue";

/*
 * 黑金工作证金箔设置页（成员管理 → 工作证金箔）。
 * 直接读写成员插件 Setting 的 display 组两个字段；主题侧通过公开 config API 读取。
 * UI 沿用成员管理页的组件（ListFilterSelect / VPageHeader / VCard）。
 */
/* 读：先读 ConfigMap（这才是插件实际生效的值），再回落到 Setting 表单值。 */
const SETTING_READ_URL = "/apis/api.console.halo.run/v1alpha1/plugins/PluginMembers/setting";
const SETTING_URL = "/api/v1alpha1/settings/plugin-members-settings";
/* 插件 ConfigMap：插件运行时真正读的就是这层（ReactiveSettingFetcher 只认它）。
   走核心 ConfigMap 资源接口，最直接、不依赖 console 端点对请求体的解析。 */
const CONFIG_URL = "/api/v1alpha1/configmaps/plugin-members-configmap";
const PUBLIC_CONFIG_URL = "/apis/api.plugin.halo.run/v1alpha1/plugins/PluginMembers/config";
const queryClient = useQueryClient();
const saving = ref(false);
const desktop = ref<string | undefined>("video");
const mobile = ref<string | undefined>("canvas");

const desktopOptions = [
  { label: "视频（推荐｜主线程零开销，约 32MB）", value: "video" },
  { label: "Canvas（不占流量）", value: "canvas" },
  { label: "关闭（只留暗底，无飘落彩带）", value: "none" },
];
const mobileOptions = [
  { label: "Canvas（推荐｜0 流量）", value: "canvas" },
  { label: "视频（更省 CPU，但吃流量）", value: "video" },
  { label: "关闭（只留暗底，无飘落彩带）", value: "none" },
];

interface SettingForm {
  group?: string;
  formSchema?: { name?: string; value?: unknown }[];
}

const { isLoading } = useQuery({
  queryKey: ["plugin-members-setting"],
  queryFn: async () => {
    /* 优先读 ConfigMap 的实际值；拿不到再回落到 Setting 表单值 */
    try {
      const { data: cm } = await axiosInstance.get(CONFIG_URL);
      const raw = cm?.data?.display;
      const obj = typeof raw === "string" ? JSON.parse(raw) : raw || {};
      desktop.value = String(obj?.badgeFoilDesktop || "video");
      mobile.value = String(obj?.badgeFoilMobile || "canvas");
      return cm;
    } catch {
      const { data } = await axiosInstance.get(SETTING_READ_URL);
      const forms: SettingForm[] = data?.spec?.forms || [];
      const fields = forms.flatMap((f) => f.formSchema || []);
      const pick = (name: string) => fields.find((i) => i.name === name)?.value;
      desktop.value = String(pick("badgeFoilDesktop") || "video");
      mobile.value = String(pick("badgeFoilMobile") || "canvas");
      return data;
    }
  },
});

const FOIL_NAMES = ["badgeFoilDesktop", "badgeFoilMobile"] as const;

/* 插件运行时读的是 ConfigMap（Halo 的 ReactiveSettingFetcher 只认这一层），
   Setting 资源只是后台表单的「声明 + 值」。所以两层都要写。 */
function patchDisplayJson(raw: unknown, wanted: Record<string, string>): string {
  let obj: Record<string, unknown> = {};
  if (typeof raw === "string" && raw.trim()) {
    try {
      obj = JSON.parse(raw) as Record<string, unknown>;
    } catch {
      obj = {};
    }
  } else if (raw && typeof raw === "object") {
    obj = raw as Record<string, unknown>;
  }
  return JSON.stringify({ ...obj, ...wanted });
}

async function save() {
  saving.value = true;
  try {
    const wanted: Record<string, string> = {
      badgeFoilDesktop: String(desktop.value || "video"),
      badgeFoilMobile: String(mobile.value || "canvas"),
    };

    /* 第一步：Setting 资源，让后台表单与标准设置页显示同一个值 */
    const { data: setting } = await axiosInstance.get(SETTING_URL);
    const forms: SettingForm[] = setting?.spec?.forms || [];
    let displayForm = forms.find((f) => f.group === "display");
    if (!displayForm) {
      displayForm = { group: "display", label: "前台展示", formSchema: [] } as SettingForm;
      forms.push(displayForm);
    }
    for (const name of FOIL_NAMES) {
      const hit = (displayForm.formSchema || []).find((x) => x.name === name);
      if (hit) {
        hit.value = wanted[name];
      } else {
        displayForm.formSchema!.push({
          $formkit: "select",
          id: name,
          name: name,
          key: name,
          value: wanted[name],
        } as never);
      }
    }
    setting.spec.forms = forms;
    await axiosInstance.put(SETTING_URL, setting);

    /* 第二步：插件 ConfigMap，这是插件真正读的那层（之前缺的就是这一步） */
    const { data: cm } = await axiosInstance.get(CONFIG_URL);
    cm.data = cm.data || {};
    cm.data.display = patchDisplayJson(cm.data.display, wanted);
    await axiosInstance.put(CONFIG_URL, cm);

    /* 回读公开接口确认生效。Halo 的 ConfigMap 缓存由后台同步任务失效，
       不是 PUT 返回就立刻更新，所以要重试几次，不能一次失败就报「未生效」。 */
    let got: Record<string, string> = {};
    for (let attempt = 0; attempt < 8; attempt++) {
      const check = await axiosInstance.get(PUBLIC_CONFIG_URL);
      got = (check.data?.display || {}) as Record<string, string>;
      if (FOIL_NAMES.every((n) => got[n] === wanted[n])) break;
      if (attempt < 7) await new Promise((resolve) => setTimeout(resolve, 400));
    }
    const bad = FOIL_NAMES.filter((n) => got[n] !== wanted[n]);
    if (bad.length) {
      Toast.error(
        `已保存但未生效：公开config=${JSON.stringify(got)}；期望=${JSON.stringify(wanted)}`,
        { duration: 5000 }
      );
      return;
    }

    await queryClient.invalidateQueries({ queryKey: ["plugin-members-setting"] });
    Toast.success("工作证金箔设置已保存并生效");
  } catch (e) {
    const detail = (e as { response?: { data?: { detail?: string; message?: string } } })?.response?.data;
    Toast.error(`保存失败：${detail?.detail || detail?.message || "请稍后重试"}`);
  } finally {
    saving.value = false;
  }
}
</script>

<template>
  <VPageHeader title="工作证金箔">
    <template #actions>
      <VButton size="sm" type="secondary" @click="$router.push('/members')">返回成员管理</VButton>
      <VButton type="secondary" :loading="saving" @click="save">保存设置</VButton>
    </template>
  </VPageHeader>

  <div class=":uno: space-y-4 p-4">
    <div class=":uno: rounded-lg border border-gray-200 bg-white/90 p-4 text-sm text-gray-600 shadow-sm">
      <div class=":uno: mb-1 font-semibold text-gray-900">控制黑金工作证弹层的飘落金箔（彩带）</div>
      设置只在打开工作证时生效。系统开启「减少动效」时始终按关闭处理；手机端在弱网/低核设备上即使选视频也会自动降为 Canvas。
      <div class=":uno: mt-1 text-xs text-gray-500">电脑与手机分开设置：桌面端（≥1024px 且精确指针）走「电脑」，窄屏或触摸设备走「手机」。</div>
    </div>

    <VLoading v-if="isLoading" />

    <template v-else>
      <VCard>
        <template #header>
          <div class=":uno: flex w-full flex-wrap items-center justify-between gap-2 px-4 py-2">
            <div class=":uno: font-semibold text-gray-900">黑金工作证 · 电脑</div>
          </div>
        </template>
        <div class=":uno: flex flex-wrap items-center gap-4 px-4 py-4">
          <ListFilterSelect v-model="desktop" label="播放方式" :items="desktopOptions" />
          <span class=":uno: text-xs text-gray-500">桌面端（≥1024px 且精确指针）使用这一项</span>
        </div>
      </VCard>

      <VCard>
        <template #header>
          <div class=":uno: flex w-full flex-wrap items-center justify-between gap-2 px-4 py-2">
            <div class=":uno: font-semibold text-gray-900">黑金工作证 · 手机</div>
          </div>
        </template>
        <div class=":uno: flex flex-wrap items-center gap-4 px-4 py-4">
          <ListFilterSelect v-model="mobile" label="播放方式" :items="mobileOptions" />
          <span class=":uno: text-xs text-gray-500">窄屏（&lt;1024px）或触摸设备走这一项</span>
        </div>
      </VCard>
    </template>
  </div>
</template>
