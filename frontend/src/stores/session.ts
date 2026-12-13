import { ref } from "vue";
import {
  api,
  invalidateRequests,
  onAuthenticationFailure,
  setCsrf,
} from "../api";
import type { User } from "../types";
import { notify } from "./ui";
export const user = ref<User | null>(null);
export const ready = ref(false);
export const sessionError = ref("");
export const authOpen = ref(false);
let request = 0;
const resources: { clear: () => void; load: () => Promise<void> }[] = [];
export function registerSessionResource(
  clear: () => void,
  load: () => Promise<void>,
) {
  resources.push({ clear, load });
}
function clearIdentity() {
  invalidateRequests();
  setCsrf("");
  user.value = null;
  resources.forEach((resource) => resource.clear());
}
let changes: BroadcastChannel | undefined;
try {
  changes = new BroadcastChannel("cinematch-session");
} catch {
  // Some browsing contexts restrict cross-tab communication.
}
if (changes) {
  changes.onmessage = ({ data }) => {
    if (data !== "changed") return;
    // Discard old requests and private state before asking the server who is signed in.
    ready.value = false;
    authOpen.value = false;
    clearIdentity();
    void loadSession();
  };
  import.meta.hot?.dispose(() => {
    changes?.close();
    changes = undefined;
  });
}
onAuthenticationFailure(() => {
  request++;
  clearIdentity();
  ready.value = true;
  sessionError.value = "";
  authOpen.value = true;
  notify("登录已过期，请重新登录后继续");
});
export function requireUser() {
  if (user.value) return true;
  authOpen.value = true;
  return false;
}
export function loadSession() {
  return readSession(false);
}
async function readSession(afterAuth: boolean) {
  const current = ++request;
  sessionError.value = "";
  try {
    const session = await api<{ user: User | null; csrfToken: string }>(
      "/session",
    ).finally(() => {
      // Login and logout rotate the CSRF cookie. Let this tab renew it first.
      // Only the tab that changed the session broadcasts, never a reader.
      if (afterAuth) changes?.postMessage("changed");
    });
    if (current !== request) return;
    if (user.value?.id !== session.user?.id) clearIdentity();
    user.value = session.user;
    setCsrf(session.csrfToken);
    // A resource can fail independently. Its own store handles recovery.
    // Actual session expiry still clears identity via onAuthenticationFailure.
    await Promise.allSettled(resources.map((resource) => resource.load()));
  } catch (error) {
    if (current !== request || (error as Error).name === "AbortError") return;
    clearIdentity();
    sessionError.value = (error as Error).message;
  } finally {
    if (current === request) ready.value = true;
  }
}
export async function login(username: string, password: string) {
  await api("/auth/login", {
    method: "POST",
    body: new URLSearchParams({
      username: username.trim().toLowerCase(),
      password,
    }),
  });
  await readSession(true);
}
export async function logout() {
  try {
    await api("/auth/logout", { method: "POST" });
    ready.value = false;
    clearIdentity();
    await readSession(true);
    notify("已退出登录");
  } catch (error) {
    if ((error as Error).name !== "AbortError")
      notify((error as Error).message);
  }
}
