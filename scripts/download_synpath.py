#!/usr/bin/env python3
"""Download read-only Kalshi order-book history from Synpath using raw export CSVs."""
import argparse
import csv
import getpass
import gzip
import json
import os
from pathlib import Path
import time
from urllib.request import Request, urlopen
from urllib.error import HTTPError, URLError

URL = 'https://api2.synpath.dev/v1/order-book/range'
SERIES = {'KXBTC15M', 'KXETH15M', 'KXSOL15M', 'KXXRP15M'}


def fetch(key, ticker, start, end):
    body = json.dumps(dict(market_id='kalshi:' + ticker, start_ms=start,
                           end_ms=end, side='yes', limit=10000)).encode()
    for attempt in range(6):
        request = Request(URL, data=body, headers={'Authorization': 'Bearer ' + key,
                          'Content-Type': 'application/json'}, method='POST')
        try:
            with urlopen(request, timeout=90) as response:
                result = json.load(response)
            if not isinstance(result.get('segments'), list):
                raise RuntimeError('Unexpected Synpath response: no segments')
            return [result]
        except HTTPError as error:
            if error.code == 413 and end - start > 1:
                middle = (start + end) // 2
                return fetch(key, ticker, start, middle) + fetch(key, ticker, middle, end)
            if error.code not in (429, 500, 502, 503, 504) or attempt == 5:
                raise RuntimeError(f'Synpath HTTP {error.code} for {ticker}') from None
            retry = error.headers.get('Retry-After', '')
            time.sleep(max(2 ** attempt, int(retry) if retry.isdigit() else 0))
        except (URLError, TimeoutError):
            if attempt == 5:
                raise RuntimeError(f'Network failure for {ticker}') from None
            time.sleep(2 ** attempt)


def markets(paths, days):
    rows = {}
    latest = None
    for path in paths:
        with open(path, newline='', encoding='utf-8-sig') as f:
            for row in csv.DictReader(f):
                if row.get('series') not in SERIES:
                    continue
                close = int(row['market_close_epoch'])
                latest = close if latest is None else max(latest, close)
                ticker = row.get('market_ticker', '').strip()
                if ticker and row.get('official_result', '').lower() in ('yes', 'no'):
                    if not ticker.startswith(row['series'] + '-') or not all(c.isalnum() or c == '-' for c in ticker):
                        raise ValueError('Invalid market ticker')
                    rows[ticker] = (row['series'], close, row['official_result'].lower())
    if latest is None:
        raise ValueError('No supported series in input CSVs')
    return sorted(((ticker, *values) for ticker, values in rows.items()
                   if latest - days * 86400 < values[1] <= latest), key=lambda r: (r[2], r[0]))


def coverage(responses, start, end):
    intervals = sorted((max(start, int(s['start_ms'])), min(end, int(s['end_ms'])))
                       for r in responses for s in r['segments'] if s['kind'] == 'data')
    total, cursor = 0, start
    for a, b in intervals:
        if b > max(a, cursor):
            total += b - max(a, cursor)
            cursor = b
    return total


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('csv', nargs='+', type=Path, help='Raw Kalshi CSV exports')
    parser.add_argument('--days', type=int, default=10, help='Trailing days in the export, not wall clock')
    parser.add_argument('--minutes', type=int, default=1, choices=range(1, 16), help='Minutes before market close')
    parser.add_argument('--out', type=Path, default=Path.home() / 'kalshi-synpath-data')
    parser.add_argument('--sample', action='store_true', help='Try one recent market per coin first')
    args = parser.parse_args()
    if args.days < 1:
        parser.error('--days must be positive')
    rows = markets(args.csv, args.days)
    if args.sample:
        rows = list({row[1]: row for row in rows}.values())
    if not rows:
        parser.error('No settled markets found')
    key = os.environ.get('SYNPATH_API_KEY') or getpass.getpass('Synpath data API key (hidden): ')
    if not key.strip():
        parser.error('A Synpath API key is required')
    args.out.mkdir(parents=True, exist_ok=True)
    summary = []
    for i, (ticker, series, close, result) in enumerate(rows, 1):
        end = close * 1000
        start = end - args.minutes * 60_000
        dest = args.out / f'{ticker}-{args.minutes}m.json.gz'
        if dest.exists():
            with gzip.open(dest, 'rt', encoding='utf-8') as f:
                record = json.load(f)
            if (record['market_ticker'], record['start_ms'], record['end_ms']) != (ticker, start, end):
                raise RuntimeError(f'Cache mismatch for {ticker}')
        else:
            responses = fetch(key.strip(), ticker, start, end)
            record = dict(market_ticker=ticker, series=series, official_result=result,
                          start_ms=start, end_ms=end, responses=responses)
            tmp = dest.with_suffix('.tmp')
            with gzip.open(tmp, 'wt', encoding='utf-8') as f:
                json.dump(record, f, separators=(',', ':'))
            tmp.replace(dest)
        available = coverage(record['responses'], start, end)
        summary.append(dict(ticker=ticker, series=series, covered_ms=available,
                            requested_ms=end-start, complete=available == end-start))
        print(f'[{i}/{len(rows)}] {ticker}: {available/(end-start):.1%} coverage', flush=True)
    with open(args.out / ('sample-coverage.csv' if args.sample else 'coverage.csv'), 'w', newline='') as f:
        writer = csv.DictWriter(f, fieldnames=list(summary[0]))
        writer.writeheader()
        writer.writerows(summary)
    print('Files saved to', args.out)


if __name__ == '__main__':
    main()
