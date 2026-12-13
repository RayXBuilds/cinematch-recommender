<script setup lang="ts">
import { onUnmounted, ref } from "vue";
import { api } from "../api";
import { notify } from "../state";

const props = defineProps<{ initialEnabled: boolean | undefined }>();
// Keyed by the parent account. A late profile save must not undo a more recent toggle.
const enabled = ref<boolean | undefined>(props.initialEnabled);
const busy = ref(false);
const error = ref("");
const confirming = ref(false);
const controller = new AbortController();
const { signal } = controller;
onUnmounted(() => controller.abort());

async function readSetting() {
  busy.value = true;
  error.value = "";
  try {
    const data = await api<{ enabled: boolean }>(
      "/me/recommendation-settings",
      { signal },
    );
    enabled.value = data.enabled;
  } catch (e) {
    if (!signal.aborted) error.value = (e as Error).message;
  } finally {
    busy.value = false;
  }
}
if (enabled.value === undefined) void readSetting();

async function save(event: Event) {
  if (busy.value || enabled.value === undefined) return;
  busy.value = true;
  error.value = "";
  const requested = (event.target as HTMLInputElement).checked;
  try {
    const result = await api<{ enabled: boolean }>(
      "/me/recommendation-settings",
      {
        method: "PUT",
        signal,
        body: JSON.stringify({ enabled: requested }),
      },
    );
    enabled.value = result.enabled;
    notify(
      enabled.value ? "已开启推荐效果观察" : "已停止记录新的推荐曝光与互动",
    );
  } catch (e) {
    if (signal.aborted) return;
    // A lost response may follow a committed write. Re-read instead of guessing.
    enabled.value = undefined;
    await readSetting();
    if (
      !signal.aborted &&
      enabled.value !== undefined &&
      enabled.value !== requested
    )
      error.value = (e as Error).message;
  } finally {
    busy.value = false;
  }
}
async function clear() {
  if (busy.value || !confirming.value) return;
  busy.value = true;
  error.value = "";
  try {
    await api("/me/recommendation-history", { method: "DELETE", signal });
    confirming.value = false;
    notify("推荐观察记录已清除，评分和片单保留");
  } catch (e) {
    if (!signal.aborted) error.value = (e as Error).message;
  } finally {
    busy.value = false;
  }
}
</script>
<template>
  <section class="profile-panel observation-settings">
    <p class="eyebrow">YOUR CHOICES, YOUR CONTROL</p>
    <h2>推荐效果观察</h2>
    <p class="muted small">
      登录后，记录实际看到的推荐及后续点击、收藏与评分，用于按用户历史分组评估。最多保留最近
      200 次推荐，最长 90 天，不记录站外行为。
    </p>
    <label v-if="enabled !== undefined" class="observation-toggle"
      ><input
        type="checkbox"
        :checked="enabled"
        :disabled="busy"
        @change="save"
      />允许记录新的推荐曝光与互动</label
    >
    <p v-else-if="busy" role="status">正在核对观察设置…</p>
    <p v-if="error" class="form-error" role="alert">
      {{ error }}
      <button
        v-if="enabled === undefined"
        class="text-link"
        @click="readSetting"
      >
        重试读取设置
      </button>
    </p>
    <div v-if="confirming" class="editor-actions">
      <button class="text-link danger-text" :disabled="busy" @click="clear">
        确认清除观察记录</button
      ><button class="text-link" :disabled="busy" @click="confirming = false">
        取消
      </button>
    </div>
    <button
      v-else
      class="text-link muted"
      :disabled="busy"
      @click="confirming = true"
    >
      清除我的推荐观察记录
    </button>
  </section>
</template>
