<script setup lang="ts">
import { computed, ref, watch } from "vue";
import { api } from "../api";
import type { RecommendationMetrics } from "../types";
type Group = RecommendationMetrics["groups"][number];
const days = ref(30),
  experiment = ref(""),
  attempt = ref(0),
  data = ref<RecommendationMetrics>(),
  error = ref("");
watch(
  [days, attempt],
  async ([period], _, onCleanup) => {
    const request = new AbortController();
    onCleanup(() => request.abort());
    data.value = undefined;
    error.value = "";
    try {
      const result = await api<RecommendationMetrics>(
        `/admin/recommendation-metrics?days=${period}`,
        { signal: request.signal },
      );
      if (!request.signal.aborted) data.value = result;
    } catch (e) {
      if (!request.signal.aborted && (e as Error).name !== "AbortError")
        error.value = (e as Error).message;
    }
  },
  { immediate: true },
);
const experimentIds = computed(() => {
  const ids = new Set<string>();
  for (const group of data.value?.groups ?? [])
    if (group.experimentId) ids.add(group.experimentId);
  // Keep the chosen filter even when the new window has no matching records.
  if (experiment.value) ids.add(experiment.value);
  return [...ids].sort();
});
const sections = computed(() => {
  const batches = new Map<string, Group[]>();
  for (const group of data.value?.groups ?? []) {
    const { experimentId, version, mode, segment } = group;
    if (experiment.value && experiment.value !== experimentId) continue;
    const key = JSON.stringify([experimentId, version, mode, segment]);
    const rows = batches.get(key) ?? [];
    if (group.experimentArm === "control") rows.unshift(group);
    else rows.push(group);
    batches.set(key, rows);
  }
  return Array.from(batches, ([key, rows]) => ({
    key,
    rows,
    id: rows[0].experimentId,
    confidence: rows[0].version.startsWith("als-confidence-ab:"),
  }));
});
const difference = (rows: Group[], confidence: boolean) => {
  const metric = confidence ? "saveRate" : "tailShare";
  const baseline = rows.find((g) => g.experimentArm === "control")?.[metric];
  const treatment = rows.find((g) => g.experimentArm === "treatment")?.[metric];
  if (baseline == null || treatment == null)
    return confidence
      ? "待观察，两组均有曝光后可比较收藏率"
      : "两组均有曝光后可比较长尾占比";
  const points = Math.round((treatment - baseline) * 1000) / 10;
  const label = confidence ? "收藏率差" : "长尾曝光占比差";
  return `${label} ${points > 0 ? "+" : ""}${points.toFixed(1)} 个百分点`;
};
const percent = (value?: number | null) =>
  value == null ? "—" : `${(value * 100).toFixed(1)}%`;
const segment = (value: string) =>
  ({ new: "无评分", sparse: "1–19 条评分", active: "20 条及以上评分" })[
    value
  ] || value;
</script>
<template>
  <section
    class="metrics-panel observation-panel"
    aria-labelledby="observation-title"
  >
    <div class="section-heading">
      <div>
        <p class="eyebrow">LEARN FROM REAL CHOICES</p>
        <h2 id="observation-title">推荐效果观察</h2>
      </div>
      <div class="observation-filters">
        <label
          >观察窗口<select v-model.number="days" aria-label="推荐观察天数">
            <option :value="7">最近 7 天</option>
            <option :value="30">最近 30 天</option>
            <option :value="90">最近 90 天</option>
          </select></label
        >
        <label v-if="experimentIds.length"
          >实验编号
          <select v-model="experiment" aria-label="实验编号">
            <option value="">全部分组</option>
            <option v-for="id in experimentIds" :key="id" :value="id">
              {{ id }}
            </option>
          </select>
        </label>
      </div>
    </div>
    <p class="muted">
      按算法版本、推荐模式与请求时的评分历史分组。实际曝光要求卡片至少一半进入视口并停留
      0.5 秒。点击或在推荐卡片上选择“不再推荐”也会计入曝光。
    </p>
    <p v-if="error" class="form-error" role="alert">
      {{ error }} <button class="text-link" @click="attempt++">重试</button>
    </p>
    <div v-else-if="!data" class="empty-state" role="status">正在整理记录…</div>
    <div
      v-else-if="experiment && !sections.length"
      class="empty-state"
      role="status"
    >
      <p>所选实验在当前窗口没有记录。</p>
      <button class="text-link" @click="experiment = ''">查看全部分组</button>
    </div>
    <div v-else-if="!data.groups.length" class="empty-state">
      <h3>还没有可观察的推荐记录。</h3>
      <p>真实使用后会逐步积累数据，这里不会填入演示转化率。</p>
    </div>
    <div v-else class="table-scroll">
      <table aria-label="推荐互动与评分">
        <thead>
          <tr>
            <th>版本 / 模式</th>
            <th>评分历史</th>
            <th>用户 / 请求</th>
            <th>返回 / 曝光</th>
            <th v-if="experimentIds.length">长尾曝光</th>
            <th>点击</th>
            <th>收藏</th>
            <th>隐藏</th>
            <th>评分</th>
            <th>高分 / 低分</th>
          </tr>
        </thead>
        <tbody v-for="section in sections" :key="section.key">
          <tr v-if="section.id" class="experiment-heading">
            <th scope="rowgroup" colspan="10">
              <strong
                >{{ section.confidence ? "样本加权实验" : "实验" }}
                {{ section.id }}</strong
              >
              {{ difference(section.rows, section.confidence) }}
            </th>
          </tr>
          <tr
            v-for="group in section.rows"
            :key="group.experimentArm ?? 'regular'"
          >
            <td>
              <strong v-if="group.experimentArm">{{
                group.experimentArm === "control" ? "对照组" : "实验组"
              }}</strong>
              <strong v-else-if="experimentIds.length">常规推荐</strong>
              {{ group.version
              }}<small>{{
                group.mode === "explore" ? "探索发现" : "默认精选"
              }}</small>
            </td>
            <td data-label="评分历史">{{ segment(group.segment) }}</td>
            <td data-label="用户 / 请求">
              {{ group.users }} / {{ group.requests }}
            </td>
            <td data-label="返回 / 曝光">
              {{ group.served }} / {{ group.exposed }}
              <small v-if="group.distinctExposed != null"
                >覆盖 {{ group.distinctExposed }} 部</small
              >
            </td>
            <td v-if="experimentIds.length" data-label="长尾曝光">
              {{ group.tailExposed ?? "—" }}
              <small v-if="section.id">{{ percent(group.tailShare) }}</small>
            </td>
            <td data-label="点击">
              {{ group.clicked }}<small>{{ percent(group.clickRate) }}</small>
            </td>
            <td data-label="收藏">
              {{ group.saved }}<small>{{ percent(group.saveRate) }}</small>
            </td>
            <td data-label="隐藏">
              {{ group.dismissed ?? "—"
              }}<small>{{ percent(group.dismissRate) }}</small>
            </td>
            <td data-label="评分">
              {{ group.rated }}<small>{{ percent(group.ratingRate) }}</small>
            </td>
            <td data-label="高分 / 低分">
              {{ group.highlyRated }} / {{ group.lowRated ?? "—" }}
              <small>高分占比 {{ percent(group.highRatingShare) }}</small>
            </td>
          </tr>
        </tbody>
      </table>
    </div>
    <p
      v-if="data && experimentIds.length && sections.length"
      class="muted metrics-note"
    >
      长尾电影的参考分至少为 7 分，评分人数至少 20
      人，且低于推荐时按评分人数排名前约 20% 的候选电影。
      长尾曝光占比按本组曝光数计算。样本加权实验比较收藏率，长尾实验比较长尾曝光占比。
      同一实验、版本、模式和评分历史下，差值为实验组减去对照组，单位为百分点。
    </p>
    <p class="muted small metrics-note">
      点击率、收藏率、隐藏率和评分率均以曝光数为分母。高分占比以评分数为分母，4–5
      星为高分，1–2 星为低分。分母为零时显示“—”。
      同一次推荐中的同一部电影只计一次。覆盖数按每组实际曝光的电影去重。收藏与评分归到最近
      7
      天内最后一次已看到的推荐。隐藏归到操作所在的推荐卡片，撤销后仍保留当时的记录。
      仅统计开启观察的登录用户，最多保留每人最近 200 次请求及 90
      天记录。这是行为观察，不能据此推断推荐准确率。
    </p>
  </section>
</template>
