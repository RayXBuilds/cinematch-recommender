import { expect, test, type Page } from "@playwright/test";
import { randomUUID } from "node:crypto";
import type { MoviePage, Pick, RecommendationPage } from "../src/types";

test.beforeEach(async ({ page }) => {
  const session = await (await page.request.get("/api/session")).json();
  const headers = { "X-XSRF-TOKEN": session.csrfToken };
  const username = "picks_" + randomUUID().slice(0, 8);
  const password = "Picks-only-987!";
  const registered = await page.request.post("/api/auth/register", {
    headers,
    data: { username, password, displayName: "影迷" },
  });
  expect(registered.ok()).toBeTruthy();
  const login = await page.request.post("/api/auth/login", {
    headers,
    form: { username, password },
  });
  expect(login.ok()).toBeTruthy();
});

const path = "/api/recommendations/page";
async function secondGroup(page: Page) {
  const reads: (string | null)[] = [];
  page.on("request", (request) => {
    const url = new URL(request.url());
    if (url.pathname === path) reads.push(url.searchParams.get("exclude"));
  });
  const initial = page.waitForResponse(`**${path}**`);
  await page.goto("/picks");
  const first: RecommendationPage = await (await initial).json();
  expect(first.picks).toHaveLength(12);
  const exclude = first.picks.map((p) => p.movie.id).join(",");
  const titles = first.picks.map((p) => p.movie.title);
  const next = page.waitForResponse(`**${path}**`);
  await page.getByRole("button", { name: "换一组", exact: true }).click();
  const second: RecommendationPage = await (await next).json();
  await expect(page.getByText("第 2 组")).toBeVisible();
  expect(reads).toEqual(["", exclude]);
  return { reads, exclude, titles, first: first.picks, picks: second.picks };
}

async function dismissCard(page: Page, { movie, requestId }: Pick) {
  const dismiss = page.waitForResponse("**/api/me/feedback/**");
  await page
    .getByRole("button", { name: `不再推荐《${movie.title}》` })
    .click();
  const response = await dismiss;
  expect(response.ok()).toBeTruthy();
  const url = new URL(response.url());
  expect(requestId).toBeTruthy();
  expect(url.pathname).toBe(`/api/me/feedback/${movie.id}`);
  expect(url.searchParams.get("requestId")).toBe(requestId);
}

test("后续组隐藏、撤销和加入想看只刷新当前组，回看保留首组", async ({
  page,
}) => {
  const { reads, exclude, titles, picks } = await secondGroup(page);
  const { movie } = picks[0];
  const cards = page.locator(".movie-title");
  const hide = page.getByRole("button", { name: `不再推荐《${movie.title}》` });
  await dismissCard(page, picks[0]);
  await expect(cards).toHaveCount(picks.length - 1);
  await expect(hide).toHaveCount(0);
  await expect(page.getByText("第 2 组")).toBeVisible();
  await page.getByRole("button", { name: "撤销隐藏" }).click();
  await expect(cards).toHaveCount(picks.length);
  await expect(hide).toBeVisible();
  await expect(page.getByText("第 2 组")).toBeVisible();
  await page.getByRole("button", { name: `想看《${movie.title}》` }).click();
  await expect(cards).toHaveCount(picks.length - 1);
  await expect(page.getByText("第 2 组")).toBeVisible();
  const updated = await cards.allTextContents();
  expect(updated).not.toContain(movie.title);
  expect(updated.some((title) => titles.includes(title))).toBeFalsy();
  await page.getByRole("button", { name: "上一组" }).click();
  await expect(cards).toHaveText(titles);
  await page.getByRole("button", { name: "换一组", exact: true }).click();
  await expect(cards).toHaveText(updated);
  expect(reads).toEqual(["", exclude, exclude, exclude, exclude]);
});

test("第二组给首组电影评分后回看，保留其余卡片及归因并更新观影指纹", async ({
  page,
}) => {
  const { first, titles, reads, exclude } = await secondGroup(page);
  const rated = first[0].movie;
  // Pin just the starter choice to a real first-group movie, regardless of the active model.
  await page.route(
    "**/api/me/recommendations/starters",
    (route) => route.fulfill({ json: [rated] }),
    { times: 1 },
  );
  await page.getByRole("button", { name: "建立我的观影指纹" }).click();
  await page.getByRole("button", { name: `为《${rated.title}》评分` }).click();
  const dialog = page.getByRole("dialog");
  await dialog.getByRole("button", { name: "5 星", exact: true }).click();
  await dialog.getByRole("button", { name: "保存评分" }).click();
  await expect(dialog).not.toBeVisible();
  const counts = page.locator(".lab-radar-count");
  await expect(counts.first()).toHaveText("1 部");
  await expect(page.getByText("第 2 组")).toBeVisible();
  await page.getByRole("button", { name: "上一组" }).click();
  await expect(page.locator(".movie-title")).toHaveText(titles.slice(1));
  await expect(page.locator(".lab-fingerprint-caption")).toContainText(
    "1 部已评分",
  );
  await expect(counts.first()).toHaveText("1 部");
  expect(reads).toEqual([
    "",
    exclude,
    first
      .slice(1)
      .map((p) => p.movie.id)
      .join(","),
  ]);
  await dismissCard(page, first[1]);
});

test("隐藏末组最后一部后按原组重试，空组退回上一组且可撤销", async ({
  page,
}) => {
  // Leave exactly one film beyond the first 12 without changing the shared catalog.
  const session = await (await page.request.get("/api/session")).json();
  const movies: MoviePage = await (
    await page.request.get("/api/movies?size=48")
  ).json();
  for (const { id } of movies.items.slice(13)) {
    const hidden = await page.request.put(`/api/me/feedback/${id}`, {
      headers: { "X-XSRF-TOKEN": session.csrfToken },
    });
    expect(hidden.ok()).toBeTruthy();
  }
  const { reads, exclude, titles, picks } = await secondGroup(page);
  expect(picks).toHaveLength(1);
  await page.route(
    `**${path}**`,
    (route) => route.fulfill({ status: 503, json: { message: "刷新失败" } }),
    { times: 1 },
  );
  const hide = page.getByRole("button", { name: /^不再推荐《/ });
  await hide.click();
  const alert = page.getByRole("alert");
  await expect(alert).toContainText("刷新失败");
  await expect(hide).toHaveCount(0);
  await alert.getByRole("button", { name: "重试" }).click();
  await expect(page.locator(".movie-title")).toHaveText(titles);
  await expect(page.getByRole("button", { name: "重新开始" })).toBeVisible();
  await page.getByRole("button", { name: "撤销隐藏" }).click();
  await expect(page.locator(".movie-title")).toHaveText([picks[0].movie.title]);
  await expect(page.getByText("第 2 组")).toBeVisible();
  expect(reads).toEqual(["", exclude, exclude, exclude, exclude]);
});

test("回看同组只重试失败的曝光，已确认的卡片不重复上报", async ({ page }) => {
  const reports: number[][] = [];
  const initial = page.waitForResponse(`**${path}**`);
  await page.route(
    /\/api\/me\/recommendation-(events|exposures)$/,
    async (route) => {
      const data = route.request().postDataJSON();
      const ids: number[] = data.movieIds ?? [data.movieId];
      if (data.requestId === requestId && ids.includes(movieId)) {
        reports.push(ids);
        if (reports.length === 1)
          return route.fulfill({ status: 503, json: { message: "暂不可用" } });
      }
      await route.continue();
    },
  );
  let requestId: string | null | undefined;
  let movieId = 0;
  await page.goto("/picks");
  const first: RecommendationPage = await (await initial).json();
  requestId = first.picks[0].requestId;
  movieId = first.picks[0].movie.id;
  const reveal = () =>
    page
      .locator(".movie-card")
      .first()
      .evaluate((card) =>
        card.scrollIntoView({ block: "end", behavior: "instant" }),
      );
  async function revisit() {
    await page.getByRole("button", { name: "换一组", exact: true }).click();
    await expect(page.getByText("第 2 组")).toBeVisible();
    await page.getByRole("button", { name: "上一组" }).click();
    await expect(page.locator(".movie-title").first()).toHaveText(
      first.picks[0].movie.title,
    );
    await reveal();
  }
  await reveal();
  await expect.poll(() => reports.length).toBe(1);
  const confirmed = page.waitForResponse((r) => {
    if (
      !r.ok() ||
      !/\/api\/me\/recommendation-(events|exposures)$/.test(r.url())
    )
      return false;
    const data = r.request().postDataJSON();
    return (
      data.requestId === requestId &&
      (data.movieIds ?? [data.movieId]).includes(movieId)
    );
  });
  await revisit();
  await confirmed;
  await revisit();
  // Keep the same card visible past the 500 ms threshold before checking absence.
  await page.waitForTimeout(800);
  expect(reports).toHaveLength(2);
});

test("同一张推荐卡的海报和标题共用首次点击，失败后可以重试", async ({
  page,
}) => {
  let clicks = 0;
  const events = "**/api/me/recommendation-events";
  await page.route(events, async (route) => {
    if (route.request().postDataJSON().event === "click" && ++clicks === 1)
      return route.fulfill({ status: 503, json: { message: "稍后重试" } });
    await route.continue();
  });
  await page.goto("/picks");
  const card = page.locator(".movie-card").first();
  // Keep the recommendation mounted and fire both links before the first reply.
  const clickLinks = () =>
    card.evaluate((element) => {
      for (const link of element.querySelectorAll<HTMLAnchorElement>(
        ".poster-link, .movie-title",
      )) {
        link.addEventListener("click", (e) => e.preventDefault(), {
          capture: true,
          once: true,
        });
        link.click();
      }
    });
  for (const status of [503, 200]) {
    const response = page.waitForResponse(
      (r) =>
        r.url().endsWith("/api/me/recommendation-events") &&
        r.request().postDataJSON().event === "click",
    );
    await clickLinks();
    const reply = await response;
    expect(reply.status()).toBe(status);
    await reply.finished();
    await page.evaluate(
      () => new Promise<void>((done) => requestAnimationFrame(() => done())),
    );
  }
  await clickLinks();
  await page.waitForLoadState("networkidle");
  expect(clicks).toBe(2);
});

test("展开选片后隐藏和撤销同步刷新，加入想看无需重新选片", async ({ page }) => {
  let reads = 0;
  page.on("request", (request) => {
    if (request.url().endsWith("/api/me/recommendations/starters")) reads++;
  });
  await page.goto("/picks");
  await page.getByRole("button", { name: "建立我的观影指纹" }).click();
  await expect(page.locator(".taste-movie").first()).toBeVisible();
  const first = page.locator(".movie-title").first();
  const title = await first.innerText();
  expect(reads).toBe(1);
  await page.getByRole("button", { name: `不再推荐《${title}》` }).click();
  await expect.poll(() => reads).toBe(2);
  await expect(page.locator(".taste-movie").first()).toBeVisible();
  await expect(
    page.getByRole("button", { name: `为《${title}》评分` }),
  ).toHaveCount(0);
  await page.getByRole("button", { name: "撤销隐藏" }).click();
  await expect.poll(() => reads).toBe(3);
  await expect(page.locator(".taste-movie").first()).toBeVisible();
  const refreshed = page.waitForResponse(`**${path}**`);
  await page.getByRole("button", { name: `想看《${title}》` }).click();
  await refreshed;
  await expect(page.locator(".movie-title").first()).toBeVisible();
  expect(await page.locator(".movie-title").allTextContents()).not.toContain(
    title,
  );
  expect(reads).toBe(3);
});
