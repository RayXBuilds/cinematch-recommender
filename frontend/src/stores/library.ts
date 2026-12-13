import { computed, reactive, ref } from "vue";
import { api, ApiError } from "../api";
import type { Entry, Library, Review } from "../types";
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
let refreshPending = false;
const statuses = computed(
  () => new Map(library.entries.map((entry) => [entry.movieId, entry.status])),
);
function clear() {
  request++;
  refreshPending = false;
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
    // While a read is in progress, only the last notification matters. Never
    // publish the superseded snapshot or surface its error to the next account.
    do {
      refreshPending = false;
      try {
        const result = await api<Library>("/me/library/state");
        if (current !== request || owner !== user.value?.id) return;
        if (refreshPending) continue;
        Object.assign(library, result);
        libraryRevision.value++;
        libraryError.value = "";
      } catch (error) {
        if (current !== request || owner !== user.value?.id) return;
        if (refreshPending) continue;
        libraryError.value = (error as Error).message || "请稍后重试";
      }
    } while (refreshPending);
  } finally {
    if (current === request) libraryLoading.value = false;
  }
}
registerSessionResource(clear, loadLibrary);
export function movieStatus(id: number) {
  return statuses.value.get(id);
}
// Other tabs refetch their own authenticated state. Never broadcast personal data.
let changes: BroadcastChannel | undefined;
try {
  changes = new BroadcastChannel("cinematch-library");
  changes.onmessage = ({ data }) => {
    if (data !== "changed" || !user.value) return;
    if (libraryLoading.value) refreshPending = true;
    else void loadLibrary();
  };
  import.meta.hot?.dispose(() => changes?.close());
} catch {
  // When cross-tab invalidation is unavailable, retain the full read after writes.
}

type Status = Entry["status"] | null;
type Change = { movieId: number; status: Status };

function patchEntries(changed: Change[]) {
  const updates = new Map(
    changed.map(({ movieId, status }) => [movieId, status]),
  );
  const entries: Entry[] = [];
  for (const [movieId, status] of updates) {
    if (status) entries.push({ movieId, status });
  }
  library.entries = entries.concat(
    library.entries.filter((e) => !updates.has(e.movieId)),
  );
}

// Only update the compact card state after the server has committed. Sorted pages
// and recommendations still re-query on revision changes. Overlaps require a snapshot.
async function write(
  path: string,
  body: object | null,
  apply: () => void,
  version?: string,
) {
  const account = user.value;
  if (!account) throw new DOMException("登录已失效", "AbortError");
  const revision = libraryRevision.value;
  const read = request;
  const result = await api<{ version?: string }>(path, {
    method: body === null ? "DELETE" : "PUT",
    body: body === null ? undefined : JSON.stringify(body),
    headers: version ? { "X-Review-Version": version } : undefined,
  });
  if (account !== user.value) return;
  changes?.postMessage("changed");
  if (
    !changes ||
    libraryUnavailable.value ||
    read !== request ||
    libraryRevision.value !== revision
  ) {
    await loadLibrary();
    return result;
  }
  apply();
  libraryRevision.value++;
  return result;
}

// A response can arrive after a newer change in another tab. Offer undo only
// when the current snapshot still reflects the entire operation.
async function writeStatuses(
  path: string,
  body: object | null,
  updates: Change[],
) {
  await write(path, body, () => patchEntries(updates));
  return (
    !libraryUnavailable.value &&
    updates.every(
      ({ movieId, status }) => (movieStatus(movieId) ?? null) === status,
    )
  );
}

export function setMovieStatus(movieId: number, status: Status) {
  return writeStatuses(`/me/library/${movieId}`, status ? { status } : null, [
    { movieId, status },
  ]);
}

export function batchStatus(
  movieIds: number[],
  action: Entry["status"] | "REMOVE",
) {
  const updates = movieIds.map((movieId) => ({
    movieId,
    status: action === "REMOVE" ? null : action,
  }));
  return writeStatuses("/me/library/batch", { movieIds, action }, updates);
}

export async function restoreStatus(
  entries: Change[],
  expectedStatus: Entry["status"] | "REMOVE",
) {
  const account = user.value;
  try {
    return await writeStatuses(
      "/me/library/restore",
      { entries, expectedStatus },
      entries,
    );
  } catch (error) {
    if (
      account === user.value &&
      error instanceof ApiError &&
      error.status === 409
    )
      await loadLibrary();
    throw error;
  }
}

export function saveReview(
  movieId: number,
  review: Omit<Review, "movieId"> | null,
  version: string,
) {
  return write(
    `/me/reviews/${movieId}`,
    review,
    () => {
      const ratings = library.reviews.filter((r) => r.movieId !== movieId);
      if (review) {
        ratings.unshift({ movieId, stars: review.stars });
        patchEntries([{ movieId, status: "WATCHED" }]);
      }
      library.reviews = ratings;
    },
    version,
  );
}

export async function toggleWatchlist(id: number) {
  if (libraryUnavailable.value || !requireUser()) return;
  const owner = user.value;
  const remove = !!movieStatus(id);
  const current = await setMovieStatus(id, remove ? null : "WATCHLIST");
  if (!current || owner !== user.value) return;
  notify(remove ? "已从片单移除" : "已加入想看片单");
}
