<script setup lang="ts">
import { computed, reactive, ref, watch } from "vue";
import { useHiddenMovies } from "../composables/hiddenMovies";
import { useProfileEditor } from "../composables/profileEditor";
import { useViewingHistory } from "../composables/viewingHistory";
import { MOVIE_GENRES as genres } from "../genres";
import { user, ready, authOpen, loadSession, sessionError } from "../state";
import type { Movie } from "../types";
import Icon from "../components/Icon.vue";
import ReviewEditor from "../components/ReviewEditor.vue";
import ObservationSettings from "../components/ObservationSettings.vue";

const owner = computed(() => user.value?.id);
const editing = ref<Movie | null>(null);
watch(owner, () => (editing.value = null));
const hidden = reactive(useHiddenMovies(owner));
const {
  profile,
  form,
  loading,
  initialized,
  busy,
  error,
  compareFailed,
  conflicts,
  labels,
  blocked,
  load,
  resolve,
  toggle,
  save,
} = useProfileEditor(owner);
const {
  page: reviewPage,
  summary,
  summaryError,
  retrySummary,
  archive,
  archiveError,
  retryArchive,
} = useViewingHistory(owner);
</script>
<template>
  <div class="page-container inner-page profile-page">
    <div class="personal-intro">
      <div>
        <p class="eyebrow">A PORTRAIT IN PICTURES</p>
        <h1>
          你好，<span class="serif-accent"
            >{{ user?.displayName || "影迷" }}。</span
          >
        </h1>
        <p>你喜欢的电影，慢慢拼成你的样子。</p>
      </div>
      <RouterLink v-if="user" to="/library" class="button secondary"
        >整理片单<Icon name="ArrowUpRight" :size="16"
      /></RouterLink>
    </div>
    <div v-if="!ready" class="empty-state" aria-busy="true">
      正在打开你的电影档案…
    </div>
    <div v-else-if="sessionError" class="empty-state" role="alert">
      <p>{{ sessionError }}</p>
      <button class="button secondary" @click="loadSession">重试</button>
    </div>
    <div v-else-if="!user" class="empty-state">
      <Icon name="Film" :size="44" />
      <h2>每个影迷，都有自己的故事。</h2>
      <p>登录后，设置偏好、管理资料和观影记录。</p>
      <button class="button primary" @click="authOpen = true">
        登录 / 注册
      </button>
    </div>
    <template v-else>
      <p v-if="summaryError" class="form-error" role="alert">
        {{ summaryError }}
        <button class="text-link" @click="retrySummary">
          重试加载观影记录
        </button>
      </p>
      <p v-else-if="!summary" role="status">正在读取观影统计…</p>
      <div v-else class="profile-stats">
        <div>
          <span>看过的电影</span
          ><strong>{{ summary.watched }}<small>部</small></strong>
        </div>
        <div>
          <span>等待观看</span
          ><strong>{{ summary.watching }}<small>部</small></strong>
        </div>
        <div>
          <span>记录中的观影时长</span
          ><strong
            >{{ (summary.minutes / 60).toFixed(1) }}<small>小时</small></strong
          >
        </div>
        <div>
          <span>我的平均评分</span
          ><strong
            >{{ summary.average?.toFixed(1) ?? "—" }}<small>/ 5</small></strong
          >
        </div>
      </div>
      <div class="profile-layout">
        <section v-if="!profile" class="profile-panel">
          <h2>我的资料</h2>
          <p v-if="loading" role="status">正在读取个人资料…</p>
          <p v-else-if="error" class="form-error" role="alert">
            {{ error }}
            <button class="text-link" @click="load()">重试读取个人资料</button>
          </p>
        </section>
        <form v-else class="profile-panel profile-form" @submit.prevent="save">
          <p class="eyebrow">THE PERSON BEHIND THE TICKET</p>
          <h2>我的资料</h2>
          <p class="muted small">
            @{{ user.username }} · 加入于 {{ profile.joinedAt.slice(0, 10) }}
          </p>
          <label
            >昵称<input
              v-model="form.displayName"
              maxlength="40"
              required
              :disabled="busy"
              autocomplete="nickname"
          /></label>
          <label
            >个人简介<textarea
              v-model="form.bio"
              rows="3"
              maxlength="280"
              :disabled="busy"
              placeholder="用一句话介绍你的电影口味"
            /></label
          ><span class="muted small">{{ form.bio.length }} / 280</span>
          <fieldset :disabled="busy">
            <legend>
              我偏爱的类型
              <span class="muted small"
                >{{ form.preferredGenres.length }} / 8</span
              >
            </legend>
            <p class="muted small">
              帮助我们准备第一份推荐，以后的评分也会参与调整。
            </p>
            <div class="preference-chips">
              <button
                v-for="genre in genres"
                :key="genre"
                type="button"
                :aria-pressed="form.preferredGenres.includes(genre)"
                :class="{ active: form.preferredGenres.includes(genre) }"
                :disabled="
                  !form.preferredGenres.includes(genre) &&
                  form.preferredGenres.length >= 8
                "
                @click="toggle(genre)"
              >
                {{ genre }}
              </button>
            </div>
          </fieldset>
          <p v-if="loading" role="status">正在核对最新资料…</p>
          <p v-else-if="error" role="alert" class="form-error">
            {{ error }}
            <button
              v-if="compareFailed"
              type="button"
              class="text-link"
              @click="load(true)"
            >
              重试核对资料
            </button>
          </p>
          <div v-if="conflicts.length" class="note-conflict" role="alert">
            <p>个人资料已在其他页面修改。请选择要保留的内容，再次保存。</p>
            <div v-for="field in conflicts" :key="field">
              <p class="saved-note">
                最新{{ labels[field] }}为“{{ profile[field] || "（空）" }}”
              </p>
              <div class="editor-actions">
                <button
                  type="button"
                  class="text-link"
                  @click="resolve(field, false)"
                >
                  使用最新{{ labels[field] }}
                </button>
                <button
                  type="button"
                  class="text-link"
                  @click="resolve(field, true)"
                >
                  保留我的{{ labels[field] }}
                </button>
              </div>
            </div>
          </div>
          <button
            class="button primary"
            :disabled="blocked || loading || !form.displayName.trim()"
          >
            {{ busy ? "保存中…" : "保存个人资料"
            }}<Icon name="Check" :size="16" />
          </button>
        </form>
        <div class="profile-side">
          <section v-if="summary" class="profile-panel taste-panel">
            <p class="eyebrow">YOUR VIEWING DNA</p>
            <h2>最近的你，偏爱这些故事</h2>
            <p class="muted small">
              按看过的电影统计，一部电影可以属于多种类型。
            </p>
            <div v-if="summary.genres.length" class="taste-bars">
              <div
                v-for="{ name: genre, count } in summary.genres"
                :key="genre"
              >
                <div>
                  <span>{{ genre }}</span
                  ><small>{{ count }} 部</small>
                </div>
                <progress
                  :value="count"
                  :max="summary.watched"
                  :aria-label="`${genre}电影占比`"
                />
              </div>
            </div>
            <p v-else class="panel-empty">
              标记几部看过的电影，你的观影画像就会从这里生长。
            </p>
            <RouterLink to="/picks" class="text-link"
              >看看为我推荐的电影<Icon name="ArrowRight" :size="16"
            /></RouterLink>
          </section>
          <section
            class="profile-panel"
            aria-labelledby="hidden-title"
            :aria-busy="hidden.loading"
          >
            <p class="eyebrow">YOU SET THE DIRECTION</p>
            <h2 id="hidden-title">
              不再推荐
              <span v-if="hidden.result" class="muted small"
                >{{ hidden.result.total }} 部</span
              >
            </h2>
            <p class="muted small">
              随时恢复。这个选择只影响推荐，不会删除电影或评分。
            </p>
            <p v-if="hidden.error" class="form-error" role="alert">
              {{ hidden.error }}
              <button class="text-link" @click="hidden.load">
                重新加载不再推荐列表
              </button>
            </p>
            <p v-else-if="hidden.loading" role="status">
              正在读取不再推荐列表…
            </p>
            <template v-else-if="hidden.result">
              <p v-if="!hidden.result.total" class="panel-empty">
                推荐页中可以告诉我们哪些电影不想再看到。
              </p>
              <div
                v-for="movie in hidden.result.items"
                :key="movie.id"
                class="hidden-movie"
              >
                <RouterLink :to="`/movie/${movie.id}`">{{
                  movie.title
                }}</RouterLink>
                <button
                  class="text-link"
                  :disabled="hidden.restoring"
                  :aria-label="`恢复推荐《${movie.title}》`"
                  @click="hidden.restore(movie.id)"
                >
                  恢复
                </button>
              </div>
              <div v-if="hidden.pages > 1" class="hidden-pages">
                <button
                  class="text-link"
                  :disabled="hidden.restoring || hidden.page === 1"
                  @click="hidden.page--"
                >
                  上一页
                </button>
                <span class="muted small"
                  >{{ hidden.page }} / {{ hidden.pages }}</span
                >
                <button
                  class="text-link"
                  :disabled="hidden.restoring || hidden.page === hidden.pages"
                  @click="hidden.page++"
                >
                  下一页
                </button>
              </div>
            </template>
          </section>
        </div>
      </div>
      <ObservationSettings
        v-if="initialized"
        :key="owner"
        :initial-enabled="profile?.recommendationTracking"
      />
      <section class="profile-reviews">
        <div class="section-heading">
          <div>
            <p class="eyebrow">THOUGHTS AFTER THE CREDITS</p>
            <h2>
              我的评分与短评
              <span v-if="archive" class="muted small"
                >{{ archive.total }} 条</span
              >
            </h2>
          </div>
          <RouterLink to="/library" class="text-link"
            >打开片单<Icon name="ArrowUpRight" :size="16"
          /></RouterLink>
        </div>
        <p v-if="archiveError" class="form-error" role="alert">
          {{ archiveError }}
          <button class="text-link" @click="retryArchive">
            重试加载短评列表
          </button>
        </p>
        <p v-else-if="!archive" role="status">正在读取评分与短评…</p>
        <p v-else-if="!archive.total" class="panel-empty">
          电影散场之后，你的感受值得留下。
        </p>
        <div v-if="archive" class="review-notes">
          <article v-for="review in archive.items" :key="review.movie.id">
            <div>
              <RouterLink :to="`/movie/${review.movie.id}`"
                ><h3>
                  {{ review.movie.title }}
                </h3></RouterLink
              ><span class="accent">{{ "★".repeat(review.stars ?? 0) }}</span>
            </div>
            <p>{{ review.body || "这一次，用评分记录心情。" }}</p>
            <button class="text-link" @click="editing = review.movie">
              编辑评分与短评<Icon name="Pencil" :size="14" />
            </button>
          </article>
        </div>
        <div v-if="archive && archive.total > archive.size" class="pagination">
          <span
            >第 {{ reviewPage }} /
            {{ Math.ceil(archive.total / archive.size) }} 页</span
          ><button
            class="button secondary compact"
            :disabled="reviewPage === 1"
            @click="reviewPage--"
          >
            上一页</button
          ><button
            class="button secondary compact"
            :disabled="reviewPage >= Math.ceil(archive.total / archive.size)"
            @click="reviewPage++"
          >
            下一页
          </button>
        </div>
      </section>
    </template>
    <ReviewEditor :movie="editing" @close="editing = null" />
  </div>
</template>
