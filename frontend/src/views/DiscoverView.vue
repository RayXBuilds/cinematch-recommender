<script setup lang="ts">
import { computed, reactive, ref, shallowRef, watch } from "vue";
import { useRoute, useRouter } from "vue-router";
import { api } from "../api";
import type { Movie, MoviePage, CatalogTopic } from "../types";
import {
  libraryUnavailable,
  movieStatus,
  toggleWatchlist,
  notify,
} from "../state";
import MovieCard from "../components/MovieCard.vue";
import Icon from "../components/Icon.vue";
import { MOVIE_GENRES } from "../genres";
const route = useRoute(),
  router = useRouter();
const saving = ref(false);
const genres = ["全部", ...MOVIE_GENRES];
const filterForm = reactive({ yearFrom: "", yearTo: "", maxRuntime: "0" });
watch(
  () => route.query,
  () =>
    Object.assign(filterForm, {
      yearFrom: String(route.query.yearFrom || ""),
      yearTo: String(route.query.yearTo || ""),
      maxRuntime: String(route.query.maxRuntime || "0"),
    }),
  { immediate: true },
);
function applyFilters() {
  void router.push({
    query: {
      ...route.query,
      yearFrom: filterForm.yearFrom || undefined,
      yearTo: filterForm.yearTo || undefined,
      maxRuntime:
        filterForm.maxRuntime === "0" ? undefined : filterForm.maxRuntime,
      page: undefined,
    },
  });
}
function topicQuery(topic: CatalogTopic) {
  return {
    genre: topic.genre || undefined,
    yearFrom: topic.yearFrom || undefined,
    yearTo: topic.yearTo || undefined,
    maxRuntime: topic.maxRuntime || undefined,
  };
}
const genre = computed(() => String(route.query.genre || ""));
const sort = computed(() => String(route.query.sort || "popular"));
const q = computed(() => String(route.query.q || ""));
const page = computed(() => {
  const number = Number(route.query.page);
  return Number.isSafeInteger(number) && number > 0
    ? Math.min(number, 10000)
    : 1;
});
const showHome = computed(
  () =>
    route.path === "/" &&
    !q.value &&
    !genre.value &&
    page.value === 1 &&
    !route.query.yearFrom &&
    !route.query.yearTo &&
    !route.query.maxRuntime,
);

// Each section owns its pending request and retries. Reuse a completed home
// section while browsing this view, but never display old filter results.
function useCatalogRequest<T>(path: () => string | undefined) {
  const data = shallowRef<T>(),
    error = ref(""),
    attempt = ref(0);
  let loaded: string | undefined;
  watch(
    [path, attempt],
    async ([url], _, onCleanup) => {
      if (!url || loaded === url) return;
      loaded = undefined;
      data.value = undefined;
      error.value = "";
      const request = new AbortController();
      const timer = window.setTimeout(() => {
        request.abort();
        error.value = "请求超时，请稍后重试";
      }, 15000);
      onCleanup(() => {
        window.clearTimeout(timer);
        request.abort();
      });
      try {
        const result = await api<T>(url, { signal: request.signal });
        if (request.signal.aborted) return;
        loaded = url;
        data.value = result;
      } catch (e) {
        if (!request.signal.aborted) error.value = (e as Error).message;
      } finally {
        window.clearTimeout(timer);
      }
    },
    { immediate: true },
  );
  return { data, error, retry: () => attempt.value++ };
}
const {
  data,
  error,
  retry: load,
} = useCatalogRequest<MoviePage>(() => {
  if (route.path !== "/") return;
  const params = new URLSearchParams({
    q: q.value,
    genre: genre.value,
    sort: sort.value,
    page: String(page.value),
    size: "12",
    yearFrom: String(route.query.yearFrom || 0),
    yearTo: String(route.query.yearTo || 0),
    maxRuntime: String(route.query.maxRuntime || 0),
  });
  return `/movies?${params}`;
});
const {
  data: picks,
  error: featuredError,
  retry: retryFeatured,
} = useCatalogRequest<Movie[]>(() =>
  showHome.value ? "/movies/featured" : undefined,
);
const featured = computed(() => picks.value?.[0]);
const {
  data: topics,
  error: topicsError,
  retry: retryTopics,
} = useCatalogRequest<CatalogTopic[]>(() =>
  showHome.value ? "/topics" : undefined,
);
const pageCount = computed(() =>
  data.value ? Math.ceil(data.value.total / data.value.size) : 0,
);
const outOfRange = computed(
  () => !!data.value && data.value.page > Math.max(1, pageCount.value),
);
watch(outOfRange, (expired) => {
  if (!expired) return;
  void router.replace({
    query: {
      ...route.query,
      page: pageCount.value > 1 ? String(pageCount.value) : undefined,
    },
    hash: route.hash,
  });
});
const pageItems = computed(() => {
  const total = pageCount.value;
  if (total <= 7) return Array.from({ length: total }, (_, i) => i + 1);
  const current = Math.min(page.value, total);
  if (current <= 4) return [1, 2, 3, 4, 5, "end-gap", total];
  if (current >= total - 3)
    return [1, "start-gap", total - 4, total - 3, total - 2, total - 1, total];
  return [1, "start-gap", current - 1, current, current + 1, "end-gap", total];
});
function filter(key: string, value: string) {
  const query = { ...route.query, [key]: value || undefined };
  if (key !== "page") delete query.page;
  router.push({ query });
}
async function saveHero() {
  if (!featured.value) return;
  saving.value = true;
  try {
    await toggleWatchlist(featured.value.id);
  } catch (e) {
    notify((e as Error).message);
  } finally {
    saving.value = false;
  }
}
</script>
<template>
  <div class="page-container discover-page">
    <div class="page-intro">
      <p class="eyebrow">
        <span class="live-dot"></span> A LITTLE ESCAPE FROM THE EVERYDAY
      </p>
      <span class="intro-note">给生活，留两个小时。</span>
    </div>
    <p v-if="showHome && featuredError" class="undo-note" role="status">
      暂时无法加载本期甄选。
      <button class="text-link" @click="retryFeatured">重试甄选</button>
    </p>
    <section
      v-else-if="showHome && featured"
      class="hero"
      aria-label="本期甄选"
    >
      <img
        class="hero-image"
        :src="featured.backdropUrl"
        :alt="`${featured.title}电影剧照`"
        fetchpriority="high"
      />
      <div class="hero-gradient"></div>
      <div class="hero-content">
        <span class="hero-label"
          ><span></span> 本期甄选 <span class="hero-label-line"></span> EDITOR’S
          PICK</span
        >
        <h1>{{ featured.title }}</h1>
        <div class="hero-movie-line">
          <strong>{{ featured.title }}</strong
          ><span
            >{{ featured.originalTitle }} · {{ featured.releaseYear }}</span
          >
        </div>
        <p class="hero-description">
          {{ featured.synopsis.slice(0, 64)
          }}{{ featured.synopsis.length > 64 ? "…" : "" }}
        </p>
        <div class="hero-buttons">
          <RouterLink :to="`/movie/${featured.id}`" class="button primary"
            >探索这部电影<Icon name="ArrowUpRight" :size="18" /></RouterLink
          ><button
            class="button glass"
            :disabled="saving || libraryUnavailable"
            @click="saveHero"
          >
            <Icon
              :name="movieStatus(featured.id) ? 'Check' : 'Plus'"
              :size="18"
            />{{ movieStatus(featured.id) ? "已在片单" : "加入想看" }}
          </button>
        </div>
      </div>
      <div class="hero-side-caption">
        <span>THE WORLD IS BIGGER<br />THAN YOU THINK.</span
        ><span>{{ "01 — 编辑甄选" }}</span>
      </div>
      <div class="hero-bottom">
        <span
          ><Icon name="Star" :size="14" />{{ featured.rating.toFixed(1) }}<i></i
          >{{ featured.runtime }} 分钟<i></i
          >{{ featured.genres.split(",").join(" / ") }}</span
        ><span class="hero-number">CINEMATCH SELECTS <b>001</b></span>
      </div>
    </section>

    <p v-if="showHome && topicsError" class="undo-note" role="status">
      暂时无法加载电影专题。
      <button class="text-link" @click="retryTopics">重试专题</button>
    </p>
    <section
      v-else-if="showHome && topics?.length"
      class="catalog-topics"
      aria-label="电影专题"
    >
      <RouterLink
        v-for="(topic, index) in topics"
        :key="topic.id"
        :to="{ path: '/', query: topicQuery(topic) }"
        class="catalog-topic"
        ><span class="eyebrow"
          >CINEMATCH CHAPTER {{ String(index + 1).padStart(2, "0") }}</span
        >
        <h2>{{ topic.title }}</h2>
        <p>{{ topic.description }}</p>
        <Icon name="ArrowUpRight" :size="20"
      /></RouterLink>
    </section>
    <section class="catalog-section" aria-label="电影片库">
      <div class="section-heading">
        <div>
          <p class="eyebrow">FIND YOUR NEXT FAVORITE</p>
          <h2>
            {{ q ? `关于「${q}」的电影` : "下一部，看什么？"
            }}<span class="heading-dot" aria-hidden="true">•</span>
          </h2>
        </div>
        <label class="sort-control"
          ><Icon name="SlidersHorizontal" :size="16" /><select
            :value="sort"
            aria-label="电影排序"
            @change="filter('sort', ($event.target as HTMLSelectElement).value)"
          >
            <option value="popular">热门优先</option>
            <option value="rating">评分最高</option>
            <option value="recent">上映最近</option>
          </select></label
        >
      </div>
      <div class="filter-row">
        <div class="genre-tabs" aria-label="电影类型">
          <button
            v-for="g in genres"
            :key="g"
            :class="{ active: genre === (g === '全部' ? '' : g) }"
            :aria-pressed="genre === (g === '全部' ? '' : g)"
            @click="filter('genre', g === '全部' ? '' : g)"
          >
            {{ g }}
          </button>
        </div>
        <span v-if="data" class="catalog-count">{{ data.total }} 部好电影</span>
      </div>
      <form class="catalog-filter-fields" @submit.prevent="applyFilters">
        <label
          >起始年份<input
            v-model="filterForm.yearFrom"
            type="number"
            min="1888"
            max="2100"
            placeholder="不限"
            aria-label="起始年份" /></label
        ><span class="filter-range-mark">—</span
        ><label
          >结束年份<input
            v-model="filterForm.yearTo"
            type="number"
            min="1888"
            max="2100"
            placeholder="不限"
            aria-label="结束年份" /></label
        ><label
          >观影时长<select
            v-model="filterForm.maxRuntime"
            aria-label="片库时长筛选"
          >
            <option value="0">不限时长</option>
            <option value="90">90 分钟以内</option>
            <option value="120">120 分钟以内</option>
            <option value="180">180 分钟以内</option>
          </select></label
        ><button class="button secondary compact">应用筛选</button
        ><RouterLink
          v-if="
            genre ||
            q ||
            route.query.yearFrom ||
            route.query.yearTo ||
            route.query.maxRuntime
          "
          to="/"
          class="text-link muted"
          >清除筛选</RouterLink
        >
      </form>
      <div v-if="error" class="empty-state" role="alert">
        <Icon name="Film" :size="36" />
        <h3>银幕暂时休息一下</h3>
        <p>{{ error }}</p>
        <button class="button secondary" @click="load">重新加载</button>
      </div>
      <div
        v-else-if="!data || outOfRange"
        class="movie-grid"
        aria-label="正在加载电影"
        aria-busy="true"
      >
        <div v-for="i in 6" :key="i" class="skeleton-card">
          <div></div>
          <span></span><small></small>
        </div>
      </div>
      <div v-else-if="!data.items.length" class="empty-state">
        <Icon name="Search" :size="36" />
        <h3>还没找到这部电影</h3>
        <p>试试其他片名、导演，或者换一种类型。</p>
        <RouterLink to="/" class="button secondary">浏览全部电影</RouterLink>
      </div>
      <div v-else class="movie-grid">
        <MovieCard
          v-for="(movie, i) in data.items"
          :key="movie.id"
          :movie="movie"
          :index="i"
        />
      </div>
      <div v-if="pageCount > 1 && !outOfRange" class="pagination">
        <span>每一页，都有新的相遇。</span>
        <div>
          <button
            class="icon-button"
            :disabled="page <= 1"
            aria-label="上一页"
            @click="filter('page', String(page - 1))"
          >
            <Icon name="ChevronLeft" />
          </button>
          <template v-for="p in pageItems" :key="p">
            <button
              v-if="typeof p === 'number'"
              class="page-button"
              :class="{ active: p === page }"
              :aria-label="`第 ${p} 页`"
              :aria-current="p === page ? 'page' : undefined"
              @click="filter('page', String(p))"
            >
              {{ p }}
            </button>
            <span v-else class="page-gap" aria-hidden="true">…</span>
          </template>
          <button
            class="icon-button"
            :disabled="page >= pageCount"
            aria-label="下一页"
            @click="filter('page', String(page + 1))"
          >
            <Icon name="ChevronRight" />
          </button>
        </div>
      </div>
    </section>
    <section v-if="!q && !genre" class="editorial-section">
      <div class="section-heading">
        <div>
          <p class="eyebrow">FOLLOW YOUR MOOD</p>
          <h2>换一种心情，打开电影。</h2>
        </div>
        <span class="muted small">今晚，想去哪里？</span>
      </div>
      <div class="mood-grid">
        <RouterLink
          :to="{ path: '/', query: { genre: '科幻' } }"
          class="mood-card cosmic"
          ><img
            src="/images/interstellar-backdrop.jpg"
            alt="遥远的星球"
            loading="lazy" />
          <div>
            <span class="eyebrow">BEYOND THE ORDINARY</span>
            <h3>暂时离开地球</h3>
            <p>把日常调成飞行模式。</p>
          </div>
          <Icon name="ArrowUpRight" :size="28" /></RouterLink
        ><RouterLink
          :to="{ path: '/', query: { genre: '爱情' } }"
          class="mood-card romantic"
          ><div class="mood-art">
            <img src="/images/poster-4.jpg" alt="爱乐之城" loading="lazy" /><img
              src="/images/poster-14.jpg"
              alt="天使爱美丽"
              loading="lazy"
            />
          </div>
          <div>
            <span class="eyebrow">A SOFTER KIND OF EVENING</span>
            <h3>给心情放个假</h3>
            <p>在别人的故事里，遇见温柔。</p>
          </div>
          <Icon name="ArrowUpRight" :size="28"
        /></RouterLink>
      </div>
    </section>
  </div>
</template>
