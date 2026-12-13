import { computed, ref, watch } from "vue";
import { ApiError, apiWithHeaders } from "../api";
import { loadLibrary, saveReview, user } from "../state";
import type { Review } from "../types";

// Only changing film or account replaces the draft. A failed comparison can be
// retried without replacing what the viewer typed with a remote copy.
export function useReviewDraft(movieId: () => number | undefined) {
  const stars = ref(0),
    body = ref(""),
    hasReview = ref(false);
  const reading = ref(false),
    busy = ref(false),
    error = ref(""),
    readError = ref("");
  const latest = ref<Review>();
  const version = ref("");
  const ready = computed(
    () =>
      !!version.value && !latest.value && !reading.value && !readError.value,
  );
  let scope: AbortController;
  let comparing = false;

  function adopt(review: Review) {
    stars.value = review.stars;
    body.value = review.body;
  }

  function resolve(keepDraft: boolean) {
    if (!latest.value) return;
    if (!keepDraft) adopt(latest.value);
    latest.value = undefined;
    comparing = false;
  }

  async function read() {
    const id = movieId();
    if (!id || !user.value || reading.value) return;
    const { signal } = scope;
    reading.value = true;
    readError.value = "";
    try {
      const { data, headers } = await apiWithHeaders<Review>(
        `/me/reviews/${id}`,
        { signal },
      );
      if (signal.aborted) return;
      const tag = headers.get("X-Review-Version");
      if (!tag) throw new Error("未能核对短评版本，请重试");
      version.value = tag;
      hasReview.value = !!data.stars;
      if (comparing) latest.value = data;
      else adopt(data);
    } catch (e) {
      if (!signal.aborted)
        readError.value = (e as Error).message || "请稍后重试";
    } finally {
      if (!signal.aborted) reading.value = false;
    }
  }

  watch(
    [movieId, () => user.value?.id],
    (_, __, onCleanup) => {
      const current = new AbortController();
      scope = current;
      onCleanup(() => current.abort());
      stars.value = 0;
      body.value = version.value = error.value = readError.value = "";
      reading.value = busy.value = hasReview.value = comparing = false;
      latest.value = undefined;
      void read();
    },
    { immediate: true, flush: "sync" },
  );

  async function save(remove = false) {
    const id = movieId();
    if (
      !id ||
      !user.value ||
      !ready.value ||
      busy.value ||
      (remove ? !hasReview.value : !stars.value)
    )
      return false;
    const { signal } = scope;
    busy.value = true;
    error.value = "";
    try {
      const result = await saveReview(
        id,
        remove ? null : { stars: stars.value, body: body.value },
        version.value,
      );
      if (signal.aborted || !result) return false;
      version.value = result.version ?? "";
      hasReview.value = !remove;
      if (!remove && !version.value) await read();
      return !signal.aborted;
    } catch (e) {
      if (signal.aborted || (e as Error).name === "AbortError") return false;
      if (e instanceof ApiError && e.status === 409) {
        comparing = true;
        void loadLibrary();
        await read();
      } else error.value = (e as Error).message;
      return false;
    } finally {
      if (!signal.aborted) busy.value = false;
    }
  }
  return {
    stars,
    body,
    ready,
    hasReview,
    reading,
    busy,
    readError,
    error,
    latest,
    resolve,
    read,
    save,
  };
}
