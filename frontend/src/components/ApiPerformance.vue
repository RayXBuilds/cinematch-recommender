<script setup lang="ts">
import { computed, onMounted, onUnmounted, ref } from "vue";
import { api } from "../api";
import Icon from "./Icon.vue";

type Signal = {
  method: string;
  path: string;
  requests: number;
  serverErrors: number;
  slowRequests: number;
  state: "LOW_SAMPLE" | "OK" | "ERRORS" | "SLOW" | "ERRORS_AND_SLOW";
};
const alerts = {
  ERRORS: "服务端错误率偏高",
  SLOW: "慢请求占比偏高",
  ERRORS_AND_SLOW: "服务端错误率和慢请求占比偏高",
};
type Timing = {
  count: number;
  avgMs: number;
  p95Ms: number;
  maxMs: number;
};
type Snapshot = {
  startedAt: string;
  database?: {
    pool?: {
      active: number;
      idle: number;
      maximum: number;
      waiting: number;
    } | null;
    tracking: boolean;
    timeouts: number;
    rollbacks: number;
    acquisition: Timing;
    usage: Timing;
    transactions: Timing;
  };
  observationWrites?: {
    perAccount: number;
    limitMs: number;
    waiting: number;
    immediate: number;
    timeouts: number;
    interruptions: number;
    waits: Timing;
  };
  recent?: {
    seconds: number;
    thresholds: {
      minRequests: number;
      errorPercent: number;
      slowMs: number;
      slowPercent: number;
    };
    routes: Signal[];
  };
  routes: {
    method: string;
    path: string;
    requests: number;
    failures: number;
    avgMs: number;
    p95Ms: number;
    maxMs: number;
  }[];
};
const snapshot = ref<Snapshot>(),
  refreshed = ref(""),
  error = ref(""),
  loading = ref(false),
  query = ref(""),
  failuresOnly = ref(false);
const writes = computed(() => snapshot.value?.observationWrites);
const database = computed(() => snapshot.value?.database);
const timings = computed(() => {
  const db = database.value;
  if (!db) return [];
  const rows = [{ label: "事务耗时", ...db.transactions }];
  if (db.tracking) {
    rows.unshift(
      { label: "获取连接", ...db.acquisition },
      { label: "连接占用", ...db.usage },
    );
  }
  return rows;
});
const routes = computed(() => {
  const term = query.value.trim().toLowerCase();
  return snapshot.value?.routes.filter(
    (r) =>
      (!failuresOnly.value || r.failures > 0) &&
      `${r.method} ${r.path}`.toLowerCase().includes(term),
  );
});
const totals = computed(() => {
  let requests = 0,
    failures = 0;
  for (const row of snapshot.value?.routes ?? []) {
    requests += row.requests;
    failures += row.failures;
  }
  return { requests, failures };
});
const recent = computed(() => {
  const window = snapshot.value?.recent;
  if (!window) return;
  let requests = 0,
    errors = 0,
    slow = 0,
    eligible = 0;
  const warnings = [];
  for (const route of window.routes) {
    requests += route.requests;
    errors += route.serverErrors;
    slow += route.slowRequests;
    if (route.state === "LOW_SAMPLE") continue;
    eligible++;
    if (route.state !== "OK") {
      warnings.push({ ...route, label: alerts[route.state] });
    }
  }
  return {
    minutes: window.seconds / 60,
    rules: window.thresholds,
    requests,
    errors,
    slow,
    eligible,
    warnings,
  };
});
const controller = new AbortController();
async function load() {
  if (loading.value) return;
  loading.value = true;
  error.value = "";
  try {
    snapshot.value = await api<Snapshot>("/admin/performance", {
      signal: controller.signal,
      cache: "no-store",
    });
    refreshed.value = new Date().toLocaleTimeString("zh-CN");
  } catch (e) {
    if ((e as Error).name !== "AbortError") error.value = (e as Error).message;
  } finally {
    loading.value = false;
  }
}
onMounted(load);
onUnmounted(() => controller.abort());
</script>
<template>
  <section
    class="metrics-panel performance-panel"
    aria-labelledby="performance-title"
    :aria-busy="loading"
  >
    <div class="section-heading">
      <div>
        <p class="eyebrow">API PERFORMANCE</p>
        <h2 id="performance-title">接口性能</h2>
      </div>
      <button class="button secondary" :disabled="loading" @click="load">
        {{ loading ? "刷新中…" : error ? "重试" : "刷新统计" }}
      </button>
    </div>
    <p v-if="error" class="form-error" role="alert">
      {{ error }} <span v-if="snapshot">当前显示上次刷新结果。</span>
    </p>
    <div v-if="loading && !snapshot" class="empty-state">正在读取接口统计…</div>
    <template v-if="snapshot">
      <section
        v-if="recent"
        class="performance-recent"
        :class="{ warning: recent.warnings.length }"
        aria-label="近期接口告警"
      >
        <h3>
          近 {{ recent.minutes }} 分钟
          <span v-if="recent.warnings.length" class="failed"
            >{{ recent.warnings.length }} 个接口告警</span
          >
          <span v-else-if="recent.eligible">暂无告警</span>
          <span v-else>样本不足</span>
        </h3>
        <p>
          {{ recent.requests.toLocaleString() }} 次请求 ·
          {{ recent.errors.toLocaleString() }} 次服务端错误 ·
          {{ recent.slow.toLocaleString() }} 次慢请求
        </p>
        <ul v-if="recent.warnings.length">
          <li v-for="row in recent.warnings" :key="`${row.method} ${row.path}`">
            <code>{{ row.method }} {{ row.path }}</code>
            <strong class="failed">{{ row.label }}</strong>
            <span
              >{{ row.requests }} 次请求中，服务端错误
              {{ row.serverErrors }} 次，慢请求 {{ row.slowRequests }} 次</span
            >
          </li>
        </ul>
        <p class="muted">
          每个接口至少收到
          {{ recent.rules.minRequests }} 次请求才参与评估，当前有
          {{ recent.eligible }} 个接口达标。 5xx 或未处理异常占比达到
          {{ recent.rules.errorPercent }}%，或耗时至少
          {{ recent.rules.slowMs }} ms 的请求占比达到
          {{ recent.rules.slowPercent }}% 时触发告警。
        </p>
      </section>
      <section
        v-if="database"
        class="performance-recent"
        aria-label="数据库性能"
      >
        <h3>
          数据库性能
          <span v-if="database.pool" :class="{ failed: database.pool.waiting }">
            使用中 {{ database.pool.active }} / {{ database.pool.maximum }} ·
            空闲 {{ database.pool.idle }} · 当前等待 {{ database.pool.waiting }}
          </span>
        </h3>
        <p>
          <span v-if="database.tracking" :class="{ failed: database.timeouts }">
            获取连接超时 {{ database.timeouts.toLocaleString() }} 次
          </span>
          <span v-else>未启用连接计时</span>
          · 事务回滚 {{ database.rollbacks.toLocaleString() }} 次
        </p>
        <ul>
          <li v-for="row in timings" :key="row.label">
            <strong>{{ row.label }}</strong>
            <template v-if="row.count">
              <span>{{ row.count.toLocaleString() }} 次</span>
              <span>平均 {{ row.avgMs }} ms</span>
              <span>P95 上界 {{ row.p95Ms }} ms</span>
              <span>最大 {{ row.maxMs }} ms</span>
            </template>
            <span v-else class="muted">暂无样本</span>
          </li>
        </ul>
        <p class="muted">
          当前实例累计，包含 JDBC
          会话和后台任务。获取连接计入超时等待，连接占用按整毫秒记录。事务从开启成功计至完成。
        </p>
      </section>
      <section
        v-if="writes"
        class="performance-recent"
        aria-label="推荐观察写入"
      >
        <h3>
          推荐观察写入
          <span
            >每账号 {{ writes.perAccount }} 个名额 · 当前排队
            {{ writes.waiting }}</span
          >
        </h3>
        <p>
          直接放行 {{ writes.immediate.toLocaleString() }} 次 · 排队
          {{ writes.waits.count.toLocaleString() }} 次 ·
          <span :class="{ failed: writes.timeouts }"
            >超时转交数据库 {{ writes.timeouts.toLocaleString() }} 次</span
          >
          · 中断 {{ writes.interruptions.toLocaleString() }} 次
        </p>
        <p v-if="writes.waits.count">
          排队平均 {{ writes.waits.avgMs }} ms · P95 上界
          {{ writes.waits.p95Ms }} ms · 最大 {{ writes.waits.maxMs }} ms
        </p>
        <p class="muted">
          仅统计当前实例在申请数据库连接前的等待。排队超过
          {{ writes.limitMs }} ms
          后仍尝试写入。排队耗时包含超时，不含直接放行和中断。
        </p>
      </section>
      <p class="muted metrics-note" role="status">
        当前进程自
        <time :datetime="snapshot.startedAt">{{
          new Date(snapshot.startedAt).toLocaleString("zh-CN")
        }}</time>
        起累计 {{ totals.requests.toLocaleString() }} 次请求，其中
        {{ totals.failures.toLocaleString() }} 次失败。重启后清零。上次刷新于
        {{ refreshed }}。
      </p>
      <div v-if="!snapshot.routes.length" class="empty-state">
        暂无已完成的接口请求。
      </div>
      <template v-else>
        <div class="performance-filters">
          <label class="search-box">
            <Icon name="Search" :size="16" />
            <input
              v-model="query"
              type="search"
              aria-label="按方法或路径筛选接口"
              placeholder="搜索请求方法或路径"
            />
          </label>
          <label class="checkbox-label">
            <input v-model="failuresOnly" type="checkbox" />
            只看有失败记录的接口
          </label>
        </div>
        <div v-if="routes?.length" class="table-scroll">
          <table aria-label="各接口请求数与耗时">
            <thead>
              <tr>
                <th scope="col">方法与路径</th>
                <th scope="col">请求数</th>
                <th scope="col">失败数</th>
                <th scope="col">平均耗时</th>
                <th scope="col" aria-sort="descending">P95 上界</th>
                <th scope="col">最大耗时</th>
              </tr>
            </thead>
            <tbody>
              <tr v-for="row in routes" :key="`${row.method} ${row.path}`">
                <td>
                  <strong>{{ row.method }}</strong> <code>{{ row.path }}</code>
                </td>
                <td data-label="请求数">{{ row.requests.toLocaleString() }}</td>
                <td data-label="失败数" :class="{ failed: row.failures }">
                  {{ row.failures.toLocaleString() }}
                </td>
                <td data-label="平均耗时">{{ row.avgMs }} ms</td>
                <td data-label="P95 上界">{{ row.p95Ms }} ms</td>
                <td data-label="最大耗时">{{ row.maxMs }} ms</td>
              </tr>
            </tbody>
          </table>
        </div>
        <div v-else class="empty-state" role="status">
          没有符合筛选条件的接口。
        </div>
      </template>
      <p class="muted metrics-note">
        仅统计匹配到控制器的 API
        请求，排除本统计接口和被过滤器提前处理的请求。返回 4xx、5xx
        或抛出异常均计为失败。
        耗时以毫秒计，覆盖服务端控制器处理到响应完成的时间。表格按 P95
        降序排列，至少 95% 的请求耗时不超过该接口的估算上界。
      </p>
    </template>
  </section>
</template>
