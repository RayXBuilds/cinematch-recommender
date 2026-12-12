import { expect, test, type Page } from "@playwright/test";
import { randomUUID } from "node:crypto";

async function login(page: Page, admin = false) {
  const request = page.request;
  const session = await (await request.get("/api/session")).json();
  const headers = { "X-XSRF-TOKEN": session.csrfToken };
  const username = admin ? "e2e_admin" : "feedback_" + randomUUID().slice(0, 8);
  const password = admin ? "E2e-only-password-842!" : "Feedback-only-987!";
  if (!admin) {
    const registered = await request.post("/api/auth/register", {
      headers,
      data: { username, password, displayName: "影迷" },
    });
    expect(registered.ok()).toBeTruthy();
  }
  const result = await request.post("/api/auth/login", {
    headers,
    form: { username, password },
  });
  expect(result.ok()).toBeTruthy();
}

test("隐藏携带当前卡片的请求编号，撤销失败仍可重试并同步个人中心", async ({
  page,
}) => {
  await login(page);
  const initial = page.waitForResponse("**/api/recommendations/page**");
  await page.goto("/picks");
  const { movie, requestId } = (await (await initial).json()).picks[0];
  expect(requestId).toBeTruthy();
  const hide = page.getByRole("button", {
    name: `不再推荐《${movie.title}》`,
    exact: true,
  });
  const action = page.waitForRequest("**/api/me/feedback/**");
  await hide.click();
  const url = new URL((await action).url());
  expect(url.pathname).toBe(`/api/me/feedback/${movie.id}`);
  expect(url.searchParams.get("requestId")).toBe(requestId);
  const undo = page.getByRole("button", { name: "撤销隐藏", exact: true });
  await expect(undo).toBeVisible();
  await expect(hide).toHaveCount(0);
  const hidden = async () =>
    (await page.request.get("/api/me/feedback")).json();
  expect(await hidden()).toMatchObject([{ id: movie.id }]);
  await page.route(
    `**/api/me/feedback/${movie.id}`,
    (route) =>
      route.fulfill({ status: 503, json: { message: "暂时无法恢复" } }),
    { times: 1 },
  );
  await undo.click();
  await expect(page.getByText("暂时无法恢复")).toBeVisible();
  await expect(undo).toBeEnabled();
  await undo.click();
  await expect(undo).toHaveCount(0);
  await expect(hide).toBeVisible();
  expect(await hidden()).toEqual([]);
});

test("关闭观察时隐藏不带编号，旧操作不覆盖新筛选或退出后的身份", async ({
  page,
}) => {
  await login(page);
  const session = await (await page.request.get("/api/session")).json();
  const off = await page.request.put("/api/me/recommendation-settings", {
    headers: { "X-XSRF-TOKEN": session.csrfToken },
    data: { enabled: false },
  });
  expect(off.ok()).toBeTruthy();
  let release!: () => void;
  const gate = new Promise<void>((resolve) => (release = resolve));
  const requests: string[] = [];
  await page.route("**/api/me/feedback/**", async (route) => {
    requests.push(new URL(route.request().url()).search);
    if (requests.length === 1) await gate;
    await route.fulfill({ json: {} });
  });
  await page.goto("/picks");
  const hide = page.getByRole("button", { name: /^不再推荐《/ }).first();
  await hide.click();
  await expect(hide).toBeDisabled();
  await expect.poll(() => requests).toEqual([""]);
  await page.getByRole("button", { name: "探索发现", exact: true }).click();
  await expect(hide).toBeEnabled();
  release();
  await hide.click();
  const undo = page.getByRole("button", { name: "撤销隐藏" });
  await expect(undo).toBeVisible();
  expect(requests).toEqual(["", ""]);
  await page.getByLabel("账户菜单").click();
  await page.getByRole("button", { name: "退出登录" }).click();
  await expect(undo).toHaveCount(0);
  await expect(hide).toHaveCount(0);
});

test("推荐观察按曝光与评分分别计算比例，切换天数会清除过期统计", async ({
  page,
}) => {
  await login(page, true);
  const group = {
    version: "als-v1:" + randomUUID(),
    mode: "balanced",
    segment: "sparse",
    users: 4,
    requests: 5,
    served: 60,
    exposed: 20,
    clicked: 8,
    saved: 3,
    dismissed: 2,
    rated: 4,
    highlyRated: 3,
    lowRated: 1,
    clickRate: 0.4,
    saveRate: 0.15,
    dismissRate: 0.1,
    ratingRate: 0.2,
    highRatingShare: 0.75,
  };
  let release!: () => void;
  const gate = new Promise<void>((resolve) => (release = resolve));
  let retries = 0;
  await page.route("**/api/admin/recommendation-metrics**", async (route) => {
    const days = Number(
      new URL(route.request().url()).searchParams.get("days"),
    );
    if (days === 7) await gate;
    if (days === 90 && !retries++)
      return route.fulfill({
        status: 503,
        json: { message: "暂时无法读取统计" },
      });
    return route.fulfill({
      json: {
        days,
        groups:
          days === 7
            ? []
            : [
                days === 30
                  ? group
                  : {
                      ...group,
                      version: "新算法",
                      exposed: 0,
                      dismissed: 0,
                      clicked: 0,
                      saved: 0,
                      rated: 0,
                      highlyRated: 0,
                      lowRated: 0,
                      clickRate: null,
                      saveRate: null,
                      dismissRate: null,
                      ratingRate: null,
                      highRatingShare: null,
                    },
              ],
      },
    });
  });
  await page.goto("/admin");
  await page.getByRole("button", { name: "推荐观察", exact: true }).click();
  const panel = page.getByRole("region", { name: "推荐效果观察" });
  const days = panel.getByLabel("推荐观察天数");
  const dismissals = panel.locator('[data-label="隐藏"]');
  const ratings = panel.locator('[data-label="高分 / 低分"]');
  await expect(dismissals).toContainText("10.0%");
  await expect(ratings).toContainText("3 / 1");
  await expect(ratings).toContainText("高分占比 75.0%");
  expect(
    await panel
      .locator(".table-scroll")
      .evaluate((el) => el.scrollWidth <= el.clientWidth + 1),
  ).toBeTruthy();
  await days.selectOption("7");
  await expect(panel.getByRole("status")).toContainText("正在整理记录");
  await expect(panel.getByRole("table")).toHaveCount(0);
  await days.selectOption("90");
  await expect(panel.getByRole("alert")).toContainText("暂时无法读取统计");
  await panel.getByRole("button", { name: "重试" }).click();
  await expect(panel).toContainText("新算法");
  release();
  await expect(dismissals).toContainText("—");
  await expect(ratings).toContainText("高分占比 —");
  await days.selectOption("7");
  await expect(panel).toContainText("还没有可观察的推荐记录");
});

test("推荐实验按编号筛选，分组匹配后分别比较长尾曝光和样本加权收藏率", async ({
  page,
}) => {
  await login(page, true);
  const id = "a".repeat(32);
  const normal = {
    version: "als-sparse-v2:" + randomUUID(),
    mode: "balanced",
    segment: "sparse",
    users: 7,
    requests: 10,
    served: 120,
    exposed: 20,
    distinctExposed: 12,
    clicked: 2,
    saved: 0,
    dismissed: 0,
    rated: 0,
    highlyRated: 0,
    lowRated: 0,
    clickRate: 0.1,
    saveRate: 0,
    dismissRate: 0,
    ratingRate: 0,
    highRatingShare: null,
    experimentId: null,
    experimentArm: null,
    tailExposed: null,
    tailShare: null,
  };
  const control = {
    ...normal,
    experimentId: id,
    experimentArm: "control",
    tailExposed: 5,
    tailShare: 0.25,
  };
  const treatment = {
    ...control,
    experimentArm: "treatment",
    tailExposed: 8,
    tailShare: 0.4,
    distinctExposed: 16,
  };
  const weighted = {
    experimentId: "weights",
    version: "als-confidence-ab:" + randomUUID(),
  };
  const groups = [
    treatment,
    normal,
    { ...control, experimentId: "other" },
    { ...control, segment: "active" },
    { ...control, version: "hybrid-v2.1" },
    { ...control, mode: "explore" },
    control,
    { ...treatment, ...weighted, saved: 2, saveRate: 0.1 },
    { ...control, ...weighted },
    { ...control, ...weighted, version: "als-confidence-ab:" + randomUUID() },
    {
      ...treatment,
      experimentId: "other",
      exposed: 0,
      distinctExposed: 0,
      tailExposed: 0,
      tailShare: null,
      clicked: 0,
      clickRate: null,
      saveRate: null,
      dismissRate: null,
      ratingRate: null,
    },
  ];
  await page.route("**/api/admin/recommendation-metrics**", async (route) => {
    const days = Number(
      new URL(route.request().url()).searchParams.get("days"),
    );
    await route.fulfill({
      json: { days, groups: days === 30 ? groups : [normal] },
    });
  });
  await page.goto("/admin");
  await page.getByRole("button", { name: "推荐观察", exact: true }).click();
  const panel = page.getByRole("region", { name: "推荐效果观察" });
  const filter = panel.getByLabel("实验编号");
  const tail = panel.locator('[data-label="长尾曝光"]');
  await expect(tail).toHaveCount(11);
  await expect(panel).toContainText("常规推荐");
  await filter.selectOption(id);
  await expect(tail).toHaveCount(5);
  await expect(panel).not.toContainText("常规推荐");
  const pair = panel.locator("tbody").filter({ hasText: "长尾曝光占比差" });
  await expect(pair).toHaveCount(1);
  await expect(pair).toContainText("+15.0 个百分点");
  await expect(pair.locator("td strong")).toHaveText(["对照组", "实验组"]);
  await expect(pair.locator('[data-label="长尾曝光"] small')).toHaveText([
    "25.0%",
    "40.0%",
  ]);
  await expect(pair.locator('[data-label="返回 / 曝光"] small')).toHaveText([
    "覆盖 12 部",
    "覆盖 16 部",
  ]);
  await expect(panel.getByText(/两组均有曝光后可比较/)).toHaveCount(3);
  expect(
    await panel
      .locator(".table-scroll")
      .evaluate((el) => el.scrollWidth <= el.clientWidth + 1),
  ).toBeTruthy();
  expect(
    await page.evaluate(
      () => document.documentElement.scrollWidth <= innerWidth + 1,
    ),
  ).toBeTruthy();
  await filter.selectOption("other");
  await expect(pair).toHaveCount(0);
  await expect(tail.locator("small")).toHaveText(["25.0%", "—"]);
  await filter.selectOption(weighted.experimentId);
  await expect(
    panel.getByText("样本加权实验 weights", { exact: true }),
  ).toHaveCount(2);
  await expect(pair).toHaveCount(0);
  const saved = panel.locator("tbody").filter({ hasText: "收藏率差" });
  await expect(saved).toHaveCount(1);
  await expect(saved).toContainText("收藏率差 +10.0 个百分点");
  await expect(saved.locator('[data-label="收藏"] small')).toHaveText([
    "0.0%",
    "10.0%",
  ]);
  await expect(saved.locator('[data-label="长尾曝光"] small')).toHaveText([
    "25.0%",
    "40.0%",
  ]);
  await expect(panel).toContainText("待观察，两组均有曝光后可比较收藏率");
  await panel.getByLabel("推荐观察天数").selectOption("7");
  await expect(panel).toContainText("所选实验在当前窗口没有记录");
  await expect(panel.getByRole("table")).toHaveCount(0);
  await panel.getByRole("button", { name: "查看全部分组" }).click();
  await expect(panel).toContainText("覆盖 12 部");
  await expect(tail).toHaveCount(0);
  await expect(filter).toHaveCount(0);
});
