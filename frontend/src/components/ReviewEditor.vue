<script setup lang="ts">
import { ref, watch, nextTick } from "vue";
import { useReviewDraft } from "../composables/reviewDraft";
import ReviewConflict from "./ReviewConflict.vue";
import { notify, user } from "../state";
import type { Movie } from "../types";
import Icon from "./Icon.vue";
const props = defineProps<{ movie: Movie | null }>();
const emit = defineEmits<{ close: [] }>();
const dialog = ref<HTMLDialogElement>(),
  deleting = ref(false);
const {
  stars,
  body,
  ready,
  reading,
  readError,
  busy,
  error,
  latest,
  resolve,
  hasReview,
  read,
  save: persist,
} = useReviewDraft(() => props.movie?.id);
watch(
  () => props.movie,
  async (movie) => {
    deleting.value = false;
    await nextTick();
    if (movie !== props.movie) return;
    if (!movie) dialog.value?.close();
    else if (!dialog.value?.open) dialog.value?.showModal();
  },
  { immediate: true },
);
watch(user, (current, previous) => {
  if (current?.id !== previous?.id) emit("close");
});
async function save(remove = false) {
  deleting.value = false;
  if (!(await persist(remove))) return;
  notify(remove ? "评分和短评已删除，片单状态保留" : "观影记录已保存");
  emit("close");
}
</script>
<template>
  <dialog
    ref="dialog"
    class="auth-dialog review-dialog"
    aria-labelledby="review-title"
    @close="emit('close')"
    @cancel="busy && $event.preventDefault()"
  >
    <div class="dialog-inner">
      <button
        class="icon-button close-dialog"
        aria-label="关闭评分编辑"
        :disabled="busy"
        @click="emit('close')"
      >
        <Icon name="X" />
      </button>
      <p class="eyebrow">YOUR TAKE ON THE STORY</p>
      <h2 id="review-title">{{ movie?.title }}</h2>
      <p class="muted">保存评分会将电影标记为看过。</p>
      <form @submit.prevent="save()">
        <div class="star-picker" role="group" aria-label="编辑我的评分">
          <button
            v-for="n in 5"
            :key="n"
            type="button"
            :class="{ filled: n <= stars }"
            :aria-label="`${n} 星`"
            :aria-pressed="stars === n"
            :disabled="busy || !ready"
            @click="stars = n"
          >
            <Icon name="Star" :size="28" />
          </button>
        </div>
        <label
          >我的短评<textarea
            v-model="body"
            rows="4"
            maxlength="2000"
            placeholder="留住电影带来的感受，短评选填"
            :disabled="busy || !ready"
          />
        </label>
        <span class="muted small">{{ body.length }} / 2000</span>
        <p v-if="reading" role="status">正在读取评分和短评…</p>
        <p v-else-if="error || readError" class="form-error" role="alert">
          {{ readError || error }}
          <button
            v-if="readError"
            type="button"
            class="text-link"
            @click="read()"
          >
            重试读取短评
          </button>
        </p>
        <ReviewConflict v-if="latest" :latest="latest" @resolve="resolve" />
        <div class="editor-actions">
          <button class="button primary" :disabled="busy || !ready || !stars">
            {{ busy ? "保存中…" : "保存评分" }}</button
          ><button
            type="button"
            class="button secondary"
            :disabled="busy"
            @click="emit('close')"
          >
            取消
          </button>
        </div>
      </form>
      <div v-if="hasReview && ready" class="review-delete">
        <template v-if="deleting"
          ><p>删除这条评分和短评？电影的片单状态不变。</p>
          <button
            class="text-link danger-text"
            :disabled="busy"
            @click="save(true)"
          >
            确认删除评分</button
          ><button class="text-link" :disabled="busy" @click="deleting = false">
            保留
          </button></template
        >
        <button
          v-else
          class="text-link muted"
          :disabled="busy"
          @click="deleting = true"
        >
          删除评分与短评
        </button>
      </div>
    </div>
  </dialog>
</template>
