import { expect, type Page } from "@playwright/test";
import { randomUUID } from "node:crypto";

export const original = "第一次看时记住了结尾。";

export async function registerViewer({ page }: { page: Page }) {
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
}

// A request made outside the tab has no BroadcastChannel notification.
export async function otherDevice(page: Page, path: string, data: object) {
  const { csrfToken } = await (await page.request.get("/api/session")).json();
  await expect(
    await page.request.put("/api/me/" + path, {
      headers: { "X-XSRF-TOKEN": csrfToken },
      data,
    }),
  ).toBeOK();
}
