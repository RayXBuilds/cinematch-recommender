"""Compare two trusted local JARs using disposable H2 databases and synthetic accounts."""
import argparse
from concurrent.futures import ThreadPoolExecutor
from contextlib import ExitStack, closing
from http.client import HTTPConnection
from http.cookiejar import CookieJar
import json
from pathlib import Path
from secrets import token_hex
from time import perf_counter_ns
from urllib.parse import urlencode
from urllib.request import build_opener, HTTPCookieProcessor, ProxyHandler, Request

from benchmark_catalog import DEFAULT_JAR, isolated_app, summary


def authenticate(port, *, existing=None):
    base = f'http://127.0.0.1:{port}/api'
    cookies = CookieJar()
    opener = build_opener(ProxyHandler({}), HTTPCookieProcessor(cookies))

    def call(path, data=None, form=False):
        headers = {}
        body = None
        if data is not None:
            headers['X-XSRF-TOKEN'] = call('/session')['csrfToken']
            headers['Content-Type'] = 'application/x-www-form-urlencoded' if form else 'application/json'
            body = (urlencode(data) if form else json.dumps(data)).encode()
        with opener.open(Request(base + path, data=body, headers=headers), timeout=10) as res:
            return json.load(res)

    credentials = existing
    if credentials is None:
        credentials = dict(username='bench_' + token_hex(6), password=token_hex(12))
        call('/auth/register', dict(credentials, displayName='Benchmark'))
    call('/auth/login', credentials, form=True)
    token = call('/session')['csrfToken']
    return {'Cookie': '; '.join(f'{c.name}={c.value}' for c in cookies),
            'X-XSRF-TOKEN': token, 'Content-Type': 'application/json'}


def request(connection, headers, path, data=None, *, allow_missing=False):
    body = None if data is None else json.dumps(data)
    connection.request('GET' if body is None else 'POST', '/api' + path, body, headers)
    response = connection.getresponse()
    payload = response.read()
    if allow_missing and response.status == 404:
        return None
    if response.status != 200:
        raise RuntimeError(f'{path}: HTTP {response.status}')
    return json.loads(payload)


def measure(workers, connections, headers, batch, expose):
    start = perf_counter_ns()
    result = request(connections[0], headers, '/recommendations/page')
    page_ms = (perf_counter_ns() - start) / 1e6
    picks = result['picks']
    run = picks[0]['requestId']
    if len(picks) != 12 or not run or any(p.pop('requestId') != run for p in picks):
        raise ValueError('Expected 12 cards and one observation ID')
    if not expose:
        return result, page_ms, None
    ids = [p['movie']['id'] for p in picks[:6]]
    if batch:
        jobs = [('/me/recommendation-exposures', dict(requestId=run, movieIds=ids))]
    else:
        jobs = [('/me/recommendation-events', dict(requestId=run, movieId=i, event='exposure'))
                for i in ids]
    start = perf_counter_ns()
    futures = [workers.submit(request, c, headers, path, data)
               for c, (path, data) in zip(connections, jobs)]
    for task in futures:
        task.result()
    return result, page_ms, (perf_counter_ns() - start) / 1e6


def compare(jars, rounds, baseline_batch=False):
    times = {key: [[], []] for key in ['below_cap', 'at_cap', 'page_with_events', 'six_exposures']}
    for turn in range(rounds):
        with ExitStack() as stack:
            clients = {}
            for key in (turn % 2, 1 - turn % 2):
                port = stack.enter_context(isolated_app(jars[key]))
                headers = authenticate(port)
                connections = [stack.enter_context(closing(HTTPConnection('127.0.0.1', port, timeout=15)))
                               for _ in range(6)]
                clients[key] = (connections, headers)
            workers = stack.enter_context(ThreadPoolExecutor(max_workers=6))
            # Finish the page-only comparison before introducing different HTTP request loads.
            for i in range(400):
                reference = None
                for key in (i % 2, 1 - i % 2):
                    result, page, exposure = measure(
                        workers, *clients[key], key == 1 or baseline_batch, i >= 300)
                    if reference is not None and result != reference:
                        raise ValueError(f'Page mismatch in round {turn + 1}, request {i + 1}')
                    reference = result
                    if 40 <= i < 200:
                        times['below_cap'][key].append(page)
                    if 220 <= i < 300:
                        times['at_cap'][key].append(page)
                    if i >= 320:
                        times['page_with_events'][key].append(page)
                        times['six_exposures'][key].append(exposure)
    return {label: dict(before=summary(a), current=summary(b)) for label, (a, b) in times.items()}


if __name__ == '__main__':
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--baseline', required=True, type=Path)
    parser.add_argument('--baseline-batch', action='store_true',
                        help='Use batch exposure for both builds when the baseline supports it')
    parser.add_argument('--jar', default=DEFAULT_JAR, type=Path)
    parser.add_argument('--rounds', default=3, type=int)
    args = parser.parse_args()
    if args.rounds < 1:
        parser.error('--rounds must be positive')
    print(json.dumps(compare([args.baseline, args.jar], args.rounds, args.baseline_batch), indent=2))
