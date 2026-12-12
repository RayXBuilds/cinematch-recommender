package com.cinematch.config;

import static org.junit.jupiter.api.Assertions.*;

import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import java.util.stream.IntStream;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;

class AuthRateLimitTest {
  private final AtomicLong now = new AtomicLong();

  @Test
  void burstRefillsGraduallyWithoutExtendingTheWaitOnRejection() {
    var buckets = new AuthRateLimitFilter.Buckets(3, 2, now::get);
    for (int i = 0; i < 3; i++) assertEquals(0, buckets.retryAfter("a"));
    assertEquals(20, buckets.retryAfter("a"));
    assertEquals(0, buckets.retryAfter("b"));
    now.set(TimeUnit.SECONDS.toNanos(20) - 1);
    assertEquals(1, buckets.retryAfter("a"));
    now.incrementAndGet();
    assertEquals(0, buckets.retryAfter("a"));
    assertEquals(20, buckets.retryAfter("a"));
    now.addAndGet(TimeUnit.MINUTES.toNanos(1));
    for (int i = 0; i < 3; i++) assertEquals(0, buckets.retryAfter("a"));
  }

  @Test
  void fullRegistryProtectsActiveSourcesAndReclaimsIdleSlots() {
    var buckets = new AuthRateLimitFilter.Buckets(1, 2, now::get);
    assertEquals(0, buckets.retryAfter("a"));
    assertEquals(0, buckets.retryAfter("b"));
    assertEquals(0, buckets.retryAfter("overflow-1"));
    assertEquals(60, buckets.retryAfter("overflow-2"));
    assertEquals(60, buckets.retryAfter("a"));
    now.set(TimeUnit.MINUTES.toNanos(1));
    assertEquals(0, buckets.retryAfter("new-1"));
    assertEquals(0, buckets.retryAfter("new-2"));
  }

  @Test
  void simultaneousRequestsCannotSpendTheSameTokenTwice() {
    var buckets = new AuthRateLimitFilter.Buckets(5, 2, now::get);
    assertEquals(5,
        IntStream.range(0, 100).parallel().filter(i -> buckets.retryAfter("peer") == 0).count());
    assertThrows(IllegalArgumentException.class, () -> new AuthRateLimitFilter(0, 1));
    assertThrows(IllegalArgumentException.class, () -> new AuthRateLimitFilter(1, -1));
  }

  @Test
  void sourceIsResolvedByTheContainerAndLimitsOnlyApplyToMatchingPosts() throws Exception {
    var filter = new AuthRateLimitFilter(1, 1);
    assertEquals(204, through(filter, "POST", "192.0.2.1", "192.0.2.2"));
    assertEquals(429, through(filter, "POST", "192.0.2.1", "192.0.2.3"));
    assertEquals(204, through(filter, "POST", "192.0.2.2", "192.0.2.3"));
    assertEquals(204, through(filter, "GET", "192.0.2.1", "192.0.2.2"));
  }

  private int through(AuthRateLimitFilter filter, String method, String peer, String forwarded)
      throws Exception {
    var request = new MockHttpServletRequest(method, "/cinema/api/auth/login");
    request.setContextPath("/cinema");
    request.setRemoteAddr(peer);
    request.addHeader("X-Forwarded-For", forwarded);
    var response = new MockHttpServletResponse();
    filter.doFilter(request, response, (req, res) -> response.setStatus(204));
    return response.getStatus();
  }
}
