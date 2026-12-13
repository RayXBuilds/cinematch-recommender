package com.cinematch.config;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

import jakarta.servlet.ServletException;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.session.MapSession;
import org.springframework.session.MapSessionRepository;
import org.springframework.session.web.http.SessionRepositoryFilter;

class RequestSessionsTest {
  private final MapSessionRepository repository = mock(MapSessionRepository.class);
  private final RequestSessions<MapSession> sessions = new RequestSessions<>(repository);
  private final MapSession session = new MapSession();
  private final String id = session.getId();
  private final MockHttpServletResponse response = new MockHttpServletResponse();

  @Test
  void reusesOnlyOneCommittedLookupAndClearsEvenOnFailure() throws Exception {
    assertTrue(sessions.getOrder() < SessionRepositoryFilter.DEFAULT_ORDER);
    assertThrows(ServletException.class, () ->
        sessions.doFilter(new MockHttpServletRequest(), response, (req, res) -> {
          sessions.save(session);
          assertNull(sessions.findById(id));
          res.flushBuffer();
          assertSame(session, sessions.findById(id));
          assertNull(sessions.findById(id));
          sessions.save(session);
          throw new ServletException("dispatch failed");
        }));
    assertNull(sessions.findById(id));
    verify(repository, times(3)).findById(id);
    verify(repository, times(2)).save(session);
  }

  @Test
  void neverReusesChangedDeletedOrExpiredSessions() throws Exception {
    sessions.doFilter(new MockHttpServletRequest(), response, (req, res) -> {
      sessions.save(session);
      res.flushBuffer();
      session.changeSessionId();
      assertNull(sessions.findById(id));
      String changedId = session.getId();
      sessions.save(session);
      sessions.deleteById(changedId);
      assertNull(sessions.findById(changedId));
      sessions.save(session);
      session.setLastAccessedTime(java.time.Instant.EPOCH);
      assertNull(sessions.findById(changedId));
      verify(repository).deleteById(changedId);
      verify(repository, times(2)).findById(changedId);
    });
  }
}
