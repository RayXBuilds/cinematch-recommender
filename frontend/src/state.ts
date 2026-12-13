// Compatibility exports keep views small while ownership lives in focused stores.
export {
  user,
  ready,
  sessionError,
  authOpen,
  loadSession,
  requireUser,
  logout,
} from "./stores/session";
export {
  library,
  libraryError,
  libraryLoading,
  libraryUnavailable,
  libraryRevision,
  loadLibrary,
  movieStatus,
  setMovieStatus,
  batchStatus,
  restoreStatus,
  saveReview,
  toggleWatchlist,
} from "./stores/library";
export { toast, notify } from "./stores/ui";
