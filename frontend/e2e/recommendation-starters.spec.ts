import { expect, test } from "@playwright/test";

function status(rank: number) {
  return {
    modelVersion: `fixture-${rank}`,
    model: { rank, trainingItems: 8 },
    minimumRatings: 3,
    mappedRatings: 0,
    mappedMovies: 8,
    tasteGenres: [],
    engine: "hybrid",
    message: "请为电影评分",
    ready: false,
  };
}

test("折叠时不请求引导片，展开后可独立重试和显示空状态", async ({ page }) => {
  await page.route("**/api/session", (route) =>
    route.fulfill({
      json: {
        user: { id: 7, username: "test", displayName: "影迷", role: "USER" },
        csrfToken: "fixture",
      },
    }),
  );
  await page.route("**/api/me/library/state", (route) =>
    route.fulfill({ json: { entries: [], reviews: [], movies: [] } }),
  );
  const reads: string[] = [];
  page.on("request", (request) => {
    const path = new URL(request.url()).pathname;
    if (path.startsWith("/api/recommendations")) reads.push(path);
  });
  let starterCalls = 0;
  await page.route("**/api/recommendations/page**", (route) =>
    route.fulfill({ json: { picks: [], status: status(2) } }),
  );
  await page.route("**/api/me/recommendations/starters", (route) => {
    starterCalls++;
    return starterCalls === 1
      ? route.fulfill({ status: 500, json: { message: "选片加载失败" } })
      : route.fulfill({ json: [] });
  });
  await page.goto("/picks");
  const lab = page.getByRole("region", { name: "推荐实验室", exact: true });
  await expect(lab.getByText("2 维协同模型")).toBeVisible();
  await expect(
    page.getByText("这次的条件，还没遇到合适的电影。"),
  ).toBeVisible();
  await expect(page.getByRole("button", { name: "换一组" })).toHaveCount(0);
  expect(starterCalls).toBe(0);
  await lab.getByRole("button", { name: "建立我的观影指纹" }).click();
  await expect(lab.getByRole("alert")).toContainText("选片加载失败");
  await lab.getByRole("button", { name: "重试选片" }).click();
  await expect(
    lab.getByRole("link", { name: "查看我的观影记录" }),
  ).toBeVisible();
  await lab.getByRole("button", { name: "收起选片" }).click();
  await expect(lab.getByRole("link", { name: "查看我的观影记录" })).toHaveCount(
    0,
  );
  expect(starterCalls).toBe(2);
  expect(reads).toEqual(["/api/recommendations/page"]);
});

test("按组重试并缓存推荐和对应的模型状态，回看时不再请求", async ({ page }) => {
  const movie = await (await page.request.get("/api/movies/1")).json();
  const excluded: string[] = [];
  await page.route("**/api/recommendations/page**", (route) => {
    const params = new URL(route.request().url()).searchParams;
    excluded.push(params.get("exclude") ?? "missing");
    if (excluded.length === 1) {
      return route.fulfill({ status: 503, json: { message: "暂时无法推荐" } });
    }
    const id = excluded.length - 1;
    return route.fulfill({
      json: {
        picks: id > 2 ? [] : [{ movie: { ...movie, id, title: `第${id}部` } }],
        status: status(2 * id),
      },
    });
  });
  await page.goto("/picks");
  await expect(page.getByRole("alert")).toContainText("暂时无法推荐");
  await page.getByRole("button", { name: "重试", exact: true }).click();
  const title = page.locator(".movie-title");
  const next = page.getByRole("button", { name: "换一组", exact: true });
  await expect(title).toHaveText("第1部");
  await expect(page.getByText("2 维协同模型")).toBeVisible();
  await next.click();
  await expect(title).toHaveText("第2部");
  await expect(page.getByText("4 维协同模型")).toBeVisible();
  await next.click();
  await expect(page.getByRole("button", { name: "重新开始" })).toBeVisible();
  await expect(page.getByText("4 维协同模型")).toBeVisible();
  await page.getByRole("button", { name: "上一组" }).click();
  await expect(title).toHaveText("第1部");
  await expect(page.getByText("2 维协同模型")).toBeVisible();
  await next.click();
  await expect(title).toHaveText("第2部");
  await expect(page.getByText("4 维协同模型")).toBeVisible();
  expect(excluded).toEqual(["", "", "1", "1,2"]);
});

test("切换身份立即清除旧口味，每个身份只加载一次推荐", async ({ page }) => {
  let owner = 1;
  const reads: number[] = [];
  await page.route("**/api/session", (route) =>
    route.fulfill({
      json: {
        user: owner
          ? { id: owner, username: "test", displayName: "影迷", role: "USER" }
          : null,
        csrfToken: "fixture",
      },
    }),
  );
  await page.route("**/api/auth/logout", (route) => {
    owner = 0;
    return route.fulfill({ json: {} });
  });
  await page.route("**/api/auth/login", (route) => {
    owner = 2;
    return route.fulfill({ json: {} });
  });
  await page.route("**/api/me/library/state", (route) =>
    route.fulfill({ json: { entries: [], reviews: [], movies: [] } }),
  );
  let release!: () => void;
  const gate = new Promise<void>((resolve) => (release = resolve));
  await page.route("**/api/recommendations/page**", async (route) => {
    reads.push(owner);
    if (!owner) await gate;
    await route.fulfill({ json: { picks: [], status: status(2 + owner) } });
  });
  await page.goto("/picks");
  await expect(page.getByText("3 维协同模型")).toBeVisible();
  await page.getByLabel("账户菜单").click();
  await page.getByRole("button", { name: "退出登录" }).click();
  await expect(page.getByText("3 维协同模型")).toHaveCount(0);
  release();
  await expect(page.getByText("2 维协同模型")).toBeVisible();
  await page.getByRole("button", { name: "开启我的专属推荐" }).click();
  const dialog = page.getByRole("dialog");
  await dialog.getByLabel("账号", { exact: true }).fill("other");
  await dialog.getByLabel("密码", { exact: true }).fill("fixture123");
  await dialog.getByRole("button", { name: "进入我的影院" }).click();
  await expect(dialog).not.toBeVisible();
  await expect(page.getByText("4 维协同模型")).toBeVisible();
  expect(reads).toEqual([1, 0, 2]);
});
