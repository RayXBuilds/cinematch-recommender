import { computed, onUnmounted, reactive, ref, watch, type Ref } from "vue";
import { api, ApiError } from "../api";
import { notify, user } from "../state";
import type { Profile } from "../types";

const labels = {
  displayName: "昵称",
  bio: "简介",
  preferredGenres: "偏好类型",
};
type Field = keyof typeof labels;
type Original = Pick<Profile, Field>;

function original(p: Profile): Original {
  return {
    displayName: p.displayName,
    bio: p.bio,
    preferredGenres: p.preferredGenres,
  };
}

export function useProfileEditor(owner: Ref<number | undefined>) {
  const profile = ref<Profile>();
  const form = reactive({
    displayName: "",
    bio: "",
    preferredGenres: [] as string[],
  });
  const loading = ref(false),
    initialized = ref(false),
    busy = ref(false);
  const error = ref(""),
    compareFailed = ref(false);
  const conflicts = ref<Field[]>([]);
  const blocked = computed(
    () => busy.value || compareFailed.value || !!conflicts.value.length,
  );
  let scope: AbortController;

  function adopt(key: Field, value: string) {
    if (key === "preferredGenres")
      form.preferredGenres = value ? value.split(",") : [];
    else form[key] = value;
  }

  function accept(next: Profile, compare = false) {
    const previous = profile.value;
    conflicts.value = [];
    for (const key of Object.keys(labels) as Field[]) {
      const draft =
        key === "preferredGenres"
          ? form.preferredGenres.join(",")
          : form[key].trim();
      if (
        !compare ||
        !previous ||
        draft === previous[key] ||
        draft === next[key]
      )
        adopt(key, next[key]);
      else if (previous[key] !== next[key]) conflicts.value.push(key);
    }
    profile.value = next;
    if (user.value) user.value.displayName = next.displayName;
  }

  function resolve(key: Field, keepDraft: boolean) {
    if (!profile.value) return;
    if (!keepDraft) adopt(key, profile.value[key]);
    conflicts.value = conflicts.value.filter((field) => field !== key);
  }

  async function load(compare = false) {
    if (!owner.value || loading.value) return;
    const { signal } = scope;
    loading.value = true;
    error.value = "";
    try {
      const result = await api<Profile>("/me/profile", {
        signal,
      });
      if (signal.aborted) return;
      compareFailed.value = false;
      accept(result, compare);
      if (compare && !conflicts.value.length)
        error.value = "已核对最新资料，请确认后再次保存。";
    } catch (e) {
      if (!signal.aborted) {
        compareFailed.value = compare;
        error.value = (e as Error).message;
      }
    } finally {
      if (!signal.aborted) {
        loading.value = false;
        initialized.value = true;
      }
    }
  }

  watch(
    owner,
    () => {
      scope?.abort();
      scope = new AbortController();
      profile.value = undefined;
      form.displayName = form.bio = error.value = "";
      form.preferredGenres = [];
      conflicts.value = [];
      busy.value =
        loading.value =
        initialized.value =
        compareFailed.value =
          false;
      void load();
    },
    { immediate: true, flush: "sync" },
  );
  onUnmounted(() => scope.abort());

  function toggle(genre: string) {
    const i = form.preferredGenres.indexOf(genre);
    if (i >= 0) form.preferredGenres.splice(i, 1);
    else if (form.preferredGenres.length < 8) form.preferredGenres.push(genre);
  }

  async function save() {
    if (
      !profile.value ||
      !user.value ||
      blocked.value ||
      loading.value ||
      !form.displayName.trim()
    )
      return;
    const { signal } = scope;
    const account = user.value;
    busy.value = true;
    error.value = "";
    try {
      const updated = await api<Profile>("/me/profile", {
        method: "PUT",
        body: JSON.stringify({ ...form, previous: original(profile.value) }),
      });
      if (account !== user.value) return;
      account.displayName = updated.displayName;
      if (signal.aborted) return;
      accept(updated);
      notify("个人资料和观影偏好已保存");
    } catch (e) {
      if (signal.aborted || (e as Error).name === "AbortError") return;
      if (e instanceof ApiError && e.status === 409) await load(true);
      else error.value = (e as Error).message;
    } finally {
      if (!signal.aborted) busy.value = false;
    }
  }

  return {
    profile,
    form,
    loading,
    initialized,
    busy,
    error,
    compareFailed,
    conflicts,
    labels,
    blocked,
    load,
    resolve,
    toggle,
    save,
  };
}
