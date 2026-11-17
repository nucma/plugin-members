<script lang="ts" setup>
import { nextTick, onBeforeUnmount, onMounted, ref } from "vue";

/** 关联强度下拉：三档 + 圆点，弹层 Teleport 到 body，避免被表格裁切。 */
const props = defineProps<{
  modelValue: number;
  options: { value: number; label: string; dot: string }[];
}>();
const emit = defineEmits<{ (event: "update:modelValue", value: number): void }>();

const open = ref(false);
const rootEl = ref<HTMLElement | null>(null);
const fieldEl = ref<HTMLElement | null>(null);
const listEl = ref<HTMLElement | null>(null);
const popStyle = ref<Record<string, string>>({});

const current = () => props.options.find((o) => o.value === props.modelValue) || props.options[0];

function reposition() {
  const field = fieldEl.value;
  if (!field) return;
  const r = field.getBoundingClientRect();
  const estimate = Math.min(props.options.length * 38 + 8, 160);
  const flip = window.innerHeight - r.bottom < estimate + 12 && r.top > estimate + 12;
  popStyle.value = {
    top: `${flip ? r.top - estimate - 6 : r.bottom + 6}px`,
    left: `${r.left}px`,
    width: `${r.width}px`,
  };
}

async function toggle() {
  open.value = !open.value;
  if (open.value) {
    await nextTick();
    reposition();
  }
}

function choose(value: number) {
  emit("update:modelValue", value);
  open.value = false;
  rootEl.value?.querySelector<HTMLElement>(".strength-select__field")?.focus();
}

function onKeydown(event: KeyboardEvent) {
  if (event.key === "Escape") open.value = false;
  if (event.key === "Enter" || event.key === " ") {
    event.preventDefault();
    if (open.value) listEl.value?.querySelector<HTMLElement>(".strength-select__option--active")?.click();
    else void toggle();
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
  <div ref="rootEl" class="strength-select">
    <div
      ref="fieldEl"
      tabindex="0"
      role="button"
      class="strength-select__field"
      :class="{ 'strength-select__field--open': open }"
      @click="toggle"
      @keydown="onKeydown"
    >
      <span class="strength-select__dot" :class="current()?.dot"></span>
      <span class="strength-select__label">{{ current()?.label }}</span>
      <svg class="strength-select__chevron" viewBox="0 0 20 20" fill="none" aria-hidden="true">
        <path d="M5.5 8l4.5 4.5L14.5 8" stroke="currentColor" stroke-width="1.6" stroke-linecap="round" stroke-linejoin="round" />
      </svg>
    </div>
    <Teleport to="body">
      <ul v-if="open" ref="listEl" class="strength-select__list" :style="popStyle">
        <li
          v-for="opt in options"
          :key="opt.value"
          class="strength-select__option"
          :class="{ 'strength-select__option--active': opt.value === modelValue }"
          @click="choose(opt.value)"
        >
          <span class="strength-select__dot" :class="opt.dot"></span>
          <span class="strength-select__label">{{ opt.label }}</span>
          <svg v-if="opt.value === modelValue" class="strength-select__check" viewBox="0 0 20 20" fill="none" aria-hidden="true">
            <path d="M4.5 10.5l3.5 3.5 7.5-8" stroke="currentColor" stroke-width="1.8" stroke-linecap="round" stroke-linejoin="round" />
          </svg>
        </li>
      </ul>
    </Teleport>
  </div>
</template>

<style scoped>
.strength-select {
  min-width: 0;
}

.strength-select__field {
  display: flex;
  align-items: center;
  width: 100%;
  height: 2.25rem;
  gap: 0.375rem;
  padding: 0 0.5rem;
  border: 1px solid rgb(203 213 225);
  border-radius: 0.375rem;
  background: #fff;
  color: rgb(31 41 55);
  cursor: pointer;
  font-size: 0.8125rem;
  outline: none;
  transition: border-color 0.15s ease, box-shadow 0.15s ease;
}

.strength-select__field:hover {
  border-color: rgb(148 163 184);
}

.strength-select__field--open,
.strength-select__field:focus-visible {
  border-color: rgb(59 130 246);
  box-shadow: 0 0 0 3px rgb(59 130 246 / 0.13);
}

.strength-select__dot {
  width: 0.5rem;
  height: 0.5rem;
  flex: none;
  border-radius: 9999px;
  box-shadow: 0 0 0 2px rgb(0 0 0 / 0.03);
}

.strength-select__label {
  flex: 1;
  overflow: hidden;
  text-overflow: ellipsis;
  white-space: nowrap;
}

.strength-select__chevron {
  width: 1rem;
  height: 1rem;
  flex: none;
  color: rgb(100 116 139);
  transition: transform 0.15s ease;
}

.strength-select__field--open .strength-select__chevron {
  transform: rotate(180deg);
}
</style>

<style>
.strength-select__list {
  position: fixed;
  z-index: 9999;
  max-height: 11rem;
  overflow-y: auto;
  margin: 0;
  padding: 0.25rem;
  list-style: none;
  border: 1px solid rgb(203 213 225);
  border-radius: 0.5rem;
  background: #fff;
  box-shadow: 0 10px 28px rgb(15 23 42 / 0.16), 0 2px 6px rgb(15 23 42 / 0.06);
}

.strength-select__option {
  display: flex;
  align-items: center;
  height: 2.375rem;
  gap: 0.5rem;
  padding: 0 0.5rem;
  border-radius: 0.375rem;
  color: rgb(31 41 55);
  cursor: pointer;
  font-size: 0.8125rem;
}

.strength-select__option:hover,
.strength-select__option--active {
  background: rgb(239 246 255);
}

.strength-select__option .strength-select__dot {
  width: 0.5rem;
  height: 0.5rem;
  flex: none;
  border-radius: 9999px;
}

.strength-select__option .strength-select__label {
  flex: 1;
}

.strength-select__check {
  width: 1rem;
  height: 1rem;
  flex: none;
  color: rgb(37 99 235);
}

/* 圆点颜色来自 Halo 的 UnoCSS 工具类；Teleport 样式在全局作用域里照样命中 */
.bg-amber-400 { background: rgb(251 191 36); }
.bg-emerald-400 { background: rgb(52 211 153); }
.bg-red-400 { background: rgb(248 113 113); }
</style>
