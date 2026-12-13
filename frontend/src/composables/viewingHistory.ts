import { ref, shallowRef, watch, type Ref } from "vue";
import { api } from "../api";
import { libraryLoading, libraryRevision } from "../state";
import type { LibraryPage, LibrarySummary } from "../types";

// Paging and retries affect only their own section. While a new page is loading,
// never label an earlier result with its page number or present a failure as zero.
function section<T>(
  owner: Ref<number | undefined>,
  path: () => string,
  accept?: (result: T) => boolean,
) {
  const data = shallowRef<T>();
  const error = ref("");
  const attempt = ref(0);
  watch(
    [owner, libraryRevision, libraryLoading, path, attempt],
    async (_, __, onCleanup) => {
      data.value = undefined;
      error.value = "";
      if (!owner.value || libraryLoading.value) return;
      const controller = new AbortController();
      const { signal } = controller;
      onCleanup(() => controller.abort());
      try {
        const result = await api<T>(path(), {
          signal,
        });
        if (!signal.aborted && (!accept || accept(result))) data.value = result;
      } catch (e) {
        if (!signal.aborted && (e as Error).name !== "AbortError")
          error.value = (e as Error).message;
      }
    },
    { immediate: true },
  );
  return { data, error, retry: () => attempt.value++ };
}

export function useViewingHistory(owner: Ref<number | undefined>) {
  const page = ref(1);
  watch(owner, () => (page.value = 1), { flush: "sync" });
  const summary = section<LibrarySummary>(owner, () => "/me/library/summary");
  const archive = section<LibraryPage>(
    owner,
    () => `/me/library/page?tab=RATED&page=${page.value}&size=6`,
    (result) => {
      const last = Math.max(1, Math.ceil(result.total / result.size));
      if (page.value <= last) return true;
      page.value = last;
      return false;
    },
  );
  return {
    page,
    summary: summary.data,
    summaryError: summary.error,
    retrySummary: summary.retry,
    archive: archive.data,
    archiveError: archive.error,
    retryArchive: archive.retry,
  };
}
