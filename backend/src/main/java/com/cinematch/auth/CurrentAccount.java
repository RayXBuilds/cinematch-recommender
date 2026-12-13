package com.cinematch.auth;

import java.security.Principal;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.web.server.ResponseStatusException;

/** Resolve the authenticated name at use time. A session can outlive its account. */
@Service
public final class CurrentAccount {
  private final AccountMapper accounts;

  public CurrentAccount(AccountMapper accounts) {
    this.accounts = accounts;
  }

  public long id(Principal principal) {
    Long id = accounts.findId(principal.getName());
    if (id == null) throw missing();
    return id;
  }

  // Call inside the write transaction, before any consistent reads of user state.
  public static long lockId(JdbcTemplate jdbc, String username) {
    return jdbc.query(
        "SELECT id FROM users WHERE username=? FOR UPDATE",
        rows -> {
          if (!rows.next()) throw missing();
          return rows.getLong(1);
        }, username);
  }

  public static ResponseStatusException missing() {
    return new ResponseStatusException(HttpStatus.UNAUTHORIZED, "请重新登录");
  }
}
