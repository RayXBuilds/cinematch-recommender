import { expect, test, type Page } from "@playwright/test";
import { registerViewer, original, otherDevice } from "./fixtures/viewer";

test.beforeEach(registerViewer);

async function hold(page: Page, path: string) {
  let release!: () => void;
  const gate = new Promise<void>((resolve) => (release = resolve));
  let intercepted!: () => void;
  const started = new Promise<void>((resolve) => (intercepted = resolve));
  let first = true;
  // Keep routing installed for concurrent requests and retries. Wait for the
  // actual interception, since request events can fire before a route runs.
  await page.route(path, async (route) => {
    if (!first) return route.continue();
    first = false;
    intercepted();
    await gate;
    await route.continue();
  });
  return { started, release };
}

test("保存资料合并独立修改，核对失败保留草稿，解决冲突后再次校验", async ({
  page,
}) => {
  await page.goto("/profile");
  const name = page.getByLabel("昵称", { exact: true });
  const bio = page.getByLabel("个人简介");
  const save = page.getByRole("button", { name: "保存个人资料" });
  await bio.fill("电影日记");
  await otherDevice(page, "profile", {
    displayName: "新名字",
    bio: "",
    preferredGenres: ["动画"],
  });
  await save.click();
  await expect(name).toHaveValue("新名字");
  await expect(bio).toHaveValue("电影日记");
  await expect(
    page.getByRole("button", { name: "动画", exact: true }),
  ).toHaveAttribute("aria-pressed", "true");
  await name.fill("我选的名字");
  await bio.fill("我的简介");
  await otherDevice(page, "profile", {
    displayName: "另一页",
    bio: "新简介",
    preferredGenres: ["剧情"],
  });
  let fail = true;
  await page.route("**/api/me/profile", (route) => {
    if (fail && route.request().method() === "GET") {
      fail = false;
      return route.fulfill({ status: 503, json: { message: "核对失败" } });
    }
    return route.continue();
  });
  await save.click();
  await expect(page.getByRole("alert")).toContainText("核对失败");
  await expect(name).toHaveValue("我选的名字");
  await expect(bio).toHaveValue("我的简介");
  await expect(save).toBeDisabled();
  await page.getByRole("button", { name: "重试核对资料" }).click();
  await page.getByRole("button", { name: "使用最新简介" }).click();
  await expect(bio).toHaveValue("新简介");
  await expect(save).toBeDisabled();
  await page.getByRole("button", { name: "保留我的昵称" }).click();
  await otherDevice(page, "profile", {
    displayName: "第三个名字",
    bio: "新简介",
    preferredGenres: ["剧情"],
  });
  await save.click();
  await expect(page.getByRole("alert")).toContainText("第三个名字");
  await page.getByRole("button", { name: "保留我的昵称" }).click();
  await save.click();
  await expect(page.getByRole("heading", { name: /我选的名字/ })).toBeVisible();
  expect(
    await (await page.request.get("/api/me/profile")).json(),
  ).toMatchObject({
    displayName: "我选的名字",
    bio: "新简介",
    preferredGenres: "剧情",
  });
});

test("资料超时不阻塞短评和隐藏列表，重试只读取资料", async ({ page }) => {
  await page.clock.install();
  const held = await hold(page, "**/api/me/profile");
  let history = 0;
  page.on("request", (request) => {
    if (
      /\/api\/me\/(library\/(summary|page)|feedback\/page)/.test(request.url())
    )
      history++;
  });
  await page.goto("/profile");
  await held.started;
  await expect(page.locator(".profile-reviews")).toContainText(original);
  await expect(page.getByRole("heading", { name: /不再推荐/ })).toContainText(
    "0 部",
  );
  await expect(page.locator(".profile-stats")).toBeVisible();
  await page.clock.fastForward(16000);
  await expect(page.getByRole("alert")).toContainText("请求超时");
  await page.getByRole("button", { name: "重试读取个人资料" }).click();
  await expect(page.getByLabel("昵称")).toHaveValue("短评测试");
  held.release();
  expect(history).toBe(3);
});

test("统计失败不显示虚假的零条记录，短评翻页失败不显示上一页", async ({
  page,
}) => {
  for (let id = 2; id <= 7; id++)
    await otherDevice(page, "reviews/" + id, { stars: 4, body: "短评 " + id });
  await page.route(
    "**/api/me/library/summary",
    (route) => route.fulfill({ status: 503, json: { message: "统计失败" } }),
    { times: 1 },
  );
  let pages = 0;
  await page.route("**/api/me/library/page?*", (route) => {
    if (++pages === 2)
      return route.fulfill({
        status: 503,
        json: { message: "第二页加载失败" },
      });
    return route.continue();
  });
  await page.goto("/profile");
  const reviews = page.locator(".profile-reviews");
  await expect(reviews).toContainText("7 条");
  await expect(reviews).not.toContainText("电影散场之后");
  await expect(page.locator(".profile-stats")).toHaveCount(0);
  await page.getByLabel("昵称").fill("不丢草稿");
  await reviews.getByRole("button", { name: "下一页" }).click();
  await expect(reviews.getByRole("alert")).toContainText("第二页加载失败");
  await expect(reviews.locator("article")).toHaveCount(0);
  await reviews.getByRole("button", { name: "重试加载短评列表" }).click();
  await expect(reviews.locator("article")).toHaveCount(1);
  await expect(reviews).toContainText("第 2 / 2 页");
  await page.getByRole("button", { name: "重试加载观影记录" }).click();
  await expect(page.locator(".profile-stats")).toBeVisible();
  await expect(page.getByLabel("昵称")).toHaveValue("不丢草稿");
  expect(pages).toBe(3);
});

test("片单筛选读取失败隐藏旧行，重试保留分类", async ({ page }) => {
  await page.goto("/library");
  await expect(page.locator(".shelf-row")).toHaveCount(1);
  await page.route(
    "**/api/me/library/page?*",
    (route) => route.fulfill({ status: 503, json: { message: "筛选失败" } }),
    { times: 1 },
  );
  await page
    .locator(".genre-tabs")
    .getByRole("button", { name: "想看", exact: true })
    .click();
  await expect(page.getByRole("alert")).toContainText("筛选失败");
  await expect(page.locator(".shelf-row")).toHaveCount(0);
  await expect(page.getByText("选择本页")).toHaveCount(0);
  await page.getByRole("button", { name: "重试加载当前页" }).click();
  await expect(page.getByText("这里还在等待一个好故事。")).toBeVisible();
  await expect(page.locator(".shelf-row")).toHaveCount(0);
});

test("详情读取超时重试不重复加载本人短评和相关推荐", async ({ page }) => {
  await page.clock.install();
  const held = await hold(page, "**/api/movies/1");
  // Start the public read before the first authenticated identity is installed.
  // A session change must not turn its timeout into a navigation cancellation.
  await page.route("**/api/session", async (route) => {
    await held.started;
    await route.continue();
  });
  let reads = 0;
  page.on("requestfinished", (request) => {
    if (
      /\/api\/(me\/reviews\/1|movies\/1\/(reviews|related))$/.test(
        request.url(),
      )
    )
      reads++;
  });
  await page.goto("/movie/1");
  await held.started;
  await expect(page.getByLabel("账户菜单")).toBeVisible();
  await expect.poll(() => reads).toBe(3);
  await page.clock.fastForward(16000);
  await expect(page.getByRole("alert")).toContainText("请求超时");
  await page.getByRole("button", { name: "重试加载电影详情" }).click();
  await expect(page.getByLabel("我的短评", { exact: true })).toHaveValue(
    original,
  );
  held.release();
  expect(reads).toBe(3);
});

test("会话读取超时可重试，资料写入超过读取时限不会重发", async ({ page }) => {
  await page.clock.install();
  const session = await hold(page, "**/api/session");
  await page.goto("/profile");
  await session.started;
  await page.clock.fastForward(16000);
  await expect(page.getByRole("alert")).toContainText("请求超时");
  await page.getByRole("button", { name: "重试", exact: true }).click();
  await expect(page.getByLabel("昵称")).toHaveValue("短评测试");
  session.release();
  await expect(page.locator(".profile-reviews")).toContainText(original);
  await expect(page.locator(".profile-stats")).toBeVisible();
  let writes = 0;
  page.on("request", (r) => {
    if (r.method() === "PUT" && r.url().endsWith("/api/me/profile")) writes++;
  });
  const update = await hold(page, "**/api/me/profile");
  await page.getByLabel("昵称").fill("等待保存结果");
  await page.getByRole("button", { name: "保存个人资料" }).click();
  await update.started;
  await page.clock.fastForward(16000);
  await expect(page.getByRole("button", { name: "保存中…" })).toBeDisabled();
  update.release();
  await expect(
    page.getByRole("heading", { name: /等待保存结果/ }),
  ).toBeVisible();
  expect(writes).toBe(1);
});
