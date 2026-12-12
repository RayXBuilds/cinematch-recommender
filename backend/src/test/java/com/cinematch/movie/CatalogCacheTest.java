package com.cinematch.movie;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

import com.cinematch.catalog.CatalogRevision;
import java.util.*;
import java.util.concurrent.atomic.AtomicLong;
import org.junit.jupiter.api.Test;

class CatalogCacheTest {
  @Test
  void cachesOnlyCatalogAndReloadsOnExpiryOrCommittedMutation() {
    var mapper = mock(MovieMapper.class);
    var clock = new AtomicLong(0);
    when(mapper.candidates()).thenReturn(List.of());
    var cache = new CatalogCache(mapper, clock::get, 100);
    assertSame(cache.candidates(), cache.candidates());
    verify(mapper, times(1)).candidates();
    clock.set(101);
    cache.candidates();
    verify(mapper, times(2)).candidates();
    cache.invalidate(new CatalogRevision.Changed(1));
    cache.candidates();
    verify(mapper, times(3)).candidates();
  }

  @Test
  void featuredAndCandidatesUseSeparateImmutableListsAndInvalidateTogether() {
    var movies = mock(MovieMapper.class);
    var cache = new CatalogCache(movies);
    var first = cache.featured();
    assertSame(first, cache.featured());
    assertThrows(UnsupportedOperationException.class, first::clear);
    cache.candidates();
    cache.invalidate(new CatalogRevision.Changed(1));
    cache.featured();
    cache.candidates();
    verify(movies, times(2)).featured();
    verify(movies, times(2)).candidates();
  }

  @Test
  void onlyTruncatedPoolsNeedExtraReadsAndOnlyTwoPublicFiltersAreRetained() {
    var movies = mock(MovieMapper.class);
    var cache = new CatalogCache(movies);
    var film = mock(Movie.class);
    when(movies.candidates()).thenReturn(Collections.nCopies(5000, film))
        .thenReturn(Collections.nCopies(5001, film));
    assertSame(cache.candidates(), cache.candidates(Set.of("喜剧"), 90));
    verify(movies, never()).filteredCandidates(any(), anyInt());
    cache.invalidate(new CatalogRevision.Changed(1));
    assertEquals(5000, cache.candidates().size());
    var first = cache.candidates(Set.of("喜剧", "剧情"), 90);
    assertSame(first, cache.candidates(Set.of("剧情", "喜剧"), 90));
    verify(movies, times(1)).filteredCandidates(anyString(), eq(90));
    cache.candidates(Set.of(), 120);
    cache.candidates(Set.of(), 180);
    cache.candidates(Set.of("剧情", "喜剧"), 90);
    verify(movies, times(2)).filteredCandidates(anyString(), eq(90));
    cache.invalidate(new CatalogRevision.Changed(2));
    cache.candidates(Set.of("喜剧", "剧情"), 90);
    verify(movies, times(3)).filteredCandidates(anyString(), eq(90));
  }
}
