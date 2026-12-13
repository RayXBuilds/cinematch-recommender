import { expect, test, type APIRequestContext } from "@playwright/test";

async function loginAdmin(request: APIRequestContext) {
  const session = await (await request.get("/api/session")).json();
  const login = await request.post("/api/auth/login", {
    headers: { "X-XSRF-TOKEN": session.csrfToken },
    form: { username: "e2e_admin", password: "E2e-only-password-842!" },
  });
  expect(login.ok()).toBeTruthy();
}

test("管理员按需查看接口性能，统计仅显示路径模板", async ({ page }) => {
  const request = page.request;
  const tab = page.getByRole("button", { name: "接口性能" });
  let reports = 0;
  page.on("request", (r) => {
    if (r.url().endsWith("/api/admin/performance")) reports++;
  });
  await page.goto("/admin");
  await expect(
    page.getByRole("button", { name: "登录管理账号" }),
  ).toBeVisible();
  await expect(tab).toHaveCount(0);
  await loginAdmin(request);
  expect((await request.get("/api/movies/1?sample=hidden")).ok()).toBeTruthy();
  await page.reload();
  await expect(tab).toBeVisible();
  expect(reports).toBe(0);
  await tab.click();
  const panel = page.getByRole("region", { name: "接口性能" });
  await expect(
    panel.getByRole("region", { name: "近期接口告警" }),
  ).toContainText("近 5 分钟");
  const database = panel.getByRole("region", { name: "数据库性能" });
  await expect(database).toContainText("当前等待");
  await expect(database).toContainText("获取连接超时");
  await expect(database.getByRole("listitem")).toHaveCount(3);
  await expect(database).toContainText("连接占用");
  await expect(database).toContainText("事务耗时");
  await expect(database).not.toContainText("jdbc:");
  const writes = panel.getByRole("region", { name: "推荐观察写入" });
  await expect(writes).toContainText("每账号 2 个名额");
  await expect(writes).toContainText("100 ms");
  await expect(writes).not.toContainText("e2e_admin");
  await expect(
    panel.getByText("/api/movies/{id}", { exact: true }),
  ).toBeVisible();
  await expect(panel).not.toContainText("/api/movies/1");
  await expect(panel).not.toContainText("sample=hidden");
  await expect(panel).not.toContainText("/api/admin/performance");
  expect(reports).toBe(1);
  expect(
    await panel
      .locator(".table-scroll")
      .evaluate((el) => el.scrollWidth <= el.clientWidth + 1),
  ).toBeTruthy();
  expect(
    await page.evaluate(
      () => document.documentElement.scrollWidth <= window.innerWidth + 1,
    ),
  ).toBeTruthy();
});

test("接口性能支持重试、空状态、手动刷新和本地筛选", async ({ page }) => {
  await loginAdmin(page.request);
  const rows = [
    {
      method: "GET",
      path: "/api/movies",
      requests: 20,
      failures: 0,
      avgMs: 12.5,
      p95Ms: 50,
      maxMs: 71,
    },
    {
      method: "PUT",
      path: "/api/me/reviews/{movie}",
      requests: 4,
      failures: 1,
      avgMs: 2,
      p95Ms: 5,
      maxMs: 5,
    },
  ];
  let reports = 0;
  await page.route("**/api/admin/performance", (route) => {
    reports++;
    if (reports === 1 || reports === 4)
      return route.fulfill({ status: 503, json: { message: "统计暂不可用" } });
    return route.fulfill({
      json: {
        startedAt: "2026-12-12T10:00:00Z",
        routes: reports === 2 ? [] : rows,
        observationWrites: {
          perAccount: 2,
          limitMs: 100,
          waiting: 2,
          immediate: 15,
          timeouts: 1,
          interruptions: 0,
          waits: { count: 3, avgMs: 42, p95Ms: 102, maxMs: 102 },
        },
      },
    });
  });
  await page.goto("/admin");
  await page.getByRole("button", { name: "接口性能" }).click();
  const panel = page.getByRole("region", { name: "接口性能" });
  await expect(panel.getByRole("alert")).toContainText("统计暂不可用");
  await panel.getByRole("button", { name: "重试" }).click();
  await expect(panel.getByText("暂无已完成的接口请求。")).toBeVisible();
  const writes = panel.getByRole("region", { name: "推荐观察写入" });
  await expect(writes).toContainText("当前排队 2");
  await expect(writes).toContainText("超时转交数据库 1 次");
  await expect(writes).toContainText("排队平均 42 ms · P95 上界 102 ms");
  await panel.getByRole("button", { name: "刷新统计" }).click();
  await expect(panel.getByRole("status")).toContainText(
    "24 次请求，其中 1 次失败",
  );
  await expect(panel.getByText("12.5 ms")).toBeVisible();
  await panel.getByRole("checkbox").check();
  await expect(panel.getByText("/api/movies")).toHaveCount(0);
  const input = panel.getByRole("searchbox");
  await input.fill("movies");
  await expect(panel.getByText("没有符合筛选条件的接口。")).toBeVisible();
  await input.fill("put /api/me");
  await expect(panel.getByText("/api/me/reviews/{movie}")).toBeVisible();
  expect(reports).toBe(3);
  await panel.getByRole("button", { name: "刷新统计" }).click();
  await expect(panel.getByRole("alert")).toContainText("当前显示上次刷新结果");
  await expect(panel.getByText("/api/me/reviews/{movie}")).toBeVisible();
});

test("管理员可区分近期错误、慢请求、恢复与样本不足", async ({ page }) => {
  await loginAdmin(page.request);
  const path = "/api/admin/movies/{id}/visibility";
  let reports = 0;
  await page.route("**/api/admin/performance", (route) => {
    reports++;
    const state =
      reports === 1 ? "ERRORS_AND_SLOW" : reports === 2 ? "OK" : "LOW_SAMPLE";
    return route.fulfill({
      json: {
        startedAt: "2026-12-12T10:00:00Z",
        routes: [
          {
            method: "PUT",
            path,
            requests: 60,
            failures: 3,
            avgMs: 100,
            p95Ms: 1000,
            maxMs: 2500,
          },
        ],
        recent: {
          seconds: 300,
          thresholds: {
            minRequests: 25,
            errorPercent: 8,
            slowMs: 800,
            slowPercent: 12,
          },
          routes: [
            {
              method: "PUT",
              path,
              requests: reports < 3 ? 25 : 1,
              serverErrors: reports === 1 ? 2 : 0,
              slowRequests: reports === 1 ? 3 : 0,
              state,
            },
          ],
        },
      },
    });
  });
  await page.goto("/admin");
  await page.getByRole("button", { name: "接口性能" }).click();
  const recent = page.getByRole("region", { name: "近期接口告警" });
  await expect(recent).toContainText("1 个接口告警");
  await expect(recent).toContainText("800 ms");
  await expect(recent.getByRole("listitem")).toContainText(
    "服务端错误率和慢请求占比偏高",
  );
  await expect(recent.getByRole("listitem")).toContainText(
    "服务端错误 2 次，慢请求 3 次",
  );
  expect(
    await recent.evaluate((el) => el.scrollWidth <= el.clientWidth + 1),
  ).toBeTruthy();
  const refresh = page.getByRole("button", { name: "刷新统计" });
  await refresh.click();
  await expect(recent).toContainText("暂无告警");
  await expect(recent.getByRole("listitem")).toHaveCount(0);
  await refresh.click();
  await expect(recent).toContainText("样本不足");
  await expect(page.getByText(path, { exact: true })).toBeVisible();
});
