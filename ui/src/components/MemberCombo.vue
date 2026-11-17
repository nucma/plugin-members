<script lang="ts" setup>
import { computed, nextTick, onBeforeUnmount, onMounted, ref, watch } from "vue";
import type { Member } from "@/types";

/**
 * 成员选择器（表格单元格里用）：显示成员的自定义名称（displayName），
 * 但输入学校名 / 学校简称也能搜到对应成员；同时保留自由手输校名（成员没入库时用）。
 *
 * 不用原生 datalist：它的显示文本和匹配文本是同一个 value，做不到
 * 「列出来是成员名、按学校名也能搜中」。这里自己管一个下拉列表。
 * 弹层 Teleport 到 body 并用 fixed 定位——表格外层是 overflow-x-auto，
 * 留在单元格里会被裁切，只露出一条边（之前那个 bug）。
 */
const props = defineProps<{
  modelValue: string;
  members: Member[];
  placeholder?: string;
  id?: string;
}>();
const emit = defineEmits<{
  (event: "update:modelValue", value: string): void;
}>();

const open = ref(false);
const rootEl = ref<HTMLElement | null>(null);
const fieldEl = ref<HTMLElement | null>(null);
const inputEl = ref<HTMLInputElement | null>(null);
const listEl = ref<HTMLElement | null>(null);
const activeIndex = ref(0);
const popStyle = ref<Record<string, string>>({});

interface Option {
  name: string;
  /** 副标题：优先显示简短的学校别名，没有别名才显示全称 */
  school: string;
  /** 搜索用：学校全称和别名都要能命中（只存别名会让按全称搜索失效） */
  keywords: string;
}

const options = computed<Option[]>(() =>
  (props.members || [])
    .map((m) => {
      const full = m.spec?.school || "";
      const alias = m.spec?.schoolAlias || "";
      return {
        name: m.spec?.displayName || "",
        school: alias || full,
        keywords: `${full} ${alias}`.trim(),
      };
    })
    .filter((o) => o.name),
);

/** 输入学校名也能匹配到成员；输入为空时列出前 12 位（聚焦即展开） */
const filtered = computed<Option[]>(() => {
  const q = (props.modelValue || "").trim().toLowerCase();
  if (!q) return options.value.slice(0, 12);
  return options.value
    .filter(
      (o) =>
        o.name.toLowerCase().includes(q) ||
        o.keywords.toLowerCase().includes(q),
    )
    .slice(0, 12);
});

watch(filtered, () => (activeIndex.value = 0));

function reposition() {
  const field = fieldEl.value;
  if (!field) return;
  const r = field.getBoundingClientRect();
  const estimate = Math.min(filtered.value.length * 46 + 10, 276);
  const flip = window.innerHeight - r.bottom < estimate + 12 && r.top > estimate + 12;
  popStyle.value = {
    top: `${flip ? r.top - estimate - 6 : r.bottom + 6}px`,
    left: `${r.left}px`,
    width: `${r.width}px`,
  };
}

async function show() {
  open.value = true;
  await nextTick();
  reposition();
  activeIndex.value = Math.max(
    0,
    filtered.value.findIndex((o) => o.name === props.modelValue),
  );
}

function choose(opt: Option) {
  emit("update:modelValue", opt.name);
  open.value = false;
  nextTick(() => inputEl.value?.focus());
}

function onInput(event: Event) {
  emit("update:modelValue", (event.target as HTMLInputElement).value);
  void show();
}

function onKeydown(event: KeyboardEvent) {
  if (event.key === "Escape") {
    open.value = false;
    return;
  }
  if (!open.value) {
    if (event.key === "ArrowDown") {
      event.preventDefault();
      void show();
    }
    return;
  }
  if (event.key === "ArrowDown" || event.key === "ArrowUp") {
    event.preventDefault();
    const len = filtered.value.length;
    if (len) activeIndex.value = (activeIndex.value + (event.key === "ArrowDown" ? 1 : len - 1)) % len;
    listEl.value?.querySelectorAll("li")[activeIndex.value]?.scrollIntoView({ block: "nearest" });
  } else if (event.key === "Enter" && filtered.value.length) {
    event.preventDefault();
    choose(filtered.value[activeIndex.value] || filtered.value[0]);
  }
}

function onGlobalPointer(event: PointerEvent) {
  if (!open.value) return;
  const target = event.target as Node;
  if (rootEl.value?.contains(target) || listEl.value?.contains(target)) return;
  open.value = false;
}

onMounted(() => {
  document.addEventListener("pointerdown", onGlobalPointer, true);
  window.addEventListener("resize", reposition);
  window.addEventListener("scroll", reposition, true);
});
onBeforeUnmount(() => {
  document.removeEventListener("pointerdown", onGlobalPointer, true);
  window.removeEventListener("resize", reposition);
  window.removeEventListener("scroll", reposition, true);
});
</script>

<template>
  <div ref="rootEl" class="member-combo">
    <div
      ref="fieldEl"
      class="member-combo__field"
      :class="{ 'member-combo__field--open': open }"
    >
      <input
        :id="id"
        ref="inputEl"
        type="text"
        :value="modelValue"
        :placeholder="placeholder || '选成员或输入校名'"
        autocomplete="off"
        class="member-combo__input"
        @input="onInput"
        @focus="show"
        @keydown="onKeydown"
      />
      <span class="member-combo__chevron" aria-hidden="true" @mousedown.prevent="inputEl?.focus(); show()">
        <svg viewBox="0 0 20 20" fill="none"><path d="M5.5 8l4.5 4.5L14.5 8" stroke="currentColor" stroke-width="1.6" stroke-linecap="round" stroke-linejoin="round" /></svg>
      </span>
    </div>

    <Teleport to="body">
      <ul
        v-if="open && filtered.length"
        ref="listEl"
        class="member-combo__list"
        :style="popStyle"
      >
        <li class="member-combo__hint">选成员 · 也可按学校名搜索</li>
        <li
          v-for="(opt, index) in filtered"
          :key="opt.name"
          class="member-combo__item"
          :class="{ 'member-combo__item--active': index === activeIndex }"
          @mouseenter="activeIndex = index"
          @mousedown.prevent="choose(opt)"
        >
          <span class="member-combo__name">{{ opt.name }}</span>
          <span v-if="opt.school && opt.school !== opt.name" class="member-combo__school">{{ opt.school }}</span>
        </li>
      </ul>
    </Teleport>
  </div>
</template>

<style scoped>
.member-combo {
  position: relative;
  min-width: 0;
}

.member-combo__field {
  display: flex;
  align-items: center;
  width: 100%;
  height: 2.25rem;
  border: 1px solid rgb(203 213 225);
  border-radius: 0.375rem;
  background: #fff;
  transition: border-color 0.15s ease, box-shadow 0.15s ease;
}

.member-combo__field:hover {
  border-color: rgb(148 163 184);
}

.member-combo__field--open {
  border-color: rgb(59 130 246);
  box-shadow: 0 0 0 3px rgb(59 130 246 / 0.13);
}

.member-combo__input {
  width: 100%;
  min-width: 0;
  height: 100%;
  border: 0;
  background: transparent;
  padding: 0 0.375rem 0 0.625rem;
  color: rgb(17 24 39);
  font-size: 0.8125rem;
  line-height: 1.25rem;
  outline: none;
}

.member-combo__input::placeholder {
  color: rgb(148 163 184);
}

.member-combo__chevron {
  display: inline-flex;
  width: 1.5rem;
  height: 100%;
  flex: none;
  align-items: center;
  justify-content: center;
  color: rgb(100 116 139);
  cursor: pointer;
}

.member-combo__chevron:hover {
  color: rgb(37 99 235);
}

.member-combo__chevron svg {
  width: 1rem;
  height: 1rem;
  transition: transform 0.15s ease;
}

.member-combo__field--open .member-combo__chevron svg {
  transform: rotate(180deg);
}
</style>

<style>
/* Teleport 到 body，scoped 选择器打不到，这里单独写全局样式（类名带项目前缀） */
.member-combo__list {
  position: fixed;
  z-index: 9999;
  max-height: 17.25rem;
  overflow-y: auto;
  margin: 0;
  padding: 0.25rem;
  list-style: none;
  border: 1px solid rgb(203 213 225);
  border-radius: 0.5rem;
  background: #fff;
  box-shadow: 0 10px 28px rgb(15 23 42 / 0.16), 0 2px 6px rgb(15 23 42 / 0.06);
}

.member-combo__hint {
  padding: 0.25rem 0.5rem 0.375rem;
  color: rgb(148 163 184);
  font-size: 0.6875rem;
  line-height: 1rem;
  white-space: nowrap;
}

.member-combo__item {
  display: flex;
  min-width: 0;
  flex-direction: column;
  gap: 0.0625rem;
  padding: 0.375rem 0.5rem;
  border-radius: 0.375rem;
  cursor: pointer;
  line-height: 1.2;
}

.member-combo__item--active {
  background: rgb(239 246 255);
}

.member-combo__name {
  overflow: hidden;
  color: rgb(17 24 39);
  font-size: 0.8125rem;
  font-weight: 500;
  text-overflow: ellipsis;
  white-space: nowrap;
}

.member-combo__school {
  overflow: hidden;
  color: rgb(107 114 128);
  font-size: 0.6875rem;
  text-overflow: ellipsis;
  white-space: nowrap;
}
</style>
