"""Check the provisioned expressions with the local Prometheus version."""
import json
import subprocess
import uuid

from catalog_rules import DROP, INDEX, OUTPUT, PRICE, REQUEST, STATUS, render, rules

assert OUTPUT.read_text(encoding='utf-8') == render(), 'Run catalog_rules.py'
expressions = {uid: expr for uid, _, expr, _, _ in rules()}
assert len(expressions) == 13
assert {uid: duration for uid, _, _, duration, _ in rules() if duration != '0s'} == {
    'missing': '2m', 'pending': '5m', 'age-warning': '2m', 'age-critical': '5m',
}
cases = []
topic = dict(topic='mercato.catalog.events.v1')
path = dict(uri='/api/v1/search/products')
pending = 'mercato_outbox_pending_events'
age = 'mercato_outbox_oldest_pending_seconds'
failed = 'mercato_outbox_failed_total'


def series(metric, values, instance='a', **labels):
    tags = dict(job='mercato-core', instance=instance, **labels)
    selector = ','.join(f'{k}="{v}"' for k, v in tags.items())
    return {'series': metric + '{' + selector + '}', 'values': str(values)}


def case(name, inputs, **expected):
    tests = []
    for key, firing in expected.items():
        expr = expressions[key.replace('_', '-')]
        tests.append({'expr': f'(({expr}) > bool 0) == 1', 'eval_time': '10m',
                      'exp_samples': [{'labels': '{}', 'value': 1}] if firing else []})
    cases.append(dict(name=name, interval='15s', input_series=inputs, promql_expr_test=tests))


def heartbeat(instance='a', started=0):
    return series('process_start_time_seconds', f'_x40 {started}', instance)


def replica(instance='a', value='0'):
    return [heartbeat(instance), series(pending, '_x40 ' + value, instance, **topic),
            series(age, '_x40 0', instance, **topic), series(failed, '_x40 0', instance, **topic),
            series(INDEX + '_bucket', '_x40 0', instance, le='5'),
            series(DROP + '_count', '_x40 0', instance),
            *(series(DROP + '_bucket', '_x40 0', instance, le=b) for b in ['0.499999', '0.899999']),
            *(series(PRICE, '_x40 0', instance, direction=d) for d in ['up', 'down']),
            *(series(STATUS, '_x40 0', instance, action=a)
              for a in ['publish', 'archive', 'unpublish', 'sku_deactivate'])]


case('no app', [], missing=True)
case('complete', replica(), missing=False)
case('stale heartbeat', [series('process_start_time_seconds', '0+0x35')], missing=True)
case('idle search', replica(), search_errors=False, search_latency=False, index=False)
case('stale age', [series(age, '50+0x35', **topic)], age_warning=False, age_critical=False)
case('late status series', [series('process_start_time_seconds', '0+0x40'),
                            series(REQUEST + '_count', '0+0x19 99+0x19 198', status='200', **path),
                            series(REQUEST + '_count', '_x20 1+0x19 2', status='503', **path)],
     search_errors=True)
for i in range(1, len(replica())):
    other = replica('b')
    other.pop(i)
    case(f'missing stream {i}', replica() + other, missing=True)
for bad in ['NaN', '-1', '+Inf']:
    case(bad, replica() + replica('b', bad), missing=True, pending=False)
for count, seconds in [(60, 4), (99, 5), (100, 6), (101, 30), (0, 31)]:
    case(f'backlog {count}', [series(m, f'_x40 {v}', inst, **topic)
                              for inst in ['a', 'b'] for m, v in [(pending, count), (age, seconds)]]
         + [series(pending, '900', 'stale', **topic), series(age, '_x40 900', topic='other')],
         pending=count >= 100, age_warning=seconds > 5, age_critical=seconds > 30)

for name, data, start, fires in [('first', '_x40 1', 590, True), ('old', '7 _x39 7', 0, False),
                                 ('reset', '7+0x39 0', 0, False), ('reset plus one', '7+0x39 1', 0, True),
                                 ('expired', '0 1+0x39', 0, False), ('new', '1+0x39 2', 0, True)]:
    case(name, [heartbeat(started=start), series(failed, data, **topic),
                series(failed, '0+0x39 9', topic='other')], failed=fires)
for n in [49, 50]:
    case(f'changes {n}', [series(PRICE, '5+0x25 30', direction='up'), heartbeat('b', 590),
                          series(PRICE, f'_x40 {n-25}', 'b', direction='down'),
                          series(STATUS, '0+0x39 100', action='publish'),
                          series(STATUS, '0+0x39 10', action='unpublish'),
                          series(STATUS, f'0+0x39 {n-40}', action='archive'),
                          series(STATUS, f'0+0x39 {n}', action='sku_deactivate')],
         prices=n >= 50, withdrawals=n >= 50, deactivations=n >= 50)

for ratio, n in [(0.499999, 5), (0.5, 4), (0.5, 5), (0.899999, 1), (0.9, 1)]:
    case(f'drop {ratio} x {n}', [series(DROP + '_count', f'10+0x39 {10+n}'),
                                *(series(DROP + '_bucket', f'10+0x39 {10+n*(ratio <= b)}', le=str(b))
                                  for b in [0.1, 0.3, 0.499999, 0.7, 0.899999])],
         drop_50=ratio >= .5 and n >= 5, drop_90=ratio >= .9)


def buckets(metric, limit, total, within, **tags):
    return [series(metric + '_bucket', f'0+0x19 {v}+0x19 {2*v}', le=str(le), **tags)
            for le, v in [(limit, within), (limit * 2, total), ('+Inf', total)]]


for n in [0, 94, 95, 96]:
    case(f'index {n}', buckets(INDEX, 5, 100 if n else 0, n), index=n == 94)
for total, errors, within in [(99, 1, 90), (100, 1, 95), (101, 1, 96), (100, 0, 94)]:
    case(f'search {total} {errors}', [series(REQUEST + '_count', f'0+0x19 {v}+0x19 {2*v}', status=s, **path)
                                      for s, v in [('500', errors), ('200', total-errors)]]
         + buckets(REQUEST, .3, total, within, **path)
         + [series(REQUEST + '_count', '0+100x40', status='500', uri='/other')],
         search_errors=total == 100 and errors == 1, search_latency=total == 100)
case('one window', [series(REQUEST + '_count', '0+0x39 100', status='500', **path)]
     + buckets(REQUEST, .3, 100, 80, **path), search_errors=False, search_latency=False)

if __name__ == '__main__':
    print(f'Testing {len(expressions)} rules in {len(cases)} cases', flush=True)
    subprocess.run(['docker', 'run', '--rm', '--name', 'catalog-test-' + uuid.uuid4().hex, '-i',
                    '--network', 'none', '--entrypoint', 'sh', 'prom/prometheus:v3.15.0',
                    '-c', 'cat >/tmp/catalog.yml && promtool test rules /tmp/catalog.yml'],
                   input=json.dumps({'tests': cases}).encode(), check=True)
