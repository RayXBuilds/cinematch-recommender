"""Count profile writes on disposable MySQL, excluding JDBC session bookkeeping."""
import argparse
from contextlib import closing
from http.client import HTTPConnection
import json
from pathlib import Path

from benchmark_catalog import DEFAULT_JAR, launch_app
from benchmark_observation import authenticate, request
from benchmark_observation_mysql import mysql


def writes(sql):
    counts = [0, 0]
    for line in sql("""
        SELECT DIGEST_TEXT,COUNT_STAR FROM performance_schema.events_statements_summary_by_digest
        WHERE SCHEMA_NAME='bench' AND DIGEST_TEXT IS NOT NULL
    """).splitlines():
        text, count = line.split('\t')
        query = text.replace('`', '').upper()
        for index, prefix in enumerate(('UPDATE USERS SET DISPLAY_NAME', 'INSERT INTO USER_PROFILES ')):
            if query.startswith(prefix):
                counts[index] += int(count)
    return counts


def measure(home, jar, conditional, repeat):
    with mysql(home) as (sql, env), launch_app(jar, env) as port, \
            closing(HTTPConnection('127.0.0.1', port, timeout=15)) as client:
        headers = authenticate(port)
        profile = request(client, headers, '/me/profile')
        for scenario in ('unchanged', 'displayName', 'bio', 'both'):
            before = writes(sql)
            for n in range(repeat):
                data = dict(displayName=profile['displayName'], bio=profile['bio'], preferredGenres=[])
                if conditional:
                    data['previous'] = {key: profile[key] for key in data}
                for field in ('displayName', 'bio'):
                    if scenario in (field, 'both'):
                        data[field] = f'{scenario}-{field}-{n}'
                client.request('PUT', '/api/me/profile', json.dumps(data), headers)
                response = client.getresponse()
                profile = json.loads(response.read())
                if response.status != 200 or any(profile.get(k) != data[k] for k in ('displayName', 'bio')):
                    raise RuntimeError(f'Unexpected {scenario} save result, HTTP {response.status}')
            diff = [now - old for now, old in zip(writes(sql), before)]
            if scenario == 'both' and diff != [repeat, repeat]:
                raise RuntimeError('Control counts do not match. Check MySQL statement digest collection.')
            print('current' if conditional else 'baseline', scenario, 'requests', repeat,
                  'renames', diff[0], 'profile upserts', diff[1])


if __name__ == '__main__':
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--mysql-home', type=Path, required=True)
    parser.add_argument('--baseline', type=Path)
    parser.add_argument('--jar', type=Path, default=DEFAULT_JAR)
    parser.add_argument('--repeat', type=int, default=10)
    args = parser.parse_args()
    if args.repeat < 1:
        parser.error('repeat must be positive')
    if args.baseline:
        measure(args.mysql_home, args.baseline, False, args.repeat)
    measure(args.mysql_home, args.jar, True, args.repeat)
