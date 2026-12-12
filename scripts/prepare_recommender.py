#!/usr/bin/env python3
"""Prepare a checksummed, private MovieLens training dataset and conservative identity map."""
import argparse
import csv
import hashlib
import json
import re
import unicodedata
import urllib.parse
import urllib.request
from collections import Counter, defaultdict
from pathlib import Path
from tempfile import TemporaryDirectory


def normalized(title):
    title = re.sub(r"\s*\(\d{4}\)\s*$", "", title)
    match = re.match(r"^(.*),\s*(The|A|An)$", title, re.I)
    if match:
        title = match[2] + " " + match[1]
    return "".join(c for c in unicodedata.normalize("NFKC", title).casefold() if c.isalnum())


def movie_rows(path):
    result = {}

    def add(value, title):
        movie_id = int(value)
        if movie_id <= 0 or movie_id in result:
            raise ValueError("MovieLens 电影 ID 无效或重复")
        result[movie_id] = title

    if path.is_dir():
        path /= "movies.csv" if (path / "movies.csv").exists() else "movies.dat"
    if path.suffix == ".csv":
        with path.open(encoding="utf-8-sig", newline="") as f:
            for row in csv.DictReader(f):
                add(row["movieId"], row["title"])
        return result
    for line in path.read_text(encoding="iso-8859-1").splitlines():
        if "::" in line:
            movie_id, title, _ = line.split("::", 2)
        else:
            movie_id, rest = line.split(",", 1)
            title, _ = rest.rsplit(",", 1)
        add(movie_id, title)
    return result


def year(title):
    found = re.search(r"\((\d{4})\)\s*$", title)
    return int(found[1]) if found else 0


def fetch_catalog(url):
    parsed = urllib.parse.urlparse(url)
    if parsed.scheme != "https" and not (parsed.scheme == "http" and parsed.hostname in {"127.0.0.1", "localhost"}):
        raise ValueError("远程目录必须使用 HTTPS")
    result = []
    total = None
    page = 1
    while True:
        with urllib.request.urlopen(url.rstrip("/") + f"/api/movies?page={page}&size=48&sort=recent", timeout=30) as response:
            body = json.load(response)
        if total is None:
            total = body["total"]
        result.extend(body["items"])
        if body["total"] != total or len(result) > total:
            raise ValueError("获取期间电影目录已变化，请重新运行")
        if len(result) == total:
            return result
        if not body["items"] or page > 200:
            raise ValueError("电影目录分页不完整或超出限制")
        page += 1


def catalog_rows(metadata, offline, base_url):
    if offline:
        # Synthetic IDs are meaningful only for the exact input bundle.
        catalog = [dict(row["movie"], id=index, sourceId=row["sourceId"], sourceUrl=row["sourceUrl"])
                   for index, row in enumerate(metadata, 1)]
    else:
        catalog = fetch_catalog(base_url)
    ids = {m["id"] for m in catalog}
    if not catalog or len(ids) != len(catalog) or min(ids) <= 0:
        raise ValueError("电影目录为空或含重复、无效的电影 ID")
    return catalog


def identity_map(catalog, metadata, wiki_rows, links_file, titles, linked_titles, ratings):
    # Detect conflicts in both directions before filtering out unrated and missing items.
    by_imdb, by_item, link_tmdb = defaultdict(set), defaultdict(set), defaultdict(set)
    with links_file.open(encoding="utf-8-sig", newline="") as f:
        for row in csv.DictReader(f):
            item = int(row["movieId"])
            raw = row["imdbId"]
            if not raw:
                continue
            if not re.fullmatch(r"[0-9]{1,10}", raw) or int(raw) == 0:
                raise ValueError("links.csv 的 IMDb 编号无效")
            imdb = "tt" + raw.zfill(7)
            by_imdb[imdb].add(item)
            by_item[item].add(imdb)
            if row.get("tmdbId"):
                link_tmdb[item].add(row["tmdbId"])

    wiki, reverse, entities, wiki_tmdb = (defaultdict(set) for _ in range(4))
    for row in wiki_rows:
        if "douban" not in row:
            continue
        source = row["douban"]["value"]
        if "film" in row:
            entities[source].add(row["film"]["value"])
        if "imdb" in row:
            imdb = row["imdb"]["value"]
            wiki[source].add(imdb)
            reverse[imdb].add(source)
        if "tmdb" in row:
            wiki_tmdb[source].add(row["tmdb"]["value"])

    exact = defaultdict(set)
    seen_sources = set()
    for row in metadata:
        source = row["sourceId"]
        if source in seen_sources or row.get("sourceUrl") != f"https://movie.douban.com/subject/{source}/":
            raise ValueError("目录元数据中的来源 ID 重复或与 URL 不符")
        seen_sources.add(source)
        m = row["movie"]
        for title in {m["title"], m["originalTitle"]}:
            if normalized(title):
                exact[normalized(title), m["releaseYear"]].add(source)

    def match(movie):
        source, url = movie.get("sourceId"), movie.get("sourceUrl")
        release = movie["releaseYear"]
        evidence = "source-id"
        if source or url:
            if not re.fullmatch(r"[1-9][0-9]{0,19}", str(source)) or url != f"https://movie.douban.com/subject/{source}/":
                return "source_url_conflict"
        else:
            sources = exact[normalized(movie["title"]), release] | exact[normalized(movie["originalTitle"]), release]
            if len(sources) != 1:
                return "no_unique_catalog_identity"
            source = next(iter(sources))
            evidence = "unique-catalog-title-year"
        if not wiki[source]:
            return "no_wikidata_imdb"
        if len(wiki[source]) != 1 or len(entities[source]) > 1:
            return "ambiguous_wikidata"
        imdb = next(iter(wiki[source]))
        if len(reverse[imdb]) != 1:
            return "ambiguous_wikidata"
        if not by_imdb[imdb]:
            return "no_movielens_link"
        if len(by_imdb[imdb]) != 1:
            return "ambiguous_movielens_link"
        item = next(iter(by_imdb[imdb]))
        if len(by_item[item]) != 1:
            return "ambiguous_movielens_link"
        if len(wiki_tmdb[source] | link_tmdb[item]) > 1:
            return "tmdb_conflict"
        if item not in titles or (linked_titles is not None and item not in linked_titles):
            return "missing_movielens_title"
        if not release or year(titles[item]) != release:
            return "release_year_mismatch"
        title = normalized(titles[item])
        if not title:
            return "missing_movielens_title"
        if linked_titles is not None and year(linked_titles[item]) != release:
            return "release_year_mismatch"
        if linked_titles is not None and title != normalized(linked_titles[item]):
            return "movielens_title_mismatch"
        if item not in ratings:
            return "no_ratings"
        evidence += " + wikidata-imdb + movielens-title-year"
        # Preserve the original cross-package evidence string for legacy 1M manifests.
        if linked_titles is None and wiki_tmdb[source] and link_tmdb[item]:
            evidence += " + tmdb"
        return {"movieId": movie["id"], "itemId": item, "title": movie["title"], "releaseYear": release,
                "sourceUrl": url, "imdbId": imdb, "evidence": evidence}

    proposed, excluded = [], []
    for movie in catalog:
        result = match(movie)
        if isinstance(result, str):
            excluded.append({"movieId": movie["id"], "title": movie["title"], "reason": result})
        else:
            proposed.append(result)
    counts = Counter(row["itemId"] for row in proposed)
    mappings = [row for row in proposed if counts[row["itemId"]] == 1]
    excluded.extend({"movieId": row["movieId"], "title": row["title"], "reason": "duplicate_local_identity"}
                    for row in proposed if counts[row["itemId"]] != 1)
    return mappings, excluded


def write_ratings(source_file, target_file, titles):
    users, ratings, pairs = set(), Counter(), set()
    with source_file.open(encoding="utf-8-sig", newline="") as f, target_file.open("w", newline="") as target:
        writer = csv.writer(target, lineterminator="\n")
        writer.writerow(["userId", "movieId", "rating", "timestamp"])
        if source_file.suffix == ".csv":
            rows = ((r["userId"], r["movieId"], r["rating"], r["timestamp"]) for r in csv.DictReader(f))
        else:
            rows = (line.strip().split("::" if "::" in line else ",") for line in f)
        for u, i, rating, timestamp in rows:
            u, i, rating, timestamp = int(u), int(i), float(rating), int(timestamp)
            if u <= 0 or i not in titles or not .5 <= rating <= 5 or timestamp < 0 or (u, i) in pairs:
                raise ValueError("评分非法或重复，未生成完整训练清单")
            writer.writerow([u, i, rating, timestamp])
            users.add(u)
            ratings[i] += 1
            pairs.add((u, i))
            if len(pairs) > 2_000_000 or len(users) > 100_000 or len(ratings) > 10_000:
                raise ValueError("当前单机训练上限为 200 万条评分、10 万个用户和 1 万部电影")
    return len(users), ratings


def digest(path):
    return hashlib.sha256(path.read_bytes()).hexdigest()


def prepare(args):
    output, source = Path(args.output), Path(args.movielens)
    if output.exists():
        raise ValueError("输出目录已存在，请使用新的目录名；不覆盖正在使用的训练源")
    links = Path(args.links) if args.links else source
    source_file = source / ("ratings.csv" if (source / "ratings.csv").exists() else "ratings.dat")
    title_file = source / ("movies" + source_file.suffix)
    if not source_file.is_file() or not title_file.is_file():
        raise ValueError("MovieLens 评分与电影表须来自同一数据包且同时为 .dat 或 .csv")
    link_title_file = links / ("movies.csv" if (links / "movies.csv").exists() else "movies.dat")
    titles = movie_rows(title_file)
    linked_titles = None if title_file == link_title_file else movie_rows(link_title_file)
    metadata_file, wiki_file = Path(args.catalog_metadata), Path(args.wikidata)
    metadata = json.loads(metadata_file.read_text(encoding="utf-8"))
    wiki = json.loads(wiki_file.read_text(encoding="utf-8"))
    offline = getattr(args, "offline_catalog", False)
    catalog = catalog_rows(metadata, offline, args.base_url)
    links_file = links / "links.csv"
    dataset = args.name or ("movielens-1m" if source_file.suffix == ".dat" else output.name)
    output.parent.mkdir(parents=True, exist_ok=True)
    with TemporaryDirectory(dir=output.parent) as tmp:
        work = Path(tmp)
        users, ratings = write_ratings(source_file, work / "ratings.csv", titles)
        mappings, excluded = identity_map(catalog, metadata, wiki, links_file, titles, linked_titles, ratings)
        support = [ratings[m["itemId"]] for m in mappings]
        summary = {"catalogMovies": len(catalog), "mappedItems": len(mappings), "mappedRatings": sum(support),
                   "excludedByReason": dict(sorted(Counter(r["reason"] for r in excluded).items())),
                   "ratingsPerMappedItem": {"1-4": sum(n < 5 for n in support),
                                            "5-9": sum(5 <= n < 10 for n in support),
                                            "10+": sum(n >= 10 for n in support)}}
        mode = "offline" if offline else "live"
        report = {"catalogIdMode": mode, "summary": summary, "mapped": mappings, "excluded": excluded}
        (work / "mappings.json").write_text(json.dumps(mappings, ensure_ascii=False, indent=2), encoding="utf-8")
        (work / "mapping-report.json").write_text(json.dumps(report, ensure_ascii=False, indent=2), encoding="utf-8")
        manifest = {
            "format": "cinematch.ratings.v1", "dataset": dataset, "catalogIdMode": mode,
            "ratings": sum(ratings.values()), "users": users, "items": len(ratings),
            "catalogMovies": len(catalog), "mappedItems": len(mappings), "mappedRatings": sum(support),
            "sha256": {n: digest(work / n) for n in ["ratings.csv", "mappings.json"]},
            "sourceSha256": {source_file.name: digest(source_file), "links.csv": digest(links_file),
                             "movies": digest(title_file), "linkedMovies": digest(link_title_file),
                             "catalog": digest(metadata_file), "wikidata": digest(wiki_file)},
            "source": "https://grouplens.org/datasets/movielens/", "externalUsersAreSiteAccounts": False}
        encoded = json.dumps(manifest, ensure_ascii=False, indent=2)
        # Publish the manifest last and never replace an existing training directory.
        output.mkdir()
        for name in ("ratings.csv", "mappings.json", "mapping-report.json"):
            (work / name).rename(output / name)
        (output / "manifest.json").write_text(encoded, encoding="utf-8")
    print(encoded)


if __name__ == "__main__":
    p = argparse.ArgumentParser(description=__doc__)
    p.add_argument("--movielens", required=True)
    p.add_argument("--links", help="Directory containing links.csv and movies.csv (default: --movielens)")
    p.add_argument("--wikidata", required=True)
    p.add_argument("--catalog-metadata", required=True)
    p.add_argument("--output", required=True)
    p.add_argument("--name", help="Dataset name (default: output directory name for CSV, movielens-1m for DAT)")
    catalog = p.add_mutually_exclusive_group()
    catalog.add_argument("--base-url", default="http://127.0.0.1:8080")
    catalog.add_argument("--offline-catalog", action="store_true",
                         help="Use synthetic IDs from --catalog-metadata for offline evaluation only")
    prepare(p.parse_args())
