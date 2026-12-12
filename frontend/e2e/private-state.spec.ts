import { expect, test } from "@playwright/test";
import { randomUUID } from "node:crypto";

const original = "第一次看时记住了结尾。";

test.beforeEach(async ({ page }) => {
  const request = page.request;
  const username = `draft_${randomUUID().slice(0, 8)}`;
  const password = "Test-only-Password-48";
  async function headers() {
    const { csrfToken } = await (await request.get("/api/session")).json();
    return { "X-XSRF-TOKEN": csrfToken };
  }
  await expect(
    await request.post("/api/auth/register", {
      headers: await headers(),
      data: { username, displayName: "短评测试", password },
    }),
  ).toBeOK();
  await expect(
    await request.post("/api/auth/login", {
      headers: await headers(),
      form: { username, password },
    }),
  ).toBeOK();
  await expect(
    await request.put("/api/me/reviews/1", {
      headers: await headers(),
      data: { stars: 4, body: original },
    }),
  ).toBeOK();
});

test("读取本人短评期间和失败时无法提交，重试后仅改评分保留正文", async ({
  page,
}) => {
  let release!: () => void;
  const gate = new Promise<void>((resolve) => (release = resolve));
  await page.route(
    "**/api/me/reviews/1",
    async (route) => {
      await gate;
      await route.fulfill({ status: 500, json: { message: "短评读取失败" } });
    },
    { times: 1 },
  );
  await page.goto("/movie/1");
  const submit = page.getByRole("button", { name: "保存观影记录" });
  const stars = page.getByRole("button", { name: "5 星", exact: true });
  const body = page.getByLabel("我的短评", { exact: true });
  await expect(body).toBeDisabled();
  await expect(stars).toBeDisabled();
  await expect(submit).toBeDisabled();
  release();
  await expect(page.getByRole("alert")).toContainText("短评读取失败");
  await expect(submit).toBeDisabled();
  await expect(stars).toBeDisabled();
  await page.getByRole("button", { name: "重试加载短评" }).click();
  await expect(body).toHaveValue(original);
  await stars.click();
  await submit.click();
  await expect(page.getByText(/评分已保存/)).toBeVisible();
  expect(await (await page.request.get("/api/me/reviews/1")).json()).toEqual({
    movieId: 1,
    stars: 5,
    body: original,
  });
});

test("切换片单状态不重置未保存的评分和短评", async ({ page }) => {
  let reads = 0;
  page.on("request", (r) => {
    if (r.method() === "GET" && r.url().endsWith("/api/me/reviews/1")) reads++;
  });
  await page.goto("/movie/1");
  const body = page.getByLabel("我的短评", { exact: true });
  await expect(body).toHaveValue(original);
  const stars = page.getByRole("button", { name: "5 星", exact: true });
  await stars.click();
  await body.fill("第二次看时，才留意到开头。");
  await page.getByRole("button", { name: "想看", exact: true }).click();
  await expect(page.getByRole("button", { name: "已加入想看" })).toBeEnabled();
  await expect(stars).toHaveAttribute("aria-pressed", "true");
  await expect(body).toHaveValue("第二次看时，才留意到开头。");
  expect(reads).toBe(1);
});

test("社区短评延迟、相似电影故障时仍能编辑和保存，两个区块可单独重试", async ({
  page,
}) => {
  let release!: () => void;
  const gate = new Promise<void>((resolve) => (release = resolve));
  let feeds = 0,
    related = 0;
  await page.route("**/api/movies/1/reviews", async (route) => {
    feeds++;
    if (feeds === 1) await gate;
    if (feeds <= 2)
      return route.fulfill({ status: 503, json: { message: "请稍后重试" } });
    return route.continue();
  });
  await page.route("**/api/movies/1/related", (route) => {
    related++;
    return related === 1
      ? route.fulfill({ status: 503, json: { message: "请稍后重试" } })
      : route.continue();
  });
  await page.goto("/movie/1");
  const body = page.getByLabel("我的短评", { exact: true });
  await expect(body).toHaveValue(original);
  const draft = "短评独立加载测试 " + randomUUID();
  await body.fill(draft);
  await page.getByRole("button", { name: "重试相似电影" }).click();
  await expect(
    page.locator(".related-section .movie-title").first(),
  ).toBeVisible();
  await expect(body).toHaveValue(draft);
  expect(feeds).toBe(1);
  release();
  const retry = page.getByRole("button", { name: "重试社区短评" });
  await expect(retry).toBeVisible();
  await page.getByRole("button", { name: "保存观影记录" }).click();
  await expect(page.getByText(/评分已保存/)).toBeVisible();
  await expect.poll(() => feeds).toBe(2);
  await retry.click();
  await expect(page.locator(".community-reviews")).toContainText(draft);
  expect(related).toBe(2);
});

test("片单故障保留身份并允许局部重试，过期会话仍清除私人状态", async ({
  page,
}) => {
  let sessionReads = 0;
  page.on("request", (r) => {
    if (r.url().endsWith("/api/session")) sessionReads++;
  });
  await page.route(
    "**/api/me/library/state",
    (route) =>
      route.fulfill({ status: 500, json: { message: "片单读取失败" } }),
    { times: 1 },
  );
  await page.goto("/movie/1");
  await expect(page.getByRole("alert")).toContainText("片单读取失败");
  await expect(page.getByLabel("账户菜单")).toBeVisible();
  const body = page.getByLabel("我的短评", { exact: true });
  await expect(body).toHaveValue(original);
  await expect(
    page.getByRole("button", { name: "看过", exact: true }),
  ).toBeDisabled();
  await page.getByRole("button", { name: "重试加载片单" }).click();
  await expect(
    page.getByRole("button", { name: "已看过", exact: true }),
  ).toBeEnabled();
  await expect(page.getByRole("alert")).toHaveCount(0);
  expect(sessionReads).toBe(1);

  await page.route("**/api/me/library/1", (route) =>
    route.fulfill({ status: 401, json: { message: "请先登录" } }),
  );
  await page.getByRole("button", { name: "想看", exact: true }).click();
  await expect(page.getByRole("dialog")).toBeVisible();
  await expect(page.getByLabel("账户菜单")).toHaveCount(0);
  await expect(body).toHaveCount(0);
});
