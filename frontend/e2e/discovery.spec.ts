import { expect, test } from "@playwright/test";

test("专题和甄选独立加载与重试，切换筛选不重复取首页内容", async ({ page }) => {
  let release!: () => void;
  const gate = new Promise<void>((resolve) => (release = resolve));
  let topics = 0,
    featured = 0,
    lists = 0;
  page.on("request", (request) => {
    if (new URL(request.url()).pathname === "/api/movies") lists++;
  });
  await page.route("**/api/topics", async (route) => {
    if (++topics > 1) return route.continue();
    await gate;
    return route.fulfill({ status: 503, json: {} });
  });
  await page.route("**/api/movies/featured", (route) =>
    ++featured === 1
      ? route.fulfill({ status: 503, json: {} })
      : route.continue(),
  );
  await page.goto("/");
  await expect(page.locator(".movie-card").first()).toBeVisible();
  await page.getByRole("button", { name: "重试甄选" }).click();
  await expect(page.getByRole("region", { name: "本期甄选" })).toBeVisible();
  release();
  await page.getByRole("button", { name: "重试专题" }).click();
  const section = page.getByRole("region", { name: "电影专题" });
  await expect(section).toBeVisible();
  expect(lists).toBe(1);
  await page.getByRole("button", { name: "科幻", exact: true }).click();
  await expect(section).toHaveCount(0);
  await page.getByRole("link", { name: "清除筛选" }).click();
  await expect(section).toBeVisible();
  expect([topics, featured]).toEqual([2, 2]);
});

test("切换搜索立即清除旧计数和页码，旧请求不能覆盖新结果", async ({ page }) => {
  const sample = await (await page.request.get("/api/movies/1")).json();
  let release!: () => void;
  const gate = new Promise<void>((resolve) => (release = resolve));
  const queries: string[] = [];
  let homeRequests = 0;
  page.on("request", (request) => {
    if (
      ["/api/topics", "/api/movies/featured"].includes(
        new URL(request.url()).pathname,
      )
    )
      homeRequests++;
  });
  await page.route(
    (url) => url.pathname === "/api/movies",
    async (route) => {
      const q = new URL(route.request().url()).searchParams.get("q")!;
      queries.push(q);
      if (q === "slow") await gate;
      return route.fulfill({
        json: {
          items: [{ ...sample, title: q }],
          total: q === "latest" ? 1 : 24,
          page: 1,
          size: 12,
        },
      });
    },
  );
  await page.goto("/?q=first");
  const count = page.locator(".catalog-count");
  const next = page.getByRole("button", { name: "下一页", exact: true });
  await expect(count).toHaveText("24 部好电影");
  await expect(next).toBeVisible();
  const search = page.getByLabel("搜索电影、导演", { exact: true });
  await search.fill("slow");
  await search.press("Enter");
  await expect(page.locator('[aria-label="正在加载电影"]')).toBeVisible();
  await expect.poll(() => queries).toEqual(["first", "slow"]);
  await expect(count).toHaveCount(0);
  await expect(next).toHaveCount(0);
  await search.fill("latest");
  await search.press("Enter");
  await expect(page.locator(".movie-title")).toHaveText("latest");
  release();
  await expect(count).toHaveText("1 部好电影");
  await expect(next).toHaveCount(0);
  await expect(page.locator(".movie-title")).toHaveText("latest");
  expect(queries).toEqual(["first", "slow", "latest"]);
  expect(homeRequests).toBe(0);
});

test("超时重试保留筛选，失效页回到末页，空结果正常展示", async ({ page }) => {
  await page.clock.install();
  let release!: () => void;
  const gate = new Promise<void>((resolve) => (release = resolve));
  const pages: string[] = [];
  await page.route(
    (url) => url.pathname === "/api/movies",
    async (route) => {
      const params = new URL(route.request().url()).searchParams;
      pages.push(params.get("page")!);
      if (pages.length === 1) {
        await gate;
        return route.abort();
      }
      return route.continue();
    },
  );
  await page.goto("/?q=Interstellar&sort=recent&yearFrom=2010&page=99");
  await expect.poll(() => pages).toEqual(["99"]);
  await page.clock.fastForward(16000);
  await expect(page.getByRole("alert")).toContainText("请求超时");
  release();
  await page.getByRole("button", { name: "重新加载" }).click();
  await expect(page.locator(".movie-title")).toHaveText("星际穿越");
  expect(pages).toEqual(["99", "99", "1"]);
  const params = new URL(page.url()).searchParams;
  expect(Object.fromEntries(params)).toEqual({
    q: "Interstellar",
    sort: "recent",
    yearFrom: "2010",
  });
  const search = page.getByLabel("搜索电影、导演", { exact: true });
  await search.fill("z".repeat(100));
  await search.press("Enter");
  await expect(
    page.getByRole("heading", { name: "还没找到这部电影" }),
  ).toBeVisible();
  await expect(page.locator(".movie-card")).toHaveCount(0);
  expect(
    await page.evaluate(
      () => document.documentElement.scrollWidth <= window.innerWidth + 1,
    ),
  ).toBeTruthy();
});
