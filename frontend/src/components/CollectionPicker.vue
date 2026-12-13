<script setup lang="ts">
import { onUnmounted, ref, watch } from "vue";
import { api } from "../api";
import { user, notify } from "../state";
import type { Collection } from "../types";
const props = defineProps<{ movieIds: number[] }>();
const emit = defineEmits<{ close: [] }>();
const dialog = ref<HTMLDialogElement>(),
  shelves = ref<Pick<Collection, "id" | "name">[]>([]),
  selected = ref(""),
  name = ref(""),
  error = ref(""),
  busy = ref(false);
const loading = ref(false);
const loadError = ref("");
let generation = 0;
let reading: AbortController | undefined;

function reset() {
  generation++;
  reading?.abort();
  shelves.value = [];
  selected.value = name.value = error.value = loadError.value = "";
  loading.value = busy.value = false;
}
onUnmounted(reset);
watch(
  () => props.movieIds,
  (ids) => {
    reset();
    if (!ids.length) {
      dialog.value?.close();
      return;
    }
    dialog.value?.showModal();
    void load();
  },
  { flush: "post", immediate: true },
);
watch(
  () => user.value?.id,
  () => {
    reset();
    emit("close");
  },
  { flush: "sync" },
);
async function load() {
  reading?.abort();
  reading = new AbortController();
  const { signal } = reading;
  loading.value = true;
  loadError.value = "";
  try {
    const options = await api<typeof shelves.value>("/me/collections/choices", {
      signal,
    });
    if (signal.aborted) return;
    shelves.value = options;
    selected.value = options[0]?.id || "";
  } catch (e) {
    if (!signal.aborted) loadError.value = (e as Error).message;
  } finally {
    if (!signal.aborted) loading.value = false;
  }
}
async function save() {
  if (busy.value || loading.value || loadError.value || !props.movieIds.length)
    return;
  const current = generation;
  const id = selected.value;
  const movieIds = props.movieIds;
  busy.value = true;
  error.value = "";
  try {
    await api(
      id ? `/me/collections/${id}/movies` : "/me/collections/with-movies",
      {
        method: "POST",
        body: JSON.stringify(
          id ? { movieIds } : { name: name.value, movieIds },
        ),
      },
    );
    if (current !== generation) return;
    notify("已收进自定义片单");
    emit("close");
  } catch (e) {
    if (current === generation) error.value = (e as Error).message;
  } finally {
    if (current === generation) busy.value = false;
  }
}
</script>
<template>
  <dialog
    ref="dialog"
    class="auth-dialog collection-dialog"
    aria-labelledby="collection-picker-title"
    @cancel.prevent="!busy && emit('close')"
  >
    <form class="dialog-inner" @submit.prevent="save">
      <p class="eyebrow">A PLACE FOR EVERY STORY</p>
      <h2 id="collection-picker-title">收进自定义片单</h2>
      <p class="muted">
        已选择 {{ movieIds.length }} 部电影。重复电影会自动跳过。
      </p>
      <p v-if="loading" role="status">正在读取片单…</p>
      <p v-else-if="loadError" class="form-error" role="alert">
        {{ loadError }}
        <button type="button" class="text-link" @click="load">重试</button>
      </p>
      <template v-else>
        <label
          >选择片单<select v-model="selected" :disabled="busy">
            <option v-for="shelf in shelves" :key="shelf.id" :value="shelf.id">
              {{ shelf.name }}
            </option>
            <option value="">创建新片单…</option>
          </select></label
        >
        <label v-if="!selected"
          >新片单名称<input
            v-model="name"
            maxlength="80"
            required
            :disabled="busy"
            placeholder="例如：周末的科幻之夜"
        /></label>
      </template>
      <p v-if="error" class="form-error" role="alert">{{ error }}</p>
      <div class="editor-actions">
        <button
          class="button primary"
          :disabled="
            loading || !!loadError || busy || (!selected && !name.trim())
          "
        >
          {{ busy ? "保存中…" : "加入片单" }}</button
        ><button
          class="button secondary"
          type="button"
          :disabled="busy"
          @click="emit('close')"
        >
          取消
        </button>
      </div>
    </form>
  </dialog>
</template>
