import {
  test,
  expect,
  type Page,
  type APIRequestContext,
} from "@playwright/test";
import { randomUUID } from "node:crypto";
test.beforeEach(async ({ page }) => {
  page.on("pageerror", (error) => {
    throw error;
  });
});
const password = "E2e-user-password-842!";
async function mutation(
  request: APIRequestContext,
  path: string,
  method: string,
  data?: unknown,
) {
  const session = await (await request.get("/api/session")).json();
  const response = await request.fetch(`/api${path}`, {
    method,
    headers: { "X-XSRF-TOKEN": session.csrfToken },
    ...(data === undefined ? {} : { data }),
  });
  expect(response.ok(), await response.text()).toBeTruthy();
  return response;
}
async function login(
  request: APIRequestContext,
  username: string,
  secret = password,
) {
  const session = await (await request.get("/api/session")).json();
  const response = await request.post("/api/auth/login", {
    headers: { "X-XSRF-TOKEN": session.csrfToken },
    form: { username, password: secret },
  });
  expect(response.ok()).toBeTruthy();
}
async function register(request: APIRequestContext) {
  const username = `browser_${randomUUID().replaceAll("-", "").slice(0, 14)}`;
  await mutation(request, "/auth/register", "POST", {
    username,
    displayName: "自动验收影迷",
    password,
  });
  await login(request, username);
  return username;
}
async function noOverflow(page: Page) {
  expect(
    await page.evaluate(
      () => document.documentElement.scrollWidth <= window.innerWidth + 1,
    ),
  ).toBeTruthy();
}
test("游客组合筛选、专题与外部海报代理", async ({ page }) => {
  const request = page.request;
  const poster = await request.get("/images/catalog/proxy-check.svg");
  expect(poster.status()).toBe(200);
  expect(await poster.text()).toContain("CineMatch catalog proxy fixture");
  await page.goto("/");
  await expect(page.getByRole("region", { name: "电影专题" })).toBeVisible();
  await page.getByLabel("起始年份", { exact: true }).fill("1990");
  await page.getByLabel("结束年份", { exact: true }).fill("2020");
  await page.getByLabel("片库时长筛选").selectOption("120");
  const response = page.waitForResponse(
    (r) =>
      r.url().includes("/api/movies?") && r.url().includes("yearFrom=1990"),
  );
  await page.getByRole("button", { name: "应用筛选", exact: true }).click();
  const data = await (await response).json();
  expect(data.items.length).toBeGreaterThan(0);
  for (const movie of data.items) {
    expect(movie.releaseYear).toBeGreaterThanOrEqual(1990);
    expect(movie.releaseYear).toBeLessThanOrEqual(2020);
    expect(movie.runtime).toBeLessThanOrEqual(120);
  }
  await expect(page.locator(".movie-card")).toHaveCount(data.items.length);
  await noOverflow(page);
  await page.reload();
  await expect(page.getByLabel("起始年份", { exact: true })).toHaveValue(
    "1990",
  );
});
test("注册、评分、分页片单撤销与个人中心", async ({ page }) => {
  let stateReads = 0;
  page.on("request", (r) => {
    if (r.url().endsWith("/api/me/library/state")) stateReads++;
  });
  const username = `signup_${randomUUID().replaceAll("-", "").slice(0, 14)}`;
  await page.goto("/");
  await page
    .locator("header")
    .getByRole("button", { name: "登录 / 注册" })
    .click();
  const auth = page.locator("dialog.auth-dialog[open]");
  await auth.getByRole("button", { name: "创建账号", exact: true }).click();
  await auth.getByLabel("怎么称呼你").fill("我的电影时光");
  await auth.getByLabel("账号", { exact: true }).fill(username);
  await auth.getByLabel("密码", { exact: true }).fill(password);
  await auth.getByRole("button", { name: "开始我的观影旅程" }).click();
  await expect(auth).not.toBeVisible();
  await expect(page.getByLabel("账户菜单")).toBeVisible();
  await page.goto("/movie/1");
  await page.getByRole("button", { name: "5 星", exact: true }).click();
  await page
    .getByLabel("我的短评", { exact: true })
    .fill("这一段旅程值得重看。");
  await page.getByRole("button", { name: "保存观影记录" }).click();
  await expect(
    page.getByText("评分已保存，也为你标记了「看过」"),
  ).toBeVisible();
  await page.goto("/library");
  await expect(page.locator(".shelf-row")).toHaveCount(1);
  await page
    .getByRole("button", { name: "移出《星际穿越》", exact: true })
    .click();
  await expect(page.locator(".shelf-row")).toHaveCount(0);
  await page.getByRole("button", { name: "撤销上一次操作" }).click();
  await expect(page.locator(".shelf-row")).toHaveCount(1);
  // One read for login and each of the two document navigations, none for the
  // review, removal or undo writes. Ordered pages are loaded independently.
  expect(stateReads).toBe(3);
  await page.getByRole("button", { name: "编辑《星际穿越》评分" }).click();
  await expect(page.locator("dialog[open]").getByLabel("我的短评")).toHaveValue(
    "这一段旅程值得重看。",
  );
  await page.getByLabel("关闭评分编辑").click();
  await page.goto("/profile");
  await expect(
    page.getByText("这一段旅程值得重看。", { exact: true }),
  ).toBeVisible();
  await expect(
    page.getByRole("heading", { name: "推荐效果观察" }),
  ).toBeVisible();
  await noOverflow(page);
});
test("详情页选择片单可重试，新片单和首部电影仅提交一次", async ({ page }) => {
  await register(page.request);
  await page.goto("/movie/1");
  const writes: string[] = [];
  const root = "/api/me/collections";
  await page.route(
    "**/api/me/collections/choices",
    (route) =>
      route.fulfill({ status: 503, json: { message: "暂时无法读取片单" } }),
    { times: 1 },
  );
  page.on("request", (request) => {
    const path = new URL(request.url()).pathname;
    if (path.startsWith(root) && request.method() === "POST") writes.push(path);
  });
  const open = page.getByRole("button", { name: "收进自定义片单" });
  await open.click();
  const dialog = page.getByRole("dialog", { name: "收进自定义片单" });
  const submit = dialog.getByRole("button", { name: "加入片单" });
  await expect(dialog.getByRole("alert")).toContainText("暂时无法读取片单");
  await expect(submit).toBeDisabled();
  await dialog.getByRole("button", { name: "重试" }).click();
  await dialog.getByLabel("新片单名称").fill("重看周末");
  await submit.click();
  await expect(dialog).not.toBeVisible();
  expect(writes).toEqual([root + "/with-movies"]);
  const [shelf] = await (await page.request.get(root)).json();
  expect(shelf.movieCount).toBe(1);
  await open.click();
  await expect(dialog.getByLabel("选择片单")).toHaveValue(shelf.id);
  await submit.click();
  await expect(dialog).not.toBeVisible();
  expect(writes).toEqual([
    root + "/with-movies",
    root + "/" + shelf.id + "/movies",
  ]);
  const detail = await (await page.request.get(root + "/" + shelf.id)).json();
  expect(detail.total).toBe(1);
  expect(detail.items[0].movie.id).toBe(1);
});

test("备注冲突保留草稿，可采用最新内容或明确覆盖", async ({ page }) => {
  await register(page.request);
  const shelf = await (
    await mutation(page.request, "/me/collections/with-movies", "POST", {
      name: "共同编辑",
      movieIds: [1],
    })
  ).json();
  const path = "/me/collections/" + shelf.id + "/movies/1";
  await page.goto("/collections/" + shelf.id);
  const row = page.locator(".collection-movie-row");
  const note = row.locator("textarea");
  const save = row.getByRole("button", { name: "保存备注" });
  for (const other of ["另一页的修改", "第二次修改"]) {
    await note.fill("我的草稿");
    await mutation(page.request, path, "PUT", { note: other });
    await save.click();
    await expect(row.getByRole("alert")).toContainText(other);
    await expect(note).toHaveValue("我的草稿");
    if (other === "另一页的修改") {
      await row.getByRole("button", { name: "使用最新备注" }).click();
      await expect(note).toHaveValue(other);
      await expect(save).toBeDisabled();
    }
  }
  await row.getByRole("button", { name: "用我的草稿覆盖" }).click();
  await expect(save).toBeDisabled();
  await page.reload();
  await expect(note).toHaveValue("我的草稿");
  await noOverflow(page);
});

test("自定义片单创建、备注、排序、封面、导出与深层刷新", async ({ page }) => {
  const request = page.request;
  await register(request);
  await page.goto("/collections");
  await page.getByRole("button", { name: "新建片单", exact: true }).click();
  const editor = page.locator("dialog[open]");
  await editor.getByLabel("片单名称").fill("周末的电影夜");
  await editor.getByLabel("片单介绍").fill("为想重看的故事留一个位置。");
  await editor.getByRole("button", { name: "保存片单" }).click();
  await expect(page).toHaveURL(/\/collections\//);
  await page.getByRole("button", { name: "添加电影", exact: true }).click();
  const search = page.locator("dialog[open]");
  await expect(search.locator(".collection-search-results label")).toHaveCount(
    12,
  );
  await search.locator('input[type="checkbox"]').nth(0).check();
  await search.locator('input[type="checkbox"]').nth(1).check();
  await search.getByRole("button", { name: "加入 2 部电影" }).click();
  await expect(page.locator(".collection-movie-row")).toHaveCount(2);
  const first = page.locator(".collection-movie-row").first();
  const second = page.locator(".collection-movie-row").nth(1);
  const path = "/me" + new URL(page.url()).pathname;
  let detailReads = 0;
  page.on("request", (r) => {
    if (r.method() === "GET" && new URL(r.url()).pathname === "/api" + path)
      detailReads++;
  });
  const title = await first.locator("h2").innerText();
  await second.locator("textarea").fill("另一部尚未保存的备注");
  await first.locator("textarea").fill("配上爆米花，重看最爱的场景。");
  await first.getByRole("button", { name: "保存备注" }).click();
  await expect(first.locator("textarea")).toBeEnabled();
  await expect(second.locator("textarea")).toHaveValue("另一部尚未保存的备注");
  // Another tab edits the name while this page still shows the old metadata.
  await mutation(request, path, "PUT", {
    name: "新的片单名称",
    description: "修改后",
  });
  await first.getByRole("button", { name: "设为封面" }).click();
  await expect(first.getByRole("button", { name: "当前封面" })).toBeVisible();
  await expect(
    page.getByRole("heading", { name: "新的片单名称" }),
  ).toBeVisible();
  // Changing the text must likewise preserve a newer cover from another tab.
  await page.getByRole("button", { name: "编辑片单" }).click();
  await editor.getByLabel("片单名称").fill("周末电影重看");
  const movieId = Number(
    (await second.locator("a").first().getAttribute("href"))?.split("/").pop(),
  );
  await mutation(request, path + "/cover", "PUT", { movieId });
  await editor.getByRole("button", { name: "保存片单" }).click();
  await expect(
    page.getByRole("heading", { name: "周末电影重看" }),
  ).toBeVisible();
  await expect(second.getByRole("button", { name: "当前封面" })).toBeDisabled();
  expect(detailReads).toBe(0);
  await first.getByRole("button", { name: `下移《${title}》` }).click();
  await expect(
    page.locator(".collection-movie-row").nth(1).locator("h2"),
  ).toHaveText(title);
  await expect(first.locator("textarea")).toHaveValue("另一部尚未保存的备注");
  expect(detailReads).toBe(1);
  const download = page.waitForEvent("download");
  await page.getByRole("button", { name: "导出 JSON" }).click();
  expect((await download).suggestedFilename()).toMatch(
    /^cinematch-collection-.*\.json$/,
  );
  await page.reload();
  await expect(first.locator("textarea")).toHaveValue("");
  await expect(
    page.locator(".collection-movie-row").nth(1).locator("textarea"),
  ).toHaveValue("配上爆米花，重看最爱的场景。");
  await noOverflow(page);
  await page.screenshot({
    path: `test-results/collections-${test.info().project.name}.png`,
    fullPage: true,
  });
});
test("推荐曝光、筛选、下一组以及停止记录", async ({ page }) => {
  const request = page.request;
  await register(request);
  const response = page.waitForResponse("**/api/recommendations/page**");
  const event = page.waitForResponse("**/api/me/recommendation-exposures");
  await page.goto("/picks");
  await expect(page.locator(".movie-card")).toHaveCount(12);
  const { picks: initialPicks } = await (await response).json();
  await page
    .locator(".movie-card")
    .first()
    .evaluate((element) =>
      element.scrollIntoView({ block: "end", behavior: "instant" }),
    );
  const exposed = await event;
  expect(exposed.ok()).toBeTruthy();
  const batch = exposed.request().postDataJSON();
  expect(batch.requestId).toBe(initialPicks[0].requestId);
  expect(batch.movieIds).toEqual(
    expect.arrayContaining([
      initialPicks[0].movie.id,
      initialPicks[1].movie.id,
    ]),
  );
  expect(new Set(batch.movieIds).size).toBe(batch.movieIds.length);
  expect(batch.movieIds).not.toContain(initialPicks.at(-1).movie.id);
  const firstIds = await page
    .locator(".movie-card .poster-link")
    .evaluateAll((nodes) => nodes.map((n) => n.getAttribute("href")));
  await page.getByRole("button", { name: "换一组", exact: true }).click();
  await expect(page.locator(".movie-card")).toHaveCount(6);
  const secondIds = await page
    .locator(".movie-card .poster-link")
    .evaluateAll((nodes) => nodes.map((n) => n.getAttribute("href")));
  expect(secondIds.every((id) => !firstIds.includes(id))).toBeTruthy();
  await page.goto("/profile");
  const toggle = page.getByRole("checkbox", {
    name: "允许记录新的推荐曝光与互动",
  });
  await toggle.uncheck();
  await expect(toggle).not.toBeChecked();
  const picks = await (await request.get("/api/recommendations")).json();
  expect(
    picks.every(
      (pick: { requestId: string | null }) => pick.requestId === null,
    ),
  ).toBeTruthy();
});
test("过期会话清理私人状态并可重新登录", async ({ page }) => {
  const request = page.request;
  const username = await register(request);
  await mutation(request, "/me/library/1", "PUT", { status: "WATCHLIST" });
  await page.goto("/library");
  await expect(page.locator(".shelf-row")).toHaveCount(1);
  // Expire the server session without updating the SPA, as another tab could do.
  await mutation(request, "/auth/logout", "POST");
  await page
    .getByRole("button", { name: "移出《星际穿越》", exact: true })
    .click();
  const auth = page.locator("dialog.auth-dialog[open]");
  await expect(auth).toBeVisible();
  await expect(page.locator(".shelf-row")).toHaveCount(0);
  await auth.getByLabel("账号", { exact: true }).fill(username);
  await auth.getByLabel("密码", { exact: true }).fill(password);
  await auth.getByRole("button", { name: "进入我的影院" }).click();
  await expect(auth).not.toBeVisible();
  await expect(page.locator(".shelf-row")).toHaveCount(1);
});
test("管理员维护专题并查看真实指标空值语义", async ({ page }) => {
  const request = page.request;
  await login(request, "e2e_admin", "E2e-only-password-842!");
  await page.goto("/admin");
  await page.getByRole("button", { name: "首页专题", exact: true }).click();
  await page.getByRole("button", { name: "新建专题" }).click();
  await page
    .getByLabel("专题名称", { exact: true })
    .fill(`自动验收专题-${test.info().project.name}`);
  await page.getByLabel("一句话介绍").fill("动画与轻松的周末。");
  await page.getByLabel("电影类型", { exact: true }).selectOption("动画");
  await page.getByRole("button", { name: "保存专题" }).click();
  await expect(
    page.locator(".topic-admin-list").getByRole("heading", {
      name: `自动验收专题-${test.info().project.name}`,
    }),
  ).toBeVisible();
  await page.getByRole("button", { name: "推荐观察", exact: true }).click();
  await expect(
    page.getByRole("heading", { name: "推荐效果观察" }),
  ).toBeVisible();
  await expect(page.getByText(/这是行为观察/)).toBeVisible();
  await noOverflow(page);
});

test("切换账号后延迟响应不能恢复前一用户的片单", async ({ page }) => {
  const request = page.request;
  await register(request);
  await mutation(request, "/me/collections", "POST", {
    name: "前一个账号的私密片单",
    description: "",
  });
  await page.goto("/");
  await expect(page.locator(".movie-card")).toHaveCount(12);
  let release!: () => void;
  let captured!: () => void;
  const gate = new Promise<void>((resolve) => {
    release = resolve;
  });
  const started = new Promise<void>((resolve) => {
    captured = resolve;
  });
  await page.route(
    "**/api/me/collections",
    async (route) => {
      const response = await route.fetch();
      captured();
      await gate;
      await route.fulfill({ response }).catch(() => {});
    },
    { times: 1 },
  );
  await page.getByRole("link", { name: "我的片单", exact: true }).click();
  await page.getByRole("link", { name: /自定义片单/ }).click();
  await started;
  await page.getByLabel("账户菜单").click();
  await page.getByRole("button", { name: "退出登录", exact: true }).click();
  await expect(
    page.locator("header").getByRole("button", { name: "登录 / 注册" }),
  ).toBeVisible();
  const second = await register(request);
  await page
    .locator("header")
    .getByRole("button", { name: "登录 / 注册" })
    .click();
  const auth = page.locator("dialog.auth-dialog[open]");
  await auth.getByLabel("账号", { exact: true }).fill(second);
  await auth.getByLabel("密码", { exact: true }).fill(password);
  await auth.getByRole("button", { name: "进入我的影院" }).click();
  await expect(auth).not.toBeVisible();
  release();
  await expect(
    page.getByText("前一个账号的私密片单", { exact: true }),
  ).toHaveCount(0);
  await expect(
    page.getByRole("button", { name: "新建片单", exact: true }),
  ).toBeVisible();
  await page.reload();
  await expect(
    page.getByText("前一个账号的私密片单", { exact: true }),
  ).toHaveCount(0);
});

test("管理员可隐藏并恢复电影，永久删除需要二次确认", async ({ page }) => {
  const request = page.request;
  await login(request, "e2e_admin", "E2e-only-password-842!");
  const title = "测试展示" + randomUUID().slice(0, 6);
  await mutation(request, "/admin/movies", "POST", {
    title,
    originalTitle: title,
    releaseYear: 2025,
    genres: "剧情,灾难",
    runtime: 90,
    rating: 8,
    ratingCount: 0,
    director: "导演",
    country: "中国",
    synopsis: "管理测试用电影",
    posterUrl: "/images/placeholder.svg",
    backdropUrl: "/images/placeholder.svg",
    featured: false,
  });
  const url = "/api/movies?" + new URLSearchParams({ q: title, genre: "灾难" });
  const results = async () => (await (await request.get(url)).json()).items;
  const [{ id }] = await results();
  await page.goto("/admin");
  await page.getByLabel("管理片库搜索").fill(title);
  await page.getByLabel("执行管理搜索").click();
  const hide = page.getByRole("button", { name: `隐藏《${title}》` });
  await hide.click();
  await expect(hide).toHaveCount(0);
  expect(await results()).toHaveLength(0);
  await page.getByRole("button", { name: "已隐藏", exact: true }).click();
  const remove = page.getByRole("button", { name: `永久删除《${title}》` });
  await remove.click();
  const dialog = page.getByRole("dialog");
  await dialog.getByRole("button", { name: "取消" }).click();
  await page.getByRole("button", { name: `恢复展示《${title}》` }).click();
  await expect(remove).toHaveCount(0);
  expect((await results())[0].id).toBe(id);
  await page.getByRole("button", { name: "展示中", exact: true }).click();
  await hide.click();
  await expect(hide).toHaveCount(0);
  await page.getByRole("button", { name: "已隐藏", exact: true }).click();
  await remove.click();
  await dialog.getByRole("button", { name: "确认永久删除" }).click();
  await expect(dialog).not.toBeVisible();
  expect((await request.get(`/api/movies/${id}`)).status()).toBe(404);
  await noOverflow(page);
});

test("模型版本按单片评分人数展示分布，兼容旧版本和失败任务", async ({
  page,
}) => {
  await login(page.request, "e2e_admin", "E2e-only-password-842!");
  const legacy = {
    id: randomUUID(),
    dataset: "legacy",
    status: "READY",
    active: false,
    createdAt: new Date().toISOString(),
    iteration: 15,
    parameters: { rank: 16, iterations: 15, regularization: 0.1, seed: 42 },
    summary: { ratings: 80, mappedItems: 6, trainingMillis: 512 },
  };
  const current = {
    ...legacy,
    id: randomUUID(),
    dataset: "latest",
    active: true,
    summary: {
      ...legacy.summary,
      mappedSupport: {
        oneToFour: 2,
        fiveToNine: 2,
        tenToNineteen: 0,
        twentyPlus: 2,
        median: 6.5,
      },
    },
  };
  const failed = {
    ...legacy,
    id: randomUUID(),
    dataset: "failed",
    status: "FAILED",
    summary: {},
    error: "训练失败样例",
  };
  await page.route("**/api/admin/recommender/models", (route) =>
    route.fulfill({ json: [current, legacy, failed] }),
  );
  await page.goto("/admin");
  await page.getByRole("button", { name: "推荐模型", exact: true }).click();
  const versions = page.locator(".model-version");
  const distribution = versions
    .filter({ hasText: "latest" })
    .getByRole("figure");
  await expect(distribution).toContainText("中位数 6.5 人");
  await expect(distribution.locator("dt")).toHaveText([
    "1–4 人",
    "5–9 人",
    "10–19 人",
    "20 人及以上",
  ]);
  await expect(distribution.locator("dd")).toHaveText([
    "2 部",
    "2 部",
    "0 部",
    "2 部",
  ]);
  await expect(versions.filter({ hasText: "legacy" })).toContainText(
    "该版本未记录单片评分人数分布",
  );
  await expect(versions.filter({ hasText: "训练失败样例" })).toHaveCount(1);
  await expect(versions.getByRole("figure")).toHaveCount(1);
  await noOverflow(page);
});

test("训练版本启用、观影指纹与即时协同推荐", async ({ page }, testInfo) => {
  test.setTimeout(90000);
  const request = page.request;
  const films = (await (await request.get("/api/movies?size=8")).json()).items;
  for (let i = 0; i < 5; i++) {
    await register(request);
    for (let j = 0; j < films.length; j++)
      await mutation(request, `/me/reviews/${films[j].id}`, "PUT", {
        stars: 1 + ((i + j) % 5),
        body: "",
      });
    await mutation(request, "/auth/logout", "POST");
  }
  await login(request, "e2e_admin", "E2e-only-password-842!");
  await page.goto("/admin");
  await page.getByRole("button", { name: "推荐模型", exact: true }).click();
  await page.getByLabel("向量维度", { exact: true }).fill("2");
  await page.getByLabel("迭代次数", { exact: true }).fill("2");
  await page.getByRole("button", { name: "开始训练", exact: true }).click();
  const version = page.locator(".model-version").first();
  await expect(version.getByText("训练完成", { exact: true })).toBeVisible({
    timeout: 25000,
  });
  await expect(version.getByRole("figure")).toContainText(
    "训练时每部映射电影的评分人数",
  );
  await version
    .getByRole("button", { name: "启用此版本", exact: true })
    .click();
  await expect(version.getByText("当前启用", { exact: true })).toBeVisible();
  const model = (
    await (await request.get("/api/admin/recommender/models")).json()
  ).find((m: { active: boolean }) => m.active);
  await noOverflow(page);
  await page.screenshot({
    path: testInfo.outputPath("models.png"),
    fullPage: true,
  });
  await mutation(request, "/auth/logout", "POST");
  await register(request);
  await page.goto("/picks");
  await expect(
    page.getByRole("region", { name: "推荐实验室", exact: true }),
  ).toBeVisible();
  await page.getByRole("button", { name: "建立我的观影指纹" }).click();
  for (let i = 0; i < 3; i++) {
    const first = page.locator(".taste-movie").first();
    await expect(first).toBeVisible();
    await first.click();
    const dialog = page.getByRole("dialog", { name: /.*/ }).filter({
      has: page.getByRole("button", { name: "保存评分", exact: true }),
    });
    await expect(dialog).toBeVisible();
    await dialog
      .getByRole("button", { name: `${i + 3} 星`, exact: true })
      .click();
    await dialog.getByRole("button", { name: "保存评分", exact: true }).click();
    await expect(dialog).not.toBeVisible();
    await expect(page.locator(".lab-fingerprint-caption strong")).toContainText(
      `${i + 1} 部已评分`,
    );
    await expect(page.locator(".taste-progress")).toContainText(
      i === 2 ? "协同模型已参与推荐" : `已评分 ${i + 1} / 3 部`,
    );
  }
  const picks = await (await request.get("/api/recommendations")).json();
  expect(picks[0].engine).toBe("als-hybrid");
  expect(picks[0].modelVersion).toBe(model.id);
  await expect(page.locator(".lab-radar-data")).toHaveCount(1);
  await expect(page.locator(".lab-radar-count").first()).toContainText("部");
  await page.getByRole("button", { name: "收起选片", exact: true }).click();
  await noOverflow(page);
  await expect(page.locator(".toast-message")).not.toBeVisible();
  await page
    .locator(".recommendation-lab")
    .screenshot({ path: testInfo.outputPath("recommendation-lab.png") });
  await mutation(request, "/auth/logout", "POST");
  await login(request, "e2e_admin", "E2e-only-password-842!");
  await mutation(request, "/admin/recommender/disable", "POST");
  await mutation(request, `/admin/recommender/models/${model.id}`, "DELETE");
});

test("片单资料按字段合并，同一字段冲突时保留草稿并再次核对", async ({
  page,
}) => {
  await register(page.request);
  const shelf = await (
    await mutation(page.request, "/me/collections", "POST", {
      name: "原名称",
      description: "原介绍",
    })
  ).json();
  const path = "/me/collections/" + shelf.id + "/details";
  await page.goto("/collections/" + shelf.id);
  const edit = page.getByRole("button", { name: "编辑片单" });
  const dialog = page.getByRole("dialog", { name: "编辑片单" });
  const title = dialog.getByLabel("片单名称");
  const intro = dialog.getByLabel("片单介绍");
  const save = dialog.getByRole("button", { name: "保存片单" });
  await edit.click();
  await intro.fill("我的介绍");
  await mutation(page.request, path, "PUT", {
    name: "另一页的名称",
    description: "原介绍",
  });
  await save.click();
  await expect(dialog).not.toBeVisible();
  await expect(
    page.getByRole("heading", { name: "另一页的名称" }),
  ).toBeVisible();
  await expect(page.getByText("我的介绍")).toBeVisible();

  await edit.click();
  await title.fill("我的名称");
  await intro.fill("第二版介绍");
  await mutation(page.request, path, "PUT", {
    name: "远端名称",
    description: "远端介绍",
  });
  await save.click();
  await expect(dialog.getByRole("alert")).toContainText("其他页面修改");
  await expect(title).toHaveValue("我的名称");
  await expect(intro).toHaveValue("第二版介绍");
  await expect(save).toBeDisabled();
  await dialog.getByRole("button", { name: "使用最新介绍" }).click();
  await expect(intro).toHaveValue("远端介绍");
  await expect(save).toBeDisabled();
  await dialog.getByRole("button", { name: "保留我的名称" }).click();
  await mutation(page.request, path, "PUT", {
    name: "第三次修改",
    description: "远端介绍",
  });
  await save.click();
  await expect(dialog).toContainText("第三次修改");
  await dialog.getByRole("button", { name: "保留我的名称" }).click();
  await save.click();
  await expect(dialog).not.toBeVisible();
  await page.reload();
  await expect(page.getByRole("heading", { name: "我的名称" })).toBeVisible();
  await expect(page.getByText("远端介绍")).toBeVisible();
  await noOverflow(page);
});
