<script setup lang="ts">
import { computed, ref, watch, onUnmounted } from "vue";
import { useRoute, useRouter } from "vue-router";
import { api } from "../api";
import {
  user,
  ready,
  library,
  libraryError,
  libraryLoading,
  libraryRevision,
  authOpen,
  notify,
} from "../state";
import type { Pick, RecommendationPage } from "../types";
import { MOVIE_GENRES } from "../genres";
import Icon from "../components/Icon.vue";
import RecommendationLab from "../components/RecommendationLab.vue";
import MovieCard from "../components/MovieCard.vue";
const route = useRoute(),
  router = useRouter();
const mode = computed(() =>
  route.query.mode === "explore" ? "explore" : "balanced",
);
const selectedGenres = computed(() =>
  [
    ...new Set(
      String(route.query.genres || "")
        .split(",")
        .filter((g) => MOVIE_GENRES.includes(g)),
    ),
  ].slice(0, 3),
);
const extraGenres = computed(() =>
  selectedGenres.value.filter((g) => !MOVIE_GENRES.slice(0, 8).includes(g)),
);
const maxRuntime = computed(() =>
  [90, 120, 180].includes(Number(route.query.maxRuntime))
    ? Number(route.query.maxRuntime)
    : 0,
);
const genreFilter = computed(() => selectedGenres.value.join(","));
const filters = computed(() => ({
  mode: mode.value,
  genres: genreFilter.value,
  maxRuntime: String(maxRuntime.value),
}));
const maxSeen = 120;
const feedbackRevision = ref(0);
const batches = ref<RecommendationPage[]>([]),
  batch = ref(0),
  error = ref(""),
  loading = ref(false),
  exhausted = ref(false),
  expanded = ref(false),
  pendingFeedback = ref<number>(),
  undo = ref<{ pick: Pick; batch: number }>();
const current = computed(() => batches.value[batch.value]);
const picks = computed(() => current.value?.picks ?? []);
const seen = computed(() => [
  ...new Set(
    batches.value.flatMap((group) => group.picks.map((p) => p.movie.id)),
  ),
]);
const preferenceIds = computed(
  () =>
    new Set([
      ...library.entries.map((e) => e.movieId),
      ...library.reviews.map((r) => r.movieId),
    ]),
);
const preferenceCount = computed(() => preferenceIds.value.size);
const canNext = computed(
  () =>
    !loading.value &&
    (batch.value < batches.value.length - 1 ||
      (!exhausted.value && seen.value.length < maxSeen)),
);
let controller: AbortController | undefined;
let statusRevision = libraryRevision.value;
function refresh(index: number) {
  // Keep the cards and request IDs from earlier groups. A starter rating
  // may have made a movie from one of those groups ineligible.
  batches.value = batches.value
    .slice(0, index)
    .map((group) => ({
      ...group,
      picks: group.picks.filter((p) => !preferenceIds.value.has(p.movie.id)),
    }))
    .filter((group) => group.picks.length);
  // Reserve the current position so retries and immediate undo keep the same prefix.
  batch.value = batches.value.length;
  exhausted.value = false;
  void load();
}
async function load() {
  controller?.abort();
  loading.value = true;
  error.value = "";
  // Login updates identity first, then the library. Clear old data immediately and fetch once.
  if (!ready.value || libraryLoading.value) return;
  const request = new AbortController();
  const revision = libraryRevision.value;
  controller = request;
  try {
    const params = new URLSearchParams({
      ...filters.value,
      exclude: seen.value.join(","),
    });
    const result = await api<RecommendationPage>(
      `/recommendations/page?${params}`,
      {
        signal: request.signal,
      },
    );
    if (request.signal.aborted) return;
    // A library change updates the fingerprint even if the new group is empty.
    // Ordinary pagination keeps each group's original model snapshot.
    if (revision !== statusRevision) {
      for (const group of batches.value) group.status = result.status;
      statusRevision = revision;
    }
    // Keep an empty first page for its fingerprint. If a later group emptied
    // after feedback, fall back to the last available group.
    if (result.picks.length || !batches.value.length) {
      batches.value.push({
        ...result,
        picks: result.picks.slice(0, maxSeen - seen.value.length),
      });
    }
    batch.value = batches.value.length - 1;
    exhausted.value = !result.picks.length;
  } catch (e) {
    if (!request.signal.aborted) error.value = (e as Error).message;
  } finally {
    if (!request.signal.aborted) loading.value = false;
  }
}
function next() {
  if (batch.value < batches.value.length - 1) batch.value++;
  else if (canNext.value) void load();
}
function filter(key: string, value: string) {
  void router.replace({ query: { ...route.query, [key]: value || undefined } });
}
function toggleGenre(genre: string) {
  const value = selectedGenres.value.includes(genre)
    ? selectedGenres.value.filter((g) => g !== genre)
    : [...selectedGenres.value, genre].slice(0, 3);
  filter("genres", value.join(","));
}
function clearFilters() {
  void router.replace({
    query: { mode: mode.value === "explore" ? "explore" : undefined },
  });
}
let feedback: AbortController | undefined;
function clearFeedback() {
  feedback?.abort();
  feedback = undefined;
  pendingFeedback.value = undefined;
  undo.value = undefined;
}
async function changeFeedback(pick: Pick, method: "PUT" | "DELETE") {
  const owner = user.value?.id;
  if (!owner || feedback) return;
  const request = new AbortController();
  feedback = request;
  pendingFeedback.value = pick.movie.id;
  // Capture the target before awaiting the write. The pending read after a hide
  // can still resolve to an empty group and move the cursor back during undo.
  let index = batch.value;
  if (
    method === "DELETE" &&
    exhausted.value &&
    undo.value?.batch === index + 1 &&
    batches.value.length === index + 1
  )
    index++;
  // Only the original card can identify which recommendation prompted a dismissal.
  const query =
    method === "PUT" && pick.requestId
      ? "?" + new URLSearchParams({ requestId: pick.requestId })
      : "";
  try {
    await api(`/me/feedback/${pick.movie.id}${query}`, {
      method,
      signal: request.signal,
    });
    if (request.signal.aborted || owner !== user.value?.id) return;
    if (method === "PUT") {
      undo.value = { pick, batch: index };
    } else {
      undo.value = undefined;
      notify("已撤销隐藏");
    }
    feedbackRevision.value++;
    refresh(index);
  } catch (e) {
    if (!request.signal.aborted && (e as Error).name !== "AbortError")
      notify((e as Error).message);
  } finally {
    if (feedback === request) {
      feedback = undefined;
      pendingFeedback.value = undefined;
    }
  }
}
watch(
  [
    () => user.value?.id,
    filters,
    ready,
    libraryLoading,
    () => user.value && libraryRevision.value,
  ],
  ([owner, params], [previousOwner, previousParams]) => {
    const reset = owner !== previousOwner || params !== previousParams;
    if (reset) clearFeedback();
    refresh(reset || libraryError.value ? 0 : batch.value);
  },
  { immediate: true },
);
onUnmounted(() => {
  controller?.abort();
  clearFeedback();
});
</script>
<template>
  <div class="page-container inner-page picks-page">
    <RecommendationLab
      :status="current?.status"
      :feedback-revision="feedbackRevision"
    />
    <section class="recommendation-controls" aria-label="本次推荐设置">
      <div class="recommendation-control-top">
        <div>
          <p class="eyebrow">SET THE MOOD</p>
          <h2>
            {{
              preferenceCount
                ? "今晚，想看一点什么？"
                : "先选口味，找到第一部好电影。"
            }}
          </h2>
        </div>
        <div class="recommendation-modes" role="group" aria-label="推荐模式">
          <button
            :aria-pressed="mode === 'balanced'"
            :class="{ active: mode === 'balanced' }"
            @click="filter('mode', '')"
          >
            为你精选</button
          ><button
            :aria-pressed="mode === 'explore'"
            :class="{ active: mode === 'explore' }"
            @click="filter('mode', 'explore')"
          >
            <Icon name="Sparkles" :size="14" />探索发现
          </button>
        </div>
      </div>
      <p class="control-description">
        {{
          mode === "explore"
            ? "为相对小众的好电影多留几个位置，试试平时不会点开的故事。"
            : "结合你的口味与电影口碑，优先推荐更合拍的故事。"
        }}
      </p>
      <div class="mood-genre-chips" role="group" aria-label="本次想看的类型">
        <button
          :aria-pressed="!selectedGenres.length"
          :class="{ active: !selectedGenres.length }"
          @click="filter('genres', '')"
        >
          不限类型</button
        ><button
          v-for="genre in expanded ? MOVIE_GENRES : MOVIE_GENRES.slice(0, 8)"
          :key="genre"
          :aria-pressed="selectedGenres.includes(genre)"
          :class="{ active: selectedGenres.includes(genre) }"
          :disabled="
            !selectedGenres.includes(genre) && selectedGenres.length >= 3
          "
          @click="toggleGenre(genre)"
        >
          {{ genre }}</button
        ><button
          class="more-genres"
          :aria-expanded="expanded"
          @click="expanded = !expanded"
        >
          {{ expanded ? "收起" : "更多类型" }}
        </button>
      </div>
      <div v-if="!expanded && extraGenres.length" class="selected-extra">
        <button
          v-for="genre in extraGenres"
          :key="genre"
          @click="toggleGenre(genre)"
        >
          {{ genre }} ×
        </button>
      </div>
      <div class="recommendation-control-bottom">
        <span>最多选 3 种 · 只影响本次推荐</span
        ><label
          >留给电影的时间<select
            :value="maxRuntime"
            aria-label="电影时长"
            @change="
              filter('maxRuntime', ($event.target as HTMLSelectElement).value)
            "
          >
            <option value="0">时间不限</option>
            <option value="90">90 分钟以内</option>
            <option value="120">2 小时以内</option>
            <option value="180">3 小时以内</option>
          </select></label
        >
      </div>
    </section>
    <div class="recommendation-context">
      <p v-if="user && preferenceCount">
        从你的
        {{ preferenceCount }}
        部观影选择中寻找共鸣，已收藏、评分和隐藏的电影不会重复出现。
      </p>
      <p v-else-if="user">
        评分和收藏会让推荐逐渐了解你，也可以先设置长期偏好。
      </p>
      <p v-else>现在就能按口味找电影。登录后，评分与片单会帮助我们更了解你。</p>
      <RouterLink v-if="user" to="/profile" class="text-link"
        >调整长期偏好<Icon name="ArrowUpRight" :size="15" /></RouterLink
      ><button v-else class="text-link" @click="authOpen = true">
        登录记录口味<Icon name="ArrowUpRight" :size="15" />
      </button>
    </div>
    <div class="section-heading recommendation-results-heading">
      <div>
        <p class="eyebrow">
          {{
            mode === "explore"
              ? "A LITTLE OFF THE BEATEN PATH"
              : "SELECTED FOR THIS MOMENT"
          }}
        </p>
        <h2>
          {{
            mode === "explore" ? "在熟悉之外，遇见喜欢。" : "为此刻的你，挑选。"
          }}
        </h2>
      </div>
      <span class="muted small"
        >{{ picks.length }} 部电影<span v-if="picks.length">
          · 第 {{ batch + 1 }} 组</span
        ></span
      >
    </div>
    <div v-if="error" class="recommendation-error" role="alert">
      <p>{{ error }}</p>
      <button class="text-link" @click="load()">重试</button>
    </div>
    <div
      v-if="(!ready || loading) && !picks.length"
      class="movie-grid"
      aria-busy="true"
    >
      <div v-for="i in 6" :key="i" class="skeleton-card">
        <div />
        <span />
      </div>
    </div>
    <div v-else-if="!picks.length && !error" class="empty-state">
      <Icon name="Search" :size="38" />
      <h2>这次的条件，还没遇到合适的电影。</h2>
      <p>放宽类型或时长，再找找。已看过的电影仍保留在片单里。</p>
      <button
        v-if="selectedGenres.length || maxRuntime"
        class="button primary"
        @click="clearFilters"
      >
        放宽筛选条件</button
      ><RouterLink v-else to="/library" class="button secondary"
        >打开我的片单</RouterLink
      >
    </div>
    <div v-else-if="picks.length" class="movie-grid" :aria-busy="loading">
      <div v-for="(pick, i) in picks" :key="pick.movie.id">
        <MovieCard
          :movie="pick.movie"
          :reason="pick.reason"
          :index="i"
          :pick="pick"
        />
        <div class="pick-footnote">
          <span
            v-if="pick.modelApplied"
            class="model-pick-badge"
            title="这部电影的排序结合了协同模型对你历史评分的计算"
            >协同发现</span
          >
          <span v-if="pick.exploration" class="exploration-badge"
            ><Icon name="Sparkles" :size="11" />探索发现</span
          ><button
            v-if="user"
            class="dismiss-pick"
            :disabled="pendingFeedback !== undefined || loading"
            :aria-label="`不再推荐《${pick.movie.title}》`"
            @click="changeFeedback(pick, 'PUT')"
          >
            {{ pendingFeedback === pick.movie.id ? "正在调整…" : "不再推荐" }}
          </button>
        </div>
      </div>
    </div>
    <div v-if="picks.length" class="recommendation-pagination">
      <p role="status">
        {{
          loading
            ? "正在寻找下一组电影…"
            : exhausted
              ? "符合条件的推荐已经看完，可以放宽筛选或重新开始。"
              : seen.length >= maxSeen
                ? `已发现 ${maxSeen} 部电影，调整条件或重新开始看看。`
                : "下一组会避开本次已经展示过的电影。"
        }}
      </p>
      <div>
        <button
          class="button secondary"
          :disabled="loading || pendingFeedback !== undefined || batch === 0"
          @click="
            batch--;
            error = '';
          "
        >
          <Icon name="ChevronLeft" :size="16" />上一组</button
        ><button
          class="button primary"
          :disabled="!canNext || pendingFeedback !== undefined"
          @click="next"
        >
          {{ loading ? "挑选中…" : "换一组"
          }}<Icon name="ArrowRight" :size="16" /></button
        ><button
          v-if="exhausted || seen.length >= maxSeen"
          class="text-link"
          :disabled="loading || pendingFeedback !== undefined"
          @click="refresh(0)"
        >
          重新开始
        </button>
      </div>
    </div>
    <div v-if="undo" class="undo-note recommendation-undo" role="status">
      <span>已隐藏《{{ undo.pick.movie.title }}》</span>
      <button
        class="text-link"
        :disabled="pendingFeedback !== undefined"
        @click="changeFeedback(undo.pick, 'DELETE')"
      >
        {{ pendingFeedback === undo.pick.movie.id ? "恢复中…" : "撤销隐藏" }}
      </button>
      <button
        class="icon-button"
        aria-label="关闭隐藏提示"
        :disabled="pendingFeedback !== undefined"
        @click="undo = undefined"
      >
        <Icon name="X" :size="15" />
      </button>
    </div>
  </div>
</template>
