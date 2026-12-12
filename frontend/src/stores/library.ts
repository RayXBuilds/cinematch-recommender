import { computed, reactive, ref } from "vue";
import { api } from "../api";
import type { Library } from "../types";
import { registerSessionResource, requireUser, user } from "./session";
import { notify } from "./ui";
export const library = reactive<Library>({
  entries: [],
  movies: [],
  reviews: [],
});
export const libraryRevision = ref(0);
export const libraryLoading = ref(false);
export const libraryError = ref("");
export const libraryUnavailable = computed(
  () => libraryLoading.value || !!libraryError.value,
);
let request = 0;
const statuses = computed(
  () => new Map(library.entries.map((entry) => [entry.movieId, entry.status])),
);
function clear() {
  request++;
  libraryLoading.value = false;
  libraryError.value = "";
  Object.assign(library, { entries: [], movies: [], reviews: [] });
  libraryRevision.value++;
}
export async function loadLibrary() {
  const owner = user.value?.id;
  if (!owner) {
    clear();
    return;
  }
  const current = ++request;
  libraryLoading.value = true;
  try {
    const result = await api<Library>("/me/library/state");
    if (current !== request || owner !== user.value?.id) return;
    Object.assign(library, result);
    libraryRevision.value++;
    libraryError.value = "";
  } catch (error) {
    if (current !== request || owner !== user.value?.id) return;
    libraryError.value = (error as Error).message || "请稍后重试";
  } finally {
    if (current === request) libraryLoading.value = false;
  }
}
registerSessionResource(clear, loadLibrary);
export function movieStatus(id: number) {
  return statuses.value.get(id);
}
export async function toggleWatchlist(id: number) {
  if (libraryUnavailable.value || !requireUser()) return;
  const owner = user.value!.id;
  const remove = !!movieStatus(id);
  await api(`/me/library/${id}`, {
    method: remove ? "DELETE" : "PUT",
    ...(remove ? {} : { body: JSON.stringify({ status: "WATCHLIST" }) }),
  });
  if (owner !== user.value?.id) return;
  await loadLibrary();
  if (owner !== user.value?.id) return;
  notify(remove ? "已从片单移除" : "已加入想看片单");
}
