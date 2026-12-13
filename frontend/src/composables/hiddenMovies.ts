import { computed, onUnmounted, ref, watch, type Ref } from "vue";
import { api } from "../api";
import { notify } from "../state";

type HiddenPage = {
  items: { id: number; title: string }[];
  total: number;
  page: number;
  size: number;
};

export function useHiddenMovies(owner: Ref<number | undefined>) {
  const page = ref(1);
  const result = ref<HiddenPage>();
  const loading = ref(false);
  const restoring = ref(false);
  const error = ref("");
  const pages = computed(() =>
    result.value ? Math.ceil(result.value.total / result.value.size) : 0,
  );
  let request: AbortController | undefined;
  let generation = 0;
  function reset() {
    generation++;
    request?.abort();
    result.value = undefined;
    page.value = 1;
    loading.value = restoring.value = false;
    error.value = "";
  }
  watch(owner, reset, { flush: "sync" });
  onUnmounted(reset);

  async function load() {
    if (!owner.value) return;
    request?.abort();
    request = new AbortController();
    const { signal } = request;
    loading.value = true;
    error.value = "";
    try {
      const data = await api<HiddenPage>(
        `/me/feedback/page?page=${page.value}&size=5`,
        { signal },
      );
      if (signal.aborted) return;
      const last = Math.max(1, Math.ceil(data.total / data.size));
      if (page.value > last) page.value = last;
      else result.value = data;
    } catch (e) {
      if (!signal.aborted) error.value = (e as Error).message;
    } finally {
      if (!signal.aborted) loading.value = false;
    }
  }
  watch([owner, page], load, { immediate: true });

  async function restore(id: number) {
    if (loading.value || restoring.value || !result.value) return;
    const current = generation;
    restoring.value = true;
    error.value = "";
    try {
      await api(`/me/feedback/${id}`, { method: "DELETE" });
      if (current !== generation) return;
      notify("已恢复推荐");
      if (page.value > 1 && result.value.items.length === 1) page.value--;
      else await load();
    } catch (e) {
      if (current === generation && (e as Error).name !== "AbortError")
        error.value = (e as Error).message;
    } finally {
      if (current === generation) restoring.value = false;
    }
  }
  return { page, pages, result, loading, restoring, error, load, restore };
}
