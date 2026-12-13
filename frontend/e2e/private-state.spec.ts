import { expect, test } from "@playwright/test";
import { randomUUID } from "node:crypto";
import { registerViewer, original, otherDevice } from "./fixtures/viewer";

test.beforeEach(registerViewer);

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
  // Keep interception active while the film and independent review requests start.
  let libraryReads = 0;
  await page.route("**/api/me/library/state", (route) => {
    if (++libraryReads === 1)
      return route.fulfill({ status: 500, json: { message: "片单读取失败" } });
    return route.continue();
  });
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
  expect(libraryReads).toBe(2);

  await page.route("**/api/me/library/1", (route) =>
    route.fulfill({ status: 401, json: { message: "请先登录" } }),
  );
  await page.getByRole("button", { name: "想看", exact: true }).click();
  await expect(page.getByRole("dialog")).toBeVisible();
  await expect(page.getByLabel("账户菜单")).toHaveCount(0);
  await expect(body).toHaveCount(0);
});

test("另一标签页退出再换号，先清空推荐与指纹，旧会话响应不能覆盖新账号", async ({
  page,
  context,
}) => {
  await page.goto("/picks");
  const counts = page.locator(".lab-radar-count");
  await expect(counts.first()).toHaveText("1 部");
  await page.getByRole("button", { name: "换一组", exact: true }).click();
  await expect(page.getByText("第 2 组")).toBeVisible();
  await page
    .getByRole("button", { name: /^不再推荐《/ })
    .first()
    .click();
  const undo = page.getByRole("button", { name: "撤销隐藏" });
  await expect(undo).toBeVisible();
  await expect(page.getByText("第 2 组")).toBeVisible();

  const other = await context.newPage();
  await other.goto("/");
  await other.getByLabel("账户菜单").click();
  const exclusions: (string | null)[] = [];
  let checks = 0;
  page.on("request", (request) => {
    const url = new URL(request.url());
    if (url.pathname === "/api/session") checks++;
    if (url.pathname === "/api/recommendations/page")
      exclusions.push(url.searchParams.get("exclude"));
  });
  // Hold the real guest response until the second account has signed in.
  let release!: () => void;
  const gate = new Promise<void>((resolve) => (release = resolve));
  await page.route(
    "**/api/session",
    async (route) => {
      const response = await route.fetch();
      await gate;
      await route.fulfill({ response });
    },
    { times: 1 },
  );
  await other.getByRole("button", { name: "退出登录" }).click();
  await expect.poll(() => checks).toBe(1);
  await expect(page.getByLabel("账户菜单")).toHaveCount(0);
  await expect(page.locator(".movie-card")).toHaveCount(0);
  await expect(undo).toHaveCount(0);
  await expect(counts).toHaveCount(0);

  await other.getByRole("button", { name: "登录 / 注册" }).click();
  const dialog = other.getByRole("dialog");
  await dialog.getByRole("button", { name: "创建账号" }).click();
  await dialog.getByLabel("怎么称呼你").fill("另一位影迷");
  await dialog
    .getByLabel("账号", { exact: true })
    .fill(`tabs_${randomUUID().slice(0, 8)}`);
  await dialog.getByLabel("密码", { exact: true }).fill("Tabs-only-987!");
  await dialog.getByRole("button", { name: "开始我的观影旅程" }).click();
  await expect(dialog).not.toBeVisible();
  await expect(page.getByLabel("账户菜单")).toHaveText("另");
  release();
  await expect(page.getByText("第 1 组")).toBeVisible();
  await expect(page.getByRole("button", { name: "上一组" })).toBeDisabled();
  await expect(page.getByText("你的观影指纹，尚待点亮")).toBeVisible();
  await expect(undo).toHaveCount(0);
  expect(exclusions).toEqual([""]);
  expect(checks).toBe(2);

  // The receiving tab must have the renewed CSRF token as well.
  await page
    .getByRole("button", { name: /^想看《/ })
    .first()
    .click();
  await expect(page.getByText("已加入想看片单")).toBeVisible();
});

test("个人中心翻页只取短评，保存资料不会重新拉取片单", async ({ page }) => {
  const { csrfToken } = await (await page.request.get("/api/session")).json();
  for (let id = 2; id <= 7; id++) {
    await expect(
      await page.request.put(`/api/me/reviews/${id}`, {
        headers: { "X-XSRF-TOKEN": csrfToken },
        data: { stars: 3, body: `测试短评 ${id}` },
      }),
    ).toBeOK();
  }
  const counts = { state: 0, summary: 0, page: 0, session: 0 };
  page.on("request", (request) => {
    const path = new URL(request.url()).pathname;
    for (const key of ["state", "summary", "page"] as const)
      if (path === `/api/me/library/${key}`) counts[key]++;
    if (path === "/api/session") counts.session++;
  });
  await page.goto("/profile");
  await expect(page.locator(".review-notes article")).toHaveCount(6);
  await expect(page.locator(".profile-reviews")).toContainText("7 条");
  expect(counts).toEqual({ state: 1, summary: 1, page: 1, session: 1 });
  await page.getByRole("button", { name: "下一页" }).click();
  await expect(page.locator(".review-notes article")).toHaveCount(1);
  await page.getByLabel("昵称").fill("新昵称");
  await page.getByRole("button", { name: "保存个人资料" }).click();
  await expect(page.getByRole("heading", { name: /新昵称/ })).toBeVisible();
  expect(counts).toEqual({ state: 1, summary: 1, page: 2, session: 1 });
  await page.goto("/library");
  await expect(page.locator(".shelf-row")).toHaveCount(7);
  expect(counts.page).toBe(3);
});

test("不再推荐可独立重试，翻页和恢复最后一条不覆盖资料草稿", async ({
  page,
}) => {
  const { csrfToken } = await (await page.request.get("/api/session")).json();
  for (let id = 1; id <= 6; id++) {
    await expect(
      await page.request.put(`/api/me/feedback/${id}`, {
        headers: { "X-XSRF-TOKEN": csrfToken },
      }),
    ).toBeOK();
  }
  const reads: string[] = [];
  let profiles = 0;
  page.on("request", (request) => {
    if (request.method() !== "GET") return;
    const url = new URL(request.url());
    if (url.pathname === "/api/me/profile") profiles++;
    if (url.pathname.startsWith("/api/me/feedback"))
      reads.push(url.pathname + url.search);
  });
  await page.route(
    "**/api/me/feedback/page?**",
    (route) =>
      route.fulfill({ status: 503, json: { message: "列表读取失败" } }),
    { times: 1 },
  );
  await page.goto("/profile");
  const panel = page.getByRole("region", { name: /不再推荐/ });
  await expect(panel.getByRole("alert")).toContainText("列表读取失败");
  const nickname = page.getByLabel("昵称");
  await nickname.fill("尚未保存的新名字");
  await panel.getByRole("button", { name: "重新加载不再推荐列表" }).click();
  await expect(panel.locator(".hidden-movie")).toHaveCount(5);
  await expect(panel.getByRole("heading")).toContainText("6 部");
  await panel.getByRole("button", { name: "下一页" }).click();
  await expect(panel.locator(".hidden-movie")).toHaveCount(1);
  await panel.getByRole("button", { name: /恢复推荐《/ }).click();
  await expect(panel.getByRole("heading")).toContainText("5 部");
  await expect(panel.locator(".hidden-movie")).toHaveCount(5);
  await expect(panel.getByRole("button", { name: "下一页" })).toHaveCount(0);
  await expect(nickname).toHaveValue("尚未保存的新名字");
  expect(profiles).toBe(1);
  expect(reads).toEqual(
    [1, 1, 2, 1].map((p) => `/api/me/feedback/page?page=${p}&size=5`),
  );
});

test("观察开关随资料加载，写入失败会核对真实状态，读取失败可重试", async ({
  page,
}) => {
  const { csrfToken } = await (await page.request.get("/api/session")).json();
  const path = "/api/me/recommendation-settings";
  await expect(
    await page.request.put(path, {
      headers: { "X-XSRF-TOKEN": csrfToken },
      data: { enabled: false },
    }),
  ).toBeOK();
  let reads = 0;
  await page.route("**" + path, async (route) => {
    if (route.request().method() === "PUT")
      return route.fulfill({ status: 503, json: { message: "更新失败" } });
    if (++reads === 1)
      return route.fulfill({ status: 503, json: { message: "状态未知" } });
    return route.continue();
  });
  await page.goto("/profile");
  const panel = page.locator(".observation-settings");
  const toggle = panel.getByRole("checkbox");
  await expect(toggle).toBeEnabled();
  await expect(toggle).not.toBeChecked();
  expect(reads).toBe(0);
  await toggle.click();
  await expect(panel.getByRole("alert")).toContainText("状态未知");
  await expect(toggle).toHaveCount(0);
  await panel.getByRole("button", { name: "重试读取设置" }).click();
  await expect(toggle).toBeEnabled();
  await expect(toggle).not.toBeChecked();
  await toggle.click();
  await expect(panel.getByRole("alert")).toContainText("更新失败");
  await expect(toggle).not.toBeChecked();
  expect(reads).toBe(3);
});

test("片单单项更新无需整份重读，另一标签页同步且保留草稿", async ({
  page,
  context,
}) => {
  const second = await context.newPage();
  const reads = [0, 0];
  for (const [index, tab] of [page, second].entries()) {
    tab.on("request", (r) => {
      if (r.url().endsWith("/api/me/library/state")) reads[index]++;
    });
    await tab.goto("/movie/1");
    await expect(
      tab.getByRole("button", { name: "已看过", exact: true }),
    ).toBeEnabled();
  }
  const draft = second.getByLabel("我的短评", { exact: true });
  await expect(draft).toHaveValue(original);
  await draft.fill("留在第二个标签页");
  await page.getByRole("button", { name: "想看", exact: true }).click();
  for (const tab of [page, second])
    await expect(
      tab.getByRole("button", { name: "已加入想看", exact: true }),
    ).toBeEnabled();
  expect(reads).toEqual([1, 2]);
  await page.getByRole("button", { name: "5 星", exact: true }).click();
  await page.getByRole("button", { name: "保存观影记录" }).click();
  await expect(
    second.getByRole("button", { name: "已看过", exact: true }),
  ).toBeEnabled();
  await expect(draft).toHaveValue("留在第二个标签页");
  expect(reads).toEqual([1, 3]);
});

test("不支持跨标签通知时写入后重读，写入失败保留原状态", async ({ page }) => {
  await page.addInitScript(() => {
    Object.defineProperty(window, "BroadcastChannel", { value: undefined });
  });
  let reads = 0;
  page.on("request", (r) => {
    if (r.url().endsWith("/api/me/library/state")) reads++;
  });
  await page.goto("/movie/1");
  const watched = page.getByRole("button", { name: "已看过", exact: true });
  const watchlist = page.getByRole("button", { name: "想看", exact: true });
  await expect(watched).toBeEnabled();
  await page.route(
    "**/api/me/library/1",
    (route) =>
      route.fulfill({ status: 409, json: { message: "更新发生冲突" } }),
    { times: 1 },
  );
  await watchlist.click();
  await expect(page.getByText("更新发生冲突")).toBeVisible();
  await expect(watched).toBeEnabled();
  expect(reads).toBe(1);
  await watchlist.click();
  await expect(
    page.getByRole("button", { name: "已加入想看", exact: true }),
  ).toBeEnabled();
  expect(reads).toBe(2);
});

test("个人中心只重试失败的摘要，短评编辑器可在原窗口重试", async ({ page }) => {
  let archiveReads = 0;
  page.on("request", (r) => {
    if (new URL(r.url()).pathname === "/api/me/library/page") archiveReads++;
  });
  await page.route(
    "**/api/me/library/summary",
    (route) =>
      route.fulfill({ status: 503, json: { message: "摘要暂不可用" } }),
    { times: 1 },
  );
  await page.route(
    "**/api/me/reviews/1",
    (route) =>
      route.fulfill({ status: 503, json: { message: "短评暂不可用" } }),
    { times: 1 },
  );
  await page.goto("/profile");
  const edit = page.getByRole("button", { name: "编辑评分与短评" });
  await expect(edit).toBeVisible();
  await page.getByRole("button", { name: "重试加载观影记录" }).click();
  await expect(page.locator(".profile-reviews")).toContainText("1 条");
  expect(archiveReads).toBe(1);
  await edit.click();
  const dialog = page.getByRole("dialog");
  const save = dialog.getByRole("button", { name: "保存评分" });
  await expect(save).toBeDisabled();
  await dialog.getByRole("button", { name: "重试读取短评" }).click();
  await expect(dialog.getByLabel("我的短评")).toHaveValue(original);
  await expect(save).toBeEnabled();
});

for (const batch of [false, true]) {
  test(`${batch ? "片单页" : "详情页"}移出响应晚于另一页重新加入时不显示过期撤销`, async ({
    page,
    context,
  }) => {
    const second = await context.newPage();
    await second.goto("/movie/1");
    await expect(
      second.getByRole("button", { name: "已看过", exact: true }),
    ).toBeEnabled();
    await page.goto(batch ? "/library" : "/movie/1");

    // Commit the removal first, but hold its response until the peer's change
    // has been observed by this tab.
    let release!: () => void;
    let committed!: () => void;
    const gate = new Promise<void>((resolve) => (release = resolve));
    const removed = new Promise<void>((resolve) => (committed = resolve));
    await page.route(
      batch ? "**/api/me/library/batch" : "**/api/me/library/1",
      async (route) => {
        const response = await route.fetch();
        expect(response.ok()).toBeTruthy();
        committed();
        await gate;
        await route.fulfill({ response });
      },
    );
    const remove = page.getByRole("button", {
      name: batch ? "移出《星际穿越》" : "移出片单",
      exact: true,
    });
    await remove.click();
    await removed;
    const current = page.getByRole("button", {
      name: batch ? "标记看过《星际穿越》" : "已加入想看",
      exact: true,
    });
    try {
      await second.getByRole("button", { name: "想看", exact: true }).click();
      await expect(current).toBeVisible();
    } finally {
      release();
    }
    await expect(current).toBeEnabled();
    await expect(
      page.getByRole("button", { name: /撤销上一次操作|撤销移出片单/ }),
    ).toHaveCount(0);
  });
}

test("短评冲突后读取失败能保留草稿，再次提交仍然检查版本", async ({ page }) => {
  await page.goto("/movie/1");
  const draft = page.getByLabel("我的短评", { exact: true });
  const save = page.getByRole("button", { name: "保存观影记录" });
  await expect(draft).toHaveValue(original);
  await draft.fill("本地草稿");
  await otherDevice(page, "reviews/1", { stars: 2, body: "新的短评" });
  let fail = true;
  await page.route("**/api/me/reviews/1", (route) => {
    if (fail && route.request().method() === "GET") {
      fail = false;
      return route.fulfill({ status: 503, json: { message: "版本读取失败" } });
    }
    return route.continue();
  });
  await save.click();
  await expect(page.getByRole("alert")).toContainText("版本读取失败");
  await expect(save).toBeDisabled();
  await expect(draft).toHaveValue("本地草稿");
  await page.getByRole("button", { name: "重试加载短评" }).click();
  await expect(page.getByRole("alert")).toContainText("新的短评");
  await expect(save).toBeDisabled();
  await page.getByRole("button", { name: "保留我的草稿" }).click();
  await otherDevice(page, "reviews/1", { stars: 3, body: "又一次更新" });
  await save.click();
  await expect(page.getByRole("alert")).toContainText("又一次更新");
  await expect(draft).toHaveValue("本地草稿");
  await page.getByRole("button", { name: "保留我的草稿" }).click();
  await save.click();
  await expect(page.locator(".community-reviews")).toContainText("本地草稿");
  await draft.fill("保存后的再次编辑");
  await save.click();
  await expect(page.locator(".community-reviews")).toContainText(
    "保存后的再次编辑",
  );
});

test("短评编辑器拒绝过期删除，采用新记录后要重新确认", async ({ page }) => {
  await page.goto("/profile");
  await page.getByRole("button", { name: "编辑评分与短评" }).click();
  const editor = page.getByRole("dialog");
  const draft = editor.getByLabel("我的短评");
  await expect(draft).toHaveValue(original);
  await draft.fill("个人中心的草稿");
  await editor.getByRole("button", { name: "删除评分与短评" }).click();
  await otherDevice(page, "reviews/1", { stars: 1, body: "保留新的文字" });
  const confirm = editor.getByRole("button", { name: "确认删除评分" });
  await confirm.click();
  await expect(editor.getByRole("alert")).toContainText("保留新的文字");
  await expect(draft).toHaveValue("个人中心的草稿");
  await expect(confirm).toHaveCount(0);
  await editor.getByRole("button", { name: "使用最新记录" }).click();
  await expect(draft).toHaveValue("保留新的文字");
  await expect(
    editor.getByRole("button", { name: "1 星", exact: true }),
  ).toHaveAttribute("aria-pressed", "true");
  await editor.getByRole("button", { name: "删除评分与短评" }).click();
  await confirm.click();
  await expect(editor).not.toBeVisible();
  expect(
    (await (await page.request.get("/api/me/reviews/1")).json()).stars,
  ).toBe(0);
});

for (const batch of [false, true]) {
  test(`${batch ? "片单页" : "详情页"}撤销前再次核对其他设备更新的状态`, async ({
    page,
  }) => {
    await page.goto(batch ? "/library" : "/movie/1");
    await page
      .getByRole("button", {
        name: batch ? "移出《星际穿越》" : "移出片单",
        exact: true,
      })
      .click();
    const undo = page.getByRole("button", {
      name: batch ? "撤销上一次操作" : "撤销移出片单",
    });
    await expect(undo).toBeEnabled();
    await otherDevice(page, "library/1", { status: "WATCHLIST" });
    await undo.click();
    await expect(
      page.getByText("片单状态已改变，无法撤销本次操作"),
    ).toBeVisible();
    await expect(undo).toHaveCount(0);
    await expect(
      page.getByRole("button", {
        name: batch ? "标记看过《星际穿越》" : "已加入想看",
        exact: true,
      }),
    ).toBeEnabled();
    const state = await (
      await page.request.get("/api/me/library/state")
    ).json();
    expect(state.entries).toEqual([{ movieId: 1, status: "WATCHLIST" }]);
  });
}

test("跨页通知集中到达时合并摘要重读，忽略过期错误并显示最新状态", async ({
  page,
}) => {
  await page.goto("/movie/1");
  await expect(
    page.getByRole("button", { name: "已看过", exact: true }),
  ).toBeEnabled();
  const draft = page.getByLabel("我的短评", { exact: true });
  await expect(draft).toHaveValue(original);
  await draft.fill("还没写完");
  let release!: () => void;
  const gate = new Promise<void>((resolve) => (release = resolve));
  let reads = 0;
  await page.route("**/api/me/library/state", async (route) => {
    if (++reads === 1) {
      await gate;
      await route.fulfill({ status: 503, json: { message: "过期错误" } });
    } else await route.continue();
  });
  async function send(count: number) {
    await page.evaluate(async (n) => {
      const writer = new BroadcastChannel("cinematch-library");
      const observer = new BroadcastChannel("cinematch-library");
      const received = new Promise<void>((resolve) => {
        observer.onmessage = () => {
          if (--n === 0) resolve();
        };
      });
      for (let i = 0; i < n; i++) writer.postMessage("changed");
      await received;
      writer.close();
      observer.close();
    }, count);
  }
  await send(1);
  await expect.poll(() => reads).toBe(1);
  try {
    await otherDevice(page, "library/1", { status: "WATCHLIST" });
    await send(8);
  } finally {
    release();
  }
  await expect(
    page.getByRole("button", { name: "已加入想看", exact: true }),
  ).toBeEnabled();
  await expect(draft).toHaveValue("还没写完");
  await expect(page.getByText("过期错误")).toHaveCount(0);
  expect(reads).toBe(2);
});

test("短评读取超时后允许重试，晚到的响应不会覆盖输入", async ({ page }) => {
  await page.clock.install();
  let release!: () => void;
  const gate = new Promise<void>((resolve) => (release = resolve));
  await page.route(
    "**/api/me/reviews/1",
    async (route) => {
      await gate;
      await route.fulfill({
        status: 200,
        headers: { "X-Review-Version": "stale" },
        json: { movieId: 1, stars: 1, body: "过时的记录" },
      });
    },
    { times: 1 },
  );
  const started = page.waitForRequest("**/api/me/reviews/1");
  await page.goto("/movie/1");
  await started;
  const draft = page.getByLabel("我的短评", { exact: true });
  await expect(draft).toBeDisabled();
  await page.clock.fastForward(16000);
  await expect(page.getByRole("alert")).toContainText("请求超时");
  await page.getByRole("button", { name: "重试加载短评" }).click();
  await expect(draft).toHaveValue(original);
  await draft.fill("重试后的输入");
  release();
  await expect(draft).toHaveValue("重试后的输入");
});

test("片单摘要超时可独立恢复，保留身份和短评", async ({ page }) => {
  await page.clock.install();
  let release!: () => void;
  const gate = new Promise<void>((resolve) => (release = resolve));
  await page.route(
    "**/api/me/library/state",
    async (route) => {
      await gate;
      await route.fulfill({ status: 503, json: { message: "迟到的错误" } });
    },
    { times: 1 },
  );
  const started = page.waitForRequest("**/api/me/library/state");
  await page.goto("/movie/1");
  await started;
  await page.clock.fastForward(16000);
  await expect(page.getByRole("alert")).toContainText("请求超时");
  await expect(page.getByLabel("账户菜单")).toBeVisible();
  const draft = page.getByLabel("我的短评", { exact: true });
  await expect(draft).toHaveValue(original);
  await draft.fill("只重读片单");
  await page.getByRole("button", { name: "重试加载片单" }).click();
  await expect(
    page.getByRole("button", { name: "已看过", exact: true }),
  ).toBeEnabled();
  release();
  await expect(page.getByRole("alert")).toHaveCount(0);
  await expect(draft).toHaveValue("只重读片单");
});
