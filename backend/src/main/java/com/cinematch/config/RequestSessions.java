package com.cinematch.config;

import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import org.jspecify.annotations.Nullable;
import org.springframework.core.Ordered;
import org.springframework.session.Session;
import org.springframework.session.SessionRepository;
import org.springframework.session.web.http.SessionRepositoryFilter;
import org.springframework.web.filter.OncePerRequestFilter;

/** Reuse only the session just saved while Spring Session finishes a committed response. */
final class RequestSessions<S extends Session> extends OncePerRequestFilter
    implements SessionRepository<S>, Ordered {
  private final SessionRepository<S> delegate;
  private final ThreadLocal<Dispatch<S>> current = new ThreadLocal<>();

  private static final class Dispatch<S> {
    final HttpServletResponse response;
    @Nullable S saved;
    @Nullable String savedId;

    Dispatch(HttpServletResponse response) {
      this.response = response;
    }
  }

  RequestSessions(SessionRepository<S> delegate) {
    this.delegate = delegate;
  }

  @Override
  public int getOrder() {
    return SessionRepositoryFilter.DEFAULT_ORDER - 1;
  }

  @Override
  protected void doFilterInternal(
      HttpServletRequest request, HttpServletResponse response, FilterChain chain)
      throws IOException, ServletException {
    current.set(new Dispatch<>(response));
    try {
      chain.doFilter(request, response);
    } finally {
      current.remove();
    }
  }

  @Override
  public S createSession() {
    clearSaved();
    return delegate.createSession();
  }

  @Override
  public void save(S session) {
    clearSaved();
    delegate.save(session);
    var dispatch = current.get();
    if (dispatch != null) {
      dispatch.saved = session;
      dispatch.savedId = session.getId();
    }
  }

  @Override
  public @Nullable S findById(String id) {
    // An early flush triggers a save, then filter completion resolves the cookie again.
    // Authentication, uncommitted responses and changed IDs always go to the repository.
    var dispatch = current.get();
    if (dispatch != null && dispatch.saved != null && dispatch.response.isCommitted()) {
      var saved = dispatch.saved;
      dispatch.saved = null;
      if (id.equals(dispatch.savedId) && id.equals(saved.getId()) && !saved.isExpired()) return saved;
    }
    return delegate.findById(id);
  }

  @Override
  public void deleteById(String id) {
    clearSaved();
    delegate.deleteById(id);
  }

  private void clearSaved() {
    var dispatch = current.get();
    if (dispatch != null) dispatch.saved = null;
  }
}
