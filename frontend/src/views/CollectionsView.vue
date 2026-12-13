<script setup lang="ts">
import { computed, nextTick, onUnmounted, reactive, ref, watch } from "vue";
import { useRoute, useRouter } from "vue-router";
import { api, ApiError } from "../api";
import { user, ready, authOpen, notify } from "../state";
import type {
  Collection,
  CollectionItem,
  CollectionPage,
  Movie,
  MoviePage,
} from "../types";
import Icon from "../components/Icon.vue";
const route = useRoute(),
  router = useRouter();
const id = computed(() => String(route.params.id || ""));
const shelves = ref<Collection[]>([]),
  detail = ref<CollectionPage>(),
  page = ref(1),
  loading = ref(false),
  busy = ref(false),
  error = ref("");
const pages = computed(() =>
  Math.max(1, Math.ceil((detail.value?.total || 0) / 24)),
);
const editor = ref<HTMLDialogElement>(),
  searchDialog = ref<HTMLDialogElement>(),
  editMode = ref(false),
  formError = ref("");
const form = reactive({
  name: "",
  description: "",
});
const original = reactive({ name: "", description: "" });
const conflict = ref(false);
const changedName = computed(
  () => conflict.value && original.name !== detail.value?.collection.name,
);
const changedDescription = computed(
  () =>
    conflict.value &&
    original.description !== detail.value?.collection.description,
);
const query = ref(""),
  results = ref<Movie[]>([]),
  selected = ref<number[]>([]),
  searchBusy = ref(false),
  searchError = ref("");
const deleting = ref(false);
const drafts = reactive(new Map<number, { original: string; text: string }>());
let reading: AbortController | undefined;
let searching: AbortController | undefined;
let scope = 0;
function reset() {
  scope++;
  reading?.abort();
  searching?.abort();
  drafts.clear();
  detail.value = undefined;
  shelves.value = [];
  page.value = 1;
  deleting.value = busy.value = loading.value = searchBusy.value = false;
  error.value = formError.value = searchError.value = "";
  selected.value = [];
  results.value = [];
  query.value = form.name = form.description = "";
  original.name = original.description = "";
  conflict.value = false;
  editor.value?.close();
  searchDialog.value?.close();
}
async function load() {
  reading?.abort();
  if (!user.value) return;
  const request = new AbortController();
  reading = request;
  const { signal } = request;
  loading.value = true;
  error.value = "";
  try {
    if (id.value) {
      const result = await api<CollectionPage>(
        `/me/collections/${id.value}?page=${page.value}&size=24`,
        { signal },
      );
      if (signal.aborted) return;
      detail.value = result;
      if (page.value > pages.value) page.value = pages.value;
    } else {
      const result = await api<Collection[]>("/me/collections", { signal });
      if (!signal.aborted) shelves.value = result;
    }
  } catch (e) {
    if (!signal.aborted && (e as Error).name !== "AbortError")
      error.value = (e as Error).message;
  } finally {
    if (!signal.aborted) loading.value = false;
  }
}
const owner = computed(() => user.value?.id);
watch([id, owner], reset, { flush: "sync" });
// A route change can also reset page. Fetch only once for the resulting state.
watch([id, owner, page], () => void load(), { immediate: true });
onUnmounted(reset);

// Do not let a delayed response change a different account, collection or dialog.
async function perform<T>(
  request: () => Promise<T>,
  apply: (value: T) => void | Promise<void>,
  message = error,
) {
  if (busy.value) return;
  const current = scope;
  busy.value = true;
  message.value = "";
  try {
    const value = await request();
    if (current === scope) await apply(value);
  } catch (e) {
    if (current === scope && (e as Error).name !== "AbortError")
      message.value = (e as Error).message;
  } finally {
    if (current === scope) busy.value = false;
  }
}
async function edit(existing = false) {
  editMode.value = existing;
  formError.value = "";
  Object.assign(
    form,
    existing && detail.value
      ? {
          name: detail.value.collection.name,
          description: detail.value.collection.description,
        }
      : { name: "", description: "" },
  );
  Object.assign(original, form);
  conflict.value = false;
  await nextTick();
  editor.value?.showModal();
}
function resolveField(field: "name" | "description", keepMine: boolean) {
  if (!detail.value) return;
  original[field] = detail.value.collection[field];
  if (!keepMine) form[field] = original[field];
  if (!changedName.value && !changedDescription.value) formError.value = "";
}
function save() {
  if (changedName.value || changedDescription.value || loading.value) return;
  const updating = editMode.value;
  const current = scope;
  return perform(
    async () => {
      if (!updating)
        return api<Collection>("/me/collections", {
          method: "POST",
          body: JSON.stringify(form),
        });
      try {
        return await api<Collection>(`/me/collections/${id.value}/details`, {
          method: "PUT",
          body: JSON.stringify({
            ...form,
            previousName: original.name,
            previousDescription: original.description,
          }),
        });
      } catch (e) {
        if (current === scope && e instanceof ApiError && e.status === 409) {
          await load();
          if (current !== scope || !detail.value) return;
          if (error.value) throw new Error(error.value);
          conflict.value = true;
          for (const field of ["name", "description"] as const) {
            if (
              form[field].trim() === original[field] ||
              form[field].trim() === detail.value.collection[field]
            )
              resolveField(field, false);
          }
        }
        throw e;
      }
    },
    async (saved) => {
      if (!saved) return;
      editor.value?.close();
      notify(updating ? "片单资料已保存" : "新的片单已创建");
      if (updating && detail.value) detail.value.collection = saved;
      else await router.push(`/collections/${saved.id}`);
    },
    formError,
  );
}
function changeItems(movieId: number, direction?: "up" | "down") {
  const path = `/me/collections/${id.value}/movies/${movieId}`;
  return perform(
    () =>
      direction
        ? api(path + "/move", {
            method: "POST",
            body: JSON.stringify({ direction }),
          })
        : api(path, { method: "DELETE" }),
    async () => {
      if (!direction) drafts.delete(movieId);
      await load();
    },
  );
}
function editNote(item: CollectionItem, event: Event) {
  const id = item.movie.id;
  const text = (event.target as HTMLTextAreaElement).value;
  if (text === item.note) drafts.delete(id);
  else
    drafts.set(id, { original: drafts.get(id)?.original ?? item.note, text });
}
function hasConflict(item: CollectionItem) {
  const draft = drafts.get(item.movie.id);
  return draft && draft.original !== item.note && draft.text !== item.note;
}
function saveNote(item: CollectionItem) {
  const movieId = item.movie.id;
  const draft = drafts.get(movieId);
  if (!draft) return;
  const current = scope;
  return perform(
    async () => {
      try {
        return await api<{ note: string }>(
          `/me/collections/${id.value}/movies/${movieId}`,
          {
            method: "PUT",
            body: JSON.stringify({ note: draft.text, previousNote: item.note }),
          },
        );
      } catch (e) {
        if (e instanceof ApiError && e.status === 409 && current === scope) {
          await load();
          if (current === scope) notify("备注已有更新，草稿已保留");
          return;
        }
        throw e;
      }
    },
    (saved) => {
      if (!saved) return;
      item.note = saved.note;
      drafts.delete(movieId);
      notify("备注已保存");
    },
  );
}
function cover(movie: Movie) {
  return perform(
    () =>
      api<Collection>(`/me/collections/${id.value}/cover`, {
        method: "PUT",
        body: JSON.stringify({ movieId: movie.id }),
      }),
    (saved) => {
      if (detail.value) detail.value.collection = saved;
    },
  );
}
function removeCollection() {
  return perform(
    () => api(`/me/collections/${id.value}`, { method: "DELETE" }),
    async () => {
      notify("自定义片单已删除，想看和评分保留");
      await router.push("/collections");
    },
  );
}
function exportCollection() {
  return perform(
    () => api(`/me/collections/${id.value}/export`),
    (data) => {
      const url = URL.createObjectURL(
        new Blob([JSON.stringify(data, null, 2)], { type: "application/json" }),
      );
      const a = document.createElement("a");
      a.href = url;
      a.download = `cinematch-collection-${id.value}.json`;
      a.click();
      setTimeout(() => URL.revokeObjectURL(url), 1000);
      notify("片单已导出为 JSON");
    },
  );
}
async function findMovies() {
  searching?.abort();
  const request = new AbortController();
  searching = request;
  searchBusy.value = true;
  searchError.value = "";
  try {
    const data = await api<MoviePage>(
      `/movies?${new URLSearchParams({ q: query.value, size: "12" })}`,
      { signal: request.signal },
    );
    if (!request.signal.aborted) results.value = data.items;
  } catch (e) {
    if (!request.signal.aborted) searchError.value = (e as Error).message;
  } finally {
    if (!request.signal.aborted) searchBusy.value = false;
  }
}
async function openSearch() {
  query.value = "";
  selected.value = [];
  results.value = [];
  await nextTick();
  searchDialog.value?.showModal();
  void findMovies();
}
function addMovies() {
  return perform(
    () =>
      api(`/me/collections/${id.value}/movies`, {
        method: "POST",
        body: JSON.stringify({ movieIds: selected.value }),
      }),
    async () => {
      searchDialog.value?.close();
      notify("电影已收进片单");
      await load();
    },
    searchError,
  );
}
</script>
<template>
  <div class="page-container inner-page collections-page">
    <div class="personal-intro">
      <div>
        <p class="eyebrow">CURATED BY YOU</p>
        <h1>{{ detail?.collection.name || "给喜欢，一个名字。" }}</h1>
        <p>
          {{
            detail?.collection.description ||
            "为周末、一个主题，或某种心情，整理属于你的电影。"
          }}
        </p>
      </div>
      <div class="collection-tools">
        <RouterLink
          :to="id ? '/collections' : '/library'"
          class="button secondary"
          >{{ id ? "全部自定义片单" : "想看与看过" }}</RouterLink
        ><button v-if="user && !id" class="button primary" @click="edit()">
          <Icon name="Plus" :size="16" />新建片单
        </button>
      </div>
    </div>
    <div v-if="!ready" class="empty-state">正在打开片单…</div>
    <div v-else-if="!user" class="empty-state">
      <Icon name="Bookmark" :size="40" />
      <h2>把喜欢的电影，编成自己的故事。</h2>
      <button class="button primary" @click="authOpen = true">
        登录并创建片单
      </button>
    </div>
    <template v-else>
      <p v-if="error" class="form-error" role="alert">
        {{ error }} <button class="text-link" @click="load">重试</button>
      </p>
      <div
        v-if="loading && !detail && !shelves.length"
        class="empty-state"
        aria-busy="true"
      >
        正在整理故事…
      </div>
      <template v-if="detail">
        <div class="collection-detail-bar">
          <span class="muted">{{ detail.total }} 部电影 · 私人片单</span>
          <div class="collection-tools">
            <button
              class="button primary compact"
              :disabled="busy || loading"
              @click="openSearch"
            >
              添加电影</button
            ><button
              class="button secondary compact"
              :disabled="busy || loading"
              @click="edit(true)"
            >
              编辑片单</button
            ><button
              class="button secondary compact"
              :disabled="busy || loading"
              @click="exportCollection"
            >
              导出 JSON</button
            ><button
              class="text-link muted"
              :disabled="busy || loading"
              @click="deleting = !deleting"
            >
              删除片单
            </button>
          </div>
        </div>
        <div v-if="deleting" class="undo-note">
          <span>删除这个自定义片单及备注？想看、看过和评分仍保留。</span
          ><button
            class="text-link danger-text"
            :disabled="busy || loading"
            @click="removeCollection"
          >
            确认删除片单</button
          ><button class="text-link" @click="deleting = false">取消</button>
        </div>
        <div v-if="!detail.total && !loading" class="empty-state">
          <Icon name="Film" :size="42" />
          <h2>第一部电影，决定故事的开场。</h2>
          <p>从片库挑选电影，再为它们加上备注和顺序。</p>
          <button class="button primary" @click="openSearch">挑选电影</button>
        </div>
        <div class="collection-movies" :aria-busy="busy || loading">
          <article
            v-for="(item, index) in detail.items"
            :key="item.movie.id"
            class="collection-movie-row"
          >
            <RouterLink :to="`/movie/${item.movie.id}`"
              ><img
                :src="item.movie.posterUrl"
                :alt="`${item.movie.title}海报`"
                loading="lazy"
            /></RouterLink>
            <div class="collection-movie-info">
              <span class="eyebrow"
                >{{ String((page - 1) * 24 + index + 1).padStart(2, "0") }} /
                {{ item.movie.releaseYear }}</span
              ><RouterLink :to="`/movie/${item.movie.id}`"
                ><h2>{{ item.movie.title }}</h2></RouterLink
              >
              <p class="muted small">
                {{ item.movie.director }} · {{ item.movie.runtime }} 分钟
              </p>
              <label :for="`note-${item.movie.id}`" class="sr-only"
                >{{ item.movie.title }}的片单备注</label
              ><textarea
                :id="`note-${item.movie.id}`"
                :value="drafts.get(item.movie.id)?.text ?? item.note"
                @input="editNote(item, $event)"
                maxlength="1000"
                rows="2"
                placeholder="为什么把这部电影放在这里？"
                :disabled="busy || loading"
              />
              <div v-if="hasConflict(item)" class="note-conflict" role="alert">
                <p>这条备注已在其他页面修改。最新内容如下</p>
                <p class="saved-note">{{ item.note || "（空备注）" }}</p>
                <button
                  class="text-link"
                  :disabled="busy || loading"
                  @click="drafts.delete(item.movie.id)"
                >
                  使用最新备注
                </button>
              </div>
              <button
                class="text-link"
                :disabled="busy || loading || !drafts.has(item.movie.id)"
                @click="saveNote(item)"
              >
                {{ hasConflict(item) ? "用我的草稿覆盖" : "保存备注" }}
              </button>
            </div>
            <div class="collection-row-actions">
              <button
                class="icon-button"
                :disabled="busy || loading || (page - 1) * 24 + index === 0"
                :aria-label="`上移《${item.movie.title}》`"
                @click="changeItems(item.movie.id, 'up')"
              >
                <Icon name="ArrowUp" :size="16" /></button
              ><button
                class="icon-button"
                :disabled="
                  busy ||
                  loading ||
                  (page - 1) * 24 + index === detail.total - 1
                "
                :aria-label="`下移《${item.movie.title}》`"
                @click="changeItems(item.movie.id, 'down')"
              >
                <Icon name="ArrowDown" :size="16" /></button
              ><button
                class="text-link"
                :disabled="
                  busy ||
                  loading ||
                  detail.collection.coverMovieId === item.movie.id
                "
                @click="cover(item.movie)"
              >
                {{
                  detail.collection.coverMovieId === item.movie.id
                    ? "当前封面"
                    : "设为封面"
                }}</button
              ><button
                class="text-link muted"
                :disabled="busy || loading"
                :aria-label="`从自定义片单移除《${item.movie.title}》`"
                @click="changeItems(item.movie.id)"
              >
                移出
              </button>
            </div>
          </article>
        </div>
        <div v-if="pages > 1" class="pagination">
          <span>第 {{ page }} / {{ pages }} 页</span
          ><button
            class="button secondary compact"
            :disabled="page === 1 || loading || busy"
            @click="page--"
          >
            上一页</button
          ><button
            class="button secondary compact"
            :disabled="page === pages || loading || busy"
            @click="page++"
          >
            下一页
          </button>
        </div>
      </template>
      <div v-else-if="!id && shelves.length" class="collection-grid">
        <RouterLink
          v-for="shelf in shelves"
          :key="shelf.id"
          :to="`/collections/${shelf.id}`"
          class="collection-card"
          ><img
            :src="shelf.coverUrl"
            :alt="`${shelf.name}封面`"
            loading="lazy" />
          <div>
            <span class="eyebrow">{{ shelf.movieCount }} FILMS · PRIVATE</span>
            <h2>{{ shelf.name }}</h2>
            <p>{{ shelf.description || "属于你的电影章节。" }}</p>
            <span class="text-link"
              >打开片单 <Icon name="ArrowUpRight" :size="16"
            /></span></div
        ></RouterLink>
      </div>
      <div v-else-if="!id && !loading && !error" class="empty-state">
        <Icon name="Bookmark" :size="44" />
        <h2>一个名字，一种电影心情。</h2>
        <p>试试“雨天重看”“科幻之夜”或“今年想看的十部”。</p>
        <button class="button primary" @click="edit()">创建第一张片单</button>
      </div>
    </template>
    <dialog
      ref="editor"
      class="auth-dialog collection-dialog"
      aria-labelledby="collection-editor-title"
      @cancel="busy && $event.preventDefault()"
    >
      <form class="dialog-inner" @submit.prevent="save">
        <p class="eyebrow">YOUR OWN CHAPTER</p>
        <h2 id="collection-editor-title">
          {{ editMode ? "编辑片单" : "新建片单" }}
        </h2>
        <label
          >片单名称<input
            v-model="form.name"
            required
            maxlength="80"
            :disabled="busy || loading" /></label
        ><label
          >片单介绍<textarea
            v-model="form.description"
            maxlength="1000"
            rows="3"
            :disabled="busy || loading"
            placeholder="用几句话，写下这个片单的主题。"
          />
        </label>
        <p v-if="formError" class="form-error" role="alert">{{ formError }}</p>
        <div v-if="changedName && detail" class="note-conflict">
          <p class="saved-note">最新名称为“{{ detail.collection.name }}”</p>
          <div class="editor-actions">
            <button
              type="button"
              class="text-link"
              @click="resolveField('name', false)"
            >
              使用最新名称
            </button>
            <button
              type="button"
              class="text-link"
              @click="resolveField('name', true)"
            >
              保留我的名称
            </button>
          </div>
        </div>
        <div v-if="changedDescription && detail" class="note-conflict">
          <p class="saved-note">
            最新介绍为“{{ detail.collection.description || "（空）" }}”
          </p>
          <div class="editor-actions">
            <button
              type="button"
              class="text-link"
              @click="resolveField('description', false)"
            >
              使用最新介绍
            </button>
            <button
              type="button"
              class="text-link"
              @click="resolveField('description', true)"
            >
              保留我的介绍
            </button>
          </div>
        </div>
        <div class="editor-actions">
          <button
            class="button primary"
            :disabled="
              busy ||
              loading ||
              changedName ||
              changedDescription ||
              !form.name.trim()
            "
          >
            保存片单</button
          ><button
            type="button"
            class="button secondary"
            :disabled="busy || loading"
            @click="editor?.close()"
          >
            取消
          </button>
        </div>
      </form>
    </dialog>
    <dialog
      ref="searchDialog"
      class="auth-dialog collection-search-dialog"
      aria-labelledby="collection-search-title"
    >
      <div class="dialog-inner">
        <h2 id="collection-search-title">为片单挑选电影</h2>
        <form class="collection-search" @submit.prevent="findMovies">
          <label class="search-box"
            ><Icon name="Search" :size="16" /><input
              v-model="query"
              aria-label="搜索要添加的电影"
              maxlength="100"
              placeholder="片名或导演" /></label
          ><button class="button secondary compact" :disabled="searchBusy">
            搜索
          </button>
        </form>
        <p v-if="searchError" class="form-error" role="alert">
          {{ searchError }}
        </p>
        <p v-if="searchBusy" class="muted">正在查找…</p>
        <p v-else-if="!results.length" class="muted">
          没有找到电影，换个关键词试试。
        </p>
        <div class="collection-search-results">
          <label v-for="movie in results" :key="movie.id"
            ><input
              v-model="selected"
              type="checkbox"
              :value="movie.id"
              :disabled="busy || loading"
            /><img :src="movie.posterUrl" :alt="movie.title" /><span
              ><strong>{{ movie.title }}</strong
              ><small
                >{{ movie.releaseYear }} · {{ movie.director }}</small
              ></span
            ></label
          >
        </div>
        <div class="editor-actions">
          <button
            class="button primary"
            :disabled="busy || !selected.length"
            @click="addMovies"
          >
            加入 {{ selected.length }} 部电影</button
          ><button
            class="button secondary"
            :disabled="busy || loading"
            @click="searchDialog?.close()"
          >
            关闭
          </button>
        </div>
      </div>
    </dialog>
  </div>
</template>
