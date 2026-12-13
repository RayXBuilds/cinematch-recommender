import { watch, type Ref } from "vue";
import { api } from "../api";
import type { Pick } from "../types";

type Card = { requestId: string; pick: Pick };
// Earlier groups reuse their Pick objects. A new response for the same movie
// must qualify again. Discarded groups must not be kept alive by this cache.
const confirmed = new WeakSet<Pick>();
const pending = new WeakSet<Pick>();
// The server records only the first click per request and movie.
const clicked = new WeakSet<Pick>();
type Watched = Card & { visible: boolean; due?: number };
const cards = new Map<Element, Watched>();
let observer: IntersectionObserver | undefined;
let timer: ReturnType<typeof setTimeout> | undefined;

async function send(path: string, data: object) {
  try {
    await api(path, { method: "POST", body: JSON.stringify(data) });
    return true;
  } catch {
    // A later visit to this group can retry a failed report.
    return false;
  }
}

async function report(requestId: string, picks: Pick[]) {
  const movieIds = picks.map((pick) => pick.movie.id);
  const ok =
    movieIds.length === 1
      ? await send("/me/recommendation-events", {
          requestId,
          movieId: movieIds[0],
          event: "exposure",
        })
      : await send("/me/recommendation-exposures", { requestId, movieIds });
  for (const pick of picks) {
    pending.delete(pick);
    if (ok) confirmed.add(pick);
  }
}

// A shared timer lets cards from the same viewport update qualify together.
// Each card must still be continuously visible for its own full 500 ms.
function schedule() {
  clearTimeout(timer);
  let next = Infinity;
  for (const card of cards.values())
    if (card.due !== undefined) next = Math.min(next, card.due);
  if (next !== Infinity)
    timer = setTimeout(flush, Math.ceil(next - performance.now()));
}

function flush() {
  if (document.hidden) return;
  const now = performance.now();
  const groups = new Map<string, Pick[]>();
  for (const [element, card] of cards) {
    if (card.due === undefined || card.due > now) continue;
    remove(element);
    const { pick, requestId } = card;
    if (pending.has(pick) || confirmed.has(pick)) continue;
    pending.add(pick);
    const group = groups.get(requestId) ?? [];
    group.push(pick);
    groups.set(requestId, group);
  }
  for (const [id, picks] of groups) void report(id, picks);
  schedule();
}

function visibility() {
  const due = performance.now() + 500;
  for (const card of cards.values())
    card.due = card.visible && !document.hidden ? due : undefined;
  schedule();
}

function remove(element: Element) {
  if (!cards.delete(element)) return;
  observer?.unobserve(element);
  if (!cards.size) {
    clearTimeout(timer);
    observer?.disconnect();
    observer = undefined;
    document.removeEventListener("visibilitychange", visibility);
  }
}

function observe(element: Element, card: Card) {
  if (!observer) {
    document.addEventListener("visibilitychange", visibility);
    observer = new IntersectionObserver(
      (entries, source) => {
        if (source !== observer) return;
        const due = performance.now() + 500;
        for (const entry of entries) {
          const watched = cards.get(entry.target);
          if (!watched) continue;
          watched.visible =
            entry.isIntersecting && entry.intersectionRatio >= 0.5;
          watched.due = watched.visible && !document.hidden ? due : undefined;
        }
        schedule();
      },
      { threshold: [0.5] },
    );
  }
  cards.set(element, { ...card, visible: false });
  observer.observe(element);
}

export function useRecommendationObservation(
  element: Ref<HTMLElement | undefined>,
  context: () => Pick | undefined,
) {
  watch(
    [element, context],
    ([node, pick], _, cleanup) => {
      if (!node || !pick?.requestId || confirmed.has(pick)) return;
      observe(node, { requestId: pick.requestId, pick });
      cleanup(() => remove(node));
    },
    { flush: "post", immediate: true },
  );
  return {
    async click() {
      const pick = context();
      if (!pick?.requestId || clicked.has(pick)) return;
      clicked.add(pick);
      // A click also establishes exposure, including before the 500 ms timer.
      if (
        await send("/me/recommendation-events", {
          requestId: pick.requestId,
          movieId: pick.movie.id,
          event: "click",
        })
      )
        confirmed.add(pick);
      else clicked.delete(pick);
    },
  };
}
