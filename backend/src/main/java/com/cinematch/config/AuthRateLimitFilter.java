package com.cinematch.config;

import static org.springframework.security.web.servlet.util.matcher.PathPatternRequestMatcher.pathPattern;

import jakarta.servlet.*;
import jakarta.servlet.http.*;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.concurrent.TimeUnit;
import java.util.function.LongSupplier;
import javax.crypto.KeyGenerator;
import javax.crypto.Mac;
import org.springframework.http.HttpMethod;
import org.springframework.security.web.util.matcher.RequestMatcher;
import org.springframework.web.filter.OncePerRequestFilter;

/** Per-process limits after CSRF validation and before either endpoint can run BCrypt. */
final class AuthRateLimitFilter extends OncePerRequestFilter {
  private static final RequestMatcher LOGIN = pathPattern(HttpMethod.POST, "/api/auth/login");
  private static final RequestMatcher REGISTER = pathPattern(HttpMethod.POST, "/api/auth/register");
  private final Buckets logins;
  private final Buckets registrations;

  AuthRateLimitFilter(int loginLimit, int registerLimit) {
    logins = new Buckets(loginLimit, 4096, System::nanoTime);
    registrations = new Buckets(registerLimit, 4096, System::nanoTime);
  }

  @Override
  protected void doFilterInternal(
      HttpServletRequest request, HttpServletResponse response, FilterChain chain)
      throws ServletException, IOException {
    var limit = LOGIN.matches(request) ? logins : REGISTER.matches(request) ? registrations : null;
    if (limit != null) {
      // Trust the servlet container's resolved peer only, never client-supplied forwarding headers.
      long seconds = limit.retryAfter(request.getRemoteAddr());
      if (seconds > 0) {
        response.setHeader("Retry-After", Long.toString(seconds));
        SecurityConfig.write(response, 429, "请求过于频繁，请在 " + seconds + " 秒后重试");
        return;
      }
    }
    chain.doFilter(request, response);
  }

  static final class Buckets {
    private final long interval;
    private final long allowance;
    private final int capacity;
    private final LongSupplier clock;
    private final Mac digest;
    private final LinkedHashMap<String, Long> fullAt = new LinkedHashMap<>();

    Buckets(int perMinute, int capacity, LongSupplier clock) {
      if (perMinute < 1) throw new IllegalArgumentException("每分钟请求限额必须为正整数");
      interval = Math.ceilDiv(TimeUnit.MINUTES.toNanos(1), perMinute);
      allowance = (perMinute - 1L) * interval;
      this.capacity = capacity;
      this.clock = clock;
      try {
        // Only process-local pseudonyms are retained, with a fresh key on each restart.
        digest = Mac.getInstance("HmacSHA256");
        digest.init(KeyGenerator.getInstance("HmacSHA256").generateKey());
      } catch (GeneralSecurityException e) {
        throw new IllegalStateException(e);
      }
    }

    synchronized long retryAfter(String address) {
      long now = clock.getAsLong();
      while (!fullAt.isEmpty() && now - fullAt.firstEntry().getValue() >= 0) fullAt.pollFirstEntry();
      String key = HexFormat.of().formatHex(digest.doFinal(address.getBytes(StandardCharsets.UTF_8)));
      // New sources share one overflow bucket rather than evicting an active source's limit.
      if (fullAt.size() >= capacity && !fullAt.containsKey(key)) key = "overflow";
      // Every accepted request adds one refill interval to the time until this bucket is full.
      long debt = Math.max(0, fullAt.getOrDefault(key, now) - now);
      if (debt > allowance) return Math.ceilDiv(debt - allowance, TimeUnit.SECONDS.toNanos(1));
      fullAt.putLast(key, now + debt + interval);
      return 0;
    }
  }
}
